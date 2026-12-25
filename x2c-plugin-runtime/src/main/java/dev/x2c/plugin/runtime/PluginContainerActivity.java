package dev.x2c.plugin.runtime;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Bundle;
import android.util.Log;
import android.view.ContextMenu;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import dev.x2c.runtime.PluginThemeRegistry;
import dev.x2c.runtime.X2cActivityLifecycle;

/** Real framework Activity that owns the Window and forwards lifecycle to one plugin delegate. */
@SuppressLint("MissingSuperCall") // The plugin root calls the matching superOn* method exactly once.
public abstract class PluginContainerActivity extends Activity
        implements X2cActivityLifecycle.ActivitySource {
    private static final String TAG = "X2cPluginContainer";
    private PluginActivity pluginActivity;
    /** Delegate's declared PluginConfigChange mask; only used by config-handling containers. */
    private int pluginConfigChanges;
    private Configuration lastConfiguration;
    private boolean pluginThemeActive;
    private int pluginThemeId;
    private Resources.Theme bootstrapTheme;
    /** Owned by PluginActivityManager: this instance is counted as a live user of its slot. */
    boolean slotCounted;
    /** Page whose crash-guard window this instance opened and has not closed yet. */
    private String guardedPlugin;
    private String guardedPage;

    @Override protected void onCreate(Bundle savedInstanceState) {
        PluginActivity delegate;
        guardedPlugin = PluginActivityManager.pluginIdOrNull(getIntent());
        guardedPage = PluginActivityManager.targetOrNull(getIntent());
        try {
            if (X2cPluginManager.isPageBlocked(guardedPlugin, guardedPage)) {
                throw new IllegalStateException(
                        "Plugin page is refused after consecutive crashes: " + guardedPage);
            }
            X2cPluginManager.pageStarting(guardedPlugin, guardedPage);
            activatePluginTheme(PluginActivityManager.resolveActivityTheme(
                    getIntent(), isTranslucentContainer()));
            delegate = PluginActivityManager.createDelegate(this, getIntent());
        } catch (RuntimeException | LinkageError unavailable) {
            // The framework recreates containers from Recents or after process death. If the
            // plugin is not installed (yet), or an upgrade removed/changed this Activity, crashing
            // here would crash again on every restore. Close the stale container instead.
            Log.e(TAG, "Cannot restore plugin Activity; finishing " + getClass().getName(),
                    unavailable);
            dev.x2c.runtime.X2cMonitor.report(dev.x2c.runtime.X2cEvent
                    .builder("x2c.plugin.container.restore")
                    .failure(dev.x2c.runtime.X2cEvent.ErrorCodes.CONTAINER_RESTORE_FAILED,
                            unavailable)
                    .plugin(PluginActivityManager.pluginIdOrNull(getIntent()), 0L)
                    .attribute("container", getClass().getName()));
            pageEnded(false);
            super.onCreate(null);
            finish();
            return;
        }
        pluginActivity = delegate;
        lastConfiguration = new Configuration(getResources().getConfiguration());
        X2cActivityLifecycle.dispatchPluginActivityPreCreated(this, savedInstanceState);
        delegate.performCreate(pluginState(savedInstanceState));
    }

    private Bundle pluginState(Bundle containerState) {
        return PluginActivityManager.pluginState(
                containerState, pluginActivity.getClass().getClassLoader(),
                X2cPluginManager.loadedVersion(pluginActivity.pluginIdOrNull()));
    }

    /** The page window ends once the first frame got focus, or the page went away without dying. */
    private void pageEnded(boolean succeeded) {
        String pluginId = guardedPlugin;
        if (pluginId == null) return;
        guardedPlugin = null;
        X2cPluginManager.pageEnded(pluginId, guardedPage, succeeded);
    }

    /** Stable business instance, including during native post-destroyed callbacks. */
    @Override public final Activity getLifecycleActivity() {
        return pluginActivity;
    }

    @Override public final Resources.Theme getTheme() {
        if (pluginThemeActive) return super.getTheme();
        if (bootstrapTheme == null) {
            Resources.Theme temporary = super.getResources().newTheme();
            Context base = getBaseContext();
            if (base != null && base.getTheme() != null) {
                temporary.setTo(base.getTheme());
            }
            bootstrapTheme = temporary;
        }
        return bootstrapTheme;
    }

    @Override public final void setTheme(int resId) {
        if (!pluginThemeActive) {
            // ActivityThread applies the manifest/container theme before onCreate. Defer the real
            // Theme object until the target plugin Activity and its host-owned theme are known.
            return;
        }
        try {
            PluginThemeRegistry.requireRegisteredStyle(resId, isTranslucentContainer());
        } catch (RuntimeException rejected) {
            // The Window profile is fixed by the container, so an unregistered or incompatible
            // style cannot be honored. Keep the current theme rather than crash the page.
            RuntimeReports.contained("x2c.plugin.activity.theme",
                    dev.x2c.runtime.X2cEvent.ErrorCodes.THEME_REJECTED,
                    PluginActivityManager.pluginIdOrNull(getIntent()), rejected, this);
            return;
        }
        pluginThemeId = resId;
        super.setTheme(resId);
    }

    /** Host style currently applied for the plugin page. */
    final int pluginThemeId() {
        return pluginThemeId;
    }

    private void activatePluginTheme(int styleResId) {
        PluginThemeRegistry.requireRegisteredStyle(styleResId, isTranslucentContainer());
        pluginThemeActive = true;
        pluginThemeId = styleResId;
        bootstrapTheme = null;
        try {
            super.setTheme(styleResId);
        } catch (RuntimeException | Error failure) {
            pluginThemeActive = false;
            throw failure;
        }
    }

    @Override protected void onStart() {
        if (pluginActivity == null) {
            super.onStart();
        } else {
            pluginActivity.performStart();
        }
    }

    @Override protected void onRestart() {
        if (pluginActivity == null) {
            super.onRestart();
        } else {
            pluginActivity.performRestart();
        }
    }

    @Override protected void onPostCreate(Bundle savedInstanceState) {
        if (pluginActivity == null) {
            super.onPostCreate(savedInstanceState);
        } else {
            pluginActivity.performPostCreate(pluginState(savedInstanceState));
        }
    }

    @Override protected void onResume() {
        if (pluginActivity == null) {
            super.onResume();
        } else {
            pluginActivity.performResume();
        }
    }

    @Override protected void onPostResume() {
        if (pluginActivity == null) {
            super.onPostResume();
        } else {
            pluginActivity.performPostResume();
        }
    }

    @Override protected void onPause() {
        pageEnded(true);
        if (pluginActivity == null) {
            super.onPause();
        } else {
            pluginActivity.performPause();
        }
    }

    @Override protected void onStop() {
        if (pluginActivity == null) {
            super.onStop();
        } else {
            pluginActivity.performStop();
        }
    }

    @Override protected void onDestroy() {
        pageEnded(true);
        PluginActivityManager.containerDestroyed(this, getIntent());
        if (pluginActivity != null) {
            pluginActivity.performDestroy();
        } else {
            super.onDestroy();
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        if (pluginActivity == null) {
            super.onNewIntent(intent);
            return;
        }
        if (!PluginActivityManager.targetsDelegate(pluginActivity, intent)) {
            // A reused singleTop/singleTask/singleInstance container received an Intent for a
            // different plugin Activity (stale slot after process death). Never hand it to the
            // hosted delegate; relaunch the intended target in its own container instead.
            try {
                PluginActivityManager.redirectMisroutedIntent(this, pluginActivity, intent);
            } catch (RuntimeException failure) {
                // The intended target may have been removed by an upgrade or its plugin may not
                // be loaded in this process. Drop the stale Intent instead of crashing the
                // hosted page, which is still valid.
                Log.e(TAG, "Cannot redirect misrouted plugin Intent", failure);
                dev.x2c.runtime.X2cMonitor.report(dev.x2c.runtime.X2cEvent
                        .builder("x2c.plugin.container.redirect")
                        .failure(dev.x2c.runtime.X2cEvent.ErrorCodes.CONTAINER_REDIRECT_FAILED,
                                failure)
                        .plugin(PluginActivityManager.pluginIdOrNull(intent), 0L)
                        .attribute("container", getClass().getName()));
            }
            return;
        }
        setIntent(intent);
        pluginActivity.performNewIntent(PluginActivityManager.requirePluginIntent(intent));
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        if (pluginActivity == null) {
            super.onSaveInstanceState(outState);
            return;
        }
        Bundle pluginState = new Bundle(pluginActivity.getClass().getClassLoader());
        pluginActivity.performSaveInstanceState(pluginState);
        outState.putBundle(PluginActivityManager.STATE_PLUGIN, pluginState);
        outState.putLong(PluginActivityManager.STATE_VERSION,
                X2cPluginManager.loadedVersion(pluginActivity.pluginIdOrNull()));
    }

    @Override protected void onRestoreInstanceState(Bundle savedInstanceState) {
        if (pluginActivity == null) {
            super.onRestoreInstanceState(savedInstanceState);
        } else {
            Bundle state = pluginState(savedInstanceState);
            if (state != null) pluginActivity.performRestoreInstanceState(state);
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (pluginActivity == null) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }
        if (data != null) data.setExtrasClassLoader(pluginActivity.getClass().getClassLoader());
        pluginActivity.performActivityResult(requestCode, resultCode, data);
    }

    @Override public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        if (pluginActivity != null) {
            pluginActivity.performRequestPermissionsResult(
                    requestCode, permissions, grantResults);
        }
    }

    /**
     * Config-handling containers declare every PluginConfigChange in the Manifest. A change the
     * plugin Activity declared is forwarded to it; any other change recreates the Activity, just
     * as the framework relaunches a native Activity that did not declare it.
     */
    @Override public void onConfigurationChanged(Configuration newConfig) {
        if (pluginActivity == null) {
            super.onConfigurationChanged(newConfig);
            return;
        }
        if (handlesConfigChanges()) {
            int changes = lastConfiguration == null ? 0 : lastConfiguration.diff(newConfig);
            lastConfiguration = new Configuration(newConfig);
            if (ConfigChangePolicy.requiresRecreate(changes, pluginConfigChanges)) {
                super.onConfigurationChanged(newConfig);
                recreate();
                return;
            }
        }
        pluginActivity.performConfigurationChanged(newConfig);
    }

    final void setPluginConfigChanges(int configChanges) {
        pluginConfigChanges = configChanges;
    }

    /** True for containers whose Manifest entry declares configChanges. */
    boolean handlesConfigChanges() {
        return false;
    }

    @Override public void onLowMemory() {
        if (pluginActivity == null) {
            super.onLowMemory();
        } else {
            pluginActivity.performLowMemory();
        }
    }

    @Override public void onTrimMemory(int level) {
        if (pluginActivity == null) {
            super.onTrimMemory(level);
        } else {
            pluginActivity.performTrimMemory(level);
        }
    }

    @Override public void onContentChanged() {
        if (pluginActivity == null) {
            super.onContentChanged();
        } else {
            pluginActivity.performContentChanged();
        }
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        if (pluginActivity == null) {
            super.onWindowFocusChanged(hasFocus);
        } else {
            pluginActivity.performWindowFocusChanged(hasFocus);
        }
        if (hasFocus) pageEnded(true);
    }

    @Override public void onUserInteraction() {
        if (pluginActivity == null) {
            super.onUserInteraction();
        } else {
            pluginActivity.performUserInteraction();
        }
    }

    @Override protected void onUserLeaveHint() {
        if (pluginActivity == null) {
            super.onUserLeaveHint();
        } else {
            pluginActivity.performUserLeaveHint();
        }
    }

    @Override public void onBackPressed() {
        if (pluginActivity == null) {
            super.onBackPressed();
        } else {
            pluginActivity.onBackPressed();
        }
    }

    final void performSystemBack() {
        super.onBackPressed();
    }

    /** Routes framework and host finishes through a plugin finish() override. */
    @Override public void finish() {
        if (pluginActivity == null) {
            super.finish();
        } else {
            pluginActivity.finish();
        }
    }

    final void superFinish() { super.finish(); }

    // Input, window and menu callbacks: the framework calls the container, the container hands the
    // call to the plugin delegate, and the delegate's root implementation returns to super here.
    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        return pluginActivity == null
                ? super.dispatchTouchEvent(event) : pluginActivity.dispatchTouchEvent(event);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        return pluginActivity == null
                ? super.onTouchEvent(event) : pluginActivity.onTouchEvent(event);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        return pluginActivity == null
                ? super.dispatchKeyEvent(event) : pluginActivity.dispatchKeyEvent(event);
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        return pluginActivity == null
                ? super.onKeyDown(keyCode, event) : pluginActivity.onKeyDown(keyCode, event);
    }

    @Override public boolean onKeyUp(int keyCode, KeyEvent event) {
        return pluginActivity == null
                ? super.onKeyUp(keyCode, event) : pluginActivity.onKeyUp(keyCode, event);
    }

    @Override public boolean onKeyLongPress(int keyCode, KeyEvent event) {
        return pluginActivity == null
                ? super.onKeyLongPress(keyCode, event)
                : pluginActivity.onKeyLongPress(keyCode, event);
    }

    @Override public void onAttachedToWindow() {
        if (pluginActivity == null) super.onAttachedToWindow();
        else pluginActivity.onAttachedToWindow();
    }

    @Override public void onDetachedFromWindow() {
        if (pluginActivity == null) super.onDetachedFromWindow();
        else pluginActivity.onDetachedFromWindow();
    }

    @TargetApi(24)
    @SuppressWarnings("deprecation")
    @Override public void onMultiWindowModeChanged(boolean isInMultiWindowMode) {
        if (pluginActivity == null) super.onMultiWindowModeChanged(isInMultiWindowMode);
        else pluginActivity.onMultiWindowModeChanged(isInMultiWindowMode);
    }

    @TargetApi(26)
    @Override public void onMultiWindowModeChanged(
            boolean isInMultiWindowMode, Configuration newConfig) {
        if (pluginActivity == null) {
            super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig);
        } else {
            pluginActivity.onMultiWindowModeChanged(isInMultiWindowMode, newConfig);
        }
    }

    @TargetApi(24)
    @SuppressWarnings("deprecation")
    @Override public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode) {
        if (pluginActivity == null) super.onPictureInPictureModeChanged(isInPictureInPictureMode);
        else pluginActivity.onPictureInPictureModeChanged(isInPictureInPictureMode);
    }

    @TargetApi(26)
    @Override public void onPictureInPictureModeChanged(
            boolean isInPictureInPictureMode, Configuration newConfig) {
        if (pluginActivity == null) {
            super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);
        } else {
            pluginActivity.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);
        }
    }

    @TargetApi(29)
    @Override public void onTopResumedActivityChanged(boolean isTopResumedActivity) {
        if (pluginActivity == null) super.onTopResumedActivityChanged(isTopResumedActivity);
        else pluginActivity.onTopResumedActivityChanged(isTopResumedActivity);
    }

    @Override public boolean onCreateOptionsMenu(Menu menu) {
        return pluginActivity == null
                ? super.onCreateOptionsMenu(menu) : pluginActivity.onCreateOptionsMenu(menu);
    }

    @Override public boolean onPrepareOptionsMenu(Menu menu) {
        return pluginActivity == null
                ? super.onPrepareOptionsMenu(menu) : pluginActivity.onPrepareOptionsMenu(menu);
    }

    @Override public boolean onOptionsItemSelected(MenuItem item) {
        return pluginActivity == null
                ? super.onOptionsItemSelected(item) : pluginActivity.onOptionsItemSelected(item);
    }

    @Override public void onOptionsMenuClosed(Menu menu) {
        if (pluginActivity == null) super.onOptionsMenuClosed(menu);
        else pluginActivity.onOptionsMenuClosed(menu);
    }

    @Override public void onCreateContextMenu(
            ContextMenu menu, View view, ContextMenu.ContextMenuInfo menuInfo) {
        if (pluginActivity == null) super.onCreateContextMenu(menu, view, menuInfo);
        else pluginActivity.onCreateContextMenu(menu, view, menuInfo);
    }

    @Override public boolean onContextItemSelected(MenuItem item) {
        return pluginActivity == null
                ? super.onContextItemSelected(item) : pluginActivity.onContextItemSelected(item);
    }

    @Override public void onContextMenuClosed(Menu menu) {
        if (pluginActivity == null) super.onContextMenuClosed(menu);
        else pluginActivity.onContextMenuClosed(menu);
    }

    final boolean superDispatchTouchEvent(MotionEvent event) {
        return super.dispatchTouchEvent(event);
    }
    final boolean superOnTouchEvent(MotionEvent event) { return super.onTouchEvent(event); }
    final boolean superDispatchKeyEvent(KeyEvent event) { return super.dispatchKeyEvent(event); }
    final boolean superOnKeyDown(int keyCode, KeyEvent event) {
        return super.onKeyDown(keyCode, event);
    }
    final boolean superOnKeyUp(int keyCode, KeyEvent event) {
        return super.onKeyUp(keyCode, event);
    }
    final boolean superOnKeyLongPress(int keyCode, KeyEvent event) {
        return super.onKeyLongPress(keyCode, event);
    }
    final void superOnAttachedToWindow() { super.onAttachedToWindow(); }
    final void superOnDetachedFromWindow() { super.onDetachedFromWindow(); }
    @TargetApi(24)
    @SuppressWarnings("deprecation")
    final void superOnMultiWindowModeChanged(boolean isInMultiWindowMode) {
        super.onMultiWindowModeChanged(isInMultiWindowMode);
    }
    @TargetApi(26)
    final void superOnMultiWindowModeChanged(
            boolean isInMultiWindowMode, Configuration newConfig) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig);
    }
    @TargetApi(24)
    @SuppressWarnings("deprecation")
    final void superOnPictureInPictureModeChanged(boolean isInPictureInPictureMode) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode);
    }
    @TargetApi(26)
    final void superOnPictureInPictureModeChanged(
            boolean isInPictureInPictureMode, Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);
    }
    @TargetApi(29)
    final void superOnTopResumedActivityChanged(boolean isTopResumedActivity) {
        super.onTopResumedActivityChanged(isTopResumedActivity);
    }
    final boolean superOnCreateOptionsMenu(Menu menu) { return super.onCreateOptionsMenu(menu); }
    final boolean superOnPrepareOptionsMenu(Menu menu) {
        return super.onPrepareOptionsMenu(menu);
    }
    final boolean superOnOptionsItemSelected(MenuItem item) {
        return super.onOptionsItemSelected(item);
    }
    final void superOnOptionsMenuClosed(Menu menu) { super.onOptionsMenuClosed(menu); }
    final void superOnCreateContextMenu(
            ContextMenu menu, View view, ContextMenu.ContextMenuInfo menuInfo) {
        super.onCreateContextMenu(menu, view, menuInfo);
    }
    final boolean superOnContextItemSelected(MenuItem item) {
        return super.onContextItemSelected(item);
    }
    final void superOnContextMenuClosed(Menu menu) { super.onContextMenuClosed(menu); }

    final void superOnCreate(Bundle state) { super.onCreate(state); }
    final void superOnStart() { super.onStart(); }
    final void superOnRestart() { super.onRestart(); }
    final void superOnPostCreate(Bundle state) { super.onPostCreate(state); }
    final void superOnResume() { super.onResume(); }
    final void superOnPostResume() { super.onPostResume(); }
    final void superOnPause() { super.onPause(); }
    final void superOnStop() { super.onStop(); }
    final void superOnDestroy() { super.onDestroy(); }
    final void superOnNewIntent(Intent intent) { super.onNewIntent(intent); }
    final void superOnSaveInstanceState(Bundle state) { super.onSaveInstanceState(state); }
    final void superOnRestoreInstanceState(Bundle state) { super.onRestoreInstanceState(state); }
    final void superOnActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
    }
    @TargetApi(23)
    final void superOnRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }
    final void superOnConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
    }
    final void superOnLowMemory() { super.onLowMemory(); }
    final void superOnTrimMemory(int level) { super.onTrimMemory(level); }
    final void superOnContentChanged() { super.onContentChanged(); }
    final void superOnWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
    }
    final void superOnUserInteraction() { super.onUserInteraction(); }
    final void superOnUserLeaveHint() { super.onUserLeaveHint(); }

    abstract boolean isTranslucentContainer();
}

abstract class OpaqueConfigPluginContainerActivity extends PluginContainerActivity {
    @Override final boolean isTranslucentContainer() {
        return false;
    }

    @Override final boolean handlesConfigChanges() {
        return true;
    }
}

abstract class TranslucentConfigPluginContainerActivity extends PluginContainerActivity {
    @Override final boolean isTranslucentContainer() {
        return true;
    }

    @Override final boolean handlesConfigChanges() {
        return true;
    }
}

abstract class OpaquePluginContainerActivity extends PluginContainerActivity {
    @Override final boolean isTranslucentContainer() {
        return false;
    }
}

abstract class TranslucentPluginContainerActivity extends PluginContainerActivity {
    @Override final boolean isTranslucentContainer() {
        return true;
    }
}
