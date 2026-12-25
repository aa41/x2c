package dev.x2c.plugin.runtime;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.database.Cursor;
import android.graphics.drawable.Drawable;
import android.media.session.MediaController;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.ContextMenu;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import dev.x2c.runtime.X2cActivityLifecycle;

/**
 * Compile-time replacement superclass for plugin Activities.
 *
 * <p>It remains an {@link Activity} subtype for binary compatibility, while every stateful
 * operation is delegated to the real manifest-declared container Activity.</p>
 */
@SuppressLint("MissingSuperCall") // Framework super calls are forwarded through the container.
public abstract class PluginActivity extends Activity
        implements X2cActivityLifecycle.ContainedActivity {
    private PluginContainerActivity container;
    private String pluginId;
    private String targetClassName;
    private Intent pluginIntent;
    private boolean destroyed;
    private boolean attachingBaseContext;
    private boolean baseContextAttached;
    private LayoutInflater layoutInflater;
    /** Set by applyOverrideConfiguration. */
    private Context overrideContext;
    private Resources.Theme ownTheme;
    private Resources ownThemeResources;
    private int ownThemeId;

    final void attachPlugin(
            PluginContainerActivity container,
            String pluginId,
            String targetClassName,
            Intent pluginIntent) {
        if (this.container != null) {
            throw new IllegalStateException("Plugin Activity is already attached: " + targetClassName);
        }
        this.container = container;
        this.pluginId = pluginId;
        this.targetClassName = targetClassName;
        this.pluginIntent = pluginIntent;
        attachingBaseContext = true;
        try {
            // Deliberately use virtual dispatch. A plugin BaseActivity may wrap the Context or
            // perform other attach-time initialization before calling through to this root.
            attachBaseContext(new PluginContext(
                    container, pluginId, getClass().getClassLoader()));
        } finally {
            attachingBaseContext = false;
        }
        if (!baseContextAttached) {
            throw new IllegalStateException(
                    "Plugin Activity attachBaseContext() must call super: " + targetClassName);
        }
    }

    @Override protected void attachBaseContext(Context newBase) {
        if (!attachingBaseContext) {
            throw new IllegalStateException(
                    "Plugin Activity base Context may only be attached by the host container");
        }
        if (baseContextAttached) {
            throw new IllegalStateException(
                    "Plugin Activity base Context is already attached: " + targetClassName);
        }
        super.attachBaseContext(newBase);
        baseContextAttached = true;
    }

    @Override public final Activity getContainerActivity() {
        return requireContainer();
    }

    /** Activity's native window fields are not attached on the delegate instance. */
    @Override public android.view.WindowManager getWindowManager() {
        return requireContainer().getWindowManager();
    }

    @Override public Object getSystemService(String name) {
        // LayoutInflater.from(this) must create Views whose getContext() is this Activity; the
        // container's own inflater would hand them a Context that cannot route plugin Intents.
        return LAYOUT_INFLATER_SERVICE.equals(name)
                ? getLayoutInflater() : requireContainer().getSystemService(name);
    }

    public final String getPluginId() {
        requireContainer();
        return pluginId;
    }

    /** Plugin ID for diagnostics; null before the container attached this delegate. */
    final String pluginIdOrNull() {
        return pluginId;
    }

    /** Registry class name of the hosted plugin Activity; not overridable by business code. */
    final String pluginTargetClassName() {
        requireContainer();
        return targetClassName;
    }

    @Override public ClassLoader getClassLoader() {
        return getClass().getClassLoader();
    }

    /** Target for compile-time rewriting of Activity#getApplication, which is final. */
    public final Application getPluginApplication() {
        requireContainer();
        return dev.x2c.runtime.X2C.hostApplication();
    }

    /** Target for compile-time rewriting of final Activity#isChild. */
    public final boolean isPluginChild() {
        return requireContainer().isChild();
    }

    /** Target for compile-time rewriting of final Activity#getParent. */
    public final Activity getPluginParent() {
        return requireContainer().getParent();
    }

    @Override public Intent getIntent() {
        requireContainer();
        return pluginIntent;
    }

    @Override public void setIntent(Intent intent) {
        requireContainer();
        pluginIntent = intent == null ? new Intent() : intent;
    }

    @Override public ComponentName getComponentName() {
        return new ComponentName(requireContainer().getPackageName(), targetClassName);
    }

    @Override public String getLocalClassName() {
        requireContainer();
        return targetClassName;
    }

    /**
     * The container's Resources, unless the page supplied its own configuration: a Context wrapped
     * in attachBaseContext (for example an in-app language switch) or applyOverrideConfiguration.
     */
    @Override public Resources getResources() {
        requireContainer();
        if (overrideContext != null) return overrideContext.getResources();
        return baseContextAttached
                ? getBaseContext().getResources() : requireContainer().getResources();
    }

    @Override public Resources.Theme getTheme() {
        PluginContainerActivity host = requireContainer();
        Resources resources = getResources();
        if (resources == host.getResources()) return host.getTheme();
        int styleResId = host.pluginThemeId();
        if (ownTheme == null || ownThemeResources != resources || ownThemeId != styleResId) {
            ownTheme = resources.newTheme();
            ownTheme.applyStyle(styleResId, true);
            ownThemeResources = resources;
            ownThemeId = styleResId;
        }
        return ownTheme;
    }

    @Override public void applyOverrideConfiguration(Configuration overrideConfiguration) {
        requireContainer();
        overrideContext = overrideConfiguration == null ? null
                : getBaseContext().createConfigurationContext(overrideConfiguration);
    }

    @Override public void setTheme(int resId) {
        requireContainer().setTheme(resId);
    }

    @Override public Window getWindow() {
        return requireContainer().getWindow();
    }

    /** One instance per Activity, so a factory set on it stays effective like on a native one. */
    @Override public LayoutInflater getLayoutInflater() {
        if (layoutInflater == null) {
            layoutInflater = requireContainer().getLayoutInflater().cloneInContext(this);
        }
        return layoutInflater;
    }

    @Override public MenuInflater getMenuInflater() {
        return new MenuInflater(this);
    }

    @Override public void setContentView(int layoutResId) {
        requireContainer().setContentView(layoutResId);
    }

    @Override public void setContentView(View view) {
        requireContainer().setContentView(view);
    }

    @Override public void setContentView(View view, ViewGroup.LayoutParams params) {
        requireContainer().setContentView(view, params);
    }

    @Override public void addContentView(View view, ViewGroup.LayoutParams params) {
        requireContainer().addContentView(view, params);
    }

    @Override public <T extends View> T findViewById(int id) {
        return requireContainer().findViewById(id);
    }

    @Override public View getCurrentFocus() {
        return requireContainer().getCurrentFocus();
    }

    @Override public SharedPreferences getPreferences(int mode) {
        return requireContainer().getSharedPreferences(targetClassName, mode);
    }

    @Override public void setTitle(CharSequence title) {
        requireContainer().setTitle(title);
    }

    @Override public void setTitle(int titleId) {
        requireContainer().setTitle(titleId);
    }

    @Override public void setTitleColor(int textColor) {
        requireContainer().setTitleColor(textColor);
    }

    /** Target for compile-time rewriting of final Activity#getTitle. */
    public final CharSequence getPluginTitle() {
        return requireContainer().getTitle();
    }

    /** Target for compile-time rewriting of final Activity#getTitleColor. */
    @SuppressWarnings("deprecation")
    public final int getPluginTitleColor() {
        return requireContainer().getTitleColor();
    }

    @Override public void setFinishOnTouchOutside(boolean finish) {
        requireContainer().setFinishOnTouchOutside(finish);
    }

    /**
     * The container routes every finish, including framework back handling, through this method so
     * a plugin override (for example an exit transition) runs exactly like on a native Activity.
     */
    @Override public void finish() {
        requireContainer().superFinish();
    }

    @Override public void finishAffinity() {
        requireContainer().finishAffinity();
    }

    @Override public void finishAfterTransition() {
        requireContainer().finishAfterTransition();
    }

    @Override public void finishAndRemoveTask() {
        requireContainer().finishAndRemoveTask();
    }

    @Override public boolean isFinishing() {
        return container != null && container.isFinishing();
    }

    @Override public boolean isDestroyed() {
        return destroyed || (container != null && container.isDestroyed());
    }

    @Override public void startActivity(Intent intent) {
        PluginActivityManager.startFromPlugin(this, intent, null);
    }

    @Override public void startActivity(Intent intent, Bundle options) {
        PluginActivityManager.startFromPlugin(this, intent, options);
    }

    @Override public void startActivityForResult(Intent intent, int requestCode) {
        PluginActivityManager.startFromPluginForResult(this, intent, requestCode, null);
    }

    @Override public void startActivityForResult(
            Intent intent, int requestCode, Bundle options) {
        PluginActivityManager.startFromPluginForResult(this, intent, requestCode, options);
    }

    @Override public void startActivities(Intent[] intents) {
        startActivities(intents, null);
    }

    @Override public void startActivities(Intent[] intents, Bundle options) {
        Intent[] routed = PluginActivityManager.routeActivities(
                requireContainer(), getPluginId(), intents);
        if (routed != null) requireContainer().startActivities(routed, options);
    }

    @Override public ComponentName startService(Intent intent) {
        String target = PluginServiceManager.targetForPlugin(getPluginId(), intent);
        return target == null
                ? requireContainer().startService(intent)
                : PluginServiceManager.startService(
                        requireContainer(), getPluginId(), target, intent);
    }

    @Override public ComponentName startForegroundService(Intent intent) {
        String target = PluginServiceManager.targetForPlugin(getPluginId(), intent);
        if (target != null) {
            return PluginServiceManager.startForegroundService(
                    requireContainer(), getPluginId(), target, intent);
        }
        return Build.VERSION.SDK_INT >= 26
                ? requireContainer().startForegroundService(intent)
                : requireContainer().startService(intent);
    }

    @Override public boolean stopService(Intent intent) {
        String target = PluginServiceManager.targetForPlugin(getPluginId(), intent);
        return target == null
                ? requireContainer().stopService(intent)
                : PluginServiceManager.stopService(requireContainer(), getPluginId(), target);
    }

    @Override public boolean bindService(
            Intent intent, ServiceConnection connection, int flags) {
        String target = PluginServiceManager.targetForPlugin(getPluginId(), intent);
        return target == null
                ? requireContainer().bindService(intent, connection, flags)
                : PluginServiceManager.bindService(
                        requireContainer(), getPluginId(), target, intent, connection, flags);
    }

    @Override public void unbindService(ServiceConnection connection) {
        if (!PluginServiceManager.unbindIfPlugin(requireContainer(), connection)) {
            requireContainer().unbindService(connection);
        }
    }

    @Override public void sendBroadcast(Intent intent) {
        String target = PluginReceiverManager.targetForPlugin(getPluginId(), intent);
        if (target == null) requireContainer().sendBroadcast(intent);
        else PluginReceiverManager.sendBroadcast(
                requireContainer(), getPluginId(), target, intent);
    }

    @Override public void sendBroadcast(Intent intent, String receiverPermission) {
        String target = PluginReceiverManager.targetForPlugin(getPluginId(), intent);
        if (target == null) requireContainer().sendBroadcast(intent, receiverPermission);
        else PluginReceiverManager.sendBroadcast(
                requireContainer(), getPluginId(), target, intent, receiverPermission);
    }

    @Override public void sendOrderedBroadcast(
            Intent intent,
            String receiverPermission,
            android.content.BroadcastReceiver resultReceiver,
            android.os.Handler scheduler,
            int initialCode,
            String initialData,
            Bundle initialExtras) {
        String target = PluginReceiverManager.targetForPlugin(getPluginId(), intent);
        if (target == null) {
            requireContainer().sendOrderedBroadcast(
                    intent, receiverPermission, resultReceiver, scheduler,
                    initialCode, initialData, initialExtras);
            return;
        }
        PluginReceiverManager.sendOrderedBroadcast(
                requireContainer(), getPluginId(), target, intent, receiverPermission,
                resultReceiver, scheduler, initialCode, initialData, initialExtras);
    }

    @Override public void recreate() {
        requireContainer().recreate();
    }

    @Override public boolean isTaskRoot() {
        return requireContainer().isTaskRoot();
    }

    @Override public int getTaskId() {
        return requireContainer().getTaskId();
    }

    @Override public boolean moveTaskToBack(boolean nonRoot) {
        return requireContainer().moveTaskToBack(nonRoot);
    }

    @Override public void setRequestedOrientation(int requestedOrientation) {
        try {
            requireContainer().setRequestedOrientation(requestedOrientation);
        } catch (IllegalStateException rejected) {
            // Android 8.0 rejects any orientation request from a translucent Activity. Later
            // releases ignore it, so do the same instead of crashing on one OS version.
            if (Build.VERSION.SDK_INT != 26) throw rejected;
            RuntimeReports.contained("x2c.plugin.activity",
                    dev.x2c.runtime.X2cEvent.ErrorCodes.UNSUPPORTED_COMPONENT_API,
                    pluginId, rejected, container);
        }
    }

    @Override public int getRequestedOrientation() {
        return requireContainer().getRequestedOrientation();
    }

    @Override public void overridePendingTransition(int enterAnim, int exitAnim) {
        requireContainer().overridePendingTransition(enterAnim, exitAnim);
    }

    /** Target for compile-time rewriting of final Activity#setResult. */
    public final void setPluginResult(int resultCode) {
        requireContainer().setResult(resultCode);
    }

    /** Target for compile-time rewriting of final Activity#setResult. */
    public final void setPluginResult(int resultCode, Intent data) {
        requireContainer().setResult(resultCode, data);
    }

    /** Targets for final Activity APIs that must execute on the manifest Activity instance. */
    public final boolean requestPluginWindowFeature(int featureId) {
        return requireContainer().requestWindowFeature(featureId);
    }

    public final void runOnPluginUiThread(Runnable action) {
        requireContainer().runOnUiThread(action);
    }

    @TargetApi(23)
    public final void requestPluginPermissions(String[] permissions, int requestCode) {
        if (Build.VERSION.SDK_INT < 23) {
            deliverInstallTimePermissions(permissions, requestCode);
            return;
        }
        requireContainer().requestPermissions(permissions, requestCode);
    }

    /** Before API 23 permissions are decided at install time; answer asynchronously like Android. */
    private void deliverInstallTimePermissions(final String[] permissions, final int requestCode) {
        final PluginContainerActivity host = requireContainer();
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                if (host.isFinishing() || host.isDestroyed()) return;
                String[] requested = permissions == null ? new String[0] : permissions;
                int[] results = new int[requested.length];
                for (int index = 0; index < requested.length; index++) {
                    results[index] = host.getPackageManager().checkPermission(
                            String.valueOf(requested[index]), host.getPackageName());
                }
                performRequestPermissionsResult(requestCode, requested, results);
            }
        });
    }

    public final View requirePluginViewById(int id) {
        View view = requireContainer().findViewById(id);
        if (view == null) {
            throw new IllegalArgumentException("ID does not reference a View inside this Activity");
        }
        return view;
    }

    public final void setPluginVolumeControlStream(int streamType) {
        requireContainer().setVolumeControlStream(streamType);
    }

    public final int getPluginVolumeControlStream() {
        return requireContainer().getVolumeControlStream();
    }

    public final void setPluginMediaController(MediaController controller) {
        requireContainer().setMediaController(controller);
    }

    public final MediaController getPluginMediaController() {
        return requireContainer().getMediaController();
    }

    @SuppressWarnings("deprecation")
    public final Cursor pluginManagedQuery(
            Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) {
        return requireContainer().managedQuery(
                uri, projection, selection, selectionArgs, sortOrder);
    }

    public final void setPluginDefaultKeyMode(int mode) {
        requireContainer().setDefaultKeyMode(mode);
    }

    public final void setPluginFeatureDrawableResource(int featureId, int resId) {
        requireContainer().setFeatureDrawableResource(featureId, resId);
    }

    public final void setPluginFeatureDrawableUri(int featureId, Uri uri) {
        requireContainer().setFeatureDrawableUri(featureId, uri);
    }

    public final void setPluginFeatureDrawable(int featureId, Drawable drawable) {
        requireContainer().setFeatureDrawable(featureId, drawable);
    }

    public final void setPluginFeatureDrawableAlpha(int featureId, int alpha) {
        requireContainer().setFeatureDrawableAlpha(featureId, alpha);
    }

    public final void setPluginProgressBarVisibility(boolean visible) {
        requireContainer().setProgressBarVisibility(visible);
    }

    public final void setPluginProgressBarIndeterminateVisibility(boolean visible) {
        requireContainer().setProgressBarIndeterminateVisibility(visible);
    }

    public final void setPluginProgressBarIndeterminate(boolean indeterminate) {
        requireContainer().setProgressBarIndeterminate(indeterminate);
    }

    public final void setPluginProgress(int progress) {
        requireContainer().setProgress(progress);
    }

    public final void setPluginSecondaryProgress(int progress) {
        requireContainer().setSecondaryProgress(progress);
    }

    @Override public void onBackPressed() {
        requireContainer().performSystemBack();
    }

    final void performCreate(Bundle state) { onCreate(state); }
    final void performStart() { onStart(); }
    final void performRestart() { onRestart(); }
    final void performPostCreate(Bundle state) { onPostCreate(state); }
    final void performResume() { onResume(); }
    final void performPostResume() { onPostResume(); }
    final void performPause() { onPause(); }
    final void performStop() { onStop(); }
    final void performDestroy() { destroyed = true; onDestroy(); }
    /** Like Android, getIntent() keeps the launch Intent until the page calls setIntent(). */
    final void performNewIntent(Intent intent) { onNewIntent(intent); }
    final void performSaveInstanceState(Bundle state) { onSaveInstanceState(state); }
    final void performRestoreInstanceState(Bundle state) { onRestoreInstanceState(state); }
    final void performActivityResult(int requestCode, int resultCode, Intent data) {
        onActivityResult(requestCode, resultCode, data);
    }
    final void performRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        onRequestPermissionsResult(requestCode, permissions, grantResults);
    }
    final void performConfigurationChanged(Configuration configuration) {
        onConfigurationChanged(configuration);
    }
    final void performLowMemory() { onLowMemory(); }
    final void performTrimMemory(int level) { onTrimMemory(level); }
    final void performContentChanged() { onContentChanged(); }
    final void performWindowFocusChanged(boolean hasFocus) { onWindowFocusChanged(hasFocus); }
    final void performUserInteraction() { onUserInteraction(); }
    final void performUserLeaveHint() { onUserLeaveHint(); }

    @Override protected void onCreate(Bundle savedInstanceState) {
        requireContainer().superOnCreate(savedInstanceState);
    }
    @Override protected void onStart() { requireContainer().superOnStart(); }
    @Override protected void onRestart() { requireContainer().superOnRestart(); }
    @Override protected void onPostCreate(Bundle savedInstanceState) {
        requireContainer().superOnPostCreate(savedInstanceState);
    }
    @Override protected void onResume() { requireContainer().superOnResume(); }
    @Override protected void onPostResume() { requireContainer().superOnPostResume(); }
    @Override protected void onPause() { requireContainer().superOnPause(); }
    @Override protected void onStop() { requireContainer().superOnStop(); }
    @Override protected void onDestroy() { requireContainer().superOnDestroy(); }
    @Override protected void onNewIntent(Intent intent) {
        requireContainer().superOnNewIntent(intent);
    }
    @Override protected void onSaveInstanceState(Bundle outState) {
        requireContainer().superOnSaveInstanceState(outState);
    }
    @Override protected void onRestoreInstanceState(Bundle savedInstanceState) {
        requireContainer().superOnRestoreInstanceState(savedInstanceState);
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        requireContainer().superOnActivityResult(requestCode, resultCode, data);
    }
    @Override public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        PluginContainerActivity host = requireContainer();
        if (Build.VERSION.SDK_INT >= 23) {
            host.superOnRequestPermissionsResult(requestCode, permissions, grantResults);
        }
    }
    @Override public void onConfigurationChanged(Configuration newConfig) {
        requireContainer().superOnConfigurationChanged(newConfig);
    }
    @Override public void onLowMemory() { requireContainer().superOnLowMemory(); }
    @Override public void onTrimMemory(int level) {
        requireContainer().superOnTrimMemory(level);
    }
    @Override public void onContentChanged() { requireContainer().superOnContentChanged(); }
    @Override public void onWindowFocusChanged(boolean hasFocus) {
        requireContainer().superOnWindowFocusChanged(hasFocus);
    }
    @Override public void onUserInteraction() {
        requireContainer().superOnUserInteraction();
    }
    @Override protected void onUserLeaveHint() {
        requireContainer().superOnUserLeaveHint();
    }

    // Input and window callbacks forwarded by PluginContainerActivity. Each root implementation
    // runs the framework behavior on the container, which dispatches nested callbacks (for example
    // onKeyDown from dispatchKeyEvent) back through the container to this delegate.
    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        return requireContainer().superDispatchTouchEvent(event);
    }
    @Override public boolean onTouchEvent(MotionEvent event) {
        return requireContainer().superOnTouchEvent(event);
    }
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        return requireContainer().superDispatchKeyEvent(event);
    }
    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        return requireContainer().superOnKeyDown(keyCode, event);
    }
    @Override public boolean onKeyUp(int keyCode, KeyEvent event) {
        return requireContainer().superOnKeyUp(keyCode, event);
    }
    @Override public boolean onKeyLongPress(int keyCode, KeyEvent event) {
        return requireContainer().superOnKeyLongPress(keyCode, event);
    }
    @Override public void onAttachedToWindow() {
        requireContainer().superOnAttachedToWindow();
    }
    @Override public void onDetachedFromWindow() {
        requireContainer().superOnDetachedFromWindow();
    }
    @TargetApi(24)
    @Override public void onMultiWindowModeChanged(boolean isInMultiWindowMode) {
        requireContainer().superOnMultiWindowModeChanged(isInMultiWindowMode);
    }
    @TargetApi(26)
    @Override public void onMultiWindowModeChanged(
            boolean isInMultiWindowMode, Configuration newConfig) {
        requireContainer().superOnMultiWindowModeChanged(isInMultiWindowMode, newConfig);
    }
    @TargetApi(24)
    @Override public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode) {
        requireContainer().superOnPictureInPictureModeChanged(isInPictureInPictureMode);
    }
    @TargetApi(26)
    @Override public void onPictureInPictureModeChanged(
            boolean isInPictureInPictureMode, Configuration newConfig) {
        requireContainer().superOnPictureInPictureModeChanged(
                isInPictureInPictureMode, newConfig);
    }
    @TargetApi(29)
    @Override public void onTopResumedActivityChanged(boolean isTopResumedActivity) {
        requireContainer().superOnTopResumedActivityChanged(isTopResumedActivity);
    }

    // Options and context menus. The container is the Window.Callback and the registered
    // OnCreateContextMenuListener, so menu callbacks arrive through it.
    @Override public boolean onCreateOptionsMenu(Menu menu) {
        return requireContainer().superOnCreateOptionsMenu(menu);
    }
    @Override public boolean onPrepareOptionsMenu(Menu menu) {
        return requireContainer().superOnPrepareOptionsMenu(menu);
    }
    @Override public boolean onOptionsItemSelected(MenuItem item) {
        return requireContainer().superOnOptionsItemSelected(item);
    }
    @Override public void onOptionsMenuClosed(Menu menu) {
        requireContainer().superOnOptionsMenuClosed(menu);
    }
    @Override public void onCreateContextMenu(
            ContextMenu menu, View view, ContextMenu.ContextMenuInfo menuInfo) {
        requireContainer().superOnCreateContextMenu(menu, view, menuInfo);
    }
    @Override public boolean onContextItemSelected(MenuItem item) {
        return requireContainer().superOnContextItemSelected(item);
    }
    @Override public void onContextMenuClosed(Menu menu) {
        requireContainer().superOnContextMenuClosed(menu);
    }

    final PluginContainerActivity requireContainer() {
        if (container == null) {
            throw new IllegalStateException("Plugin Activity has not been attached to a container");
        }
        return container;
    }
}
