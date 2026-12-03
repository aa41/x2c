package dev.x2c.fixture.secondary;

import android.annotation.TargetApi;
import android.app.Activity;
import android.os.Build;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * In-screen back handling that also works with predictive back. Apps targeting Android 16 no longer
 * receive onBackPressed() or KEYCODE_BACK on Android 16+ devices, so a screen with internal back
 * state registers an OnBackInvokedCallback while that state is active. In a plugin Activity,
 * getOnBackInvokedDispatcher() is redirected to the host container by the X2C transformer.
 */
final class InternalBack {
    private final Activity activity;
    private final Runnable action;
    private Object callback;

    InternalBack(Activity activity, Runnable action) {
        this.activity = activity;
        this.action = action;
    }

    /** Enable while the screen should consume back itself; disabled back finishes normally. */
    void setEnabled(boolean enabled) {
        if (Build.VERSION.SDK_INT < 33 || enabled == (callback != null)) return;
        if (enabled) {
            callback = Api33.register(activity, action);
        } else {
            Api33.unregister(activity, callback);
            callback = null;
        }
    }

    @TargetApi(33)
    private static final class Api33 {
        static Object register(Activity activity, Runnable action) {
            OnBackInvokedCallback callback = action::run;
            activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
            return callback;
        }

        static void unregister(Activity activity, Object callback) {
            activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                    (OnBackInvokedCallback) callback);
        }
    }
}
