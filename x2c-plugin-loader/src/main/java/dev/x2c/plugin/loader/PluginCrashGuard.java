package dev.x2c.plugin.loader;

import dev.x2c.runtime.X2cEvent;
import dev.x2c.runtime.X2cEvent.ErrorCodes;
import dev.x2c.runtime.X2cMonitor;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * Stops a plugin version, or one of its pages, that repeatedly kills the process while it opens.
 *
 * <p>A marker file exists only while such a window is open. A marker found by the next process means
 * the previous one died inside the window, whatever the cause: a Java exception, a native crash or
 * an ANR kill. Deaths are counted per scope: loading the plugin ({@link #SCOPE_LOAD}), or one page
 * identified by its Activity class, so a healthy home page neither hides nor suffers from a
 * crashing detail page. After {@code maxCrashes} consecutive deaths the scope is refused for this
 * exact version until {@code cooldownMs} has passed, then it gets one more attempt. Nothing is rolled back and no other
 * version is selected; that stays a server decision, and a new versionCode starts clean.</p>
 *
 * <p>Best effort by design: I/O failures disable the protection, never the plugin.</p>
 */
public final class PluginCrashGuard {
    /** From creating the plugin ClassLoader to the installed component registry. */
    public static final String SCOPE_LOAD = "load";

    interface Clock {
        long nowMs();
    }

    private static final String COUNTS_FILE = "crashes.properties";
    private static final String MARKER_SUFFIX = ".open";

    private final File directory;
    private final int pid;
    private final int maxCrashes;
    private final long cooldownMs;
    private final Clock clock;
    private final Properties counts = new Properties();

    PluginCrashGuard(File directory, int pid, int maxCrashes, long cooldownMs, Clock clock) {
        this.directory = directory;
        this.pid = pid;
        this.maxCrashes = maxCrashes;
        this.cooldownMs = cooldownMs;
        this.clock = clock;
        if (maxCrashes > 0) {
            readCounts();
            recover();
        }
    }

    /** Opens the window; {@link #end} must follow unless the process dies. */
    public synchronized void begin(String scope, String pluginId, long versionCode) {
        if (maxCrashes <= 0) return;
        if (!directory.isDirectory() && !directory.mkdirs()) return;
        try (FileOutputStream output = new FileOutputStream(marker(scope, pluginId, versionCode))) {
            // No fsync: the page cache survives the death of this process.
            output.write(String.valueOf(pid).getBytes("US-ASCII"));
        } catch (IOException unavailable) {
            // Unprotected window; see the class comment.
        }
    }

    /**
     * Closes the window. Only a success resets the crash count; a contained failure is neither a
     * crash nor evidence that the version works.
     */
    public synchronized void end(
            String scope, String pluginId, long versionCode, boolean succeeded) {
        if (maxCrashes <= 0) return;
        marker(scope, pluginId, versionCode).delete();
        String key = key(scope, pluginId, versionCode);
        if (succeeded && counts.remove(key + ".count") != null) {
            counts.remove(key + ".last");
            writeCounts();
        }
    }

    public synchronized boolean isBlocked(String scope, String pluginId, long versionCode) {
        String key = key(scope, pluginId, versionCode);
        if (maxCrashes <= 0 || number(key + ".count") < maxCrashes) return false;
        long elapsed = clock.nowMs() - number(key + ".last");
        // A clock set backwards must not block the version forever.
        return elapsed >= 0 && elapsed < cooldownMs;
    }

    /** Turns markers left by dead processes into crash counts. */
    private void recover() {
        File[] files = directory.listFiles();
        if (files == null) return;
        boolean changed = false;
        for (File file : files) {
            String name = file.getName();
            if (!name.endsWith(MARKER_SUFFIX)) continue;
            String[] parts = name.substring(0, name.length() - MARKER_SUFFIX.length()).split("@");
            if (parts.length != 3) {
                file.delete();
                continue;
            }
            // Another live process of this application owns its open window.
            if (isOtherLiveProcess(file)) continue;
            file.delete();
            long versionCode;
            try {
                versionCode = Long.parseLong(parts[2]);
            } catch (NumberFormatException malformed) {
                continue;
            }
            String key = key(parts[0], parts[1], versionCode);
            long count = number(key + ".count") + 1L;
            counts.setProperty(key + ".count", String.valueOf(count));
            counts.setProperty(key + ".last", String.valueOf(clock.nowMs()));
            changed = true;
            X2cMonitor.report(X2cEvent.builder("x2c.plugin.crash_guard")
                    .plugin(parts[1], versionCode)
                    .failure(count >= maxCrashes ? ErrorCodes.PLUGIN_CRASH_BLOCKED
                            : ErrorCodes.PLUGIN_CRASHED, null)
                    .attribute("scope", parts[0])
                    .attribute("consecutiveCrashes", count));
        }
        if (changed) writeCounts();
    }

    private boolean isOtherLiveProcess(File marker) {
        try (InputStream input = new FileInputStream(marker)) {
            byte[] bytes = new byte[16];
            int length = input.read(bytes);
            int owner = Integer.parseInt(new String(bytes, 0, Math.max(0, length), "US-ASCII"));
            // Android only exposes processes of the same UID here, so a recycled PID of another
            // application does not count.
            return owner != pid && new File("/proc/" + owner).exists();
        } catch (IOException | NumberFormatException unreadable) {
            return false;
        }
    }

    private long number(String key) {
        try {
            return Long.parseLong(counts.getProperty(key, "0"));
        } catch (NumberFormatException corrupt) {
            return 0L;
        }
    }

    private void readCounts() {
        File file = new File(directory, COUNTS_FILE);
        if (!file.isFile()) return;
        try (InputStream input = new FileInputStream(file)) {
            counts.load(input);
        } catch (IOException | IllegalArgumentException corrupt) {
            counts.clear();
        }
    }

    private void writeCounts() {
        try {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            counts.store(bytes, null);
            PluginStore.writeSmallFile(new File(directory, COUNTS_FILE), bytes.toByteArray());
        } catch (IOException unavailable) {
            // The counts of this process stay in memory.
        }
    }

    private File marker(String scope, String pluginId, long versionCode) {
        return new File(directory, key(scope, pluginId, versionCode) + MARKER_SUFFIX);
    }

    private static String key(String scope, String pluginId, long versionCode) {
        return scope + '@' + pluginId + '@' + versionCode;
    }
}
