package com.example.quickpay;

import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.RadioGroup;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

public class HistoryActivity extends AppCompatActivity {
    private TextView textHistory;
    private EditText editSearch;
    private RadioGroup radioFilter;
    private DatabaseHelper db;
    private String phone = "";
    private ArrayList<TransactionRecord> cachedTransactions = new ArrayList<>();

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_history);
        Anim.fadeIn(this, findViewById(R.id.textTitle));
        Anim.fadeIn(this, findViewById(R.id.textHistory));
        phone = getIntent().getStringExtra(HomeActivity.KEY_PHONE);
        if (phone == null) phone = "";
        db = new DatabaseHelper(this);
        textHistory = findViewById(R.id.textHistory);
        editSearch = findViewById(R.id.editSearch);
        radioFilter = findViewById(R.id.radioFilter);
        textHistory.setMovementMethod(LinkMovementMethod.getInstance());
        textHistory.setLinksClickable(true);
        BottomNav.bind(this, phone, BottomNav.HISTORY);
        editSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { renderHistory(); }
            @Override public void afterTextChanged(Editable e) {}
        });
        radioFilter.setOnCheckedChangeListener((group, id) -> renderHistory());
    }

    @Override protected void onResume() {
        super.onResume();
        Cloud.startSync(this, phone);
        Cloud.setOnChange(this::loadHistory);
        loadHistory();
    }

    @Override protected void onPause() {
        Cloud.setOnChange(null);
        super.onPause();
    }

    private void loadHistory() {
        if (phone.isEmpty()) {
            textHistory.setText(R.string.err_session);
            return;
        }
        cachedTransactions = db.getTransactions(phone);
        renderHistory();
    }

    private String filterValue() {
        int selected = radioFilter.getCheckedRadioButtonId();
        if (selected == R.id.radioSent) return "Sent";
        if (selected == R.id.radioReceived) return "Received";
        if (selected == R.id.radioRejected) return "Rejected";
        return "All";
    }

    private void renderHistory() {
        if (cachedTransactions == null || cachedTransactions.isEmpty()) {
            textHistory.setText(R.string.no_transactions_found);
            return;
        }
        String filter = filterValue();
        String search = DatabaseHelper.normalize(editSearch.getText().toString().trim()).toLowerCase(Locale.ROOT);
        SpannableStringBuilder out = new SpannableStringBuilder();
        for (TransactionRecord tx : cachedTransactions) {
            boolean sent = phone.equals(tx.sender);
            String type = DatabaseHelper.REJECTED.equals(tx.status) ? "Rejected" : (sent ? "Sent" : "Received");
            if (!filter.equals("All") && !filter.equals(type)) continue;
            String otherPhone = sent ? tx.receiver : tx.sender;
            String otherName = db.getName(otherPhone);
            String amount = DatabaseHelper.money(tx.amount);
            String date = formatTime(tx.id);
            String status = DatabaseHelper.REJECTED.equals(tx.status)
                    ? getString(R.string.status_rejected) : getString(R.string.status_completed);
            String ref = String.valueOf(tx.id);
            String searchable = (type + " " + status + " " + amount + " " + date + " " + otherPhone + " " + otherName + " " + ref).toLowerCase(Locale.ROOT);
            if (!search.isEmpty() && !searchable.contains(search)) continue;

            String typeLabel = DatabaseHelper.REJECTED.equals(tx.status) ? getString(R.string.filter_rejected)
                    : (sent ? getString(R.string.filter_sent) : getString(R.string.filter_received));
            out.append(typeLabel).append("  ").append(sent ? "-" : "+").append(amount)
                    .append("\n").append(date).append("\n")
                    .append(getString(R.string.history_with)).append(" ").append(otherName)
                    .append(" (").append(otherPhone).append(")")
                    .append("\n").append(getString(R.string.history_status)).append(" ").append(status)
                    .append("\n").append(getString(R.string.history_reference)).append(" ");
            int start = out.length();
            out.append(ref);
            int end = out.length();
            out.setSpan(new ClickableSpan() {
                @Override public void onClick(View widget) { showTransactionDetails(tx, sent); }
            }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            out.append("\n\n");
        }
        textHistory.setText(out.length() == 0 ? getString(R.string.no_transactions_found) : out);
    }

    private void showTransactionDetails(TransactionRecord tx, boolean sent) {
        String from = db.getName(tx.sender) + " (" + tx.sender + ")";
        String to = db.getName(tx.receiver) + " (" + tx.receiver + ")";
        String status = DatabaseHelper.REJECTED.equals(tx.status)
                ? getString(R.string.status_rejected) : getString(R.string.status_completed);
        String details = getString(R.string.history_detail_amount, DatabaseHelper.money(tx.amount))
                + "\n" + getString(R.string.history_detail_type, sent ? getString(R.string.filter_sent) : getString(R.string.filter_received))
                + "\n" + getString(R.string.history_detail_from, from)
                + "\n" + getString(R.string.history_detail_to, to)
                + "\n" + getString(R.string.history_detail_date, formatTime(tx.id))
                + "\n" + getString(R.string.history_detail_status, status)
                + "\n" + getString(R.string.history_detail_reference, tx.id);
        new AlertDialog.Builder(this).setTitle(R.string.transaction_details)
                .setMessage(details).setPositiveButton(R.string.close, null).show();
    }

    private String formatTime(long timestamp) {
        return new SimpleDateFormat("dd MMM yyyy, hh:mm a", Lang.labelLocale()).format(new Date(timestamp));
    }
}
