package dev.x2c.runtime;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;

/** Host-resident runtime shared by statically integrated and dynamically loaded X2C modules. */
public final class X2C {
    private static final String MODULE_BOOTSTRAP_SUFFIX = ".x2c.X2cModuleBootstrap";
    private static final String SYSTEM_RESOURCE_MODULE = "android.resources";
    private static final Object LOCK = new Object();
    private static final Set<ClassLoader> PLUGIN_LOADERS =
            java.util.Collections.newSetFromMap(new WeakHashMap<ClassLoader, Boolean>());
    private static final Map<Integer, Map<String, RegisteredLayout>> LAYOUTS =
            new HashMap<Integer, Map<String, RegisteredLayout>>();
    private static final Map<String, RegisteredLayout> NAMED_LAYOUTS =
            new HashMap<String, RegisteredLayout>();
    private static final Map<String, X2cResourceProvider> RESOURCE_PROVIDERS =
            new HashMap<String, X2cResourceProvider>();
    /**
     * Modules whose generated init() returned successfully. A generated module registers its
     * provider before its layouts and images, so provider presence alone does not mean the module
     * is usable from another thread.
     */
    private static final Set<String> READY_MODULES = new HashSet<String>();
    private static final Map<ClassLoader, Set<String>> MODULES_BY_CLASS_LOADER =
            new WeakHashMap<ClassLoader, Set<String>>();
    private static final Map<Class<?>, String> MODULES_BY_ANCHOR =
            new WeakHashMap<Class<?>, String>();
    private static volatile Context applicationContext;
    /** False while the binding was made by the runtime because the host had not called init. */
    private static boolean boundByHost;
    /** Context of the runtime's own manifest components; only used when init was skipped. */
    private static volatile Context fallbackContext;
    private static volatile ClassLoader hostClassLoader;
    private static volatile String hostPackageName;
    private static volatile SystemX2cResourceProvider systemResourceProvider;
    private static ActivityLifecycleRegistry activityLifecycleRegistry;

    private X2C() {}

    // Public entry points never throw for incorrect use: see X2cSafety. Private "find"/"require"
    // methods and the methods called by generated modules stay strict, because loading a plugin
    // must fail as a whole instead of continuing with a half-registered module.

    /** Initializes the host context and the ClassLoader used as the plugin fallback. */
    public static void init(Context context) {
        Application application = applicationOrReport(context);
        if (application != null) bind(application, application.getClassLoader(), true);
    }

    /** Initializes X2C and publishes the immutable host-owned plugin Activity theme table. */
    public static void init(Context context, PluginHostConfig pluginHostConfig) {
        Application application = applicationOrReport(context);
        if (application == null) return;
        bind(application, application.getClassLoader(), true);
        publishThemes(application, pluginHostConfig);
    }

    /** Explicit binding for hosts whose protection SDK supplies a stable delegating loader. */
    public static void init(Application candidate, ClassLoader loader) {
        if (applicationOrReport(candidate) != null) bind(candidate, loader, true);
    }

    /** Explicit stable-loader binding with host-owned plugin Activity themes. */
    public static void init(
            Application candidate, ClassLoader loader, PluginHostConfig pluginHostConfig) {
        if (applicationOrReport(candidate) == null) return;
        bind(candidate, loader, true);
        publishThemes(candidate, pluginHostConfig);
    }

    private static void publishThemes(Application application, PluginHostConfig config) {
        if (config == null) {
            X2cSafety.misuse("X2C.init", "pluginHostConfig is null; no plugin theme is registered");
            return;
        }
        PluginThemeRegistry.initialize(application, config);
    }

    private static Application applicationOrReport(Context context) {
        Application application = applicationOrNull(context);
        if (application == null) {
            X2cSafety.misuse("X2C.init", context == null ? "context is null"
                    : "Context has no Application yet; call init from Application.onCreate");
        }
        return application;
    }

    private static Application applicationOrNull(Context context) {
        if (context == null) return null;
        Context candidate = context instanceof Application ? context : applicationContext(context);
        return candidate instanceof Application ? (Application) candidate : null;
    }

    /**
     * Binds the process once. The first host binding wins; a conflicting one is reported and
     * ignored. A binding the runtime made itself is replaced by the host's own init.
     */
    private static void bind(Application candidate, ClassLoader requested, boolean byHost) {
        ClassLoader loader = hostLoaderOrDefault(requested);
        boolean conflict = false;
        synchronized (LOCK) {
            boolean same = applicationContext == candidate && hostClassLoader == loader;
            if (applicationContext == null || (!same && byHost && !boundByHost)) {
                SystemX2cResourceProvider provider = new SystemX2cResourceProvider(candidate);
                if (applicationContext != candidate) {
                    activityLifecycleRegistry = new ActivityLifecycleRegistry(candidate);
                }
                hostPackageName = candidate.getPackageName();
                hostClassLoader = loader;
                systemResourceProvider = provider;
                // Publish last: readers of this volatile write also observe the host fields.
                applicationContext = candidate;
                boundByHost = byHost;
            } else if (same) {
                boundByHost |= byHost;
            } else {
                conflict = byHost;
            }
        }
        if (conflict) {
            X2cSafety.misuse("X2C.init", "X2C is already bound to another Application or "
                    + "ClassLoader; the first binding stays in effect");
        }
        X2cActivityLifecycle.registerPending();
    }

    private static ClassLoader hostLoaderOrDefault(ClassLoader requested) {
        try {
            verifyRuntimeIdentity(Objects.requireNonNull(requested, "hostClassLoader"));
            return requested;
        } catch (RuntimeException unusable) {
            X2cSafety.misuse("X2C.init", unusable);
            return X2C.class.getClassLoader();
        }
    }

    /**
     * Runtime integration hook: remembers a Context that can bind X2C if the host never calls init.
     * It does not bind by itself, so a host that initializes later keeps full control.
     */
    public static void offerFallbackContext(Context context) {
        if (context != null && fallbackContext == null) fallbackContext = context;
    }

    /**
     * Binds from {@code context} (or the fallback) when X2C is used before init, for example because
     * init sits behind a branch this user did not take. Reported; plugin themes stay unregistered.
     */
    private static Context contextOrBind(Context context, String api) {
        Context bound = applicationContext;
        if (bound != null) return bound;
        Application application = applicationOrNull(context);
        if (application == null) application = applicationOrNull(fallbackContext);
        X2cSafety.misuse(api, application == null
                ? "X2C.init was not called and no Application is available"
                : "X2C.init was not called; bound to the current Application without plugin themes");
        if (application == null) return null;
        bind(application, application.getClassLoader(), false);
        return applicationContext;
    }

    /**
     * The single real Application shared by host and all JAR plugins. Null (reported) only when
     * X2C.init was never called and no plugin runtime component provides a Context.
     */
    public static Application hostApplication() {
        return (Application) contextOrBind(null, "X2C.hostApplication");
    }

    /**
     * The Activity Android itself knows: the host container of a plugin Activity, any other Activity
     * unchanged. Use it wherever a real framework Activity is required (host SDK wrappers, APIs the
     * plugin Activity does not proxy); the same source works in plugin and normal builds.
     */
    public static Activity frameworkActivity(Activity activity) {
        if (!(activity instanceof X2cActivityLifecycle.ContainedActivity)) return activity;
        try {
            return ((X2cActivityLifecycle.ContainedActivity) activity).getContainerActivity();
        } catch (IllegalStateException notAttached) {
            X2cSafety.misuse("X2C.frameworkActivity", notAttached);
            return activity;
        }
    }

    /** Observes native Activities unchanged and plugin containers as their business delegates. */
    public static void registerActivityLifecycleCallbacks(
            Application.ActivityLifecycleCallbacks callback) {
        X2cActivityLifecycle.registerActivityLifecycleCallbacks(callback);
    }

    /** Limits a plugin owner's callbacks to its defining loader; host owners observe globally. */
    public static void registerActivityLifecycleCallbacks(
            Class<?> ownerClass, Application.ActivityLifecycleCallbacks callback) {
        X2cActivityLifecycle.registerActivityLifecycleCallbacks(ownerClass, callback);
    }

    public static void unregisterActivityLifecycleCallbacks(
            Application.ActivityLifecycleCallbacks callback) {
        X2cActivityLifecycle.unregisterActivityLifecycleCallbacks(callback);
    }

    public static void unregisterActivityLifecycleCallbacks(
            Class<?> ownerClass, Application.ActivityLifecycleCallbacks callback) {
        X2cActivityLifecycle.unregisterActivityLifecycleCallbacks(ownerClass, callback);
    }

    /** Null before X2C is bound. */
    static ActivityLifecycleRegistry activityLifecycleRegistryOrNull() {
        // Acquire the volatile publication of the binding before reading the plain field.
        return applicationContext == null ? null : activityLifecycleRegistry;
    }

    /**
     * Registers an external plugin's defining loader before module discovery. A loader that sees
     * another copy of the runtime, or the host loader itself, is reported and stays unregistered.
     */
    public static void registerPluginClassLoader(ClassLoader loader) {
        try {
            registerPluginLoader(loader);
        } catch (RuntimeException rejected) {
            X2cSafety.misuse("X2C.registerPluginClassLoader", rejected);
        }
    }

    private static void registerPluginLoader(ClassLoader loader) {
        Objects.requireNonNull(loader, "pluginClassLoader");
        verifyRuntimeIdentity(loader);
        synchronized (LOCK) {
            if (loader == requireHostClassLoader() || loader == X2C.class.getClassLoader()) {
                throw new IllegalArgumentException("Host loader cannot be registered as a plugin");
            }
            PLUGIN_LOADERS.add(loader);
        }
    }

    /** Reports code ownership, not the origin of the current caller or its Context. */
    public static boolean isPlugin(Class<?> anchorClass) {
        if (anchorClass == null) return false;
        synchronized (LOCK) {
            return PLUGIN_LOADERS.contains(anchorClass.getClassLoader());
        }
    }

    private static void verifyRuntimeIdentity(ClassLoader loader) {
        for (Class<?> type : new Class<?>[] {
                X2C.class, X2cResources.class, X2cResourceProvider.class,
                X2cActivityLifecycle.class, X2cActivityLifecycle.ActivitySource.class}) {
            try {
                if (loader.loadClass(type.getName()) != type) {
                    throw new IllegalStateException("Duplicate X2C runtime type: " + type.getName());
                }
            } catch (ClassNotFoundException error) {
                throw new IllegalStateException("Loader cannot access host runtime: " + type.getName(), error);
            }
        }
    }

    private static boolean isHostClass(Class<?> type) {
        try {
            return requireHostClassLoader().loadClass(type.getName()) == type;
        } catch (ClassNotFoundException ignored) {
            return false;
        }
    }

    /** Ensures that X2C is bound; a missing host init is reported and repaired when possible. */
    public static void requireInitialized(Context context) {
        contextOrBind(context, "X2C.requireInitialized");
    }

    /** Invokes a generated X2cModule through the already initialized host loader. */
    public static void init(Context context, String moduleClassName) {
        init(context, moduleClassName, requireHostClassLoader());
    }

    /** Invokes a generated X2cModule through the plugin/host loader. */
    public static void init(Context context, String moduleClassName, ClassLoader pluginClassLoader) {
        try {
            initModule(context, moduleClassName, pluginClassLoader);
        } catch (RuntimeException | LinkageError failure) {
            X2cSafety.misuse("X2C.init", failure);
        }
    }

    private static void initModule(
            Context context, String moduleClassName, ClassLoader pluginClassLoader) {
        requireInitialized(context);
        Objects.requireNonNull(moduleClassName, "moduleClassName");
        try {
            Class<?> module = loadClass(moduleClassName, pluginClassLoader);
            Method init = module.getMethod("init", Context.class);
            init.invoke(null, context);
        } catch (NoSuchMethodException error) {
            throw new IllegalStateException("Generated X2C module has no init(Context): " + moduleClassName, error);
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("Cannot access generated X2C module: " + moduleClassName, error);
        } catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IllegalStateException("Generated X2C module initialization failed: " + moduleClassName, cause);
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("Generated X2C module not found: " + moduleClassName, error);
        }
    }

    /** Initializes a generated module reflectively and returns its stable runtime-only handle. */
    public static X2cResources loadModule(Context context, String moduleClassName) {
        return loadModule(context, moduleClassName, requireHostClassLoader());
    }

    /** Initializes through the exact plugin loader and returns a handle that exposes no generated type. */
    public static X2cResources loadModule(
            Context context, String moduleClassName, ClassLoader pluginClassLoader) {
        try {
            initModule(context, moduleClassName, pluginClassLoader);
            return findResources(moduleName(moduleClassName));
        } catch (RuntimeException | LinkageError failure) {
            return unavailable("X2C.loadModule", context, failure);
        }
    }

    /**
     * Discovers and initializes the generated module that owns {@code anchorClass}.
     *
     * <p>The Gradle plugin generates a bootstrap below the Android library namespace. This keeps
     * generated package names out of business code and works for both a shared application
     * ClassLoader and an isolated plugin ClassLoader.</p>
     */
    public static X2cResources loadModule(Context context, Class<?> anchorClass) {
        return resources(context, anchorClass);
    }

    public static boolean isInitialized() {
        return applicationContext != null;
    }

    /** The bound Application; null (reported) under the conditions of {@link #hostApplication}. */
    public static Context requireContext() {
        return contextOrBind(null, "X2C.requireContext");
    }

    private static Context boundContext() {
        Context context = applicationContext;
        if (context == null) {
            throw new IllegalStateException("X2C.init(context) must be called before using the runtime");
        }
        return context;
    }

    /** The bound host loader, or the loader of this runtime before init. Never null. */
    public static ClassLoader requireHostClassLoader() {
        ClassLoader loader = hostClassLoader;
        return loader == null ? X2C.class.getClassLoader() : loader;
    }

    /** Creates the default plugin-first loader whose final lookup step is the host ClassLoader. */
    public static PluginClassLoader createPluginClassLoader(
            String dexPath, String optimizedDirectory, String librarySearchPath) {
        return new PluginClassLoader(
                dexPath, optimizedDirectory, librarySearchPath, requireHostClassLoader());
    }

    /** Loads from the supplied plugin loader and falls back to the initialized host loader. */
    public static Class<?> loadClass(String className, ClassLoader pluginClassLoader)
            throws ClassNotFoundException {
        if (className == null) throw new ClassNotFoundException("null");
        if (pluginClassLoader != null) {
            try {
                return pluginClassLoader.loadClass(className);
            } catch (ClassNotFoundException ignored) {
                // Explicit host fallback below also supports third-party child-only loaders.
            }
        }
        return requireHostClassLoader().loadClass(className);
    }

    /** Called by generated modules after constructing their module-scoped resource provider. */
    public static void registerResourceProvider(
            String moduleName, X2cResourceProvider provider) {
        Objects.requireNonNull(moduleName, "moduleName");
        Objects.requireNonNull(provider, "provider");
        ClassLoader moduleLoader = moduleClassLoader(provider);
        synchronized (LOCK) {
            X2cResourceProvider previous = RESOURCE_PROVIDERS.get(moduleName);
            if (previous != null && previous != provider) {
                throw new IllegalStateException(
                        "Duplicate X2C module name: " + moduleName
                                + ". Every loaded JAR must use a unique x2c.generatedPackage.");
            }
            RESOURCE_PROVIDERS.put(moduleName, provider);
            if (moduleLoader != null) {
                Set<String> modules = MODULES_BY_CLASS_LOADER.get(moduleLoader);
                if (modules == null) {
                    modules = new HashSet<String>();
                    MODULES_BY_CLASS_LOADER.put(moduleLoader, modules);
                }
                modules.add(moduleName);
            }
        }
    }

    /**
     * Creates the plugin-first resource provider used only by generated plugin-mode modules.
     *
     * <p>Resources declared by the plugin remain backed by generated classes and synthetic IDs.
     * Supported names absent from the plugin may resolve through the initialized host package.
     * Normal AAR modules never call this method.</p>
    */
    public static X2cResourceProvider createPluginResourceProvider(
            Context context, X2cResourceProvider plugin) {
        requireInitialized(context);
        return new PluginFirstX2cResourceProvider(boundContext(), plugin);
    }

    /**
     * Called by generated normal-mode modules: values and drawables of a normal AAR stay in the host
     * resource table and are read with {@code context}'s configuration and theme.
     */
    public static X2cResourceProvider hostResourceProvider(Context context) {
        return new SystemX2cResourceProvider(context);
    }

    /** Clears cached host name lookups, for example after installing a dynamic feature split. */
    public static void invalidatePluginResourceCaches() {
        SystemX2cResourceProvider.clearIdentifierCache();
        synchronized (LOCK) {
            for (X2cResourceProvider provider : RESOURCE_PROVIDERS.values()) {
                if (provider instanceof PluginFirstX2cResourceProvider) {
                    ((PluginFirstX2cResourceProvider) provider).clearIdentifierCache();
                }
            }
        }
    }

    public static X2cResources resources(String moduleName) {
        try {
            return findResources(moduleName);
        } catch (RuntimeException failure) {
            return unavailable("X2C.resources", null, failure);
        }
    }

    /**
     * Handle returned when a module cannot be resolved: names resolve against the host resource
     * table when a Context is available, everything else behaves like a missing resource.
     */
    private static X2cResources unavailable(String api, Context context, Throwable failure) {
        X2cSafety.misuse(api, failure);
        Context usable = context == null ? applicationContext : context;
        return X2cResources.unavailable(
                usable == null ? null : new SystemX2cResourceProvider(usable), failure);
    }

    private static X2cResources findResources(String moduleName) {
        Objects.requireNonNull(moduleName, "moduleName");
        X2cResourceProvider provider;
        synchronized (LOCK) {
            provider = RESOURCE_PROVIDERS.get(moduleName);
        }
        if (provider == null) {
            throw new IllegalStateException(
                    "X2C module is not initialized: " + moduleName
                            + ". Call X2C.loadModule(context, moduleClassName, pluginClassLoader) first.");
        }
        return new X2cResources(moduleName, provider);
    }

    /** Returns a runtime-only facade backed entirely by the host Android resource table. */
    public static X2cResources resources(Context context) {
        requireInitialized(context);
        if (context == null) context = applicationContext;
        if (context == null) {
            return unavailable("X2C.resources", null, new NullPointerException("context"));
        }
        return X2cResources.system(SYSTEM_RESOURCE_MODULE + "/" + hostPackageName,
                new SystemX2cResourceProvider(context));
    }

    /**
     * Resolves a statically integrated module, initializing its generated registry on first use.
     *
     * <p>This is the normal AAR integration entry point. The generated module is loaded from the
     * application's regular ClassLoader; callers do not need to reference generated Java types.</p>
     */
    public static X2cResources resources(Context context, String moduleName) {
        try {
            ensureModuleInitialized(context, moduleName);
            return findResources(moduleName);
        } catch (RuntimeException | LinkageError failure) {
            return unavailable("X2C.resources", context, failure);
        }
    }

    /** Automatically discovers the module owning an anchor class using the initialized Context. */
    public static X2cResources resources(Class<?> anchorClass) {
        return resources(requireContext(), anchorClass);
    }

    /**
     * Automatically initializes and resolves the generated module that owns {@code anchorClass}.
     * This is the preferred entry point for normal AAR business code.
     */
    public static X2cResources resources(Context context, Class<?> anchorClass) {
        try {
            return findResources(context, anchorClass);
        } catch (RuntimeException | LinkageError failure) {
            return unavailable("X2C.resources", context, failure);
        }
    }

    private static X2cResources findResources(Context context, Class<?> anchorClass) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(anchorClass, "anchorClass");
        requireInitialized(context);
        if (!isPlugin(anchorClass) && !isHostClass(anchorClass)) {
            throw new IllegalStateException("Unknown code owner; register the plugin defining ClassLoader before use: " + anchorClass.getName());
        }
        String moduleName;
        synchronized (LOCK) {
            moduleName = MODULES_BY_ANCHOR.get(anchorClass);
        }
        if (SYSTEM_RESOURCE_MODULE.equals(moduleName)) {
            return resources(context);
        }
        if (moduleName == null) {
            moduleName = discoverModuleOrNull(context, anchorClass);
            if (moduleName == null) {
                ClassLoader anchorLoader = anchorClass.getClassLoader();
                if (!isPlugin(anchorClass)) {
                    synchronized (LOCK) {
                        MODULES_BY_ANCHOR.put(anchorClass, SYSTEM_RESOURCE_MODULE);
                    }
                    return resources(context);
                }
                throw new IllegalStateException(
                        "Cannot discover an X2C module for " + anchorClass.getName()
                                + " from ClassLoader " + anchorLoader
                                + ". Dynamic plugins must enable X2C code generation.");
            }
            synchronized (LOCK) {
                MODULES_BY_ANCHOR.put(anchorClass, moduleName);
            }
        }
        return findResources(moduleName);
    }

    /** Called by generated X2cModule classes. IDs are isolated by module name. */
    public static void registerLayout(String moduleName, int layoutId, LayoutFactory factory) {
        registerLayout(moduleName, null, layoutId, factory);
    }

    /** Called by new generated modules to support business APIs without direct R2 references. */
    public static void registerLayout(
            String moduleName, String layoutName, int layoutId, LayoutFactory factory) {
        Objects.requireNonNull(moduleName, "moduleName");
        Objects.requireNonNull(factory, "factory");
        if (layoutId == 0) {
            throw new IllegalArgumentException("layoutId must not be 0 for module " + moduleName);
        }
        synchronized (LOCK) {
            Map<String, RegisteredLayout> modules = LAYOUTS.get(layoutId);
            if (modules != null && modules.containsKey(moduleName)) {
                throw new IllegalStateException(String.format(
                        "Duplicate X2C layout 0x%08X in module %s", layoutId, moduleName));
            }
            String key = layoutName == null ? null : resourceKey(moduleName, layoutName);
            if (key != null && NAMED_LAYOUTS.containsKey(key)) {
                throw new IllegalStateException(
                        "Duplicate X2C layout @" + moduleName + ":layout/" + layoutName);
            }
            if (modules == null) {
                modules = new HashMap<String, RegisteredLayout>();
                LAYOUTS.put(layoutId, modules);
            }
            RegisteredLayout registered = new RegisteredLayout(moduleName, layoutName, factory);
            modules.put(moduleName, registered);
            if (layoutName != null) {
                NAMED_LAYOUTS.put(key, registered);
            }
        }
    }

    public static void unregisterModule(String moduleName) {
        if (moduleName == null) return;
        synchronized (LOCK) {
            Iterator<Map.Entry<Integer, Map<String, RegisteredLayout>>> iterator =
                    LAYOUTS.entrySet().iterator();
            while (iterator.hasNext()) {
                Map<String, RegisteredLayout> modules = iterator.next().getValue();
                modules.remove(moduleName);
                if (modules.isEmpty()) {
                    iterator.remove();
                }
            }
            Iterator<Map.Entry<String, RegisteredLayout>> names = NAMED_LAYOUTS.entrySet().iterator();
            while (names.hasNext()) {
                if (names.next().getValue().moduleName.equals(moduleName)) {
                    names.remove();
                }
            }
            RESOURCE_PROVIDERS.remove(moduleName);
            READY_MODULES.remove(moduleName);
            Iterator<Map.Entry<ClassLoader, Set<String>>> loaders =
                    MODULES_BY_CLASS_LOADER.entrySet().iterator();
            while (loaders.hasNext()) {
                Set<String> modules = loaders.next().getValue();
                modules.remove(moduleName);
                if (modules.isEmpty()) {
                    loaders.remove();
                }
            }
            Iterator<Map.Entry<Class<?>, String>> anchors =
                    MODULES_BY_ANCHOR.entrySet().iterator();
            while (anchors.hasNext()) {
                if (moduleName.equals(anchors.next().getValue())) {
                    anchors.remove();
                }
            }
        }
        X2cImages.unregisterModule(moduleName);
    }

    /** One of the three ways to address a generated layout. */
    private static final class LayoutKey {
        final String moduleName;
        final String layoutName;
        final int layoutId;
        final boolean byName;

        LayoutKey(String moduleName, int layoutId) {
            this.moduleName = moduleName;
            this.layoutName = null;
            this.layoutId = layoutId;
            this.byName = false;
        }

        LayoutKey(String moduleName, String layoutName) {
            this.moduleName = moduleName;
            this.layoutName = layoutName;
            this.layoutId = 0;
            this.byName = true;
        }

        RegisteredLayout require(Context context) {
            if (byName) return requireNamedLayout(context, moduleName, layoutName);
            if (moduleName != null) return requireModuleLayout(context, moduleName, layoutId);
            return requireLayout(layoutId);
        }

        @Override public String toString() {
            return byName ? layoutName : String.format("0x%08X", layoutId);
        }
    }

    /** Reports and throws when the layout does not exist; null only for a null name. */
    private static RegisteredLayout findLayout(Context context, LayoutKey key) {
        if (key.byName && key.layoutName == null) {
            X2cSafety.misuse("X2C layout lookup", "layoutName is null; an empty View is used");
            return null;
        }
        try {
            return key.require(context);
        } catch (RuntimeException missing) {
            throw X2cSafety.missingResource(key.moduleName, "layout", key.toString(), missing);
        }
    }

    public static void setContentView(Activity activity, int layoutId) {
        setGeneratedContentView(activity, new LayoutKey(null, layoutId));
    }

    /**
     * Sets a generated layout when the Activity owns an enabled X2C module, otherwise resolves the
     * name from the host Android resource table.
     */
    public static void setContentView(Activity activity, String layoutName) {
        if (activity == null) {
            X2cSafety.misuse("X2C.setContentView", "activity is null");
            return;
        }
        resources(activity, activity.getClass()).setContentView(activity, layoutName);
    }

    public static void setContentView(Activity activity, String moduleName, String layoutName) {
        setGeneratedContentView(
                activity, new LayoutKey(moduleName, layoutName));
    }

    public static void setContentView(Activity activity, String moduleName, int layoutId) {
        setGeneratedContentView(activity, new LayoutKey(moduleName, layoutId));
    }

    private static void setGeneratedContentView(Activity activity, LayoutKey key) {
        if (activity == null) {
            X2cSafety.misuse("X2C.setContentView", "activity is null");
            return;
        }
        RegisteredLayout registered = findLayout(activity, key);
        if (registered == null) {
            activity.setContentView(new FrameLayout(activity));
            return;
        }
        // Without a ViewGroup content root the layout keeps its own generic LayoutParams.
        View contentRoot = activity.getWindow().getDecorView().findViewById(android.R.id.content);
        View view = createView(activity, registered,
                contentRoot instanceof ViewGroup ? (ViewGroup) contentRoot : null);
        ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params == null) {
            activity.setContentView(view);
        } else {
            activity.setContentView(view, params);
        }
    }

    public static View inflate(Context context, int layoutId, ViewGroup parent) {
        return inflate(context, layoutId, parent, parent != null);
    }

    public static View inflate(Context context, int layoutId, ViewGroup parent, boolean attachToRoot) {
        return inflate(context, new LayoutKey(null, layoutId), parent, attachToRoot);
    }

    public static View inflate(
            Context context,
            String moduleName,
            String layoutName,
            ViewGroup parent,
            boolean attachToRoot) {
        return inflate(context, new LayoutKey(moduleName, layoutName),
                parent, attachToRoot);
    }

    public static View inflate(
            Context context, String moduleName, String layoutName, ViewGroup parent) {
        return inflate(context, moduleName, layoutName, parent, parent != null);
    }

    public static View inflate(
            Context context,
            String moduleName,
            int layoutId,
            ViewGroup parent,
            boolean attachToRoot) {
        return inflate(context, new LayoutKey(moduleName, layoutId), parent, attachToRoot);
    }

    public static View inflate(
            Context context, String moduleName, int layoutId, ViewGroup parent) {
        return inflate(context, moduleName, layoutId, parent, parent != null);
    }

    /** Null only when there is neither a Context nor a parent to take it from. */
    private static View inflate(
            Context context, LayoutKey key, ViewGroup parent, boolean attachToRoot) {
        Context usable = inflationContext(context, parent);
        if (usable == null) return null;
        if (attachToRoot && parent == null) {
            X2cSafety.misuse("X2C.inflate", "attachToRoot requires a parent; not attached");
        }
        RegisteredLayout registered = findLayout(usable, key);
        return attach(registered == null ? new FrameLayout(usable)
                : createView(usable, registered, parent), parent, attachToRoot);
    }

    private static Context inflationContext(Context context, ViewGroup parent) {
        if (context != null) return context;
        X2cSafety.misuse("X2C.inflate", "context is null");
        return parent == null ? null : parent.getContext();
    }

    /**
     * Matches {@link LayoutInflater#inflate(int, ViewGroup, boolean)}: when the new view is attached
     * the parent is returned, otherwise the inflated root view.
     */
    private static View attach(View view, ViewGroup parent, boolean attachToRoot) {
        if (parent != null && attachToRoot) {
            ViewGroup.LayoutParams params = view.getLayoutParams();
            if (params == null) {
                parent.addView(view);
            } else {
                parent.addView(view, params);
            }
            return parent;
        }
        return view;
    }

    public static View inflate(LayoutInflater inflater, int layoutId, ViewGroup parent) {
        return inflate(inflater, layoutId, parent, parent != null);
    }

    public static View inflate(
            LayoutInflater inflater, int layoutId, ViewGroup parent, boolean attachToRoot) {
        return inflate(inflater == null ? null : inflater.getContext(),
                layoutId, parent, attachToRoot);
    }

    public static View getView(Context context, int layoutId) {
        return getView(context, new LayoutKey(null, layoutId));
    }

    private static View getView(Context context, LayoutKey key) {
        Context usable = inflationContext(context, null);
        if (usable == null) return null;
        RegisteredLayout registered = findLayout(usable, key);
        return registered == null ? new FrameLayout(usable) : registered.factory.create(usable);
    }

    private static RegisteredLayout requireLayout(int layoutId) {
        Map<String, RegisteredLayout> modules;
        synchronized (LOCK) {
            Map<String, RegisteredLayout> registered = LAYOUTS.get(layoutId);
            modules = registered == null
                    ? null : new HashMap<String, RegisteredLayout>(registered);
        }
        if (modules == null || modules.isEmpty()) {
            throw new IllegalArgumentException(String.format(
                    "Unknown generated layout id: 0x%08X. Initialize its generated X2cModule first.",
                    layoutId));
        }
        if (modules.size() != 1) {
            throw new IllegalArgumentException(String.format(
                    "Ambiguous generated layout id 0x%08X belongs to modules %s. "
                            + "Use the module-name X2C overload.",
                    layoutId, modules.keySet()));
        }
        return modules.values().iterator().next();
    }

    public static View getView(Context context, String moduleName, String layoutName) {
        return getView(context, new LayoutKey(moduleName, layoutName));
    }

    private static RegisteredLayout requireNamedLayout(
            Context context, String moduleName, String layoutName) {
        Objects.requireNonNull(moduleName, "moduleName");
        Objects.requireNonNull(layoutName, "layoutName");
        ensureModuleInitialized(context, moduleName);
        RegisteredLayout registered;
        synchronized (LOCK) {
            registered = NAMED_LAYOUTS.get(resourceKey(moduleName, layoutName));
        }
        if (registered == null) {
            throw new IllegalArgumentException(
                    "Unknown generated layout @" + moduleName + ":layout/" + layoutName
                            + ". Initialize its generated X2cModule first.");
        }
        return registered;
    }

    public static View getView(Context context, String moduleName, int layoutId) {
        return getView(context, new LayoutKey(moduleName, layoutId));
    }

    private static RegisteredLayout requireModuleLayout(
            Context context, String moduleName, int layoutId) {
        Objects.requireNonNull(moduleName, "moduleName");
        ensureModuleInitialized(context, moduleName);
        RegisteredLayout registered;
        synchronized (LOCK) {
            Map<String, RegisteredLayout> modules = LAYOUTS.get(layoutId);
            registered = modules == null ? null : modules.get(moduleName);
        }
        if (registered == null) {
            throw new IllegalArgumentException(String.format(
                    "Unknown generated layout 0x%08X in module %s", layoutId, moduleName));
        }
        return registered;
    }

    private static View createView(
            Context context, RegisteredLayout registered, ViewGroup parent) {
        LayoutFactory factory = registered.factory;
        if (factory instanceof ParentAwareLayoutFactory) {
            return ((ParentAwareLayoutFactory) factory).create(context, parent);
        }
        return factory.create(context);
    }

    private static void ensureModuleInitialized(Context context, String moduleName) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(moduleName, "moduleName");
        requireInitialized(context);
        X2cResourceProvider registered;
        synchronized (LOCK) {
            if (READY_MODULES.contains(moduleName)) {
                return;
            }
            registered = RESOURCE_PROVIDERS.get(moduleName);
        }
        // A registered provider identifies the module's own (possibly plugin) ClassLoader. Its
        // generated init() is synchronized: while another thread is still registering layouts
        // and images this call waits, after a rolled-back failure it retries, and once complete
        // it returns immediately.
        ClassLoader loader = registered == null ? null : moduleClassLoader(registered);
        if (loader == null) {
            loader = context.getClassLoader();
        }
        if (loader == null) {
            loader = X2C.class.getClassLoader();
        }
        initModule(context, moduleName + ".X2cModule", loader);
        synchronized (LOCK) {
            if (!RESOURCE_PROVIDERS.containsKey(moduleName)) {
                throw new IllegalStateException(
                        "X2C module " + moduleName + " did not register after init(). If it was "
                                + "unregistered, load it again through a fresh ClassLoader; a "
                                + "generated module cannot re-register from the same ClassLoader.");
            }
            READY_MODULES.add(moduleName);
        }
    }

    private static ClassLoader moduleClassLoader(X2cResourceProvider provider) {
        return provider instanceof PluginFirstX2cResourceProvider
                ? ((PluginFirstX2cResourceProvider) provider).moduleClassLoader()
                : provider.getClass().getClassLoader();
    }

    private static Context applicationContext(Context context) {
        if (context instanceof Application) return context;
        Context application = context.getApplicationContext();
        return application == null ? context : application;
    }

    private static String discoverModuleOrNull(Context context, Class<?> anchorClass) {
        ClassLoader anchorLoader = anchorClass.getClassLoader();
        if (anchorLoader == null) {
            anchorLoader = requireHostClassLoader();
        }
        String packageName = packageName(anchorClass);
        while (!packageName.isEmpty()) {
            String bootstrapName = packageName + MODULE_BOOTSTRAP_SUFFIX;
            Class<?> bootstrap;
            try {
                bootstrap = anchorLoader.loadClass(bootstrapName);
            } catch (ClassNotFoundException ignored) {
                bootstrap = null;
            }
            // A plugin-first loader may fall back to a host class with the same package prefix.
            // It must never claim that host bootstrap as the plugin's module.
            if (bootstrap != null && (bootstrap.getClassLoader() == anchorLoader
                    || (!isPlugin(anchorClass) && isHostClass(bootstrap)))) {
                return initializeBootstrap(context, anchorClass, bootstrap);
            }
            int separator = packageName.lastIndexOf('.');
            packageName = separator < 0 ? "" : packageName.substring(0, separator);
        }

        return null;
    }

    static void setSystemContentView(Activity activity, String layoutName) {
        if (activity == null) {
            X2cSafety.misuse("X2C.setContentView", "activity is null");
            return;
        }
        int layoutId = findSystemLayout(activity, layoutName);
        if (layoutId == 0) activity.setContentView(new FrameLayout(activity));
        else activity.setContentView(layoutId);
    }

    static View getSystemView(Context context, String layoutName) {
        return inflateSystem(context, layoutName, null, false);
    }

    static View inflateSystem(
            Context context, String layoutName, ViewGroup parent, boolean attachToRoot) {
        Context usable = inflationContext(context, parent);
        if (usable == null) return null;
        if (attachToRoot && parent == null) {
            X2cSafety.misuse("X2C.inflate", "attachToRoot requires a parent; not attached");
            attachToRoot = false;
        }
        int layoutId = findSystemLayout(usable, layoutName);
        return layoutId == 0 ? attach(new FrameLayout(usable), parent, attachToRoot)
                : LayoutInflater.from(usable).inflate(layoutId, parent, attachToRoot);
    }

    /** Reports and throws when the host has no such layout; 0 only for a null name. */
    private static int findSystemLayout(Context context, String name) {
        requireInitialized(context);
        if (name == null) {
            X2cSafety.misuse("X2C layout lookup", "layoutName is null; an empty View is used");
            return 0;
        }
        SystemX2cResourceProvider provider = systemResourceProvider;
        if (provider == null) provider = new SystemX2cResourceProvider(context);
        try {
            return provider.getIdentifier("layout", name);
        } catch (RuntimeException missing) {
            throw X2cSafety.missingResource(SYSTEM_RESOURCE_MODULE, "layout", name, missing);
        }
    }

    private static String initializeBootstrap(
            Context context, Class<?> anchorClass, Class<?> bootstrap) {
        try {
            Method initialize = bootstrap.getMethod("initialize", Context.class);
            Object result = initialize.invoke(null, context);
            if (!(result instanceof String) || ((String) result).trim().isEmpty()) {
                throw new IllegalStateException(
                        "Generated X2C bootstrap returned an invalid module name: "
                                + bootstrap.getName());
            }
            String moduleName = (String) result;
            ClassLoader loader = bootstrap.getClassLoader();
            Set<String> registered = modulesFor(loader);
            if (!registered.contains(moduleName)) {
                throw new IllegalStateException(
                        "Generated X2C bootstrap " + bootstrap.getName() + " returned "
                                + moduleName + " but registered " + registered);
            }
            return moduleName;
        } catch (NoSuchMethodException error) {
            throw new IllegalStateException(
                    "Generated X2C bootstrap has no initialize(Context): "
                            + bootstrap.getName(), error);
        } catch (IllegalAccessException error) {
            throw new IllegalStateException(
                    "Cannot access generated X2C bootstrap: " + bootstrap.getName(), error);
        } catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IllegalStateException(
                    "Generated X2C bootstrap initialization failed for "
                            + anchorClass.getName(), cause);
        }
    }

    private static Set<String> modulesFor(ClassLoader loader) {
        synchronized (LOCK) {
            Set<String> registered = MODULES_BY_CLASS_LOADER.get(loader);
            return registered == null
                    ? new HashSet<String>() : new HashSet<String>(registered);
        }
    }

    private static String packageName(Class<?> type) {
        String name = type.getName();
        int separator = name.lastIndexOf('.');
        if (separator <= 0) {
            throw new IllegalArgumentException(
                    "X2C anchor class must belong to a named package: " + name);
        }
        return name.substring(0, separator);
    }

    private static String moduleName(String moduleClassName) {
        Objects.requireNonNull(moduleClassName, "moduleClassName");
        String suffix = ".X2cModule";
        if (!moduleClassName.endsWith(suffix) || moduleClassName.length() == suffix.length()) {
            throw new IllegalArgumentException(
                    "Generated module class must end with .X2cModule: " + moduleClassName);
        }
        return moduleClassName.substring(0, moduleClassName.length() - suffix.length());
    }

    private static String resourceKey(String moduleName, String resourceName) {
        return moduleName + '\u0000' + resourceName;
    }

    private static final class RegisteredLayout {
        final String moduleName;
        final String layoutName;
        final LayoutFactory factory;

        RegisteredLayout(String moduleName, String layoutName, LayoutFactory factory) {
            this.moduleName = moduleName;
            this.layoutName = layoutName;
            this.factory = factory;
        }
    }
}
