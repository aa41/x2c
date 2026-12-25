package dev.x2c.runtime;

import android.annotation.TargetApi;
import android.icu.text.PluralRules;
import android.os.Build;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Explicit plural quantity used by resource-free modules without an Android resource table. */
public enum X2cQuantity {
    ZERO,
    ONE,
    TWO,
    FEW,
    MANY,
    OTHER;

    /** Languages without a singular form; only consulted below API 24. */
    private static final Set<String> NO_PLURALS = new HashSet<String>(Arrays.asList(
            "zh", "ja", "ko", "vi", "th", "in", "id", "ms", "my", "lo", "km", "bo"));

    /**
     * The grammatical category {@code count} has in {@code locale}, as Android selects it for
     * {@code <plurals>}. Below API 24 the platform rules are not public; only {@link #ONE} and
     * {@link #OTHER} are distinguished there.
     */
    public static X2cQuantity forCount(Locale locale, int count) {
        Locale selected = locale == null ? Locale.getDefault() : locale;
        if (Build.VERSION.SDK_INT >= 24) return forCount24(selected, count);
        return count == 1 && !NO_PLURALS.contains(selected.getLanguage()) ? ONE : OTHER;
    }

    @TargetApi(24)
    private static X2cQuantity forCount24(Locale locale, int count) {
        String keyword = PluralRules.forLocale(locale).select(count);
        for (X2cQuantity quantity : values()) {
            if (quantity.name().equalsIgnoreCase(keyword)) return quantity;
        }
        return OTHER;
    }
}
