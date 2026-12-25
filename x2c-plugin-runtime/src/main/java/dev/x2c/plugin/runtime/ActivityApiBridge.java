package dev.x2c.plugin.runtime;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.drawable.Drawable;
import android.media.session.MediaController;
import android.net.Uri;
import android.os.Build;
import android.view.View;
import java.util.Objects;

/** Receiver-aware bridge for final Activity APIs used by transformed plugin bytecode. */
public final class ActivityApiBridge {
    private ActivityApiBridge() {}

    private static Activity target(Activity receiver) {
        Activity activity = Objects.requireNonNull(receiver, "activity");
        return activity instanceof PluginActivity
                ? ((PluginActivity) activity).getContainerActivity()
                : activity;
    }

    /**
     * Receiver for Activity APIs that the transformer redirects to the host container: the
     * container for a plugin Activity, otherwise the Activity itself.
     */
    public static Activity redirectTarget(Activity receiver) {
        return target(receiver);
    }

    /** Activity argument of a platform service; unlike a receiver it may be null. */
    public static Activity platformArgument(Activity argument) {
        return argument == null ? null : target(argument);
    }

    /**
     * Guard for unsupported Activity APIs called through a framework-typed {@code Activity}
     * reference, typically inside a shared utility. Host Activities pass through unchanged. For a
     * plugin delegate the call is reported and runs on the host container: the delegate has no
     * framework state, and the real Activity is the only instance that can serve the API.
     */
    public static Activity requireFrameworkActivity(Activity receiver, String api) {
        Activity activity = Objects.requireNonNull(receiver, "activity");
        if (activity instanceof PluginActivity) {
            dev.x2c.runtime.X2cMonitor.report(dev.x2c.runtime.X2cEvent
                    .builder("x2c.activity.unsupported_api")
                    .failure(dev.x2c.runtime.X2cEvent.ErrorCodes.UNSUPPORTED_ACTIVITY_API, null)
                    .plugin(((PluginActivity) activity).pluginIdOrNull(), 0L)
                    .attribute("api", api)
                    .attribute("activity", activity.getClass().getName()));
            return target(activity);
        }
        return activity;
    }

    public static Application getApplication(Activity receiver) {
        return receiver instanceof PluginActivity
                ? ((PluginActivity) receiver).getPluginApplication() : receiver.getApplication();
    }

    public static boolean isChild(Activity receiver) {
        return target(receiver).isChild();
    }

    public static Activity getParent(Activity receiver) {
        return target(receiver).getParent();
    }

    @SuppressWarnings("deprecation")
    public static Cursor managedQuery(
            Activity receiver,
            Uri uri,
            String[] projection,
            String selection,
            String[] selectionArgs,
            String sortOrder) {
        return target(receiver).managedQuery(
                uri, projection, selection, selectionArgs, sortOrder);
    }

    public static void setResult(Activity receiver, int resultCode) {
        target(receiver).setResult(resultCode);
    }

    public static void setResult(Activity receiver, int resultCode, Intent data) {
        target(receiver).setResult(resultCode, data);
    }

    public static boolean requestWindowFeature(Activity receiver, int featureId) {
        return target(receiver).requestWindowFeature(featureId);
    }

    public static CharSequence getTitle(Activity receiver) {
        return target(receiver).getTitle();
    }

    @SuppressWarnings("deprecation")
    public static int getTitleColor(Activity receiver) {
        return target(receiver).getTitleColor();
    }

    public static void runOnUiThread(Activity receiver, Runnable action) {
        target(receiver).runOnUiThread(action);
    }

    public static void setVolumeControlStream(Activity receiver, int streamType) {
        target(receiver).setVolumeControlStream(streamType);
    }

    public static int getVolumeControlStream(Activity receiver) {
        return target(receiver).getVolumeControlStream();
    }

    public static void setMediaController(Activity receiver, MediaController controller) {
        target(receiver).setMediaController(controller);
    }

    public static MediaController getMediaController(Activity receiver) {
        return target(receiver).getMediaController();
    }

    public static void requestPermissions(
            Activity receiver, String[] permissions, int requestCode) {
        if (receiver instanceof PluginActivity) {
            ((PluginActivity) receiver).requestPluginPermissions(permissions, requestCode);
            return;
        }
        if (Build.VERSION.SDK_INT < 23) {
            dev.x2c.runtime.X2cSafety.misuse("Activity.requestPermissions",
                    "Not available before Android API 23; permissions are granted at install time");
            return;
        }
        target(receiver).requestPermissions(permissions, requestCode);
    }

    public static <T extends View> T requireViewById(Activity receiver, int id) {
        T view = target(receiver).findViewById(id);
        if (view == null) {
            throw new IllegalArgumentException("ID does not reference a View inside this Activity");
        }
        return view;
    }

    public static void setDefaultKeyMode(Activity receiver, int mode) {
        target(receiver).setDefaultKeyMode(mode);
    }

    public static void setFeatureDrawableResource(
            Activity receiver, int featureId, int resId) {
        target(receiver).setFeatureDrawableResource(featureId, resId);
    }

    public static void setFeatureDrawableUri(Activity receiver, int featureId, Uri uri) {
        target(receiver).setFeatureDrawableUri(featureId, uri);
    }

    public static void setFeatureDrawable(
            Activity receiver, int featureId, Drawable drawable) {
        target(receiver).setFeatureDrawable(featureId, drawable);
    }

    public static void setFeatureDrawableAlpha(
            Activity receiver, int featureId, int alpha) {
        target(receiver).setFeatureDrawableAlpha(featureId, alpha);
    }

    public static void setProgressBarVisibility(Activity receiver, boolean visible) {
        target(receiver).setProgressBarVisibility(visible);
    }

    public static void setProgressBarIndeterminateVisibility(
            Activity receiver, boolean visible) {
        target(receiver).setProgressBarIndeterminateVisibility(visible);
    }

    public static void setProgressBarIndeterminate(
            Activity receiver, boolean indeterminate) {
        target(receiver).setProgressBarIndeterminate(indeterminate);
    }

    public static void setProgress(Activity receiver, int progress) {
        target(receiver).setProgress(progress);
    }

    public static void setSecondaryProgress(Activity receiver, int progress) {
        target(receiver).setSecondaryProgress(progress);
    }
}
