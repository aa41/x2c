package dev.x2c.runtime;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.view.ContextThemeWrapper;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves {@code ?android:attr/...} references in generated layouts and drawables against the
 * theme of the inflating Context (for plugin Activities: the host style selected by themeKey).
 *
 * <p>Host-owned and parent-first, so plugin bytecode never touches {@code TypedArray} directly.
 * Host themes and plugins ship independently, so an attribute the theme does not define, or defines
 * with another type, must not fail the inflation: it is reported once per process as
 * {@code THEME_ATTRIBUTE_MISSING} and taken from the platform's light theme, or a neutral value.</p>
 */
public final class X2cThemeAttributes {
    private interface Reader<T> {
        /** Null when the value has an unusable type. */
        T read(TypedArray values);
    }

    private static final Set<String> REPORTED =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private X2cThemeAttributes() {}

    public static int color(Context context, int attr, String name) {
        return colorStateList(context, attr, name).getDefaultColor();
    }

    public static ColorStateList colorStateList(Context context, int attr, String name) {
        return resolve(context, attr, name, new Reader<ColorStateList>() {
            @Override public ColorStateList read(TypedArray values) {
                return values.getColorStateList(0);
            }
        },
                ColorStateList.valueOf(Color.TRANSPARENT));
    }

    /** Null only when neither the current nor the platform theme provides a drawable. */
    public static Drawable drawable(Context context, int attr, String name) {
        return resolve(context, attr, name, new Reader<Drawable>() {
            @Override public Drawable read(TypedArray values) {
                return values.getDrawable(0);
            }
        }, null);
    }

    /** Dimension in pixels. */
    public static float dimension(Context context, int attr, String name) {
        return resolve(context, attr, name, new Reader<Float>() {
            @Override public Float read(TypedArray values) {
                return values.getDimension(0, 0f);
            }
        }, 0f);
    }

    public static String text(Context context, int attr, String name) {
        return resolve(context, attr, name, new Reader<String>() {
            @Override public String read(TypedArray values) {
                CharSequence text = values.getText(0);
                return text == null ? "" : text.toString();
            }
        }, "");
    }

    public static boolean bool(Context context, int attr, String name) {
        return resolve(context, attr, name, new Reader<Boolean>() {
            @Override public Boolean read(TypedArray values) {
                return values.getBoolean(0, false);
            }
        }, false);
    }

    public static int integer(Context context, int attr, String name) {
        return resolve(context, attr, name, new Reader<Integer>() {
            @Override public Integer read(TypedArray values) {
                return values.getInt(0, 0);
            }
        }, 0);
    }

    private static <T> T resolve(
            Context context, int attr, String name, Reader<T> reader, T neutral) {
        Objects.requireNonNull(context, "context");
        RuntimeException failure = null;
        try {
            T value = read(context, attr, reader);
            if (value != null) return value;
        } catch (RuntimeException wrongType) {
            failure = wrongType;
        }
        if (REPORTED.add(name)) {
            X2cMonitor.report(X2cEvent.builder("x2c.theme.attribute")
                    .failure(X2cEvent.ErrorCodes.THEME_ATTRIBUTE_MISSING, failure)
                    .attribute("attribute", "android:" + name)
                    .attribute("context", context.getClass().getName()));
        }
        try {
            T value = read(new ContextThemeWrapper(
                    context, android.R.style.Theme_Material_Light_NoActionBar), attr, reader);
            return value == null ? neutral : value;
        } catch (RuntimeException wrongType) {
            return neutral;
        }
    }

    private static <T> T read(Context context, int attr, Reader<T> reader) {
        TypedArray values = context.obtainStyledAttributes(new int[] {attr});
        try {
            return values.hasValue(0) ? reader.read(values) : null;
        } finally {
            values.recycle();
        }
    }
}
