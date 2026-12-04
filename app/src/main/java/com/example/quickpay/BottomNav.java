package com.example.quickpay;

import android.content.Intent;
import android.graphics.Typeface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

/**
 * The bottom bar shared by Home, History, Donate and Profile (layout view_bottom_nav).
 * Call BottomNav.bind(this, phone, BottomNav.X) after setContentView.
 * The back stack stays "Home + one tab": a tab opened from another tab replaces it.
 */
public class BottomNav {
    public static final int HOME = 0;
    public static final int HISTORY = 1;
    public static final int DONATE = 2;
    public static final int PROFILE = 3;

    private static final Class<?>[] TARGETS = {
            HomeActivity.class, HistoryActivity.class, CharityActivity.class, ProfileActivity.class
    };

    public static void bind(AppCompatActivity activity, String phone, int selected) {
        View nav = activity.findViewById(R.id.bottomNav);
        if (!(nav instanceof ViewGroup)) return;
        ViewGroup row = (ViewGroup) nav;
        int on = activity.getColor(R.color.pay_primary);
        int off = activity.getColor(R.color.pay_gray);
        for (int i = 0; i < row.getChildCount() && i < TARGETS.length; i++) {
            ViewGroup item = (ViewGroup) row.getChildAt(i);
            ImageView icon = (ImageView) item.getChildAt(0);
            TextView label = (TextView) item.getChildAt(1);
            boolean active = i == selected;
            icon.setColorFilter(active ? on : off);
            label.setTextColor(active ? on : off);
            label.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            item.setSelected(active);
            final int index = i;
            item.setOnClickListener(v -> go(activity, phone, selected, index));
        }
    }

    private static void go(AppCompatActivity activity, String phone, int selected, int target) {
        if (target == selected) return;
        Intent intent = new Intent(activity, TARGETS[target]);
        intent.putExtra(HomeActivity.KEY_PHONE, phone);
        if (target == HOME) {
            Anim.openHome(activity, intent);     // clears the tab above Home
            return;
        }
        Anim.open(activity, intent);
        if (selected != HOME) {
            activity.finish();                   // tab -> tab: do not pile up screens
        }
    }
}
