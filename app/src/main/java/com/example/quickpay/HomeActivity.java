package com.example.quickpay;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.LayoutInflater;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import java.util.ArrayList;

public class HomeActivity extends AppCompatActivity {
    public static final String KEY_PHONE = "PHONE";
    private String phone = "";
    private static final String PREFS = "cashwing_settings";
    private static final String KEY_HIDE_BALANCE = "hide_balance";
    private TextView textWelcome, textBalance, textRecent;
    private LinearLayout listRecent;
    private ImageView btnEye;
    private View dotNotif;
    private DatabaseHelper db;
    private View[] money;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_home);
        Anim.zoomIn(this, findViewById(R.id.imgWallet));
        Anim.fadeIn(this, findViewById(R.id.textWelcome));
        Anim.zoomIn(this, findViewById(R.id.textBalance));
        textWelcome = findViewById(R.id.textWelcome);
        textBalance = findViewById(R.id.textBalance);
        textRecent = findViewById(R.id.textRecent);
        listRecent = findViewById(R.id.listRecent);
        btnEye = findViewById(R.id.btnEye);
        dotNotif = findViewById(R.id.dotNotif);
        money = new View[]{findViewById(R.id.money1), findViewById(R.id.money2), findViewById(R.id.money3), findViewById(R.id.money4), findViewById(R.id.money5)};
        phone = getIntent().getStringExtra(KEY_PHONE);
        if (phone == null || phone.isEmpty()) { goLogin(); return; }
        db = new DatabaseHelper(this);

        findViewById(R.id.btnSend).setOnClickListener(v -> open(TransferActivity.class));
        findViewById(R.id.btnDonate).setOnClickListener(v -> open(CharityActivity.class));
        findViewById(R.id.btnFavorites).setOnClickListener(v -> open(FavoritesActivity.class));
        findViewById(R.id.btnQr).setOnClickListener(v -> open(QrActivity.class));
        findViewById(R.id.btnNotifications).setOnClickListener(v -> open(NotificationsActivity.class));
        btnEye.setOnClickListener(v -> {
            setBalanceHidden(!isBalanceHidden());
            refreshUi();
        });
        BottomNav.bind(this, phone, BottomNav.HOME);
        Notifier.askPermission(this);
        Cloud.startSync(this, phone);
    }

    @Override protected void onResume() {
        super.onResume();
        if (db == null || phone.isEmpty()) return;
        Cloud.setOnChange(() -> {
            refreshUi();
        });
        refreshUi();
    }

    @Override protected void onPause() {
        Cloud.setOnChange(null);
        super.onPause();
    }

    private boolean isBalanceHidden() {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_HIDE_BALANCE, false);
    }

    private void setBalanceHidden(boolean hidden) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_HIDE_BALANCE, hidden).apply();
    }

    private void refreshUi() {
        if (db == null || phone.isEmpty()) return;
        String name = db.getName(phone);
        textWelcome.setText(getString(R.string.welcome_name, name));

        boolean hidden = isBalanceHidden();
        textBalance.setText(hidden ? "\u2022\u2022\u2022\u2022" : DatabaseHelper.money(db.getBalance(phone)));
        btnEye.setImageResource(hidden ? R.drawable.ic_eye_off : R.drawable.ic_eye);
        btnEye.setContentDescription(getString(hidden ? R.string.cd_show_balance : R.string.cd_hide_balance));

        dotNotif.setVisibility(db.countUnread(phone) > 0 ? View.VISIBLE : View.GONE);

        listRecent.removeAllViews();
        ArrayList<TransactionRecord> transactions = db.getTransactions(phone);
        if (transactions.isEmpty()) {
            textRecent.setVisibility(View.VISIBLE);
            return;
        }
        textRecent.setVisibility(View.GONE);
        LayoutInflater inflater = LayoutInflater.from(this);
        int shown = 0;
        for (TransactionRecord tx : transactions) {
            if (shown >= 3) break;
            boolean sent = phone.equals(tx.sender);
            boolean rejected = DatabaseHelper.REJECTED.equals(tx.status);
            View row = inflater.inflate(R.layout.item_recent, listRecent, false);
            ImageView icon = row.findViewById(R.id.imgTx);
            TextView nameView = row.findViewById(R.id.textTxName);
            TextView typeView = row.findViewById(R.id.textTxType);
            TextView amountView = row.findViewById(R.id.textTxAmount);
            nameView.setText(db.getName(sent ? tx.receiver : tx.sender));
            int color;
            String sign;
            if (rejected) {
                typeView.setText(R.string.tx_rejected);
                color = getColor(R.color.pay_gray);
                sign = "";
            } else if (sent) {
                typeView.setText(R.string.tx_sent);
                color = getColor(R.color.pay_red);
                sign = "-";
            } else {
                typeView.setText(R.string.tx_received);
                color = getColor(R.color.pay_money);
                sign = "+";
            }
            typeView.setText(typeView.getText() + "  ·  " + (sent ? tx.receiver : tx.sender));
            amountView.setTextColor(color);
            amountView.setText(sign + DatabaseHelper.money(tx.amount));
            icon.setColorFilter(color);
            icon.setRotation(sent || rejected ? 0f : 180f);
            listRecent.addView(row);
            shown++;
        }
    }

    private void open(Class<?> cls) {
        Intent intent = new Intent(this, cls);
        intent.putExtra(KEY_PHONE, phone);
        Anim.open(this, intent);
    }

    private void goLogin() {
        Anim.openClear(this, new Intent(this, MainActivity.class));
    }
}
