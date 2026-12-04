#!/usr/bin/env python3
"""
CashWing phase 4 tests: soft account deletion (hidden for the user, kept on the server).

Run on a TEST database that has supabase.sql, supabase_phase2a.sql, supabase_phase3_telegram.sql and
supabase_phase4_soft_delete.sql applied (Telegram must be OFF, which is the default):
    pip install psycopg2-binary
    python3 phase4_test.py --pg "postgresql://USER:PASS@HOST:5432/DBNAME"

It creates random users (PIN 12345678), changes app_settings during the run and restores them at the end.
"""
import argparse, json, random, sys, threading
from concurrent.futures import ThreadPoolExecutor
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
        c = psycopg2.connect(args.pg)
        c.autocommit = False
        _local.c = c
    return c


def rpc(fn, **kw):
    c = conn()
    names = ", ".join(f"{k} => %s" for k in kw)
    try:
        with c.cursor() as cur:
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


def loose():
    for k in ("rate_signin_phone", "rate_signin_device", "rate_signin_ip", "rate_transfer_min", "rate_otp_issue", "fraud_velocity_max"):
        setting(k, "1000")
    setting("fraud_stepup_amount", "1000000"); setting("fraud_newrecv_amount", "1000000")
    setting("require_device", "false"); setting("reopen_cooldown_hours", "0")
    setting("tg_enabled", "false")


def free_phone():
    while True:
        p = "01" + "".join(random.choice("0123456789") for _ in range(9))
        if sql("select 1 from public.users where phone=%s", [p], fetch=True) == []:
            return p


def sign_up(phone, name="T", pin=PIN):
    return rpc("sign_up", p_name=name, p_phone=phone, p_pin=pin)


def new_user(name="T"):
    p = free_phone()
    r = sign_up(p, name)
    assert r.get("ok"), r
    return p


def login(phone, pin=PIN):
    r = rpc("sign_in", p_phone=phone, p_pin=pin)
    return r.get("token") if r.get("ok") else None


def pay(phone, token, to, amount):
    return rpc("transfer", p_phone=phone, p_token=token, p_receiver=to, p_amount=amount)


def state(phone, token):
    return rpc("get_state", p_phone=phone, p_token=token)


def count(q, params):
    return sql(q, params, fetch=True)[0][0]


# ------------------------------------------------------------------ tests
def t_delete_requires_pin_and_session():
    loose(); a = new_user(); tok = login(a)
    check("delete with a wrong PIN is refused", rpc("delete_account", p_phone=a, p_token=tok, p_pin="87654321").get("error") == "WRONG")
    check("delete with a bad token is refused", rpc("delete_account", p_phone=a, p_token="00000000-0000-0000-0000-000000000000", p_pin=PIN).get("error") == "AUTH")
    check("the account is still open after those", state(a, tok).get("ok"))


def t_hidden_for_user_kept_on_server():
    loose(); a = new_user("Ahmed"); b = new_user("Bob")
    ta, tb = login(a), login(b)
    rpc("save_favorite", p_phone=a, p_token=ta, p_fav=b, p_alias="Bobby")
    check("A pays B 300", pay(a, ta, b, 300).get("ok"))
    check("B pays A 100", pay(b, tb, a, 100).get("ok"))
    st = state(a, ta)
    check("before delete A sees 2 transactions", len(st["transactions"]) == 2, st)
    n_tx = count("select count(*) from public.transactions where sender=%s or receiver=%s", [a, a])

    check("A deletes the account", rpc("delete_account", p_phone=a, p_token=ta, p_pin=PIN).get("ok"))
    check("old session is dead", state(a, ta).get("error") == "AUTH")
    check("login is refused", login(a) is None)
    check("old recovery path is closed", rpc("reset_pin", p_phone=a, p_code="AAAAAAAAAAAA", p_new_pin="11112222").get("error") == "WRONG_CODE")
    before = count("select count(*) from public.transactions where receiver=%s and status='Completed'", [a])
    pay(b, tb, a, 10)
    check("transfers to a deleted account do not complete",
          count("select count(*) from public.transactions where receiver=%s and status='Completed'", [a]) == before)
    people = {p["phone"]: p for p in state(b, tb)["people"]}
    check("B still sees the history, with A marked as deleted", a in people and people[a]["active"] is False, people)

    check("server kept every transaction", count("select count(*) from public.transactions where sender=%s or receiver=%s", [a, a]) >= n_tx)
    d = sql("select incarnation, balance_at_deletion, name from public.account_deletions where phone=%s", [a], fetch=True)
    check("deletion snapshot saved (name + balance)", len(d) == 1 and d[0][2] == "Ahmed" and float(d[0][1]) == 19800.0, d)
    check("favorites archived on the server", count("select count(*) from public.archived_favorites where owner=%s", [a]) == 1)
    check("favorites removed from the live table", count("select count(*) from public.favorites where owner=%s", [a]) == 0)
    check("security log has ACCOUNT_DELETED", count("select count(*) from public.security_log where phone=%s and event='ACCOUNT_DELETED'", [a]) == 1)
    check("reconcile() is clean after delete", sql("select * from public.reconcile()", fetch=True) == [])


def t_reopen_starts_fresh():
    loose(); a = new_user("Old"); b = new_user("Bob")
    ta, tb = login(a), login(b)
    pay(a, ta, b, 500); pay(b, tb, a, 50)
    rpc("delete_account", p_phone=a, p_token=ta, p_pin=PIN)
    n_tx = count("select count(*) from public.transactions where sender=%s or receiver=%s", [a, a])

    r = sign_up(a, "New", "11223344")
    check("same phone can sign up again", r.get("ok") and r.get("recovery_code"), r)
    ta2 = login(a, "11223344")
    check("login works with the NEW PIN", ta2 is not None)
    check("login does not work with the OLD PIN", login(a, PIN) is None)
    st = state(a, ta2)
    check("fresh balance", float(st["balance"]) == 20000.0, st)
    check("fresh name", st["name"] == "New", st)
    check("no transactions shown", st["transactions"] == [], st["transactions"])
    check("no people shown", st["people"] == [], st["people"])
    check("no favorites shown", st["favorites"] == [], st["favorites"])
    check("epoch moved to 1", st["epoch"] == 1, st)
    check("server still holds the old transactions", count("select count(*) from public.transactions where sender=%s or receiver=%s", [a, a]) == n_tx)

    pay(a, ta2, b, 40)
    st = state(a, ta2)
    check("only the new transfer is shown", len(st["transactions"]) == 1 and float(st["transactions"][0]["amount"]) == 40.0, st["transactions"])
    check("the other side sees A active again", {p["phone"]: p["active"] for p in state(b, tb)["people"]}.get(a) is True)

    h = rpc("admin_account_history", p_phone=a)
    check("admin history shows old + new transactions together", len(h.get("transactions", [])) == n_tx + 1, h.get("error") or len(h.get("transactions", [])))
    check("admin history shows the deletion snapshot", len(h.get("deletions", [])) == 1, h.get("deletions"))
    check("admin history shows the ledger CLOSING + both OPENING entries",
          sorted(e["kind"] for e in h.get("ledger", []) if e["kind"] != "TRANSFER") == ["CLOSING", "OPENING", "OPENING"], h.get("ledger"))
    check("reconcile() is clean after reopen", sql("select * from public.reconcile()", fetch=True) == [])


def t_taken_and_cooldown():
    loose(); a = new_user(); ta = login(a)
    check("an open account keeps its phone (TAKEN)", sign_up(a).get("error") == "TAKEN")
    rpc("delete_account", p_phone=a, p_token=ta, p_pin=PIN)
    setting("reopen_cooldown_hours", "5")
    r = sign_up(a)
    check("cooldown blocks an early re-sign-up", r.get("error") == "REOPEN_WAIT" and r.get("hours", 0) >= 1, r)
    setting("reopen_cooldown_hours", "0")
    check("after the cooldown it works", sign_up(a).get("ok"))


def t_admin_disabled_stays_closed():
    loose(); a = new_user()
    sql("update public.users set active=false where phone=%s", [a])
    check("an admin-disabled account is NOT reopenable", sign_up(a).get("error") == "TAKEN")


def t_delete_twice_incarnations():
    loose(); a = new_user()
    for i in range(1, 3):
        tok = login(a, PIN)
        check(f"round {i}: delete", rpc("delete_account", p_phone=a, p_token=tok, p_pin=PIN).get("ok"))
        check(f"round {i}: sign up again", sign_up(a).get("ok"))
    inc = sql("select incarnation from public.users where phone=%s", [a], fetch=True)[0][0]
    check("incarnation counts the re-sign-ups", inc == 2, inc)
    check("two deletion snapshots, both marked reopened",
          count("select count(*) from public.account_deletions where phone=%s and reopened_at is not null", [a]) == 2)


def t_parallel_resignup():
    loose(); a = new_user(); tok = login(a)
    rpc("delete_account", p_phone=a, p_token=tok, p_pin=PIN)
    with ThreadPoolExecutor(8) as ex:
        out = list(ex.map(lambda _: sign_up(a), range(8)))
    oks = [o for o in out if o.get("ok")]
    check("8 parallel re-sign-ups: exactly one wins", len(oks) == 1, [o.get("error") for o in out])
    check("the rest get TAKEN", sum(1 for o in out if o.get("error") == "TAKEN") == 7, [o.get("error") for o in out])
    check("one OPENING entry per sign-up in the ledger (2 in total)", count("select count(*) from public.ledger_entries where account=%s and kind='OPENING'", [a]) == 2)
    check("reconcile() is clean", sql("select * from public.reconcile()", fetch=True) == [])


def t_rules_survive_reopen():
    """fraud/velocity rules read the real history, so delete + sign up again must not wipe the counter"""
    loose(); setting("fraud_velocity_max", "3")
    a = new_user(); b = new_user(); ta = login(a)
    for _ in range(3):
        check("transfer inside the limit", pay(a, ta, b, 10).get("ok"))
    check("4th transfer is blocked by the velocity rule", pay(a, ta, b, 10).get("error") == "FRAUD_BLOCK")
    rpc("delete_account", p_phone=a, p_token=ta, p_pin=PIN)
    check("sign up again", sign_up(a).get("ok"))
    ta2 = login(a)
    check("the new account is still blocked (same recent history)", pay(a, ta2, b, 10).get("error") == "FRAUD_BLOCK")
    check("but the app shows no transactions", state(a, ta2)["transactions"] == [])
    loose()


def main():
    global args
    ap = argparse.ArgumentParser()
    ap.add_argument("--pg", required=True)
    args = ap.parse_args()
    saved = sql("select key, value from public.app_settings", fetch=True)
    tests = [t_delete_requires_pin_and_session, t_hidden_for_user_kept_on_server, t_reopen_starts_fresh,
             t_taken_and_cooldown, t_admin_disabled_stays_closed, t_delete_twice_incarnations,
             t_parallel_resignup, t_rules_survive_reopen]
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
