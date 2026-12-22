package dev.x2c.runtime;

import android.widget.ImageView;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/** Pure-JVM tests for the static image request index using Android doubles. */
public final class X2cImagesTest {
    private static final String MODULE = "images.test";

    @BeforeClass public static void registerAssets() {
        X2cImages.register(asset("a"));
        X2cImages.register(asset("b"));
    }

    @AfterClass public static void unregisterAssets() {
        X2cImages.unregisterModule(MODULE);
    }

    @Test public void viewIsCollectableWhileItsRequestNeverCompletes() throws Exception {
        viewIsCollectableWhileItsRequestNeverCompletesScenario();
    }

    @Test public void cancelReachesARequestOnlyOwnedByTheView() throws Exception {
        cancelReachesARequestOnlyOwnedByTheViewScenario();
    }

    @Test public void terminalCallbackReleasesTheRequest() throws Exception {
        terminalCallbackReleasesTheRequestScenario();
    }

    @Test public void synchronousCompletionLeavesNothingPending() throws Exception {
        synchronousCompletionLeavesNothingPendingScenario();
    }

    @Test public void staleCompletionDoesNotReleaseTheNewerRequest() throws Exception {
        staleCompletionDoesNotReleaseTheNewerRequestScenario();
    }

    @Test public void failedLookupStillCancelsThePreviousRequest() throws Exception {
        failedLookupStillCancelsThePreviousRequestScenario();
    }

    @Test public void viewOwnsExactlyOneSlotAcrossLoads() throws Exception {
        viewOwnsExactlyOneSlotAcrossLoadsScenario();
    }

    /** The old WeakHashMap<ImageView, ImageRequest> could never clear: value → request → key. */
    private static void viewIsCollectableWhileItsRequestNeverCompletesScenario() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        X2cImages.setLoader(new ImageLoader() {
            @Override public ImageRequest load(ImageView target, ImageAsset asset) {
                loads.incrementAndGet();
                // Like real loaders, the request references its target view.
                RecordingRequest request = new RecordingRequest();
                request.target = target;
                return request;
            }
        });
        WeakReference<ImageView> collected = loadIntoUnreachableView();
        for (int attempt = 0; attempt < 50 && collected.get() != null; attempt++) {
            System.gc();
            byte[][] pressure = new byte[16][];
            for (int index = 0; index < pressure.length; index++) pressure[index] = new byte[1 << 20];
            Thread.sleep(10);
        }
        check(collected.get() == null, "ImageView leaked through the static request index");
        check(loads.get() == 1, "loader was not called");
    }

    private static WeakReference<ImageView> loadIntoUnreachableView() {
        ImageView view = new ImageView();
        X2cImages.load(view, MODULE, "a");
        return new WeakReference<ImageView>(view);
    }

    /** Hosts often return a fresh lambda; it must stay cancellable while the view is alive. */
    private static void cancelReachesARequestOnlyOwnedByTheViewScenario() throws Exception {
        final AtomicInteger cancelled = new AtomicInteger();
        X2cImages.setLoader(new ImageLoader() {
            @Override public ImageRequest load(ImageView target, ImageAsset asset) {
                return new ImageRequest() {
                    @Override public void cancel() {
                        cancelled.incrementAndGet();
                    }
                };
            }
        });
        ImageView view = new ImageView();
        X2cImages.load(view, MODULE, "a");
        for (int attempt = 0; attempt < 5; attempt++) System.gc();
        check(X2cImages.hasPendingRequest(view), "request owned by the view was collected");
        X2cImages.cancel(view);
        check(cancelled.get() == 1, "request was not cancelled");
        check(!X2cImages.hasPendingRequest(view), "cancelled request is still pending");
    }

    private static void terminalCallbackReleasesTheRequestScenario() {
        RecordingLoader loader = install();
        ImageView view = new ImageView();
        X2cImages.load(view, MODULE, "a");
        check(X2cImages.hasPendingRequest(view), "request is not pending");
        loader.listeners.get(0).onSuccess(asset("a"));
        check(!X2cImages.hasPendingRequest(view), "completed request is still pending");
        X2cImages.cancel(view);
        check(loader.requests.get(0).cancelled == 0, "completed request was cancelled");

        X2cImages.load(view, MODULE, "b");
        loader.listeners.get(1).onFailure(asset("b"), new RuntimeException("expected"));
        check(!X2cImages.hasPendingRequest(view), "failed request is still pending");
    }

    private static void synchronousCompletionLeavesNothingPendingScenario() {
        X2cImages.setLoader(new ImageLoader() {
            @Override public ImageRequest load(ImageView target, ImageAsset asset) {
                throw new AssertionError("callback-aware overload expected");
            }

            @Override public ImageRequest load(
                    ImageView target, ImageAsset asset, ImageLoadListener listener) {
                listener.onSuccess(asset);
                return new RecordingRequest();
            }
        });
        ImageView view = new ImageView();
        X2cImages.load(view, MODULE, "a");
        check(!X2cImages.hasPendingRequest(view), "synchronously completed request is pending");
    }

    private static void staleCompletionDoesNotReleaseTheNewerRequestScenario() {
        RecordingLoader loader = install();
        ImageView view = new ImageView();
        X2cImages.load(view, MODULE, "a");
        X2cImages.load(view, MODULE, "b");
        check(loader.requests.get(0).cancelled == 1, "previous request was not cancelled");
        loader.listeners.get(0).onCancelled(asset("a"));
        check(X2cImages.hasPendingRequest(view), "stale callback released the newer request");
        X2cImages.cancel(view);
        check(loader.requests.get(1).cancelled == 1, "newer request was not cancelled");
    }

    private static void failedLookupStillCancelsThePreviousRequestScenario() {
        RecordingLoader loader = install();
        ImageView view = new ImageView();
        X2cImages.load(view, MODULE, "a");
        final AtomicInteger failures = new AtomicInteger();
        X2cImages.load(view, MODULE, "missing", new ImageLoadAdapter() {
            @Override public void onFailure(ImageAsset asset, Throwable error) {
                check("missing".equals(asset.name), "failure must name the requested image");
                failures.incrementAndGet();
            }
        });
        check(failures.get() == 1, "an unknown image must end in onFailure, not in a crash");
        try {
            X2cImages.get(MODULE, "missing");
            throw new AssertionError("metadata of an unknown image must not be invented");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        check(loader.requests.get(0).cancelled == 1, "previous request survived a failed load");
    }

    private static void viewOwnsExactlyOneSlotAcrossLoadsScenario() {
        install();
        ImageView view = new ImageView();
        for (int index = 0; index < 5; index++) X2cImages.load(view, MODULE, "a");
        check(view.attachListenerCount() == 1, "slot registered more than once");
    }

    private static RecordingLoader install() {
        RecordingLoader loader = new RecordingLoader();
        X2cImages.setLoader(loader);
        return loader;
    }

    private static ImageAsset asset(String name) {
        return new ImageAsset(MODULE, name, "https://cdn.invalid/" + name, "00", "image/png", 1L);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class RecordingLoader implements ImageLoader {
        final List<RecordingRequest> requests = new ArrayList<RecordingRequest>();
        final List<ImageLoadListener> listeners = new ArrayList<ImageLoadListener>();

        @Override public ImageRequest load(ImageView target, ImageAsset asset) {
            throw new AssertionError("callback-aware overload expected");
        }

        @Override public ImageRequest load(
                ImageView target, ImageAsset asset, ImageLoadListener listener) {
            RecordingRequest request = new RecordingRequest();
            request.target = target;
            requests.add(request);
            listeners.add(listener);
            listener.onStart(asset);
            return request;
        }
    }

    private static final class RecordingRequest implements ImageRequest {
        ImageView target;
        int cancelled;

        @Override public void cancel() {
            cancelled++;
        }
    }
}
