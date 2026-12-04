package com.example.quickpay;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

public class ResultActivity extends AppCompatActivity {
    public static final String KEY_RECEIVER = "RECEIVER";
    public static final String KEY_AMOUNT = "AMOUNT";

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_result);
        Anim.fadeIn(this, findViewById(R.id.textTitle));
        Anim.zoomIn(this, findViewById(R.id.imgCheck));
        Anim.zoomIn(this, findViewById(R.id.textAmount));
        TextView textAmount = findViewById(R.id.textAmount);
        TextView textReceiver = findViewById(R.id.textReceiver);
        TextView textNewBalance = findViewById(R.id.textNewBalance);
        View[] money = {findViewById(R.id.money1), findViewById(R.id.money2), findViewById(R.id.money3), findViewById(R.id.money4), findViewById(R.id.money5)};
        Button btnCall = findViewById(R.id.btnCall), btnHome = findViewById(R.id.btnHome);
        String phone = getIntent().getStringExtra(HomeActivity.KEY_PHONE);
        String receiver = getIntent().getStringExtra(KEY_RECEIVER);
        String amount = getIntent().getStringExtra(KEY_AMOUNT);
        if (phone == null) phone = "";
        if (receiver == null) receiver = "";
        if (amount == null) amount = "0";
        final String userPhone = phone;
        final String receiverPhone = receiver;
        DatabaseHelper db = new DatabaseHelper(this);
        textAmount.setText(amount);
        textReceiver.setText(getString(R.string.sent_to) + " " + db.getName(receiver) + " (" + receiver + ")");
        textNewBalance.setText(getString(R.string.new_balance_label) + " " + DatabaseHelper.money(db.getBalance(phone)));
        Anim.flyMoney(this, money, true);
        btnCall.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + receiverPhone));
            try { startActivity(i); }
            catch (ActivityNotFoundException e) { Toast.makeText(this, R.string.err_no_phone_app, Toast.LENGTH_SHORT).show(); }
        });
        // offer to save the receiver as a favorite (not for charities or when already saved)
        Button btnFav = findViewById(R.id.btnFav);
        if (!Charities.isCharity(receiverPhone) && !receiverPhone.isEmpty() && !db.isFavorite(userPhone, receiverPhone)) {
            btnFav.setVisibility(View.VISIBLE);
            btnFav.setOnClickListener(v -> {
                btnFav.setEnabled(false);
                Cloud.saveFavorite(this, userPhone, receiverPhone, "", result -> {
                    if (result.equals(Cloud.OK)) {
                        btnFav.setVisibility(View.GONE);
                        Toast.makeText(this, R.string.favorite_saved, Toast.LENGTH_SHORT).show();
                    } else {
                        btnFav.setEnabled(true);
                        Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                    }
                });
            });
        }
        btnHome.setOnClickListener(v -> goHome(userPhone));
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { goHome(userPhone); }
        });
        Cloud.startSync(this, phone);
    }

    private void goHome(String phone) {
        Intent i = new Intent(this, HomeActivity.class);
        i.putExtra(HomeActivity.KEY_PHONE, phone);
        Anim.openHome(this, i);
    }
}
