package net.wingfactor.app;

import android.widget.Button;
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
        app.screen("Booked slots", back);
        app.action(app.body, LABELS[period], false,
                () -> app.choose("Show booked slots", LABELS, choice -> {
                    period = choice;
                    open();
                }));
        TextView interview = total("Interview slots booked");
        TextView certification = total("Certification slots booked");
        Button refresh = app.action(app.body, "Refresh totals", false, null);
        refresh.setOnClickListener(v -> load(refresh, interview, certification));
        load(refresh, interview, certification);
    }

    private TextView total(String label) {
        LinearLayout card = app.card(app.body);
        app.addText(card, label, 16, app.muted, true);
        TextView count = app.addText(card, "", 38, app.text, true);
        count.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        return count;
    }

    private void load(Button refresh, TextView interview, TextView certification) {
        String requested = PERIODS[period];
        interview.setText("Loading…");
        certification.setText("Loading…");
        app.notice("");
        app.task(refresh, "", () -> {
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
            interview.setText("Unavailable");
            certification.setText("Unavailable");
            sessionFailed.accept(failure);
        });
    }

    private String format(long value) {
        return value < 0 ? "Unavailable" : NumberFormat.getIntegerInstance(Locale.forLanguageTag("en-IN")).format(value);
    }
}
