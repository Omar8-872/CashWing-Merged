package com.example.quickpay;

import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.widget.ImageButton;
import android.text.Editable;
import android.text.TextWatcher;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;
import android.view.View;

import androidx.appcompat.app.AppCompatActivity;

public class TransferActivity extends AppCompatActivity {
    public static final String KEY_CHARITY = "CHARITY";
    public static final String KEY_CHARITY_ID = "CHARITY_ID";
    public static final String KEY_PREFILL_RECEIVER = "PREFILL_RECEIVER";
    public static final String KEY_QR_TOKEN = "QR_TOKEN";
    private EditText editReceiver, editAmount;
    private TextView textBalance;
    private Button btnSend;
    private String phone = "";
    private String qrToken = "";
    private DatabaseHelper db;
    private ImageButton btnFavToggle, btnPickFav;

    // the user chose a saved beneficiary in the favorites screen
    private final ActivityResultLauncher<Intent> pickFavorite = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), r -> {
                if (r.getResultCode() == RESULT_OK && r.getData() != null) {
                    String picked = r.getData().getStringExtra(FavoritesActivity.KEY_PICKED);
                    if (picked != null) editReceiver.setText(picked);
                }
            });

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_transfer);
        Anim.fadeIn(this, findViewById(R.id.textTitle));
        editReceiver = findViewById(R.id.editReceiver);
        editAmount = findViewById(R.id.editAmount);
        textBalance = findViewById(R.id.textBalance);
        btnSend = findViewById(R.id.btnSend);
        TextView title = findViewById(R.id.textTitle);
        ImageView imgSend = findViewById(R.id.imgSend);
        phone = getIntent().getStringExtra(HomeActivity.KEY_PHONE);
        if (phone == null) phone = "";
        db = new DatabaseHelper(this);
        String prefill = getIntent().getStringExtra(KEY_PREFILL_RECEIVER);
        if (prefill != null && !prefill.trim().isEmpty()) editReceiver.setText(prefill);
        qrToken = getIntent().getStringExtra(KEY_QR_TOKEN);
        if (qrToken == null) qrToken = "";
        if (!qrToken.isEmpty()) {
            editReceiver.setEnabled(false); // the phone is tied to the scanned server token
            editReceiver.setHint(R.string.receiver_from_qr);
        }
        if (getIntent().getBooleanExtra(KEY_CHARITY, false)) {
            // the charity chosen in the list (the general fund if none)
            String charityId = getIntent().getStringExtra(KEY_CHARITY_ID);
            if (charityId == null || !Charities.isCharity(charityId)) {
                charityId = DatabaseHelper.CHARITY_PHONE;
            }
            title.setText(db.getName(charityId));
            imgSend.setImageResource(Charities.iconOf(charityId));
            editReceiver.setText(charityId);
            editReceiver.setEnabled(false);
            editAmount.setHint(R.string.hint_donation_amount);
        }
        btnSend.setOnClickListener(v -> { Anim.pulse(this, v); sendMoney(); });
        setupFavorites();
    }

    // the star saves / removes the typed receiver, the person button opens the saved list
    private void setupFavorites() {
        btnFavToggle = findViewById(R.id.btnFavToggle);
        btnPickFav = findViewById(R.id.btnPickFav);
        boolean fixedReceiver = !editReceiver.isEnabled();   // a charity or a scanned QR
        if (fixedReceiver) {
            btnFavToggle.setVisibility(View.GONE);
            btnPickFav.setVisibility(View.GONE);
            return;
        }
        btnPickFav.setOnClickListener(v -> {
            Intent intent = new Intent(this, FavoritesActivity.class);
            intent.putExtra(HomeActivity.KEY_PHONE, phone);
            intent.putExtra(FavoritesActivity.KEY_PICK, true);
            pickFavorite.launch(intent);
        });
        btnFavToggle.setOnClickListener(v -> toggleFavorite());
        editReceiver.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) { updateStar(); }
        });
        updateStar();
    }

    private String typedReceiver() {
        return DatabaseHelper.normalize(editReceiver.getText().toString().trim());
    }

    private boolean validReceiver(String r) {
        return r.matches("[0-9]{11}") && !r.equals(phone);
    }

    private void updateStar() {
        String r = typedReceiver();
        boolean saved = validReceiver(r) && db.isFavorite(phone, r);
        btnFavToggle.setImageResource(saved ? R.drawable.ic_star : R.drawable.ic_star_border);
        btnFavToggle.setAlpha(validReceiver(r) ? 1f : 0.4f);
    }

    private void toggleFavorite() {
        String r = typedReceiver();
        if (!validReceiver(r)) {
            Toast.makeText(this, R.string.err_enter_receiver_amount, Toast.LENGTH_SHORT).show();
            return;
        }
        btnFavToggle.setEnabled(false);
        Cloud.Done done = result -> {
            btnFavToggle.setEnabled(true);
            if (!result.equals(Cloud.OK)) Toast.makeText(this, result, Toast.LENGTH_LONG).show();
            updateStar();
        };
        if (db.isFavorite(phone, r)) {
            Cloud.removeFavorite(this, phone, r, done);
        } else {
            Cloud.saveFavorite(this, phone, r, "", done);   // the server uses the account name
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (db != null && !phone.isEmpty()) {
            textBalance.setText(getString(R.string.balance_label) + " " + DatabaseHelper.money(db.getBalance(phone)));
        }
    }

    private void sendMoney() {
        String receiver = DatabaseHelper.normalize(editReceiver.getText().toString().trim());
        String rawAmount = DatabaseHelper.normalize(editAmount.getText().toString().trim());
        if (!receiver.matches("[0-9]{11}") || rawAmount.isEmpty()) {
            Toast.makeText(this, R.string.err_enter_receiver_amount, Toast.LENGTH_SHORT).show();
            return;
        }
        if (receiver.equals(phone)) {
            Toast.makeText(this, R.string.err_self_transfer, Toast.LENGTH_SHORT).show();
            Anim.shake(this, editReceiver);
            return;
        }
        final double amount;
        try {
            amount = Math.round(Double.parseDouble(rawAmount) * 100.0) / 100.0;
        } catch (NumberFormatException e) {
            Toast.makeText(this, R.string.err_invalid_amount, Toast.LENGTH_SHORT).show();
            return;
        }
        if (amount <= 0) {
            Toast.makeText(this, R.string.err_amount_zero, Toast.LENGTH_SHORT).show();
            return;
        }
        if (amount > 1000000) {
            Toast.makeText(this, R.string.err_max_amount, Toast.LENGTH_SHORT).show();
            return;
        }

        btnSend.setEnabled(false);
        if (!qrToken.isEmpty()) {
            Cloud.checkQrToken(this, phone, qrToken, (qrPhone, name, error) -> {
                btnSend.setEnabled(true);
                if (!error.isEmpty()) {
                    Toast.makeText(this, error, Toast.LENGTH_LONG).show();
                    return;
                }
                if (!receiver.equals(qrPhone)) {
                    Toast.makeText(this, R.string.err_qr_receiver_mismatch, Toast.LENGTH_LONG).show();
                    return;
                }
                continueAfterReceiverCheck(receiver, amount);
            });
        } else {
            Cloud.checkReceiver(this, receiver, result -> {
                btnSend.setEnabled(true);
                if (!result.equals(Cloud.OK)) {
                    Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                    Anim.shake(this, editReceiver);
                    return;
                }
                continueAfterReceiverCheck(receiver, amount);
            });
        }
    }

    private void continueAfterReceiverCheck(String receiver, double amount) {
        if (db.getBalance(phone) + 0.001 < amount) {
            Cloud.recordRejected(this, phone, receiver, amount);
            Toast.makeText(this, getString(R.string.err_insufficient_balance_is,
                    DatabaseHelper.money(db.getBalance(phone))), Toast.LENGTH_LONG).show();
            Anim.shake(this, editAmount);
            return;
        }
        Intent intent = new Intent(this, ConfirmActivity.class);
        intent.putExtra(HomeActivity.KEY_PHONE, phone);
        intent.putExtra(ResultActivity.KEY_RECEIVER, receiver);
        intent.putExtra(ResultActivity.KEY_AMOUNT, String.valueOf(amount));
        intent.putExtra(KEY_QR_TOKEN, qrToken);
        Anim.open(this, intent);
    }
}
