package com.example.quickpay;

import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;

public class MainActivity extends AppCompatActivity {
    private EditText editPhone, editPin;
    private Button btnLogin, btnRegister;
    private boolean restoring = false;

    // the Telegram approval screen: on success the login is sent again, now with the approved request
    private final ActivityResultLauncher<Intent> tgLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                Intent data = result.getData();
                if (result.getResultCode() == RESULT_OK && data != null) {
                    loginUser(new Cloud.TgProof(data.getStringExtra(TgApproveActivity.RESULT_CHALLENGE),
                            data.getStringExtra(TgApproveActivity.RESULT_VERIFIER)));
                } else {
                    Toast.makeText(this, R.string.tg_cancelled, Toast.LENGTH_SHORT).show();
                }
            });

    @Override protected void onCreate(Bundle savedInstanceState) {
        boolean darkMode = getSharedPreferences("cashwing_settings", MODE_PRIVATE).getBoolean("dark_mode", false);
        AppCompatDelegate.setDefaultNightMode(darkMode ? AppCompatDelegate.MODE_NIGHT_YES : AppCompatDelegate.MODE_NIGHT_NO);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        new DatabaseHelper(this);
        Anim.zoomIn(this, findViewById(R.id.imgLogo));
        Anim.fadeIn(this, findViewById(R.id.textTitle));
        editPhone = findViewById(R.id.editPhone);
        editPin = findViewById(R.id.editPin);
        btnLogin = findViewById(R.id.btnLogin);
        btnRegister = findViewById(R.id.btnRegister);
        Button btnBiometric = findViewById(R.id.btnBiometric);
        Button btnLanguage = findViewById(R.id.btnLanguage);

        btnLanguage.setOnClickListener(v -> Lang.toggle());
        btnBiometric.setOnClickListener(v -> unlockBiometric());
        findViewById(R.id.btnForgot).setOnClickListener(v ->
                RecoveryUi.showRecover(this, DatabaseHelper.normalize(editPhone.getText().toString().trim())));
        btnLogin.setOnClickListener(v -> { Anim.pulse(this, v); loginUser(); });
        btnRegister.setOnClickListener(v -> {
            Anim.pulse(this, v);
            Anim.open(this, new Intent(this, RegisterActivity.class));
        });

        // A session is restored only when the user previously chose "Save account".
        if (!SessionStore.savedPhone(this).isEmpty()) restoreRememberedAccount();
    }

    private void restoreRememberedAccount() {
        if (restoring) return;
        restoring = true;
        String savedPhone = SessionStore.savedPhone(this);
        setBusy(true);
        Cloud.restoreSavedSession(this, (phone, error) -> {
            restoring = false;
            if (!phone.isEmpty()) {
                editPhone.setText(phone);
                openHome(phone);
            } else {
                setBusy(false);
                if (!savedPhone.isEmpty() && SessionStore.savedPhone(this).isEmpty()) {
                    DevicePinManager.clear(this, savedPhone);
                }
                // The saved session expired on the server: keep the phone number filled in
                // and jump to the PIN field so the user only has to type the PIN.
                if (!savedPhone.isEmpty()) {
                    if (editPhone.getText().toString().trim().isEmpty()) editPhone.setText(savedPhone);
                    editPin.requestFocus();
                }
                if (error != null && !error.isEmpty()) Toast.makeText(this, error, Toast.LENGTH_LONG).show();
            }
        });
    }

    private void loginUser() {
        loginUser(null);
    }

    private void loginUser(Cloud.TgProof proof) {
        String phone = DatabaseHelper.normalize(editPhone.getText().toString().trim());
        String pin = DatabaseHelper.normalize(editPin.getText().toString().trim());
        if (!phone.matches("01[0-9]{9}")) {
            editPhone.setError(getString(R.string.err_phone_mobile));
            return;
        }
        if (!pin.matches("[0-9]{8,12}")) {
            editPin.setError(getString(R.string.err_pin_range));
            return;
        }

        setBusy(true);
        Cloud.login(this, phone, pin, proof, result -> {
            setBusy(false);
            if (result.equals(Cloud.OK)) {
                askToSaveAccount(phone, pin);
            } else if (result.equals(Cloud.TG_REQUIRED)) {
                if (proof == null) {
                    tgLauncher.launch(new Intent(this, TgApproveActivity.class)
                            .putExtra(TgApproveActivity.EXTRA_PHONE, phone)
                            .putExtra(TgApproveActivity.EXTRA_PURPOSE, "LOGIN"));
                } else {
                    Toast.makeText(this, R.string.err_tg_invalid, Toast.LENGTH_LONG).show();
                }
            } else {
                Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                Anim.shake(this, editPin);
            }
        });
    }

    private void askToSaveAccount(String phone, String pin) {
        String previouslySavedPhone = SessionStore.savedPhone(this);
        new AlertDialog.Builder(this)
                .setTitle(R.string.save_account_title)
                .setMessage(R.string.save_account_message)
                .setPositiveButton(R.string.save_account_yes, (dialog, which) -> {
                    boolean saved = Cloud.rememberSession(this, phone);
                    if (saved) {
                        if (!previouslySavedPhone.isEmpty() && !previouslySavedPhone.equals(phone)) {
                            DevicePinManager.clear(this, previouslySavedPhone);
                        }
                        try { DevicePinManager.save(this, phone, pin); }
                        catch (Exception e) { Toast.makeText(this, R.string.biometric_unavailable, Toast.LENGTH_LONG).show(); }
                    } else {
                        Cloud.forgetSavedSession(this);
                        if (!previouslySavedPhone.isEmpty()) DevicePinManager.clear(this, previouslySavedPhone);
                        DevicePinManager.clear(this, phone);
                        Toast.makeText(this, R.string.err_save_account, Toast.LENGTH_LONG).show();
                    }
                    openHome(phone);
                })
                .setNegativeButton(R.string.save_account_no, (dialog, which) -> {
                    Cloud.forgetSavedSession(this);
                    if (!previouslySavedPhone.isEmpty()) DevicePinManager.clear(this, previouslySavedPhone);
                    DevicePinManager.clear(this, phone);
                    openHome(phone);
                })
                .setCancelable(false)
                .show();
    }

    private void setBusy(boolean busy) {
        btnLogin.setEnabled(!busy);
        btnRegister.setEnabled(!busy);
        findViewById(R.id.btnBiometric).setEnabled(!busy);
        btnLogin.setText(busy ? R.string.signing_in : R.string.login);
    }

    private void unlockBiometric() {
        String phone = SessionStore.savedPhone(this);
        if (phone.isEmpty() || !DevicePinManager.isConfigured(this, phone)) {
            Toast.makeText(this, R.string.biometric_save_first, Toast.LENGTH_LONG).show();
            return;
        }
        BiometricManager manager = BiometricManager.from(this);
        int can = manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
        if (can != BiometricManager.BIOMETRIC_SUCCESS) {
            Toast.makeText(this, R.string.biometric_unavailable, Toast.LENGTH_LONG).show();
            return;
        }
        BiometricPrompt prompt = new BiometricPrompt(this, ContextCompat.getMainExecutor(this), new BiometricPrompt.AuthenticationCallback() {
            @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                restoreRememberedAccount();
            }
            @Override public void onAuthenticationError(int code, CharSequence message) {
                Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show();
            }
        });
        BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
                .setTitle(getString(R.string.biometric_title))
                .setSubtitle(getString(R.string.biometric_subtitle))
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                .build();
        prompt.authenticate(info);
    }

    private void openHome(String phone) {
        Intent intent = new Intent(this, HomeActivity.class);
        intent.putExtra(HomeActivity.KEY_PHONE, phone);
        Anim.openClear(this, intent);
    }
}
