package com.example.quickpay;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Encrypts the optional saved Supabase session token with a key held by Android Keystore. */
public final class SessionStore {
    private static final String PREFS = "cashwing_saved_session";
    private static final String KEY_ALIAS = "CashWingSavedSessionAes";
    private static final String ANDROID_KEY_STORE = "AndroidKeyStore";
    private static final String SAVED_PHONE = "saved_phone";

    private SessionStore() {}

    public static synchronized void save(Context context, String phone, String token) throws Exception {
        if (phone == null || phone.isEmpty() || token == null || token.isEmpty()) {
            throw new IllegalArgumentException("Missing session information");
        }
        SharedPreferences existing = prefs(context);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] encrypted = cipher.doFinal(token.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String value = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + ":"
                + Base64.encodeToString(encrypted, Base64.NO_WRAP);
        SharedPreferences.Editor edit = existing.edit();
        for (String key : existing.getAll().keySet()) {
            if (key.startsWith("token_") && !key.equals("token_" + phone)) edit.remove(key);
        }
        edit.putString("token_" + phone, value).putString(SAVED_PHONE, phone).apply();
    }

    public static synchronized String get(Context context, String phone) {
        if (phone == null || phone.isEmpty()) return "";
        String value = prefs(context).getString("token_" + phone, "");
        if (value.isEmpty()) return "";
        try {
            String[] parts = value.split(":", 2);
            if (parts.length != 2) throw new IllegalStateException("Invalid saved session");
            byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
            byte[] encrypted = Base64.decode(parts[1], Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(encrypted), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            clear(context);
            return "";
        }
    }

    public static String savedPhone(Context context) {
        return prefs(context).getString(SAVED_PHONE, "");
    }

    public static synchronized void clear(Context context) {
        SharedPreferences p = prefs(context);
        SharedPreferences.Editor edit = p.edit().remove(SAVED_PHONE);
        for (String key : p.getAll().keySet()) {
            if (key.startsWith("token_")) edit.remove(key);
        }
        edit.apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEY_STORE);
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) return (SecretKey) ks.getKey(KEY_ALIAS, null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE);
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }
}
