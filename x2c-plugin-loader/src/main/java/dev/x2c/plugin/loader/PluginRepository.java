package dev.x2c.plugin.loader;

import dev.x2c.runtime.X2cEvent;
import dev.x2c.runtime.X2cEvent.ErrorCodes;
import dev.x2c.runtime.X2cMonitor;
import dev.x2c.runtime.X2cSafety;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Server-authoritative plugin delivery: applies the host-parsed configuration, downloads and
 * verifies payloads, and decides which plugins may load in this process.
 *
 * <p>Rules:</p>
 * <ul>
 *   <li>Nothing is loadable until {@link #applyConfig} ran for this process, or the host invoked
 *   {@link #applyTimeoutFallback} after its configuration request explicitly timed out.</li>
 *   <li>The fallback only reuses versions the server confirmed for the <em>same</em> host
 *   versionCode; after a host upgrade nothing loads until the server answers again.</li>
 *   <li>A version already loaded in this process is never replaced; a newer configured version is
 *   staged and reported as {@link State#PENDING_RESTART}.</li>
 *   <li>Rollback and disable are server actions. Lower or reused versions are rejected.</li>
 * </ul>
 *
 * <p>This class is pure Java and blocking; {@code X2cPluginManager} adds Android threading.</p>
 */
public final class PluginRepository {
    public enum State {
        /** Installed, verified and loadable in this process. */
        READY,
        /** Staged; this process keeps the already loaded version until the next cold start. */
        PENDING_RESTART,
        /** Not loadable; see {@link Outcome#error}. */
        FAILED
    }

    /** Per-plugin result of one {@link #applyConfig} call. */
    public static final class Outcome {
        public final String pluginId;
        public final long versionCode;
        public final State state;
        public final PluginException error;

        Outcome(String pluginId, long versionCode, State state, PluginException error) {
            this.pluginId = pluginId;
            this.versionCode = versionCode;
            this.state = state;
            this.error = error;
        }

        @Override public String toString() {
            return pluginId + '@' + versionCode + '=' + state
                    + (error == null ? "" : '(' + error.errorCode + ": " + error.getMessage() + ')');
        }
    }

    public static final class SyncResult {
        public final Map<String, Outcome> outcomes;

        SyncResult(Map<String, Outcome> outcomes) {
            this.outcomes = Collections.unmodifiableMap(outcomes);
        }

        public boolean isReady(String pluginId) {
            Outcome outcome = outcomes.get(pluginId);
            return outcome != null && outcome.state == State.READY;
        }

        @Override public String toString() {
            return outcomes.values().toString();
        }
    }

    /** Cooperative cancellation checked between download chunks and retries. */
    public interface Cancellation {
        boolean isCancelled();
    }

    private static final Cancellation NEVER = new Cancellation() {
        @Override public boolean isCancelled() { return false; }
    };
    private static final String CRASH_GUARD_DIRECTORY = ".crash-guard";
    private static final String CONFIRMED_FILE = "confirmed.properties";

    private final PluginStore store;
    private final Config config;
    private final Object syncLock = new Object();
    /** pluginId -> spec this process may load; null until configured. */
    private Map<String, ActiveEntry> active;
    /** pluginId -> version directory loaded into this process (never unloaded). */
    private final Map<String, String> loaded = new HashMap<String, String>();

    /** A repository without a known process ABI; payloads packaging native libraries fail to sync. */
    public PluginRepository(File root, Config config) {
        this(root, config, Collections.<String>emptyList());
    }

    /**
     * @param nativeAbis ABIs this process can load, most preferred first; see {@link NativeAbis}.
     *     Extracted native libraries count towards {@code diskQuotaBytes}.
     */
    public PluginRepository(File root, Config config, List<String> nativeAbis) {
        // Without a publisher key every payload is rejected, so a missing config fails closed.
        this.config = config == null ? Config.builder(null, 1L).build() : config;
        config = this.config;
        this.store = new PluginStore(root, nativeAbis, config.diskQuotaBytes);
    }

    public PluginStore store() {
        return store;
    }

    public SyncResult applyConfig(List<PluginSpec> specs) {
        return applyConfig(specs, NEVER);
    }

    /**
     * Applies the server configuration for this launch: cleans up everything it no longer names,
     * downloads/verifies missing payloads, persists the confirmed set and activates it. Blocking.
     *
     * <p>Null entries are reported and skipped. A null list means the host has no usable server
     * answer (an empty list would disable every plugin): it is reported, changes nothing and
     * returns a result without outcomes.</p>
     */
    public SyncResult applyConfig(List<PluginSpec> specs, Cancellation cancellation) {
        if (specs == null) {
            reportInvalidConfig("Plugin configuration is null");
            return new SyncResult(new LinkedHashMap<String, Outcome>());
        }
        List<PluginSpec> present = new ArrayList<PluginSpec>(specs.size());
        for (PluginSpec spec : specs) {
            if (spec == null) reportInvalidConfig("Plugin configuration contains a null entry");
            else present.add(spec);
        }
        specs = present;
        Cancellation cancel = cancellation == null ? NEVER : cancellation;
        synchronized (syncLock) {
            try {
                return applyConfigLocked(specs, cancel);
            } catch (Throwable unexpected) {
                // Runs on the SDK's own thread, where any escaping error kills the host.
                // Last resort: an SDK bug or an unexpected environment must fail this sync, not
                // the host process. The previous activation (if any) stays in effect.
                X2cMonitor.report(X2cEvent.builder("x2c.plugin.config")
                        .failure(ErrorCodes.INTERNAL_ERROR, unexpected));
                Map<String, Outcome> outcomes = new LinkedHashMap<String, Outcome>();
                for (PluginSpec spec : specs) {
                    outcomes.put(spec.pluginId, failed(spec, internalError(spec, unexpected)));
                }
                return new SyncResult(outcomes);
            }
        }
    }

    private static void reportInvalidConfig(String message) {
        X2cMonitor.report(X2cEvent.builder("x2c.plugin.config").failure(ErrorCodes.CONFIG_INVALID,
                new PluginException(ErrorCodes.CONFIG_INVALID, message)));
    }

    private SyncResult applyConfigLocked(List<PluginSpec> specs, Cancellation cancel) {
        long started = System.nanoTime();
        Map<String, Outcome> outcomes = new LinkedHashMap<String, Outcome>();
        Map<String, PluginSpec> accepted = new LinkedHashMap<String, PluginSpec>();
        for (PluginSpec spec : specs) {
            if (accepted.containsKey(spec.pluginId)) {
                PluginException duplicate = new PluginException(ErrorCodes.CONFIG_INVALID,
                        "Duplicate plugin in configuration: " + spec.pluginId);
                report("x2c.plugin.sync", spec, duplicate, -1L);
                outcomes.put(spec.pluginId + "#duplicate", failed(spec, duplicate));
                continue;
            }
            accepted.put(spec.pluginId, spec);
            if (!isAllowedUrl(spec.payloadUrl)) {
                PluginException cleartext = new PluginException(ErrorCodes.CONFIG_INVALID,
                        "Plugin payload URL must not use cleartext HTTP: " + spec.payloadUrl);
                report("x2c.plugin.sync", spec, cleartext, -1L);
                outcomes.put(spec.pluginId, failed(spec, cleartext));
            }
        }
        cleanup(accepted.values());
        Map<String, ActiveEntry> nextActive = new LinkedHashMap<String, ActiveEntry>();
        for (PluginSpec spec : accepted.values()) {
            if (outcomes.containsKey(spec.pluginId)) continue;
            Outcome outcome;
            try {
                outcome = sync(spec, cancel);
            } catch (Throwable unexpected) {
                // One bad spec must not abort the others or skip persistConfirmed.
                PluginException failure = internalError(spec, unexpected);
                report("x2c.plugin.sync", spec, failure, -1L);
                outcome = failed(spec, failure);
            }
            outcomes.put(spec.pluginId, outcome);
            if (outcome.state != State.FAILED) {
                nextActive.put(spec.pluginId, new ActiveEntry(
                        spec.descriptor, spec.signature, spec.entryClassName));
            }
        }
        synchronized (this) {
            active = nextActive;
        }
        persistConfirmed(nextActive);
        int ready = 0, pending = 0, failedCount = 0;
        for (Outcome outcome : outcomes.values()) {
            if (outcome.state == State.READY) ready++;
            else if (outcome.state == State.PENDING_RESTART) pending++;
            else failedCount++;
        }
        X2cMonitor.report(X2cEvent.builder("x2c.plugin.config")
                .status(failedCount == 0 ? X2cEvent.Status.SUCCESS : X2cEvent.Status.INFO)
                .durationMs(elapsedMs(started))
                .attribute("configured", specs.size())
                .attribute("ready", ready)
                .attribute("pendingRestart", pending)
                .attribute("failed", failedCount));
        return new SyncResult(outcomes);
    }

    /**
     * Activates the versions the server last confirmed for this host versionCode. Call only after
     * the configuration request explicitly timed out. Returns the activated plugin IDs; if
     * {@link #applyConfig} already ran in this process, its result stays authoritative.
     */
    public List<String> applyTimeoutFallback() {
        synchronized (this) {
            if (active != null) return new ArrayList<String>(active.keySet());
        }
        Map<String, ActiveEntry> confirmed = new LinkedHashMap<String, ActiveEntry>();
        Properties properties = readConfirmed();
        String hostVersion = properties.getProperty("hostVersionCode");
        boolean hasPlugins = !split(properties.getProperty("plugins", "")).isEmpty();
        if (hasPlugins && parseLongOrNull(hostVersion) == null) {
            // Fail closed: without a readable host version the record cannot be bound to this
            // host build.
            X2cMonitor.report(X2cEvent.builder("x2c.plugin.fallback")
                    .failure(ErrorCodes.CONFIG_INVALID, null)
                    .attribute("confirmedHostVersionCode", String.valueOf(hostVersion)));
        } else if (hostVersion != null
                && !Long.valueOf(config.hostVersionCode).equals(parseLongOrNull(hostVersion))) {
            X2cMonitor.report(X2cEvent.builder("x2c.plugin.fallback")
                    .failure(ErrorCodes.HOST_VERSION_CHANGED, null)
                    .attribute("confirmedHostVersionCode", hostVersion)
                    .attribute("hostVersionCode", config.hostVersionCode));
        } else {
            for (String pluginId : split(properties.getProperty("plugins", ""))) {
                File directory = new File(new File(store.root(), pluginId),
                        properties.getProperty(pluginId + ".dir", ""));
                try {
                    byte[] descriptorBytes = readSmallFile(
                            new File(directory, PluginStore.DESCRIPTOR_FILE));
                    byte[] signature = readSmallFile(
                            new File(directory, PluginStore.SIGNATURE_FILE));
                    PluginDescriptor descriptor = PluginDescriptor.parse(
                            new ByteArrayInputStream(descriptorBytes));
                    String entry = properties.getProperty(pluginId + ".entry", "");
                    confirmed.put(pluginId, new ActiveEntry(
                            descriptor, signature, entry.isEmpty() ? null : entry));
                } catch (IOException | RuntimeException error) {
                    X2cMonitor.report(X2cEvent.builder("x2c.plugin.fallback")
                            .plugin(pluginId, 0L)
                            .failure(ErrorCodes.INSTALLED_PAYLOAD_INVALID, error));
                }
            }
            X2cMonitor.report(X2cEvent.builder("x2c.plugin.fallback")
                    .attribute("activated", confirmed.size()));
        }
        synchronized (this) {
            if (active == null) active = confirmed;
            return new ArrayList<String>(active.keySet());
        }
    }

    /** True once {@link #applyConfig} or {@link #applyTimeoutFallback} produced a result. */
    public synchronized boolean isConfigured() {
        return active != null;
    }

    /** Whether the configuration (or timeout fallback) for this process allows {@code pluginId}. */
    public synchronized boolean isActive(String pluginId) {
        return active != null && active.containsKey(pluginId);
    }

    /** versionCode this process may load for {@code pluginId}, or 0 when it is not active. */
    public synchronized long activeVersion(String pluginId) {
        ActiveEntry entry = active == null ? null : active.get(pluginId);
        return entry == null ? 0L : entry.descriptor.versionCode;
    }

    /** Opens the crash guard of this process and accounts for windows the last one died in. */
    public PluginCrashGuard crashGuard(int pid) {
        return new PluginCrashGuard(new File(store.root(), CRASH_GUARD_DIRECTORY), pid,
                config.maxConsecutiveCrashes, config.crashCooldownMs,
                new PluginCrashGuard.Clock() {
                    @Override public long nowMs() {
                        return System.currentTimeMillis();
                    }
                });
    }

    /** Fixed entry class from the configuration, or null. */
    public synchronized String entryClassName(String pluginId) {
        ActiveEntry entry = active == null ? null : active.get(pluginId);
        return entry == null ? null : entry.entryClassName;
    }

    /**
     * Opens and re-verifies the active payload for loading. Fails with {@code NOT_CONFIGURED} before
     * the configuration or timeout fallback, or when the configuration does not name the plugin.
     */
    public PluginPackage openActive(String pluginId) throws PluginException {
        ActiveEntry entry;
        synchronized (this) {
            if (active == null) {
                throw new PluginException(ErrorCodes.NOT_CONFIGURED,
                        "Plugin configuration has not been applied for this process: " + pluginId);
            }
            entry = active.get(pluginId);
        }
        if (entry == null) {
            throw new PluginException(ErrorCodes.NOT_CONFIGURED,
                    "Server configuration does not allow plugin " + pluginId);
        }
        PluginPackage plugin = store.openInstalled(
                entry.descriptor, entry.signature, config.publisherKey);
        if (plugin == null) {
            throw new PluginException(ErrorCodes.INSTALLED_PAYLOAD_INVALID,
                    "Configured plugin is not installed: " + pluginId + '@'
                            + entry.descriptor.versionCode);
        }
        return plugin;
    }

    /** Result for a configuration that cannot be processed at all; activates and deletes nothing. */
    public static SyncResult rejected(List<PluginSpec> specs, String errorCode, String reason) {
        Map<String, Outcome> outcomes = new LinkedHashMap<String, Outcome>();
        if (specs != null) {
            for (PluginSpec spec : specs) {
                if (spec == null) continue;
                outcomes.put(spec.pluginId, failed(spec, new PluginException(errorCode, reason)));
            }
        }
        return new SyncResult(outcomes);
    }

    /** Records that {@code plugin} is loaded into this process; it is never cleaned up or replaced. */
    public synchronized void markLoaded(PluginPackage plugin) {
        loaded.put(plugin.pluginId, plugin.dexFile.getParentFile().getName());
    }

    // ---------------------------------------------------------------------------------------------

    private Outcome sync(PluginSpec spec, Cancellation cancel) {
        String loadedDirectory;
        synchronized (this) {
            loadedDirectory = loaded.get(spec.pluginId);
        }
        String directory = spec.descriptor.installationDirectoryName();
        State target = loadedDirectory == null || loadedDirectory.equals(directory)
                ? State.READY : State.PENDING_RESTART;
        try {
            store.verifyMetadata(spec.descriptor, spec.signature, config.publisherKey);
            if (directory.equals(loadedDirectory)) return outcome(spec, State.READY);
            PluginPackage installed;
            try {
                installed = store.openInstalled(spec.descriptor, spec.signature, config.publisherKey);
            } catch (PluginException invalid) {
                if (!ErrorCodes.INSTALLED_PAYLOAD_INVALID.equals(invalid.errorCode)) throw invalid;
                report("x2c.plugin.verify", spec, invalid, -1L);
                installed = null;
            }
            if (installed != null) {
                try {
                    store.ensureMetadataFiles(spec.descriptor, spec.signature);
                } catch (IOException error) {
                    throw new PluginException(ErrorCodes.INSTALL_IO,
                            "Cannot record plugin metadata for " + spec.pluginId, error);
                }
            }
            if (installed == null) {
                File part = download(spec, cancel);
                long started = System.nanoTime();
                PluginPackage fresh;
                try (InputStream payload = new FileInputStream(part)) {
                    fresh = store.install(
                            spec.descriptor, spec.signature, config.publisherKey, payload);
                } catch (IOException error) {
                    throw new PluginException(ErrorCodes.INSTALL_IO,
                            "Cannot read downloaded payload " + part, error);
                } catch (PluginException error) {
                    if (ErrorCodes.DIGEST_MISMATCH.equals(error.errorCode)) part.delete();
                    throw error;
                }
                part.delete();
                X2cEvent.Builder event = X2cEvent.builder("x2c.plugin.install").success()
                        .plugin(spec.pluginId, spec.versionCode)
                        .durationMs(elapsedMs(started));
                if (fresh.nativeLibraryDirectory != null) {
                    event.attribute("nativeAbi", fresh.nativeLibraryDirectory.getName());
                }
                X2cMonitor.report(event);
            }
            return outcome(spec, target);
        } catch (PluginException error) {
            report("x2c.plugin.sync", spec, error, -1L);
            return failed(spec, error);
        }
    }

    /** Downloads into a resumable partial file and returns it once its digest matches. */
    private File download(PluginSpec spec, Cancellation cancel) throws PluginException {
        long maxBytes = config.maxPayloadBytes;
        if (spec.payloadSize > maxBytes) {
            throw new PluginException(ErrorCodes.PAYLOAD_TOO_LARGE, "Payload of "
                    + spec.pluginId + " is " + spec.payloadSize + " bytes; limit " + maxBytes);
        }
        File downloads = store.downloadsDirectory();
        if (!downloads.isDirectory() && !downloads.mkdirs()) {
            throw new PluginException(ErrorCodes.INSTALL_IO, "Cannot create " + downloads);
        }
        File part = partFile(spec);
        long started = System.nanoTime();
        long deadline = started + TimeUnit.MILLISECONDS.toNanos(config.totalTimeoutMs);
        long resumedFrom = part.isFile() ? part.length() : 0L;
        long received = 0L;
        PluginException last = null;
        for (int attempt = 1; attempt <= config.maxAttempts; attempt++) {
            if (attempt > 1) {
                sleepBackoff(attempt, deadline, cancel, spec);
            }
            checkActive(cancel, deadline, spec);
            try {
                received += transfer(spec, part, deadline, cancel);
                String digest = PluginStore.sha256(part);
                if (spec.descriptor.sha256.equals(digest)) {
                    X2cMonitor.report(X2cEvent.builder("x2c.plugin.download").success()
                            .plugin(spec.pluginId, spec.versionCode)
                            .durationMs(elapsedMs(started))
                            .attribute("attempts", attempt)
                            .attribute("bytes", received)
                            .attribute("resumedFrom", resumedFrom));
                    return part;
                }
                part.delete();
                last = new PluginException(ErrorCodes.DIGEST_MISMATCH,
                        "Downloaded payload SHA-256 does not match the signed descriptor: "
                                + spec.pluginId + '@' + spec.versionCode);
            } catch (PluginException error) {
                if (!isRetryable(error)) {
                    report("x2c.plugin.download", spec, error, elapsedMs(started));
                    throw error;
                }
                last = error;
            } catch (PluginDownloader.HttpStatusException error) {
                if (error.status == 416) part.delete();
                last = new PluginException(ErrorCodes.DOWNLOAD_HTTP, error.getMessage(), error);
                if (!error.isRetryable() && error.status != 416) {
                    report("x2c.plugin.download", spec, last, elapsedMs(started));
                    throw last;
                }
            } catch (SocketTimeoutException error) {
                last = new PluginException(ErrorCodes.DOWNLOAD_TIMEOUT,
                        "Plugin download stalled: " + spec.pluginId, error);
            } catch (IOException error) {
                last = new PluginException(ErrorCodes.DOWNLOAD_IO,
                        "Plugin download failed: " + spec.pluginId + ": " + error.getMessage(),
                        error);
            }
        }
        report("x2c.plugin.download", spec, last, elapsedMs(started));
        throw last;
    }

    /** One transfer attempt; returns bytes received. */
    private long transfer(PluginSpec spec, File part, long deadline, Cancellation cancel)
            throws IOException, PluginException {
        long offset = part.isFile() ? part.length() : 0L;
        if (spec.payloadSize > 0 && offset == spec.payloadSize) return 0L;
        if (spec.payloadSize > 0 && offset > spec.payloadSize) {
            part.delete();
            offset = 0L;
        }
        long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
        int readTimeout = (int) Math.min(config.readTimeoutMs, remainingMs);
        int connectTimeout = (int) Math.min(config.connectTimeoutMs, remainingMs);
        try {
            return transferOnce(spec, part, deadline, cancel, offset, connectTimeout, readTimeout);
        } catch (RuntimeException | LinkageError downloaderFailure) {
            // Host-supplied downloaders (for example OkHttp on a malformed URL) may throw
            // unchecked exceptions; treat them as a failed attempt instead of a crash.
            throw new IOException("Plugin downloader failed: " + downloaderFailure,
                    downloaderFailure);
        }
    }

    private long transferOnce(PluginSpec spec, File part, long deadline, Cancellation cancel,
            long offset, int connectTimeout, int readTimeout)
            throws IOException, PluginException {
        long received = 0L;
        try (PluginDownloader.Response response = config.downloader.open(
                new PluginDownloader.Request(spec.payloadUrl, offset, connectTimeout, readTimeout))) {
            long start = response.startOffset;
            if (start != 0L && start != offset) {
                throw new IOException("Downloader resumed at " + start + " instead of " + offset);
            }
            long total = response.totalLength > 0 ? response.totalLength : spec.payloadSize;
            if (total > config.maxPayloadBytes) {
                throw new PluginException(ErrorCodes.PAYLOAD_TOO_LARGE, "Payload of "
                        + spec.pluginId + " is " + total + " bytes; limit "
                        + config.maxPayloadBytes);
            }
            checkDisk(spec, total > 0 ? total - start : config.maxPayloadBytes - start,
                    total > 0 ? total : -1L);
            byte[] buffer = new byte[16384];
            long written = start;
            try (OutputStream output = new FileOutputStream(part, start != 0L)) {
                int count;
                while ((count = response.body.read(buffer)) >= 0) {
                    checkActive(cancel, deadline, spec);
                    written += count;
                    if (written > config.maxPayloadBytes) {
                        throw new PluginException(ErrorCodes.PAYLOAD_TOO_LARGE,
                                "Payload of " + spec.pluginId + " exceeds "
                                        + config.maxPayloadBytes + " bytes");
                    }
                    output.write(buffer, 0, count);
                    received += count;
                }
            }
            if (total > 0 && written != total) {
                throw new IOException("Connection closed at " + written + " of " + total
                        + " bytes");
            }
            return received;
        }
    }

    private void checkDisk(PluginSpec spec, long remainingBytes, long totalBytes)
            throws PluginException {
        // The verified copy into the store doubles the footprint until the partial file is deleted.
        long needed = Math.max(0L, remainingBytes) + Math.max(0L, totalBytes);
        long usage = store.usageBytes();
        if (usage + needed > config.diskQuotaBytes) {
            throw new PluginException(ErrorCodes.DISK_QUOTA, "Plugin store quota exceeded for "
                    + spec.pluginId + ": usage " + usage + " + needed " + needed + " > "
                    + config.diskQuotaBytes);
        }
        File root = store.root();
        File probe = root.isDirectory() ? root : root.getAbsoluteFile().getParentFile();
        if (probe != null && probe.getUsableSpace() > 0
                && probe.getUsableSpace() - needed < config.minFreeSpaceBytes) {
            throw new PluginException(ErrorCodes.DISK_SPACE, "Not enough free space for "
                    + spec.pluginId + ": need " + needed + " plus reserve "
                    + config.minFreeSpaceBytes);
        }
    }

    private void checkActive(Cancellation cancel, long deadline, PluginSpec spec)
            throws PluginException {
        if (cancel.isCancelled()) {
            throw new PluginException(ErrorCodes.DOWNLOAD_CANCELLED,
                    "Plugin download cancelled: " + spec.pluginId);
        }
        if (System.nanoTime() - deadline > 0) {
            throw new PluginException(ErrorCodes.DOWNLOAD_TIMEOUT,
                    "Plugin download exceeded " + config.totalTimeoutMs + " ms: " + spec.pluginId);
        }
    }

    private void sleepBackoff(int attempt, long deadline, Cancellation cancel, PluginSpec spec)
            throws PluginException {
        long delay = config.retryBackoffMs << Math.min(attempt - 2, 10);
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delay);
        while (System.nanoTime() - until < 0) {
            checkActive(cancel, deadline, spec);
            try {
                Thread.sleep(Math.min(100L, delay));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new PluginException(ErrorCodes.DOWNLOAD_CANCELLED,
                        "Plugin download interrupted: " + spec.pluginId, interrupted);
            }
        }
    }

    private static boolean isRetryable(PluginException error) {
        return ErrorCodes.DOWNLOAD_IO.equals(error.errorCode)
                || ErrorCodes.DIGEST_MISMATCH.equals(error.errorCode);
    }

    /** Deletes installed versions and partial downloads the configuration no longer names. */
    private void cleanup(java.util.Collection<PluginSpec> specs) {
        Map<String, Set<String>> keep = new HashMap<String, Set<String>>();
        Set<String> parts = new HashSet<String>();
        for (PluginSpec spec : specs) {
            keepVersion(keep, spec.pluginId, spec.descriptor.installationDirectoryName());
            parts.add(partFile(spec).getName());
        }
        synchronized (this) {
            for (Map.Entry<String, String> entry : loaded.entrySet()) {
                keepVersion(keep, entry.getKey(), entry.getValue());
            }
            // A concurrent load() may be opening a version activated earlier in this process.
            if (active != null) {
                for (Map.Entry<String, ActiveEntry> entry : active.entrySet()) {
                    keepVersion(keep, entry.getKey(),
                            entry.getValue().descriptor.installationDirectoryName());
                }
            }
        }
        long freed = store.deleteInstalledExcept(keep);
        File[] partials = store.downloadsDirectory().listFiles();
        if (partials != null) {
            for (File partial : partials) {
                if (!parts.contains(partial.getName())) {
                    freed += partial.length();
                    partial.delete();
                }
            }
        }
        if (freed > 0) {
            X2cMonitor.report(X2cEvent.builder("x2c.plugin.cleanup").attribute("freedBytes", freed));
        }
    }

    private static void keepVersion(Map<String, Set<String>> keep, String pluginId, String version) {
        Set<String> versions = keep.get(pluginId);
        if (versions == null) {
            versions = new HashSet<String>();
            keep.put(pluginId, versions);
        }
        versions.add(version);
    }

    private File partFile(PluginSpec spec) {
        return new File(store.downloadsDirectory(), spec.pluginId + '-' + spec.versionCode + '-'
                + spec.descriptor.sha256 + ".part");
    }

    /**
     * Cleartext HTTP is rejected unless explicitly allowed. Other schemes are the downloader's
     * business (a host transport may use its own); integrity never depends on the transport.
     */
    private boolean isAllowedUrl(String url) {
        return config.allowCleartext || !url.toLowerCase(Locale.ROOT).startsWith("http://");
    }

    /** java.nio.file is API 26+; minSdk is 21. */
    private static byte[] readSmallFile(File file) throws IOException {
        try (InputStream input = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                output.write(buffer, 0, count);
                if (output.size() > 64 * 1024) throw new IOException("Unexpectedly large " + file);
            }
            return output.toByteArray();
        }
    }

    private void persistConfirmed(Map<String, ActiveEntry> confirmed) {
        Properties properties = new Properties();
        properties.setProperty("hostVersionCode", String.valueOf(config.hostVersionCode));
        StringBuilder ids = new StringBuilder();
        for (Map.Entry<String, ActiveEntry> entry : confirmed.entrySet()) {
            if (ids.length() > 0) ids.append(',');
            ids.append(entry.getKey());
            properties.setProperty(entry.getKey() + ".dir",
                    entry.getValue().descriptor.installationDirectoryName());
            String className = entry.getValue().entryClassName;
            properties.setProperty(entry.getKey() + ".entry", className == null ? "" : className);
        }
        properties.setProperty("plugins", ids.toString());
        try {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            properties.store(bytes, "Server-confirmed plugins for one host versionCode");
            if (!store.root().isDirectory()) store.root().mkdirs();
            PluginStore.writeSmallFile(new File(store.root(), CONFIRMED_FILE), bytes.toByteArray());
        } catch (IOException error) {
            X2cMonitor.report(X2cEvent.builder("x2c.plugin.config")
                    .failure(ErrorCodes.INSTALL_IO, error)
                    .attribute("step", "persistConfirmed"));
        }
    }

    private Properties readConfirmed() {
        Properties properties = new Properties();
        File file = new File(store.root(), CONFIRMED_FILE);
        if (!file.isFile()) return properties;
        try (InputStream input = new FileInputStream(file)) {
            properties.load(input);
        } catch (IOException | IllegalArgumentException error) {
            X2cMonitor.report(X2cEvent.builder("x2c.plugin.fallback")
                    .failure(ErrorCodes.INSTALL_IO, error));
            return new Properties();
        }
        return properties;
    }

    private static Long parseLongOrNull(String value) {
        if (value == null) return null;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static PluginException internalError(PluginSpec spec, Throwable cause) {
        return new PluginException(ErrorCodes.INTERNAL_ERROR,
                "Unexpected failure while syncing " + spec.pluginId + '@' + spec.versionCode
                        + ": " + cause, cause);
    }

    private static List<String> split(String value) {
        List<String> result = new ArrayList<String>();
        for (String item : value.split(",")) if (!item.trim().isEmpty()) result.add(item.trim());
        return result;
    }

    private static void report(String name, PluginSpec spec, PluginException error, long durationMs) {
        X2cMonitor.report(X2cEvent.builder(name)
                .plugin(spec.pluginId, spec.versionCode)
                .durationMs(durationMs)
                .failure(error.errorCode, error));
    }

    private static Outcome outcome(PluginSpec spec, State state) {
        return new Outcome(spec.pluginId, spec.versionCode, state, null);
    }

    private static Outcome failed(PluginSpec spec, PluginException error) {
        return new Outcome(spec.pluginId, spec.versionCode, State.FAILED, error);
    }

    private static long elapsedMs(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    private static final class ActiveEntry {
        final PluginDescriptor descriptor;
        final byte[] signature;
        final String entryClassName;

        ActiveEntry(PluginDescriptor descriptor, byte[] signature, String entryClassName) {
            this.descriptor = descriptor;
            this.signature = signature;
            this.entryClassName = entryClassName;
        }
    }

    /** Delivery policy. Defaults suit mobile networks; tune per product. */
    public static final class Config {
        final PublicKey publisherKey;
        final long hostVersionCode;
        final PluginDownloader downloader;
        final int connectTimeoutMs;
        final int readTimeoutMs;
        final long totalTimeoutMs;
        final int maxAttempts;
        final long retryBackoffMs;
        final long maxPayloadBytes;
        final long diskQuotaBytes;
        final long minFreeSpaceBytes;
        final boolean allowCleartext;
        final int maxConsecutiveCrashes;
        final long crashCooldownMs;

        private Config(Builder builder) {
            publisherKey = builder.publisherKey;
            hostVersionCode = builder.hostVersionCode;
            downloader = builder.downloader;
            connectTimeoutMs = builder.connectTimeoutMs;
            readTimeoutMs = builder.readTimeoutMs;
            totalTimeoutMs = builder.totalTimeoutMs;
            maxAttempts = builder.maxAttempts;
            retryBackoffMs = builder.retryBackoffMs;
            maxPayloadBytes = builder.maxPayloadBytes;
            diskQuotaBytes = builder.diskQuotaBytes;
            minFreeSpaceBytes = builder.minFreeSpaceBytes;
            allowCleartext = builder.allowCleartext;
            maxConsecutiveCrashes = builder.maxConsecutiveCrashes;
            crashCooldownMs = builder.crashCooldownMs;
        }

        /**
         * @param publisherKey pinned publisher public key that signs plugin descriptors
         * @param hostVersionCode host APK versionCode; binds the timeout fallback to it
         */
        public static Builder builder(PublicKey publisherKey, long hostVersionCode) {
            return new Builder(publisherKey, hostVersionCode);
        }

        public static final class Builder {
            private final PublicKey publisherKey;
            private final long hostVersionCode;
            private PluginDownloader downloader = new HttpPluginDownloader();
            private int connectTimeoutMs = 15_000;
            private int readTimeoutMs = 30_000;
            private long totalTimeoutMs = 120_000L;
            private int maxAttempts = 3;
            private long retryBackoffMs = 1_000L;
            private long maxPayloadBytes = 64L * 1024 * 1024;
            private long diskQuotaBytes = 256L * 1024 * 1024;
            private long minFreeSpaceBytes = 50L * 1024 * 1024;
            private boolean allowCleartext;
            private int maxConsecutiveCrashes = 3;
            private long crashCooldownMs = TimeUnit.HOURS.toMillis(24);

            private Builder(PublicKey publisherKey, long hostVersionCode) {
                this.publisherKey = publisherKey;
                if (publisherKey == null) {
                    invalid("publisherKey is null; every plugin will be rejected");
                }
                if (hostVersionCode < 1) invalid("hostVersionCode must be positive; using 1");
                this.hostVersionCode = Math.max(1L, hostVersionCode);
            }

            /** Replaces the default HttpURLConnection transport, e.g. with OkHttp. */
            public Builder downloader(PluginDownloader value) {
                if (value == null) invalid("downloader is null; keeping the previous one");
                else downloader = value;
                return this;
            }

            public Builder connectTimeoutMs(int value) {
                connectTimeoutMs = positive(value, connectTimeoutMs, "connectTimeoutMs");
                return this;
            }

            /** Maximum stall between received bytes. */
            public Builder readTimeoutMs(int value) {
                readTimeoutMs = positive(value, readTimeoutMs, "readTimeoutMs");
                return this;
            }

            /** Deadline for one payload across all attempts, including backoff. */
            public Builder totalTimeoutMs(long value) {
                totalTimeoutMs = positive(value, totalTimeoutMs, "totalTimeoutMs");
                return this;
            }

            public Builder maxAttempts(int value) {
                maxAttempts = positive(value, maxAttempts, "maxAttempts");
                return this;
            }

            /** First retry delay; doubles per attempt. */
            public Builder retryBackoffMs(long value) {
                if (value < 0) invalid("retryBackoffMs < 0; keeping " + retryBackoffMs);
                else retryBackoffMs = value;
                return this;
            }

            public Builder maxPayloadBytes(long value) {
                maxPayloadBytes = positive(value, maxPayloadBytes, "maxPayloadBytes");
                return this;
            }

            /** Upper bound for the whole plugin store, including partial downloads. */
            public Builder diskQuotaBytes(long value) {
                diskQuotaBytes = positive(value, diskQuotaBytes, "diskQuotaBytes");
                return this;
            }

            /** Free space that must remain on the volume after a download. */
            public Builder minFreeSpaceBytes(long value) {
                if (value < 0) invalid("minFreeSpaceBytes < 0; keeping " + minFreeSpaceBytes);
                else minFreeSpaceBytes = value;
                return this;
            }

            /** Allows http:// payload URLs. For local testing only. */
            public Builder allowCleartext(boolean value) {
                allowCleartext = value;
                return this;
            }

            /**
             * Refuses loading a plugin version, or opening one of its pages, for {@code cooldownMs}
             * after that killed this many consecutive processes; 0 disables it. See
             * {@link PluginCrashGuard}.
             */
            public Builder crashGuard(int maxConsecutiveCrashes, long cooldownMs) {
                if (maxConsecutiveCrashes < 0) {
                    invalid("maxConsecutiveCrashes < 0; keeping " + this.maxConsecutiveCrashes);
                } else {
                    this.maxConsecutiveCrashes = maxConsecutiveCrashes;
                }
                if (maxConsecutiveCrashes != 0) {
                    crashCooldownMs = positive(cooldownMs, crashCooldownMs, "cooldownMs");
                }
                return this;
            }

            public Config build() {
                return new Config(this);
            }

            private static int positive(int value, int current, String label) {
                return (int) positive((long) value, (long) current, label);
            }

            private static long positive(long value, long current, String label) {
                if (value > 0) return value;
                invalid(label + " must be positive; keeping " + current);
                return current;
            }

            /** A bad value, for example from remote tuning, must not stop the host from starting. */
            private static void invalid(String problem) {
                X2cSafety.misuse("PluginRepository.Config", problem);
            }
        }
    }
}
