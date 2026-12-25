package dev.x2c.runtime;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;

/** Stable business-facing handle for one generated module; it exposes no generated Java types. */
public final class X2cResources {
    private final String moduleName;
    private final X2cResourceProvider provider;
    private final boolean systemResources;
    /** Why the requested module could not be resolved, or null for a usable handle. */
    private final Throwable failure;

    X2cResources(String moduleName, X2cResourceProvider provider) {
        this(moduleName, provider, false, null);
    }

    private X2cResources(
            String moduleName, X2cResourceProvider provider, boolean systemResources,
            Throwable failure) {
        this.moduleName = moduleName;
        this.provider = provider;
        this.systemResources = systemResources;
        this.failure = failure;
    }

    /** {@code provider} is null when there is not even a Context to resolve host resources. */
    static X2cResources unavailable(X2cResourceProvider provider, Throwable failure) {
        return new X2cResources("unavailable", provider, true, failure);
    }

    /**
     * False when the requested module could not be resolved (already reported). The handle can still
     * resolve names the host defines; any other name throws like a missing resource.
     */
    public boolean isAvailable() {
        return failure == null;
    }

    /** The reason for {@link #isAvailable()} being false, otherwise null. */
    public Throwable getFailure() {
        return failure;
    }

    /**
     * Throws for a name that does not exist or a value that cannot be read; see {@link X2cSafety}.
     * Returns only for integration misuse, which must not crash: a null name, or a handle obtained
     * before X2C was bound to any Context. The caller then answers with an empty value.
     */
    private void missing(String type, String name, RuntimeException problem) {
        if (provider == null) return; // Reported when the handle was created.
        if (type == null || name == null) {
            X2cSafety.misuse("X2cResources", "type or name is null: @" + type + '/' + name);
            return;
        }
        if (failure != null && problem != failure) problem.addSuppressed(failure);
        // A name that exists but cannot be formatted or converted is not a missing resource.
        if (hasResource(name, type)) throw problem;
        throw X2cSafety.missingResource(moduleName, type, name, problem);
    }

    static X2cResources system(String moduleName, X2cResourceProvider provider) {
        return new X2cResources(moduleName, provider, true, null);
    }

    public String getModuleName() {
        return moduleName;
    }

    public boolean isSystemResources() {
        return systemResources;
    }

    public int identifier(String type, String name) {
        try {
            return provider.getIdentifier(type, name);
        } catch (RuntimeException problem) {
            missing(type, name, problem);
            return 0;
        }
    }

    public int getIdentifier(String name, String type) {
        return identifier(type, name);
    }

    public int findIdentifier(String name, String type) {
        return provider == null || type == null || name == null
                ? 0 : provider.findIdentifier(type, name);
    }

    public boolean hasResource(String name, String type) {
        return provider != null && type != null && name != null
                && provider.hasResource(type, name);
    }

    public int id(String name) {
        return identifier("id", name);
    }

    public int layout(String name) {
        return identifier("layout", name);
    }

    public String string(String name, Object... arguments) {
        return getString(name, arguments);
    }

    public CharSequence getText(String name) {
        try {
            return provider.getText(name);
        } catch (RuntimeException problem) {
            missing("string", name, problem);
            return "";
        }
    }

    public String getString(String name, Object... arguments) {
        try {
            return provider.getString(name, arguments);
        } catch (RuntimeException problem) {
            missing("string", name, problem);
            return "";
        }
    }

    public int color(String name) {
        return getColor(name);
    }

    public int getColor(String name) {
        try {
            return provider.getColor(name);
        } catch (RuntimeException problem) {
            missing("color", name, problem);
            return Color.TRANSPARENT;
        }
    }

    public ColorStateList colorStateList(String name) {
        return getColorStateList(name);
    }

    public ColorStateList getColorStateList(String name) {
        try {
            return provider.getColorStateList(name);
        } catch (RuntimeException problem) {
            missing("color", name, problem);
            return ColorStateList.valueOf(Color.TRANSPARENT);
        }
    }

    public boolean bool(String name) {
        return getBoolean(name);
    }

    public boolean getBoolean(String name) {
        try {
            return provider.getBoolean(name);
        } catch (RuntimeException problem) {
            missing("bool", name, problem);
            return false;
        }
    }

    public int integer(String name) {
        return getInteger(name);
    }

    public int getInteger(String name) {
        try {
            return provider.getInteger(name);
        } catch (RuntimeException problem) {
            missing("integer", name, problem);
            return 0;
        }
    }

    public float dimension(Context context, String name) {
        return getDimension(context, name);
    }

    public float getDimension(Context context, String name) {
        try {
            return provider.getDimension(context, name);
        } catch (RuntimeException problem) {
            missing("dimen", name, problem);
            return 0f;
        }
    }

    public int getDimensionPixelOffset(Context context, String name) {
        return (int) getDimension(context, name);
    }

    public int getDimensionPixelSize(Context context, String name) {
        float value = getDimension(context, name);
        int rounded = (int) (value + 0.5f);
        if (rounded != 0) return rounded;
        if (value == 0f) return 0;
        return value > 0f ? 1 : -1;
    }

    public float fraction(String name, float base, float parentBase) {
        return getFraction(name, base, parentBase);
    }

    public float getFraction(String name, float base, float parentBase) {
        try {
            return provider.getFraction(name, base, parentBase);
        } catch (RuntimeException problem) {
            missing("fraction", name, problem);
            return 0f;
        }
    }

    public String[] stringArray(String name) {
        return getStringArray(name);
    }

    public CharSequence[] getTextArray(String name) {
        try {
            return provider.getTextArray(name);
        } catch (RuntimeException problem) {
            missing("array", name, problem);
            return new CharSequence[0];
        }
    }

    public String[] getStringArray(String name) {
        try {
            return provider.getStringArray(name);
        } catch (RuntimeException problem) {
            missing("array", name, problem);
            return new String[0];
        }
    }

    public int[] integerArray(String name) {
        return getIntArray(name);
    }

    public int[] getIntArray(String name) {
        try {
            return provider.getIntArray(name);
        } catch (RuntimeException problem) {
            missing("array", name, problem);
            return new int[0];
        }
    }

    public Object[] array(Context context, String name) {
        return getArray(context, name);
    }

    public Object[] getArray(Context context, String name) {
        try {
            return provider.getArray(context, name);
        } catch (RuntimeException problem) {
            missing("array", name, problem);
            return new Object[0];
        }
    }

    public String plural(String name, X2cQuantity quantity, Object... arguments) {
        return getQuantityString(name, quantity, arguments);
    }

    public CharSequence getQuantityText(String name, X2cQuantity quantity) {
        try {
            return provider.getQuantityText(name, quantity);
        } catch (RuntimeException problem) {
            missing("plurals", name, problem);
            return "";
        }
    }

    public String getQuantityString(
            String name, X2cQuantity quantity, Object... arguments) {
        try {
            return provider.getQuantityString(name, quantity, arguments);
        } catch (RuntimeException problem) {
            missing("plurals", name, problem);
            return "";
        }
    }

    /** {@link #getQuantityString(String, int, Object...)}. */
    public String plural(String name, int count, Object... arguments) {
        return getQuantityString(name, count, arguments);
    }

    /** Like {@code Resources.getQuantityText}: {@code count} selects the plural form. */
    public CharSequence getQuantityText(String name, int count) {
        if (!(provider instanceof SystemX2cResourceProvider)) {
            return getQuantityText(name, X2cQuantity.forCount(null, count));
        }
        try {
            return ((SystemX2cResourceProvider) provider).getQuantityText(name, count);
        } catch (RuntimeException problem) {
            missing("plurals", name, problem);
            return "";
        }
    }

    /**
     * Like {@code Resources.getQuantityString}: {@code count} selects the plural form for the current
     * locale and is not a format argument itself, so {@code "%d items"} needs
     * {@code getQuantityString("items", count, count)}.
     */
    public String getQuantityString(String name, int count, Object... arguments) {
        if (!(provider instanceof SystemX2cResourceProvider)) {
            return getQuantityString(name, X2cQuantity.forCount(null, count), arguments);
        }
        try {
            return ((SystemX2cResourceProvider) provider).getQuantityString(name, count, arguments);
        } catch (RuntimeException problem) {
            missing("plurals", name, problem);
            return "";
        }
    }

    public Drawable drawable(Context context, String name) {
        return getDrawable(context, name);
    }

    public Drawable getDrawable(Context context, String name) {
        try {
            return provider.getDrawable(context, name);
        } catch (RuntimeException problem) {
            missing("drawable", name, problem);
            return new ColorDrawable(Color.TRANSPARENT);
        }
    }

    public ImageAsset image(String name) {
        if (systemResources) {
            try {
                return ((SystemX2cResourceProvider) provider).image(moduleName, name);
            } catch (RuntimeException problem) {
                missing("drawable", name, problem);
                return X2cImages.unknown(moduleName, name);
            }
        }
        return X2cImages.get(moduleName, name);
    }

    public void loadImage(ImageView target, String name) {
        loadImage(target, name, ImageLoadAdapter.NONE);
    }

    public void loadImage(ImageView target, String name, ImageLoadListener listener) {
        if (systemResources) {
            if (target == null) {
                X2cSafety.misuse("X2cResources.loadImage", "target is null");
                return;
            }
            if (listener == null) listener = ImageLoadAdapter.NONE;
            X2cImages.cancel(target);
            ImageAsset asset;
            try {
                asset = image(name);
            } catch (RuntimeException unknown) {
                // Reported by image(); the outcome matches X2cImages.load in generated modules.
                listener.onFailure(X2cImages.unknown(moduleName, name), unknown);
                return;
            }
            listener.onStart(asset);
            Drawable drawable;
            try {
                drawable = provider.getDrawable(target.getContext(), name);
            } catch (RuntimeException error) {
                X2cMonitor.report(X2cEvent.builder("x2c.image.load")
                        .failure(X2cEvent.ErrorCodes.IMAGE_LOAD_FAILED, error)
                        .attribute("module", asset.moduleName)
                        .attribute("name", asset.name));
                listener.onFailure(asset, error);
                return;
            }
            target.setImageDrawable(drawable);
            listener.onSuccess(asset);
            return;
        }
        X2cImages.load(target, moduleName, name, listener);
    }

    public void setContentView(Activity activity, String layoutName) {
        if (systemResources) {
            X2C.setSystemContentView(activity, layoutName);
        } else {
            X2C.setContentView(activity, moduleName, layoutName);
        }
    }

    public View getView(Context context, String layoutName) {
        return systemResources
                ? X2C.getSystemView(context, layoutName)
                : X2C.getView(context, moduleName, layoutName);
    }

    public View inflate(Context context, String layoutName, ViewGroup parent) {
        return inflate(context, layoutName, parent, parent != null);
    }

    public View inflate(
            Context context,
            String layoutName,
            ViewGroup parent,
            boolean attachToRoot) {
        return systemResources
                ? X2C.inflateSystem(context, layoutName, parent, attachToRoot)
                : X2C.inflate(context, moduleName, layoutName, parent, attachToRoot);
    }

    /**
     * The View with this ID, checked against {@code type}. A View that does not exist is reported and
     * throws; use {@code root.findViewById(id(name))} for an optional View. Null is only returned for
     * integration misuse: a null argument, or a handle obtained before X2C was bound.
     */
    public <T extends View> T requireView(View root, String idName, Class<T> type) {
        if (root == null || idName == null || type == null) {
            X2cSafety.misuse("X2cResources.requireView",
                    "root, idName or type is null for id/" + idName);
            return null;
        }
        if (provider == null) return null;
        int id = id(idName);
        View found = root.findViewById(id);
        if (type.isInstance(found)) return type.cast(found);
        throw X2cSafety.missingResource(moduleName, "id", idName,
                new IllegalStateException(String.format(
                        "Missing X2C view @%s:id/%s (0x%08X), expected %s but found %s",
                        moduleName, idName, id, type.getName(),
                        found == null ? "none" : found.getClass().getName())));
    }
}
