package dev.x2c.plugin.loader;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import dev.x2c.runtime.PluginClassLoader;
import dev.x2c.runtime.X2C;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.PublicKey;

/**
 * Installs server-delivered code only after digest and publisher-signature verification.
 *
 * <p>Low-level entry point for hosts that manage delivery themselves. Most hosts should use
 * {@code X2cPluginManager}, which adds server-authoritative activation, resumable downloads,
 * quota and cleanup on top of the same {@link PluginStore}.</p>
 */
public final class SignedPluginInstaller {
    static final String STORE_DIRECTORY = "x2c-plugins";
    private static final long MAX_NATIVE_BYTES = 256L * 1024 * 1024;
    /** Pre-0.3 accepted-version record; migrated into {@link PluginStore} on first use. */
    private static final String LEGACY_VERSION_STORE = "dev.x2c.plugin.installed_versions";

    private SignedPluginInstaller() {}

    /** App-private plugin store shared by this installer and the plugin manager. */
    public static PluginStore store(Context context) {
        Context app = context.getApplicationContext() == null
                ? context : context.getApplicationContext();
        return new PluginStore(new File(app.getFilesDir(), STORE_DIRECTORY),
                NativeAbis.ofProcess(app), MAX_NATIVE_BYTES);
    }

    public static PluginPackage install(
            Context context,
            PluginDescriptor descriptor,
            InputStream dexPayload,
            byte[] signature,
            PublicKey publisherKey) throws IOException, GeneralSecurityException {
        if (context == null || descriptor == null || dexPayload == null) {
            throw new IOException("Context, descriptor and payload are required");
        }
        PluginStore store = store(context);
        migrateLegacyVersion(context, store, descriptor.pluginId);
        try {
            return store.install(descriptor, signature, publisherKey, dexPayload);
        } catch (PluginException error) {
            if (error.isSecurityFailure()) {
                GeneralSecurityException security = new GeneralSecurityException(error.getMessage());
                security.initCause(error);
                throw security;
            }
            throw new IOException(error.getMessage(), error);
        }
    }

    /** The checked exception makes hosts that manage delivery themselves handle a failed load. */
    public static PluginClassLoader createClassLoader(Context context, PluginPackage plugin)
            throws IOException {
        if (context == null || plugin == null) {
            throw new IOException("Context and plugin package are required");
        }
        File optimized = new File(context.getCodeCacheDir(),
                "x2c-plugins/" + plugin.pluginId + "/" + plugin.versionCode);
        // API 26+ ignores the optimized directory, so failing to create it must not matter there.
        if (Build.VERSION.SDK_INT < 26 && !optimized.isDirectory() && !optimized.mkdirs()) {
            throw new IOException("Cannot create plugin code-cache directory: " + optimized);
        }
        // System.loadLibrary called by a plugin class resolves against this directory only.
        String librarySearchPath = plugin.nativeLibraryDirectory == null
                ? null : plugin.nativeLibraryDirectory.getAbsolutePath();
        try {
            return X2C.createPluginClassLoader(plugin.dexFile.getAbsolutePath(),
                    optimized.getAbsolutePath(), librarySearchPath);
        } catch (RuntimeException | LinkageError failure) {
            throw new IOException("Cannot create the plugin ClassLoader for " + plugin.pluginId,
                    failure);
        }
    }

    /** Carries an older SharedPreferences downgrade record into the store; never lowers it. */
    public static void migrateLegacyVersion(Context context, String pluginId) throws IOException {
        if (context == null) throw new IOException("Context is required");
        migrateLegacyVersion(context, store(context), pluginId);
    }

    static void migrateLegacyVersion(Context context, PluginStore store, String pluginId)
            throws IOException {
        Context app = context.getApplicationContext() == null
                ? context : context.getApplicationContext();
        SharedPreferences legacy =
                app.getSharedPreferences(LEGACY_VERSION_STORE, Context.MODE_PRIVATE);
        long versionCode = legacy.getLong(pluginId + ".versionCode", -1L);
        String digest = legacy.getString(pluginId + ".sha256", null);
        if (versionCode > 0 && digest != null) {
            store.seedAcceptedVersion(pluginId, versionCode, digest);
        }
    }
}
