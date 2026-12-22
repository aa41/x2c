package dev.x2c.runtime;

import android.view.View;
import android.widget.ImageView;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

/** Host-owned image registry; generated modules only register immutable CDN metadata. */
public final class X2cImages {
    private static final Object LOCK = new Object();
    private static final Map<String, ImageAsset> ASSETS = new HashMap<String, ImageAsset>();
    /**
     * Index from a view to its request slot. Both key and value are weak: the slot is strongly
     * owned by the view itself (as an attach-state listener), so an in-flight or finished request
     * that references its ImageView can never keep the view, and its Activity, reachable from
     * this static map. A WeakHashMap whose value references the key would never clear.
     */
    private static final Map<ImageView, WeakReference<RequestSlot>> SLOTS =
            Collections.synchronizedMap(new WeakHashMap<ImageView, WeakReference<RequestSlot>>());
    private static volatile ImageLoader loader;

    private X2cImages() {}

    public static void setLoader(ImageLoader value) {
        if (value == null) {
            X2cSafety.misuse("X2cImages.setLoader", "loader is null; the previous one is kept");
            return;
        }
        loader = value;
    }

    public static void register(ImageAsset asset) {
        Objects.requireNonNull(asset, "asset");
        synchronized (LOCK) {
            ASSETS.put(key(asset.moduleName, asset.name), asset);
        }
    }

    /** Metadata of a registered image; an unknown name throws, see {@link X2cSafety}. */
    public static ImageAsset get(String moduleName, String name) {
        if (moduleName == null || name == null) {
            X2cSafety.misuse("X2cImages.get", "moduleName or name is null");
            return unknown(moduleName, name);
        }
        try {
            return find(moduleName, name);
        } catch (RuntimeException unknown) {
            throw X2cSafety.missingResource(moduleName, "drawable", name, unknown);
        }
    }

    /** Only identifies the requested image in a failure callback or on an unbound handle. */
    static ImageAsset unknown(String moduleName, String name) {
        return new ImageAsset(String.valueOf(moduleName), String.valueOf(name), "", "", "", 0L);
    }

    private static ImageAsset find(String moduleName, String name) {
        ImageAsset asset;
        synchronized (LOCK) {
            asset = ASSETS.get(key(moduleName, name));
        }
        if (asset == null) {
            throw new IllegalArgumentException(
                    "Unknown X2C image @" + moduleName + ":drawable/" + name
                            + ". Initialize its generated module first.");
        }
        return asset;
    }

    public static void load(ImageView target, String moduleName, String name) {
        load(target, moduleName, name, ImageLoadAdapter.NONE);
    }

    public static void load(
            ImageView target,
            String moduleName,
            String name,
            ImageLoadListener listener) {
        if (target == null) {
            X2cSafety.misuse("X2cImages.load", "target is null");
            return;
        }
        if (listener == null) listener = ImageLoadAdapter.NONE;
        // Cancel first: even if this lookup fails, a previous request must not complete into a
        // recycled view afterwards.
        cancel(target);
        ImageAsset asset;
        try {
            asset = find(moduleName, name);
        } catch (RuntimeException unknown) {
            X2cSafety.missingResource(moduleName, "drawable", name, unknown);
            listener.onFailure(unknown(moduleName, name), unknown);
            return;
        }
        RequestSlot slot = slot(target);
        TrackedListener tracked = new TrackedListener(slot, listener);
        ImageLoader current = loader;
        if (current == null) {
            // Generated layouts call this during inflation: a missing host loader degrades to a
            // reported image failure instead of failing the whole page.
            tracked.onFailure(asset, new IllegalStateException(
                    "Install host X2cImages.setLoader(...) before loading CDN images"));
            return;
        }
        ImageRequest request;
        try {
            request = current.load(target, asset, tracked);
        } catch (RuntimeException | LinkageError loaderFailure) {
            if (!tracked.isFinished()) tracked.onFailure(asset, loaderFailure);
            return;
        }
        if (request != null) {
            slot.attach(tracked, request);
        }
    }

    public static void cancel(ImageView target) {
        if (target == null) return;
        RequestSlot slot = existingSlot(target);
        ImageRequest request = slot == null ? null : slot.take();
        if (request != null) {
            try {
                request.cancel();
            } catch (RuntimeException | LinkageError cancelFailure) {
                // The slot is already released; a late callback of the old request is ignored.
                X2cMonitor.report(X2cEvent.builder("x2c.image.load")
                        .failure(X2cEvent.ErrorCodes.IMAGE_LOAD_FAILED, cancelFailure)
                        .attribute("step", "cancel"));
            }
        }
    }

    /** True while the latest request for {@code target} has not completed or been cancelled. */
    static boolean hasPendingRequest(ImageView target) {
        RequestSlot slot = existingSlot(target);
        return slot != null && slot.isPending();
    }

    private static RequestSlot existingSlot(ImageView target) {
        WeakReference<RequestSlot> reference = SLOTS.get(target);
        return reference == null ? null : reference.get();
    }

    private static RequestSlot slot(ImageView target) {
        synchronized (SLOTS) {
            RequestSlot slot = existingSlot(target);
            if (slot == null) {
                slot = new RequestSlot();
                // The view's listener list is the slot's only strong owner.
                target.addOnAttachStateChangeListener(slot);
                SLOTS.put(target, new WeakReference<RequestSlot>(slot));
            }
            return slot;
        }
    }

    static void unregisterModule(String moduleName) {
        synchronized (LOCK) {
            Iterator<Map.Entry<String, ImageAsset>> iterator = ASSETS.entrySet().iterator();
            while (iterator.hasNext()) {
                if (iterator.next().getValue().moduleName.equals(moduleName)) {
                    iterator.remove();
                }
            }
        }
    }

    /** Latest cancellable request of one view; owned by that view, never by static state. */
    private static final class RequestSlot implements View.OnAttachStateChangeListener {
        private ImageRequest request;
        private TrackedListener owner;

        synchronized void attach(TrackedListener listener, ImageRequest value) {
            // A loader may complete synchronously inside load(); nothing is pending then.
            if (listener.isFinished()) return;
            owner = listener;
            request = value;
        }

        synchronized ImageRequest take() {
            ImageRequest current = request;
            request = null;
            owner = null;
            return current;
        }

        synchronized void finish(TrackedListener listener) {
            if (owner == listener) {
                request = null;
                owner = null;
            }
        }

        synchronized boolean isPending() {
            return request != null;
        }

        @Override public void onViewAttachedToWindow(View view) {}

        // Detach is not a cancellation signal: ViewPager/Fragment views detach and reattach
        // without rebinding, and must still receive their image.
        @Override public void onViewDetachedFromWindow(View view) {}
    }

    /** Releases the slot when the host loader reports a terminal callback. */
    private static final class TrackedListener implements ImageLoadListener {
        private final RequestSlot slot;
        private final ImageLoadListener delegate;
        private volatile boolean finished;

        TrackedListener(RequestSlot slot, ImageLoadListener delegate) {
            this.slot = slot;
            this.delegate = delegate;
        }

        boolean isFinished() {
            return finished;
        }

        @Override public void onStart(ImageAsset asset) {
            delegate.onStart(asset);
        }

        @Override public void onSuccess(ImageAsset asset) {
            finish();
            delegate.onSuccess(asset);
        }

        @Override public void onFailure(ImageAsset asset, Throwable error) {
            finish();
            X2cMonitor.report(X2cEvent.builder("x2c.image.load")
                    .failure(X2cEvent.ErrorCodes.IMAGE_LOAD_FAILED, error)
                    .attribute("module", asset == null ? "" : asset.moduleName)
                    .attribute("name", asset == null ? "" : asset.name)
                    .attribute("url", asset == null ? "" : asset.url));
            delegate.onFailure(asset, error);
        }

        @Override public void onCancelled(ImageAsset asset) {
            finish();
            delegate.onCancelled(asset);
        }

        private void finish() {
            finished = true;
            slot.finish(this);
        }
    }

    private static String key(String moduleName, String name) {
        return Objects.requireNonNull(moduleName, "moduleName") + '\u0000'
                + Objects.requireNonNull(name, "name");
    }
}
