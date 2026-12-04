#!/usr/bin/env python3
"""
CashWing phase 2A tests: devices, OTP, sessions, rate limits, fraud rules, security log.

Run on a TEST database that has supabase.sql and supabase_phase2a.sql applied:
    pip install psycopg2-binary
    python3 phase2a_test.py --pg "postgresql://USER:PASS@HOST:5432/DBNAME"

It creates random users (PIN 12345678), changes app_settings during the run and restores them at the end.
"""
import argparse, json, random, sys, threading, uuid
from concurrent.futures import ThreadPoolExecutor
import psycopg2

PIN = "12345678"
fails = []
args = None
_local = threading.local()


def check(name, cond, detail=""):
    print(("PASS  " if cond else "FAIL  ") + name + ((f"  -> {detail}") if (detail != "" and not cond) else ""))
    if not cond:
        fails.append(name)


def conn():
    c = getattr(_local, "c", None)
    if c is None or c.closed:
        c = psycopg2.connect(args.pg)
        c.autocommit = False
        _local.c = c
    return c


def rpc(fn, headers=None, **kw):
    c = conn()
    names = ", ".join(f"{k} => %s" for k in kw)
    try:
        with c.cursor() as cur:
            if headers:
                cur.execute("select set_config('request.headers', %s, true)", [json.dumps(headers)])
            cur.execute(f"select public.{fn}({names})", list(kw.values()))
            res = cur.fetchone()[0]
        c.commit()
        return res
    except Exception as e:
        c.rollback()
        return {"error": "EXC", "detail": str(e).strip().splitlines()[0]}


def sql(q, params=None, fetch=False):
    c = conn()
    try:
        with c.cursor() as cur:
            cur.execute(q, params)
            res = cur.fetchall() if fetch else None
        c.commit()
        return res
    except Exception as e:
        c.rollback()
        return ("EXC", str(e).strip().splitlines()[0])


def setting(k, v):
    sql("insert into public.app_settings(key,value) values (%s,%s) on conflict (key) do update set value=excluded.value", [k, v])


def dev():
    return uuid.uuid4().hex + uuid.uuid4().hex[:8]       # 40 chars, like the app's random id


def new_user(name="T"):
    while True:
        phone = "01" + "".join(random.choice("0123456789") for _ in range(9))
        r = rpc("sign_up", p_name=name, p_phone=phone, p_pin=PIN)
        if r.get("ok"):
            return phone


def loose():
    """settings loose enough that only the rule under test can fire"""
    setting("rate_signin_phone", "1000"); setting("rate_signin_device", "1000"); setting("rate_signin_ip", "1000")
    setting("rate_transfer_min", "1000"); setting("rate_otp_issue", "1000")
    setting("fraud_velocity_max", "1000"); setting("fraud_stepup_amount", "1000000"); setting("fraud_newrecv_amount", "1000000")
    setting("require_device", "false"); setting("otp_sandbox", "true")
    setting("session_idle_minutes", "30"); setting("session_max_hours", "12"); setting("max_sessions", "5"); setting("max_devices", "5")


def login(phone, device=None, otp=None):
    kw = dict(p_phone=phone, p_pin=PIN)
    if device: kw["p_device_id"] = device
    if otp: kw["p_otp"] = otp
    return rpc("sign_in", **kw)


def give(phone, amount):
    """put money on an account the same way sign-up does it, but through the real ledger rules"""
    sql("""with u as (update public.users set balance = balance + %s where phone = %s returning balance)
           select public._ledger_adjust(%s, %s, (select balance from u), 'OPENING') from u""",
        [amount, phone, phone, amount])


# ------------------------------------------------------------------ tests
def t_legacy_login():
    loose(); p = new_user()
    r = login(p)
    check("legacy login without device still works", r.get("ok") and r.get("token"), r)
    check("legacy session is usable", rpc("get_state", p_phone=p, p_token=r["token"]).get("ok"))


def t_device_flow():
    loose(); p = new_user(); d1, d2 = dev(), dev()
    r1 = login(p, d1)
    check("first device is trusted on first use", r1.get("ok") and r1.get("new_device"), r1)
    r2 = login(p, d2)
    check("second device needs OTP", r2.get("error") == "OTP_REQUIRED" and r2.get("sandbox_otp"), r2)
    code = r2["sandbox_otp"]
    bad = "000000" if code != "000000" else "111111"
    check("wrong OTP rejected", login(p, d2, bad).get("error") == "OTP_WRONG")
    # burn: 4 more wrong tries (total 5)
    for _ in range(4):
        login(p, d2, bad)
    check("code burned after 5 wrong tries", login(p, d2, code).get("error") == "OTP_EXPIRED")
    r3 = login(p, d2)
    code = r3["sandbox_otp"]
    ok = login(p, d2, code)
    check("correct OTP logs the new device in", ok.get("ok") and ok.get("new_device"), ok)
    check("OTP works once only", login(p, dev(), code).get("error") in ("OTP_REQUIRED", "OTP_EXPIRED"))
    d = rpc("list_devices", p_phone=p, p_token=ok["token"], headers={"x-device-id": d2})
    check("two trusted devices listed, current marked",
          d.get("ok") and len(d["devices"]) == 2 and sum(1 for x in d["devices"] if x["current"]) == 1, d)
    other = [x for x in d["devices"] if not x["current"]][0]["id"]
    check("revoke needs the right PIN", rpc("revoke_device", p_phone=p, p_token=ok["token"], p_device=other, p_pin="87654321").get("error") in ("WRONG", "BAD_PIN", "LOCKED"))
    s1 = r1["token"]
    check("revoked device session works before revoke", rpc("get_state", p_phone=p, p_token=s1).get("ok"))
    rv = rpc("revoke_device", p_phone=p, p_token=ok["token"], p_device=other, p_pin=PIN)
    check("revoke_device ok", rv.get("ok"), rv)
    check("revoked device session is dead", rpc("get_state", p_phone=p, p_token=s1).get("error") == "AUTH")
    check("revoked device needs OTP again", login(p, d1).get("error") == "OTP_REQUIRED")


def t_device_bound_session():
    loose(); setting("require_device", "true")
    p = new_user(); d1 = dev()
    r = login(p, d1)
    tok = r["token"]
    check("require_device: no device id -> refused", login(p).get("error") == "DEVICE_REQUIRED")
    check("token + right device header works", rpc("get_state", p_phone=p, p_token=tok, headers={"x-device-id": d1}).get("ok"))
    check("token + other device header refused", rpc("get_state", p_phone=p, p_token=tok, headers={"x-device-id": dev()}).get("error") == "AUTH")
    check("token + no header refused", rpc("get_state", p_phone=p, p_token=tok).get("error") == "AUTH")
    setting("require_device", "false")


def t_session_expiry():
    loose(); p = new_user(); tok = login(p)["token"]
    check("fresh session ok", rpc("get_state", p_phone=p, p_token=tok).get("ok"))
    sql("update public.sessions set last_seen = now() - interval '31 minutes' where token = %s", [tok])
    check("idle 31 min -> AUTH", rpc("get_state", p_phone=p, p_token=tok).get("error") == "AUTH")
    tok = login(p)["token"]
    sql("update public.sessions set created_at = now() - interval '13 hours' where token = %s", [tok])
    check("older than 12 h -> AUTH", rpc("get_state", p_phone=p, p_token=tok).get("error") == "AUTH")
    tok = login(p)["token"]
    sql("update public.sessions set last_seen = now() - interval '20 minutes' where token = %s", [tok])
    rpc("get_state", p_phone=p, p_token=tok)
    row = sql("select last_seen > now() - interval '2 minutes' from public.sessions where token = %s", [tok], fetch=True)
    check("activity slides the idle timer", row and row[0][0] is True, row)


def t_max_sessions():
    loose(); setting("max_sessions", "3"); p = new_user()
    toks = [login(p)["token"] for _ in range(6)]
    n = sql("select count(*) from public.sessions where phone=%s", [p], fetch=True)[0][0]
    check("only newest 3 sessions kept", n == 3, n)
    check("newest session still valid", rpc("get_state", p_phone=p, p_token=toks[-1]).get("ok"))
    setting("max_sessions", "5")


def t_signin_rate_limit():
    loose(); setting("rate_signin_phone", "5"); p = new_user()
    res = [rpc("sign_in", p_phone=p, p_pin="00000000").get("error") for _ in range(8)]
    check("sign_in is rate limited per phone", "RATE_LIMIT" in res and res.index("RATE_LIMIT") <= 5, res)
    check("right PIN also blocked while limited", login(p).get("error") == "RATE_LIMIT")
    setting("rate_signin_phone", "1000")


def t_signin_device_rate_limit():
    loose(); setting("rate_signin_device", "4"); d = dev()
    phones = [new_user() for _ in range(7)]
    res = [login(ph, d).get("error") for ph in phones]
    check("device rate limit stops one device trying many accounts", "RATE_LIMIT" in res, res)
    setting("rate_signin_device", "1000")


def t_transfer_stepup():
    loose(); setting("fraud_stepup_amount", "30000"); setting("fraud_newrecv_amount", "5000")
    a, b, c = new_user(), new_user(), new_user()
    ta = login(a)["token"]
    give(a, 50000)                       # balance 70000, so the balance check passes and the fraud rule is what answers
    rq = str(uuid.uuid4())
    r = rpc("transfer", p_phone=a, p_token=ta, p_receiver=b, p_amount=30000, p_pin=PIN, p_request_id=rq)
    check("big transfer asks for OTP", r.get("error") == "OTP_REQUIRED" and r.get("sandbox_otp"), r)
    bal = sql("select balance from public.users where phone=%s", [a], fetch=True)[0][0]
    check("no money moved before OTP", float(bal) == 70000.0, bal)
    r = rpc("transfer", p_phone=a, p_token=ta, p_receiver=b, p_amount=30000, p_pin=PIN, p_request_id=rq)
    code = r["sandbox_otp"]
    other_amt = rpc("transfer", p_phone=a, p_token=ta, p_receiver=b, p_amount=30001, p_pin=PIN, p_otp=code)
    check("OTP is bound to the amount", other_amt.get("error") in ("OTP_EXPIRED", "OTP_REQUIRED"), other_amt)
    other_rcv = rpc("transfer", p_phone=a, p_token=ta, p_receiver=c, p_amount=30000, p_pin=PIN, p_otp=code)
    check("OTP is bound to the receiver", other_rcv.get("error") in ("OTP_EXPIRED", "OTP_REQUIRED"), other_rcv)
    wrong = rpc("transfer", p_phone=a, p_token=ta, p_receiver=b, p_amount=30000, p_pin=PIN, p_otp="000000" if code != "000000" else "111111")
    check("wrong OTP refused", wrong.get("error") == "OTP_WRONG", wrong)
    good = rpc("transfer", p_phone=a, p_token=ta, p_receiver=b, p_amount=30000, p_pin=PIN, p_request_id=rq, p_otp=code)
    check("right OTP completes the transfer", good.get("ok"), good)
    again = rpc("transfer", p_phone=a, p_token=ta, p_receiver=b, p_amount=30000, p_pin=PIN, p_request_id=rq)
    check("retry of the same request returns the first result without OTP", again.get("replayed") is True, again)
    # first-time receiver rule
    r = rpc("transfer", p_phone=a, p_token=ta, p_receiver=c, p_amount=5000, p_pin=PIN)
    check("5000 to a new receiver asks for OTP", r.get("error") == "OTP_REQUIRED", r)
    r = rpc("transfer", p_phone=a, p_token=ta, p_receiver=b, p_amount=5000, p_pin=PIN)
    check("5000 to a known receiver does not", r.get("ok"), r)
    setting("fraud_stepup_amount", "1000000"); setting("fraud_newrecv_amount", "1000000")


def t_velocity():
    loose(); setting("fraud_velocity_max", "10")
    a, b = new_user(), new_user(); ta = login(a)["token"]
    res = [rpc("transfer", p_phone=a, p_token=ta, p_receiver=b, p_amount=1, p_pin=PIN).get("error", "ok") for _ in range(13)]
    check("velocity rule blocks after 10 in 10 min", res[:10] == ["ok"] * 10 and res[10:] == ["FRAUD_BLOCK"] * 3, res)
    setting("fraud_velocity_max", "1000")


def t_transfer_rate_limit():
    loose(); setting("rate_transfer_min", "5")
    a, b = new_user(), new_user(); ta = login(a)["token"]
    res = [rpc("transfer", p_phone=a, p_token=ta, p_receiver=b, p_amount=1, p_pin=PIN).get("error", "ok") for _ in range(8)]
    check("transfer rate limit per minute", res[:5] == ["ok"] * 5 and "RATE_LIMIT" in res[5:], res)
    setting("rate_transfer_min", "1000")


def t_otp_parallel_bruteforce():
    loose(); a, b = new_user(), new_user(); ta = login(a)["token"]
    setting("fraud_stepup_amount", "100")
    r = rpc("transfer", p_phone=a, p_token=ta, p_receiver=b, p_amount=100, p_pin=PIN)
    code = r["sandbox_otp"]
    guesses = [f"{random.randint(0, 999999):06d}" for _ in range(40)]
    guesses = [g for g in guesses if g != code]

    def go(g):
        return rpc("transfer", p_phone=a, p_token=ta, p_receiver=b, p_amount=100, p_pin=PIN, p_otp=g).get("error")
    with ThreadPoolExecutor(10) as ex:
        out = list(ex.map(go, guesses))
    n_wrong = out.count("OTP_WRONG")
    check("parallel guessing: at most 5 wrong tries counted, then burned", n_wrong <= 5 and "OTP_EXPIRED" in out, (n_wrong, out[:8]))
    check("real code no longer works once burned",
          rpc("transfer", p_phone=a, p_token=ta, p_receiver=b, p_amount=100, p_pin=PIN, p_otp=code).get("error") in ("OTP_EXPIRED", "OTP_REQUIRED"))
    setting("fraud_stepup_amount", "1000000")


def t_otp_issue_rate_limit():
    loose(); setting("rate_otp_issue", "2"); setting("fraud_stepup_amount", "100")
    a, b = new_user(), new_user(); ta = login(a)["token"]
    res = [rpc("transfer", p_phone=a, p_token=ta, p_receiver=b, p_amount=100, p_pin=PIN).get("error") for _ in range(4)]
    check("OTP issuing is rate limited", res[:2] == ["OTP_REQUIRED"] * 2 and "RATE_LIMIT" in res[2:], res)
    setting("rate_otp_issue", "1000"); setting("fraud_stepup_amount", "1000000")


def t_otp_production_mode():
    loose(); setting("otp_sandbox", "false"); setting("max_devices", "5")
    p = new_user(); login(p, dev())
    r = login(p, dev())
    check("production mode never returns the code", r.get("error") == "OTP_REQUIRED" and "sandbox_otp" not in r, r)
    n = sql("select count(*) from public.otp_outbox where phone=%s", [p], fetch=True)[0][0]
    check("code was queued in otp_outbox", n == 1, n)
    setting("otp_sandbox", "true")


def t_pin_change_forgets_devices():
    loose(); p = new_user(); d = dev(); tok = login(p, d)["token"]
    r = rpc("change_pin", p_phone=p, p_token=tok, p_old_pin=PIN, p_new_pin="87654321")
    check("change_pin ok", r.get("ok"), r)
    n = sql("select count(*) from public.devices where phone=%s", [p], fetch=True)[0][0]
    check("devices forgotten after PIN change", n == 0, n)
    r = rpc("sign_in", p_phone=p, p_pin="87654321", p_device_id=d)
    check("next login is a first login again", r.get("ok") and r.get("new_device"), r)


def t_security_log():
    loose(); p = new_user(); d = dev(); tok = login(p, d)["token"]
    rpc("sign_in", p_phone=p, p_pin="00000000", p_device_id=d)
    ev = rpc("list_security_events", p_phone=p, p_token=tok)
    names = [e["event"] for e in ev.get("events", [])]
    check("log has DEVICE_ADDED, LOGIN_OK, LOGIN_FAIL", {"DEVICE_ADDED", "LOGIN_OK", "LOGIN_FAIL"} <= set(names), names)
    check("log needs a session", rpc("list_security_events", p_phone=p, p_token=str(uuid.uuid4())).get("error") == "AUTH")
    r1 = sql("update public.security_log set event='x' where phone=%s", [p])
    r2 = sql("delete from public.security_log where phone=%s", [p])
    r3 = sql("truncate public.security_log")
    check("security_log cannot be updated", isinstance(r1, tuple), r1)
    check("security_log cannot be deleted", isinstance(r2, tuple), r2)
    check("security_log cannot be truncated", isinstance(r3, tuple), r3)


def t_privileges():
    r = sql("""select count(*) from information_schema.routine_privileges
               where grantee in ('anon','authenticated','PUBLIC') and routine_schema='public'
                 and privilege_type='EXECUTE'
                 and routine_name in ('_otp_issue','_otp_verify','_rate_hit','_sec_log','_setting','_session_ok','_req_header')""", fetch=True)
    check("private helpers are not executable by the app roles", r and r[0][0] == 0, r)
    r = sql("""select count(*) from pg_class c join pg_namespace n on n.oid=c.relnamespace
               where n.nspname='public' and c.relname in ('devices','otp_challenges','otp_outbox','rate_limits','security_log','app_settings')
                 and not c.relrowsecurity""", fetch=True)
    check("new tables have RLS on", r and r[0][0] == 0, r)


def t_sign_in_concurrent_same_user():
    loose(); p = new_user(); d = dev()
    with ThreadPoolExecutor(10) as ex:
        out = list(ex.map(lambda _: login(p, d), range(10)))
    oks = [o for o in out if o.get("ok")]
    n_dev = sql("select count(*) from public.devices where phone=%s", [p], fetch=True)[0][0]
    check("10 parallel logins on one new device: one device row, no errors", len(oks) == 10 and n_dev == 1, (len(oks), n_dev, [o.get("error") for o in out if not o.get("ok")]))


def t_reconcile():
    r = sql("select * from public.reconcile()", fetch=True)
    check("reconcile() is clean after everything", r == [], r[:5] if isinstance(r, list) else r)


def main():
    global args
    ap = argparse.ArgumentParser()
    ap.add_argument("--pg", required=True)
    args = ap.parse_args()
    saved = sql("select key, value from public.app_settings", fetch=True)
    tests = [t_legacy_login, t_device_flow, t_device_bound_session, t_session_expiry, t_max_sessions,
             t_signin_rate_limit, t_signin_device_rate_limit, t_transfer_stepup, t_velocity,
             t_transfer_rate_limit, t_otp_parallel_bruteforce, t_otp_issue_rate_limit, t_otp_production_mode,
             t_pin_change_forgets_devices, t_security_log, t_privileges, t_sign_in_concurrent_same_user, t_reconcile]
    try:
        for t in tests:
            print(f"\n== {t.__name__}")
            try:
                t()
            except Exception as e:
                check(t.__name__ + " (crashed)", False, repr(e))
    finally:
        if isinstance(saved, list):
            for k, v in saved:
                setting(k, v)
    print("\n" + ("ALL PASSED" if not fails else f"{len(fails)} FAILED: " + ", ".join(fails)))
    sys.exit(1 if fails else 0)


if __name__ == "__main__":
    main()
