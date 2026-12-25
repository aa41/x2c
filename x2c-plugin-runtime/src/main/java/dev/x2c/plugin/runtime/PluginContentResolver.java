package dev.x2c.plugin.runtime;

import android.annotation.TargetApi;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.OperationApplicationException;
import android.content.res.AssetFileDescriptor;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Size;
import dev.x2c.runtime.X2cSafety;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Static bytecode-rewrite targets for ContentResolver URI virtualization.
 *
 * <p>An overload the running Android version does not have is served by its older equivalent. When
 * there is none, the call is reported and answered like a Provider without a result.</p>
 */
public final class PluginContentResolver {
    // ContentResolver.QUERY_ARG_SQL_*, declared since API 26.
    private static final String SQL_SELECTION = "android:query-arg-sql-selection";
    private static final String SQL_SELECTION_ARGS = "android:query-arg-sql-selection-args";
    private static final String SQL_SORT_ORDER = "android:query-arg-sql-sort-order";

    /** Observers registered on plugin URIs, until they are unregistered. */
    private static final Map<ContentObserver, RoutedObserver> OBSERVERS =
            new IdentityHashMap<ContentObserver, RoutedObserver>();

    private PluginContentResolver() {}

    public static Cursor query(
            ContentResolver resolver,
            Uri uri,
            String[] projection,
            String selection,
            String[] selectionArgs,
            String sortOrder) {
        return resolver.query(route(uri), projection, selection, selectionArgs, sortOrder);
    }

    public static Cursor query(
            ContentResolver resolver,
            Uri uri,
            String[] projection,
            String selection,
            String[] selectionArgs,
            String sortOrder,
            CancellationSignal signal) {
        return resolver.query(
                route(uri), projection, selection, selectionArgs, sortOrder, signal);
    }

    @TargetApi(26)
    public static Cursor query(
            ContentResolver resolver,
            Uri uri,
            String[] projection,
            Bundle queryArgs,
            CancellationSignal signal) {
        if (Build.VERSION.SDK_INT < 26) {
            Bundle args = queryArgs == null ? new Bundle() : queryArgs;
            return resolver.query(route(uri), projection, args.getString(SQL_SELECTION),
                    args.getStringArray(SQL_SELECTION_ARGS), args.getString(SQL_SORT_ORDER), signal);
        }
        return resolver.query(route(uri), projection, queryArgs, signal);
    }

    public static String getType(ContentResolver resolver, Uri uri) {
        return resolver.getType(route(uri));
    }

    public static String[] getStreamTypes(
            ContentResolver resolver, Uri uri, String mimeTypeFilter) {
        return resolver.getStreamTypes(route(uri), mimeTypeFilter);
    }

    public static Uri insert(ContentResolver resolver, Uri uri, ContentValues values) {
        return restoreNullable(resolver.insert(route(uri), values));
    }

    @TargetApi(30)
    public static Uri insert(
            ContentResolver resolver, Uri uri, ContentValues values, Bundle extras) {
        if (Build.VERSION.SDK_INT < 30) return insert(resolver, uri, values);
        return restoreNullable(resolver.insert(route(uri), values, extras));
    }

    public static int bulkInsert(ContentResolver resolver, Uri uri, ContentValues[] values) {
        return resolver.bulkInsert(route(uri), values);
    }

    public static int delete(
            ContentResolver resolver, Uri uri, String selection, String[] selectionArgs) {
        return resolver.delete(route(uri), selection, selectionArgs);
    }

    @TargetApi(30)
    public static int delete(ContentResolver resolver, Uri uri, Bundle extras) {
        if (Build.VERSION.SDK_INT < 30) {
            // Without a translatable selection the old overload would delete every row.
            String selection = extras == null ? null : extras.getString(SQL_SELECTION);
            if (selection == null) return unsupported("delete(Bundle)", 0);
            return delete(resolver, uri, selection, extras.getStringArray(SQL_SELECTION_ARGS));
        }
        return resolver.delete(route(uri), extras);
    }

    public static int update(
            ContentResolver resolver,
            Uri uri,
            ContentValues values,
            String selection,
            String[] selectionArgs) {
        return resolver.update(route(uri), values, selection, selectionArgs);
    }

    @TargetApi(30)
    public static int update(
            ContentResolver resolver, Uri uri, ContentValues values, Bundle extras) {
        if (Build.VERSION.SDK_INT < 30) {
            String selection = extras == null ? null : extras.getString(SQL_SELECTION);
            if (selection == null) return unsupported("update(Bundle)", 0);
            return update(resolver, uri, values, selection,
                    extras.getStringArray(SQL_SELECTION_ARGS));
        }
        return resolver.update(route(uri), values, extras);
    }

    public static Bundle call(
            ContentResolver resolver,
            Uri uri,
            String method,
            String arg,
            Bundle extras) {
        Uri routed = route(uri);
        // Providers outside the plugin must receive the caller's extras untouched.
        if (routed == uri) return resolver.call(uri, method, arg, extras);
        Bundle routedExtras = extras == null ? new Bundle() : new Bundle(extras);
        routedExtras.putString(PluginProviderManager.CALL_URI_KEY, uri.toString());
        Bundle result = resolver.call(routed, method, arg, routedExtras);
        setResultClassLoader(result, uri.getAuthority());
        return result;
    }

    @TargetApi(29)
    public static Bundle call(
            ContentResolver resolver,
            String authority,
            String method,
            String arg,
            Bundle extras) {
        if (Build.VERSION.SDK_INT < 29) {
            return call(resolver, new Uri.Builder().scheme("content").authority(authority).build(),
                    method, arg, extras);
        }
        if (PluginProviderManager.classLoaderForAuthority(authority) == null) {
            return resolver.call(authority, method, arg, extras);
        }
        Uri original = new Uri.Builder().scheme("content").authority(authority).build();
        Bundle routedExtras = extras == null ? new Bundle() : new Bundle(extras);
        routedExtras.putString(PluginProviderManager.CALL_URI_KEY, original.toString());
        Bundle result = resolver.call(
                PluginProviderManager.containerAuthority(), method, arg, routedExtras);
        setResultClassLoader(result, authority);
        return result;
    }

    public static ContentProviderResult[] applyBatch(
            ContentResolver resolver,
            String authority,
            ArrayList<ContentProviderOperation> operations)
            throws OperationApplicationException, RemoteException {
        ContentProviderResult[] result = PluginProviderManager.applyBatch(authority, operations);
        return result == null ? resolver.applyBatch(authority, operations) : result;
    }

    public static Uri canonicalize(ContentResolver resolver, Uri uri) {
        return restoreNullable(resolver.canonicalize(route(uri)));
    }

    public static Uri uncanonicalize(ContentResolver resolver, Uri uri) {
        return restoreNullable(resolver.uncanonicalize(route(uri)));
    }

    @TargetApi(26)
    public static boolean refresh(
            ContentResolver resolver, Uri uri, Bundle extras, CancellationSignal signal) {
        if (Build.VERSION.SDK_INT < 26) return unsupported("refresh", false);
        return resolver.refresh(route(uri), extras, signal);
    }

    public static void notifyChange(
            ContentResolver resolver, Uri uri, ContentObserver observer) {
        resolver.notifyChange(route(uri), routed(observer));
    }

    public static void notifyChange(
            ContentResolver resolver,
            Uri uri,
            ContentObserver observer,
            boolean syncToNetwork) {
        resolver.notifyChange(route(uri), routed(observer), syncToNetwork);
    }

    @TargetApi(24)
    public static void notifyChange(
            ContentResolver resolver, Uri uri, ContentObserver observer, int flags) {
        if (Build.VERSION.SDK_INT < 24) {
            resolver.notifyChange(route(uri), routed(observer),
                    (flags & ContentResolver.NOTIFY_SYNC_TO_NETWORK) != 0);
            return;
        }
        resolver.notifyChange(route(uri), routed(observer), flags);
    }

    @TargetApi(30)
    public static void notifyChange(
            ContentResolver resolver,
            Collection<Uri> uris,
            ContentObserver observer,
            int flags) {
        if (Build.VERSION.SDK_INT < 30) {
            for (Uri uri : uris) notifyChange(resolver, uri, observer, flags);
            return;
        }
        List<Uri> routed = new ArrayList<Uri>(uris.size());
        for (Uri uri : uris) routed.add(route(uri));
        resolver.notifyChange(routed, routed(observer), flags);
    }

    public static void registerContentObserver(
            ContentResolver resolver,
            Uri uri,
            boolean notifyForDescendants,
            ContentObserver observer) {
        Uri routed = route(uri);
        if (routed == uri || observer == null) {
            resolver.registerContentObserver(uri, notifyForDescendants, observer);
            return;
        }
        RoutedObserver wrapper;
        synchronized (OBSERVERS) {
            wrapper = OBSERVERS.get(observer);
            if (wrapper == null) {
                wrapper = new RoutedObserver(observer);
                OBSERVERS.put(observer, wrapper);
            }
        }
        resolver.registerContentObserver(routed, notifyForDescendants, wrapper);
    }

    public static void unregisterContentObserver(
            ContentResolver resolver, ContentObserver observer) {
        RoutedObserver wrapper;
        synchronized (OBSERVERS) {
            wrapper = OBSERVERS.remove(observer);
        }
        if (wrapper != null) resolver.unregisterContentObserver(wrapper);
        // The same observer may watch host URIs too; unregistering an unknown one is a no-op.
        resolver.unregisterContentObserver(observer);
    }

    /** Lets notifyChange recognize the notifying observer by the instance that is registered. */
    private static ContentObserver routed(ContentObserver observer) {
        synchronized (OBSERVERS) {
            RoutedObserver wrapper = OBSERVERS.get(observer);
            return wrapper == null ? observer : wrapper;
        }
    }

    /** Reports changes of a routed URI under the plugin's own authority. */
    private static final class RoutedObserver extends ContentObserver {
        private final ContentObserver delegate;

        RoutedObserver(ContentObserver delegate) {
            super(null); // The delegate dispatches on its own Handler.
            this.delegate = delegate;
        }

        @Override public boolean deliverSelfNotifications() {
            return delegate.deliverSelfNotifications();
        }

        @Override public void onChange(boolean selfChange) {
            onChange(selfChange, null);
        }

        @SuppressWarnings("deprecation")
        @Override public void onChange(boolean selfChange, Uri uri) {
            delegate.dispatchChange(selfChange, restoreNullable(uri));
        }

        @TargetApi(30)
        @Override public void onChange(boolean selfChange, Uri uri, int flags) {
            delegate.dispatchChange(selfChange, restoreNullable(uri), flags);
        }
    }

    public static void setNotificationUri(Cursor cursor, ContentResolver resolver, Uri uri) {
        cursor.setNotificationUri(resolver, route(uri));
    }

    @TargetApi(29)
    public static void setNotificationUris(
            Cursor cursor, ContentResolver resolver, List<Uri> uris) {
        List<Uri> routed = new ArrayList<Uri>(uris.size());
        for (Uri uri : uris) routed.add(route(uri));
        if (Build.VERSION.SDK_INT >= 29) cursor.setNotificationUris(resolver, routed);
        else if (!routed.isEmpty()) cursor.setNotificationUri(resolver, routed.get(0));
    }

    public static Uri getNotificationUri(Cursor cursor) {
        return restoreNullable(cursor.getNotificationUri());
    }

    @TargetApi(29)
    public static List<Uri> getNotificationUris(Cursor cursor) {
        List<Uri> routed;
        if (Build.VERSION.SDK_INT >= 29) {
            routed = cursor.getNotificationUris();
        } else {
            Uri uri = cursor.getNotificationUri();
            routed = uri == null ? null : java.util.Collections.singletonList(uri);
        }
        if (routed == null) return null;
        List<Uri> result = new ArrayList<Uri>(routed.size());
        for (Uri uri : routed) result.add(restoreNullable(uri));
        return result;
    }

    public static InputStream openInputStream(ContentResolver resolver, Uri uri)
            throws FileNotFoundException {
        return resolver.openInputStream(route(uri));
    }

    public static OutputStream openOutputStream(ContentResolver resolver, Uri uri)
            throws FileNotFoundException {
        return resolver.openOutputStream(route(uri));
    }

    public static OutputStream openOutputStream(
            ContentResolver resolver, Uri uri, String mode) throws FileNotFoundException {
        return resolver.openOutputStream(route(uri), mode);
    }

    public static ParcelFileDescriptor openFileDescriptor(
            ContentResolver resolver, Uri uri, String mode) throws FileNotFoundException {
        return resolver.openFileDescriptor(route(uri), mode);
    }

    public static ParcelFileDescriptor openFileDescriptor(
            ContentResolver resolver,
            Uri uri,
            String mode,
            CancellationSignal signal) throws FileNotFoundException {
        return resolver.openFileDescriptor(route(uri), mode, signal);
    }

    public static AssetFileDescriptor openAssetFileDescriptor(
            ContentResolver resolver, Uri uri, String mode) throws FileNotFoundException {
        return resolver.openAssetFileDescriptor(route(uri), mode);
    }

    public static AssetFileDescriptor openAssetFileDescriptor(
            ContentResolver resolver,
            Uri uri,
            String mode,
            CancellationSignal signal) throws FileNotFoundException {
        return resolver.openAssetFileDescriptor(route(uri), mode, signal);
    }

    public static AssetFileDescriptor openTypedAssetFileDescriptor(
            ContentResolver resolver,
            Uri uri,
            String mimeType,
            Bundle options) throws FileNotFoundException {
        return resolver.openTypedAssetFileDescriptor(route(uri), mimeType, options);
    }

    public static AssetFileDescriptor openTypedAssetFileDescriptor(
            ContentResolver resolver,
            Uri uri,
            String mimeType,
            Bundle options,
            CancellationSignal signal) throws FileNotFoundException {
        return resolver.openTypedAssetFileDescriptor(
                route(uri), mimeType, options, signal);
    }

    @TargetApi(29)
    public static Bitmap loadThumbnail(
            ContentResolver resolver, Uri uri, Size size, CancellationSignal signal)
            throws IOException {
        if (Build.VERSION.SDK_INT < 29) {
            throw new IOException("ContentResolver.loadThumbnail requires Android API 29+");
        }
        return resolver.loadThumbnail(route(uri), size, signal);
    }

    public static void takePersistableUriPermission(
            ContentResolver resolver, Uri uri, int modeFlags) {
        resolver.takePersistableUriPermission(route(uri), modeFlags);
    }

    public static void releasePersistableUriPermission(
            ContentResolver resolver, Uri uri, int modeFlags) {
        resolver.releasePersistableUriPermission(route(uri), modeFlags);
    }

    @SuppressWarnings("deprecation")
    public static void startSync(ContentResolver resolver, Uri uri, Bundle extras) {
        resolver.startSync(route(uri), extras);
    }

    @SuppressWarnings("deprecation")
    public static void cancelSync(ContentResolver resolver, Uri uri) {
        resolver.cancelSync(route(uri));
    }

    public static Uri route(Uri uri) {
        return PluginProviderManager.route(uri);
    }

    public static Uri restore(Uri uri) {
        return PluginProviderManager.restore(uri);
    }

    private static Uri restoreNullable(Uri uri) {
        return uri == null ? null : restore(uri);
    }

    private static void setResultClassLoader(Bundle result, String authority) {
        if (result == null) return;
        ClassLoader loader = PluginProviderManager.classLoaderForAuthority(authority);
        if (loader != null) result.setClassLoader(loader);
    }

    private static <T> T unsupported(String operation, T result) {
        X2cSafety.misuse("ContentResolver." + operation,
                "Not available on Android API " + Build.VERSION.SDK_INT + "; returned " + result);
        return result;
    }
}
