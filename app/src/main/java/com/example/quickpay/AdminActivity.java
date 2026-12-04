package com.example.quickpay;

import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Support panel: read-only look-up of one customer's full history. The server checks admin + PIN every time. */
public class AdminActivity extends AppCompatActivity {
    private String phone = "";
    private TextView out;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        phone = getIntent().getStringExtra(HomeActivity.KEY_PHONE);
        if (phone == null) phone = "";
        Anim.handleBack(this);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        EditText target = new EditText(this);
        target.setHint(R.string.admin_target_hint);
        target.setInputType(InputType.TYPE_CLASS_PHONE);
        target.setSingleLine(true);
        EditText pin = new EditText(this);
        pin.setHint(R.string.hint_current_pin);
        pin.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pin.setSingleLine(true);
        EditText reason = new EditText(this);
        reason.setHint(R.string.admin_reason_hint);
        reason.setSingleLine(true);
        Button go = new Button(this);
        go.setText(R.string.admin_lookup);
        go.setAllCaps(false);
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button freeze = actionButton(R.string.admin_freeze);
        Button unfreeze = actionButton(R.string.admin_unfreeze);
        Button signout = actionButton(R.string.admin_signout);
        actions.addView(freeze, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        actions.addView(unfreeze, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        actions.addView(signout, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        out = new TextView(this);
        out.setTextIsSelectable(true);
        out.setTypeface(android.graphics.Typeface.MONOSPACE);
        out.setTextSize(12);
        out.setGravity(Gravity.START);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(out, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(target);
        root.addView(pin);
        root.addView(reason);
        root.addView(go);
        root.addView(actions);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        go.setOnClickListener(v -> run(null, target, pin, reason, go, freeze, unfreeze, signout));
        freeze.setOnClickListener(v -> confirm(target, () -> run("FREEZE", target, pin, reason, go, freeze, unfreeze, signout)));
        unfreeze.setOnClickListener(v -> confirm(target, () -> run("UNFREEZE", target, pin, reason, go, freeze, unfreeze, signout)));
        signout.setOnClickListener(v -> confirm(target, () -> run("SIGNOUT", target, pin, reason, go, freeze, unfreeze, signout)));
    }

    private Button actionButton(int label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        return b;
    }

    // a destructive action always asks first, naming the account
    private void confirm(EditText target, Runnable yes) {
        String t = DatabaseHelper.normalize(target.getText().toString().trim());
        if (!t.matches("01[0-9]{9}")) {
            Toast.makeText(this, R.string.err_phone_mobile, Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(this).setMessage(getString(R.string.admin_confirm, t))
                .setPositiveButton(R.string.admin_done, (d, w) -> yes.run())
                .setNegativeButton(R.string.cancel, null).show();
    }

    /** action == null: look-up only. Otherwise FREEZE / UNFREEZE / SIGNOUT. The server checks admin + PIN every time. */
    private void run(String action, EditText target, EditText pin, EditText reason, Button... buttons) {
        String t = DatabaseHelper.normalize(target.getText().toString().trim());
        String p = DatabaseHelper.normalize(pin.getText().toString().trim());
        if (!t.matches("01[0-9]{9}") || !p.matches("[0-9]{8,12}")) {
            Toast.makeText(this, R.string.err_pin_range, Toast.LENGTH_LONG).show();
            return;
        }
        for (Button b : buttons) b.setEnabled(false);
        Cloud.JsonResult done = (error, j) -> {
            for (Button b : buttons) b.setEnabled(true);
            pin.setText("");
            if (error != null) {
                Toast.makeText(this, error, Toast.LENGTH_LONG).show();
            } else {
                out.setText(format(j));
            }
        };
        if (action == null) {
            Cloud.adminLookup(this, phone, p, t, done);
        } else {
            Cloud.adminAction(this, phone, p, action, t, reason.getText().toString().trim(), done);
        }
    }

    private static String time(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(ms));
    }

    private static String format(JSONObject j) {
        StringBuilder s = new StringBuilder();
        JSONObject a = j.optJSONObject("account");
        if (a == null) return "No such account";
        s.append(a.optString("phone")).append("  ").append(a.optString("name")).append('\n')
         .append("balance ").append(a.optString("balance")).append("  active ").append(a.optBoolean("active"))
         .append("  incarnation ").append(a.optInt("incarnation")).append('\n')
         .append("created ").append(a.optString("created_at")).append('\n');
        if (!a.isNull("deleted_at")) s.append("deleted ").append(a.optString("deleted_at")).append('\n');
        if (j.optBoolean("frozen", false)) {
            s.append("*** FROZEN ***  ").append(j.optString("frozen_reason", "")).append('\n');
        }

        JSONArray d = j.optJSONArray("deletions");
        s.append("\n== deletions: ").append(d == null ? 0 : d.length()).append('\n');
        for (int i = 0; d != null && i < d.length(); i++) {
            JSONObject o = d.optJSONObject(i);
            s.append(o.optString("deleted_at")).append("  bal ").append(o.optString("balance_at_deletion"))
             .append("  ").append(o.optString("name")).append("  tg ").append(o.optString("tg_user_id"))
             .append("  ip ").append(o.optString("ip")).append('\n');
        }
        JSONArray t = j.optJSONArray("transactions");
        s.append("\n== transactions (newest ").append(t == null ? 0 : t.length()).append(")\n");
        for (int i = 0; t != null && i < t.length(); i++) {
            JSONObject o = t.optJSONObject(i);
            s.append(time(o.optLong("ts"))).append("  ").append(o.optString("sender")).append(" -> ")
             .append(o.optString("receiver")).append("  ").append(o.optString("amount")).append("  ")
             .append(o.optString("status")).append('\n');
        }
        JSONArray e = j.optJSONArray("security");
        s.append("\n== security log\n");
        for (int i = 0; e != null && i < Math.min(e.length(), 60); i++) {
            JSONObject o = e.optJSONObject(i);
            s.append(o.optString("created_at")).append("  ").append(o.optString("event")).append("  ip ")
             .append(o.optString("ip")).append('\n');
        }
        return s.toString();
    }
}
