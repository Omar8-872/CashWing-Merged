-- =====================================================================
-- CashWing  PHASE 5  (in-app admin / customer-support account)
-- Run AFTER supabase_phase4_soft_delete.sql (run it last, and again after any re-run of earlier files).
-- Safe to run more than once.
--
-- An admin is a normal account whose phone is listed in admin_users. The list lives only on the server
-- (no policy, no grant: the app cannot read or change it). An admin can look up any account's full history
-- (all incarnations, all transactions, ledger, security log). Every lookup:
--   * needs a valid session AND the admin's PIN again,
--   * is rate limited,
--   * is written to the append-only security_log as ADMIN_LOOKUP.
-- Only ONE admin can ever exist (the owner's number, enforced by the database). Nobody else sees the panel,
-- gets an admin error message, or finds a trace of it in their own security log or notifications.
-- It cannot move money or change anything. An admin account cannot be deleted (otherwise the number could be
-- re-registered by someone else and inherit the admin rights).
-- =====================================================================

create table if not exists public.admin_users (
    phone      text primary key references public.users(phone) on delete cascade,
    note       text,
    created_at timestamptz not null default now()
);
alter table public.admin_users enable row level security;
revoke all on public.admin_users from anon, authenticated;

-- ONE admin only, and only the owner's number: the database itself refuses any other row.
-- (To ever change it, you must drop these two constraints yourself in the Supabase SQL editor.)
delete from public.admin_users where phone <> '01011475826';
alter table public.admin_users drop constraint if exists admin_only_owner;
alter table public.admin_users add constraint admin_only_owner check (phone = '01011475826');
create unique index if not exists admin_users_single on public.admin_users ((true));

-- the owner: only if this number is ALREADY registered (register it yourself first, in the app)
insert into public.admin_users (phone, note)
select phone, 'owner / customer support' from public.users where phone = '01011475826' and active
on conflict (phone) do nothing;

create or replace function public._is_admin(p_phone text)
returns boolean language sql stable security definer set search_path = public, extensions
as $$
    select exists (select 1 from admin_users a join users u on u.phone = a.phone
                   where a.phone = p_phone and u.active and u.deleted_at is null);
$$;
revoke execute on function public._is_admin(text) from public, anon, authenticated;

-- an admin account cannot be deleted
create or replace function public._admin_not_deletable()
returns trigger language plpgsql security definer set search_path = public, extensions
as $$
begin
    if new.deleted_at is not null and old.deleted_at is null
       and exists (select 1 from admin_users where phone = new.phone) then
        raise exception 'ADMIN_ACCOUNT';
    end if;
    return new;
end;
$$;
drop trigger if exists users_admin_not_deletable on public.users;
create trigger users_admin_not_deletable before update of deleted_at on public.users
    for each row execute function public._admin_not_deletable();

-- the app asks this to decide whether to show the support screen (no PIN: it only returns true/false)
create or replace function public.is_admin(p_phone text, p_token text)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    return jsonb_build_object('ok', true, 'admin', _is_admin(p_phone));
end;
$$;

create or replace function public.admin_lookup(p_phone text, p_token text, p_pin text, p_target text)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    r jsonb;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    if not _is_admin(p_phone) then
        -- a normal user learns nothing: same answer as a dead session, and the attempt is NOT written to their own
        -- security log (they can read that list); it goes under a private key only the owner can query.
        perform _sec_log('__PROBE__', 'ADMIN_PROBE', null, jsonb_build_object('who', p_phone));
        return jsonb_build_object('error', 'AUTH');
    end if;
    if not _rate_hit('admin:' || p_phone, 30, 600) then
        return jsonb_build_object('error', 'RATE_LIMIT');
    end if;
    r := _check_pin(p_phone, p_pin);                       -- the PIN again, every time
    if r->>'result' <> 'OK' then
        return (r - 'result') || jsonb_build_object('error', r->>'result');
    end if;
    if p_target is null or p_target !~ '^01[0-9]{9}$' then
        return jsonb_build_object('error', 'BAD_PHONE');
    end if;
    perform _sec_log(p_phone, 'ADMIN_LOOKUP', null, jsonb_build_object('target', p_target));
    return admin_account_history(p_target, 200) || jsonb_build_object('ok', true);
end;
$$;

notify pgrst, 'reload schema';
