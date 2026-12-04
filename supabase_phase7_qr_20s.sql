-- Phase 7: transfer QR now lives 20 seconds (the profile QR is static and needs no server token).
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
    perform pg_advisory_xact_lock(7002);
    v_raw := encode(extensions.gen_random_bytes(32), 'hex');
    delete from qr_challenges where phone = p_phone or expires_at <= now() or used_at is not null;
    insert into qr_challenges(token_hash, phone, expires_at)
    values (encode(extensions.digest(v_raw, 'sha256'), 'hex'), p_phone, v_expiry);
    return jsonb_build_object('ok', true, 'token', v_raw,
        'expires_at_ms', (extract(epoch from v_expiry) * 1000)::bigint);
end;
$$;
