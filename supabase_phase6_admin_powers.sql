-- =====================================================================
-- CashWing  PHASE 6  (admin powers: freeze / unfreeze an account, force sign-out)
-- Run AFTER supabase_phase5_admin.sql (run it last, and again after any re-run of earlier files).
-- Safe to run more than once.
--
-- FREEZE  : the account can still sign in and look, but NO money moves in or out, and it cannot be deleted.
--           Enforced by a database trigger on users.balance, so it holds for every transfer path (QR, favorites,
--           retries, parallel requests), not just where the app checks.
--           A frozen account that was already deleted cannot be registered again (REOPEN_BLOCKED): this is how
--           you ban a fraudster's number from coming back.
-- UNFREEZE: lifts it.
-- SIGNOUT : closes every session of that account.
-- Only the owner account (admin_users, see phase 5) can do this; every action needs a valid session + the PIN again,
-- is rate limited, and is written to the security log. An admin account itself can never be a target.
-- =====================================================================

alter table public.users
    add column if not exists frozen_at     timestamptz,
    add column if not exists frozen_reason text;

create or replace function public._frozen_guard()
returns trigger language plpgsql security definer set search_path = public, extensions
as $$
begin
    if old.frozen_at is not null then
        if old.deleted_at is not null and new.deleted_at is null then
            raise exception 'REOPEN_BLOCKED';            -- sign_up() on a frozen, deleted number
        elsif new.balance < old.balance then
            raise exception 'ACCOUNT_FROZEN';            -- money going out (or closing the account)
        elsif new.balance > old.balance then
            raise exception 'RECEIVER_UNAVAILABLE';      -- money coming in
        elsif new.deleted_at is distinct from old.deleted_at then
            raise exception 'ACCOUNT_FROZEN';
        end if;
    end if;
    return new;
end;
$$;
drop trigger if exists users_frozen_guard on public.users;
create trigger users_frozen_guard before update on public.users
    for each row execute function public._frozen_guard();

-- the app checks the receiver before the confirm screen: a frozen receiver is refused there with a clear answer
create or replace function public.check_receiver(p_phone text, p_token text, p_receiver text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_name text;
    v_frozen timestamptz;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    select name, frozen_at into v_name, v_frozen from users where phone = p_receiver and active;
    if not found then
        return jsonb_build_object('error', 'NOT_FOUND');
    end if;
    if v_frozen is not null then
        return jsonb_build_object('error', 'RECEIVER_UNAVAILABLE');
    end if;
    return jsonb_build_object('ok', true, 'name', v_name);
end;
$$;

-- lookup now also says whether the account is frozen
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
        perform _sec_log('__PROBE__', 'ADMIN_PROBE', null, jsonb_build_object('who', p_phone));
        return jsonb_build_object('error', 'AUTH');
    end if;
    if not _rate_hit('admin:' || p_phone, 30, 600) then
        return jsonb_build_object('error', 'RATE_LIMIT');
    end if;
    r := _check_pin(p_phone, p_pin);
    if r->>'result' <> 'OK' then
        return (r - 'result') || jsonb_build_object('error', r->>'result');
    end if;
    if p_target is null or p_target !~ '^01[0-9]{9}$' then
        return jsonb_build_object('error', 'BAD_PHONE');
    end if;
    perform _sec_log(p_phone, 'ADMIN_LOOKUP', null, jsonb_build_object('target', p_target));
    return admin_account_history(p_target, 200)
           || jsonb_build_object('ok', true,
                'frozen', coalesce((select frozen_at is not null from users where phone = p_target), false),
                'frozen_reason', (select frozen_reason from users where phone = p_target));
end;
$$;

-- one entry point for the three actions
create or replace function public.admin_action(p_phone text, p_token text, p_pin text,
                                               p_action text, p_target text, p_reason text default null)
returns jsonb language plpgsql security definer set search_path = public, extensions
as $$
declare
    r jsonb;
    v_reason text := left(btrim(coalesce(p_reason, '')), 200);
    v_act text := upper(coalesce(p_action, ''));
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    if not _is_admin(p_phone) then
        perform _sec_log('__PROBE__', 'ADMIN_PROBE', null, jsonb_build_object('who', p_phone, 'action', left(v_act, 20)));
        return jsonb_build_object('error', 'AUTH');
    end if;
    if not _rate_hit('admin:' || p_phone, 30, 600) then
        return jsonb_build_object('error', 'RATE_LIMIT');
    end if;
    r := _check_pin(p_phone, p_pin);
    if r->>'result' <> 'OK' then
        return (r - 'result') || jsonb_build_object('error', r->>'result');
    end if;
    if p_target is null or p_target !~ '^01[0-9]{9}$' then
        return jsonb_build_object('error', 'BAD_PHONE');
    end if;
    if v_act not in ('FREEZE', 'UNFREEZE', 'SIGNOUT') then
        return jsonb_build_object('error', 'BAD_ACTION');
    end if;
    if _is_admin(p_target) then
        return jsonb_build_object('error', 'BAD_TARGET');          -- the admin account is never a target
    end if;
    perform 1 from users where phone = p_target for update;
    if not found then
        return jsonb_build_object('error', 'NOT_FOUND');
    end if;

    if v_act = 'FREEZE' then
        update users set frozen_at = coalesce(frozen_at, now()), frozen_reason = nullif(v_reason, '')
        where phone = p_target;
        perform _sec_log(p_target, 'ACCOUNT_FROZEN');
    elsif v_act = 'UNFREEZE' then
        update users set frozen_at = null, frozen_reason = null where phone = p_target;
        perform _sec_log(p_target, 'ACCOUNT_UNFROZEN');
    else
        delete from sessions where phone = p_target;
        delete from qr_challenges where phone = p_target;
        perform _sec_log(p_target, 'SESSIONS_CLOSED');
    end if;
    perform _sec_log(p_phone, 'ADMIN_' || v_act, null, jsonb_build_object('target', p_target, 'reason', v_reason));

    return admin_account_history(p_target, 200)
           || jsonb_build_object('ok', true, 'action', v_act,
                'frozen', coalesce((select frozen_at is not null from users where phone = p_target), false),
                'frozen_reason', (select frozen_reason from users where phone = p_target));
end;
$$;

notify pgrst, 'reload schema';
