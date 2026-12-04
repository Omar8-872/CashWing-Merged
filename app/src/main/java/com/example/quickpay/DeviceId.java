package com.example.quickpay;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * A random id made once per installation. The server stores only its SHA-256, so a stolen session token
 * is useless on another phone, and a new phone has to be approved (Telegram) before it is trusted.
 */
public final class DeviceId {
    private static final String PREFS = "cashwing_device";
    private static final String KEY = "device_id";
    private static final SecureRandom RANDOM = new SecureRandom();

    private DeviceId() {}

    /** 32 characters of [A-Za-z0-9_-], the format sign_in expects (16 to 128). */
    public static synchronized String get(Context context) {
        SharedPreferences p = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String id = p.getString(KEY, "");
        if (id == null || !id.matches("[A-Za-z0-9_-]{16,128}")) {
            id = randomToken(24);
            p.edit().putString(KEY, id).apply();
        }
        return id;
    }

    /** A short readable name shown to the user in Telegram, for example "Pixel 7". */
    public static String label() {
        String model = Build.MODEL == null ? "" : Build.MODEL.replaceAll("[^A-Za-z0-9 ._-]", "").trim();
        return model.length() > 40 ? model.substring(0, 40) : model;
    }

    /** URL-safe random text with no padding: 24 bytes give 32 characters, 32 bytes give 43. */
    public static String randomToken(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    public static String sha256Hex(String text) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (byte x : d) out.append(String.format(java.util.Locale.US, "%02x", x));
            return out.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
