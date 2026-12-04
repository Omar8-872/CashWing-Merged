package com.example.quickpay;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.appcompat.widget.SwitchCompat;

public class ProfileActivity extends AppCompatActivity {
    private static final String SUPPORT_PHONE = "01011475826";
    private String phone = "";
    private TextView textInitial, textName, textPhone, textBalance, textSent, textReceived;
    private BarChartView chart;
    private DatabaseHelper db;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_profile);
        Anim.handleBack(this);
        textInitial = findViewById(R.id.textInitial);
        Anim.zoomIn(this, textInitial);
        Anim.fadeIn(this, findViewById(R.id.textName));
        db = new DatabaseHelper(this);
        phone = getIntent().getStringExtra(HomeActivity.KEY_PHONE);
        if (phone == null) phone = "";
        textName = findViewById(R.id.textName);
        textPhone = findViewById(R.id.textPhone);
        textBalance = findViewById(R.id.textBalance);
        textSent = findViewById(R.id.textSent);
        textReceived = findViewById(R.id.textReceived);
        chart = findViewById(R.id.chartSpending);
        BottomNav.bind(this, phone, BottomNav.PROFILE);
        findViewById(R.id.rowEditName).setOnClickListener(v -> showEditNameDialog());
        findViewById(R.id.rowMyQr).setOnClickListener(v -> {
            Intent i = new Intent(this, QrActivity.class);
            i.putExtra(HomeActivity.KEY_PHONE, phone);
            i.putExtra(QrActivity.KEY_MODE, QrActivity.MODE_PROFILE);
            startActivity(i);
        });
        // dark mode: a switch (set the saved state first, then listen, so it never loops)
        SwitchCompat switchTheme = findViewById(R.id.switchTheme);
        switchTheme.setChecked(getSharedPreferences("cashwing_settings", MODE_PRIVATE).getBoolean("dark_mode", false));
        switchTheme.setOnCheckedChangeListener((button, checked) -> applyTheme(checked));
        findViewById(R.id.rowTheme).setOnClickListener(v -> switchTheme.toggle());
        findViewById(R.id.rowLanguage).setOnClickListener(v -> Lang.toggle());
        findViewById(R.id.rowReport).setOnClickListener(v -> {
            Intent i = new Intent(this, ReportActivity.class);
            i.putExtra(HomeActivity.KEY_PHONE, phone);
            Anim.open(this, i);
        });
        findViewById(R.id.rowChangePin).setOnClickListener(v -> showChangePinDialog());
        findViewById(R.id.rowRecovery).setOnClickListener(v -> RecoveryUi.showNewCode(this, phone));
        findViewById(R.id.rowSupport).setOnClickListener(v -> {
            try { startActivity(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + SUPPORT_PHONE))); }
            catch (ActivityNotFoundException e) { Toast.makeText(this, R.string.err_no_phone_app, Toast.LENGTH_SHORT).show(); }
        });
        ((Button)findViewById(R.id.btnLogout)).setOnClickListener(v -> logout());
        ((Button)findViewById(R.id.btnDelete)).setOnClickListener(v -> showDeleteDialog());
    }

    private void showDeleteDialog() {
        View view = getLayoutInflater().inflate(R.layout.dialog_delete_account, null);
        ((TextView) view.findViewById(R.id.textDeleteInfo)).setText(R.string.delete_account_message);
        EditText pinInput = view.findViewById(R.id.editDeletePin);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(R.string.delete_account).setView(view)
                .setPositiveButton(R.string.delete, null)          // set below so a wrong PIN keeps the dialog open
                .setNegativeButton(R.string.cancel, null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(b -> {
            String pin = DatabaseHelper.normalize(pinInput.getText().toString().trim());
            if (!pin.matches("[0-9]{8,12}")) {
                Toast.makeText(this, R.string.err_pin_range, Toast.LENGTH_LONG).show();
                return;
            }
            b.setEnabled(false);
            Cloud.deleteUser(this, phone, pin, result -> {
                if (result.equals(Cloud.OK)) {
                    dialog.dismiss();
                    Toast.makeText(this, R.string.account_deleted, Toast.LENGTH_LONG).show();
                    Anim.openClear(this, new Intent(this, MainActivity.class));
                } else {
                    b.setEnabled(true);
                    Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    @Override protected void onResume() {
        super.onResume();
        Cloud.startSync(this, phone);
        Cloud.setOnChange(this::loadProfile);
        loadProfile();
        Cloud.isAdmin(this, phone, admin -> { if (admin) showAdminEntry(); });
    }

    // only for an admin account (the server says so): a button that opens the support panel
    private void showAdminEntry() {
        View logout = findViewById(R.id.btnLogout);
        findViewById(R.id.btnDelete).setVisibility(View.GONE);      // an admin account cannot be deleted
        if (findViewById(R.id.btnAdminPanel) != null) return;
        Button b = new Button(this);
        b.setId(R.id.btnAdminPanel);
        b.setText(R.string.admin_panel);
        b.setAllCaps(false);
        b.setOnClickListener(v -> startActivity(new Intent(this, AdminActivity.class)
                .putExtra(HomeActivity.KEY_PHONE, phone)));
        android.view.ViewGroup parent = (android.view.ViewGroup) logout.getParent();
        parent.addView(b, parent.indexOfChild(logout));
    }

    @Override protected void onPause() {
        Cloud.setOnChange(null);
        super.onPause();
    }

    private void loadProfile() {
        if (db == null || phone.isEmpty()) return;
        String name = db.getName(phone);
        textName.setText(name);
        setInitial(name);
        textPhone.setText(phone);
        textBalance.setText(DatabaseHelper.money(db.getBalance(phone)));
        textSent.setText(DatabaseHelper.money(db.getTotalSent(phone)));
        textReceived.setText(DatabaseHelper.money(db.getTotalReceived(phone)));
        chart.setData(db.getDailySent(phone, 7), DatabaseHelper.lastDays(7));
    }

    private void showEditNameDialog() {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(R.string.hint_display_name);
        input.setText(textName.getText().toString());
        new AlertDialog.Builder(this).setTitle(R.string.edit_display_name).setView(input)
                .setPositiveButton(R.string.save, (dialog, which) -> {
                    String name = input.getText().toString().trim();
                    if (name.length() < 2 || name.length() > 60) {
                        Toast.makeText(this, R.string.err_name_range, Toast.LENGTH_LONG).show();
                        return;
                    }
                    Cloud.updateName(this, phone, name, result -> {
                        if (result.equals(Cloud.OK)) {
                            textName.setText(name);
                            setInitial(name);
                            Toast.makeText(this, R.string.name_updated, Toast.LENGTH_SHORT).show();
                        } else Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                    });
                }).setNegativeButton(R.string.cancel, null).show();
    }

    private void setInitial(String name) {
        String trimmed = name == null ? "" : name.trim();
        textInitial.setText(trimmed.isEmpty() ? "?" : trimmed.substring(0, trimmed.offsetByCodePoints(0, 1)).toUpperCase());
    }

    private void applyTheme(boolean dark) {
        getSharedPreferences("cashwing_settings", MODE_PRIVATE).edit().putBoolean("dark_mode", dark).apply();
        AppCompatDelegate.setDefaultNightMode(dark ? AppCompatDelegate.MODE_NIGHT_YES : AppCompatDelegate.MODE_NIGHT_NO);
    }

    private void showChangePinDialog() {
        View view = getLayoutInflater().inflate(R.layout.dialog_change_pin, null);
        EditText oldPin = view.findViewById(R.id.editOldPin);
        EditText newPin = view.findViewById(R.id.editNewPin);
        new AlertDialog.Builder(this).setTitle(R.string.change_pin).setView(view)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String oldValue = DatabaseHelper.normalize(oldPin.getText().toString().trim());
                    String newValue = DatabaseHelper.normalize(newPin.getText().toString().trim());
                    if (!oldValue.matches("[0-9]{8,12}") || !newValue.matches("[0-9]{8,12}")) {
                        Toast.makeText(this, R.string.err_pin_range, Toast.LENGTH_LONG).show();
                        return;
                    }
                    Cloud.changePin(this, phone, oldValue, newValue, result -> {
                        if (result.equals(Cloud.OK)) {
                            DevicePinManager.clear(this, phone);
                            try { DevicePinManager.save(this, phone, newValue); }
                            catch (Exception ignored) { }
                            Toast.makeText(this, R.string.pin_changed, Toast.LENGTH_SHORT).show();
                        } else Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                    });
                }).setNegativeButton(R.string.cancel, null).show();
    }

    private void logout() {
        Cloud.logout(this, phone);
        DevicePinManager.clear(this, phone);
        Anim.openClear(this, new Intent(this, MainActivity.class));
    }
}
