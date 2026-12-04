-- CashWing database for Supabase.
-- Paste ALL of this in Supabase -> SQL Editor -> New query -> Run. It is safe to run again.
--
-- Security idea: the app can NOT read or change the tables. It can only call the functions below.
-- The functions check the PIN / session, count wrong attempts, and move the money inside one
-- database transaction, so a modified app cannot cheat.
--
-- Financial core (v2):
--   * ledger_entries: double-entry, append-only. Every money movement is a group of entries whose sum is 0.
--     A balance in users.balance must always equal the sum of that account's entries (see reconcile()).
--   * transfer() takes an optional p_request_id (idempotency key): sending the same request again
--     returns the first result and never moves money twice.
--   * transfer() locks only the two accounts involved (always in the same order, so no deadlock),
--     instead of one global lock, so unrelated transfers run in parallel.
--   * daily outgoing limit per account (c_daily_limit inside transfer()).

create extension if not exists pgcrypto with schema extensions;

-- ======================= tables =======================

create table if not exists public.users (
    phone        text primary key,
    name         text not null,
    balance      numeric(14,2) not null default 20000 check (balance >= 0),
    active       boolean not null default true,
    pin_hash     text,                         -- bcrypt hash, never the PIN itself (null = cannot log in)
    failed       int not null default 0,       -- wrong PINs in a row
    locked_until timestamptz,
    created_at   timestamptz not null default now()
);

-- recovery code: lets the user choose a new PIN when the old one is forgotten (only a hash is stored)
alter table public.users
    add column if not exists recovery_hash text,
    add column if not exists recovery_failed int not null default 0,
    add column if not exists recovery_locked_until timestamptz;

create table if not exists public.sessions (
    token      uuid primary key default gen_random_uuid(),
    phone      text not null references public.users(phone) on delete cascade,
    created_at timestamptz not null default now()
);
create index if not exists sessions_phone_idx on public.sessions(phone);

-- Short-lived QR challenges are stored as SHA-256 hashes; raw tokens are only returned once.
create table if not exists public.qr_challenges (
    token_hash text primary key,
    phone      text not null references public.users(phone) on delete cascade,
    created_at timestamptz not null default now(),
    expires_at timestamptz not null,
    used_at    timestamptz
);
create index if not exists qr_challenges_phone_idx on public.qr_challenges(phone);

-- favorite beneficiaries (one row per owner + saved account)
create table if not exists public.favorites (
    owner      text not null references public.users(phone) on delete cascade,
    fav_phone  text not null references public.users(phone) on delete cascade,
    alias      text not null,
    created_at timestamptz not null default now(),
    primary key (owner, fav_phone)
);

-- notifications are written by the database functions themselves, so the app cannot fake them
-- type: RECEIVED / SENT / ACCOUNT / SECURITY   kind: login, failed, locked, pin, name, ...
create table if not exists public.notifications (
    id         bigserial primary key,
    phone      text not null references public.users(phone) on delete cascade,
    type       text not null check (type in ('RECEIVED', 'SENT', 'ACCOUNT', 'SECURITY')),
    kind       text not null default '',
    amount     numeric(14,2),
    other      text,                           -- the other person's phone (transfers)
    extra      text,                           -- failed: attempts left, name: the new name
    created_at bigint not null default (extract(epoch from clock_timestamp()) * 1000)::bigint,
    is_read    boolean not null default false
);
create index if not exists notifications_phone_idx on public.notifications(phone, id desc);

create table if not exists public.transactions (
    id       bigserial primary key,
    ts       bigint not null unique,           -- time in milliseconds, also used as id in the app
    sender   text not null references public.users(phone),
    receiver text not null references public.users(phone),
    amount   numeric(14,2) not null check (amount > 0),
    status   text not null check (status in ('Completed', 'Rejected'))
);
create index if not exists transactions_sender_idx on public.transactions(sender);
create index if not exists transactions_receiver_idx on public.transactions(receiver);

-- idempotency key of a completed transfer (null for old rows and for rejected attempts)
alter table public.transactions add column if not exists request_id uuid;
create unique index if not exists transactions_sender_request_uq
    on public.transactions(sender, request_id) where request_id is not null;
create index if not exists transactions_sender_ts_idx on public.transactions(sender, ts);

-- ======================= double-entry ledger =======================
-- One row = one side of a movement. The rows of one entry_group always add up to 0.
-- Rows are never changed or deleted (a correction is a new, opposite entry).
-- '__SYSTEM__' is the counter-account for money created at sign-up and removed at account deletion.
create table if not exists public.ledger_entries (
    id            bigserial primary key,
    entry_group   uuid not null,
    account       text not null,                -- a user phone, or '__SYSTEM__'
    amount        numeric(14,2) not null check (amount <> 0),   -- + credit, - debit
    balance_after numeric(14,2),                -- the account balance after this entry (null for __SYSTEM__)
    tx_id         bigint references public.transactions(id),
    kind          text not null check (kind in ('OPENING', 'TRANSFER', 'CLOSING')),
    created_at    timestamptz not null default clock_timestamp()
);
create index if not exists ledger_account_idx on public.ledger_entries(account, id);
create index if not exists ledger_group_idx on public.ledger_entries(entry_group);
create index if not exists ledger_tx_idx on public.ledger_entries(tx_id);

create or replace function public._ledger_immutable()
returns trigger language plpgsql
as $$
begin
    raise exception 'ledger_entries is append-only';
end;
$$;
drop trigger if exists ledger_no_change on public.ledger_entries;
create trigger ledger_no_change before update or delete on public.ledger_entries
    for each row execute function public._ledger_immutable();
drop trigger if exists ledger_no_truncate on public.ledger_entries;
create trigger ledger_no_truncate before truncate on public.ledger_entries
    for each statement execute function public._ledger_immutable();

-- checked when the transaction commits: the entries of every group must add up to 0
create or replace function public._ledger_group_check()
returns trigger language plpgsql
as $$
begin
    if (select coalesce(sum(amount), 0) from public.ledger_entries where entry_group = new.entry_group) <> 0 then
        raise exception 'ledger group % is not balanced', new.entry_group;
    end if;
    return null;
end;
$$;
drop trigger if exists ledger_group_balanced on public.ledger_entries;
create constraint trigger ledger_group_balanced after insert on public.ledger_entries
    deferrable initially deferred for each row execute function public._ledger_group_check();

-- the charities (same phones as Charities.java in the app); they cannot log in (pin_hash is null)
insert into public.users (phone, name, balance, active) values
    ('00000000000', 'Charity Fund', 0, true),
    ('00000000001', 'Hope Children''s Hospital', 0, true),
    ('00000000002', 'Heart Care Fund', 0, true),
    ('00000000003', 'Cancer Patients Support', 0, true),
    ('00000000004', 'Orphans Care Home', 0, true),
    ('00000000005', 'Orphan Sponsorship', 0, true),
    ('00000000006', 'Food for the Needy', 0, true),
    ('00000000007', 'Clean Water', 0, true),
    ('00000000008', 'Education Support', 0, true),
    ('00000000009', 'Elderly Care', 0, true),
    ('00000000010', 'Burns Hospital', 0, true)
on conflict (phone) do nothing;

-- ======================= lock the tables =======================

alter table public.users enable row level security;         -- no policy = nobody can use the table directly
alter table public.sessions enable row level security;
alter table public.qr_challenges enable row level security;
alter table public.transactions enable row level security;
alter table public.favorites enable row level security;
alter table public.notifications enable row level security;
alter table public.ledger_entries enable row level security;
revoke all on public.users, public.sessions, public.qr_challenges, public.transactions,
              public.favorites, public.notifications, public.ledger_entries from anon, authenticated;
revoke all on sequence public.ledger_entries_id_seq from anon, authenticated;
revoke all on sequence public.notifications_id_seq from anon, authenticated;
revoke all on sequence public.transactions_id_seq from anon, authenticated;

-- ======================= private helpers (the app cannot call these) =======================

create or replace function public._session_ok(p_phone text, p_token text)
returns boolean
language plpgsql security definer set search_path = public, extensions
as $$
begin
    return exists (
        select 1
        from sessions s join users u on u.phone = s.phone
        where s.token = p_token::uuid
          and s.phone = p_phone
          and u.active
          and s.created_at > now() - interval '30 days'
    );
exception when others then
    return false;
end;
$$;

-- checks a PIN and counts wrong attempts: 3 wrong in a row lock the account for 5 minutes
create or replace function public._check_pin(p_phone text, p_pin text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    u users%rowtype;
    v_failed int;
begin
    if p_pin is null or p_pin !~ '^[0-9]{8,12}$' then
        return jsonb_build_object('result', 'BAD_PIN');
    end if;
    select * into u from users where phone = p_phone and active and pin_hash is not null for update;
    if not found then
        return jsonb_build_object('result', 'NOT_FOUND');
    end if;
    if u.locked_until is not null and u.locked_until > now() then
        return jsonb_build_object('result', 'LOCKED');
    end if;
    if u.pin_hash = extensions.crypt(coalesce(p_pin, ''), u.pin_hash) then
        update users set failed = 0, locked_until = null where phone = p_phone;
        return jsonb_build_object('result', 'OK');
    end if;
    v_failed := u.failed + 1;
    if v_failed >= 3 then
        update users set failed = 0, locked_until = now() + interval '5 minutes' where phone = p_phone;
        perform _notify(p_phone, 'SECURITY', 'locked');
        return jsonb_build_object('result', 'LOCKED');
    end if;
    update users set failed = v_failed where phone = p_phone;
    perform _notify(p_phone, 'SECURITY', 'failed', null, null, (3 - v_failed)::text);
    return jsonb_build_object('result', 'WRONG', 'left', 3 - v_failed);
end;
$$;

-- saves a transaction row with a time (ms) that is never used twice. The time is also the id in the app.
-- Two parallel transfers can pick the same millisecond: the loser just takes the next free one.
create or replace function public._insert_tx(p_sender text, p_receiver text, p_amount numeric,
                                             p_status text, p_request_id uuid,
                                             out o_id bigint, out o_ts bigint)
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_ts bigint := (extract(epoch from clock_timestamp()) * 1000)::bigint;
    v_try int := 0;
begin
    loop
        begin
            insert into transactions (ts, sender, receiver, amount, status, request_id)
            values (v_ts, p_sender, p_receiver, p_amount, p_status, p_request_id)
            returning id, ts into o_id, o_ts;
            return;
        exception when unique_violation then
            v_try := v_try + 1;
            if v_try > 200 then raise; end if;
            v_ts := v_ts + 1;
        end;
    end loop;
end;
$$;

-- locks two accounts for the rest of the transaction, always in the same order (no deadlock)
create or replace function public._lock_accounts(p_a text, p_b text)
returns void
language plpgsql security definer set search_path = public, extensions
as $$
declare
    k1 bigint := hashtextextended('acct:' || p_a, 0);
    k2 bigint := hashtextextended('acct:' || p_b, 0);
    k  bigint;
begin
    if k1 > k2 then k := k1; k1 := k2; k2 := k; end if;
    perform pg_advisory_xact_lock(k1);
    if k2 <> k1 then perform pg_advisory_xact_lock(k2); end if;
end;
$$;

-- money created at sign-up (OPENING) or removed at account deletion (CLOSING), against __SYSTEM__
create or replace function public._ledger_adjust(p_phone text, p_amount numeric, p_balance_after numeric, p_kind text)
returns void
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_group uuid := gen_random_uuid();
begin
    insert into ledger_entries (entry_group, account, amount, balance_after, kind)
    values (v_group, p_phone, p_amount, p_balance_after, p_kind),
           (v_group, '__SYSTEM__', -p_amount, null, p_kind);
end;
$$;

-- adds a notification for one user (keeps only the newest 200 per user)
create or replace function public._notify(p_phone text, p_type text, p_kind text,
                                          p_amount numeric default null, p_other text default null,
                                          p_extra text default null)
returns void
language plpgsql security definer set search_path = public, extensions
as $$
begin
    insert into notifications (phone, type, kind, amount, other, extra)
    values (p_phone, p_type, p_kind, p_amount, p_other, p_extra);
    delete from notifications
    where phone = p_phone
      and id < coalesce((select id from notifications where phone = p_phone
                         order by id desc offset 200 limit 1), 0);
end;
$$;

-- a random recovery code: 12 characters (no 0/O/1/I), 60 bits
create or replace function public._make_recovery_code()
returns text
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_alphabet constant text := 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
    v_bytes bytea := extensions.gen_random_bytes(12);
    v_code text := '';
begin
    for i in 0..11 loop
        v_code := v_code || substr(v_alphabet, (get_byte(v_bytes, i) & 31) + 1, 1);
    end loop;
    return v_code;
end;
$$;

revoke execute on function public._make_recovery_code() from public, anon, authenticated;
revoke execute on function public._session_ok(text, text) from public, anon, authenticated;
revoke execute on function public._notify(text, text, text, numeric, text, text) from public, anon, authenticated;
revoke execute on function public._check_pin(text, text) from public, anon, authenticated;
revoke execute on function public._insert_tx(text, text, numeric, text, uuid) from public, anon, authenticated;
revoke execute on function public._lock_accounts(text, text) from public, anon, authenticated;
revoke execute on function public._ledger_adjust(text, numeric, numeric, text) from public, anon, authenticated;
revoke execute on function public._ledger_immutable() from public, anon, authenticated;
revoke execute on function public._ledger_group_check() from public, anon, authenticated;
drop function if exists public._next_ts();

-- Accounts that existed before the ledger get one OPENING entry equal to their current balance.
-- (Their older history stays in `transactions`; the ledger starts from the balance at this moment.)
-- Safe to run again: accounts that already have entries are skipped.
do $$
declare
    r record;
begin
    lock table public.users in share row exclusive mode;   -- no balance changes while we copy
    for r in select u.phone, u.balance from public.users u
             where u.balance > 0
               and not exists (select 1 from public.ledger_entries e where e.account = u.phone)
    loop
        perform public._ledger_adjust(r.phone, r.balance, r.balance, 'OPENING');
    end loop;
end;
$$;

-- ======================= account =======================

create or replace function public.sign_up(p_name text, p_phone text, p_pin text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_name text := btrim(coalesce(p_name, ''));
    v_code text := _make_recovery_code();
    v_bal numeric(14,2);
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
    begin
        insert into users (phone, name, pin_hash, recovery_hash)
        values (p_phone, v_name, extensions.crypt(p_pin, extensions.gen_salt('bf')),
                extensions.crypt(v_code, extensions.gen_salt('bf')))
        returning balance into v_bal;
    exception when unique_violation then
        return jsonb_build_object('error', 'TAKEN');   -- the phone was used before, even by a deleted account
    end;
    perform _ledger_adjust(p_phone, v_bal, v_bal, 'OPENING');   -- the starting balance is in the ledger too
    -- the code is shown to the user once; the database keeps only its hash
    return jsonb_build_object('ok', true,
        'recovery_code', substr(v_code, 1, 4) || '-' || substr(v_code, 5, 4) || '-' || substr(v_code, 9, 4));
end;
$$;

create or replace function public.sign_in(p_phone text, p_pin text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    r jsonb;
    v_user users%rowtype;
    v_token uuid;
begin
    r := _check_pin(p_phone, p_pin);
    if r->>'result' <> 'OK' then
        return (r - 'result') || jsonb_build_object('error', r->>'result');
    end if;
    delete from sessions where created_at < now() - interval '30 days';
    insert into sessions (phone) values (p_phone) returning token into v_token;
    perform _notify(p_phone, 'SECURITY', 'login');
    select * into v_user from users where phone = p_phone;
    return jsonb_build_object('ok', true, 'token', v_token, 'name', v_user.name, 'balance', v_user.balance);
end;
$$;

create or replace function public.sign_out(p_phone text, p_token text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
begin
    begin
        delete from sessions where phone = p_phone and token = p_token::uuid;
    exception when others then
        null;
    end;
    return jsonb_build_object('ok', true);
end;
$$;

create or replace function public.check_pin(p_phone text, p_token text, p_pin text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    r jsonb;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    r := _check_pin(p_phone, p_pin);
    if r->>'result' = 'OK' then
        return jsonb_build_object('ok', true);
    end if;
    return (r - 'result') || jsonb_build_object('error', r->>'result');
end;
$$;

create or replace function public.change_pin(p_phone text, p_token text, p_old_pin text, p_new_pin text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    r jsonb;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    if p_new_pin is null or p_new_pin !~ '^[0-9]{8,12}$' then
        return jsonb_build_object('error', 'BAD_PIN');
    end if;
    r := _check_pin(p_phone, p_old_pin);
    if r->>'result' <> 'OK' then
        return (r - 'result') || jsonb_build_object('error', r->>'result');
    end if;
    update users set pin_hash = extensions.crypt(p_new_pin, extensions.gen_salt('bf')) where phone = p_phone;
    perform _notify(p_phone, 'SECURITY', 'pin');
    return jsonb_build_object('ok', true);
end;
$$;

-- the account is switched off; its transactions stay so the other users keep a correct history
create or replace function public.delete_account(p_phone text, p_token text, p_pin text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    r jsonb;
    v_bal numeric(14,2);
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    r := _check_pin(p_phone, p_pin);
    if r->>'result' <> 'OK' then
        return (r - 'result') || jsonb_build_object('error', r->>'result');
    end if;
    select balance into v_bal from users where phone = p_phone;   -- the row is locked by _check_pin
    update users set active = false, balance = 0, pin_hash = null where phone = p_phone;
    if v_bal > 0 then
        perform _ledger_adjust(p_phone, -v_bal, 0, 'CLOSING');
    end if;
    delete from sessions where phone = p_phone;
    return jsonb_build_object('ok', true);
end;
$$;

-- ======================= data for the app =======================

-- my balance + my transactions + the names of the people in them, in one call
create or replace function public.get_state(p_phone text, p_token text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_user users%rowtype;
    v_txs jsonb;
    v_people jsonb;
    v_favs jsonb;
    v_unread int;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    select * into v_user from users where phone = p_phone;

    select coalesce(jsonb_agg(jsonb_build_object(
               'ts', t.ts, 'sender', t.sender, 'receiver', t.receiver,
               'amount', t.amount, 'status', t.status) order by t.ts desc), '[]'::jsonb)
    into v_txs
    from (select * from transactions
          where sender = p_phone or receiver = p_phone
          order by ts desc limit 500) t;

    select coalesce(jsonb_agg(jsonb_build_object('phone', u.phone, 'name', u.name, 'active', u.active)), '[]'::jsonb)
    into v_people
    from users u
    where u.phone <> p_phone
      and exists (select 1 from transactions t
                  where (t.sender = p_phone and t.receiver = u.phone)
                     or (t.receiver = p_phone and t.sender = u.phone));

    select coalesce(jsonb_agg(jsonb_build_object('phone', f.fav_phone, 'alias', f.alias)
                              order by lower(f.alias)), '[]'::jsonb)
    into v_favs
    from favorites f where f.owner = p_phone;

    select count(*) into v_unread from notifications where phone = p_phone and not is_read;

    return jsonb_build_object('ok', true, 'name', v_user.name, 'balance', v_user.balance,
                              'active', v_user.active, 'transactions', v_txs, 'people', v_people,
                              'favorites', v_favs, 'unread', v_unread);
end;
$$;

create or replace function public.check_receiver(p_phone text, p_token text, p_receiver text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_name text;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    select name into v_name from users where phone = p_receiver and active;
    if not found then
        return jsonb_build_object('error', 'NOT_FOUND');
    end if;
    return jsonb_build_object('ok', true, 'name', v_name);
end;
$$;

-- Update the display name without granting direct write access to the users table.
create or replace function public.update_name(p_phone text, p_token text, p_name text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_name text := btrim(coalesce(p_name, ''));
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    if char_length(v_name) < 2 or char_length(v_name) > 60 then
        return jsonb_build_object('error', 'BAD_NAME');
    end if;
    update users set name = v_name where phone = p_phone and active;
    if not found then return jsonb_build_object('error', 'NOT_FOUND'); end if;
    perform _notify(p_phone, 'ACCOUNT', 'name', null, null, v_name);
    return jsonb_build_object('ok', true, 'name', v_name);
end;
$$;

-- Issue a random, single-use QR token. It expires on the server after 20 seconds.
create or replace function public.create_qr(p_phone text, p_token text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_raw text;
    v_expiry timestamptz := now() + interval '20 seconds';
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    perform pg_advisory_xact_lock(7002); -- serialize QR replacement so each account has one current code
    v_raw := encode(extensions.gen_random_bytes(32), 'hex');
    delete from qr_challenges where phone = p_phone or expires_at <= now() or used_at is not null;
    insert into qr_challenges(token_hash, phone, expires_at)
    values (encode(extensions.digest(v_raw, 'sha256'), 'hex'), p_phone, v_expiry);
    return jsonb_build_object('ok', true, 'token', v_raw,
        'expires_at_ms', (extract(epoch from v_expiry) * 1000)::bigint);
end;
$$;

-- Validate a scanned QR without consuming it; transfer() checks it again atomically.
create or replace function public.check_qr(p_phone text, p_token text, p_qr_token text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_phone text;
    v_name text;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    if p_qr_token is null or p_qr_token !~ '^[0-9a-f]{64}$' then
        return jsonb_build_object('error', 'QR_INVALID');
    end if;
    select q.phone, u.name into v_phone, v_name
    from qr_challenges q join users u on u.phone = q.phone
    where q.token_hash = encode(extensions.digest(p_qr_token, 'sha256'), 'hex')
      and q.expires_at > now() and q.used_at is null and u.active;
    if not found then return jsonb_build_object('error', 'QR_EXPIRED'); end if;
    return jsonb_build_object('ok', true, 'phone', v_phone, 'name', v_name);
end;
$$;

-- ======================= forgotten PIN =======================

-- new code for a signed-in user (old accounts, or a lost code); needs the current PIN
create or replace function public.create_recovery_code(p_phone text, p_token text, p_pin text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    r jsonb;
    v_code text;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    r := _check_pin(p_phone, p_pin);
    if r->>'result' <> 'OK' then
        return (r - 'result') || jsonb_build_object('error', r->>'result');
    end if;
    v_code := _make_recovery_code();
    update users
    set recovery_hash = extensions.crypt(v_code, extensions.gen_salt('bf')),
        recovery_failed = 0, recovery_locked_until = null
    where phone = p_phone;
    return jsonb_build_object('ok', true,
        'code', substr(v_code, 1, 4) || '-' || substr(v_code, 5, 4) || '-' || substr(v_code, 9, 4));
end;
$$;

-- choose a new PIN with the recovery code (no session needed). 5 wrong codes lock it for 15 minutes.
-- The code works once: a new one is returned, and all old sessions are closed.
create or replace function public.reset_pin(p_phone text, p_code text, p_new_pin text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_user users%rowtype;
    v_code text := upper(regexp_replace(coalesce(p_code, ''), '[^A-Za-z0-9]', '', 'g'));
    v_failed int;
    v_new text;
begin
    if p_new_pin is null or p_new_pin !~ '^[0-9]{8,12}$' then
        return jsonb_build_object('error', 'BAD_PIN');
    end if;

    select * into v_user from users
    where phone = p_phone and active and recovery_hash is not null
    for update;
    if not found then
        return jsonb_build_object('error', 'WRONG_CODE');   -- same answer for unknown phones
    end if;

    if v_user.recovery_locked_until is not null and v_user.recovery_locked_until > now() then
        return jsonb_build_object('error', 'CODE_LOCKED',
            'minutes', greatest(1, ceil(extract(epoch from (v_user.recovery_locked_until - now())) / 60)::int));
    end if;

    if char_length(v_code) <> 12 or v_user.recovery_hash <> extensions.crypt(v_code, v_user.recovery_hash) then
        v_failed := v_user.recovery_failed + 1;
        if v_failed >= 5 then
            update users set recovery_failed = 0, recovery_locked_until = now() + interval '15 minutes'
            where phone = p_phone;
            return jsonb_build_object('error', 'CODE_LOCKED', 'minutes', 15);
        end if;
        update users set recovery_failed = v_failed where phone = p_phone;
        return jsonb_build_object('error', 'WRONG_CODE', 'left', 5 - v_failed);
    end if;

    v_new := _make_recovery_code();
    update users
    set pin_hash = extensions.crypt(p_new_pin, extensions.gen_salt('bf')),
        failed = 0, locked_until = null,
        recovery_hash = extensions.crypt(v_new, extensions.gen_salt('bf')),
        recovery_failed = 0, recovery_locked_until = null
    where phone = p_phone;
    delete from sessions where phone = p_phone;
    perform _notify(p_phone, 'SECURITY', 'pin');
    return jsonb_build_object('ok', true,
        'code', substr(v_new, 1, 4) || '-' || substr(v_new, 5, 4) || '-' || substr(v_new, 9, 4));
end;
$$;

-- ======================= favorites =======================

create or replace function public.save_favorite(p_phone text, p_token text, p_fav text, p_alias text default null)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_name text;
    v_alias text := btrim(coalesce(p_alias, ''));
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    if p_fav = p_phone then
        return jsonb_build_object('error', 'SELF');
    end if;
    select name into v_name from users where phone = p_fav and active and pin_hash is not null;
    if not found then
        return jsonb_build_object('error', 'NOT_FOUND');
    end if;
    if v_alias = '' then v_alias := v_name; end if;
    if char_length(v_alias) > 40 then
        return jsonb_build_object('error', 'BAD_NAME');
    end if;
    if not exists (select 1 from favorites where owner = p_phone and fav_phone = p_fav)
       and (select count(*) from favorites where owner = p_phone) >= 50 then
        return jsonb_build_object('error', 'TOO_MANY');
    end if;
    insert into favorites (owner, fav_phone, alias) values (p_phone, p_fav, v_alias)
    on conflict (owner, fav_phone) do update set alias = excluded.alias;
    return jsonb_build_object('ok', true, 'alias', v_alias);
end;
$$;

create or replace function public.remove_favorite(p_phone text, p_token text, p_fav text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    delete from favorites where owner = p_phone and fav_phone = p_fav;
    return jsonb_build_object('ok', true);
end;
$$;

-- ======================= notifications =======================

create or replace function public.list_notifications(p_phone text, p_token text, p_limit int default 50)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_items jsonb;
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    select coalesce(jsonb_agg(jsonb_build_object(
               'id', n.id, 'type', n.type, 'kind', n.kind, 'amount', n.amount,
               'other', n.other, 'extra', n.extra, 'ts', n.created_at, 'read', n.is_read)
               order by n.id desc), '[]'::jsonb)
    into v_items
    from (select * from notifications where phone = p_phone
          order by id desc limit least(greatest(coalesce(p_limit, 50), 1), 200)) n;
    return jsonb_build_object('ok', true, 'items', v_items);
end;
$$;

create or replace function public.mark_notifications_read(p_phone text, p_token text)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    update notifications set is_read = true where phone = p_phone and not is_read;
    return jsonb_build_object('ok', true);
end;
$$;

-- ======================= money =======================

-- All the steps happen together or none of them happens.
-- A supplied QR must belong to the receiver, remain valid, and be unused.
-- p_request_id (optional uuid, made once per confirm screen): if the same request arrives again
-- (bad network, double tap, retry) the first result is returned and no money moves twice.
-- Only the two accounts of this transfer are locked, always in the same order, so there is no deadlock.
drop function if exists public.transfer(text, text, text, numeric);
drop function if exists public.transfer(text, text, text, numeric, text);
drop function if exists public.transfer(text, text, text, numeric, text, text);
create or replace function public.transfer(p_phone text, p_token text, p_receiver text,
                                           p_amount numeric, p_pin text, p_qr_token text default null,
                                           p_request_id uuid default null)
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
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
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

    select coalesce(sum(amount), 0) into v_spent
    from transactions
    where sender = p_phone and status = 'Completed'
      and ts > (extract(epoch from clock_timestamp()) * 1000)::bigint - 86400000;
    if v_spent + v_amount > c_daily_limit then
        return jsonb_build_object('error', 'DAILY_LIMIT', 'limit', c_daily_limit,
                                  'left', greatest(c_daily_limit - v_spent, 0));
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

-- a transfer that was refused (not enough money) is still saved in the history
create or replace function public.record_rejected(p_phone text, p_token text, p_receiver text, p_amount numeric)
returns jsonb
language plpgsql security definer set search_path = public, extensions
as $$
declare
    v_ts bigint;
    v_amount numeric(14,2);
begin
    if not _session_ok(p_phone, p_token) then
        return jsonb_build_object('error', 'AUTH');
    end if;
    if p_amount is null or p_amount <= 0 or p_amount > 1000000 or p_phone = p_receiver then
        return jsonb_build_object('error', 'BAD_AMOUNT');
    end if;
    v_amount := round(p_amount, 2);
    if v_amount <= 0 then
        return jsonb_build_object('error', 'BAD_AMOUNT');
    end if;
    if not exists (select 1 from users where phone = p_receiver and active) then
        return jsonb_build_object('error', 'NO_RECEIVER');
    end if;
    select o_ts into v_ts from _insert_tx(p_phone, p_receiver, v_amount, 'Rejected', null);
    return jsonb_build_object('ok', true, 'ts', v_ts);
end;
$$;

-- ======================= reconciliation (run it yourself in the SQL Editor) =======================
-- select * from public.reconcile();      -- no rows = everything matches
-- BALANCE_MISMATCH: users.balance <> sum of the account's ledger entries
-- GROUP_NOT_ZERO / TOTAL_NOT_ZERO: the ledger itself does not add up to 0
-- TX_ENTRIES: a completed transfer (made after the ledger started) without exactly 2 entries
create or replace function public.reconcile()
returns table(problem text, ref text, expected numeric, actual numeric)
language sql stable security definer set search_path = public, extensions
as $$
    select 'BALANCE_MISMATCH'::text, u.phone, u.balance, coalesce(l.s, 0)
    from users u
    left join (select account, sum(amount) as s from ledger_entries group by account) l on l.account = u.phone
    where u.balance <> coalesce(l.s, 0)
    union all
    select 'GROUP_NOT_ZERO'::text, entry_group::text, 0::numeric, sum(amount)
    from ledger_entries group by entry_group having sum(amount) <> 0
    union all
    select 'TOTAL_NOT_ZERO'::text, 'all', 0::numeric, sum(amount)
    from ledger_entries having sum(amount) <> 0
    union all
    select 'TX_ENTRIES'::text, t.id::text, 2::numeric, count(e.id)::numeric
    from transactions t
    left join ledger_entries e on e.tx_id = t.id
    where t.status = 'Completed'
      and t.ts >= (select (extract(epoch from min(created_at)) * 1000)::bigint from ledger_entries)
    group by t.id having count(e.id) <> 2;
$$;
revoke execute on function public.reconcile() from public, anon, authenticated;

-- make the new functions visible to the API right now
notify pgrst, 'reload schema';
