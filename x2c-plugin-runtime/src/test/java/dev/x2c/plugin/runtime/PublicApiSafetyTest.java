package dev.x2c.plugin.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.res.Resources;
import android.view.View;
import android.widget.TextView;
import dev.x2c.plugin.loader.PluginException;
import dev.x2c.plugin.loader.PluginRepository;
import dev.x2c.plugin.loader.PluginSignatureVerifier;
import dev.x2c.plugin.loader.PluginSpec;
import dev.x2c.plugin.loader.SignedPluginInstaller;
import dev.x2c.runtime.PluginHostConfig;
import dev.x2c.runtime.X2C;
import dev.x2c.runtime.X2cActivityLifecycle;
import dev.x2c.runtime.X2cEvent;
import dev.x2c.runtime.X2cImages;
import dev.x2c.runtime.X2cMonitor;
import dev.x2c.runtime.X2cResources;
import dev.x2c.runtime.X2cSafety;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/**
 * No public entry point may crash the host for incorrect use: every method is called with null, zero
 * and false, before and after X2C.init. A new public method is covered automatically.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING) // X2C binds once per process: "a" runs before "b".
public final class PublicApiSafetyTest {
    /**
     * Called by generated code only. They must fail so that loading a plugin fails as a whole; the
     * public entry points that reach them contain the failure.
     */
    private static final Set<String> GENERATED_ONLY = new HashSet<String>(Arrays.asList(
            "X2C.registerResourceProvider", "X2C.registerLayout", "X2C.createPluginResourceProvider",
            "X2C.createPluginClassLoader", "X2C.hostResourceProvider", "X2cImages.register"));
    /** Returns a File-backed store; there is nothing safe to return without a Context. */
    private static final Set<String> LOW_LEVEL = new HashSet<String>(Arrays.asList(
            "SignedPluginInstaller.store"));

    private static final List<X2cEvent> EVENTS = new ArrayList<X2cEvent>();

    @Test public void a_nothingCrashesBeforeInit() throws Exception {
        assertFalse(X2C.isInitialized());
        sweepEverything("before init");
        assertFalse("null arguments must not bind X2C", X2C.isInitialized());

        // Reported before any listener existed, delivered to the first one.
        X2cMonitor.addListener(EVENTS::add);
        assertTrue(EVENTS.toString(), hasMisuse("X2cPluginManager.get"));

        assertFalse(X2cPluginManager.isInitialized());
        X2cPluginManager standIn = X2cPluginManager.get();
        assertFalse(standIn.isLoadable("p"));
        assertFalse(standIn.isConfigured());
        assertTrue(standIn.applyTimeoutFallback().isEmpty());
        try {
            standIn.load("p");
            throw new AssertionError("a stand-in cannot load");
        } catch (PluginException expected) {
            assertEquals(X2cEvent.ErrorCodes.NOT_CONFIGURED, expected.errorCode);
        }

        X2cResources resources = X2C.resources(PublicApiSafetyTest.class);
        assertFalse(resources.isAvailable());
        assertEquals("", resources.getString("anything"));
        assertEquals(0, resources.id("anything"));
        assertEquals(0, resources.getStringArray("anything").length);
    }

    @Test public void b_useBeforeInitBindsAndTheHostInitStillWins() throws Exception {
        HostApplication application = new HostApplication();
        // The branch that calls init was not taken, but a Context is at hand.
        assertNotNull(X2C.resources((Context) application));
        assertTrue(X2C.isInitialized());
        assertSame(application, X2C.hostApplication());
        assertTrue(hasMisuse("X2C.requireInitialized"));

        HostApplication real = new HostApplication();
        X2C.init(real, PluginHostConfig.builder().build());
        assertSame("the host's own init replaces the automatic binding",
                real, X2C.hostApplication());
        X2C.init(new HostApplication());
        assertSame("a second Application is ignored", real, X2C.hostApplication());

        sweepEverything("after init");
    }

    /** Unlike misuse, a wrong name must never be papered over with an invented value. */
    @Test public void c_missingNamesAreReportedAndThrow() {
        final X2cResources resources = X2C.resources((Context) new HostApplication());
        final View root = new View(null);
        for (Runnable lookup : new Runnable[] {
                () -> resources.getString("typo"),
                () -> resources.getBoolean("typo"),
                () -> resources.getDrawable(null, "typo"),
                () -> resources.layout("typo"),
                () -> resources.image("typo"),
                () -> resources.requireView(root, "typo", TextView.class),
                () -> X2C.inflate(new HostApplication(), "sample.module", "typo", null, false)}) {
            try {
                lookup.run();
            } catch (RuntimeException expected) {
                continue;
            }
            throw new AssertionError("a missing name must not be replaced by a value");
        }
        Set<String> missing = new HashSet<String>();
        for (X2cEvent event : EVENTS) {
            if (X2cEvent.ErrorCodes.RESOURCE_MISSING.equals(event.errorCode)) {
                missing.add(event.attributes.get("type"));
            }
        }
        assertEquals(new HashSet<String>(
                Arrays.asList("string", "bool", "drawable", "layout", "id")), missing);

        // A null name is misuse, not a wrong name.
        assertEquals("", resources.getString(null));
        assertNull(resources.requireView(null, "typo", TextView.class));
    }

    @Test public void d_invalidPolicyValuesKeepTheDefaults() {
        PluginRepository.Config config = PluginRepository.Config.builder(null, 0L)
                .maxAttempts(0).connectTimeoutMs(-1).diskQuotaBytes(0L).crashGuard(-1, 0L)
                .downloader(null).build();
        assertNotNull(config);
        // Without a publisher key every payload is rejected instead of being trusted.
        PluginRepository repository = new PluginRepository(new java.io.File("unused"), config);
        assertFalse(repository.isActive("p"));
    }

    private static void sweepEverything(String stage) throws Exception {
        List<String> failures = new ArrayList<String>();
        for (Class<?> facade : new Class<?>[] {
                X2C.class, X2cActivityLifecycle.class, X2cImages.class, X2cMonitor.class,
                X2cSafety.class, X2cEvent.class, X2cRouter.class, X2cPluginManager.class,
                PluginActivityManager.class, PluginServiceManager.class,
                PluginReceiverManager.class, PluginProviderManager.class,
                PluginComponentManager.class, SignedPluginInstaller.class,
                PluginSpec.class, PluginSignatureVerifier.class}) {
            sweep(facade, null, failures);
        }
        sweep(X2cResources.class, X2C.resources((String) null), failures);
        sweep(X2cPluginManager.class, X2cPluginManager.get(), failures);
        sweep(PluginHostConfig.Builder.class, PluginHostConfig.builder(), failures);
        sweep(X2cEvent.Builder.class, X2cEvent.builder(null), failures);
        sweep(X2cRouter.Options.Builder.class, X2cRouter.Options.builder(), failures);
        sweep(PluginRepository.Config.Builder.class,
                PluginRepository.Config.builder(null, 0L), failures);
        assertTrue(stage + ": " + failures, failures.isEmpty());
    }

    private static void sweep(Class<?> type, Object instance, List<String> failures)
            throws Exception {
        int called = 0;
        for (Method method : type.getDeclaredMethods()) {
            String name = type.getSimpleName() + '.' + method.getName();
            if (!Modifier.isPublic(method.getModifiers()) || method.isSynthetic()
                    || Modifier.isStatic(method.getModifiers()) != (instance == null)
                    || GENERATED_ONLY.contains(name) || LOW_LEVEL.contains(name)) {
                continue;
            }
            Object[] arguments = new Object[method.getParameterTypes().length];
            for (int index = 0; index < arguments.length; index++) {
                arguments[index] = emptyValue(method.getParameterTypes()[index]);
            }
            called++;
            try {
                method.invoke(instance, arguments);
            } catch (InvocationTargetException error) {
                // A checked exception is part of the signature; the compiler makes callers handle it.
                Throwable cause = error.getCause();
                if (cause instanceof RuntimeException || cause instanceof Error) {
                    failures.add(name + Arrays.toString(method.getParameterTypes()) + " -> " + cause
                            + " at " + cause.getStackTrace()[0]);
                }
            }
        }
        assertTrue(type + " exposes nothing to sweep", called > 0);
    }

    private static Object emptyValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        return null;
    }

    private static boolean hasMisuse(String api) {
        for (X2cEvent event : EVENTS) {
            if (X2cEvent.ErrorCodes.API_MISUSE.equals(event.errorCode)
                    && api.equals(event.attributes.get("api"))) {
                return true;
            }
        }
        return false;
    }

    private static final class HostApplication extends Application {
        // No-op framework implementation: getIdentifier() returns 0 for every name.
        private final Resources resources = new Resources(null, null, null);

        @Override public Context getApplicationContext() { return this; }
        @Override public ClassLoader getClassLoader() { return getClass().getClassLoader(); }
        @Override public String getPackageName() { return "sample.host"; }
        @Override public Resources getResources() { return resources; }
    }
}
