package dev.x2c.plugin.runtime;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import dev.x2c.plugin.api.PluginRoutes;
import dev.x2c.plugin.loader.PluginException;
import dev.x2c.runtime.X2cEvent;
import dev.x2c.runtime.X2cEvent.ErrorCodes;
import dev.x2c.runtime.X2cMonitor;
import dev.x2c.runtime.X2cSafety;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Opens plugin and host pages by route instead of class name.
 *
 * <pre>
 * X2cRouter.open(context, "x2c://com.example.checkout/detail?orderId=42");
 * X2cRouter.open(context, "x2c://com.example.checkout");          // the plugin's entry page
 * X2cRouter.open(context, "x2c://host/settings");                 // a host-registered page
 * X2cRouter.open(context, "x2c://com.example.checkout/detail", X2cRouter.Options.builder()
 *         .waitForReadyMs(3000).callback(callback).build());
 * </pre>
 *
 * <p>Plugin routes come from {@code @X2cPluginActivity(route = ..., entry = ...)}; host routes from
 * {@link #registerHostRoute}. Opening a plugin route checks the server configuration, loads the
 * plugin through {@link X2cPluginManager} when needed, resolves the route, copies query parameters
 * (as Strings, overridden by explicit extras) into the Intent and starts the page. Every outcome is
 * delivered to the callback on the main thread and reported as {@code x2c.router.open}. Plugin
 * code can use the router too, for example to open host pages without naming host classes.</p>
 */
public final class X2cRouter {
    /** Result of one {@link #open} call, delivered on the main thread. */
    public interface Callback {
        void onOpened(Request request);

        /** {@code errorCode} is a {@link X2cEvent.ErrorCodes} value. */
        void onFailed(Request request, String errorCode, Throwable error);
    }

    /**
     * Runs before a route is resolved, in registration order. Return {@code true} to consume the
     * request (for example to show a login page or an H5 fallback); the router then stops and
     * reports {@code ROUTE_INTERCEPTED}. Interceptors may add extras to the request.
     */
    public interface Interceptor {
        boolean intercept(Context context, Request request);
    }

    /** A parsed request; {@link #pluginId} is null for host routes. */
    public static final class Request {
        public final String uri;
        public final String pluginId;
        /** Normalized path; "" selects the plugin's entry page. */
        public final String path;
        /** Query parameters followed by explicit extras; interceptors may add values. */
        public final Bundle extras;

        Request(String uri, String pluginId, String path, Bundle extras) {
            this.uri = uri;
            this.pluginId = pluginId;
            this.path = path;
            this.extras = extras;
        }

        public boolean isHost() {
            return pluginId == null;
        }

        @Override public String toString() {
            return uri;
        }
    }

    /** Optional launch settings. */
    public static final class Options {
        final Bundle extras;
        final long waitForReadyMs;
        final int requestCode;
        final int flags;
        final Bundle activityOptions;
        final Callback callback;

        private Options(Builder builder) {
            extras = builder.extras;
            waitForReadyMs = builder.waitForReadyMs;
            requestCode = builder.requestCode;
            flags = builder.flags;
            activityOptions = builder.activityOptions;
            callback = builder.callback;
        }

        public static Builder builder() {
            return new Builder();
        }

        public static final class Builder {
            private Bundle extras;
            private long waitForReadyMs;
            private int requestCode = -1;
            private int flags;
            private Bundle activityOptions;
            private Callback callback;

            /** Extras added after the URI query parameters (they win on equal keys). */
            public Builder extras(Bundle value) {
                extras = value;
                return this;
            }

            /**
             * Wait up to this long for the server configuration when the plugin is not loadable
             * yet. 0 (default) fails immediately with {@code NOT_CONFIGURED}.
             */
            public Builder waitForReadyMs(long value) {
                waitForReadyMs = Math.max(0L, value);
                return this;
            }

            /** Starts for a result; the Context passed to {@code open} must be an Activity. */
            public Builder forResult(int value) {
                if (value < 0) {
                    X2cSafety.misuse("X2cRouter.Options.forResult",
                            "requestCode < 0; the page is opened without a result");
                }
                requestCode = value;
                return this;
            }

            /** Intent flags such as {@code Intent.FLAG_ACTIVITY_CLEAR_TOP}. */
            public Builder flags(int value) {
                flags = value;
                return this;
            }

            /** {@code ActivityOptions} bundle for transitions. */
            public Builder activityOptions(Bundle value) {
                activityOptions = value;
                return this;
            }

            public Builder callback(Callback value) {
                callback = value;
                return this;
            }

            public Options build() {
                return new Options(this);
            }
        }
    }

    private static final Options DEFAULT_OPTIONS = Options.builder().build();
    private static final Map<String, Class<? extends Activity>> HOST_ROUTES =
            new LinkedHashMap<String, Class<? extends Activity>>();
    private static final List<Interceptor> INTERCEPTORS = new CopyOnWriteArrayList<Interceptor>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private X2cRouter() {}

    /**
     * Registers a host page reachable as {@code x2c://host<path>}. An invalid path, or one that
     * already belongs to another Activity, is reported and ignored.
     */
    public static void registerHostRoute(String path, Class<? extends Activity> activity) {
        String normalized;
        try {
            normalized = PluginRoutes.normalizePath(path);
        } catch (IllegalArgumentException invalid) {
            X2cSafety.misuse("X2cRouter.registerHostRoute", invalid);
            return;
        }
        if (activity == null || normalized.isEmpty()) {
            X2cSafety.misuse("X2cRouter.registerHostRoute",
                    "Host routes need an Activity and a path such as /settings: " + path);
            return;
        }
        Class<? extends Activity> previous;
        synchronized (HOST_ROUTES) {
            previous = HOST_ROUTES.get(normalized);
            if (previous == null) HOST_ROUTES.put(normalized, activity);
        }
        if (previous != null && previous != activity) {
            X2cSafety.misuse("X2cRouter.registerHostRoute", "Host route " + normalized
                    + " stays registered to " + previous.getName() + "; ignored "
                    + activity.getName());
        }
    }

    public static void addInterceptor(Interceptor interceptor) {
        if (interceptor == null) {
            X2cSafety.misuse("X2cRouter.addInterceptor", "interceptor is null");
            return;
        }
        INTERCEPTORS.add(interceptor);
    }

    public static void removeInterceptor(Interceptor interceptor) {
        INTERCEPTORS.remove(interceptor);
    }

    public static void open(Context context, String uri) {
        open(context, uri, DEFAULT_OPTIONS);
    }

    public static void open(Context context, String uri, Bundle extras, Callback callback) {
        open(context, uri, Options.builder().extras(extras).callback(callback).build());
    }

    /** Opens {@code path} ("" or "/" for the entry page) of {@code pluginId}. */
    public static void open(
            Context context, String pluginId, String path, Bundle extras, Callback callback) {
        String normalized = path == null ? "" : path.trim();
        open(context, PluginRoutes.SCHEME + "://" + pluginId
                        + (normalized.isEmpty() || normalized.startsWith("/") ? "" : "/")
                        + normalized,
                Options.builder().extras(extras).callback(callback).build());
    }

    /** Any thread; work and callbacks run on the main thread. */
    public static void open(final Context context, final String uri, final Options options) {
        final Options settings = options == null ? DEFAULT_OPTIONS : options;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            openOnMain(context, uri, settings);
        } else {
            MAIN.post(new Runnable() {
                @Override public void run() {
                    openOnMain(context, uri, settings);
                }
            });
        }
    }

    private static void openOnMain(Context context, String uri, Options options) {
        long started = SystemClock.elapsedRealtime();
        PluginRoutes.Target target;
        try {
            target = PluginRoutes.parse(uri);
        } catch (RuntimeException error) {
            fail(new Request(uri, null, "", new Bundle()), options, started,
                    ErrorCodes.ROUTE_INVALID, error);
            return;
        }
        if (context == null) {
            fail(new Request(uri, target.isHost() ? null : target.target, target.path,
                            new Bundle()), options, started, ErrorCodes.ROUTE_LAUNCH_FAILED,
                    new NullPointerException("context"));
            return;
        }
        Bundle extras = new Bundle();
        for (Map.Entry<String, String> query : target.query.entrySet()) {
            extras.putString(query.getKey(), query.getValue());
        }
        Request request = new Request(
                uri, target.isHost() ? null : target.target, target.path, extras);
        try {
            if (options.extras != null) extras.putAll(options.extras);
        } catch (RuntimeException unreadable) {
            // A still parcelled Bundle may reference classes this ClassLoader cannot resolve.
            fail(request, options, started, ErrorCodes.ROUTE_INVALID, unreadable);
            return;
        }
        for (Interceptor interceptor : INTERCEPTORS) {
            boolean consumed;
            try {
                consumed = interceptor.intercept(context, request);
            } catch (RuntimeException | LinkageError error) {
                fail(request, options, started, ErrorCodes.ROUTE_LAUNCH_FAILED, error);
                return;
            }
            if (consumed) {
                fail(request, options, started, ErrorCodes.ROUTE_INTERCEPTED, null);
                return;
            }
        }
        if (request.isHost()) {
            openHost(context, request, options, started);
        } else {
            ensureReady(context, request, options, started);
        }
    }

    private static void openHost(Context context, Request request, Options options, long started) {
        Class<? extends Activity> activity;
        synchronized (HOST_ROUTES) {
            activity = HOST_ROUTES.get(request.path);
        }
        if (activity == null) {
            fail(request, options, started, ErrorCodes.ROUTE_NOT_FOUND, null);
            return;
        }
        Intent intent = new Intent(context, activity).putExtras(request.extras);
        intent.addFlags(options.flags);
        try {
            launch(context, intent, options);
        } catch (RuntimeException error) {
            fail(request, options, started, ErrorCodes.ROUTE_LAUNCH_FAILED, error);
            return;
        }
        succeed(request, options, started);
    }

    /** Loads the plugin when needed, optionally waiting for the configuration result. */
    private static void ensureReady(
            final Context context, final Request request, final Options options,
            final long started) {
        if (PluginActivityManager.isInstalled(request.pluginId)) {
            openPlugin(context, request, options, started);
            return;
        }
        if (!X2cPluginManager.isInitialized()) {
            fail(request, options, started, ErrorCodes.NOT_CONFIGURED, null);
            return;
        }
        final X2cPluginManager manager = X2cPluginManager.get();
        if (manager.isLoadable(request.pluginId)) {
            loadAndOpen(manager, context, request, options, started);
            return;
        }
        if (options.waitForReadyMs <= 0 || manager.isConfigured()) {
            fail(request, options, started, notLoadableCode(manager, request), null);
            return;
        }
        manager.awaitLoadable(request.pluginId, options.waitForReadyMs,
                new X2cPluginManager.ReadinessCallback() {
                    @Override public void onResult(boolean loadable) {
                        if (loadable) {
                            loadAndOpen(manager, context, request, options, started);
                        } else {
                            fail(request, options, started, manager.isConfigured()
                                    ? notLoadableCode(manager, request)
                                    : ErrorCodes.ROUTE_WAIT_TIMEOUT, null);
                        }
                    }
                });
    }

    private static String notLoadableCode(X2cPluginManager manager, Request request) {
        return manager.isCrashBlocked(request.pluginId)
                ? ErrorCodes.PLUGIN_CRASH_BLOCKED : ErrorCodes.NOT_CONFIGURED;
    }

    private static void loadAndOpen(
            X2cPluginManager manager, final Context context, final Request request,
            final Options options, final long started) {
        manager.loadAsync(request.pluginId, new X2cPluginManager.LoadCallback() {
            @Override public void onLoaded(X2cPluginManager.LoadedPlugin plugin) {
                openPlugin(context, request, options, started);
            }

            @Override public void onFailed(PluginException error) {
                fail(request, options, started, error.errorCode, error);
            }
        });
    }

    private static void openPlugin(Context context, Request request, Options options, long started) {
        String activity = PluginActivityManager.resolveRoute(request.pluginId, request.path);
        if (activity == null) {
            fail(request, options, started, ErrorCodes.ROUTE_NOT_FOUND, null);
            return;
        }
        if (X2cPluginManager.isPageBlocked(request.pluginId, activity)) {
            fail(request, options, started, ErrorCodes.PLUGIN_CRASH_BLOCKED, null);
            return;
        }
        Intent pluginIntent = new Intent().putExtras(request.extras);
        pluginIntent.addFlags(options.flags);
        try {
            if (context instanceof Activity && ((Activity) context).isDestroyed()) {
                // The user left the calling page while the plugin was being prepared.
                throw new IllegalStateException("Calling Activity is already destroyed");
            }
            if (options.requestCode >= 0) {
                PluginActivityManager.launchForResult(requireActivity(context),
                        request.pluginId, activity, pluginIntent, options.requestCode,
                        options.activityOptions);
            } else {
                PluginActivityManager.launch(context, request.pluginId, activity,
                        pluginIntent, options.activityOptions);
            }
        } catch (RuntimeException error) {
            fail(request, options, started, ErrorCodes.ROUTE_LAUNCH_FAILED, error);
            return;
        }
        succeed(request, options, started);
    }

    private static void launch(Context context, Intent intent, Options options) {
        if (options.requestCode >= 0) {
            requireActivity(context).startActivityForResult(
                    intent, options.requestCode, options.activityOptions);
            return;
        }
        if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent, options.activityOptions);
    }

    private static Activity requireActivity(Context context) {
        if (!(context instanceof Activity)) {
            throw new IllegalArgumentException("forResult requires an Activity context");
        }
        return (Activity) context;
    }

    private static void succeed(Request request, Options options, long started) {
        X2cMonitor.report(event(request, started).success());
        if (options.callback != null) options.callback.onOpened(request);
    }

    private static void fail(
            Request request, Options options, long started, String code, Throwable error) {
        X2cMonitor.report(event(request, started).failure(code, error));
        if (options.callback != null) options.callback.onFailed(request, code, error);
    }

    private static X2cEvent.Builder event(Request request, long started) {
        return X2cEvent.builder("x2c.router.open")
                .plugin(request.pluginId, 0L)
                .durationMs(SystemClock.elapsedRealtime() - started)
                .attribute("target", request.isHost() ? PluginRoutes.HOST : request.pluginId)
                .attribute("path", request.path.isEmpty() ? "/" : request.path);
    }
}
