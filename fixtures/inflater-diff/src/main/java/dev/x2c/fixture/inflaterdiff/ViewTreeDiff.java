package dev.x2c.fixture.inflaterdiff;

import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RelativeLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Compares a view tree inflated by Android's LayoutInflater ("native") with the tree built by
 * X2C-generated code ("x2c"), attribute by attribute and by laid-out geometry.
 */
final class ViewTreeDiff {
    private final List<String> mismatches = new ArrayList<String>();
    private int views;
    private int checks;

    List<String> mismatches() {
        return mismatches;
    }

    int views() {
        return views;
    }

    int checks() {
        return checks;
    }

    void compare(String path, View expected, View actual) {
        views++;
        if (!check(path, "class", expected.getClass().getName(), actual.getClass().getName())) {
            return; // Attributes of different classes are not comparable.
        }
        compareView(path, expected, actual);
        compareLayoutParams(path, expected.getLayoutParams(), actual.getLayoutParams());
        if (expected instanceof TextView) compareText(path, (TextView) expected, (TextView) actual);
        if (expected instanceof ImageView) compareImage(path, (ImageView) expected, (ImageView) actual);
        if (expected instanceof CompoundButton) {
            check(path, "checked", ((CompoundButton) expected).isChecked(),
                    ((CompoundButton) actual).isChecked());
        }
        if (expected instanceof ProgressBar) {
            ProgressBar e = (ProgressBar) expected;
            ProgressBar a = (ProgressBar) actual;
            check(path, "indeterminate", e.isIndeterminate(), a.isIndeterminate());
            check(path, "max", e.getMax(), a.getMax());
            check(path, "progress", e.getProgress(), a.getProgress());
            check(path, "secondaryProgress", e.getSecondaryProgress(), a.getSecondaryProgress());
        }
        if (expected instanceof LinearLayout) {
            LinearLayout e = (LinearLayout) expected;
            LinearLayout a = (LinearLayout) actual;
            check(path, "orientation", e.getOrientation(), a.getOrientation());
            check(path, "weightSum", e.getWeightSum(), a.getWeightSum());
            check(path, "baselineAligned", e.isBaselineAligned(), a.isBaselineAligned());
            check(path, "showDividers", e.getShowDividers(), a.getShowDividers());
            if (Build.VERSION.SDK_INT >= 24) check(path, "gravity", e.getGravity(), a.getGravity());
        }
        if (expected instanceof ScrollView) {
            check(path, "fillViewport", ((ScrollView) expected).isFillViewport(),
                    ((ScrollView) actual).isFillViewport());
        }
        if (expected instanceof ViewGroup) {
            ViewGroup e = (ViewGroup) expected;
            ViewGroup a = (ViewGroup) actual;
            if (Build.VERSION.SDK_INT >= 21) {
                check(path, "clipToPadding", e.getClipToPadding(), a.getClipToPadding());
            }
            if (Build.VERSION.SDK_INT >= 18) {
                check(path, "clipChildren", e.getClipChildren(), a.getClipChildren());
            }
            if (check(path, "childCount", e.getChildCount(), a.getChildCount())) {
                for (int index = 0; index < e.getChildCount(); index++) {
                    View child = e.getChildAt(index);
                    compare(path + "/" + index + ":" + simpleName(child), child, a.getChildAt(index));
                }
            }
        }
    }

    private void compareView(String path, View e, View a) {
        check(path, "id", e.getId(), a.getId());
        check(path, "visibility", e.getVisibility(), a.getVisibility());
        check(path, "alpha", e.getAlpha(), a.getAlpha());
        check(path, "enabled", e.isEnabled(), a.isEnabled());
        check(path, "clickable", e.isClickable(), a.isClickable());
        check(path, "longClickable", e.isLongClickable(), a.isLongClickable());
        check(path, "focusable", e.isFocusable(), a.isFocusable());
        check(path, "focusableInTouchMode", e.isFocusableInTouchMode(), a.isFocusableInTouchMode());
        check(path, "selected", e.isSelected(), a.isSelected());
        check(path, "contentDescription", string(e.getContentDescription()),
                string(a.getContentDescription()));
        check(path, "tag", string(e.getTag()), string(a.getTag()));
        check(path, "padding", Arrays.asList(e.getPaddingLeft(), e.getPaddingTop(),
                e.getPaddingRight(), e.getPaddingBottom()), Arrays.asList(a.getPaddingLeft(),
                a.getPaddingTop(), a.getPaddingRight(), a.getPaddingBottom()));
        check(path, "rotation", e.getRotation(), a.getRotation());
        check(path, "scale", Arrays.asList(e.getScaleX(), e.getScaleY()),
                Arrays.asList(a.getScaleX(), a.getScaleY()));
        check(path, "translation", Arrays.asList(e.getTranslationX(), e.getTranslationY()),
                Arrays.asList(a.getTranslationX(), a.getTranslationY()));
        check(path, "scrollBars", Arrays.asList(e.isVerticalScrollBarEnabled(),
                e.isHorizontalScrollBarEnabled()), Arrays.asList(a.isVerticalScrollBarEnabled(),
                a.isHorizontalScrollBarEnabled()));
        check(path, "overScrollMode", e.getOverScrollMode(), a.getOverScrollMode());
        check(path, "background", drawable(e.getBackground()), drawable(a.getBackground()));
        if (Build.VERSION.SDK_INT >= 16) {
            check(path, "minSize", Arrays.asList(e.getMinimumWidth(), e.getMinimumHeight()),
                    Arrays.asList(a.getMinimumWidth(), a.getMinimumHeight()));
            check(path, "importantForAccessibility", e.getImportantForAccessibility(),
                    a.getImportantForAccessibility());
        }
        if (Build.VERSION.SDK_INT >= 17) {
            check(path, "layoutDirection", e.getLayoutDirection(), a.getLayoutDirection());
            check(path, "textDirection", e.getTextDirection(), a.getTextDirection());
            check(path, "textAlignment", e.getTextAlignment(), a.getTextAlignment());
            check(path, "relativePadding", Arrays.asList(e.getPaddingStart(), e.getPaddingEnd()),
                    Arrays.asList(a.getPaddingStart(), a.getPaddingEnd()));
        }
        if (Build.VERSION.SDK_INT >= 21) {
            check(path, "elevation", e.getElevation(), a.getElevation());
            check(path, "transitionName", e.getTransitionName(), a.getTransitionName());
            check(path, "backgroundTint", colors(e.getBackgroundTintList()),
                    colors(a.getBackgroundTintList()));
        }
        if (Build.VERSION.SDK_INT >= 23) {
            check(path, "foreground", drawable(e.getForeground()), drawable(a.getForeground()));
        }
        // End-to-end: identical attributes must produce identical measured layout.
        check(path, "bounds", Arrays.asList(e.getLeft(), e.getTop(), e.getWidth(), e.getHeight()),
                Arrays.asList(a.getLeft(), a.getTop(), a.getWidth(), a.getHeight()));
    }

    private void compareLayoutParams(
            String path, ViewGroup.LayoutParams e, ViewGroup.LayoutParams a) {
        if (e == null || a == null) {
            check(path, "layoutParams", e == null, a == null);
            return;
        }
        if (!check(path, "layoutParams.class", e.getClass().getName(), a.getClass().getName())) {
            return;
        }
        check(path, "layoutSize", Arrays.asList(e.width, e.height), Arrays.asList(a.width, a.height));
        if (e instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams em = (ViewGroup.MarginLayoutParams) e;
            ViewGroup.MarginLayoutParams am = (ViewGroup.MarginLayoutParams) a;
            check(path, "margins", Arrays.asList(em.leftMargin, em.topMargin, em.rightMargin,
                    em.bottomMargin), Arrays.asList(am.leftMargin, am.topMargin, am.rightMargin,
                    am.bottomMargin));
            if (Build.VERSION.SDK_INT >= 17) {
                check(path, "relativeMargins", Arrays.asList(em.getMarginStart(),
                        em.getMarginEnd()), Arrays.asList(am.getMarginStart(), am.getMarginEnd()));
            }
        }
        if (e instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams el = (LinearLayout.LayoutParams) e;
            LinearLayout.LayoutParams al = (LinearLayout.LayoutParams) a;
            check(path, "layout_weight", el.weight, al.weight);
            check(path, "layout_gravity", el.gravity, al.gravity);
        }
        if (e instanceof FrameLayout.LayoutParams) {
            check(path, "layout_gravity", ((FrameLayout.LayoutParams) e).gravity,
                    ((FrameLayout.LayoutParams) a).gravity);
        }
        if (e instanceof RelativeLayout.LayoutParams) {
            check(path, "relativeRules",
                    Arrays.toString(((RelativeLayout.LayoutParams) e).getRules()),
                    Arrays.toString(((RelativeLayout.LayoutParams) a).getRules()));
        }
        if (e instanceof GridLayout.LayoutParams) {
            GridLayout.LayoutParams eg = (GridLayout.LayoutParams) e;
            GridLayout.LayoutParams ag = (GridLayout.LayoutParams) a;
            check(path, "rowSpec", eg.rowSpec.equals(ag.rowSpec), true);
            check(path, "columnSpec", eg.columnSpec.equals(ag.columnSpec), true);
        }
    }

    private void compareText(String path, TextView e, TextView a) {
        check(path, "text", string(e.getText()), string(a.getText()));
        check(path, "hint", string(e.getHint()), string(a.getHint()));
        check(path, "textSize", e.getTextSize(), a.getTextSize());
        check(path, "textScaleX", e.getTextScaleX(), a.getTextScaleX());
        check(path, "textColor", e.getCurrentTextColor(), a.getCurrentTextColor());
        check(path, "hintTextColor", e.getCurrentHintTextColor(), a.getCurrentHintTextColor());
        check(path, "textColors", colors(e.getTextColors()), colors(a.getTextColors()));
        check(path, "gravity", e.getGravity(), a.getGravity());
        check(path, "inputType", e.getInputType(), a.getInputType());
        check(path, "imeOptions", e.getImeOptions(), a.getImeOptions());
        check(path, "ellipsize", string(e.getEllipsize()), string(a.getEllipsize()));
        check(path, "typefaceStyle", style(e.getTypeface()), style(a.getTypeface()));
        check(path, "paintFlags", e.getPaintFlags(), a.getPaintFlags());
        check(path, "compoundDrawablePadding", e.getCompoundDrawablePadding(),
                a.getCompoundDrawablePadding());
        check(path, "transformation", className(e.getTransformationMethod()),
                className(a.getTransformationMethod()));
        check(path, "lineCount", e.getLineCount(), a.getLineCount());
        if (Build.VERSION.SDK_INT >= 16) {
            check(path, "maxLines", e.getMaxLines(), a.getMaxLines());
            check(path, "minLines", e.getMinLines(), a.getMinLines());
            check(path, "lineSpacing", Arrays.asList(e.getLineSpacingExtra(),
                    e.getLineSpacingMultiplier()), Arrays.asList(a.getLineSpacingExtra(),
                    a.getLineSpacingMultiplier()));
            check(path, "maxWidthHeight", Arrays.asList(e.getMaxWidth(), e.getMaxHeight(),
                    e.getMinWidth(), e.getMinHeight()), Arrays.asList(a.getMaxWidth(),
                    a.getMaxHeight(), a.getMinWidth(), a.getMinHeight()));
            check(path, "includeFontPadding", e.getIncludeFontPadding(), a.getIncludeFontPadding());
        }
        if (Build.VERSION.SDK_INT >= 21) {
            check(path, "letterSpacing", e.getLetterSpacing(), a.getLetterSpacing());
        }
        if (Build.VERSION.SDK_INT >= 28) {
            check(path, "allCaps", e.isAllCaps(), a.isAllCaps());
        }
        Drawable[] ed = e.getCompoundDrawables();
        Drawable[] ad = a.getCompoundDrawables();
        for (int index = 0; index < ed.length; index++) {
            check(path, "compoundDrawable" + index, drawable(ed[index]), drawable(ad[index]));
        }
    }

    private void compareImage(String path, ImageView e, ImageView a) {
        check(path, "scaleType", string(e.getScaleType()), string(a.getScaleType()));
        check(path, "drawable", drawable(e.getDrawable()), drawable(a.getDrawable()));
        if (Build.VERSION.SDK_INT >= 16) {
            check(path, "adjustViewBounds", e.getAdjustViewBounds(), a.getAdjustViewBounds());
            check(path, "maxSize", Arrays.asList(e.getMaxWidth(), e.getMaxHeight()),
                    Arrays.asList(a.getMaxWidth(), a.getMaxHeight()));
            check(path, "imageAlpha", e.getImageAlpha(), a.getImageAlpha());
            check(path, "cropToPadding", e.getCropToPadding(), a.getCropToPadding());
        }
        if (Build.VERSION.SDK_INT >= 21) {
            check(path, "imageTint", colors(e.getImageTintList()), colors(a.getImageTintList()));
        }
    }

    private boolean check(String path, String attribute, Object expected, Object actual) {
        checks++;
        if (Objects.equals(expected, actual)) return true;
        mismatches.add(path + " " + attribute + ": native=" + expected + " x2c=" + actual);
        return false;
    }

    private static String drawable(Drawable drawable) {
        if (drawable == null) return "null";
        String bounds = drawable.getIntrinsicWidth() + "x" + drawable.getIntrinsicHeight();
        if (drawable instanceof ColorDrawable) {
            return "ColorDrawable#" + Integer.toHexString(((ColorDrawable) drawable).getColor());
        }
        return drawable.getClass().getSimpleName() + "(" + bounds + ")";
    }

    /** Content-based description; ColorStateList.toString() includes an identity hash before API 23. */
    private static String colors(android.content.res.ColorStateList list) {
        if (list == null) return "null";
        int[] probes = {android.R.attr.state_enabled, android.R.attr.state_pressed,
                android.R.attr.state_selected, android.R.attr.state_checked};
        StringBuilder text = new StringBuilder(Integer.toHexString(list.getDefaultColor()));
        text.append(list.isStateful() ? "/stateful" : "/plain");
        for (int state : probes) {
            text.append(',').append(Integer.toHexString(list.getColorForState(
                    new int[] {state}, list.getDefaultColor())));
        }
        return text.toString();
    }

    private static String style(Typeface typeface) {
        return typeface == null ? "default" : String.valueOf(typeface.getStyle());
    }

    private static String className(Object value) {
        return value == null ? "null" : value.getClass().getName();
    }

    private static String string(Object value) {
        return value == null ? "null" : value.toString();
    }

    static String simpleName(View view) {
        return view.getClass().getSimpleName();
    }
}
