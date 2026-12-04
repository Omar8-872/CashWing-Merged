-- =====================================================================
-- CashWing  PHASE 2A  (security core, server side)
-- Run AFTER supabase.sql (phase 1). Safe to run more than once.
--
--   * app_settings      : every threshold below can be changed with one UPDATE
--   * device binding    : a new device needs an OTP once a user already has a trusted device
--   * OTP               : 6 digits, 5 minutes, 5 tries, one use, bound to a purpose (+ amount/receiver)
--   * short sessions    : 30 min idle / 12 h absolute (settings), max 5 sessions per user
--   * rate limiting     : sign_in (phone/device/IP), transfer (phone), OTP issue
--   * fraud rules       : velocity block + OTP step-up for big or first-time-receiver transfers
--   * security_log      : append-only, per user, readable by the owner only
--
-- SANDBOX: otp_sandbox = true returns the OTP inside the API answer so you can test without SMS.
-- That gives NO real protection. Before real users:  update app_settings set value='false' where key='otp_sandbox';
-- and deliver public.otp_outbox rows with an SMS provider (Edge Function / webhook).
-- =====================================================================

-- ======================= settings =======================
create table if not exists public.app_settings (
    key   text primary key,
    value text not null
);
insert into public.app_settings (key, value) values
    ('otp_sandbox',          'true'),   -- true = OTP returned in the answer (testing only)
    ('require_device',       'false'),  -- flip to true after the new app (phase 2B) is released
    ('session_idle_minutes', '30'),
    ('session_max_hours',    '12'),
    ('max_sessions',         '5'),
    ('max_devices',          '5'),
    ('rate_signin_phone',    '10'),     -- per 10 minutes
    ('rate_signin_device',   '30'),
    ('rate_signin_ip',       '60'),
    ('rate_transfer_min',    '30'),     -- transfers per minute per user
    ('rate_otp_issue',       '3'),      -- OTPs per 10 minutes per user+purpose
    ('fraud_enabled',        'true'),
    ('fraud_velocity_max',   '10'),     -- completed transfers per 10 minutes before a block
    ('fraud_stepup_amount',  '25000'),  -- OTP needed from this amount
    ('fraud_newrecv_amount', '5000')    -- OTP needed from this amount to a receiver never paid before
on conflict (key) do nothing;
alter table public.app_settings enable row level security;
revoke all on public.app_settings from anon, authenticated;

create or replace function public._setting(p_key text, p_default text)
returns text language sql stable security definer set search_path = public, extensions
as $$ select coalesce((select value from app_settings where key = p_key), p_default) $$;

create or replace function public._setting_int(p_key text, p_default int)
returns int language plpgsql stable security definer set search_path = public, extensions
as $$
begin
    return _setting(p_key, p_default::text)::int;
exception when others then
    return p_default;
end;
$$;

create or replace function public._setting_bool(p_key text, p_default boolean)
returns boolean language plpgsql stable security definer set search_path = public, extensions
as $$
begin
    return lower(_setting(p_key, p_default::text)) in ('true', 't', '1', 'yes', 'on');
exception when others then
    return p_default;
end;
$$;

-- ======================= request info (PostgREST headers) =======================
create or replace function public._req_header(p_name text)
returns text language plpgsql stable security definer set search_path = public, extensions
as $$
begin
    return nullif(current_setting('request.headers', true)::jsonb ->> lower(p_name), '');
exception when others then
    return null;
end;
$$;

-- best effort only: the first address of x-forwarded-for can be faked, so IP limits are generous and never the only limit
create or replace function public._client_ip()
returns text language plpgsql stable security definer set search_path = public, extensions
as $$
declare
    v text := _req_header('x-forwarded-for');
begin
    if v is null then return null; end if;
    v := left(btrim(split_part(v, ',', 1)), 45);
    return nullif(v, '');
end;
$$;

-- ======================= security log (append-only) =======================
create table if not exists public.security_log (
    id          bigserial primary key,
    phone       text,                    -- no foreign key: the log survives account deletion
    event       text not null,
    device_hash text,
    ip          text,
    detail      jsonb,
    created_at  timestamptz not null default now()
);
create index if not exists security_log_phone_idx on public.security_log(phone, id desc);
alter table public.security_log enable row level security;
revoke all on public.security_log from anon, authenticated;
revoke all on sequence public.security_log_id_seq from anon, authenticated;

create or replace function public._security_log_immutable()
returns trigger language plpgsql security definer set search_path = public, extensions
as $$
begin
    raise exception 'security_log is append-only';
end;
$$;
drop trigger if exists security_log_no_change on public.security_log;
create trigger security_log_no_change before update or delete on public.security_log
    for each row execute function public._security_log_immutable();
drop trigger if exists security_log_no_truncate on public.security_log;
create trigger security_log_no_truncate before truncate on public.security_log
    for each statement execute function public._security_log_immutable();

create or replace function public._sec_log(p_phone text, p_event text,
                                           p_device text default null, p_detail jsonb default null)
returns void language plpgsql security definer set search_path = public, extensions
as $$
begin
    insert into security_log (phone, event, device_hash, ip, detail)
    values (left(p_phone, 20), p_event, p_device, _client_ip(), p_detail);
end;
$$;

-- ======================= rate limiting (fixed windows) =======================
create table if not exists public.rate_limits (
    key          text not null,
    window_start timestamptz not null,
    hits         int not null default 0,
    primary key (key, window_start)
);
alter table public.rate_limits enable row level security;
revoke all on public.rate_limits from anon, authenticated;

-- true = allowed. The counter is saved even when the caller then answers with an error.
create or replace function public._rate_hit(p_key text, p_max int, p_window_s int)
returns boolean language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_start timestamptz := to_timestamp(floor(extract(epoch from now()) / p_window_s) * p_window_s);
    v_hits int;
begin
    insert into rate_limits (key, window_start, hits) values (left(p_key, 120), v_start, 1)
    on conflict (key, window_start) do update set hits = rate_limits.hits + 1
    returning hits into v_hits;
    return v_hits <= p_max;
end;
$$;

-- ======================= devices, sessions =======================
create table if not exists public.devices (
    id          uuid primary key default gen_random_uuid(),
    phone       text not null references public.users(phone) on delete cascade,
    device_hash text not null,            -- sha256 of the random id the app keeps; the raw id is never stored
    label       text,
    trusted     boolean not null default true,
    created_at  timestamptz not null default now(),
    last_seen   timestamptz not null default now(),
    unique (phone, device_hash)
);
alter table public.devices enable row level security;
revoke all on public.devices from anon, authenticated;

alter table public.sessions
    add column if not exists device_hash text,
    add column if not exists last_seen timestamptz not null default now();
create index if not exists sessions_last_seen_idx on public.sessions(last_seen);

-- a new PIN (change or reset) forgets all trusted devices: the next login on any device is a first login again
create or replace function public._pin_changed()
returns trigger language plpgsql security definer set search_path = public, extensions
as $$
begin
    if new.pin_hash is distinct from old.pin_hash then
        delete from devices where phone = new.phone;
        perform _sec_log(new.phone, 'PIN_CHANGED');
    end if;
    return new;
end;
$$;
drop trigger if exists users_pin_changed on public.users;
create trigger users_pin_changed after update of pin_hash on public.users
    for each row execute function public._pin_changed();

-- ======================= OTP =======================
create table if not exists public.otp_challenges (
    id         uuid primary key default gen_random_uuid(),
    phone      text not null references public.users(phone) on delete cascade,
    purpose    text not null,             -- DEVICE | TRANSFER
    ctx        text not null,             -- what the code is bound to (device hash, or receiver+amount hash)
    code_hash  text not null,
    attempts   int not null default 0,
    created_at timestamptz not null default now(),
    expires_at timestamptz not null,
    used_at    timestamptz
);
create index if not exists otp_lookup_idx on public.otp_challenges(phone, purpose, created_at desc);
alter table public.otp_challenges enable row level security;
revoke all on public.otp_challenges from anon, authenticated;

-- messages for your SMS provider (used when otp_sandbox = false)
create table if not exists public.otp_outbox (
    id         bigserial primary key,
    phone      text not null,
    message    text not null,
    created_at timestamptz not null default now(),
    sent_at    timestamptz
);
alter table public.otp_outbox enable row level security;
revoke all on public.otp_outbox from anon, authenticated;
revoke all on sequence public.otp_outbox_id_seq from anon, authenticated;

create or replace function public._otp_issue(p_phone text, p_purpose text, p_ctx text)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_id uuid := gen_random_uuid();
    b bytea := extensions.gen_random_bytes(4);
    v_code text;
begin
    if not _rate_hit('otp:' || p_phone || ':' || p_purpose, _setting_int('rate_otp_issue', 3), 600) then
        perform _sec_log(p_phone, 'OTP_RATE_LIMIT', null, jsonb_build_object('purpose', p_purpose));
        return jsonb_build_object('error', 'RATE_LIMIT');
    end if;
    v_code := lpad(((get_byte(b, 0)::bigint * 16777216 + get_byte(b, 1) * 65536
                     + get_byte(b, 2) * 256 + get_byte(b, 3)) % 1000000)::text, 6, '0');
    update otp_challenges set used_at = now()
    where phone = p_phone and purpose = p_purpose and ctx = p_ctx and used_at is null;
    insert into otp_challenges (id, phone, purpose, ctx, code_hash, expires_at)
    values (v_id, p_phone, p_purpose, p_ctx,
            encode(extensions.digest(v_id::text || ':' || v_code, 'sha256'), 'hex'),
            now() + interval '5 minutes');
    if _setting_bool('otp_sandbox', true) then
        return jsonb_build_object('otp_sent', true, 'otp_ttl', 300, 'sandbox_otp', v_code);
    end if;
    insert into otp_outbox (phone, message) values (p_phone, 'CashWing code: ' || v_code);
    return jsonb_build_object('otp_sent', true, 'otp_ttl', 300);
end;
$$;

-- 'OTP_OK' | 'OTP_WRONG' | 'OTP_EXPIRED'   (5 wrong tries burn the code)
create or replace function public._otp_verify(p_phone text, p_purpose text, p_ctx text, p_code text)
returns text language plpgsql security definer set search_path = public, extensions
as $$
declare
    c otp_challenges%rowtype;
begin
    select * into c from otp_challenges
    where phone = p_phone and purpose = p_purpose and ctx = p_ctx and used_at is null
    order by created_at desc limit 1
    for update;
    if not found then
        return 'OTP_EXPIRED';
    end if;
    if c.expires_at <= now() then
        update otp_challenges set used_at = now() where id = c.id;
        return 'OTP_EXPIRED';
    end if;
    if p_code is not null and p_code ~ '^[0-9]{6}$'
       and c.code_hash = encode(extensions.digest(c.id::text || ':' || p_code, 'sha256'), 'hex') then
        update otp_challenges set used_at = now() where id = c.id;
        return 'OTP_OK';
    end if;
    if c.attempts + 1 >= 5 then
        update otp_challenges set attempts = c.attempts + 1, used_at = now() where id = c.id;
        perform _sec_log(p_phone, 'OTP_BURNED', null, jsonb_build_object('purpose', p_purpose));
    else
        update otp_challenges set attempts = c.attempts + 1 where id = c.id;
    end if;
    return 'OTP_WRONG';
end;
$$;

-- ======================= session check (short-lived, device aware) =======================
create or replace function public._session_ok(p_phone text, p_token text)
returns boolean language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_s sessions%rowtype;
    v_hdr text;
begin
    select s.* into v_s
    from sessions s join users u on u.phone = s.phone
    where s.token = p_token::uuid and s.phone = p_phone and u.active;
    if not found then
        return false;
    end if;
    if v_s.created_at < now() - make_interval(hours => _setting_int('session_max_hours', 12)) then
        return false;
    end if;
    if v_s.last_seen < now() - make_interval(mins => _setting_int('session_idle_minutes', 30)) then
        return false;
    end if;
    -- a stolen token is useless on another device (the app sends its device id in the x-device-id header)
    if _setting_bool('require_device', false) and v_s.device_hash is not null then
        v_hdr := _req_header('x-device-id');
        if v_hdr is null or encode(extensions.digest(v_hdr, 'sha256'), 'hex') <> v_s.device_hash then
            return false;
        end if;
    end if;
    if v_s.last_seen < now() - interval '60 seconds' then
        update sessions set last_seen = now() where token = v_s.token;
    end if;
    return true;
exception when others then
    return false;
end;
$$;

-- ======================= sign_in with device + OTP =======================
drop function if exists public.sign_in(text, text);
create or replace function public.sign_in(p_phone text, p_pin text, p_device_id text default null,
                                          p_otp text default null, p_device_label text default null)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    r jsonb;
    v_user users%rowtype;
    v_token uuid;
    v_dev text;
    v_ip text := _client_ip();
    v_known boolean;
    v_trusted int;
    v_otp jsonb;
    v_chk text;
    v_new_device boolean := false;
begin
    if p_device_id is not null and p_device_id !~ '^[A-Za-z0-9_-]{16,128}$' then
        return jsonb_build_object('error', 'BAD_DEVICE');
    end if;
    v_dev := case when p_device_id is null then null
                  else encode(extensions.digest(p_device_id, 'sha256'), 'hex') end;
    if v_dev is null and _setting_bool('require_device', false) then
        return jsonb_build_object('error', 'DEVICE_REQUIRED');
    end if;

    if not _rate_hit('signin:p:' || left(coalesce(p_phone, ''), 20), _setting_int('rate_signin_phone', 10), 600)
       or (v_dev is not null and not _rate_hit('signin:d:' || v_dev, _setting_int('rate_signin_device', 30), 600))
       or (v_ip is not null and not _rate_hit('signin:i:' || v_ip, _setting_int('rate_signin_ip', 60), 600)) then
        perform _sec_log(p_phone, 'LOGIN_RATE_LIMIT', v_dev);
        return jsonb_build_object('error', 'RATE_LIMIT');
    end if;

    r := _check_pin(p_phone, p_pin);
    if r->>'result' <> 'OK' then
        perform _sec_log(p_phone, 'LOGIN_FAIL', v_dev, jsonb_build_object('why', r->>'result'));
        return (r - 'result') || jsonb_build_object('error', r->>'result');
    end if;

    if v_dev is not null then
        select exists (select 1 from devices where phone = p_phone and device_hash = v_dev and trusted)
        into v_known;
        if not v_known then
            select count(*) into v_trusted from devices where phone = p_phone and trusted;
            if v_trusted >= _setting_int('max_devices', 5) then
                return jsonb_build_object('error', 'DEVICE_LIMIT');
            end if;
            if v_trusted > 0 then
                -- the user already has a trusted device: a new one must prove itself with an OTP
                if p_otp is null then
                    v_otp := _otp_issue(p_phone, 'DEVICE', v_dev);
                    perform _sec_log(p_phone, 'NEW_DEVICE_OTP', v_dev);
                    if v_otp ? 'error' then return v_otp; end if;
                    return v_otp || jsonb_build_object('error', 'OTP_REQUIRED');
                end if;
                v_chk := _otp_verify(p_phone, 'DEVICE', v_dev, p_otp);
                if v_chk <> 'OTP_OK' then
                    perform _sec_log(p_phone, 'DEVICE_OTP_FAIL', v_dev, jsonb_build_object('why', v_chk));
                    return jsonb_build_object('error', v_chk);
                end if;
            end if;
            -- first device ever (trust on first use) or OTP passed
            insert into devices (phone, device_hash, label)
            values (p_phone, v_dev, left(nullif(btrim(coalesce(p_device_label, '')), ''), 40))
            on conflict (phone, device_hash) do update set trusted = true, last_seen = now();
            v_new_device := true;
            perform _sec_log(p_phone, 'DEVICE_ADDED', v_dev);
        else
            update devices set last_seen = now() where phone = p_phone and device_hash = v_dev;
        end if;
    end if;

    -- housekeeping: this user's dead sessions, then keep only the newest N
    delete from sessions
    where phone = p_phone
      and (created_at < now() - make_interval(hours => _setting_int('session_max_hours', 12))
           or last_seen < now() - make_interval(mins => _setting_int('session_idle_minutes', 30)));
    delete from sessions
    where phone = p_phone
      and token in (select token from sessions where phone = p_phone
                    order by created_at desc offset greatest(_setting_int('max_sessions', 5) - 1, 0));
    if random() < 0.01 then
        delete from rate_limits where window_start < now() - interval '1 day';
        delete from otp_challenges where expires_at < now() - interval '1 day';
    end if;

    insert into sessions (phone, device_hash) values (p_phone, v_dev) returning token into v_token;
    perform _sec_log(p_phone, 'LOGIN_OK', v_dev);
    perform _notify(p_phone, 'SECURITY', case when v_new_device then 'newdevice' else 'login' end);
    select * into v_user from users where phone = p_phone;
    return jsonb_build_object('ok', true, 'token', v_token, 'name', v_user.name, 'balance', v_user.balance,
                              'new_device', v_new_device);
end;
$$;

-- ======================= device / session / log management =======================
create or replace function public.list_devices(p_phone text, p_token text)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_hdr text := _req_header('x-device-id');
    v_cur text;
    v_list jsonb;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    v_cur := case when v_hdr is null then null else encode(extensions.digest(v_hdr, 'sha256'), 'hex') end;
    select coalesce(jsonb_agg(jsonb_build_object(
               'id', d.id, 'label', d.label,
               'created', (extract(epoch from d.created_at) * 1000)::bigint,
               'last_seen', (extract(epoch from d.last_seen) * 1000)::bigint,
               'current', d.device_hash = v_cur) order by d.last_seen desc), '[]'::jsonb)
    into v_list from devices d where d.phone = p_phone and d.trusted;
    return jsonb_build_object('ok', true, 'devices', v_list);
end;
$$;

create or replace function public.revoke_device(p_phone text, p_token text, p_device uuid, p_pin text)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    r jsonb;
    v_hash text;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    r := _check_pin(p_phone, p_pin);
    if r->>'result' <> 'OK' then
        return (r - 'result') || jsonb_build_object('error', r->>'result');
    end if;
    delete from devices where id = p_device and phone = p_phone returning device_hash into v_hash;
    if v_hash is null then
        return jsonb_build_object('error', 'NOT_FOUND');
    end if;
    delete from sessions where phone = p_phone and device_hash = v_hash;
    perform _sec_log(p_phone, 'DEVICE_REVOKED', v_hash);
    perform _notify(p_phone, 'SECURITY', 'devicerevoked');
    return jsonb_build_object('ok', true);
end;
$$;

create or replace function public.sign_out_all(p_phone text, p_token text)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    delete from sessions where phone = p_phone;
    perform _sec_log(p_phone, 'SIGN_OUT_ALL');
    return jsonb_build_object('ok', true);
end;
$$;

create or replace function public.list_security_events(p_phone text, p_token text, p_limit int default 50)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_list jsonb;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    select coalesce(jsonb_agg(jsonb_build_object(
               'id', e.id, 'event', e.event, 'detail', e.detail,
               'ts', (extract(epoch from e.created_at) * 1000)::bigint) order by e.id desc), '[]'::jsonb)
    into v_list
    from (select * from security_log where phone = p_phone
          order by id desc limit least(greatest(coalesce(p_limit, 50), 1), 200)) e;
    return jsonb_build_object('ok', true, 'events', v_list);
end;
$$;

-- ======================= transfer: rate limit + fraud rules + OTP step-up =======================
drop function if exists public.transfer(text, text, text, numeric, text, text, uuid);
create or replace function public.transfer(p_phone text, p_token text, p_receiver text,
                                           p_amount numeric, p_pin text, p_qr_token text default null,
                                           p_request_id uuid default null, p_otp text default null)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    c_daily_limit constant numeric := 100000;   -- most one account can send in 24 hours
    v_amount numeric(14,2);
    v_sender users%rowtype;
    v_receiver users%rowtype;
    v_dup transactions%rowtype;
    v_pin jsonb;
    v_found boolean;
    v_spent numeric;
    v_new_s numeric(14,2);
    v_new_r numeric(14,2);
    v_id bigint;
    v_ts bigint;
    v_group uuid;
    v_now_ms bigint;
    v_recent int;
    v_new_recv boolean;
    v_ctx text;
    v_otp jsonb;
    v_chk text;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    if not _rate_hit('xfer:' || p_phone, _setting_int('rate_transfer_min', 30), 60) then
        perform _sec_log(p_phone, 'TRANSFER_RATE_LIMIT');
        return jsonb_build_object('error', 'RATE_LIMIT');
    end if;
    if p_amount is null or p_amount <= 0 or p_amount > 1000000 then
        return jsonb_build_object('error', 'BAD_AMOUNT');
    end if;
    v_amount := round(p_amount, 2);
    if v_amount <= 0 then
        return jsonb_build_object('error', 'BAD_AMOUNT');
    end if;
    if p_receiver is null then
        return jsonb_build_object('error', 'NO_RECEIVER');
    end if;
    if p_phone = p_receiver then
        return jsonb_build_object('error', 'SELF');
    end if;

    -- Lock both accounts BEFORE touching any row (the PIN check locks the sender row).
    perform _lock_accounts(p_phone, p_receiver);

    v_pin := _check_pin(p_phone, p_pin);
    if v_pin->>'result' <> 'OK' then
        return (v_pin - 'result') || jsonb_build_object('error', v_pin->>'result');
    end if;

    -- Same request again? Answer with the first result (before the QR check: that QR is already used).
    if p_request_id is not null then
        select * into v_dup from transactions where sender = p_phone and request_id = p_request_id;
        if found then
            if v_dup.receiver = p_receiver and v_dup.amount = v_amount then
                select balance into v_new_s from users where phone = p_phone;
                return jsonb_build_object('ok', true, 'balance', v_new_s, 'ts', v_dup.ts, 'replayed', true);
            end if;
            return jsonb_build_object('error', 'REQUEST_REUSED');
        end if;
    end if;

    if p_qr_token is not null then
        if p_qr_token !~ '^[0-9a-f]{64}$' then
            return jsonb_build_object('error', 'QR_INVALID');
        end if;
        perform 1 from qr_challenges
        where token_hash = encode(extensions.digest(p_qr_token, 'sha256'), 'hex')
          and phone = p_receiver and expires_at > now() and used_at is null
        for update;
        if not found then
            return jsonb_build_object('error', 'QR_EXPIRED');
        end if;
    end if;

    -- row locks, in a fixed order (smaller phone first)
    if p_phone < p_receiver then
        select * into v_sender from users where phone = p_phone and active for update;
        v_found := found;
        if not v_found then return jsonb_build_object('error', 'NO_SENDER'); end if;
        select * into v_receiver from users where phone = p_receiver and active for update;
        if not found then return jsonb_build_object('error', 'NO_RECEIVER'); end if;
    else
        select * into v_receiver from users where phone = p_receiver and active for update;
        v_found := found;
        select * into v_sender from users where phone = p_phone and active for update;
        if not found then return jsonb_build_object('error', 'NO_SENDER'); end if;
        if not v_found then return jsonb_build_object('error', 'NO_RECEIVER'); end if;
    end if;

    if v_sender.balance < v_amount then
        select o_ts into v_ts from _insert_tx(p_phone, p_receiver, v_amount, 'Rejected', null);
        return jsonb_build_object('error', 'NO_MONEY', 'ts', v_ts);
    end if;

    v_now_ms := (extract(epoch from clock_timestamp()) * 1000)::bigint;
    select coalesce(sum(amount), 0) into v_spent
    from transactions
    where sender = p_phone and status = 'Completed' and ts > v_now_ms - 86400000;
    if v_spent + v_amount > c_daily_limit then
        return jsonb_build_object('error', 'DAILY_LIMIT', 'limit', c_daily_limit,
                                  'left', greatest(c_daily_limit - v_spent, 0));
    end if;

    -- ---------- fraud rules (both accounts are locked, so the counts cannot race) ----------
    if _setting_bool('fraud_enabled', true) then
        select count(*) into v_recent
        from transactions
        where sender = p_phone and status = 'Completed' and ts > v_now_ms - 600000;
        if v_recent >= _setting_int('fraud_velocity_max', 10) then
            perform _sec_log(p_phone, 'FRAUD_BLOCK', null,
                             jsonb_build_object('rule', 'velocity', 'recent', v_recent));
            return jsonb_build_object('error', 'FRAUD_BLOCK');
        end if;

        select not exists (select 1 from transactions
                           where sender = p_phone and receiver = p_receiver and status = 'Completed')
        into v_new_recv;
        if v_amount >= _setting_int('fraud_stepup_amount', 25000)
           or (v_new_recv and v_amount >= _setting_int('fraud_newrecv_amount', 5000)) then
            -- the code is bound to this exact receiver and amount
            v_ctx := encode(extensions.digest(p_receiver || '|' || v_amount::text, 'sha256'), 'hex');
            if p_otp is null then
                v_otp := _otp_issue(p_phone, 'TRANSFER', v_ctx);
                perform _sec_log(p_phone, 'TRANSFER_STEPUP', null,
                                 jsonb_build_object('amount', v_amount, 'new_receiver', v_new_recv));
                if v_otp ? 'error' then return v_otp; end if;
                return v_otp || jsonb_build_object('error', 'OTP_REQUIRED');
            end if;
            v_chk := _otp_verify(p_phone, 'TRANSFER', v_ctx, p_otp);
            if v_chk <> 'OTP_OK' then
                perform _sec_log(p_phone, 'TRANSFER_OTP_FAIL', null, jsonb_build_object('why', v_chk));
                return jsonb_build_object('error', v_chk);
            end if;
        end if;
    end if;

    -- Consume the QR only after all checks pass and the transfer is about to succeed.
    if p_qr_token is not null then
        update qr_challenges
        set used_at = now()
        where token_hash = encode(extensions.digest(p_qr_token, 'sha256'), 'hex');
    end if;

    update users set balance = balance - v_amount where phone = p_phone returning balance into v_new_s;
    update users set balance = balance + v_amount where phone = p_receiver returning balance into v_new_r;
    select o_id, o_ts into v_id, v_ts from _insert_tx(p_phone, p_receiver, v_amount, 'Completed', p_request_id);

    v_group := gen_random_uuid();
    insert into ledger_entries (entry_group, account, amount, balance_after, tx_id, kind)
    values (v_group, p_phone, -v_amount, v_new_s, v_id, 'TRANSFER'),
           (v_group, p_receiver, v_amount, v_new_r, v_id, 'TRANSFER');

    perform _notify(p_phone, 'SENT', 'transfer', v_amount, p_receiver);
    if v_receiver.pin_hash is not null then      -- charities have no app to notify
        perform _notify(p_receiver, 'RECEIVED', 'transfer', v_amount, p_phone);
    end if;

    return jsonb_build_object('ok', true, 'balance', v_new_s, 'ts', v_ts);
end;
$$;

-- ======================= private helpers: not callable from the app =======================
revoke execute on function public._setting(text, text) from public, anon, authenticated;
revoke execute on function public._setting_int(text, int) from public, anon, authenticated;
revoke execute on function public._setting_bool(text, boolean) from public, anon, authenticated;
revoke execute on function public._req_header(text) from public, anon, authenticated;
revoke execute on function public._client_ip() from public, anon, authenticated;
revoke execute on function public._security_log_immutable() from public, anon, authenticated;
revoke execute on function public._sec_log(text, text, text, jsonb) from public, anon, authenticated;
revoke execute on function public._rate_hit(text, int, int) from public, anon, authenticated;
revoke execute on function public._pin_changed() from public, anon, authenticated;
revoke execute on function public._otp_issue(text, text, text) from public, anon, authenticated;
revoke execute on function public._otp_verify(text, text, text, text) from public, anon, authenticated;
revoke execute on function public._session_ok(text, text) from public, anon, authenticated;

notify pgrst, 'reload schema';
