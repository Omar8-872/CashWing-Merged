package com.example.quickpay;

import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

public class RegisterActivity extends AppCompatActivity {
    private EditText editName, editPhone, editPin;
    private Button btnCreate;

    // after the user approved on Telegram the account is created with that proof
    private final ActivityResultLauncher<Intent> tgLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                Intent data = result.getData();
                if (result.getResultCode() == RESULT_OK && data != null) {
                    createAccount(new Cloud.TgProof(data.getStringExtra(TgApproveActivity.RESULT_CHALLENGE),
                            data.getStringExtra(TgApproveActivity.RESULT_VERIFIER)));
                } else {
                    Toast.makeText(this, R.string.tg_cancelled, Toast.LENGTH_SHORT).show();
                }
            });

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_register);
        Anim.handleBack(this);
        Anim.fadeIn(this, findViewById(R.id.textTitle));
        editName = findViewById(R.id.editName);
        editPhone = findViewById(R.id.editPhone);
        editPin = findViewById(R.id.editPin);
        btnCreate = findViewById(R.id.btnCreate);
        btnCreate.setOnClickListener(v -> { Anim.pulse(this, v); createAccount(); });
        findViewById(R.id.btnLanguage).setOnClickListener(v -> Lang.toggle());
    }

    private void createAccount() {
        createAccount(null);
    }

    private void createAccount(Cloud.TgProof proof) {
        String name = editName.getText().toString().trim();
        String phone = DatabaseHelper.normalize(editPhone.getText().toString().trim());
        String pin = DatabaseHelper.normalize(editPin.getText().toString().trim());
        if (name.isEmpty() || phone.isEmpty() || pin.isEmpty()) {
            Toast.makeText(this, R.string.err_fill_all, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!phone.matches("01[0-9]{9}")) {
            editPhone.setError(getString(R.string.err_phone_mobile));
            return;
        }
        if (!pin.matches("[0-9]{8,12}")) {
            editPin.setError(getString(R.string.err_pin_range));
            return;
        }
        btnCreate.setEnabled(false);
        Cloud.createUser(this, name, phone, pin, proof, (error, code) -> {
            btnCreate.setEnabled(true);
            if (Cloud.TG_REQUIRED.equals(error)) {
                if (proof == null) {
                    tgLauncher.launch(new Intent(this, TgApproveActivity.class)
                            .putExtra(TgApproveActivity.EXTRA_PHONE, phone)
                            .putExtra(TgApproveActivity.EXTRA_PURPOSE, "SIGNUP"));
                } else {
                    Toast.makeText(this, R.string.err_tg_invalid, Toast.LENGTH_LONG).show();
                }
            } else if (error == null) {
                Toast.makeText(this, R.string.account_created, Toast.LENGTH_LONG).show();
                // the user must see the recovery code before going to the login screen
                RecoveryUi.showCode(this, code, R.string.recovery_intro, () ->
                        Anim.openClear(this, new Intent(this, MainActivity.class)));
            } else {
                Toast.makeText(this, error, Toast.LENGTH_LONG).show();
                Anim.shake(this, editPhone);
            }
        });
    }
}
