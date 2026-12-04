-- Run once on an existing database (new installs get it from supabase.sql)
insert into public.users (phone, name, balance, active) values
    ('00000000010', 'Burns Hospital', 0, true)
on conflict (phone) do nothing;
