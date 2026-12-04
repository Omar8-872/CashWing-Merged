package com.example.quickpay;

import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanOptions;

public class QrActivity extends AppCompatActivity {
    public static final String KEY_MODE = "QR_MODE";
    public static final String MODE_PROFILE = "profile";   // static QR of the profile, no timer
    private static final String QR_PREFIX = "CASHWING:QR:";            // rotating one-time transfer QR
    private static final String PROFILE_PREFIX = "CASHWING:PROFILE:";  // static profile QR
    private boolean profileMode = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String phone = "";
    private long expiresAtMs = 0L;
    private boolean creatingQr = false;
    private ImageView image;
    private TextView textCountdown, textQrPhone;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (isFinishing()) return;
            long remaining = expiresAtMs - System.currentTimeMillis();
            if (remaining <= 0L) {
                textCountdown.setText(R.string.qr_refreshing);
                createFreshQr();
            } else {
                long seconds = (remaining + 999L) / 1000L;
                textCountdown.setText(getString(R.string.qr_valid_for, seconds / 60, seconds % 60));
                handler.postDelayed(this, 1000L);
            }
        }
    };

    private final androidx.activity.result.ActivityResultLauncher<ScanOptions> scanner =
            registerForActivityResult(new ScanContract(), result -> {
        if (result.getContents() == null) return;
        String value = result.getContents().trim();
        if (value.startsWith(PROFILE_PREFIX)) {
            // a profile QR only opens the transfer screen with that receiver; the receiver is still checked on send
            String target = value.substring(PROFILE_PREFIX.length()).trim();
            if (!target.matches("[0-9]{11}")) {
                Toast.makeText(this, R.string.err_qr_invalid, Toast.LENGTH_LONG).show();
                return;
            }
            if (phone.equals(target)) {
                Toast.makeText(this, R.string.err_self_transfer, Toast.LENGTH_LONG).show();
                return;
            }
            Intent intent = new Intent(this, TransferActivity.class);
            intent.putExtra(HomeActivity.KEY_PHONE, phone);
            intent.putExtra(TransferActivity.KEY_PREFILL_RECEIVER, target);
            startActivity(intent);
            return;
        }
        if (!value.startsWith(QR_PREFIX)) {
            Toast.makeText(this, R.string.err_qr_invalid, Toast.LENGTH_LONG).show();
            return;
        }
        String qrToken = value.substring(QR_PREFIX.length()).trim();
        if (!qrToken.matches("[0-9a-f]{64}")) {
            Toast.makeText(this, R.string.err_qr_invalid, Toast.LENGTH_LONG).show();
            return;
        }
        Cloud.checkQrToken(this, phone, qrToken, (receiver, name, error) -> {
            if (!error.isEmpty()) {
                Toast.makeText(this, error, Toast.LENGTH_LONG).show();
                return;
            }
            if (phone.equals(receiver)) {
                Toast.makeText(this, R.string.err_self_transfer, Toast.LENGTH_LONG).show();
                return;
            }
            Intent intent = new Intent(this, TransferActivity.class);
            intent.putExtra(HomeActivity.KEY_PHONE, phone);
            intent.putExtra(TransferActivity.KEY_PREFILL_RECEIVER, receiver);
            intent.putExtra(TransferActivity.KEY_QR_TOKEN, qrToken);
            startActivity(intent);
        });
    });

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_qr);
        phone = getIntent().getStringExtra(HomeActivity.KEY_PHONE);
        if (phone == null || phone.trim().isEmpty()) {
            Toast.makeText(this, R.string.err_session, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        textQrPhone = findViewById(R.id.textQrPhone);
        textCountdown = findViewById(R.id.textQrCountdown);
        image = findViewById(R.id.imageQr);
        textQrPhone.setText(phone);
        profileMode = MODE_PROFILE.equals(getIntent().getStringExtra(KEY_MODE));
        TextView note = findViewById(R.id.textQrNote);
        if (profileMode) {
            textCountdown.setVisibility(android.view.View.GONE);   // the profile QR never expires
            note.setText(R.string.qr_profile_note);
        }
        findViewById(R.id.btnScanQr).setOnClickListener(v -> scanAnotherQr());
        findViewById(R.id.btnQrBack).setOnClickListener(v -> finish());
        if (profileMode) renderQr(PROFILE_PREFIX + phone); else createFreshQr();
    }

    @Override protected void onResume() {
        super.onResume();
        if (profileMode) return;
        if (expiresAtMs > 0 && System.currentTimeMillis() >= expiresAtMs) createFreshQr();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void createFreshQr() {
        if (creatingQr || isFinishing() || isDestroyed()) return;
        creatingQr = true;
        expiresAtMs = 0L;
        handler.removeCallbacks(ticker);
        image.setImageDrawable(null);
        textCountdown.setText(R.string.qr_refreshing);
        Cloud.createQr(this, phone, (token, expiry, error) -> {
            creatingQr = false;
            if (isFinishing() || isDestroyed()) return;
            if (!error.isEmpty()) {
                textCountdown.setText(error);
                handler.postDelayed(this::createFreshQr, 15000L);
                return;
            }
            if (token.isEmpty() || expiry <= System.currentTimeMillis()) {
                textCountdown.setText(R.string.qr_refreshing);
                handler.postDelayed(this::createFreshQr, 1000L);
                return;
            }
            expiresAtMs = expiry;
            renderQr(QR_PREFIX + token);
            ticker.run();
        });
    }

    private void renderQr(String value) {
        try {
            int size = 720;
            BitMatrix matrix = new QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, size, size);
            Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            for (int x = 0; x < size; x++) {
                for (int y = 0; y < size; y++) {
                    bitmap.setPixel(x, y, matrix.get(x, y) ? android.graphics.Color.BLACK : android.graphics.Color.WHITE);
                }
            }
            image.setImageBitmap(bitmap);
        } catch (WriterException e) {
            Toast.makeText(this, R.string.err_qr_create, Toast.LENGTH_LONG).show();
        }
    }

    private void scanAnotherQr() {
        ScanOptions options = new ScanOptions();
        options.setPrompt(getString(R.string.qr_scan_prompt));
        options.setBeepEnabled(false);
        options.setOrientationLocked(false);
        options.setDesiredBarcodeFormats(ScanOptions.QR_CODE);
        scanner.launch(options);
    }
}
