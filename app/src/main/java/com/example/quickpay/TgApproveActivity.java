package com.example.quickpay;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

/**
 * Asks the user to approve a login / sign-up on Telegram.
 * The app shows a 2-digit number; the user opens the bot, proves the phone number is theirs and taps the same
 * number there. Meanwhile this screen polls the server with a secret verifier that never leaves the phone
 * (the server stores only its hash). On success it returns the challenge id + verifier to the caller, which
 * sends them together with the PIN. Nothing secret travels inside a link.
 */
public class TgApproveActivity extends AppCompatActivity {
    public static final String EXTRA_PHONE = "phone";
    public static final String EXTRA_PURPOSE = "purpose";      // "LOGIN" or "SIGNUP"
    public static final String RESULT_CHALLENGE = "challenge";
    public static final String RESULT_VERIFIER = "verifier";

    private static final int POLL_MS = 2000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView textMatch, textStatus;
    private Button btnOpen;
    private ProgressBar progress;

    private String verifier = "";
    private String challengeId = "";
    private String link = "";
    private boolean finished = false;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_tg_approve);
        Anim.handleBack(this);

        String phone = getIntent().getStringExtra(EXTRA_PHONE);
        String purpose = getIntent().getStringExtra(EXTRA_PURPOSE);
        if (phone == null || phone.isEmpty() || !("LOGIN".equals(purpose) || "SIGNUP".equals(purpose))) {
            finish();
            return;
        }
        textMatch = findViewById(R.id.textMatch);
        textStatus = findViewById(R.id.textStatus);
        btnOpen = findViewById(R.id.btnOpenTelegram);
        progress = findViewById(R.id.progress);
        ((TextView) findViewById(R.id.textIntro)).setText(
                "SIGNUP".equals(purpose) ? R.string.tg_intro_signup : R.string.tg_intro_login);

        btnOpen.setOnClickListener(v -> openTelegram());
        findViewById(R.id.btnCancel).setOnClickListener(v -> {
            finished = true;
            setResult(RESULT_CANCELED);
            finish();
        });

        verifier = DeviceId.randomToken(32);   // 43 characters, known only to this screen
        Cloud.tgStart(this, phone, purpose, verifier, r -> {
            if (finished) return;
            if (!r.error.isEmpty()) {
                fail(r.error);
                return;
            }
            challengeId = r.challengeId;
            link = r.link;
            textMatch.setText(String.valueOf(r.matchNo));
            textStatus.setText(R.string.tg_status_waiting);
            btnOpen.setEnabled(true);
            handler.postDelayed(this::poll, POLL_MS);
        });
    }

    private void openTelegram() {
        if (link.isEmpty()) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.tg_open_failed, Toast.LENGTH_LONG).show();
        }
    }

    private void poll() {
        if (finished) return;
        Cloud.tgPoll(this, challengeId, verifier, status -> {
            if (finished) return;
            switch (status) {
                case "APPROVED":
                    finished = true;
                    Intent data = new Intent()
                            .putExtra(RESULT_CHALLENGE, challengeId)
                            .putExtra(RESULT_VERIFIER, verifier);
                    setResult(RESULT_OK, data);
                    finish();
                    return;
                case "DENIED":
                    fail(getString(R.string.tg_denied));
                    return;
                case "EXPIRED":
                    fail(getString(R.string.tg_expired));
                    return;
                case "PHONE_OK":
                    textStatus.setText(R.string.tg_status_pick);
                    break;
                case "PENDING":
                    textStatus.setText(R.string.tg_status_waiting);
                    break;
                default:
                    // a temporary network problem ("ERROR:..."): keep trying until the request expires
                    break;
            }
            handler.postDelayed(this::poll, POLL_MS);
        });
    }

    private void fail(String message) {
        finished = true;
        progress.setVisibility(View.GONE);
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        setResult(RESULT_CANCELED);
        finish();
    }

    @Override protected void onDestroy() {
        finished = true;
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
