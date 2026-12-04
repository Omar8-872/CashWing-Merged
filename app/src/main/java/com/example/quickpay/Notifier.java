package com.example.quickpay;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import java.util.Locale;

/**
 * Notifications of the account (they come from the server, see notifications in supabase.sql):
 *   RECEIVED  money received            SENT      transfer sent
 *   ACCOUNT   account data changed      SECURITY  sign-in, wrong PIN, lock, PIN changed
 * This class writes their texts and shows them in the status bar.
 */
public class Notifier {
    public static final String RECEIVED = "RECEIVED";
    public static final String SENT = "SENT";
    public static final String ACCOUNT = "ACCOUNT";
    public static final String SECURITY = "SECURITY";
    public static final String[] TYPES = {RECEIVED, SENT, ACCOUNT, SECURITY};

    private static final String PREFS = "cashwing_notifications";

    // ---- the user can switch each type on or off ----

    public static boolean enabled(Context ctx, String type) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled_" + type, true);
    }

    public static void setEnabled(Context ctx, String type, boolean on) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("enabled_" + type, on).apply();
    }

    public static int typeLabel(String type) {
        switch (type) {
            case RECEIVED: return R.string.notif_type_received;
            case SENT: return R.string.notif_type_sent;
            case ACCOUNT: return R.string.notif_type_account;
            default: return R.string.notif_type_security;
        }
    }

    public static int icon(String type) {
        switch (type) {
            case RECEIVED: return R.drawable.ic_money;
            case SENT: return R.drawable.ic_send;
            case ACCOUNT: return R.drawable.ic_profile;
            default: return R.drawable.ic_lock;
        }
    }

    // ---- texts ----

    public static String title(Context c, DatabaseHelper.Notif n) {
        switch (n.type) {
            case RECEIVED: return c.getString(R.string.notif_title_received);
            case SENT: return c.getString(R.string.notif_title_sent);
            case ACCOUNT: return c.getString(R.string.notif_title_account);
            default:
                if ("login".equals(n.kind)) return c.getString(R.string.notif_title_login);
                if ("failed".equals(n.kind)) return c.getString(R.string.notif_title_failed);
                if ("locked".equals(n.kind)) return c.getString(R.string.notif_title_locked);
                return c.getString(R.string.notif_title_pin);
        }
    }

    private static String withPhone(DatabaseHelper db, String phone) {
        String name = db.getName(phone);
        return (phone == null || phone.isEmpty()) ? name : name + " (" + phone + ")";
    }

    public static String body(Context c, DatabaseHelper db, DatabaseHelper.Notif n) {
        String money = DatabaseHelper.money(n.amount);
        switch (n.type) {
            case RECEIVED: return c.getString(R.string.notif_body_received, money, withPhone(db, n.other));
            case SENT: return c.getString(R.string.notif_body_sent, money, withPhone(db, n.other));
            case ACCOUNT: return c.getString(R.string.notif_body_name, n.extra);
            default:
                if ("login".equals(n.kind)) return c.getString(R.string.notif_body_login);
                if ("failed".equals(n.kind)) return c.getString(R.string.notif_body_failed, n.extra);
                if ("locked".equals(n.kind)) return c.getString(R.string.notif_body_locked);
                return c.getString(R.string.notif_body_pin);
        }
    }

    // the service may run with the phone language, so the texts use the language chosen in the app
    private static Context localized(Context ctx) {
        Configuration conf = new Configuration(ctx.getResources().getConfiguration());
        conf.setLocale(Lang.isArabic() ? new Locale("ar") : Locale.ENGLISH);
        return ctx.createConfigurationContext(conf);
    }

    // ---- status bar ----

    public static boolean canPost(Context ctx) {
        return Build.VERSION.SDK_INT < 33
                || ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    // Android 13+: the user must allow notifications once
    public static void askPermission(Activity a) {
        if (!canPost(a)) {
            a.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 901);
        }
    }

    public static void show(Context ctx, String phone, DatabaseHelper.Notif n) {
        if (!enabled(ctx, n.type) || !canPost(ctx)) {
            return;
        }
        Context lc = localized(ctx.getApplicationContext());
        DatabaseHelper db = new DatabaseHelper(lc);
        String channelId = "cashwing_" + n.type.toLowerCase(Locale.US);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(channelId, lc.getString(typeLabel(n.type)),
                    SECURITY.equals(n.type) ? NotificationManager.IMPORTANCE_HIGH : NotificationManager.IMPORTANCE_DEFAULT);
            lc.getSystemService(NotificationManager.class).createNotificationChannel(ch);
        }
        Intent open = new Intent(lc, NotificationsActivity.class);
        open.putExtra(HomeActivity.KEY_PHONE, phone);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(lc, (int) (n.id & 0x7fffffff), open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String text = body(lc, db, n);
        Notification notification = new NotificationCompat.Builder(lc, channelId)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title(lc, n))
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setPriority(SECURITY.equals(n.type) ? NotificationCompat.PRIORITY_HIGH : NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .build();
        try {
            NotificationManagerCompat.from(lc).notify((int) (n.id & 0x7fffffff), notification);
        } catch (SecurityException ignored) {
            // the user turned the permission off
        }
    }
}
