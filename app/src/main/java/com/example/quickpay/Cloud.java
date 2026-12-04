package com.example.quickpay;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;

/**
 * All the talking to the online database (Supabase) is here.
 *
 * The app never touches the tables. It only calls functions (see supabase.sql):
 *   sign_up, sign_in, sign_out, get_state, check_receiver, transfer, record_rejected,
 *   check_pin, change_pin, delete_account
 * The PIN is checked and the money is moved INSIDE the server, so a modified app cannot cheat.
 * After sign_in the server gives a session token, and every other call must send it.
 *
 * The local SQLite database (DatabaseHelper) is only a fast copy of this data.
 * startSync() asks the server for the newest data every few seconds and refreshes that copy.
 *
 * Every Done / answer runs on the main (UI) thread, so screens can use it directly.
 */
public class Cloud {
    public interface Done {
        void run(String result); // OK or the message to show to the user
    }

    public static final String OK = "OK";
    public static final String WRONG = "WRONG"; // checkPin: the PIN does not match
    public static final String TG_REQUIRED = "TG_REQUIRED"; // login / sign-up: the user must approve on Telegram first

    private static final int POLL_MS = 5000;

    // one worker: the requests run one after the other, so an old answer never hides a newer one
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Handler UI = new Handler(Looper.getMainLooper());

    // ---- sync state ----
    private static Context appCtx;
    private static String syncPhone = "";
    private static boolean polling;
    private static int generation;
    private static Runnable onChange;
    private static int lastUnread = -1;   // unread count of the last get_state (-1 = not known yet)
    private static final Map<String, String> MEMORY_TOKENS = new ConcurrentHashMap<>();
    private static volatile String deviceHeader = "";   // sent as x-device-id; the server only keeps its hash

    /** Remember this installation's device id so every call can send it. */
    private static void bind(Context ctx) {
        if (ctx != null && deviceHeader.isEmpty()) deviceHeader = DeviceId.get(ctx);
    }

    // ---------------- talking to the server ----------------

    private interface Reply {
        void run(JSONObject json, Exception error);
    }

    private static class ServerError extends IOException {
        final int code;

        ServerError(int code, String body) {
            super("HTTP " + code + ": " + body);
            this.code = code;
        }
    }

    private static void rpc(String function, JSONObject args, Reply reply) {
        IO.execute(() -> {
            JSONObject json = null;
            Exception error = null;
            try {
                json = call(function, args);
            } catch (Exception e) {
                Log.e("Cloud", function + " failed", e);
                error = e;
            }
            final JSONObject j = json;
            final Exception er = error;
            UI.post(() -> reply.run(j, er));
        });
    }

    private static JSONObject call(String function, JSONObject args) throws Exception {
        URL url = new URL(SupabaseConfig.URL + "/rest/v1/rpc/" + function);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        try {
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("apikey", SupabaseConfig.KEY);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "application/json");
            if (!deviceHeader.isEmpty()) c.setRequestProperty("x-device-id", deviceHeader);
            try (OutputStream os = c.getOutputStream()) {
                os.write(args.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = read(is);
            // 3xx too: e.g. HTTP 300 = PostgREST "ambiguous function" must not look like success
            if (code >= 300) {
                throw new ServerError(code, text);
            }
            return new JSONObject(text);
        } finally {
            c.disconnect();
        }
    }

    private static String read(InputStream is) throws IOException {
        if (is == null) {
            return "";
        }
        try (InputStream in = is) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        }
    }

    private static JSONObject args(Object... keyValue) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < keyValue.length; i += 2) {
                o.put((String) keyValue[i], keyValue[i + 1]);
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences("cashwing", Context.MODE_PRIVATE);
    }

    // Forgets everything this phone keeps about an account: local copy, "seen" markers, saved PIN, session.
    // The server keeps its own full record; this only makes the app look like a fresh install for this number.
    private static void forgetLocal(Context ctx, String phone) {
        DatabaseHelper.writer(ctx).wipeAccount(phone);
        prefs(ctx).edit().remove("seen_" + phone).remove("notif_last_" + phone).remove("epoch_" + phone).apply();
        lastUnread = -1;
    }

    private static String token(Context ctx, String phone) {
        bind(ctx);
        String value = MEMORY_TOKENS.get(phone);
        if (value != null && !value.isEmpty()) return value;
        return SessionStore.get(ctx, phone);
    }

    /** Save the current signed-in session only after the user explicitly opts in. */
    public static boolean rememberSession(Context ctx, String phone) {
        String value = token(ctx, phone);
        if (value.isEmpty()) return false;
        try {
            SessionStore.save(ctx, phone, value);
            return true;
        } catch (Exception e) {
            Log.e("Cloud", "Could not encrypt saved session", e);
            return false;
        }
    }

    /** Declining remember-me clears any previously saved account, but keeps this live session. */
    public static void forgetSavedSession(Context ctx) {
        SessionStore.clear(ctx);
    }

    public static String savedPhone(Context ctx) {
        return SessionStore.savedPhone(ctx);
    }

    public interface ResumeDone { void run(String phone, String error); }

    /** Restore and verify the opted-in session before skipping the login screen. */
    public static void restoreSavedSession(Context ctx, ResumeDone done) {
        bind(ctx);
        String phone = SessionStore.savedPhone(ctx);
        if (phone.isEmpty()) { done.run("", ""); return; }
        String savedToken = SessionStore.get(ctx, phone);
        if (savedToken.isEmpty()) {
            SessionStore.clear(ctx);
            done.run("", ctx.getString(R.string.err_session));
            return;
        }
        MEMORY_TOKENS.put(phone, savedToken);
        rpc("get_state", args("p_phone", phone, "p_token", savedToken), (j, e) -> {
            if (e != null) {
                // A temporary network/server problem must not erase the user's saved login.
                done.run("", failure(ctx, e));
                return;
            }
            String err = j == null ? "AUTH" : j.optString("error", "");
            if (j != null && err.isEmpty()) {
                applyState(ctx.getApplicationContext(), phone, j);
                startSync(ctx, phone);
                done.run(phone, "");
            } else {
                if ("AUTH".equals(err)) {
                    MEMORY_TOKENS.remove(phone);
                    SessionStore.clear(ctx);
                }
                done.run("", common(ctx, err.isEmpty() ? "AUTH" : err));
            }
        });
    }

    // the message for a call that could not reach the server or that the server refused
    private static String failure(Context ctx, Exception e) {
        if (e instanceof ServerError) {
            String detail = "";
            try {
                String m = e.getMessage();
                int i = m == null ? -1 : m.indexOf('{');
                if (i >= 0) {
                    JSONObject b = new JSONObject(m.substring(i));
                    detail = b.optString("message", b.optString("code", ""));
                }
            } catch (Exception ignored) { }
            // errors raised by the database guards (frozen accounts) get a clear message instead of "server error"
            if (detail.contains("ACCOUNT_FROZEN")) return ctx.getString(R.string.err_frozen);
            if (detail.contains("RECEIVER_UNAVAILABLE")) return ctx.getString(R.string.err_receiver_unavailable);
            if (detail.contains("REOPEN_BLOCKED")) return ctx.getString(R.string.err_reopen_blocked);
            if (detail.length() > 80) detail = detail.substring(0, 80);
            return ctx.getString(R.string.err_server) + " (" + ((ServerError) e).code + ")"
                    + (detail.isEmpty() ? "" : "\n" + detail);
        }
        return ctx.getString(R.string.err_network);
    }

    // the message for an error code that every call can get
    private static String common(Context ctx, String code) {
        if (code.equals("AUTH")) {
            return ctx.getString(R.string.err_session);
        }
        if (code.equals("LOCKED")) {
            return ctx.getString(R.string.err_locked);
        }
        if (code.equals("QR_EXPIRED") || code.equals("QR_INVALID")) {
            return ctx.getString(R.string.err_qr_expired);
        }
        if (code.equals("BAD_NAME")) {
            return ctx.getString(R.string.err_name_range);
        }
        if (code.equals("BAD_PIN")) {
            return ctx.getString(R.string.err_pin_range);
        }
        if (code.equals("RECEIVER_UNAVAILABLE")) {
            return ctx.getString(R.string.err_receiver_unavailable);
        }
        if (code.equals("RATE_LIMIT")) {
            return ctx.getString(R.string.err_rate_limit);
        }
        if (code.equals("DEVICE_LIMIT")) {
            return ctx.getString(R.string.err_device_limit);
        }
        if (code.equals("TG_INVALID")) {
            return ctx.getString(R.string.err_tg_invalid);
        }
        if (code.equals("TG_DISABLED")) {
            return ctx.getString(R.string.err_tg_disabled);
        }
        if (code.equals("OTP_REQUIRED")) {
            return ctx.getString(R.string.err_otp_unsupported);
        }
        return ctx.getString(R.string.err_server) + " (" + code + ")";
    }

    // ---------------- account ----------------

    /** error == null means success; code is the recovery code (shown to the user once). */
    public interface CodeResult { void run(String error, String code); }

    public static void createUser(Context ctx, String name, String phone, String pin, CodeResult done) {
        createUser(ctx, name, phone, pin, null, done);
    }

    /** proof = the approved Telegram request (null the first time; the server answers TG_REQUIRED when it is needed). */
    public static void createUser(Context ctx, String name, String phone, String pin, TgProof proof, CodeResult done) {
        bind(ctx);
        JSONObject a = args("p_name", name, "p_phone", phone, "p_pin", pin, "p_device_id", DeviceId.get(ctx));
        putProof(a, proof);
        rpc("sign_up", a, (j, e) -> {
            if (e != null) {
                done.run(failure(ctx, e), null);
                return;
            }
            String err = j.optString("error", "");
            if (err.equals(TG_REQUIRED)) {
                done.run(TG_REQUIRED, null);
            } else if (err.isEmpty()) {
                forgetLocal(ctx, phone);   // a re-registered number starts clean on this phone too
                DatabaseHelper.writer(ctx).saveUser(phone, name, 20000, true);
                done.run(null, j.optString("recovery_code", ""));
            } else if (err.equals("TAKEN")) {
                done.run(ctx.getString(R.string.err_phone_registered), null);
            } else if (err.equals("REOPEN_WAIT")) {
                done.run(ctx.getString(R.string.err_reopen_wait, Math.max(1, j.optInt("hours", 1))), null);
            } else if (err.equals("BAD_PHONE")) {
                done.run(ctx.getString(R.string.err_phone_mobile), null);
            } else if (err.equals("BAD_PIN")) {
                done.run(ctx.getString(R.string.err_pin_range), null);
            } else {
                done.run(common(ctx, err), null);
            }
        });
    }

    // A new recovery code for the signed-in user (the old code stops working). Needs the PIN.
    public static void createRecoveryCode(Context ctx, String phone, String pin, CodeResult done) {
        rpc("create_recovery_code", args("p_phone", phone, "p_token", token(ctx, phone), "p_pin", pin), (j, e) -> {
            if (e != null) {
                done.run(failure(ctx, e), null);
                return;
            }
            String err = j.optString("error", "");
            if (err.isEmpty()) {
                done.run(null, j.optString("code", ""));
            } else if (err.equals("WRONG")) {
                done.run(ctx.getString(R.string.err_wrong_current_pin), null);
            } else {
                done.run(common(ctx, err), null);
            }
        });
    }

    // Forgotten PIN: choose a new one with the recovery code. Returns the next recovery code.
    public static void recoverPin(Context ctx, String phone, String code, String newPin, CodeResult done) {
        rpc("reset_pin", args("p_phone", phone, "p_code", code, "p_new_pin", newPin), (j, e) -> {
            if (e != null) {
                done.run(failure(ctx, e), null);
                return;
            }
            String err = j.optString("error", "");
            if (err.isEmpty()) {
                done.run(null, j.optString("code", ""));
            } else if (err.equals("WRONG_CODE")) {
                done.run(j.has("left")
                        ? ctx.getString(R.string.err_wrong_code, j.optInt("left", 0))
                        : ctx.getString(R.string.err_wrong_code_generic), null);
            } else if (err.equals("CODE_LOCKED")) {
                done.run(ctx.getString(R.string.err_code_locked, j.optInt("minutes", 15)), null);
            } else {
                done.run(common(ctx, err), null);
            }
        });
    }

    // Login with a limit: after 3 wrong PINs the account is locked for 5 minutes (the server counts).
    public static void login(Context ctx, String phone, String pin, Done done) {
        login(ctx, phone, pin, null, done);
    }

    /** proof = the approved Telegram request (null the first time). done gets TG_REQUIRED when the user must approve. */
    public static void login(Context ctx, String phone, String pin, TgProof proof, Done done) {
        bind(ctx);
        JSONObject a = args("p_phone", phone, "p_pin", pin, "p_device_id", DeviceId.get(ctx),
                "p_device_label", DeviceId.label());
        putProof(a, proof);
        rpc("sign_in", a, (j, e) -> {
            if (e != null) {
                done.run(failure(ctx, e));
                return;
            }
            String err = j.optString("error", "");
            if (err.equals(TG_REQUIRED)) {
                done.run(TG_REQUIRED);
            } else if (err.isEmpty()) {
                String session = j.optString("token", "");
                if (session.isEmpty()) { done.run(ctx.getString(R.string.err_session)); return; }
                MEMORY_TOKENS.put(phone, session);
                DatabaseHelper.writer(ctx).saveUser(phone, j.optString("name", ""),
                        j.optDouble("balance", 0), true);
                done.run(OK);
            } else if (err.equals("WRONG")) {
                done.run(ctx.getString(R.string.err_wrong_attempts, j.optInt("left", 0)));
            } else if (err.equals("NOT_FOUND")) {
                done.run(ctx.getString(R.string.err_wrong_phone_pin));
            } else {
                done.run(common(ctx, err));
            }
        });
    }

    // ---------------- Telegram approval ----------------

    /** What the app keeps after the user approved on Telegram; sent once with the PIN. */
    public static final class TgProof {
        public final String challengeId;
        public final String verifier;
        public TgProof(String challengeId, String verifier) {
            this.challengeId = challengeId;
            this.verifier = verifier;
        }
    }

    public static final class TgStart {
        public String error = "";        // empty = success, otherwise the message to show
        public String challengeId = "";
        public String link = "";
        public int matchNo;
    }

    public interface TgStartDone { void run(TgStart result); }

    private static void putProof(JSONObject a, TgProof proof) {
        if (proof == null) return;
        try {
            a.put("p_tg_challenge", proof.challengeId);
            a.put("p_tg_verifier", proof.verifier);
        } catch (JSONException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** purpose: "LOGIN" or "SIGNUP". Only the SHA-256 of the verifier leaves the phone. */
    public static void tgStart(Context ctx, String phone, String purpose, String verifier, TgStartDone done) {
        bind(ctx);
        rpc("tg_start", args("p_phone", phone, "p_purpose", purpose, "p_device_id", DeviceId.get(ctx),
                "p_verifier_hash", DeviceId.sha256Hex(verifier), "p_device_label", DeviceId.label()), (j, e) -> {
            TgStart r = new TgStart();
            if (e != null) {
                r.error = failure(ctx, e);
            } else {
                String err = j.optString("error", "");
                if (err.isEmpty()) {
                    r.challengeId = j.optString("challenge_id", "");
                    r.link = j.optString("link", "");
                    r.matchNo = j.optInt("match_no", 0);
                    if (r.challengeId.isEmpty() || r.link.isEmpty() || r.matchNo == 0) r.error = common(ctx, "BAD_REQUEST");
                } else if (err.equals("TAKEN")) {
                    r.error = ctx.getString(R.string.err_phone_registered);
                } else if (err.equals("BAD_PHONE")) {
                    r.error = ctx.getString(R.string.err_phone_mobile);
                } else {
                    r.error = common(ctx, err);
                }
            }
            done.run(r);
        });
    }

    /** done gets PENDING, PHONE_OK, APPROVED, DENIED, EXPIRED, or "ERROR:" + a message. */
    public static void tgPoll(Context ctx, String challengeId, String verifier, Done done) {
        bind(ctx);
        rpc("tg_poll", args("p_challenge", challengeId, "p_verifier", verifier), (j, e) -> {
            if (e != null) {
                done.run("ERROR:" + failure(ctx, e));
                return;
            }
            String err = j.optString("error", "");
            done.run(err.isEmpty() ? j.optString("status", "EXPIRED") : "ERROR:" + common(ctx, err));
        });
    }

    // forgets the session on this phone and on the server
    public static void logout(Context ctx, String phone) {
        String t = token(ctx, phone);
        MEMORY_TOKENS.remove(phone);
        SessionStore.clear(ctx);
        stopSync();
        if (!t.isEmpty()) {
            rpc("sign_out", args("p_phone", phone, "p_token", t), (j, e) -> { });
        }
    }

    // OK if the PIN is right, WRONG if not, or an error message
    public static void checkPin(Context ctx, String phone, String pin, Done done) {
        rpc("check_pin", args("p_phone", phone, "p_token", token(ctx, phone), "p_pin", pin), (j, e) -> {
            if (e != null) {
                done.run(failure(ctx, e));
                return;
            }
            String err = j.optString("error", "");
            if (err.isEmpty()) {
                done.run(OK);
            } else if (err.equals("WRONG")) {
                done.run(WRONG);
            } else {
                done.run(common(ctx, err));
            }
        });
    }

    public static void changePin(Context ctx, String phone, String oldPin, String newPin, Done done) {
        rpc("change_pin", args("p_phone", phone, "p_token", token(ctx, phone),
                "p_old_pin", oldPin, "p_new_pin", newPin), (j, e) -> {
            if (e != null) {
                done.run(failure(ctx, e));
                return;
            }
            String err = j.optString("error", "");
            if (err.isEmpty()) {
                done.run(OK);
            } else if (err.equals("WRONG")) {
                done.run(ctx.getString(R.string.err_wrong_current_pin));
            } else if (err.equals("BAD_PIN")) {
                done.run(ctx.getString(R.string.err_pin_range));
            } else {
                done.run(common(ctx, err));
            }
        });
    }

    // The account is switched off, but its transactions stay, so the other users
    // keep a correct history (they see "Deleted account").
    public static void deleteUser(Context ctx, String phone, String pin, Done done) {
        rpc("delete_account", args("p_phone", phone, "p_token", token(ctx, phone), "p_pin", pin), (j, e) -> {
            if (e != null) {
                done.run(failure(ctx, e));
                return;
            }
            String err = j.optString("error", "");
            if (err.isEmpty()) {
                stopSync();
                forgetLocal(ctx, phone);
                DatabaseHelper.writer(ctx).deactivate(phone);
                DevicePinManager.clear(ctx, phone);
                MEMORY_TOKENS.remove(phone);
                SessionStore.clear(ctx);
                done.run(OK);
            } else if (err.equals("WRONG")) {
                done.run(ctx.getString(R.string.err_wrong_pin));
            } else {
                done.run(common(ctx, err));
            }
        });
    }

    // ---------------- admin / customer support (the server decides; the app only asks) ----------------

    public interface AdminCheck { void run(boolean admin); }
    public interface JsonResult { void run(String error, JSONObject json); }

    public static void isAdmin(Context ctx, String phone, AdminCheck done) {
        rpc("is_admin", args("p_phone", phone, "p_token", token(ctx, phone)), (j, e) ->
                done.run(e == null && j.optBoolean("admin", false)));
    }

    public static void adminLookup(Context ctx, String phone, String pin, String target, JsonResult done) {
        rpc("admin_lookup", args("p_phone", phone, "p_token", token(ctx, phone), "p_pin", pin, "p_target", target), (j, e) -> {
            if (e != null) {
                done.run(failure(ctx, e), null);
                return;
            }
            String err = j.optString("error", "");
            if (err.isEmpty()) {
                done.run(null, j);
            } else if (err.equals("WRONG")) {
                done.run(ctx.getString(R.string.err_wrong_pin), null);
            } else if (err.equals("BAD_PHONE")) {
                done.run(ctx.getString(R.string.err_phone_mobile), null);
            } else {
                done.run(common(ctx, err), null);
            }
        });
    }

    /** action: FREEZE, UNFREEZE or SIGNOUT. The server answers with the account's full history, like adminLookup. */
    public static void adminAction(Context ctx, String phone, String pin, String action, String target,
                                   String reason, JsonResult done) {
        rpc("admin_action", args("p_phone", phone, "p_token", token(ctx, phone), "p_pin", pin,
                "p_action", action, "p_target", target, "p_reason", reason), (j, e) -> {
            if (e != null) {
                done.run(failure(ctx, e), null);
                return;
            }
            String err = j.optString("error", "");
            if (err.isEmpty()) {
                done.run(null, j);
            } else if (err.equals("WRONG")) {
                done.run(ctx.getString(R.string.err_wrong_pin), null);
            } else if (err.equals("BAD_PHONE")) {
                done.run(ctx.getString(R.string.err_phone_mobile), null);
            } else if (err.equals("NOT_FOUND")) {
                done.run(ctx.getString(R.string.err_receiver_not_found), null);
            } else {
                done.run(common(ctx, err), null);
            }
        });
    }

    // ---------------- money ----------------

    // OK if the receiver can get money (the charity fund always can)
    public static void checkReceiver(Context ctx, String receiver, Done done) {
        if (Charities.isCharity(receiver)) {
            done.run(OK);
            return;
        }
        String phone = syncPhone;
        if (phone.isEmpty()) {
            done.run(ctx.getString(R.string.err_session));
            return;
        }
        rpc("check_receiver", args("p_phone", phone, "p_token", token(ctx, phone),
                "p_receiver", receiver), (j, e) -> {
            if (e != null) {
                done.run(failure(ctx, e));
                return;
            }
            String err = j.optString("error", "");
            if (err.isEmpty()) {
                DatabaseHelper.writer(ctx).saveOtherUser(receiver, j.optString("name", ""), true);
                done.run(OK);
            } else if (err.equals("NOT_FOUND")) {
                done.run(ctx.getString(R.string.err_receiver_not_found));
            } else {
                done.run(common(ctx, err));
            }
        });
    }

    // all the steps happen together or none of them happens (one database transaction in the server)
    public static void transfer(Context ctx, String sender, String receiver, double amount, Done done) {
        transfer(ctx, sender, receiver, amount, "", "", done);
    }

    public static void transfer(Context ctx, String sender, String receiver, double amount,
                                String pin, String qrToken, Done done) {
        transfer(ctx, sender, receiver, amount, pin, qrToken, java.util.UUID.randomUUID().toString(), done);
    }

    /**
     * requestId is the idempotency key: make ONE per confirm screen and send the same one on every retry.
     * If the first request reached the server but the answer was lost (bad network), the retry returns
     * the first result and the money is not moved twice.
     */
    public static void transfer(Context ctx, String sender, String receiver, double amount,
                                String pin, String qrToken, String requestId, Done done) {
        rpc("transfer", args("p_phone", sender, "p_token", token(ctx, sender),
                "p_receiver", receiver, "p_amount", amount, "p_pin", pin,
                "p_qr_token", (qrToken == null || qrToken.isEmpty()) ? JSONObject.NULL : qrToken,
                "p_request_id", (requestId == null || requestId.isEmpty()) ? JSONObject.NULL : requestId), (j, e) -> {
            if (e != null) {
                done.run(failure(ctx, e));
                return;
            }
            DatabaseHelper local = DatabaseHelper.writer(ctx);
            String err = j.optString("error", "");
            long ts = j.optLong("ts", System.currentTimeMillis());
            if (err.isEmpty()) {
                local.setBalance(sender, j.optDouble("balance", local.getBalance(sender) - amount));
                local.saveTransaction(ts, sender, receiver, amount, DatabaseHelper.COMPLETED);
                done.run(OK);
            } else if (err.equals("NO_MONEY")) {
                local.saveTransaction(ts, sender, receiver, amount, DatabaseHelper.REJECTED);
                done.run(ctx.getString(R.string.err_insufficient_balance));
            } else if (err.equals("SELF")) {
                done.run(ctx.getString(R.string.err_self_transfer));
            } else if (err.equals("NO_SENDER") || err.equals("NO_RECEIVER")) {
                done.run(ctx.getString(R.string.err_receiver_not_found));
            } else if (err.equals("BAD_AMOUNT")) {
                done.run(ctx.getString(R.string.err_amount_zero));
            } else if (err.equals("WRONG")) {
                done.run(ctx.getString(R.string.err_wrong_pin));
            } else if (err.equals("QR_EXPIRED") || err.equals("QR_INVALID")) {
                done.run(ctx.getString(R.string.err_qr_expired));
            } else if (err.equals("DAILY_LIMIT")) {
                done.run(ctx.getString(R.string.err_daily_limit));
            } else if (err.equals("REQUEST_REUSED")) {
                done.run(ctx.getString(R.string.err_request_reused));
            } else {
                done.run(common(ctx, err));
            }
        });
    }

    // a transfer that was refused (not enough money) is still saved in the history
    public static void recordRejected(Context ctx, String sender, String receiver, double amount) {
        rpc("record_rejected", args("p_phone", sender, "p_token", token(ctx, sender),
                "p_receiver", receiver, "p_amount", amount), (j, e) -> {
            if (e == null && j.optString("error", "").isEmpty()) {
                DatabaseHelper.writer(ctx).saveTransaction(j.optLong("ts", System.currentTimeMillis()),
                        sender, receiver, amount, DatabaseHelper.REJECTED);
            }
        });
    }

    // ---------------- rotating QR security ----------------

    public interface QrCreated { void run(String token, long expiresAtMs, String error); }
    public interface QrResolved { void run(String phone, String name, String error); }

    /** Create a fresh, server-issued, one-time QR token with a 20-second lifetime. */
    public static void createQr(Context ctx, String phone, QrCreated done) {
        rpc("create_qr", args("p_phone", phone, "p_token", token(ctx, phone)), (j, e) -> {
            if (e != null) { done.run("", 0L, failure(ctx, e)); return; }
            String err = j.optString("error", "");
            if (!err.isEmpty()) { done.run("", 0L, common(ctx, err)); return; }
            done.run(j.optString("token", ""), j.optLong("expires_at_ms", 0L), "");
        });
    }

    /** Resolve a scanned CashWing QR on the server; expired/replayed tokens are rejected. */
    public static void checkQrToken(Context ctx, String sender, String qrToken, QrResolved done) {
        rpc("check_qr", args("p_phone", sender, "p_token", token(ctx, sender), "p_qr_token", qrToken), (j, e) -> {
            if (e != null) { done.run("", "", failure(ctx, e)); return; }
            String err = j.optString("error", "");
            if (!err.isEmpty()) {
                if (err.equals("QR_EXPIRED") || err.equals("QR_INVALID")) {
                    done.run("", "", ctx.getString(R.string.err_qr_expired));
                } else {
                    done.run("", "", common(ctx, err));
                }
                return;
            }
            String receiver = j.optString("phone", "");
            String name = j.optString("name", "");
            if (!receiver.isEmpty()) DatabaseHelper.writer(ctx).saveOtherUser(receiver, name, true);
            done.run(receiver, name, "");
        });
    }

    public static void updateName(Context ctx, String phone, String name, Done done) {
        rpc("update_name", args("p_phone", phone, "p_token", token(ctx, phone), "p_name", name), (j, e) -> {
            if (e != null) { done.run(failure(ctx, e)); return; }
            String err = j.optString("error", "");
            if (err.isEmpty()) {
                DatabaseHelper.writer(ctx).saveOtherUser(phone, name, true);
                done.run(OK);
            } else if (err.equals("BAD_NAME")) {
                done.run(ctx.getString(R.string.err_name_range));
            } else {
                done.run(common(ctx, err));
            }
        });
    }

    // ---------------- favorites ----------------

    public static void saveFavorite(Context ctx, String phone, String fav, String alias, Done done) {
        rpc("save_favorite", args("p_phone", phone, "p_token", token(ctx, phone),
                "p_fav", fav, "p_alias", alias), (j, e) -> {
            if (e != null) { done.run(failure(ctx, e)); return; }
            String err = j.optString("error", "");
            if (err.isEmpty()) {
                DatabaseHelper.writer(ctx).saveFavorite(phone, fav, j.optString("alias", alias));
                changed();
                done.run(OK);
            } else if (err.equals("NOT_FOUND")) {
                done.run(ctx.getString(R.string.err_receiver_not_found));
            } else if (err.equals("SELF")) {
                done.run(ctx.getString(R.string.err_self_transfer));
            } else if (err.equals("TOO_MANY")) {
                done.run(ctx.getString(R.string.err_too_many_favorites));
            } else {
                done.run(common(ctx, err));
            }
        });
    }

    public static void removeFavorite(Context ctx, String phone, String fav, Done done) {
        rpc("remove_favorite", args("p_phone", phone, "p_token", token(ctx, phone), "p_fav", fav), (j, e) -> {
            if (e != null) { done.run(failure(ctx, e)); return; }
            String err = j.optString("error", "");
            if (err.isEmpty()) {
                DatabaseHelper.writer(ctx).deleteFavorite(phone, fav);
                changed();
                done.run(OK);
            } else {
                done.run(common(ctx, err));
            }
        });
    }

    // ---------------- notifications ----------------

    /** Downloads the notifications. announce = also show the new ones in the status bar. */
    public static void fetchNotifications(Context ctx, String phone, boolean announce) {
        Context app = ctx.getApplicationContext();
        rpc("list_notifications", args("p_phone", phone, "p_token", token(ctx, phone), "p_limit", 50), (j, e) -> {
            if (e != null || !j.optString("error", "").isEmpty()) {
                return;
            }
            JSONArray items = j.optJSONArray("items");
            if (items == null) {
                return;
            }
            DatabaseHelper local = DatabaseHelper.writer(app);
            SharedPreferences prefs = prefs(app);
            String key = "notif_last_" + phone;
            boolean baseline = !prefs.contains(key);   // first time on this phone: old ones are not "new"
            long lastShown = prefs.getLong(key, 0);
            long newest = lastShown;
            for (int i = items.length() - 1; i >= 0; i--) {   // oldest first
                JSONObject o = items.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                DatabaseHelper.Notif n = new DatabaseHelper.Notif();
                n.id = o.optLong("id", 0);
                n.type = o.optString("type", "");
                n.kind = o.optString("kind", "");
                n.amount = o.optDouble("amount", 0);
                n.other = o.isNull("other") ? "" : o.optString("other", "");
                n.extra = o.isNull("extra") ? "" : o.optString("extra", "");
                n.ts = o.optLong("ts", 0);
                n.read = o.optBoolean("read", false);
                local.saveNotification(phone, n);
                if (n.id > lastShown) {
                    newest = Math.max(newest, n.id);
                    if (announce && !baseline && !n.read) {
                        Notifier.show(app, phone, n);
                    }
                }
            }
            prefs.edit().putLong(key, newest).apply();
            changed();
        });
    }

    public static void markNotificationsRead(Context ctx, String phone) {
        rpc("mark_notifications_read", args("p_phone", phone, "p_token", token(ctx, phone)), (j, e) -> {
            if (e == null && j.optString("error", "").isEmpty()) {
                DatabaseHelper.writer(ctx).markAllRead(phone);
                lastUnread = 0;
                changed();
            }
        });
    }

    // ---------------- sync: server -> local copy ----------------

    // the screens that show data set this to refresh themselves when new data arrives
    public static void setOnChange(Runnable r) {
        onChange = r;
    }

    private static void changed() {
        if (onChange != null) {
            onChange.run();
        }
    }

    // Starts copying the data of this user from the server into the local database.
    // Safe to call many times: it does nothing if it is already running for this phone.
    public static void startSync(Context ctx, String phone) {
        if (polling && phone.equals(syncPhone)) {
            return;
        }
        stopSync();
        appCtx = ctx.getApplicationContext();
        syncPhone = phone;
        lastUnread = -1;
        polling = true;
        poll(generation);
    }

    public static void stopSync() {
        polling = false;
        generation++;
        syncPhone = "";
        onChange = null;
    }

    private static void poll(int gen) {
        if (!polling || gen != generation) {
            return;
        }
        Context ctx = appCtx;
        String phone = syncPhone;
        rpc("get_state", args("p_phone", phone, "p_token", token(ctx, phone)), (j, e) -> {
            if (!polling || gen != generation) {
                return;
            }
            if (e == null) {
                if (j.optString("error", "").isEmpty()) {
                    applyState(ctx, phone, j);
                } else if (j.optString("error", "").equals("AUTH")) {
                    return; // the session ended: stop asking
                }
            }
            UI.postDelayed(() -> poll(gen), POLL_MS);
        });
    }

    private static void applyState(Context ctx, String phone, JSONObject j) {
        DatabaseHelper local = DatabaseHelper.writer(ctx);
        // "epoch" grows each time this number is deleted and registered again. If this phone still holds
        // the copy of an older account (or has never recorded an epoch), drop it; the server sends the new data below.
        int epoch = j.optInt("epoch", 0);
        if (prefs(ctx).getInt("epoch_" + phone, -1) != epoch) {
            forgetLocal(ctx, phone);
            prefs(ctx).edit().putInt("epoch_" + phone, epoch).apply();
        }
        local.saveUser(phone, j.optString("name", ""), j.optDouble("balance", 0), j.optBoolean("active", true));

        // we need the names of the other people to show the history
        JSONArray people = j.optJSONArray("people");
        if (people != null) {
            for (int i = 0; i < people.length(); i++) {
                JSONObject p = people.optJSONObject(i);
                if (p == null) {
                    continue;
                }
                String other = p.optString("phone", "");
                if (other.isEmpty() || Charities.isCharity(other)) {
                    continue;
                }
                local.saveOtherUser(other, p.optString("name", ""), p.optBoolean("active", true));
            }
        }

        JSONArray favs = j.optJSONArray("favorites");
        if (favs != null) {
            java.util.ArrayList<DatabaseHelper.Favorite> list = new java.util.ArrayList<>();
            for (int i = 0; i < favs.length(); i++) {
                JSONObject f = favs.optJSONObject(i);
                if (f != null) {
                    list.add(new DatabaseHelper.Favorite(f.optString("phone", ""), f.optString("alias", "")));
                }
            }
            local.replaceFavorites(phone, list);
        }

        // new notifications on the server: download them (and show them in the status bar)
        int unread = j.optInt("unread", 0);
        if (unread != lastUnread) {
            lastUnread = unread;
            fetchNotifications(ctx, phone, true);
        }

        JSONArray txs = j.optJSONArray("transactions");
        if (txs != null) {
            SharedPreferences prefs = prefs(ctx);
            if (!prefs.contains("seen_" + phone)) {
                // first time on this phone: the old transfers are not "new money"
                long newest = 0;
                for (int i = 0; i < txs.length(); i++) {
                    JSONObject t = txs.optJSONObject(i);
                    if (t != null && phone.equals(t.optString("receiver", ""))
                            && DatabaseHelper.COMPLETED.equals(t.optString("status", ""))) {
                        newest = Math.max(newest, t.optLong("ts", 0));
                    }
                }
                prefs.edit().putLong("seen_" + phone, newest).apply();
            }
            for (int i = 0; i < txs.length(); i++) {
                JSONObject t = txs.optJSONObject(i);
                if (t == null) {
                    continue;
                }
                long ts = t.optLong("ts", 0);
                String sender = t.optString("sender", "");
                String receiver = t.optString("receiver", "");
                if (ts == 0 || sender.isEmpty() || receiver.isEmpty()) {
                    continue;
                }
                local.saveTransaction(ts, sender, receiver, t.optDouble("amount", 0), t.optString("status", ""));
            }
        }
        changed();
    }
}
