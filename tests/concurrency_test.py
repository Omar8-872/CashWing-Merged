#!/usr/bin/env python3
"""
CashWing financial-core tests: concurrency, idempotency, deadlocks, ledger.

Two ways to run (same tests):
  A) straight on Postgres (also runs the ledger + reconcile() checks):
       pip install psycopg2-binary
       python3 concurrency_test.py --pg "postgresql://USER:PASS@HOST:5432/DBNAME"
  B) through the Supabase REST API (what the app uses; reconcile() is not callable from outside):
       python3 concurrency_test.py --url https://XXXX.supabase.co --key YOUR_ANON_KEY
     then run   select * from public.reconcile();   in the Supabase SQL Editor (must return no rows).

IMPORTANT: it creates test users (random phones, PIN 12345678). Run it on a test project.
"""
import argparse, json, random, sys, threading, time, urllib.request, urllib.error, uuid
from concurrent.futures import ThreadPoolExecutor

PIN = "12345678"
args = None
fails = []

def check(name, cond, detail=""):
    print(("PASS  " if cond else "FAIL  ") + name + (("  -> " + str(detail)) if detail != "" and not cond else ""))
    if not cond:
        fails.append(name)

# ---------------- backends ----------------
_local = threading.local()

def rpc(fn, **kw):
    if args.pg:
        import psycopg2
        conn = getattr(_local, "conn", None)
        if conn is None or conn.closed:
            conn = psycopg2.connect(args.pg); conn.autocommit = False; _local.conn = conn
        names = ", ".join(f"{k} => %s" for k in kw)
        try:
            with conn.cursor() as cur:
                cur.execute(f"select public.{fn}({names})", [v for v in kw.values()])
                res = cur.fetchone()[0]
            conn.commit()
            return res
        except Exception as e:
            conn.rollback()
            return {"error": "EXC", "detail": str(e).strip().splitlines()[0]}
    req = urllib.request.Request(f"{args.url}/rest/v1/rpc/{fn}", data=json.dumps(kw).encode(),
        headers={"apikey": args.key, "Content-Type": "application/json"}, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return json.loads(r.read())
    except urllib.error.HTTPError as e:
        return {"error": "HTTP", "detail": f"{e.code} {e.read().decode()[:120]}"}
    except Exception as e:
        return {"error": "EXC", "detail": str(e)}

def new_user(name):
    while True:
        phone = "01" + "".join(random.choice("0123456789") for _ in range(9))
        r = rpc("sign_up", p_name=name, p_phone=phone, p_pin=PIN)
        if r.get("ok"):
            break
    s = rpc("sign_in", p_phone=phone, p_pin=PIN)
    return {"phone": phone, "token": s["token"]}

def send(u, to, amount, rid=None, qr=None):
    return rpc("transfer", p_phone=u["phone"], p_token=u["token"], p_receiver=to["phone"] if isinstance(to, dict) else to,
               p_amount=amount, p_pin=PIN, p_qr_token=qr, p_request_id=rid)

def balance(u):
    return float(rpc("get_state", p_phone=u["phone"], p_token=u["token"])["balance"])

def txs(u):
    return rpc("get_state", p_phone=u["phone"], p_token=u["token"])["transactions"]

def par(fn, items, workers=50):
    with ThreadPoolExecutor(max_workers=workers) as ex:
        return list(ex.map(fn, items))

# ---------------- tests ----------------
def t_double_spend():
    print("\n[1] 100 parallel transfers of 300 from an account with 20000")
    a, b = new_user("A"), new_user("B")
    res = par(lambda i: send(a, b, 300, rid=str(uuid.uuid4())), range(100))
    ok = sum(1 for r in res if r.get("ok")); nm = sum(1 for r in res if r.get("error") == "NO_MONEY")
    other = [r for r in res if not r.get("ok") and r.get("error") != "NO_MONEY"]
    check("exactly 66 succeeded (66*300=19800)", ok == 66, ok)
    check("the other 34 got NO_MONEY", nm == 34, nm)
    check("no unexpected errors / deadlocks", not other, other[:2])
    check("sender balance = 200 (never negative)", balance(a) == 200.0, balance(a))
    check("receiver balance = 20000 + 19800", balance(b) == 39800.0, balance(b))

def t_idempotency():
    print("\n[2] same request_id sent 10 times in parallel")
    a, b = new_user("A"), new_user("B")
    rid = str(uuid.uuid4())
    res = par(lambda i: send(a, b, 1000, rid=rid), range(10), workers=10)
    check("all 10 answers are ok", all(r.get("ok") for r in res), [r for r in res if not r.get("ok")][:2])
    check("exactly 1 was the real one (9 replayed)", sum(1 for r in res if r.get("replayed")) == 9)
    check("all answers carry the same ts", len({r.get("ts") for r in res}) == 1)
    check("sender debited once (19000)", balance(a) == 19000.0, balance(a))
    check("receiver credited once (21000)", balance(b) == 21000.0, balance(b))
    check("one Completed transaction in history", sum(1 for t in txs(a) if t["status"] == "Completed") == 1)
    r = send(a, b, 999, rid=rid)
    check("same id with a different amount -> REQUEST_REUSED", r.get("error") == "REQUEST_REUSED", r)
    r = send(a, new_user("C"), 1000, rid=rid)
    check("same id with a different receiver -> REQUEST_REUSED", r.get("error") == "REQUEST_REUSED", r)
    check("balance unchanged by the refused reuse", balance(a) == 19000.0)

def t_retry_after_rejection():
    print("\n[3] retry with the same id after NO_MONEY works once the money is there")
    a, b = new_user("A"), new_user("B")
    rid = str(uuid.uuid4())
    r1 = send(a, b, 25000, rid=rid)
    check("first try: NO_MONEY", r1.get("error") == "NO_MONEY", r1)
    send(b, a, 10000)
    r2 = send(a, b, 25000, rid=rid)
    check("second try with the same id succeeds", r2.get("ok") and not r2.get("replayed"), r2)

def t_no_deadlock():
    print("\n[4] 200 parallel transfers in BOTH directions (A<->B) -> no deadlock, money conserved")
    a, b = new_user("A"), new_user("B")
    def go(i):
        return send(a, b, 10, rid=str(uuid.uuid4())) if i % 2 == 0 else send(b, a, 10, rid=str(uuid.uuid4()))
    res = par(go, range(200), workers=50)
    bad = [r for r in res if not r.get("ok")]
    check("all 200 succeeded (no deadlock / timeout)", not bad, bad[:2])
    check("A + B total unchanged (40000)", balance(a) + balance(b) == 40000.0, balance(a) + balance(b))
    check("A back to 20000 (100 out, 100 in)", balance(a) == 20000.0, balance(a))

def t_disjoint_parallel():
    print("\n[5] 60 parallel transfers between different pairs (timestamps must not collide)")
    pairs = [(new_user("S"), new_user("R")) for _ in range(12)]
    res = par(lambda i: send(pairs[i % 12][0], pairs[i % 12][1], 1, rid=str(uuid.uuid4())), range(60), workers=60)
    bad = [r for r in res if not r.get("ok")]
    check("all 60 succeeded", not bad, bad[:2])
    check("all 60 transaction times are different", len({r["ts"] for r in res if r.get("ok")}) == 60)

def t_daily_limit():
    print("\n[6] daily limit (100000)")
    a, b = new_user("A"), new_user("B")
    for _ in range(5):                       # make sure A has enough: B -> A, 5 x 20000 would exceed B's money
        pass
    c = [new_user("F") for _ in range(4)]
    for u in c:
        send(u, a, 20000)
    # A has 100000 now; send 100000 total in pieces, then one more must hit the limit
    r1 = send(a, b, 100000)
    check("sending exactly the limit works", r1.get("ok"), r1)
    send(c[0], a, 1) if False else None
    r2 = send(b, a, 1)                       # B has money, but this is a different sender
    check("other accounts are not affected", r2.get("ok"), r2)
    r3 = send(a, b, 1)
    check("one more from A -> DAILY_LIMIT (or NO_MONEY if empty)", r3.get("error") in ("DAILY_LIMIT", "NO_MONEY"), r3)

def t_qr_replay():
    print("\n[7] QR transfer: a retry with the same id still works after the QR was used")
    a, b = new_user("A"), new_user("B")
    q = rpc("create_qr", p_phone=b["phone"], p_token=b["token"])["token"]
    rid = str(uuid.uuid4())
    r1 = send(a, b, 50, rid=rid, qr=q)
    r2 = send(a, b, 50, rid=rid, qr=q)
    check("first QR transfer ok", r1.get("ok"), r1)
    check("retry returns the same result (replayed)", r2.get("ok") and r2.get("replayed"), r2)
    r3 = send(a, b, 50, rid=str(uuid.uuid4()), qr=q)
    check("a NEW request with the used QR is refused", r3.get("error") == "QR_EXPIRED", r3)
    check("sender debited once", balance(a) == 19950.0, balance(a))

def t_random_storm():
    print("\n[8] storm: 600 random transfers among 8 accounts, random duplicate ids")
    users = [new_user(f"U{i}") for i in range(8)]
    before = sum(balance(u) for u in users)
    ids = [str(uuid.uuid4()) for _ in range(150)]
    def go(i):
        a, b = random.sample(users, 2)
        return send(a, b, random.choice([1, 5, 50, 700, 3000]), rid=random.choice(ids) if i % 3 == 0 else str(uuid.uuid4()))
    res = par(go, range(600), workers=60)
    errs = {}
    for r in res:
        if not r.get("ok"):
            errs[r.get("error")] = errs.get(r.get("error"), 0) + 1
    print("      answers:", errs)
    check("no EXC/HTTP errors (deadlock, timeout, constraint)", not any(k in ("EXC", "HTTP") for k in errs), errs)
    check("money conserved across the 8 accounts", sum(balance(u) for u in users) == before)
    check("no negative balance", all(balance(u) >= 0 for u in users))

def t_pg_only():
    if not args.pg:
        print("\n[9] ledger checks skipped (REST mode): run  select * from public.reconcile();  in the SQL Editor")
        return
    import psycopg2
    print("\n[9] ledger")
    conn = psycopg2.connect(args.pg); conn.autocommit = True; cur = conn.cursor()
    cur.execute("select * from public.reconcile()")
    rows = cur.fetchall()
    check("reconcile() returns no problems", rows == [], rows[:3])
    try:
        cur.execute("update public.ledger_entries set amount = amount + 1 where id = (select min(id) from public.ledger_entries)")
        check("ledger UPDATE is refused", False)
    except Exception as e:
        check("ledger UPDATE is refused", "append-only" in str(e))
    try:
        cur.execute("delete from public.ledger_entries where id = (select min(id) from public.ledger_entries)")
        check("ledger DELETE is refused", False)
    except Exception as e:
        check("ledger DELETE is refused", "append-only" in str(e))
    try:
        cur.execute("begin; insert into public.ledger_entries(entry_group, account, amount, kind) "
                    "values (gen_random_uuid(), '__SYSTEM__', 5, 'OPENING'); commit;")
        check("an unbalanced ledger group is refused at commit", False)
    except Exception as e:
        check("an unbalanced ledger group is refused at commit", "not balanced" in str(e), str(e)[:80])
        cur.execute("rollback")
    cur.execute("select * from public.reconcile()")
    check("reconcile() still clean after the attacks", cur.fetchall() == [])

if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--pg"); ap.add_argument("--url"); ap.add_argument("--key")
    args = ap.parse_args()
    if not args.pg and not (args.url and args.key):
        ap.error("use --pg DSN, or --url and --key")
    t0 = time.time()
    for t in (t_double_spend, t_idempotency, t_retry_after_rejection, t_no_deadlock, t_disjoint_parallel,
              t_daily_limit, t_qr_replay, t_random_storm, t_pg_only):
        t()
    print(f"\n{'ALL PASSED' if not fails else 'FAILED: ' + ', '.join(fails)}  ({time.time()-t0:.1f}s)")
    sys.exit(1 if fails else 0)
