package dev.x2c.plugin.loader;

import dev.x2c.plugin.api.PluginActivityRegistry;
import dev.x2c.runtime.X2cEvent.ErrorCodes;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;

/**
 * App-private, pure-Java store of verified plugin payloads plus the monotonic accepted-version record.
 *
 * <p>Layout under {@link #root()}: {@code <pluginId>/<versionCode>-<versionName>/payload.dex.jar}
 * (read-only before the first byte is written, fsynced, atomically renamed) with its signed
 * {@code descriptor} and {@code signature}; {@code lib/<abi>/} next to the payload holds the
 * read-only native libraries extracted from it for this process; {@code versions.properties} holds
 * the highest accepted versionCode and digest per plugin; {@code .downloads/} holds resumable
 * partial downloads.</p>
 */
public final class PluginStore {
    static final String PAYLOAD_FILE = "payload.dex.jar";
    static final String DESCRIPTOR_FILE = "descriptor";
    static final String SIGNATURE_FILE = "signature";
    static final String DOWNLOADS_DIRECTORY = ".downloads";
    private static final String VERSIONS_FILE = "versions.properties";
    private static final Object LOCK = new Object();

    private static final long DEFAULT_MAX_NATIVE_BYTES = 256L * 1024 * 1024;

    private final File root;
    private final List<String> nativeAbis;
    private final long maxNativeBytes;

    /** A store that rejects payloads packaging native libraries (no loadable ABI is known). */
    public PluginStore(File root) {
        this(root, Collections.<String>emptyList(), DEFAULT_MAX_NATIVE_BYTES);
    }

    /**
     * @param nativeAbis ABIs this process can load, most preferred first; see {@link NativeAbis}
     * @param maxNativeBytes upper bound for the extracted native libraries of one payload
     */
    public PluginStore(File root, List<String> nativeAbis, long maxNativeBytes) {
        this.root = Objects.requireNonNull(root, "root");
        this.nativeAbis = Collections.unmodifiableList(new ArrayList<String>(
                Objects.requireNonNull(nativeAbis, "nativeAbis")));
        if (maxNativeBytes < 1L) throw new IllegalArgumentException("maxNativeBytes must be positive");
        this.maxNativeBytes = maxNativeBytes;
    }

    public File root() {
        return root;
    }

    File downloadsDirectory() {
        return new File(root, DOWNLOADS_DIRECTORY);
    }

    File versionDirectory(PluginDescriptor descriptor) {
        return new File(new File(root, descriptor.pluginId), descriptor.installationDirectoryName());
    }

    /** Publisher signature, host runtime ABI and monotonic version checks; no payload I/O. */
    public void verifyMetadata(PluginDescriptor descriptor, byte[] signature, PublicKey publisherKey)
            throws PluginException {
        if (descriptor == null) {
            throw new PluginException(ErrorCodes.CONFIG_INVALID, "Plugin descriptor is missing");
        }
        try {
            PluginSignatureVerifier.verify(descriptor, signature, publisherKey);
        } catch (GeneralSecurityException error) {
            throw new PluginException(ErrorCodes.SIGNATURE_INVALID,
                    "Plugin publisher signature is invalid: " + descriptor.pluginId, error);
        }
        if (descriptor.runtimeAbiVersion != PluginActivityRegistry.CURRENT_RUNTIME_ABI) {
            throw new PluginException(ErrorCodes.ABI_MISMATCH,
                    "Plugin runtime ABI mismatch: host=" + PluginActivityRegistry.CURRENT_RUNTIME_ABI
                            + ", plugin=" + descriptor.runtimeAbiVersion);
        }
        synchronized (LOCK) {
            checkVersion(readVersions(), descriptor);
        }
    }

    /** Highest accepted versionCode for {@code pluginId}, or -1. */
    public long acceptedVersion(String pluginId) throws PluginException {
        synchronized (LOCK) {
            return parseVersion(readVersions(), pluginId);
        }
    }

    /** Seeds a record migrated from an older store; never lowers an existing record. */
    void seedAcceptedVersion(String pluginId, long versionCode, String sha256) throws IOException {
        synchronized (LOCK) {
            Properties versions;
            try {
                versions = readVersions();
            } catch (PluginException unreadable) {
                throw new IOException(unreadable.getMessage(), unreadable);
            }
            if (versions.getProperty(versionKey(pluginId)) != null) return;
            versions.setProperty(versionKey(pluginId), String.valueOf(versionCode));
            versions.setProperty(digestKey(pluginId), sha256);
            writeVersions(versions);
        }
    }

    /**
     * Verifies metadata, streams the payload into a read-only file while hashing it, extracts its
     * native libraries for this process and records the accepted version. Reinstalling the same
     * version with the same digest is allowed.
     */
    public PluginPackage install(
            PluginDescriptor descriptor, byte[] signature, PublicKey publisherKey,
            InputStream payload) throws PluginException {
        if (payload == null) {
            throw new PluginException(ErrorCodes.INSTALL_IO, "Plugin payload stream is missing");
        }
        verifyMetadata(descriptor, signature, publisherKey);
        synchronized (LOCK) {
            Properties versions = readVersions();
            checkVersion(versions, descriptor);
            File directory = versionDirectory(descriptor);
            File installed = null;
            File nativeLibraries;
            boolean recorded = false;
            try {
                installed = writePayload(directory, descriptor, payload);
                nativeLibraries = syncNativeLibraries(descriptor, installed);
                writeSmallFile(new File(directory, DESCRIPTOR_FILE), descriptor.signedBytes());
                writeSmallFile(new File(directory, SIGNATURE_FILE), signature);
                // checkVersion guarantees versionCode >= the accepted record.
                versions.setProperty(versionKey(descriptor.pluginId),
                        String.valueOf(descriptor.versionCode));
                versions.setProperty(digestKey(descriptor.pluginId), descriptor.sha256);
                writeVersions(versions);
                recorded = true;
            } catch (IOException error) {
                throw new PluginException(ErrorCodes.INSTALL_IO,
                        "Cannot install plugin " + descriptor.pluginId + '@'
                                + descriptor.versionCode + ": " + error.getMessage(), error);
            } finally {
                if (installed != null && !recorded) {
                    // Never keep a payload this process cannot run completely, nor one whose
                    // version was not recorded: a later sync would reuse it without advancing
                    // the downgrade record, re-admitting older signed versions.
                    deleteRecursively(directory);
                }
            }
            return new PluginPackage(descriptor, installed, nativeLibraries);
        }
    }

    /**
     * Opens an already installed payload after re-verifying metadata and the payload digest, and
     * restores its extracted native libraries from the verified payload when they were removed or
     * modified. Returns null when this exact version is not installed.
     */
    public PluginPackage openInstalled(
            PluginDescriptor descriptor, byte[] signature, PublicKey publisherKey)
            throws PluginException {
        verifyMetadata(descriptor, signature, publisherKey);
        File installed = new File(versionDirectory(descriptor), PAYLOAD_FILE);
        if (!installed.isFile()) return null;
        String actual;
        try {
            actual = sha256(installed);
        } catch (IOException error) {
            throw new PluginException(ErrorCodes.INSTALLED_PAYLOAD_INVALID,
                    "Cannot read installed plugin payload: " + installed, error);
        }
        if (!descriptor.sha256.equals(actual) || installed.canWrite()) {
            deleteRecursively(versionDirectory(descriptor));
            throw new PluginException(ErrorCodes.INSTALLED_PAYLOAD_INVALID,
                    "Installed plugin payload was modified and has been removed: "
                            + descriptor.pluginId + '@' + descriptor.versionCode);
        }
        File nativeLibraries;
        try {
            synchronized (LOCK) {
                nativeLibraries = syncNativeLibraries(descriptor, installed);
            }
        } catch (IOException error) {
            throw new PluginException(ErrorCodes.INSTALL_IO,
                    "Cannot prepare native libraries of " + descriptor.pluginId + '@'
                            + descriptor.versionCode + ": " + error.getMessage(), error);
        }
        return new PluginPackage(descriptor, installed, nativeLibraries);
    }

    private File syncNativeLibraries(PluginDescriptor descriptor, File installed)
            throws PluginException, IOException {
        return PluginNativeLibraries.sync(installed, versionDirectory(descriptor), nativeAbis,
                maxNativeBytes, descriptor.pluginId + '@' + descriptor.versionCode);
    }

    /**
     * Writes the signed descriptor and signature next to an installed payload when missing, so a
     * payload installed by an older store can still serve the timeout fallback.
     */
    void ensureMetadataFiles(PluginDescriptor descriptor, byte[] signature) throws IOException {
        File directory = versionDirectory(descriptor);
        File descriptorFile = new File(directory, DESCRIPTOR_FILE);
        File signatureFile = new File(directory, SIGNATURE_FILE);
        if (!descriptorFile.isFile()) writeSmallFile(descriptorFile, descriptor.signedBytes());
        if (!signatureFile.isFile()) writeSmallFile(signatureFile, signature);
    }

    /** Total bytes currently stored, including partial downloads. */
    public long usageBytes() {
        return sizeOf(root);
    }

    /**
     * Deletes every installed version and plugin directory not listed in {@code keep}
     * (pluginId -> version directory names). Partial downloads are handled by the repository.
     * Returns freed bytes.
     */
    long deleteInstalledExcept(Map<String, Set<String>> keep) {
        long freed = 0L;
        File[] plugins = root.listFiles();
        if (plugins == null) return 0L;
        synchronized (LOCK) {
            for (File plugin : plugins) {
                if (!plugin.isDirectory() || plugin.getName().startsWith(".")) continue;
                Set<String> versions = keep.get(plugin.getName());
                if (versions == null) {
                    freed += sizeOf(plugin);
                    deleteRecursively(plugin);
                    continue;
                }
                File[] installed = plugin.listFiles();
                if (installed == null) continue;
                for (File version : installed) {
                    if (!versions.contains(version.getName())) {
                        freed += sizeOf(version);
                        deleteRecursively(version);
                    }
                }
            }
        }
        return freed;
    }

    static String sha256(File file) throws IOException {
        try (InputStream input = new BufferedInputStream(new FileInputStream(file))) {
            MessageDigest digest = newDigest();
            byte[] buffer = new byte[16384];
            int count;
            while ((count = input.read(buffer)) >= 0) digest.update(buffer, 0, count);
            return hex(digest.digest());
        }
    }

    static long sizeOf(File file) {
        if (file.isFile()) return file.length();
        long total = 0L;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) total += sizeOf(child);
        return total;
    }

    static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        file.delete();
    }

    private File writePayload(File directory, PluginDescriptor descriptor, InputStream payload)
            throws IOException, PluginException {
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Cannot create plugin directory: " + directory);
        }
        File temporary = new File(directory, PAYLOAD_FILE + ".tmp");
        File installed = new File(directory, PAYLOAD_FILE);
        if (temporary.exists() && !temporary.delete()) {
            throw new IOException("Cannot remove stale plugin payload: " + temporary);
        }
        MessageDigest digest = newDigest();
        try (InputStream input = new BufferedInputStream(payload);
             FileOutputStream file = openReadOnlyForWrite(temporary);
             BufferedOutputStream output = new BufferedOutputStream(file)) {
            byte[] buffer = new byte[16384];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                digest.update(buffer, 0, count);
                output.write(buffer, 0, count);
            }
            output.flush();
            file.getFD().sync();
        } catch (IOException | RuntimeException | Error error) {
            temporary.delete();
            throw error;
        }
        if (!descriptor.sha256.equals(hex(digest.digest()))) {
            temporary.delete();
            throw new PluginException(ErrorCodes.DIGEST_MISMATCH,
                    "Plugin payload SHA-256 is invalid: " + descriptor.pluginId + '@'
                            + descriptor.versionCode);
        }
        if (installed.exists() && !installed.delete()) {
            temporary.delete();
            throw new IOException("Cannot replace installed plugin: " + installed);
        }
        if (!temporary.renameTo(installed)) {
            temporary.delete();
            throw new IOException("Cannot atomically install plugin: " + installed);
        }
        return installed;
    }

    /**
     * Android 14 rejects writable dynamic DEX files and Android 17 writable native libraries; mark
     * the file read-only before writing any byte.
     */
    static FileOutputStream openReadOnlyForWrite(File file) throws IOException {
        FileOutputStream output = new FileOutputStream(file);
        if (!file.setReadOnly()) {
            try {
                output.close();
            } finally {
                file.delete();
            }
            throw new IOException("Cannot mark dynamic-code file read-only before writing: " + file);
        }
        return output;
    }

    private static void checkVersion(Properties versions, PluginDescriptor descriptor)
            throws PluginException {
        long accepted = parseVersion(versions, descriptor.pluginId);
        if (descriptor.versionCode < accepted) {
            throw new PluginException(ErrorCodes.DOWNGRADE_REJECTED,
                    "Plugin downgrade rejected for " + descriptor.pluginId + ": "
                            + descriptor.versionCode + " < " + accepted
                            + ". Roll back by re-signing known-good bytes with a higher versionCode.");
        }
        if (descriptor.versionCode == accepted) {
            String acceptedDigest = versions.getProperty(digestKey(descriptor.pluginId));
            if (acceptedDigest != null && !acceptedDigest.equals(descriptor.sha256)) {
                throw new PluginException(ErrorCodes.VERSION_REUSED,
                        "Plugin versionCode was reused with different content: "
                                + descriptor.pluginId + '@' + descriptor.versionCode);
            }
        }
    }

    private static long parseVersion(Properties versions, String pluginId)
            throws PluginException {
        String value = versions.getProperty(versionKey(pluginId));
        if (value == null) return -1L;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException error) {
            // Fail closed: a corrupt record must never read as "no version accepted yet".
            throw new PluginException(ErrorCodes.INSTALL_IO,
                    "Corrupt plugin version record for " + pluginId + ": " + value, error);
        }
    }

    private Properties readVersions() throws PluginException {
        Properties versions = new Properties();
        File file = new File(root, VERSIONS_FILE);
        if (!file.isFile()) return versions;
        try (InputStream input = new FileInputStream(file)) {
            versions.load(input);
        } catch (IOException | IllegalArgumentException error) {
            // IllegalArgumentException: a malformed unicode escape in a damaged file.
            throw new PluginException(ErrorCodes.INSTALL_IO,
                    "Cannot read plugin version record: " + file, error);
        }
        return versions;
    }

    private void writeVersions(Properties versions) throws IOException {
        if (!root.isDirectory() && !root.mkdirs()) {
            throw new IOException("Cannot create plugin store: " + root);
        }
        File temporary = new File(root, VERSIONS_FILE + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            versions.store(output, "X2C accepted plugin versions; never lower these values");
            output.getFD().sync();
        }
        File target = new File(root, VERSIONS_FILE);
        // rename(2) replaces the target atomically. Never delete it first: losing the record
        // would reset every accepted version and re-admit downgrades.
        if (!temporary.renameTo(target)) {
            temporary.delete();
            throw new IOException("Cannot persist plugin version record: " + target);
        }
    }

    static void writeSmallFile(File file, byte[] bytes) throws IOException {
        File temporary = new File(file.getPath() + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(bytes);
            output.getFD().sync();
        }
        if (!temporary.renameTo(file)) {
            file.delete();
            if (!temporary.renameTo(file)) throw new IOException("Cannot write " + file);
        }
    }

    private static String versionKey(String pluginId) {
        return pluginId + ".versionCode";
    }

    private static String digestKey(String pluginId) {
        return pluginId + ".sha256";
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return result.toString();
    }
}
