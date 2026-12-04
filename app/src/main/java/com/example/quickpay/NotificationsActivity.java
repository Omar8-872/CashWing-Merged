package com.example.quickpay;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;

public class NotificationsActivity extends AppCompatActivity {
    private String phone = "";
    private DatabaseHelper db;
    private LinearLayout container;
    private boolean markedRead;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_notifications);
        Anim.fadeIn(this, findViewById(R.id.textTitle));
        Anim.handleBack(this);
        phone = getIntent().getStringExtra(HomeActivity.KEY_PHONE);
        if (phone == null) phone = "";
        db = new DatabaseHelper(this);
        container = findViewById(R.id.listContainer);
        ((Button) findViewById(R.id.btnSettings)).setOnClickListener(v -> showSettings());
        Cloud.startSync(this, phone);   // also works when the app was opened from the status bar
    }

    @Override protected void onResume() {
        super.onResume();
        Cloud.setOnChange(this::render);
        render();
        Cloud.fetchNotifications(this, phone, false);
    }

    @Override protected void onPause() {
        Cloud.setOnChange(null);
        super.onPause();
    }

    private void render() {
        ArrayList<DatabaseHelper.Notif> list = db.getNotifications(phone);
        container.removeAllViews();
        if (list.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.notif_empty);
            empty.setTextColor(getColor(R.color.pay_gray));
            empty.setTextSize(15);
            empty.setPadding(0, 24, 0, 0);
            container.addView(empty);
            return;
        }
        boolean anyUnread = false;
        SimpleDateFormat fmt = new SimpleDateFormat("d MMM, HH:mm", Lang.labelLocale());
        LayoutInflater inflater = LayoutInflater.from(this);
        for (DatabaseHelper.Notif n : list) {
            View row = inflater.inflate(R.layout.item_notification, container, false);
            ((ImageView) row.findViewById(R.id.imgIcon)).setImageResource(Notifier.icon(n.type));
            ((TextView) row.findViewById(R.id.textTitle)).setText(Notifier.title(this, n));
            ((TextView) row.findViewById(R.id.textBody)).setText(Notifier.body(this, db, n));
            ((TextView) row.findViewById(R.id.textTime)).setText(fmt.format(new Date(n.ts)));
            row.findViewById(R.id.dotUnread).setVisibility(n.read ? View.INVISIBLE : View.VISIBLE);
            if (!n.read) anyUnread = true;
            container.addView(row);
        }
        // the dots stay while this screen is open; the server marks them as read once
        if (anyUnread && !markedRead) {
            markedRead = true;
            Cloud.markNotificationsRead(this, phone);
        }
    }

    // choose which kinds of notifications are shown in the status bar
    private void showSettings() {
        String[] names = new String[Notifier.TYPES.length];
        boolean[] checked = new boolean[Notifier.TYPES.length];
        for (int i = 0; i < names.length; i++) {
            names[i] = getString(Notifier.typeLabel(Notifier.TYPES[i]));
            checked[i] = Notifier.enabled(this, Notifier.TYPES[i]);
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.notif_settings)
                .setMultiChoiceItems(names, checked, (d, which, on) -> Notifier.setEnabled(this, Notifier.TYPES[which], on))
                .setPositiveButton(R.string.save, null)
                .show();
        Notifier.askPermission(this);
    }
}
