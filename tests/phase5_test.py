#!/usr/bin/env python3
"""
CashWing phase 5 tests: in-app admin / customer-support account.
Run on a TEST database with phases 1-5 applied:
    python3 phase5_test.py --pg "postgresql://USER:PASS@HOST:5432/DBNAME"
"""
import argparse, random, sys, threading
import psycopg2

PIN = "12345678"
fails = []
args = None
_local = threading.local()


def check(name, cond, detail=""):
    print(("PASS  " if cond else "FAIL  ") + name + (("  -> " + str(detail)) if (detail != "" and not cond) else ""))
    if not cond:
        fails.append(name)


def conn():
    c = getattr(_local, "c", None)
    if c is None or c.closed:
        c = psycopg2.connect(args.pg); c.autocommit = False; _local.c = c
    return c


def rpc(fn, **kw):
    c = conn(); names = ", ".join(f"{k} => %s" for k in kw)
    try:
        with c.cursor() as cur:
            cur.execute(f"select public.{fn}({names})", list(kw.values())); res = cur.fetchone()[0]
        c.commit(); return res
    except Exception as e:
        c.rollback(); return {"error": "EXC", "detail": str(e).strip().splitlines()[0]}


def sql(q, params=None, fetch=False):
    c = conn()
    try:
        with c.cursor() as cur:
            cur.execute(q, params); res = cur.fetchall() if fetch else None
        c.commit(); return res
    except Exception as e:
        c.rollback(); return ("EXC", str(e).strip().splitlines()[0])


def setting(k, v):
    sql("insert into public.app_settings(key,value) values (%s,%s) on conflict (key) do update set value=excluded.value", [k, v])


def new_user():
    while True:
        p = "01" + "".join(random.choice("0123456789") for _ in range(9))
        if sql("select 1 from public.users where phone=%s", [p], fetch=True) == [] and rpc("sign_up", p_name="T", p_phone=p, p_pin=PIN).get("ok"):
            return p


def login(p):
    r = rpc("sign_in", p_phone=p, p_pin=PIN)
    return r.get("token")


def t_admin():
    for k in ("rate_signin_phone", "rate_signin_device", "rate_signin_ip"):
        setting(k, "1000")
    setting("tg_enabled", "false"); setting("require_device", "false")
    adm, cust, other = new_user(), new_user(), new_user()
    # the table only accepts the owner's number, so the test lifts that rule for the test phone and restores it after
    sql("alter table public.admin_users drop constraint admin_only_owner")
    sql("insert into public.admin_users(phone, note) values (%s,'test')", [adm])
    ta, tc = login(adm), login(cust)
    check("admin is recognised", rpc("is_admin", p_phone=adm, p_token=ta).get("admin") is True)
    check("a normal user is not", rpc("is_admin", p_phone=cust, p_token=tc).get("admin") is False)
    check("is_admin needs a session", rpc("is_admin", p_phone=adm, p_token="00000000-0000-0000-0000-000000000000").get("error") == "AUTH")

    r = rpc("admin_lookup", p_phone=cust, p_token=tc, p_pin=PIN, p_target=other)
    check("a normal user gets the same answer as a dead session", r.get("error") == "AUTH", r)
    ev = rpc("list_security_events", p_phone=cust, p_token=tc)
    check("the user's own security log shows nothing admin-related", not any("ADMIN" in e["event"] for e in ev.get("events", [])), ev)
    check("the probe is kept privately for the owner", sql("select count(*) from public.security_log where phone='__PROBE__' and event='ADMIN_PROBE' and detail->>'who'=%s", [cust], fetch=True)[0][0] == 1)

    r = rpc("admin_lookup", p_phone=adm, p_token=ta, p_pin="87654321", p_target=other)
    check("admin with a wrong PIN is refused", r.get("error") == "WRONG", r)
    r = rpc("admin_lookup", p_phone=adm, p_token=ta, p_pin=PIN, p_target="12345")
    check("bad target phone is refused", r.get("error") == "BAD_PHONE", r)

    rpc("transfer", p_phone=cust, p_token=tc, p_receiver=other, p_amount=25)
    r = rpc("admin_lookup", p_phone=adm, p_token=ta, p_pin=PIN, p_target=cust)
    check("admin lookup works", r.get("ok") and len(r.get("transactions", [])) == 1, r.get("error"))
    check("lookup is logged", sql("select count(*) from public.security_log where phone=%s and event='ADMIN_LOOKUP'", [adm], fetch=True)[0][0] == 1)

    d = rpc("delete_account", p_phone=adm, p_token=ta, p_pin=PIN)
    check("an admin account cannot be deleted", d.get("error") == "EXC" and "ADMIN_ACCOUNT" in d.get("detail", ""), d)
    check("the admin account is still open", rpc("is_admin", p_phone=adm, p_token=ta).get("admin") is True)
    r = sql("insert into public.admin_users(phone, note) values (%s,'x')", [cust])
    check("a second admin is refused by the database (one-row index)", isinstance(r, tuple), r)
    sql("delete from public.admin_users where phone=%s", [adm])
    sql("alter table public.admin_users add constraint admin_only_owner check (phone = '01011475826')")
    check("admin_users is invisible to the app role", sql("select has_table_privilege('anon','public.admin_users','select')", fetch=True)[0][0] is False)


def main():
    global args
    ap = argparse.ArgumentParser(); ap.add_argument("--pg", required=True); args = ap.parse_args()
    saved = sql("select key, value from public.app_settings", fetch=True)
    try:
        try:
            t_admin()
        except Exception as e:
            check("t_admin (crashed)", False, repr(e))
    finally:
        if isinstance(saved, list):
            for k, v in saved:
                setting(k, v)
    print("\n" + ("ALL PASSED" if not fails else f"{len(fails)} FAILED: " + ", ".join(fails)))
    sys.exit(1 if fails else 0)


if __name__ == "__main__":
    main()
