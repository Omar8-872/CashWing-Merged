package com.example.quickpay;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

/** The dialogs of the recovery code: show it, ask for it when the PIN is forgotten, make a new one. */
final class RecoveryUi {
    private RecoveryUi() { }

    /** Shows the code once. The user must press "I saved it" (the dialog does not close by tapping outside). */
    static void showCode(Activity a, String code, int introRes, Runnable after) {
        View view = a.getLayoutInflater().inflate(R.layout.dialog_recovery_code, null);
        ((TextView) view.findViewById(R.id.textRecoveryIntro)).setText(introRes);
        ((TextView) view.findViewById(R.id.textRecoveryCode)).setText(code);
        AlertDialog dialog = new AlertDialog.Builder(a)
                .setTitle(R.string.recovery_title)
                .setView(view)
                .setCancelable(false)
                .setPositiveButton(R.string.recovery_saved, (d, w) -> { if (after != null) after.run(); })
                .setNeutralButton(R.string.recovery_copy, null)
                .show();
        // the copy button must not close the dialog
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("recovery", code));
            Toast.makeText(a, R.string.recovery_copied, Toast.LENGTH_SHORT).show();
        });
    }

    /** "Forgot PIN?" on the login screen: phone + recovery code + new PIN. */
    static void showRecover(Activity a, String prefillPhone) {
        View view = a.getLayoutInflater().inflate(R.layout.dialog_recover_pin, null);
        EditText editPhone = view.findViewById(R.id.editRecPhone);
        EditText editCode = view.findViewById(R.id.editRecCode);
        EditText editPin = view.findViewById(R.id.editRecNewPin);
        editPhone.setText(prefillPhone);
        new AlertDialog.Builder(a)
                .setTitle(R.string.forgot_pin)
                .setView(view)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String phone = DatabaseHelper.normalize(editPhone.getText().toString().trim());
                    String code = editCode.getText().toString().trim();
                    String pin = DatabaseHelper.normalize(editPin.getText().toString().trim());
                    if (!phone.matches("01[0-9]{9}")) {
                        Toast.makeText(a, R.string.err_phone_mobile, Toast.LENGTH_LONG).show();
                        return;
                    }
                    if (code.isEmpty()) {
                        Toast.makeText(a, R.string.err_fill_all, Toast.LENGTH_LONG).show();
                        return;
                    }
                    if (!pin.matches("[0-9]{8,12}")) {
                        Toast.makeText(a, R.string.err_pin_range, Toast.LENGTH_LONG).show();
                        return;
                    }
                    Cloud.recoverPin(a, phone, code, pin, (error, newCode) -> {
                        if (error != null) {
                            Toast.makeText(a, error, Toast.LENGTH_LONG).show();
                            return;
                        }
                        Toast.makeText(a, R.string.pin_reset_done, Toast.LENGTH_LONG).show();
                        showCode(a, newCode, R.string.recovery_new_after_use, null);
                    });
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** Profile: ask for the PIN, then make and show a new code (the old one stops working). */
    static void showNewCode(Activity a, String phone) {
        View view = a.getLayoutInflater().inflate(R.layout.dialog_change_pin, null);
        EditText editPin = view.findViewById(R.id.editOldPin);
        view.findViewById(R.id.editNewPin).setVisibility(View.GONE);
        new AlertDialog.Builder(a)
                .setTitle(R.string.recovery_button)
                .setMessage(R.string.recovery_replace_note)
                .setView(view)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String pin = DatabaseHelper.normalize(editPin.getText().toString().trim());
                    if (!pin.matches("[0-9]{8,12}")) {
                        Toast.makeText(a, R.string.err_pin_range, Toast.LENGTH_LONG).show();
                        return;
                    }
                    Cloud.createRecoveryCode(a, phone, pin, (error, code) -> {
                        if (error != null) {
                            Toast.makeText(a, error, Toast.LENGTH_LONG).show();
                        } else {
                            showCode(a, code, R.string.recovery_intro, null);
                        }
                    });
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }
}
