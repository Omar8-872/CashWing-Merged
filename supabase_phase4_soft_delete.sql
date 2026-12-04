-- =====================================================================
-- CashWing  PHASE 4  (soft account deletion: gone for the user, kept on the server)
-- Run AFTER supabase.sql, supabase_phase2a.sql and supabase_phase3_telegram.sql. Run THIS FILE LAST,
-- and again after any re-run of those files (they re-create the old delete_account / get_state / sign_up).
-- Safe to run more than once.
--
-- How it works
--   * delete_account() no longer erases anything. It switches the account off (as before), writes a
--     snapshot row in account_deletions, and moves the owner's favorites + notifications to archive tables.
--     Transactions, the ledger and the security log are never touched.
--   * The same phone can sign up again. The same users row is reused (so every old transaction still
--     points at the same phone), but it starts clean: new name/PIN/recovery code, balance 20000 and
--     view_from = now. incarnation goes up by 1.
--   * get_state() only returns what happened since view_from, so the app looks like a brand new account.
--   * Daily limits, fraud rules and anything else that reads transactions still see the whole history.
--   * Support can read everything through admin_account_history(phone) (service_role only).
-- =====================================================================

insert into public.app_settings (key, value) values
    ('reopen_cooldown_hours', '0')     -- hours a deleted phone must wait before it can sign up again (0 = no wait)
on conflict (key) do nothing;

-- ======================= columns =======================
alter table public.users
    add column if not exists deleted_at  timestamptz,                -- null = never deleted / currently open
    add column if not exists incarnation int not null default 0,     -- 0 = first account on this phone, 1 = after the first re-sign-up...
    add column if not exists view_from   timestamptz;                -- the app shows nothing older than this (null = everything)

-- ======================= archive tables (no foreign keys: they must survive anything) =======================
create table if not exists public.account_deletions (
    id                  bigserial primary key,
    phone               text not null,
    incarnation         int  not null,
    name                text,
    balance_at_deletion numeric(14,2) not null default 0,
    tg_user_id          bigint,
    device_hash         text,
    ip                  text,
    deleted_at          timestamptz not null default now(),
    reopened_at         timestamptz
);
create index if not exists account_deletions_phone_idx on public.account_deletions(phone, id desc);

create table if not exists public.archived_favorites (
    owner       text not null,
    fav_phone   text not null,
    alias       text not null,
    created_at  timestamptz,
    incarnation int not null,
    archived_at timestamptz not null default now()
);
create index if not exists archived_favorites_owner_idx on public.archived_favorites(owner);

create table if not exists public.archived_notifications (
    id          bigint not null,
    phone       text not null,
    type        text,
    kind        text,
    amount      numeric(14,2),
    other       text,
    extra       text,
    created_at  bigint,
    is_read     boolean,
    incarnation int not null,
    archived_at timestamptz not null default now()
);
create index if not exists archived_notifications_phone_idx on public.archived_notifications(phone);

alter table public.account_deletions      enable row level security;
alter table public.archived_favorites     enable row level security;
alter table public.archived_notifications enable row level security;
revoke all on public.account_deletions, public.archived_favorites, public.archived_notifications from anon, authenticated;
revoke all on sequence public.account_deletions_id_seq from anon, authenticated;

-- ======================= delete_account =======================
-- Needs a valid session and the PIN. Nothing is erased: the account is switched off and archived.
create or replace function public.delete_account(p_phone text, p_token text, p_pin text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    r jsonb;
    v_user users%rowtype;
    v_dev text;
    v_tg bigint;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    r := _check_pin(p_phone, p_pin);
    if r->>'result' <> 'OK' then
        return (r - 'result') || jsonb_build_object('error', r->>'result');
    end if;

    select * into v_user from users where phone = p_phone;          -- the row is locked by _check_pin
    begin
        select device_hash into v_dev from sessions where token = p_token::uuid;
    exception when others then
        v_dev := null;
    end;
    select tg_user_id into v_tg from telegram_links where phone = p_phone;

    insert into account_deletions (phone, incarnation, name, balance_at_deletion, tg_user_id, device_hash, ip)
    values (p_phone, v_user.incarnation, v_user.name, v_user.balance, v_tg, v_dev, _client_ip());

    insert into archived_favorites (owner, fav_phone, alias, created_at, incarnation)
    select owner, fav_phone, alias, created_at, v_user.incarnation from favorites where owner = p_phone;
    delete from favorites where owner = p_phone;

    insert into archived_notifications (id, phone, type, kind, amount, other, extra, created_at, is_read, incarnation)
    select id, phone, type, kind, amount, other, extra, created_at, is_read, v_user.incarnation
    from notifications where phone = p_phone;
    delete from notifications where phone = p_phone;

    -- same as before: switched off, balance closed in the ledger, no PIN and no recovery code
    update users
    set active = false, balance = 0, pin_hash = null, recovery_hash = null,
        failed = 0, locked_until = null, deleted_at = now()
    where phone = p_phone;
    if v_user.balance > 0 then
        perform _ledger_adjust(p_phone, -v_user.balance, 0, 'CLOSING');
    end if;
    delete from sessions where phone = p_phone;
    delete from qr_challenges where phone = p_phone;

    perform _sec_log(p_phone, 'ACCOUNT_DELETED', v_dev,
                     jsonb_build_object('balance', v_user.balance, 'incarnation', v_user.incarnation));
    return jsonb_build_object('ok', true);
end;
$$;

-- ======================= sign_up (a deleted phone can start again) =======================
drop function if exists public.sign_up(text, text, text);
create or replace function public.sign_up(p_name text, p_phone text, p_pin text, p_device_id text default null,
                                          p_tg_challenge uuid default null, p_tg_verifier text default null)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_name text := btrim(coalesce(p_name, ''));
    v_code text := _make_recovery_code();
    v_bal numeric(14,2) := 20000;                    -- the starting balance (same as the column default)
    v_tg_on boolean := _setting_bool('tg_enabled', false) and _setting_bool('tg_require_signup', true);
    v_dev text;
    v_tg_id bigint;
    v_old users%rowtype;
    v_reopen boolean := false;
    v_wait int;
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

    -- an open (or admin-disabled) account keeps the phone; only an account the USER deleted can be reopened
    select * into v_old from users where phone = p_phone for update;
    if found then
        if v_old.deleted_at is null then
            return jsonb_build_object('error', 'TAKEN');
        end if;
        v_reopen := true;
        v_wait := ceil(extract(epoch from (v_old.deleted_at
                       + make_interval(hours => _setting_int('reopen_cooldown_hours', 0)) - now())) / 3600)::int;
        if v_wait > 0 then
            return jsonb_build_object('error', 'REOPEN_WAIT', 'hours', v_wait);
        end if;
    end if;

    if v_tg_on then
        if p_device_id is null then
            return jsonb_build_object('error', 'DEVICE_REQUIRED');
        end if;
        v_dev := _tg_hash(p_device_id);
        if p_tg_challenge is null then
            return jsonb_build_object('error', 'TG_REQUIRED');
        end if;
        v_tg_id := _tg_consume(p_phone, 'SIGNUP', v_dev, p_tg_challenge, p_tg_verifier);
        if v_tg_id is null then
            return jsonb_build_object('error', 'TG_INVALID');
        end if;
    end if;

    if v_reopen then
        -- same row, clean start. The old transactions stay in the database and still belong to this phone.
        update users
        set name = v_name, balance = v_bal, active = true,
            pin_hash = extensions.crypt(p_pin, extensions.gen_salt('bf')),
            recovery_hash = extensions.crypt(v_code, extensions.gen_salt('bf')),
            failed = 0, locked_until = null, recovery_failed = 0, recovery_locked_until = null,
            deleted_at = null, incarnation = incarnation + 1, view_from = clock_timestamp()
        where phone = p_phone;
        -- trust is not inherited: old devices and the old Telegram link are forgotten
        delete from devices where phone = p_phone;
        delete from telegram_links where phone = p_phone;
        update account_deletions set reopened_at = now()
        where id = (select max(id) from account_deletions where phone = p_phone and reopened_at is null);
    else
        begin
            insert into users (phone, name, pin_hash, recovery_hash)
            values (p_phone, v_name, extensions.crypt(p_pin, extensions.gen_salt('bf')),
                    extensions.crypt(v_code, extensions.gen_salt('bf')));
        exception when unique_violation then
            return jsonb_build_object('error', 'TAKEN');
        end;
    end if;
    perform _ledger_adjust(p_phone, v_bal, v_bal, 'OPENING');   -- the starting balance is in the ledger too

    if v_tg_id is not null then
        insert into telegram_links (phone, tg_user_id) values (p_phone, v_tg_id) on conflict do nothing;
        -- the phone that just proved itself is the first trusted device
        insert into devices (phone, device_hash) values (p_phone, v_dev) on conflict do nothing;
        perform _sec_log(p_phone, 'TG_LINKED', v_dev);
    end if;
    if v_reopen then
        perform _sec_log(p_phone, 'ACCOUNT_REOPENED', v_dev);
    end if;
    -- the code is shown to the user once; the database keeps only its hash
    return jsonb_build_object('ok', true,
        'recovery_code', substr(v_code, 1, 4) || '-' || substr(v_code, 5, 4) || '-' || substr(v_code, 9, 4));
end;
$$;

-- ======================= get_state (only what happened since view_from) =======================
create or replace function public.get_state(p_phone text, p_token text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_user users%rowtype;
    v_from bigint;
    v_txs jsonb;
    v_people jsonb;
    v_favs jsonb;
    v_unread int;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    select * into v_user from users where phone = p_phone;
    v_from := coalesce((extract(epoch from v_user.view_from) * 1000)::bigint, 0);

    select coalesce(jsonb_agg(jsonb_build_object(
               'ts', t.ts, 'sender', t.sender, 'receiver', t.receiver,
               'amount', t.amount, 'status', t.status) order by t.ts desc), '[]'::jsonb)
    into v_txs
    from (select * from transactions
          where (sender = p_phone or receiver = p_phone) and ts >= v_from
          order by ts desc limit 500) t;

    select coalesce(jsonb_agg(jsonb_build_object('phone', u.phone, 'name', u.name, 'active', u.active)), '[]'::jsonb)
    into v_people
    from users u
    where u.phone <> p_phone
      and exists (select 1 from transactions t
                  where t.ts >= v_from
                    and ((t.sender = p_phone and t.receiver = u.phone)
                      or (t.receiver = p_phone and t.sender = u.phone)));

    select coalesce(jsonb_agg(jsonb_build_object('phone', f.fav_phone, 'alias', f.alias)
                              order by lower(f.alias)), '[]'::jsonb)
    into v_favs
    from favorites f where f.owner = p_phone;

    select count(*) into v_unread from notifications where phone = p_phone and not is_read;

    return jsonb_build_object('ok', true, 'name', v_user.name, 'balance', v_user.balance,
                              'active', v_user.active, 'transactions', v_txs, 'people', v_people,
                              'favorites', v_favs, 'unread', v_unread,
                              'epoch', v_user.incarnation);     -- the app drops its local copy when this changes
end;
$$;

-- ======================= support view: everything, for every incarnation =======================
create or replace function public.admin_account_history(p_phone text, p_limit int default 2000)
returns jsonb
language plpgsql stable security definer set search_path = public, extensions
as $$
declare
    v_lim int := least(greatest(coalesce(p_limit, 2000), 1), 20000);
begin
    return jsonb_build_object(
        'account', (select jsonb_build_object('phone', phone, 'name', name, 'balance', balance, 'active', active,
                                              'incarnation', incarnation, 'deleted_at', deleted_at,
                                              'view_from', view_from, 'created_at', created_at)
                    from users where phone = p_phone),
        'deletions', coalesce((select jsonb_agg(to_jsonb(d) order by d.id) from account_deletions d
                               where d.phone = p_phone), '[]'::jsonb),
        'transactions', coalesce((select jsonb_agg(to_jsonb(t) order by t.ts desc)
                                  from (select ts, sender, receiver, amount, status from transactions
                                        where sender = p_phone or receiver = p_phone
                                        order by ts desc limit v_lim) t), '[]'::jsonb),
        'ledger', coalesce((select jsonb_agg(to_jsonb(l) order by l.id desc)
                            from (select id, kind, amount, balance_after, tx_id, created_at from ledger_entries
                                  where account = p_phone order by id desc limit v_lim) l), '[]'::jsonb),
        'security', coalesce((select jsonb_agg(to_jsonb(s) order by s.id desc)
                              from (select id, event, device_hash, ip, detail, created_at from security_log
                                    where phone = left(p_phone, 20) order by id desc limit 500) s), '[]'::jsonb),
        'archived_favorites', coalesce((select jsonb_agg(to_jsonb(f)) from archived_favorites f
                                        where f.owner = p_phone), '[]'::jsonb),
        'archived_notifications', coalesce((select jsonb_agg(to_jsonb(n) order by n.id desc)
                                            from (select * from archived_notifications
                                                  where phone = p_phone order by id desc limit 500) n), '[]'::jsonb));
end;
$$;
revoke execute on function public.admin_account_history(text, int) from public, anon, authenticated;
grant execute on function public.admin_account_history(text, int) to service_role;

-- make the new functions visible to the API right now
notify pgrst, 'reload schema';

-- ----------------------------------------------------------------------------------------------
-- OPTIONAL, run by hand once if you want accounts deleted with the OLD delete_account (before this phase)
-- to be reopenable too. Old deletions have active = false and no PIN; an account an admin disabled
-- normally still has its PIN, so this does not touch those. Check the SELECT first.
--   select phone, name, created_at from public.users where not active and pin_hash is null and deleted_at is null;
--   update public.users set deleted_at = now() where not active and pin_hash is null and deleted_at is null;
-- ----------------------------------------------------------------------------------------------
