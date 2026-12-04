#!/usr/bin/env python3
"""
CashWing phase 6 tests: admin freeze / unfreeze / sign-out.
Run on a TEST database with phases 1-6 applied:
    python3 phase6_test.py --pg "postgresql://USER:PASS@HOST:5432/DBNAME"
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


def has(r, code):
    return r.get("error") == "EXC" and code in r.get("detail", "")


def bal(p):
    return float(sql("select balance from public.users where phone=%s", [p], fetch=True)[0][0])


def t_freeze():
    for k in ("rate_signin_phone", "rate_signin_device", "rate_signin_ip", "rate_transfer_min"):
        setting(k, "1000")
    setting("fraud_velocity_max", "1000"); setting("fraud_stepup_amount", "1000000"); setting("fraud_newrecv_amount", "1000000")
    setting("tg_enabled", "false"); setting("require_device", "false")
    adm, cust, other, dead = new_user(), new_user(), new_user(), new_user()
    # the table only accepts the owner's number, so the test lifts that rule for the test phone and restores it at the end
    sql("alter table public.admin_users drop constraint if exists admin_only_owner")
    sql("insert into public.admin_users(phone, note) values (%s,'test')", [adm])
    try:
        ta, tc, to = login(adm), login(cust), login(other)
        act = lambda a, t, **kw: rpc("admin_action", p_phone=adm, p_token=ta, p_pin=kw.pop("pin", PIN), p_action=a, p_target=t, **kw)

        r = rpc("admin_action", p_phone=cust, p_token=tc, p_pin=PIN, p_action="FREEZE", p_target=other)
        check("a normal user cannot use admin_action (same answer as a dead session)", r.get("error") == "AUTH", r)
        check("...and nothing changed", sql("select frozen_at from public.users where phone=%s", [other], fetch=True)[0][0] is None)
        check("wrong admin PIN is refused", act("FREEZE", cust, pin="87654321").get("error") == "WRONG")
        check("bad action is refused", act("DELETE", cust).get("error") == "BAD_ACTION")
        check("bad phone is refused", act("FREEZE", "123").get("error") == "BAD_PHONE")
        check("the admin account cannot be a target", act("FREEZE", adm).get("error") == "BAD_TARGET")
        check("unknown account", act("FREEZE", "01000000000" if sql("select 1 from public.users where phone='01000000000'", fetch=True) == [] else "01999999999").get("error") == "NOT_FOUND")

        r = act("FREEZE", cust, p_reason="test fraud")
        check("freeze works", r.get("ok") and r.get("frozen") is True and r.get("frozen_reason") == "test fraud", r)
        check("lookup shows it frozen", rpc("admin_lookup", p_phone=adm, p_token=ta, p_pin=PIN, p_target=cust).get("frozen") is True)

        b_c, b_o = bal(cust), bal(other)
        check("frozen account cannot send", has(rpc("transfer", p_phone=cust, p_token=tc, p_receiver=other, p_amount=10), "ACCOUNT_FROZEN"))
        check("nobody can send to a frozen account", has(rpc("transfer", p_phone=other, p_token=to, p_receiver=cust, p_amount=10), "RECEIVER_UNAVAILABLE"))
        check("check_receiver refuses a frozen receiver", rpc("check_receiver", p_phone=other, p_token=to, p_receiver=cust).get("error") == "RECEIVER_UNAVAILABLE")
        check("balances did not move", bal(cust) == b_c and bal(other) == b_o)
        check("frozen account cannot delete itself", has(rpc("delete_account", p_phone=cust, p_token=tc, p_pin=PIN), "ACCOUNT_FROZEN"))
        check("frozen account can still look (get_state)", rpc("get_state", p_phone=cust, p_token=tc).get("ok"))
        ev = rpc("list_security_events", p_phone=cust, p_token=tc).get("events", [])
        check("the frozen user sees ACCOUNT_FROZEN and nothing about an admin",
              any(e["event"] == "ACCOUNT_FROZEN" for e in ev) and not any("ADMIN" in e["event"] for e in ev), ev)

        r = act("UNFREEZE", cust)
        check("unfreeze works", r.get("ok") and r.get("frozen") is False, r)
        check("sending works again", rpc("transfer", p_phone=cust, p_token=tc, p_receiver=other, p_amount=10).get("ok"))
        check("receiving works again", rpc("transfer", p_phone=other, p_token=to, p_receiver=cust, p_amount=5).get("ok"))

        r = act("SIGNOUT", cust)
        check("sign-out works", r.get("ok"), r)
        check("the old session is dead", rpc("get_state", p_phone=cust, p_token=tc).get("error") == "AUTH")

        td = login(dead)
        check("a user deletes his account", rpc("delete_account", p_phone=dead, p_token=td, p_pin=PIN).get("ok"))
        check("admin freezes the deleted number", act("FREEZE", dead).get("frozen") is True)
        check("that number cannot be registered again", has(rpc("sign_up", p_name="X", p_phone=dead, p_pin=PIN), "REOPEN_BLOCKED"))
        act("UNFREEZE", dead)
        check("after unfreeze it can", rpc("sign_up", p_name="X", p_phone=dead, p_pin=PIN).get("ok"))

        check("admin's own log has the actions", sql("select count(*) from public.security_log where phone=%s and event in ('ADMIN_FREEZE','ADMIN_UNFREEZE','ADMIN_SIGNOUT')", [adm], fetch=True)[0][0] >= 3)
        check("reconcile() is clean", sql("select * from public.reconcile()", fetch=True) == [])
    finally:
        sql("delete from public.admin_users where phone=%s", [adm])
        sql("alter table public.admin_users add constraint admin_only_owner check (phone = '01011475826')")


def main():
    global args
    ap = argparse.ArgumentParser(); ap.add_argument("--pg", required=True); args = ap.parse_args()
    saved = sql("select key, value from public.app_settings", fetch=True)
    try:
        try:
            t_freeze()
        except Exception as e:
            check("t_freeze (crashed)", False, repr(e))
    finally:
        if isinstance(saved, list):
            for k, v in saved:
                setting(k, v)
    print("\n" + ("ALL PASSED" if not fails else f"{len(fails)} FAILED: " + ", ".join(fails)))
    sys.exit(1 if fails else 0)


if __name__ == "__main__":
    main()
