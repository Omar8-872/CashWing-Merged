-- =====================================================================
-- CashWing  PHASE 3  (Telegram: phone verified by the bot + login approval)
-- Run AFTER supabase.sql and supabase_phase2a.sql. Run THIS FILE LAST, and again
-- after any re-run of the other two (they re-create the old sign_in/sign_up, and two
-- versions of one function make PostgREST answer HTTP 300).  Safe to run more than once.
--
-- How it works
--   * The app asks tg_start() for a challenge: a 2-digit number shown in the app + a t.me link.
--   * The bot (Edge Function telegram-bot) takes the user's contact. It accepts it only if
--     the contact is the sender's OWN (contact.user_id = from.id) and the phone is the one typed in the app.
--   * The bot shows 4 numbers; the user must tap the one shown in the app (one try, or "not me").
--   * The app polls tg_poll() with a secret verifier only it knows (PKCE style: the server keeps only its hash),
--     then sends the approved challenge together with the PIN to sign_in / sign_up.
--   * No secret ever travels inside a link. The PIN is still always required.
--
-- Everything is OFF until:  update app_settings set value='true' where key='tg_enabled';
-- =====================================================================

insert into public.app_settings (key, value) values
    ('tg_enabled',          'false'),  -- master switch
    ('tg_bot_username',     ''),       -- the bot's username, without @
    ('tg_require_signup',   'true'),   -- new accounts must prove the phone through the bot
    ('tg_require_login',    'true'),   -- a new device (or an account with Telegram linked) must be approved
    ('tg_challenge_minutes','10'),
    ('rate_tg_start',       '5')       -- challenges per 10 minutes per phone
on conflict (key) do nothing;

-- ======================= tables =======================
create table if not exists public.telegram_links (
    phone       text primary key references public.users(phone) on delete cascade,
    tg_user_id  bigint not null unique,      -- one Telegram account = one phone
    created_at  timestamptz not null default now()
);
alter table public.telegram_links enable row level security;
revoke all on public.telegram_links from anon, authenticated;

create table if not exists public.tg_challenges (
    id            uuid primary key default gen_random_uuid(),
    phone         text not null,             -- no foreign key: a signup challenge exists before the user does
    purpose       text not null check (purpose in ('SIGNUP', 'LOGIN')),
    device_hash   text not null,
    device_label  text,
    verifier_hash text not null,             -- sha256 of the verifier that only the app knows
    nonce_hash    text not null unique,      -- sha256 of the code inside the t.me link
    match_no      int not null,              -- the number shown in the app
    tg_user_id    bigint,
    status        text not null default 'PENDING'
                  check (status in ('PENDING', 'PHONE_OK', 'APPROVED', 'DENIED', 'USED')),
    wrong         int not null default 0,
    created_at    timestamptz not null default now(),
    expires_at    timestamptz not null
);
create index if not exists tg_challenges_tg_idx on public.tg_challenges(tg_user_id, created_at desc);
alter table public.tg_challenges enable row level security;
revoke all on public.tg_challenges from anon, authenticated;

-- ======================= helpers =======================
create or replace function public._tg_hash(p_text text)
returns text language sql immutable set search_path = public, extensions
as $$ select encode(extensions.digest(coalesce(p_text, ''), 'sha256'), 'hex') $$;

-- 4 different two-digit numbers (one is the right one), in random order
create or replace function public._tg_options(p_match int)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    a int[] := array[p_match];
    n int;
begin
    while array_length(a, 1) < 4 loop
        n := 10 + (get_byte(extensions.gen_random_bytes(1), 0) % 90);
        if not (n = any(a)) then
            a := a || n;
        end if;
    end loop;
    return (select jsonb_agg(x order by random()) from unnest(a) as x);
end;
$$;

-- uses an approved challenge ONCE. Returns the Telegram id, or null when anything does not match.
create or replace function public._tg_consume(p_phone text, p_purpose text, p_device_hash text,
                                              p_id uuid, p_verifier text)
returns bigint language plpgsql security definer set search_path = public, extensions
as $$
declare
    c tg_challenges%rowtype;
begin
    if p_id is null or p_verifier is null or p_verifier !~ '^[A-Za-z0-9_-]{32,128}$' then
        return null;
    end if;
    select * into c from tg_challenges where id = p_id for update;
    if not found then
        return null;
    end if;
    if c.status <> 'APPROVED' or c.expires_at <= now() or c.tg_user_id is null
       or c.phone <> p_phone or c.purpose <> p_purpose
       or c.device_hash is distinct from p_device_hash
       or c.verifier_hash <> _tg_hash(p_verifier) then
        return null;
    end if;
    update tg_challenges set status = 'USED' where id = c.id;
    return c.tg_user_id;
end;
$$;

-- ======================= called by the app =======================
create or replace function public.tg_start(p_phone text, p_purpose text, p_device_id text,
                                           p_verifier_hash text, p_device_label text default null)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_bot text := ltrim(btrim(_setting('tg_bot_username', '')), '@');
    v_dev text;
    v_ip text := _client_ip();
    v_id uuid := gen_random_uuid();
    v_nonce text := encode(extensions.gen_random_bytes(24), 'hex');   -- 48 chars, allowed in a t.me start link
    b bytea := extensions.gen_random_bytes(2);
    v_match int;
    v_min int := _setting_int('tg_challenge_minutes', 10);
begin
    if not _setting_bool('tg_enabled', false) or v_bot = '' then
        return jsonb_build_object('error', 'TG_DISABLED');
    end if;
    if p_phone is null or p_phone !~ '^01[0-9]{9}$' then
        return jsonb_build_object('error', 'BAD_PHONE');
    end if;
    if coalesce(p_purpose, '') not in ('SIGNUP', 'LOGIN') then
        return jsonb_build_object('error', 'BAD_REQUEST');
    end if;
    if p_device_id is null or p_device_id !~ '^[A-Za-z0-9_-]{16,128}$' then
        return jsonb_build_object('error', 'BAD_DEVICE');
    end if;
    if p_verifier_hash is null or p_verifier_hash !~ '^[0-9a-f]{64}$' then
        return jsonb_build_object('error', 'BAD_REQUEST');
    end if;
    v_dev := _tg_hash(p_device_id);

    if not _rate_hit('tgstart:p:' || p_phone, _setting_int('rate_tg_start', 5), 600)
       or not _rate_hit('tgstart:d:' || v_dev, _setting_int('rate_tg_start', 5) * 3, 600)
       or (v_ip is not null and not _rate_hit('tgstart:i:' || v_ip, 60, 600)) then
        perform _sec_log(p_phone, 'TG_RATE_LIMIT', v_dev);
        return jsonb_build_object('error', 'RATE_LIMIT');
    end if;

    if p_purpose = 'SIGNUP' and exists (select 1 from users where phone = p_phone) then
        return jsonb_build_object('error', 'TAKEN');
    end if;

    v_match := 10 + ((get_byte(b, 0) * 256 + get_byte(b, 1)) % 90);
    -- a new request replaces the open ones of the same phone + device + purpose
    update tg_challenges set status = 'DENIED'
    where phone = p_phone and device_hash = v_dev and purpose = p_purpose
      and status in ('PENDING', 'PHONE_OK');
    insert into tg_challenges (id, phone, purpose, device_hash, device_label, verifier_hash, nonce_hash,
                               match_no, expires_at)
    values (v_id, p_phone, p_purpose, v_dev, left(nullif(btrim(coalesce(p_device_label, '')), ''), 40),
            p_verifier_hash, _tg_hash(v_nonce), v_match, now() + make_interval(mins => v_min));
    perform _sec_log(p_phone, 'TG_START', v_dev, jsonb_build_object('purpose', p_purpose));
    if random() < 0.02 then
        delete from tg_challenges where expires_at < now() - interval '1 day';
    end if;
    return jsonb_build_object('ok', true, 'challenge_id', v_id, 'match_no', v_match,
                              'link', 'https://t.me/' || v_bot || '?start=' || v_nonce, 'ttl', v_min * 60);
end;
$$;

create or replace function public.tg_poll(p_challenge uuid, p_verifier text)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    c tg_challenges%rowtype;
begin
    if p_challenge is null or p_verifier is null or p_verifier !~ '^[A-Za-z0-9_-]{32,128}$' then
        return jsonb_build_object('error', 'BAD_REQUEST');
    end if;
    if not _rate_hit('tgpoll:' || p_challenge::text, 400, 600) then
        return jsonb_build_object('error', 'RATE_LIMIT');
    end if;
    select * into c from tg_challenges where id = p_challenge;
    -- a wrong verifier looks exactly like an unknown challenge
    if not found or c.verifier_hash <> _tg_hash(p_verifier) then
        return jsonb_build_object('status', 'EXPIRED');
    end if;
    if c.expires_at <= now() and c.status <> 'USED' then
        return jsonb_build_object('status', 'EXPIRED');
    end if;
    return jsonb_build_object('status', c.status);
end;
$$;

-- ======================= called ONLY by the bot (service_role key) =======================
create or replace function public.tg_bot_start(p_nonce text, p_tg_id bigint)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    c tg_challenges%rowtype;
    l telegram_links%rowtype;
begin
    if p_nonce is null or p_nonce !~ '^[0-9a-f]{48}$' or p_tg_id is null then
        return jsonb_build_object('error', 'INVALID');
    end if;
    select * into c from tg_challenges where nonce_hash = _tg_hash(p_nonce) for update;
    if not found or c.expires_at <= now() or c.status not in ('PENDING', 'PHONE_OK') then
        return jsonb_build_object('error', 'INVALID');
    end if;
    -- the first Telegram account that opens the link owns the challenge
    if c.tg_user_id is not null and c.tg_user_id <> p_tg_id then
        return jsonb_build_object('error', 'INVALID');
    end if;

    select * into l from telegram_links where phone = c.phone;
    if found then
        if l.tg_user_id <> p_tg_id then
            update tg_challenges set status = 'DENIED' where id = c.id;
            perform _sec_log(c.phone, 'TG_OTHER_ACCOUNT', c.device_hash);
            return jsonb_build_object('error', 'OTHER_ACCOUNT');
        end if;
        -- already linked to this very Telegram account: the phone is known, go straight to the number
        update tg_challenges set tg_user_id = p_tg_id, status = 'PHONE_OK' where id = c.id;
        return jsonb_build_object('state', 'PICK', 'challenge_id', c.id, 'device_label', c.device_label,
                                  'purpose', c.purpose, 'options', _tg_options(c.match_no));
    end if;

    if exists (select 1 from telegram_links where tg_user_id = p_tg_id) then
        update tg_challenges set status = 'DENIED' where id = c.id;
        return jsonb_build_object('error', 'TG_USED');
    end if;
    update tg_challenges set tg_user_id = p_tg_id where id = c.id;
    return jsonb_build_object('state', 'CONTACT');
end;
$$;

create or replace function public.tg_bot_contact(p_tg_id bigint, p_contact_user_id bigint, p_phone text)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    c tg_challenges%rowtype;
    v_digits text := regexp_replace(coalesce(p_phone, ''), '[^0-9]', '', 'g');
begin
    -- a contact card of somebody else (forwarded or picked from the address book) proves nothing
    if p_tg_id is null or p_contact_user_id is null or p_contact_user_id <> p_tg_id then
        return jsonb_build_object('error', 'NOT_OWN_CONTACT');
    end if;
    select * into c from tg_challenges
    where tg_user_id = p_tg_id and status = 'PENDING' and expires_at > now()
    order by created_at desc limit 1
    for update;
    if not found then
        return jsonb_build_object('error', 'NO_REQUEST');
    end if;
    -- +888 numbers are anonymous Telegram numbers (not a SIM); the phone must be the typed one: 01xxxxxxxxx = 20 1xxxxxxxxx
    if v_digits like '888%' or v_digits <> '20' || substr(c.phone, 2) then
        update tg_challenges set status = 'DENIED' where id = c.id;
        perform _sec_log(c.phone, 'TG_PHONE_MISMATCH', c.device_hash);
        return jsonb_build_object('error', 'PHONE_MISMATCH');
    end if;
    update tg_challenges set status = 'PHONE_OK' where id = c.id;
    return jsonb_build_object('state', 'PICK', 'challenge_id', c.id, 'device_label', c.device_label,
                              'purpose', c.purpose, 'options', _tg_options(c.match_no));
end;
$$;

-- ONE try: a wrong number cancels the request (a random tap gets through 1 time in 4)
create or replace function public.tg_bot_pick(p_id uuid, p_tg_id bigint, p_pick int)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    c tg_challenges%rowtype;
begin
    select * into c from tg_challenges where id = p_id for update;
    if not found or c.status <> 'PHONE_OK' or c.tg_user_id is distinct from p_tg_id or c.expires_at <= now() then
        return jsonb_build_object('result', 'INVALID');
    end if;
    if p_pick = c.match_no then
        update tg_challenges set status = 'APPROVED' where id = c.id;
        perform _sec_log(c.phone, 'TG_APPROVED', c.device_hash, jsonb_build_object('purpose', c.purpose));
        return jsonb_build_object('result', 'APPROVED');
    end if;
    update tg_challenges set status = 'DENIED', wrong = 1 where id = c.id;
    perform _sec_log(c.phone, 'TG_WRONG_NUMBER', c.device_hash);
    return jsonb_build_object('result', 'DENIED');
end;
$$;

create or replace function public.tg_bot_deny(p_id uuid, p_tg_id bigint)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    c tg_challenges%rowtype;
begin
    select * into c from tg_challenges where id = p_id for update;
    if not found or c.status not in ('PENDING', 'PHONE_OK') or c.tg_user_id is distinct from p_tg_id then
        return jsonb_build_object('result', 'INVALID');
    end if;
    update tg_challenges set status = 'DENIED' where id = c.id;
    perform _sec_log(c.phone, 'TG_NOT_ME', c.device_hash);
    return jsonb_build_object('result', 'DENIED');
end;
$$;

-- ======================= sign_up with the proof =======================
drop function if exists public.sign_up(text, text, text);
create or replace function public.sign_up(p_name text, p_phone text, p_pin text, p_device_id text default null,
                                          p_tg_challenge uuid default null, p_tg_verifier text default null)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_name text := btrim(coalesce(p_name, ''));
    v_code text := _make_recovery_code();
    v_bal numeric(14,2);
    v_tg_on boolean := _setting_bool('tg_enabled', false) and _setting_bool('tg_require_signup', true);
    v_dev text;
    v_tg_id bigint;
begin
    if p_phone is null or p_phone !~ '^01[0-9]{9}$' then
        return jsonb_build_object('error', 'BAD_PHONE');
    end if;
    if p_pin is null or p_pin !~ '^[0-9]{8,12}$' then
        return jsonb_build_object('error', 'BAD_PIN');
    end if;
    if char_length(v_name) < 1 or char_length(v_name) > 60 then
        return jsonb_build_object('error', 'BAD_NAME');
    end if;
    if p_device_id is not null and p_device_id !~ '^[A-Za-z0-9_-]{16,128}$' then
        return jsonb_build_object('error', 'BAD_DEVICE');
    end if;
    if v_tg_on then
        if p_device_id is null then
            return jsonb_build_object('error', 'DEVICE_REQUIRED');
        end if;
        v_dev := _tg_hash(p_device_id);
        if exists (select 1 from users where phone = p_phone) then
            return jsonb_build_object('error', 'TAKEN');      -- checked first so the proof is not wasted
        end if;
        if p_tg_challenge is null then
            return jsonb_build_object('error', 'TG_REQUIRED');
        end if;
        v_tg_id := _tg_consume(p_phone, 'SIGNUP', v_dev, p_tg_challenge, p_tg_verifier);
        if v_tg_id is null then
            return jsonb_build_object('error', 'TG_INVALID');
        end if;
    end if;
    begin
        insert into users (phone, name, pin_hash, recovery_hash)
        values (p_phone, v_name, extensions.crypt(p_pin, extensions.gen_salt('bf')),
                extensions.crypt(v_code, extensions.gen_salt('bf')))
        returning balance into v_bal;
    exception when unique_violation then
        return jsonb_build_object('error', 'TAKEN');   -- the phone was used before, even by a deleted account
    end;
    perform _ledger_adjust(p_phone, v_bal, v_bal, 'OPENING');   -- the starting balance is in the ledger too
    if v_tg_id is not null then
        insert into telegram_links (phone, tg_user_id) values (p_phone, v_tg_id) on conflict do nothing;
        -- the phone that just proved itself is the first trusted device
        insert into devices (phone, device_hash) values (p_phone, v_dev) on conflict do nothing;
        perform _sec_log(p_phone, 'TG_LINKED', v_dev);
    end if;
    -- the code is shown to the user once; the database keeps only its hash
    return jsonb_build_object('ok', true,
        'recovery_code', substr(v_code, 1, 4) || '-' || substr(v_code, 5, 4) || '-' || substr(v_code, 9, 4));
end;
$$;

-- ======================= sign_in with Telegram approval =======================
drop function if exists public.sign_in(text, text, text, text, text);

create or replace function public.sign_in(p_phone text, p_pin text, p_device_id text default null,
                                          p_otp text default null, p_device_label text default null,
                                          p_tg_challenge uuid default null, p_tg_verifier text default null)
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
    v_tg_on boolean := _setting_bool('tg_enabled', false) and _setting_bool('tg_require_login', true);
    v_tg_linked boolean;
    v_tg_id bigint;
begin
    if p_device_id is not null and p_device_id !~ '^[A-Za-z0-9_-]{16,128}$' then
        return jsonb_build_object('error', 'BAD_DEVICE');
    end if;
    v_dev := case when p_device_id is null then null
                  else encode(extensions.digest(p_device_id, 'sha256'), 'hex') end;
    -- with Telegram on, an app that sends no device id could skip the approval, so it is refused
    if v_dev is null and (v_tg_on or _setting_bool('require_device', false)) then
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
            select exists (select 1 from telegram_links where phone = p_phone) into v_tg_linked;
            if v_tg_on and (v_trusted > 0 or v_tg_linked) then
                -- Telegram approval (phone checked by the bot + number matching) replaces the SMS code
                if p_tg_challenge is null then
                    perform _sec_log(p_phone, 'NEW_DEVICE_TG', v_dev);
                    return jsonb_build_object('error', 'TG_REQUIRED');
                end if;
                v_tg_id := _tg_consume(p_phone, 'LOGIN', v_dev, p_tg_challenge, p_tg_verifier);
                if v_tg_id is null then
                    perform _sec_log(p_phone, 'DEVICE_TG_FAIL', v_dev);
                    return jsonb_build_object('error', 'TG_INVALID');
                end if;
                insert into telegram_links (phone, tg_user_id) values (p_phone, v_tg_id) on conflict do nothing;
            elsif v_trusted > 0 then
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

-- ======================= permissions =======================
revoke execute on function public._tg_hash(text) from public, anon, authenticated;
revoke execute on function public._tg_options(int) from public, anon, authenticated;
revoke execute on function public._tg_consume(text, text, text, uuid, text) from public, anon, authenticated;

revoke execute on function public.tg_bot_start(text, bigint) from public, anon, authenticated;
revoke execute on function public.tg_bot_contact(bigint, bigint, text) from public, anon, authenticated;
revoke execute on function public.tg_bot_pick(uuid, bigint, int) from public, anon, authenticated;
revoke execute on function public.tg_bot_deny(uuid, bigint) from public, anon, authenticated;
grant execute on function public.tg_bot_start(text, bigint) to service_role;
grant execute on function public.tg_bot_contact(bigint, bigint, text) to service_role;
grant execute on function public.tg_bot_pick(uuid, bigint, int) to service_role;
grant execute on function public.tg_bot_deny(uuid, bigint) to service_role;
