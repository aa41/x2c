package dev.x2c.plugin.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.view.LayoutInflater;
import android.widget.ImageView;
import dev.x2c.runtime.ImageAsset;
import dev.x2c.runtime.ImageLoadAdapter;
import dev.x2c.runtime.PluginThemeRegistry;
import dev.x2c.runtime.X2C;
import dev.x2c.runtime.X2cEvent.ErrorCodes;
import dev.x2c.runtime.X2cQuantity;
import dev.x2c.runtime.X2cResources;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.Test;

/** The same business code must behave alike as a delivered plugin and as a normal AAR. */
public final class ModeParityTest {
    @Test public void pluginActivityHandsOutInflatersBoundToItself() {
        Page page = attachedPage(new Intent());
        LayoutInflater inflater = page.getLayoutInflater();
        // Views take their Context from the inflater; the container cannot route plugin Intents.
        assertSame(page, inflater.getContext());
        assertSame(inflater, page.getSystemService(Context.LAYOUT_INFLATER_SERVICE));
        assertSame("a factory set by the page must stay effective",
                inflater, page.getLayoutInflater());
    }

    @Test public void newIntentDoesNotReplaceTheLaunchIntent() {
        Intent launch = new Intent();
        Page page = attachedPage(launch);
        Intent next = new Intent();
        page.performNewIntent(next);
        assertSame(next, page.received);
        assertSame("only setIntent() replaces it, as on a native Activity",
                launch, page.getIntent());
        page.setIntent(next);
        assertSame(next, page.getIntent());
    }

    @Test public void frameworkActivityIsTheContainerOrTheActivityItself() {
        Page page = attachedPage(new Intent());
        assertSame(page.getContainerActivity(), X2C.frameworkActivity(page));
        assertNotSame(page, X2C.frameworkActivity(page));
        Activity host = new Activity();
        assertSame(host, X2C.frameworkActivity(host));
        Page detached = new Page();
        assertSame("reported, not thrown", detached, X2C.frameworkActivity(detached));
    }

    @Test public void bundledModulesUseTheSameRoutesWithoutDelivery() {
        String home = "x2c://sample.bundled";
        assertFalse(X2cRouter.canOpen(home));
        assertEquals(ErrorCodes.NOT_CONFIGURED, outcomeOf(home + "/detail"));

        X2cRouter.registerBundledRoute("sample.bundled", "", Activity.class);
        X2cRouter.registerBundledRoute("sample.bundled", "/detail/", Page.class);
        assertTrue(X2cRouter.canOpen(home));
        assertTrue(X2cRouter.canOpen(home + "/"));
        assertTrue(X2cRouter.canOpen(home + "/detail?id=1"));
        assertFalse(X2cRouter.canOpen(home + "/missing"));
        assertEquals("a bundled module never asks for a delivered plugin",
                ErrorCodes.ROUTE_NOT_FOUND, outcomeOf(home + "/missing"));
        assertEquals(ErrorCodes.NOT_CONFIGURED, outcomeOf("x2c://sample.other"));

        for (String invalid : new String[] {null, "", "host", "a/b", "a?b"}) {
            X2cRouter.registerBundledRoute(invalid, "/x", Activity.class);
        }
        assertFalse("host pages have their own registration", X2cRouter.canOpen("x2c://host/x"));
        assertFalse(X2cRouter.canOpen("x2c://a/x"));
        assertFalse(X2cRouter.canOpen("not a route"));
    }

    @Test public void routesWorkInAHostWithoutThePluginRuntime() {
        X2cRouter.setPluginBackend(null);
        try {
            X2cRouter.registerBundledRoute("sample.normal", "/home", Activity.class);
            assertTrue(X2cRouter.canOpen("x2c://sample.normal/home"));
            assertEquals("opened", outcomeOf("x2c://sample.normal/home"));
            assertFalse(X2cRouter.canOpen("x2c://sample.delivered/home"));
            assertEquals(ErrorCodes.NOT_CONFIGURED, outcomeOf("x2c://sample.delivered/home"));
        } finally {
            DeliveredPluginRoutes.register();
        }
    }

    @Test public void theRouterReportsWhatTheBackendAnswers() {
        final String[] answers = new String[2];
        final RuntimeException[] rejected = new RuntimeException[1];
        final List<String> launched = new ArrayList<String>();
        X2cRouter.setPluginBackend(new PluginRouteBackend() {
            @Override public boolean canOpen(String pluginId, String path) {
                return path.equals("/home");
            }

            @Override public void prepare(String pluginId, long waitMs, Callback callback) {
                if (answers[0] == null) callback.onReady();
                else callback.onFailed(answers[0], null);
            }

            @Override public String launch(Context context, String pluginId, String path,
                    Intent intent, int requestCode, android.os.Bundle activityOptions) {
                launched.add(pluginId + path + requestCode);
                if (rejected[0] != null) throw rejected[0];
                return answers[1];
            }
        });
        try {
            String home = "x2c://sample.delivered/home";
            assertTrue(X2cRouter.canOpen(home));
            assertFalse(X2cRouter.canOpen("x2c://sample.delivered/other"));
            assertEquals("opened", outcomeOf(home));
            assertEquals(Arrays.asList("sample.delivered/home-1"), launched);
            answers[1] = ErrorCodes.ROUTE_NOT_FOUND;
            assertEquals(ErrorCodes.ROUTE_NOT_FOUND, outcomeOf(home));
            rejected[0] = new IllegalStateException("destroyed");
            assertEquals(ErrorCodes.ROUTE_LAUNCH_FAILED, outcomeOf(home));
            answers[0] = ErrorCodes.PLUGIN_CRASH_BLOCKED;
            assertEquals(ErrorCodes.PLUGIN_CRASH_BLOCKED, outcomeOf(home));
            assertEquals("a failed preparation launches nothing", 3, launched.size());
        } finally {
            DeliveredPluginRoutes.register();
        }
    }

    @Test public void aMissingImageFailsTheRequestInsteadOfThrowing() {
        final List<String> failed = new ArrayList<String>();
        X2cResources resources = X2C.resources((Context) new HostApplication());
        resources.loadImage(new ImageView(null), "typo", new ImageLoadAdapter() {
            @Override public void onStart(ImageAsset asset) {
                throw new AssertionError("nothing was started");
            }

            @Override public void onFailure(ImageAsset asset, Throwable error) {
                failed.add(asset.name);
            }
        });
        assertEquals(Arrays.asList("typo"), failed);
    }

    @Test public void pluralCategoriesFollowTheLocale() {
        assertEquals(X2cQuantity.ONE, X2cQuantity.forCount(Locale.ENGLISH, 1));
        assertEquals(X2cQuantity.OTHER, X2cQuantity.forCount(Locale.ENGLISH, 0));
        assertEquals(X2cQuantity.OTHER, X2cQuantity.forCount(Locale.ENGLISH, 5));
        assertEquals(X2cQuantity.OTHER, X2cQuantity.forCount(Locale.CHINESE, 1));
    }

    @Test public void pagesWithoutAThemeKeyWorkWithoutAHostDefault() {
        PluginThemeRegistry.offerBuiltInStyles(11, 12);
        try {
            assertEquals(11, PluginThemeRegistry.resolveActivityTheme("", "Page", false));
            assertEquals(12, PluginThemeRegistry.resolveActivityTheme("", "Page", true));
            PluginThemeRegistry.requireRegisteredStyle(11, false);
            for (Runnable rejected : new Runnable[] {
                    () -> PluginThemeRegistry.resolveActivityTheme("shop.v1", "Page", false),
                    () -> PluginThemeRegistry.requireRegisteredStyle(12, false),
                    () -> PluginThemeRegistry.requireRegisteredStyle(0, false)}) {
                try {
                    rejected.run();
                } catch (RuntimeException expected) {
                    continue;
                }
                throw new AssertionError("must stay rejected");
            }
        } finally {
            PluginThemeRegistry.offerBuiltInStyles(0, 0);
        }
    }

    private static String outcomeOf(String uri) {
        final List<String> codes = new ArrayList<String>();
        X2cRouter.open(new HostApplication(), uri, null, new X2cRouter.Callback() {
            @Override public void onOpened(X2cRouter.Request request) {
                codes.add("opened");
            }

            @Override public void onFailed(
                    X2cRouter.Request request, String errorCode, Throwable error) {
                codes.add(errorCode);
            }
        });
        assertEquals(1, codes.size());
        return codes.get(0);
    }

    private static Page attachedPage(Intent intent) {
        Page page = new Page();
        page.attachPlugin(new Container(), "sample.plugin", Page.class.getName(), intent);
        return page;
    }

    private static final class Page extends PluginActivity {
        Intent received;

        @Override protected void onNewIntent(Intent intent) {
            received = intent;
        }
    }

    private static final class Container extends PluginContainerActivity {
        @Override boolean isTranslucentContainer() {
            return false;
        }

        @Override public LayoutInflater getLayoutInflater() {
            return new Inflater(this);
        }
    }

    /** The no-op framework LayoutInflater keeps no Context. */
    private static final class Inflater extends LayoutInflater {
        private final Context context;

        Inflater(Context context) {
            super(context);
            this.context = context;
        }

        @Override public Context getContext() {
            return context;
        }

        @Override public LayoutInflater cloneInContext(Context newContext) {
            return new Inflater(newContext);
        }
    }

    private static final class HostApplication extends Application {
        private final Resources resources = new Resources(null, null, null);

        @Override public Context getApplicationContext() { return this; }
        @Override public ClassLoader getClassLoader() { return getClass().getClassLoader(); }
        @Override public String getPackageName() { return "sample.host"; }
        @Override public Resources getResources() { return resources; }
    }
}
