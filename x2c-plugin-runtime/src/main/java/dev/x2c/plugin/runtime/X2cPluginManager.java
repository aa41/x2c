package dev.x2c.plugin.runtime;

import android.app.Application;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import dev.x2c.plugin.api.PluginComponentRegistry;
import dev.x2c.plugin.loader.NativeAbis;
import dev.x2c.plugin.loader.PluginCrashGuard;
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
import dev.x2c.runtime.X2cSafety;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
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
 * X2cPluginManager.get().loadAsync("com.example.feature", callback);
 * PluginActivityManager.startActivity(context, "com.example.feature", "com.example.HomeActivity");
 * </pre>
 *
 * <p>Nothing loads before {@link #applyConfig} or {@link #applyTimeoutFallback}. A loaded plugin is
 * never replaced in-process; newer configured versions activate on the next cold start.</p>
 */
public final class X2cPluginManager {
    static {
        DeliveredPluginRoutes.register();
    }

    /** Receives the configuration result on the main thread. */
    public interface Callback {
        void onResult(PluginRepository.SyncResult result);
    }

    /** Receives whether a plugin became loadable, on the main thread. */
    public interface ReadinessCallback {
        void onResult(boolean loadable);
    }

    /** Result of {@link #loadAsync}, delivered on the main thread. */
    public interface LoadCallback {
        void onLoaded(LoadedPlugin plugin);

        void onFailed(PluginException error);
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
    private static final String NOT_INITIALIZED =
            "X2cPluginManager.initialize(...) was not called or failed";

    private final Application application;
    private final PluginRepository repository;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = singleThread("x2c-plugin-sync");
    /** Separate from downloads, so opening a page never waits behind another plugin's transfer. */
    private final ExecutorService verifier = singleThread("x2c-plugin-verify");
    private final PluginCrashGuard crashGuard;
    private final Map<String, LoadedPlugin> loaded = new HashMap<String, LoadedPlugin>();
    /** Main-thread-only waiters for {@link #awaitLoadable}. */
    private final List<Waiter> waiters = new ArrayList<Waiter>();

    private X2cPluginManager(Application application, PluginRepository.Config config) {
        this.application = application;
        this.repository = new PluginRepository(
                SignedPluginInstaller.store(application).root(), config,
                NativeAbis.ofProcess(application));
        this.crashGuard = repository.crashGuard(Process.myPid());
    }

    /** Stand-in before initialization: repository is null and every plugin is unavailable. */
    private X2cPluginManager() {
        this.application = null;
        this.repository = null;
        this.crashGuard = null;
    }

    private static ExecutorService singleThread(final String name) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 10L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(), new ThreadFactory() {
                    @Override public Thread newThread(Runnable runnable) {
                        Thread thread = new Thread(runnable, name);
                        thread.setDaemon(true);
                        return thread;
                    }
                });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /**
     * Creates the process-wide manager once, after {@code X2C.init(...)}. A repeated call is reported
     * and returns the existing manager; its configuration is ignored. When the arguments or the
     * device make initialization impossible, the problem is reported and the returned manager
     * refuses every plugin with {@code NOT_CONFIGURED}; the host keeps running.
     */
    public static X2cPluginManager initialize(Application application, PluginRepository.Config config) {
        if (application == null || config == null) {
            X2cSafety.misuse("X2cPluginManager.initialize", "application or config is null");
            return get();
        }
        synchronized (INSTANCE_LOCK) {
            if (instance != null) {
                X2cMonitor.report(X2cEvent.builder("x2c.plugin.config")
                        .failure(ErrorCodes.CONFIG_INVALID, new IllegalStateException(
                                "X2cPluginManager is already initialized; the new Config is ignored"))
                        .attribute("step", "initialize"));
                return instance;
            }
            X2C.requireInitialized(application);
            try {
                instance = new X2cPluginManager(application, config);
                return instance;
            } catch (RuntimeException | LinkageError failure) {
                X2cSafety.misuse("X2cPluginManager.initialize", failure);
                return new X2cPluginManager();
            }
        }
    }

    public static boolean isInitialized() {
        return instance != null;
    }

    /**
     * The process-wide manager. Before {@link #initialize} the call is reported and a stand-in is
     * returned that refuses every plugin; fetch the manager again after initializing.
     */
    public static X2cPluginManager get() {
        X2cPluginManager current = instance;
        if (current != null) return current;
        X2cSafety.misuse("X2cPluginManager.get", NOT_INITIALIZED);
        return new X2cPluginManager();
    }

    /**
     * Host APK versionCode, which binds the timeout fallback to one host build. When the system
     * cannot provide it this returns 1, which matches no confirmed record: the fallback stays
     * inactive for this launch, and the server configuration keeps working.
     */
    @SuppressWarnings("deprecation")
    public static long hostVersionCode(Context context) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        } catch (PackageManager.NameNotFoundException | RuntimeException error) {
            X2cMonitor.report(X2cEvent.builder("x2c.plugin.config")
                    .failure(ErrorCodes.INTERNAL_ERROR, error)
                    .attribute("step", "hostVersionCode"));
            return 1L;
        }
    }

    /**
     * Applies the host-parsed server configuration on a background thread: cleans up what it no
     * longer names, downloads and verifies payloads, then activates them. The callback runs on the
     * main thread.
     */
    public Cancelable applyConfig(final List<PluginSpec> specs, final Callback callback) {
        // The repository reports a null list or null entries instead of throwing.
        final List<PluginSpec> copy = specs == null
                ? null : Collections.unmodifiableList(new ArrayList<PluginSpec>(specs));
        final AtomicBoolean cancelled = new AtomicBoolean();
        if (repository == null) {
            deliver(callback, PluginRepository.rejected(
                    copy, ErrorCodes.NOT_CONFIGURED, NOT_INITIALIZED));
            return cancelable(cancelled);
        }
        executor.execute(new Runnable() {
            @Override public void run() {
                for (PluginSpec spec : copy == null
                        ? Collections.<PluginSpec>emptyList() : copy) {
                    if (spec == null) continue;
                    try {
                        SignedPluginInstaller.migrateLegacyVersion(application, spec.pluginId);
                    } catch (Exception | LinkageError error) {
                        X2cMonitor.report(X2cEvent.builder("x2c.plugin.config")
                                .plugin(spec.pluginId, spec.versionCode)
                                .failure(ErrorCodes.INSTALL_IO, error)
                                .attribute("step", "migrateLegacyVersion"));
                    }
                }
                // PluginRepository.applyConfig contains unexpected failures itself and always
                // returns a result, so the callback and readiness waiters always run.
                final PluginRepository.SyncResult result = repository.applyConfig(copy,
                        new PluginRepository.Cancellation() {
                            @Override public boolean isCancelled() {
                                return cancelled.get();
                            }
                        });
                deliver(callback, result);
            }
        });
        return cancelable(cancelled);
    }

    private void deliver(final Callback callback, final PluginRepository.SyncResult result) {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    if (callback != null) callback.onResult(result);
                } finally {
                    notifyWaiters();
                }
            }
        });
    }

    private static Cancelable cancelable(final AtomicBoolean cancelled) {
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
        if (repository == null) return new ArrayList<String>();
        List<String> activated;
        try {
            activated = repository.applyTimeoutFallback();
        } catch (RuntimeException unexpected) {
            X2cMonitor.report(X2cEvent.builder("x2c.plugin.fallback")
                    .failure(ErrorCodes.INTERNAL_ERROR, unexpected));
            return new ArrayList<String>();
        }
        mainHandler.post(new Runnable() {
            @Override public void run() {
                notifyWaiters();
            }
        });
        return activated;
    }

    /** True once the configuration for this process (or its timeout fallback) is applied. */
    public boolean isConfigured() {
        return repository != null && repository.isConfigured();
    }

    /**
     * Any thread; answers on the main thread. Reports whether {@code pluginId} is loadable once the configuration result is
     * known, or {@code false} after {@code timeoutMs}. Answers immediately when the plugin is
     * already loadable or the configuration is known and does not name it.
     */
    public void awaitLoadable(
            final String pluginId, final long timeoutMs, final ReadinessCallback callback) {
        if (callback == null) {
            X2cSafety.misuse("X2cPluginManager.awaitLoadable", "callback is null");
            return;
        }
        if (!isMainThread()) {
            mainHandler.post(new Runnable() {
                @Override public void run() {
                    awaitLoadable(pluginId, timeoutMs, callback);
                }
            });
            return;
        }
        if (repository == null || pluginId == null
                || isLoadable(pluginId) || isConfigured() || timeoutMs <= 0) {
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
        notifyWaiters(ready.iterator());
    }

    /** A throwing host callback must not leave the remaining waiters without an answer. */
    private void notifyWaiters(Iterator<Waiter> ready) {
        if (!ready.hasNext()) return;
        Waiter waiter = ready.next();
        mainHandler.removeCallbacks(waiter.timeout);
        try {
            waiter.callback.onResult(isLoadable(waiter.pluginId));
        } finally {
            notifyWaiters(ready);
        }
    }

    private static boolean isMainThread() {
        return Looper.myLooper() == Looper.getMainLooper();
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
        return repository != null && repository.isActive(pluginId) && !isCrashBlocked(pluginId);
    }

    /**
     * True when loading the configured version of {@code pluginId} repeatedly killed the process and
     * is refused for the {@code Config.crashGuard} cooldown. A new versionCode is not affected.
     */
    public boolean isCrashBlocked(String pluginId) {
        long versionCode = repository == null ? 0L : repository.activeVersion(pluginId);
        return versionCode != 0L && crashGuard.isBlocked(
                PluginCrashGuard.SCOPE_LOAD, pluginId, versionCode);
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
     *
     * <p>Every failure, including a call from another thread, is a {@link PluginException}. Hashing a
     * payload can take long enough to drop frames; prefer {@link #loadAsync}, which
     * {@link X2cRouter} also uses.</p>
     */
    public LoadedPlugin load(String pluginId) throws PluginException {
        LoadedPlugin existing = loaded(pluginId);
        if (existing != null) return existing;
        if (!isMainThread()) {
            PluginException wrongThread = new PluginException(ErrorCodes.API_MISUSE,
                    "X2cPluginManager.load must run on the main thread; use loadAsync");
            X2cSafety.misuse("X2cPluginManager.load", wrongThread);
            throw wrongThread;
        }
        long started = System.nanoTime();
        return install(openVerified(pluginId, started), started);
    }

    /**
     * {@link #load} with the payload verification on a background thread. Callable from any thread;
     * the callback runs on the main thread, synchronously when the plugin is already loaded.
     */
    public void loadAsync(final String pluginId, final LoadCallback callback) {
        if (!isMainThread()) {
            mainHandler.post(new Runnable() {
                @Override public void run() {
                    loadAsync(pluginId, callback);
                }
            });
            return;
        }
        LoadedPlugin existing = loaded(pluginId);
        if (existing != null) {
            if (callback != null) callback.onLoaded(existing);
            return;
        }
        final long started = System.nanoTime();
        verifier.execute(new Runnable() {
            @Override public void run() {
                PluginPackage verified = null;
                PluginException error = null;
                try {
                    verified = openVerified(pluginId, started);
                } catch (PluginException failure) {
                    error = failure;
                }
                final PluginPackage plugin = verified;
                final PluginException failure = error;
                mainHandler.post(new Runnable() {
                    @Override public void run() {
                        finishAsync(pluginId, plugin, failure, started, callback);
                    }
                });
            }
        });
    }

    private void finishAsync(String pluginId, PluginPackage plugin, PluginException failure,
            long started, LoadCallback callback) {
        LoadedPlugin result = loaded(pluginId);
        if (result == null && plugin != null
                && repository.activeVersion(pluginId) != plugin.versionCode) {
            // The configuration changed while this version was being verified.
            loadAsync(pluginId, callback);
            return;
        }
        if (result == null && failure == null) {
            try {
                result = install(plugin, started);
            } catch (PluginException error) {
                failure = error;
            }
        }
        if (callback == null) return;
        if (result != null) callback.onLoaded(result);
        else callback.onFailed(failure);
    }

    /** Any thread. Reports and converts every failure. */
    private PluginPackage openVerified(String pluginId, long started) throws PluginException {
        if (repository == null || pluginId == null) {
            PluginException unavailable = new PluginException(ErrorCodes.NOT_CONFIGURED,
                    pluginId == null ? "pluginId is null" : NOT_INITIALIZED);
            reportLoad(pluginId, 0L, started, unavailable);
            throw unavailable;
        }
        long versionCode = repository.activeVersion(pluginId);
        PluginException failure;
        try {
            if (isCrashBlocked(pluginId)) {
                throw new PluginException(ErrorCodes.PLUGIN_CRASH_BLOCKED,
                        "Plugin " + pluginId + '@' + versionCode
                                + " is refused after consecutive crashes");
            }
            return repository.openActive(pluginId);
        } catch (PluginException error) {
            failure = error;
        } catch (RuntimeException | Error unexpected) {
            failure = loadFailed(pluginId, versionCode, unexpected);
        }
        reportLoad(pluginId, versionCode, started, failure);
        throw failure;
    }

    /** Main thread. */
    private LoadedPlugin install(PluginPackage plugin, long started) throws PluginException {
        String pluginId = plugin.pluginId;
        LoadedPlugin result = null;
        crashGuard.begin(PluginCrashGuard.SCOPE_LOAD, pluginId, plugin.versionCode);
        try {
            result = loadVerified(plugin);
        } catch (ClassNotFoundException | java.io.IOException | RuntimeException | Error error) {
            PluginException failure = loadFailed(pluginId, plugin.versionCode, error);
            reportLoad(pluginId, plugin.versionCode, started, failure);
            throw failure;
        } finally {
            crashGuard.end(PluginCrashGuard.SCOPE_LOAD, pluginId, plugin.versionCode,
                    result != null);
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

    private static PluginException loadFailed(
            String pluginId, long versionCode, Throwable error) {
        return new PluginException(ErrorCodes.LOAD_FAILED,
                "Cannot load plugin " + pluginId + '@' + versionCode + ": " + error, error);
    }

    /** versionCode loaded into this process, or 0 (also for hosts that do not use the manager). */
    static long loadedVersion(String pluginId) {
        X2cPluginManager manager = instance;
        LoadedPlugin plugin = manager == null || pluginId == null ? null : manager.loaded(pluginId);
        return plugin == null ? 0L : plugin.versionCode;
    }

    /** True while {@code activityClass} of the loaded version is refused by the crash guard. */
    static boolean isPageBlocked(String pluginId, String activityClass) {
        long versionCode = loadedVersion(pluginId);
        return versionCode != 0L && activityClass != null
                && instance.crashGuard.isBlocked(activityClass, pluginId, versionCode);
    }

    /** A container starts creating a page of {@code pluginId}. */
    static void pageStarting(String pluginId, String activityClass) {
        long versionCode = loadedVersion(pluginId);
        if (versionCode != 0L && activityClass != null) {
            instance.crashGuard.begin(activityClass, pluginId, versionCode);
        }
    }

    static void pageEnded(String pluginId, String activityClass, boolean succeeded) {
        long versionCode = loadedVersion(pluginId);
        if (versionCode != 0L && activityClass != null) {
            instance.crashGuard.end(activityClass, pluginId, versionCode, succeeded);
        }
    }

    /**
     * Component installation cannot be undone in-process, so it runs last: every check and the
     * entry resource module (which can be unregistered) must succeed first. A failed load
     * therefore leaves nothing installed, and a later retry or a router lookup cannot observe a
     * half-loaded plugin.
     */
    private LoadedPlugin loadVerified(PluginPackage plugin)
            throws ClassNotFoundException, java.io.IOException {
        PluginClassLoader classLoader =
                SignedPluginInstaller.createClassLoader(application, plugin);
        PluginComponentRegistry registry = PluginComponentManager.instantiate(classLoader);
        if (!plugin.pluginId.equals(registry.pluginId())) {
            throw new IllegalStateException("Descriptor/registry pluginId mismatch: "
                    + plugin.pluginId + " != " + registry.pluginId());
        }
        PluginComponentManager.validate(classLoader, registry);
        X2C.registerPluginClassLoader(classLoader);
        String entry = repository.entryClassName(plugin.pluginId);
        X2cResources resources = entry == null
                ? null : X2C.loadModule(application, classLoader.loadClass(entry));
        if (resources != null && !resources.isAvailable()) {
            // The facade degrades for page code; a plugin must not load without its resources.
            throw new IllegalStateException("Cannot register the resource module of "
                    + plugin.pluginId, resources.getFailure());
        }
        try {
            PluginComponentManager.installStrict(application, classLoader, registry);
        } catch (RuntimeException | Error failure) {
            if (resources != null && !resources.isSystemResources()) {
                X2C.unregisterModule(resources.getModuleName());
            }
            throw failure;
        }
        return new LoadedPlugin(plugin, classLoader, registry, resources);
    }

    private static void reportLoad(
            String pluginId, long versionCode, long started, PluginException error) {
        X2cMonitor.report(X2cEvent.builder("x2c.plugin.load")
                .plugin(pluginId, versionCode)
                .durationMs(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                .failure(error.errorCode, error));
    }
}
