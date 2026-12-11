package dev.x2c.plugin.runtime;

import android.app.Application;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import dev.x2c.plugin.api.PluginComponentRegistry;
import dev.x2c.plugin.loader.NativeAbis;
import dev.x2c.plugin.loader.PluginException;
import dev.x2c.plugin.loader.PluginPackage;
import dev.x2c.plugin.loader.PluginRepository;
import dev.x2c.plugin.loader.PluginSpec;
import dev.x2c.plugin.loader.SignedPluginInstaller;
import dev.x2c.runtime.PluginClassLoader;
import dev.x2c.runtime.X2C;
import dev.x2c.runtime.X2cEvent;
import dev.x2c.runtime.X2cEvent.ErrorCodes;
import dev.x2c.runtime.X2cMonitor;
import dev.x2c.runtime.X2cResources;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Host entry point for server-driven plugin delivery.
 *
 * <pre>
 * // Application.onCreate, after X2C.init(...):
 * X2cPluginManager.initialize(this, PluginRepository.Config
 *         .builder(publisherKey, X2cPluginManager.hostVersionCode(this)).build());
 *
 * // When the host's own configuration request returns (parsed by the host):
 * X2cPluginManager.get().applyConfig(specs, result -> refreshPluginEntrances());
 * // Only if that request explicitly timed out:
 * X2cPluginManager.get().applyTimeoutFallback();
 *
 * // Main thread, before routing into a plugin:
 * X2cPluginManager.get().load("com.example.feature");
 * PluginActivityManager.startActivity(context, "com.example.feature", "com.example.HomeActivity");
 * </pre>
 *
 * <p>Nothing loads before {@link #applyConfig} or {@link #applyTimeoutFallback}. A loaded plugin is
 * never replaced in-process; newer configured versions activate on the next cold start.</p>
 */
public final class X2cPluginManager {
    /** Receives the configuration result on the main thread. */
    public interface Callback {
        void onResult(PluginRepository.SyncResult result);
    }

    /** Receives whether a plugin became loadable, on the main thread. */
    public interface ReadinessCallback {
        void onResult(boolean loadable);
    }

    /** Cancels outstanding downloads of one {@link #applyConfig} call. Partial files are kept. */
    public interface Cancelable {
        void cancel();
    }

    /** A plugin loaded into this process. */
    public static final class LoadedPlugin {
        public final String pluginId;
        public final long versionCode;
        /** SHA-256 of the verified payload. */
        public final String sha256;
        public final java.io.File payloadFile;
        /**
         * Directory of the native libraries extracted for this process, or null when the plugin
         * packages none. Useful to attribute native crashes to a plugin version.
         */
        public final java.io.File nativeLibraryDirectory;
        public final PluginClassLoader classLoader;
        public final PluginComponentRegistry registry;
        /** Resources of the configured entry class module, or null when none is configured. */
        public final X2cResources resources;

        LoadedPlugin(PluginPackage plugin, PluginClassLoader classLoader,
                     PluginComponentRegistry registry, X2cResources resources) {
            this.pluginId = plugin.pluginId;
            this.versionCode = plugin.versionCode;
            this.sha256 = plugin.sha256;
            this.payloadFile = plugin.dexFile;
            this.nativeLibraryDirectory = plugin.nativeLibraryDirectory;
            this.classLoader = classLoader;
            this.registry = registry;
            this.resources = resources;
        }
    }

    private static final Object INSTANCE_LOCK = new Object();
    private static volatile X2cPluginManager instance;

    private final Application application;
    private final PluginRepository repository;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "x2c-plugin-sync");
            thread.setDaemon(true);
            return thread;
        }
    });
    private final Map<String, LoadedPlugin> loaded = new HashMap<String, LoadedPlugin>();
    /** Main-thread-only waiters for {@link #awaitLoadable}. */
    private final List<Waiter> waiters = new ArrayList<Waiter>();

    private X2cPluginManager(Application application, PluginRepository.Config config) {
        this.application = application;
        this.repository = new PluginRepository(
                SignedPluginInstaller.store(application).root(), config,
                NativeAbis.ofProcess(application));
    }

    /** Creates the process-wide manager once, after {@code X2C.init(...)}. */
    public static X2cPluginManager initialize(Application application, PluginRepository.Config config) {
        Objects.requireNonNull(application, "application");
        Objects.requireNonNull(config, "config");
        synchronized (INSTANCE_LOCK) {
            if (instance != null) {
                throw new IllegalStateException("X2cPluginManager is already initialized");
            }
            X2C.requireInitialized(application);
            instance = new X2cPluginManager(application, config);
            return instance;
        }
    }

    public static boolean isInitialized() {
        return instance != null;
    }

    public static X2cPluginManager get() {
        X2cPluginManager current = instance;
        if (current == null) {
            throw new IllegalStateException("Call X2cPluginManager.initialize(...) first");
        }
        return current;
    }

    /** Host APK versionCode, which binds the timeout fallback to one host build. */
    @SuppressWarnings("deprecation")
    public static long hostVersionCode(Context context) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        } catch (PackageManager.NameNotFoundException error) {
            throw new IllegalStateException("Cannot read host versionCode", error);
        }
    }

    /**
     * Applies the host-parsed server configuration on a background thread: cleans up what it no
     * longer names, downloads and verifies payloads, then activates them. The callback runs on the
     * main thread.
     */
    public Cancelable applyConfig(final List<PluginSpec> specs, final Callback callback) {
        Objects.requireNonNull(specs, "specs");
        Objects.requireNonNull(callback, "callback");
        final List<PluginSpec> copy = Collections.unmodifiableList(new ArrayList<PluginSpec>(specs));
        final AtomicBoolean cancelled = new AtomicBoolean();
        executor.execute(new Runnable() {
            @Override public void run() {
                for (PluginSpec spec : copy) {
                    try {
                        SignedPluginInstaller.migrateLegacyVersion(application, spec.pluginId);
                    } catch (java.io.IOException error) {
                        X2cMonitor.report(X2cEvent.builder("x2c.plugin.config")
                                .plugin(spec.pluginId, spec.versionCode)
                                .failure(ErrorCodes.INSTALL_IO, error)
                                .attribute("step", "migrateLegacyVersion"));
                    }
                }
                final PluginRepository.SyncResult result = repository.applyConfig(copy,
                        new PluginRepository.Cancellation() {
                            @Override public boolean isCancelled() {
                                return cancelled.get();
                            }
                        });
                mainHandler.post(new Runnable() {
                    @Override public void run() {
                        callback.onResult(result);
                        notifyWaiters();
                    }
                });
            }
        });
        return new Cancelable() {
            @Override public void cancel() {
                cancelled.set(true);
            }
        };
    }

    /**
     * Call only after the host's configuration request explicitly timed out. Activates the versions
     * the server last confirmed for this host versionCode and returns their IDs; after a host
     * upgrade it activates nothing. Has no effect once {@link #applyConfig} produced a result.
     */
    public List<String> applyTimeoutFallback() {
        List<String> activated = repository.applyTimeoutFallback();
        mainHandler.post(new Runnable() {
            @Override public void run() {
                notifyWaiters();
            }
        });
        return activated;
    }

    /** True once the configuration for this process (or its timeout fallback) is applied. */
    public boolean isConfigured() {
        return repository.isConfigured();
    }

    /**
     * Main thread. Reports whether {@code pluginId} is loadable once the configuration result is
     * known, or {@code false} after {@code timeoutMs}. Answers immediately when the plugin is
     * already loadable or the configuration is known and does not name it.
     */
    public void awaitLoadable(String pluginId, long timeoutMs, final ReadinessCallback callback) {
        Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(callback, "callback");
        requireMainThread("awaitLoadable");
        if (isLoadable(pluginId) || isConfigured() || timeoutMs <= 0) {
            callback.onResult(isLoadable(pluginId));
            return;
        }
        final Waiter waiter = new Waiter(pluginId, callback);
        waiter.timeout = new Runnable() {
            @Override public void run() {
                if (waiters.remove(waiter)) callback.onResult(false);
            }
        };
        waiters.add(waiter);
        mainHandler.postDelayed(waiter.timeout, timeoutMs);
    }

    private void notifyWaiters() {
        if (!isConfigured() || waiters.isEmpty()) return;
        List<Waiter> ready = new ArrayList<Waiter>(waiters);
        waiters.clear();
        for (Waiter waiter : ready) {
            mainHandler.removeCallbacks(waiter.timeout);
            waiter.callback.onResult(isLoadable(waiter.pluginId));
        }
    }

    private static void requireMainThread(String method) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("X2cPluginManager." + method
                    + " must run on the main thread");
        }
    }

    private static final class Waiter {
        final String pluginId;
        final ReadinessCallback callback;
        Runnable timeout;

        Waiter(String pluginId, ReadinessCallback callback) {
            this.pluginId = pluginId;
            this.callback = callback;
        }
    }

    /** Whether {@link #load} may succeed for {@code pluginId} in this process. */
    public boolean isLoadable(String pluginId) {
        synchronized (loaded) {
            if (loaded.containsKey(pluginId)) return true;
        }
        return repository.isActive(pluginId);
    }

    /** The plugin already loaded into this process, or null. */
    public LoadedPlugin loaded(String pluginId) {
        synchronized (loaded) {
            return loaded.get(pluginId);
        }
    }

    /**
     * Loads a configured plugin into this process (main thread): re-verifies the payload, creates
     * its ClassLoader, installs its component registry, and registers its entry resource module.
     * Idempotent; returns the already loaded version if a newer one was staged meanwhile.
     */
    public LoadedPlugin load(String pluginId) throws PluginException {
        Objects.requireNonNull(pluginId, "pluginId");
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("X2cPluginManager.load must run on the main thread");
        }
        synchronized (loaded) {
            LoadedPlugin existing = loaded.get(pluginId);
            if (existing != null) return existing;
        }
        long started = System.nanoTime();
        PluginPackage plugin;
        try {
            plugin = repository.openActive(pluginId);
        } catch (PluginException error) {
            reportLoad(pluginId, 0L, started, error);
            throw error;
        }
        LoadedPlugin result;
        try {
            PluginClassLoader classLoader =
                    SignedPluginInstaller.createClassLoader(application, plugin);
            PluginComponentRegistry registry =
                    PluginComponentManager.loadAndInstall(application, classLoader);
            if (!plugin.pluginId.equals(registry.pluginId())) {
                throw new IllegalStateException("Descriptor/registry pluginId mismatch: "
                        + plugin.pluginId + " != " + registry.pluginId());
            }
            String entry = repository.entryClassName(pluginId);
            X2cResources resources = entry == null
                    ? null : X2C.loadModule(application, classLoader.loadClass(entry));
            result = new LoadedPlugin(plugin, classLoader, registry, resources);
        } catch (ClassNotFoundException | RuntimeException | LinkageError error) {
            PluginException failure = new PluginException(ErrorCodes.LOAD_FAILED,
                    "Cannot load plugin " + pluginId + '@' + plugin.versionCode + ": " + error,
                    error);
            reportLoad(pluginId, plugin.versionCode, started, failure);
            throw failure;
        }
        repository.markLoaded(plugin);
        synchronized (loaded) {
            loaded.put(pluginId, result);
        }
        X2cMonitor.report(X2cEvent.builder("x2c.plugin.load").success()
                .plugin(pluginId, plugin.versionCode)
                .durationMs(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)));
        return result;
    }

    private static void reportLoad(
            String pluginId, long versionCode, long started, PluginException error) {
        X2cMonitor.report(X2cEvent.builder("x2c.plugin.load")
                .plugin(pluginId, versionCode)
                .durationMs(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                .failure(error.errorCode, error));
    }
}
