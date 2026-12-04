package net.wingfactor.app;

import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.text.NumberFormat;
import java.util.Locale;
import java.util.function.Consumer;

final class BookingDashboard {
    private static final String[] LABELS = {"Today in IST", "Upcoming", "All time"};
    private static final String[] PERIODS = {"today", "upcoming", "all"};

    private final MainActivity app;
    private final Runnable back;
    private final Consumer<Exception> sessionFailed;
    private int period;

    BookingDashboard(MainActivity app, Runnable back, Consumer<Exception> sessionFailed) {
        this.app = app;
        this.back = back;
        this.sessionFailed = sessionFailed;
    }

    void open() {
        LinearLayout header = app.screen("Dashboard", null, null, false);
        app.bottomNav(true, back, () -> {});
        app.addText(app.body, "Booked slots", 26, app.text, true);
        app.action(app.body, LABELS[period] + "  ▾", false,
                () -> app.choose("Show booked slots", LABELS, choice -> {
                    if (period == choice) return;
                    period = choice;
                    open();
                }));
        boolean sideBySide = app.getResources().getConfiguration().screenWidthDp >= 360
                && app.getResources().getConfiguration().fontScale <= 1.2f;
        LinearLayout totals = sideBySide ? app.horizontal() : app.vertical();
        app.body.addView(totals);
        TextView interview = total(totals, "Interview", sideBySide, false);
        TextView certification = total(totals, "Certification", sideBySide, true);
        View refresh = app.icon(R.drawable.ui_refresh, "Refresh totals", false, () -> {});
        header.addView(refresh);
        refresh.setOnClickListener(view -> load(refresh, interview, certification));
        load(refresh, interview, certification);
    }

    private TextView total(LinearLayout parent, String label, boolean sideBySide, boolean second) {
        LinearLayout card = app.vertical();
        card.setPadding(app.dp(14), app.dp(12), app.dp(14), app.dp(14));
        card.setBackground(app.shape(second ? app.selected : app.surface, app.border, 18));
        LinearLayout.LayoutParams size = sideBySide ? new LinearLayout.LayoutParams(0, -1, 1)
                : new LinearLayout.LayoutParams(-1, -2);
        size.setMargins(sideBySide && second ? app.dp(9) : 0, app.dp(12), 0, 0);
        parent.addView(card, size);
        app.addText(card, label, 15, second ? app.gold : app.accent, true);
        TextView count = app.addText(card, "", 36, app.text, true);
        count.setGravity(Gravity.START);
        count.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        app.addText(card, "Booked slots", 13, app.muted, false);
        return count;
    }

    private void load(View refresh, TextView interview, TextView certification) {
        String requested = PERIODS[period];
        interview.setText("—");
        certification.setText("—");
        app.task(refresh, "Loading totals…", () -> {
            var result = app.api.bookingCounts(requested);
            if (!requested.equals(result.optString("period"))
                    || !result.has("interview") || !result.has("certification")) {
                throw new IOException("Unexpected dashboard response.");
            }
            return result;
        }, result -> {
            interview.setText(format(result.optLong("interview", -1)));
            certification.setText(format(result.optLong("certification", -1)));
        }, failure -> {
            interview.setText("—");
            certification.setText("—");
            sessionFailed.accept(failure);
        });
    }

    private String format(long value) {
        return value < 0 ? "—" : NumberFormat.getIntegerInstance(Locale.forLanguageTag("en-IN")).format(value);
    }
}
