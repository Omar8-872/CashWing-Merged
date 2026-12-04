# Supabase setup

1. Open the Supabase project used by CashWing main (friend's project).
2. Go to **SQL Editor -> New query**.
3. Paste all of `supabase.sql` and press **Run**. This creates the schema and installs the transfer, account, profile-name, and rotating-QR functions. It can be run again to apply the updated functions.
4. Check `app/src/main/java/com/example/quickpay/SupabaseConfig.java` points to the same Supabase project.
5. Open `CashWing-Merged` in Android Studio and run the app.

The app calls Supabase RPC functions; it does not read or write the protected tables directly. SQLite on the device is only a local cache.

**Existing Firebase data is not migrated automatically.** The old CashWing Firebase project is not modified by this merge. Export/import is required to bring existing Firebase accounts and transactions into the friend's Supabase database.


## Financial core v2 (ledger, idempotency, account locks)

- `supabase.sql` is still one file: paste it all and Run. It is safe to run on a database that already has users:
  existing balances are copied into the ledger as OPENING entries (once).
- **Run the new `supabase.sql` BEFORE installing the new app.** The old app keeps working with the new SQL.
- Check the money any time: `select * from public.reconcile();` in the SQL Editor. **No rows = everything matches.**
- Tests: `python3 tests/concurrency_test.py --url https://XXXX.supabase.co --key ANON_KEY` (test project only),
  or `--pg "postgresql://..."` for the full ledger checks.
- Daily sending limit: `c_daily_limit` inside `transfer()` (100000 per 24 hours).
