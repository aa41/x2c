package dev.x2c.runtime;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.content.res.TypedArray;
import android.graphics.drawable.Drawable;
import java.util.Objects;

/**
 * Resolves {@code ?android:attr/...} references in generated layouts and drawables against the
 * theme of the inflating Context (for plugin Activities: the host style selected by themeKey).
 *
 * <p>Host-owned and parent-first, so plugin bytecode never touches {@code TypedArray} directly.
 * An attribute the theme does not define fails explicitly instead of falling back silently.</p>
 */
public final class X2cThemeAttributes {
    private X2cThemeAttributes() {}

    public static int color(Context context, int attr, String name) {
        TypedArray values = obtain(context, attr, name);
        try {
            ColorStateList colors = values.getColorStateList(0);
            if (colors == null) throw notColor(name);
            return colors.getDefaultColor();
        } finally {
            values.recycle();
        }
    }

    public static ColorStateList colorStateList(Context context, int attr, String name) {
        TypedArray values = obtain(context, attr, name);
        try {
            ColorStateList colors = values.getColorStateList(0);
            if (colors == null) throw notColor(name);
            return colors;
        } finally {
            values.recycle();
        }
    }

    public static Drawable drawable(Context context, int attr, String name) {
        TypedArray values = obtain(context, attr, name);
        try {
            Drawable drawable = values.getDrawable(0);
            if (drawable == null) {
                throw new Resources.NotFoundException(
                        "Theme attribute android:" + name + " is not a drawable");
            }
            return drawable;
        } finally {
            values.recycle();
        }
    }

    /** Dimension in pixels. */
    public static float dimension(Context context, int attr, String name) {
        TypedArray values = obtain(context, attr, name);
        try {
            return values.getDimension(0, 0f);
        } finally {
            values.recycle();
        }
    }

    public static String text(Context context, int attr, String name) {
        TypedArray values = obtain(context, attr, name);
        try {
            CharSequence text = values.getText(0);
            return text == null ? "" : text.toString();
        } finally {
            values.recycle();
        }
    }

    public static boolean bool(Context context, int attr, String name) {
        TypedArray values = obtain(context, attr, name);
        try {
            return values.getBoolean(0, false);
        } finally {
            values.recycle();
        }
    }

    public static int integer(Context context, int attr, String name) {
        TypedArray values = obtain(context, attr, name);
        try {
            return values.getInt(0, 0);
        } finally {
            values.recycle();
        }
    }

    private static TypedArray obtain(Context context, int attr, String name) {
        Objects.requireNonNull(context, "context");
        TypedArray values = context.obtainStyledAttributes(new int[] {attr});
        if (!values.hasValue(0)) {
            values.recycle();
            throw new Resources.NotFoundException("Theme attribute android:" + name
                    + " is not defined by the current theme of " + context.getClass().getName());
        }
        return values;
    }

    private static Resources.NotFoundException notColor(String name) {
        return new Resources.NotFoundException("Theme attribute android:" + name + " is not a color");
    }
}
