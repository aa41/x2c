package dev.x2c.plugin.loader;

import dev.x2c.runtime.X2cEvent.ErrorCodes;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Materializes the native libraries of one verified payload for the ABI of this process.
 *
 * <p>Android can only load a library from a file, so {@code lib/<abi>/lib*.so} entries of the
 * signed payload JAR are extracted next to it. The payload digest is the trust anchor: every call
 * compares the extracted files with the payload and rewrites anything missing, writable or
 * different, and removes files the payload does not name.</p>
 */
final class PluginNativeLibraries {
    static final String DIRECTORY = "lib";
    private static final Pattern ENTRY =
            Pattern.compile("lib/([A-Za-z0-9_-]+)/(lib[A-Za-z0-9._+-]+\\.so)");

    private PluginNativeLibraries() {}

    /**
     * Returns {@code <versionDirectory>/lib/<abi>} holding read-only copies of the payload's
     * libraries for the first matching entry of {@code processAbis}, or null when the payload
     * packages no native library.
     */
    static File sync(
            File payload,
            File versionDirectory,
            List<String> processAbis,
            long maxBytes,
            String label) throws PluginException, IOException {
        File root = new File(versionDirectory, DIRECTORY);
        // A payload that is not a ZIP cannot package libraries; DexClassLoader rejects it later.
        if (!isZip(payload)) {
            PluginStore.deleteRecursively(root);
            return null;
        }
        try (ZipFile zip = new ZipFile(payload)) {
            Map<String, List<ZipEntry>> byAbi = entriesByAbi(zip, label);
            if (byAbi.isEmpty()) {
                PluginStore.deleteRecursively(root);
                return null;
            }
            String abi = null;
            for (String candidate : processAbis) {
                if (byAbi.containsKey(candidate)) {
                    abi = candidate;
                    break;
                }
            }
            if (abi == null) {
                throw new PluginException(ErrorCodes.NATIVE_ABI_UNSUPPORTED,
                        "Plugin " + label + " packages native libraries for " + byAbi.keySet()
                                + ", but this process loads " + processAbis);
            }
            List<ZipEntry> selected = byAbi.get(abi);
            long total = 0L;
            for (ZipEntry entry : selected) {
                total += entry.getSize();
                if (entry.getSize() < 0 || total > maxBytes) {
                    throw new PluginException(ErrorCodes.DISK_QUOTA,
                            "Native libraries of " + label + " exceed " + maxBytes + " bytes");
                }
            }
            File target = new File(root, abi);
            if (!target.isDirectory()) {
                PluginStore.deleteRecursively(target);
                if (!target.mkdirs()) {
                    throw new IOException("Cannot create native library directory: " + target);
                }
            }
            Set<String> names = new HashSet<String>();
            for (ZipEntry entry : selected) {
                String name = entry.getName().substring(entry.getName().lastIndexOf('/') + 1);
                names.add(name);
                materialize(zip, entry, new File(target, name), label);
            }
            deleteExcept(target, names);
            Set<String> keep = new HashSet<String>();
            keep.add(abi);
            deleteExcept(root, keep);
            return target;
        }
    }

    private static Map<String, List<ZipEntry>> entriesByAbi(ZipFile zip, String label)
            throws PluginException {
        Map<String, List<ZipEntry>> byAbi = new TreeMap<String, List<ZipEntry>>();
        Set<String> seen = new HashSet<String>();
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            String name = entry.getName();
            if (!name.startsWith(DIRECTORY + "/") || entry.isDirectory()) continue;
            Matcher matcher = ENTRY.matcher(name);
            if (!matcher.matches() || !seen.add(name)) {
                throw new PluginException(ErrorCodes.NATIVE_LIBRARY_INVALID,
                        "Plugin " + label + " has an invalid native library entry: " + name);
            }
            List<ZipEntry> libraries = byAbi.get(matcher.group(1));
            if (libraries == null) {
                libraries = new ArrayList<ZipEntry>();
                byAbi.put(matcher.group(1), libraries);
            }
            libraries.add(entry);
        }
        return byAbi;
    }

    private static void materialize(ZipFile zip, ZipEntry entry, File file, String label)
            throws PluginException, IOException {
        if (file.isFile() && !file.canWrite() && file.length() == entry.getSize()
                && sameContent(zip, entry, file)) {
            return;
        }
        File temporary = new File(file.getPath() + ".tmp");
        PluginStore.deleteRecursively(temporary);
        long written = 0L;
        try (InputStream input = zip.getInputStream(entry);
             FileOutputStream output = PluginStore.openReadOnlyForWrite(temporary)) {
            byte[] buffer = new byte[16384];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                written += count;
                if (written > entry.getSize()) break;
                output.write(buffer, 0, count);
            }
            output.getFD().sync();
        } catch (IOException | RuntimeException | Error error) {
            temporary.delete();
            throw error;
        }
        if (written != entry.getSize()) {
            temporary.delete();
            throw new PluginException(ErrorCodes.NATIVE_LIBRARY_INVALID,
                    "Plugin " + label + " declares a wrong size for " + entry.getName());
        }
        PluginStore.deleteRecursively(file);
        if (!temporary.renameTo(file)) {
            temporary.delete();
            throw new IOException("Cannot install native library: " + file);
        }
    }

    private static boolean sameContent(ZipFile zip, ZipEntry entry, File file) throws IOException {
        try (InputStream expected = zip.getInputStream(entry);
             InputStream actual = new FileInputStream(file)) {
            byte[] left = new byte[16384];
            byte[] right = new byte[16384];
            while (true) {
                int count = readFully(expected, left);
                if (count != readFully(actual, right)) return false;
                for (int index = 0; index < count; index++) {
                    if (left[index] != right[index]) return false;
                }
                if (count < left.length) return true;
            }
        }
    }

    private static int readFully(InputStream input, byte[] buffer) throws IOException {
        int total = 0;
        while (total < buffer.length) {
            int count = input.read(buffer, total, buffer.length - total);
            if (count < 0) break;
            total += count;
        }
        return total;
    }

    private static void deleteExcept(File directory, Set<String> keep) {
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (!keep.contains(child.getName())) PluginStore.deleteRecursively(child);
        }
    }

    private static boolean isZip(File file) throws IOException {
        try (InputStream input = new FileInputStream(file)) {
            byte[] magic = new byte[4];
            return readFully(input, magic) == 4
                    && magic[0] == 'P' && magic[1] == 'K' && magic[2] == 3 && magic[3] == 4;
        }
    }
}
