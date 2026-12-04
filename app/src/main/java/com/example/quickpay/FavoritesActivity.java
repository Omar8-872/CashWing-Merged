package com.example.quickpay;

import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.util.ArrayList;

/** Saved beneficiaries. Tap one to send money (or, in pick mode, to choose it for a transfer). */
public class FavoritesActivity extends AppCompatActivity {
    public static final String KEY_PICK = "PICK";
    public static final String KEY_PICKED = "PICKED";

    private String phone = "";
    private boolean pick;
    private DatabaseHelper db;
    private LinearLayout container;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_favorites);
        Anim.fadeIn(this, findViewById(R.id.textTitle));
        Anim.handleBack(this);
        phone = getIntent().getStringExtra(HomeActivity.KEY_PHONE);
        if (phone == null) phone = "";
        pick = getIntent().getBooleanExtra(KEY_PICK, false);
        db = new DatabaseHelper(this);
        container = findViewById(R.id.listContainer);
        ((Button) findViewById(R.id.btnAdd)).setOnClickListener(v -> showAddDialog());
        Cloud.startSync(this, phone);
    }

    @Override protected void onResume() {
        super.onResume();
        Cloud.setOnChange(this::render);
        render();
    }

    @Override protected void onPause() {
        Cloud.setOnChange(null);
        super.onPause();
    }

    private void render() {
        ArrayList<DatabaseHelper.Favorite> list = db.getFavorites(phone);
        container.removeAllViews();
        if (list.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.favorites_empty);
            empty.setTextColor(getColor(R.color.pay_gray));
            empty.setTextSize(15);
            empty.setPadding(0, 24, 0, 0);
            container.addView(empty);
            return;
        }
        LayoutInflater inflater = LayoutInflater.from(this);
        for (DatabaseHelper.Favorite f : list) {
            View row = inflater.inflate(R.layout.item_favorite, container, false);
            String initial = f.alias.isEmpty() ? "?" : f.alias.substring(0, 1).toUpperCase();
            ((TextView) row.findViewById(R.id.textInitial)).setText(initial);
            ((TextView) row.findViewById(R.id.textAlias)).setText(f.alias);
            ((TextView) row.findViewById(R.id.textPhone)).setText(f.phone);
            row.setOnClickListener(v -> choose(f));
            ((ImageButton) row.findViewById(R.id.btnDelete)).setOnClickListener(v -> confirmDelete(f));
            container.addView(row);
        }
    }

    private void choose(DatabaseHelper.Favorite f) {
        if (pick) {
            Intent result = new Intent();
            result.putExtra(KEY_PICKED, f.phone);
            setResult(RESULT_OK, result);
            Anim.close(this);
            return;
        }
        Intent intent = new Intent(this, TransferActivity.class);
        intent.putExtra(HomeActivity.KEY_PHONE, phone);
        intent.putExtra(TransferActivity.KEY_PREFILL_RECEIVER, f.phone);
        Anim.open(this, intent);
    }

    private void confirmDelete(DatabaseHelper.Favorite f) {
        new AlertDialog.Builder(this)
                .setTitle(f.alias)
                .setMessage(R.string.favorite_remove_ask)
                .setPositiveButton(R.string.delete, (d, w) -> Cloud.removeFavorite(this, phone, f.phone, result -> {
                    if (!result.equals(Cloud.OK)) Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                }))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // adding a phone that is already saved only changes its name
    private void showAddDialog() {
        View view = getLayoutInflater().inflate(R.layout.dialog_add_favorite, null);
        EditText editPhone = view.findViewById(R.id.editFavPhone);
        EditText editAlias = view.findViewById(R.id.editFavAlias);
        new AlertDialog.Builder(this)
                .setTitle(R.string.favorite_add)
                .setView(view)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String p = DatabaseHelper.normalize(editPhone.getText().toString().trim());
                    String alias = editAlias.getText().toString().trim();
                    if (!p.matches("[0-9]{11}")) {
                        Toast.makeText(this, R.string.err_phone_11, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    Cloud.saveFavorite(this, phone, p, alias, result -> {
                        if (!result.equals(Cloud.OK)) Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                    });
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }
}
