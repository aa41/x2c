package dev.x2c.fixture.inflaterdiff;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import dev.x2c.runtime.X2C;
import dev.x2c.runtime.X2cResources;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Differential test: every layout of this module is inflated by Android's LayoutInflater and by
 * X2C-generated code into identical parents, laid out, and compared view by view.
 *
 * <p>Launch: {@code adb shell am start -n <app>/dev.x2c.fixture.inflaterdiff.InflaterDiffActivity}.
 * The first line reads {@code INFLATER DIFF PASS} or {@code INFLATER DIFF FAIL}.</p>
 */
public final class InflaterDiffActivity extends Activity {
    private static final String TAG = "X2cInflaterDiff";
    private static final int MAX_LISTED = 60;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(16);
        page.setPadding(padding, padding, padding, padding);
        TextView summary = new TextView(this);
        summary.setTextSize(18);
        TextView details = new TextView(this);
        details.setTextSize(11);
        page.addView(summary);
        page.addView(details);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(page);
        setContentView(scroll);

        Report report = run();
        summary.setText(report.summary());
        details.setText(report.details());
        Log.i(TAG, report.summary());
        for (String line : report.lines) Log.w(TAG, line);
    }

    private Report run() {
        Report report = new Report();
        X2cResources resources = X2C.resources(InflaterDiffActivity.class);
        if (resources.isSystemResources()) {
            report.lines.add("X2C generation is not active for this module; nothing to compare");
            report.failed = true;
            return report;
        }
        int width = dp(360);
        int height = dp(4000);
        for (LayoutRef layout : layouts()) {
            ViewTreeDiff diff = new ViewTreeDiff();
            try {
                FrameLayout nativeParent = parent(width, height);
                FrameLayout x2cParent = parent(width, height);
                View expected = LayoutInflater.from(this).inflate(layout.id, nativeParent, false);
                View actual = resources.inflate(this, layout.name, x2cParent, false);
                nativeParent.addView(expected);
                x2cParent.addView(actual);
                measureAndLayout(nativeParent, width, height);
                measureAndLayout(x2cParent, width, height);
                diff.compare(layout.name + ":" + ViewTreeDiff.simpleName(expected), expected, actual);
            } catch (RuntimeException error) {
                report.failed = true;
                report.lines.add(layout.name + " threw " + error);
                Log.e(TAG, "Inflating " + layout.name + " failed", error);
                continue;
            }
            report.layouts++;
            report.views += diff.views();
            report.checks += diff.checks();
            if (!diff.mismatches().isEmpty()) {
                report.failed = true;
                report.failedLayouts++;
                report.lines.addAll(diff.mismatches());
            }
        }
        return report;
    }

    /** Every layout resource of this module, discovered from its generated R class. */
    private List<LayoutRef> layouts() {
        List<LayoutRef> result = new ArrayList<LayoutRef>();
        for (Field field : R.layout.class.getFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || field.getType() != int.class) continue;
            try {
                result.add(new LayoutRef(field.getName(), field.getInt(null)));
            } catch (IllegalAccessException error) {
                throw new IllegalStateException(error);
            }
        }
        Collections.sort(result, (left, right) -> left.name.compareTo(right.name));
        return result;
    }

    private FrameLayout parent(int width, int height) {
        FrameLayout parent = new FrameLayout(this);
        parent.setLayoutParams(new FrameLayout.LayoutParams(width, height));
        return parent;
    }

    private static void measureAndLayout(View view, int width, int height) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static final class LayoutRef {
        final String name;
        final int id;

        LayoutRef(String name, int id) {
            this.name = name;
            this.id = id;
        }
    }

    private static final class Report {
        final List<String> lines = new ArrayList<String>();
        boolean failed;
        int layouts;
        int failedLayouts;
        int views;
        int checks;

        String summary() {
            return (failed ? "INFLATER DIFF FAIL" : "INFLATER DIFF PASS") + " · " + layouts
                    + " layouts · " + views + " views · " + checks + " checks"
                    + (failed ? " · " + failedLayouts + " layouts differ · " + lines.size()
                            + " findings" : "");
        }

        String details() {
            StringBuilder text = new StringBuilder();
            for (int index = 0; index < Math.min(MAX_LISTED, lines.size()); index++) {
                text.append(lines.get(index)).append('\n');
            }
            if (lines.size() > MAX_LISTED) {
                text.append("… ").append(lines.size() - MAX_LISTED).append(" more in logcat ")
                        .append(TAG);
            }
            return text.toString();
        }
    }
}
