package dev.x2c.fixture.consumer;

import android.app.Application;
import android.util.Log;
import dev.x2c.runtime.PluginHostConfig;
import dev.x2c.runtime.X2C;
import dev.x2c.plugin.runtime.X2cRouter;
import dev.x2c.runtime.X2cImages;

/** Installs the dynamic payload before any Activity can be instantiated. */
public final class HostApplication extends Application {
    private static final String TAG = "X2cPluginHost";
    private static volatile Throwable pluginFailure;

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            X2C.init(
                    this,
                    PluginHostConfig.builder()
                            .defaultActivityTheme(R.style.HostPluginDefault)
                            .activityTheme(
                                    "layout.showcase.light.v1",
                                    "@style/HostPluginLayoutShowcase")
                            .activityTheme(
                                    "video.home.light.v1",
                                    R.style.HostPluginVideo)
                            .activityTheme(
                                    "component.translucent.v1",
                                    R.style.HostPluginTranslucent)
                            .build());
            X2cImages.setLoader(new VerifiedHttpImageLoader());
            // Host pages that plugins may open by route (x2c://host/...).
            X2cRouter.registerHostRoute("/home", MainActivity.class);
            X2cRouter.registerHostRoute("/normal", dev.x2c.fixture.normal.NormalDemoActivity.class);
            // Server-driven delivery: plugins become loadable once the configuration result arrives.
            DynamicLibraryLoader.start(this);
        } catch (Throwable error) {
            pluginFailure = error;
            Log.e(TAG, "Dynamic plugin installation failed", error);
        }
    }

    public static Throwable getPluginFailure() {
        return pluginFailure;
    }
}
