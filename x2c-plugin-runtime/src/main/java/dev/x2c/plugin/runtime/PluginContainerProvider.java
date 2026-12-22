package dev.x2c.plugin.runtime;

import android.annotation.TargetApi;
import android.content.ContentProvider;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentValues;
import android.content.OperationApplicationException;
import android.content.res.AssetFileDescriptor;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import java.io.FileNotFoundException;
import java.util.ArrayList;

/** One non-exported host Provider that forwards routed URIs to installed plugin Providers. */
public final class PluginContainerProvider extends ContentProvider {
    @Override public boolean onCreate() {
        // Lets restore()/route() work for URIs that arrive before the first plugin install.
        PluginProviderManager.attachContainer(getContext());
        dev.x2c.runtime.X2C.offerFallbackContext(getContext());
        return true;
    }

    @Override public Cursor query(
            Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) {
        ContentProvider target = provider(uri);
        if (target == null) return null;
        return target.query(
                original(uri), projection, selection, selectionArgs, sortOrder);
    }

    @Override public Cursor query(
            Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder, CancellationSignal cancellationSignal) {
        ContentProvider target = provider(uri);
        if (target == null) return null;
        return target.query(
                original(uri), projection, selection, selectionArgs, sortOrder,
                cancellationSignal);
    }

    @TargetApi(26)
    @Override public Cursor query(
            Uri uri, String[] projection, Bundle queryArgs,
            CancellationSignal cancellationSignal) {
        ContentProvider target = provider(uri);
        if (target == null) return null;
        return target.query(original(uri), projection, queryArgs, cancellationSignal);
    }

    @Override public String getType(Uri uri) {
        ContentProvider target = provider(uri);
        if (target == null) return null;
        return target.getType(original(uri));
    }

    @Override public String[] getStreamTypes(Uri uri, String mimeTypeFilter) {
        ContentProvider target = provider(uri);
        if (target == null) return null;
        return target.getStreamTypes(original(uri), mimeTypeFilter);
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        ContentProvider target = provider(uri);
        if (target == null) return null;
        return routeResult(target.insert(original(uri), values));
    }

    @TargetApi(30)
    @Override public Uri insert(Uri uri, ContentValues values, Bundle extras) {
        ContentProvider target = provider(uri);
        if (target == null) return null;
        return routeResult(target.insert(original(uri), values, extras));
    }

    @Override public int bulkInsert(Uri uri, ContentValues[] values) {
        ContentProvider target = provider(uri);
        if (target == null) return 0;
        return target.bulkInsert(original(uri), values);
    }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) {
        ContentProvider target = provider(uri);
        if (target == null) return 0;
        return target.delete(original(uri), selection, selectionArgs);
    }

    @TargetApi(30)
    @Override public int delete(Uri uri, Bundle extras) {
        ContentProvider target = provider(uri);
        if (target == null) return 0;
        return target.delete(original(uri), extras);
    }

    @Override public int update(
            Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        ContentProvider target = provider(uri);
        if (target == null) return 0;
        return target.update(original(uri), values, selection, selectionArgs);
    }

    @TargetApi(30)
    @Override public int update(Uri uri, ContentValues values, Bundle extras) {
        ContentProvider target = provider(uri);
        if (target == null) return 0;
        return target.update(original(uri), values, extras);
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        ContentProvider target = provider(uri);
        if (target == null) throw unavailable(uri);
        return target.openFile(original(uri), mode);
    }

    @Override public ParcelFileDescriptor openFile(
            Uri uri, String mode, CancellationSignal signal) throws FileNotFoundException {
        ContentProvider target = provider(uri);
        if (target == null) throw unavailable(uri);
        return target.openFile(original(uri), mode, signal);
    }

    @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode)
            throws FileNotFoundException {
        ContentProvider target = provider(uri);
        if (target == null) throw unavailable(uri);
        return target.openAssetFile(original(uri), mode);
    }

    @Override public AssetFileDescriptor openAssetFile(
            Uri uri, String mode, CancellationSignal signal) throws FileNotFoundException {
        ContentProvider target = provider(uri);
        if (target == null) throw unavailable(uri);
        return target.openAssetFile(original(uri), mode, signal);
    }

    @Override public AssetFileDescriptor openTypedAssetFile(
            Uri uri, String mimeTypeFilter, Bundle options) throws FileNotFoundException {
        ContentProvider target = provider(uri);
        if (target == null) throw unavailable(uri);
        return target.openTypedAssetFile(original(uri), mimeTypeFilter, options);
    }

    @Override public AssetFileDescriptor openTypedAssetFile(
            Uri uri, String mimeTypeFilter, Bundle options, CancellationSignal signal)
            throws FileNotFoundException {
        ContentProvider target = provider(uri);
        if (target == null) throw unavailable(uri);
        return target.openTypedAssetFile(
                original(uri), mimeTypeFilter, options, signal);
    }

    @Override public Uri canonicalize(Uri uri) {
        ContentProvider target = provider(uri);
        if (target == null) return null;
        return routeResult(target.canonicalize(original(uri)));
    }

    @Override public Uri uncanonicalize(Uri uri) {
        ContentProvider target = provider(uri);
        if (target == null) return null;
        return routeResult(target.uncanonicalize(original(uri)));
    }

    @TargetApi(26)
    @Override public boolean refresh(
            Uri uri, Bundle extras, CancellationSignal cancellationSignal) {
        ContentProvider target = provider(uri);
        if (target == null) return false;
        return target.refresh(original(uri), extras, cancellationSignal);
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        return callInternal(method, arg, extras);
    }

    @Override public Bundle call(
            String authority, String method, String arg, Bundle extras) {
        return callInternal(method, arg, extras);
    }

    private Bundle callInternal(String method, String arg, Bundle extras) {
        Bundle pluginExtras = extras == null ? new Bundle() : new Bundle(extras);
        String originalUri = pluginExtras.getString(PluginProviderManager.CALL_URI_KEY);
        pluginExtras.remove(PluginProviderManager.CALL_URI_KEY);
        if (originalUri == null) {
            RuntimeReports.componentUnavailable("provider", this, null,
                    new SecurityException("Plugin Provider call is missing its routed authority"));
            return null;
        }
        ContentProvider target = provider(PluginProviderManager.route(Uri.parse(originalUri)));
        return target == null ? null : target.call(method, arg, pluginExtras);
    }

    @Override public ContentProviderResult[] applyBatch(
            ArrayList<ContentProviderOperation> operations)
            throws OperationApplicationException {
        throw new OperationApplicationException(
                "Use transformed ContentResolver.applyBatch for plugin Providers");
    }

    @Override public ContentProviderResult[] applyBatch(
            String authority, ArrayList<ContentProviderOperation> operations)
            throws OperationApplicationException {
        return applyBatch(operations);
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        PluginProviderManager.onConfigurationChanged(newConfig);
    }

    @Override public void onLowMemory() {
        PluginProviderManager.onLowMemory();
    }

    @Override public void onTrimMemory(int level) {
        PluginProviderManager.onTrimMemory(level);
    }

    /** The installed plugin Provider, or null (reported) when this process cannot serve it. */
    private static ContentProvider provider(Uri routed) {
        return PluginProviderManager.providerOrNull(routed);
    }

    private static FileNotFoundException unavailable(Uri uri) {
        return new FileNotFoundException("Plugin ContentProvider is unavailable for " + uri);
    }

    private static Uri original(Uri routed) {
        return PluginProviderManager.restore(routed);
    }

    private static Uri routeResult(Uri original) {
        return original == null ? null : PluginProviderManager.route(original);
    }
}
