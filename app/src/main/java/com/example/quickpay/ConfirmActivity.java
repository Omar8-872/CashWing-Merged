package com.example.quickpay;

import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

public class ConfirmActivity extends AppCompatActivity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_confirm);
        Anim.fadeIn(this, findViewById(R.id.textTitle));
        Anim.zoomIn(this, findViewById(R.id.textAmount));
        TextView textTo = findViewById(R.id.textTo);
        TextView textAmount = findViewById(R.id.textAmount);
        TextView textAfter = findViewById(R.id.textAfter);
        Button btnConfirm = findViewById(R.id.btnConfirm);
        Button btnCancel = findViewById(R.id.btnCancel);
        EditText editPin = findViewById(R.id.editConfirmPin);

        String phone = getIntent().getStringExtra(HomeActivity.KEY_PHONE);
        String receiver = getIntent().getStringExtra(ResultActivity.KEY_RECEIVER);
        String amountText = getIntent().getStringExtra(ResultActivity.KEY_AMOUNT);
        String qrToken = getIntent().getStringExtra(TransferActivity.KEY_QR_TOKEN);
        if (qrToken == null) qrToken = "";
        if (phone == null || receiver == null || amountText == null) {
            Toast.makeText(this, R.string.err_missing_data, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        final double amount;
        try { amount = Double.parseDouble(amountText); }
        catch (NumberFormatException e) {
            Toast.makeText(this, R.string.err_invalid_amount, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        final String finalQrToken = qrToken;
        // One idempotency key for this confirm screen: every retry of this transfer sends the same key,
        // so the server never executes it twice (even if the first answer was lost on a bad network).
        final String requestId = java.util.UUID.randomUUID().toString();
        DatabaseHelper db = new DatabaseHelper(this);
        textTo.setText(db.getName(receiver) + "\n" + receiver);
        textAmount.setText(DatabaseHelper.money(amount));
        textAfter.setText(getString(R.string.balance_after_label) + " " + DatabaseHelper.money(db.getBalance(phone) - amount));

        btnConfirm.setOnClickListener(v -> {
            String pin = DatabaseHelper.normalize(editPin.getText().toString().trim());
            if (!pin.matches("[0-9]{8,12}")) {
                editPin.setError(getString(R.string.err_pin_range));
                return;
            }
            btnConfirm.setEnabled(false);
            Cloud.transfer(this, phone, receiver, amount, pin, finalQrToken, requestId, result -> {
                if (result.equals(Cloud.OK)) {
                    Intent intent = new Intent(ConfirmActivity.this, ResultActivity.class);
                    intent.putExtra(HomeActivity.KEY_PHONE, phone);
                    intent.putExtra(ResultActivity.KEY_RECEIVER, receiver);
                    intent.putExtra(ResultActivity.KEY_AMOUNT, DatabaseHelper.money(amount));
                    Anim.open(this, intent);
                    finish();
                } else {
                    btnConfirm.setEnabled(true);
                    editPin.setText("");
                    Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                }
            });
        });
        btnCancel.setOnClickListener(v -> Anim.close(this));
    }
}
