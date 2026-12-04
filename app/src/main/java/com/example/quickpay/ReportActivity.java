package com.example.quickpay;

import android.os.Bundle;
import android.widget.Button;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;

public class ReportActivity extends AppCompatActivity {
    private TextView textMonth, textSummary, textHistory;
    private BarChartView chart;
    private Calendar month;
    private String phone = "";
    private DatabaseHelper db;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_report);
        Anim.fadeIn(this, findViewById(R.id.textTitle));
        phone = getIntent().getStringExtra(HomeActivity.KEY_PHONE);
        if (phone == null) phone = "";
        db = new DatabaseHelper(this);
        textMonth = findViewById(R.id.textMonth);
        textSummary = findViewById(R.id.textSummary);
        textHistory = findViewById(R.id.textHistory);
        chart = findViewById(R.id.chartMonths);
        Button prev = findViewById(R.id.btnPrev), next = findViewById(R.id.btnNext), back = findViewById(R.id.btnBack);
        month = Calendar.getInstance();
        month.set(Calendar.DAY_OF_MONTH, 1);
        prev.setOnClickListener(v -> { month.add(Calendar.MONTH, -1); showMonth(); });
        next.setOnClickListener(v -> { if (!isCurrentMonth()) { month.add(Calendar.MONTH, 1); showMonth(); } });
        back.setOnClickListener(v -> Anim.close(this));
    }

    @Override protected void onResume() {
        super.onResume();
        Cloud.startSync(this, phone);
        Cloud.setOnChange(this::showMonth);
        showMonth();
    }

    @Override protected void onPause() {
        Cloud.setOnChange(null);
        super.onPause();
    }

    private boolean isCurrentMonth() {
        Calendar now = Calendar.getInstance();
        return now.get(Calendar.YEAR) == month.get(Calendar.YEAR)
                && now.get(Calendar.MONTH) == month.get(Calendar.MONTH);
    }

    private void showMonth() {
        if (phone.isEmpty()) {
            textSummary.setText(R.string.err_session);
            return;
        }
        textMonth.setText(new SimpleDateFormat("MMMM yyyy", Lang.labelLocale()).format(month.getTime()));
        ArrayList<TransactionRecord> all = db.getTransactions(phone);
        double sentSum = 0.0, receivedSum = 0.0;
        int count = 0;
        StringBuilder lines = new StringBuilder();
        double[] monthly = new double[6];
        String[] labels = new String[6];
        Calendar first = (Calendar) month.clone();
        first.add(Calendar.MONTH, -5);
        for (int i = 0; i < 6; i++) {
            Calendar c = (Calendar) first.clone();
            c.add(Calendar.MONTH, i);
            labels[i] = new SimpleDateFormat("MMM", Lang.labelLocale()).format(c.getTime());
        }

        for (TransactionRecord tx : all) {
            if (!DatabaseHelper.COMPLETED.equals(tx.status)) continue;
            Calendar txMonth = Calendar.getInstance();
            txMonth.setTimeInMillis(tx.id);
            boolean sent = phone.equals(tx.sender);
            if (sent) {
                int index = monthIndex(txMonth, first);
                if (index >= 0 && index < 6) monthly[index] += tx.amount;
            }
            if (!sameMonth(txMonth, month)) continue;
            if (sent) sentSum += tx.amount;
            else receivedSum += tx.amount;
            count++;

            String type = sent ? getString(R.string.filter_sent) : getString(R.string.filter_received);
            String status = getString(R.string.status_completed);
            String other = db.getName(sent ? tx.receiver : tx.sender);
            lines.append(type).append(sent ? "  -" : "  +")
                    .append(DatabaseHelper.money(tx.amount))
                    .append("\n").append(formatTime(tx.id))
                    .append("\n").append(getString(R.string.history_with)).append(" ").append(other)
                    .append("  •  ").append(status).append("\n\n");
        }
        textSummary.setText(getString(R.string.report_summary_values,
                DatabaseHelper.money(sentSum), DatabaseHelper.money(receivedSum), count));
        textHistory.setText(lines.length() == 0 ? getString(R.string.no_tx_month) : lines.toString().trim());
        chart.setData(monthly, labels);
    }

    private String formatTime(long timestamp) {
        return new SimpleDateFormat("dd MMM yyyy, hh:mm a", Lang.labelLocale()).format(new Date(timestamp));
    }

    private boolean sameMonth(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
                && a.get(Calendar.MONTH) == b.get(Calendar.MONTH);
    }

    private int monthIndex(Calendar c, Calendar first) {
        return (c.get(Calendar.YEAR) - first.get(Calendar.YEAR)) * 12
                + c.get(Calendar.MONTH) - first.get(Calendar.MONTH);
    }
}
