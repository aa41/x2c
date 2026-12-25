package dev.x2c.plugin.loader;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.x2c.plugin.api.PluginActivityRegistry;
import dev.x2c.runtime.X2cEvent;
import dev.x2c.runtime.X2cMonitor;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** End-to-end delivery tests against a local HTTP server; no Android runtime required. */
public final class PluginRepositorySelfTest {
    private static final String PLUGIN = "dev.x2c.sample";
    private static final long HOST_VERSION = 100L;

    private static KeyPair publisher;
    private static KeyPair attacker;
    private static HttpServer server;
    private static String base;
    private static final Map<String, byte[]> PAYLOADS = new ConcurrentHashMap<String, byte[]>();
    private static final List<String> REQUESTS = new CopyOnWriteArrayList<String>();
    private static final AtomicInteger DROPS = new AtomicInteger();
    private static final List<X2cEvent> EVENTS = new CopyOnWriteArrayList<X2cEvent>();

    private static File root;

    @BeforeClass public static void startServerAndKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        publisher = generator.generateKeyPair();
        attacker = generator.generateKeyPair();
        startServer();
        X2cMonitor.addListener(EVENTS::add);
        X2cMonitor.addListener(event -> { throw new IllegalStateException("listener bug"); });
        X2cMonitor.setAttributeProvider(() -> Collections.singletonMap("channel", "test"));
        root = Files.createTempDirectory("x2c-repository-").toFile();
    }

    @AfterClass public static void stopServer() {
        server.stop(0);
        PluginStore.deleteRecursively(root);
        X2cMonitor.setAttributeProvider(null);
    }

    @Test public void notConfiguredUntilServerAnswers() throws Exception {
        notConfiguredUntilServerAnswers(new File(root, "gate"));
    }

    @Test public void downloadsVerifiesAndReusesInstalledPayload() throws Exception {
        downloadsVerifiesAndReusesInstalledPayload(new File(root, "fresh"));
    }

    @Test public void resumesAfterDroppedConnection() throws Exception {
        resumesAfterDroppedConnection(new File(root, "resume"));
    }

    @Test public void rejectsTamperedPayloadAfterRetries() throws Exception {
        rejectsTamperedPayloadAfterRetries(new File(root, "tampered"));
    }

    @Test public void enforcesTotalDeadline() throws Exception {
        enforcesTotalDeadline(new File(root, "timeout"));
    }

    @Test public void rejectsBadMetadataBeforeDownloading() throws Exception {
        rejectsBadMetadataBeforeDownloading(new File(root, "metadata"));
    }

    @Test public void enforcesDiskQuota() throws Exception {
        enforcesDiskQuota(new File(root, "quota"));
    }

    @Test public void cleansUpAndStagesNewVersionWhileLoaded() throws Exception {
        cleansUpAndStagesNewVersionWhileLoaded(new File(root, "upgrade"));
    }

    @Test public void timeoutFallbackIsBoundToHostVersion() throws Exception {
        timeoutFallbackIsBoundToHostVersion(new File(root, "fallback"));
    }

    @Test public void rejectsCleartextAndHttpErrors() throws Exception {
        rejectsCleartextAndHttpErrors(new File(root, "policy"));
    }

    @Test public void extractsNativeLibrariesForProcessAbi() throws Exception {
        extractsNativeLibrariesForProcessAbi(new File(root, "native"));
    }

    @Test public void rejectsNativePayloadsThisProcessCannotLoad() throws Exception {
        rejectsNativePayloadsThisProcessCannotLoad(new File(root, "native-rejected"));
    }

    @Test public void corruptRecordsFailClosedWithoutThrowing() throws Exception {
        corruptRecordsFailClosedWithoutThrowing(new File(root, "corrupt"));
    }

    @Test public void throwingHostDownloaderFailsTheSpecOnly() throws Exception {
        throwingHostDownloaderFailsTheSpecOnly(new File(root, "downloader"));
    }

    @Test public void jsonEntriesAreParsedAndABrokenOneOnlyDisablesItself() throws Exception {
        byte[] payload = payload(70);
        PluginSpec expected = spec(70, payload, "ok", null);
        JSONObject entry = new JSONObject()
                .put("pluginId", PLUGIN).put("versionCode", 70).put("size", payload.length)
                .put("payloadUrl", expected.payloadUrl)
                .put("descriptor", java.util.Base64.getEncoder().encodeToString(
                        expected.descriptorBytes))
                .put("signature", java.util.Base64.getEncoder().encodeToString(expected.signature))
                // Servers commonly serialize an absent optional field as null.
                .put("entryClass", JSONObject.NULL);
        JSONObject wrongVersion = new JSONObject(entry.toString()).put("versionCode", 71);
        JSONObject brokenBase64 = new JSONObject(entry.toString()).put("descriptor", "%");
        EVENTS.clear();
        List<PluginSpec> specs = PluginSpec.fromJson(new JSONArray()
                .put(wrongVersion).put("not an object").put(brokenBase64)
                .put(new JSONObject()).put(entry));
        require(specs.size() == 1, "Only the valid entry is kept: " + specs);
        require(expected.equals(specs.get(0)), "Parsed entry equals the built spec");
        require(specs.get(0).entryClassName == null, "JSON null is not a class name");
        require(specs.get(0).payloadSize == payload.length, "Size is parsed");
        int reported = 0;
        for (X2cEvent event : EVENTS) if ("CONFIG_INVALID".equals(event.errorCode)) reported++;
        require(reported == 4, "Every skipped entry is reported: " + EVENTS);

        require(PluginSpec.fromJson((JSONArray) null) == null, "No answer stays no answer");
        require(PluginSpec.fromJson(new JSONArray()).isEmpty(), "Empty array disables plugins");
    }

    @Test public void publisherKeyIsReadFromPemOrBase64() {
        String base64 = java.util.Base64.getMimeEncoder().encodeToString(
                publisher.getPublic().getEncoded());
        String pem = "-----BEGIN PUBLIC KEY-----\n" + base64 + "\n-----END PUBLIC KEY-----\n";
        require(publisher.getPublic().equals(PluginSignatureVerifier.publicKey(base64)), "Base64");
        require(publisher.getPublic().equals(PluginSignatureVerifier.publicKey(pem)), "PEM");
        require(PluginSignatureVerifier.publicKey("AAAA") == null, "Unusable key");
        require(PluginSignatureVerifier.publicKey(null) == null, "Missing key");
    }

    private static void corruptRecordsFailClosedWithoutThrowing(File root) throws Exception {
        require(root.mkdirs(), "Setup");
        File versions = new File(root, "versions.properties");
        PluginSpec spec = spec(60, payload(60), "ok", null);

        // A non-numeric record must never read as "nothing accepted yet".
        Files.write(versions.toPath(), (PLUGIN + ".versionCode=garbage\n").getBytes("UTF-8"));
        EVENTS.clear();
        expectOutcome(repository(root, config()).applyConfig(Collections.singletonList(spec)),
                "INSTALL_IO");
        expectCode("INSTALL_IO", () -> repository(root, config()).store().acceptedVersion(PLUGIN));

        // A malformed unicode escape makes Properties.load throw IllegalArgumentException.
        Files.write(versions.toPath(), "broken=\\uZZZZ\n".getBytes("UTF-8"));
        EVENTS.clear();
        expectOutcome(repository(root, config()).applyConfig(Collections.singletonList(spec)),
                "INSTALL_IO");

        // The timeout fallback fails closed on an unreadable host version instead of throwing.
        Files.write(new File(root, "confirmed.properties").toPath(),
                ("hostVersionCode=abc\nplugins=" + PLUGIN + "\n").getBytes("UTF-8"));
        EVENTS.clear();
        require(repository(root, config()).applyTimeoutFallback().isEmpty(),
                "A corrupt confirmed record must activate nothing");
        X2cEvent invalid = event("x2c.plugin.fallback", X2cEvent.Status.FAILURE);
        require(invalid != null && "CONFIG_INVALID".equals(invalid.errorCode),
                "A corrupt confirmed record must be reported");

        require(versions.delete(), "Cleanup");
        require(repository(root, config()).applyConfig(Collections.singletonList(spec))
                .isReady(PLUGIN), "A repaired store recovers");
    }

    private static void throwingHostDownloaderFailsTheSpecOnly(File root) throws Exception {
        PluginRepository repository = repository(root, baseConfig().maxAttempts(1)
                .downloader(request -> { throw new IllegalArgumentException("bad url"); })
                .build());
        EVENTS.clear();
        expectOutcome(repository.applyConfig(Collections.singletonList(spec(61, payload(61), "ok",
                null))), "DOWNLOAD_IO");
        require(repository.isConfigured(), "A failed spec still completes the configuration");
    }

    private static void extractsNativeLibrariesForProcessAbi(File root) throws Exception {
        EVENTS.clear();
        byte[] probe = payload(51);
        byte[] math = payload(52);
        byte[] payload = jar("classes.dex", payload(50),
                "lib/arm64-v8a/libprobe.so", probe,
                "lib/arm64-v8a/libmath.so", math,
                "lib/armeabi-v7a/libprobe.so", payload(53));
        PluginSpec spec = spec(50, payload, "ok", null);
        List<String> arm64 = Collections.singletonList("arm64-v8a");
        PluginRepository repository = new PluginRepository(root, config(), arm64);
        require(repository.applyConfig(Collections.singletonList(spec)).isReady(PLUGIN),
                "Native payload must install for a matching ABI");
        require("arm64-v8a".equals(event("x2c.plugin.install", X2cEvent.Status.SUCCESS)
                .attributes.get("nativeAbi")), "Install must report the extracted ABI");
        PluginPackage opened = repository.openActive(PLUGIN);
        File libraries = opened.nativeLibraryDirectory;
        require(libraries != null && "arm64-v8a".equals(libraries.getName())
                        && libraries.getParentFile().getParentFile()
                                .equals(opened.dexFile.getParentFile()),
                "Libraries must be extracted next to the payload: " + libraries);
        File extractedProbe = new File(libraries, "libprobe.so");
        File extractedMath = new File(libraries, "libmath.so");
        require(java.util.Arrays.equals(probe, Files.readAllBytes(extractedProbe.toPath()))
                        && java.util.Arrays.equals(math, Files.readAllBytes(extractedMath.toPath())),
                "Extracted libraries differ from the payload");
        require(!extractedProbe.canWrite() && !extractedMath.canWrite(),
                "Native libraries must be read-only");
        require(libraries.getParentFile().list().length == 1,
                "Only the process ABI is extracted");

        // Modified, missing and planted files are restored from the verified payload on open.
        require(extractedProbe.setWritable(true), "Setup");
        Files.write(extractedProbe.toPath(), new byte[] {1, 2, 3});
        require(extractedMath.delete(), "Setup");
        Files.write(new File(libraries, "libplanted.so").toPath(), new byte[] {4});
        PluginPackage restored = new PluginRepository(root, config(), arm64)
                .store().openInstalled(spec.descriptor, spec.signature, publisher.getPublic());
        require(java.util.Arrays.equals(probe, Files.readAllBytes(extractedProbe.toPath()))
                        && java.util.Arrays.equals(math, Files.readAllBytes(extractedMath.toPath()))
                        && !extractedProbe.canWrite(),
                "Tampered libraries must be restored read-only");
        require(restored.nativeLibraryDirectory.list().length == 2,
                "Files the payload does not name must be removed");

        // The same installation opened by a 32-bit process switches to its own ABI.
        PluginPackage narrow = new PluginRepository(root, config(),
                java.util.Arrays.asList("armeabi-v7a", "armeabi"))
                .store().openInstalled(spec.descriptor, spec.signature, publisher.getPublic());
        require("armeabi-v7a".equals(narrow.nativeLibraryDirectory.getName())
                        && !libraries.exists(), "A different process ABI replaces the extraction");

        File plain = new File(root.getParentFile(), "native-none");
        PluginRepository codeOnly = new PluginRepository(plain, config(), arm64);
        require(codeOnly.applyConfig(Collections.singletonList(
                spec(54, jar("classes.dex", payload(54)), "ok", null))).isReady(PLUGIN),
                "Code-only JAR");
        require(codeOnly.openActive(PLUGIN).nativeLibraryDirectory == null,
                "A payload without libraries has no library directory");
    }

    private static void rejectsNativePayloadsThisProcessCannotLoad(File root) throws Exception {
        byte[] arm64Only = jar("classes.dex", payload(60),
                "lib/arm64-v8a/libprobe.so", payload(61));
        PluginSpec spec = spec(60, arm64Only, "ok", null);
        PluginRepository x86 = new PluginRepository(new File(root, "x86"), config(),
                Collections.singletonList("x86_64"));
        expectOutcome(x86.applyConfig(Collections.singletonList(spec)), "NATIVE_ABI_UNSUPPORTED");
        require(!x86.isActive(PLUGIN) && x86.store().acceptedVersion(PLUGIN) == -1L,
                "An unloadable payload must not be accepted");
        require(!new File(x86.store().versionDirectory(spec.descriptor), PluginStore.PAYLOAD_FILE)
                        .exists(), "An unloadable payload must not stay installed");
        // A repository created without process ABIs never extracts native code.
        expectOutcome(repository(new File(root, "unknown"), config())
                .applyConfig(Collections.singletonList(spec)), "NATIVE_ABI_UNSUPPORTED");

        List<String> arm64 = Collections.singletonList("arm64-v8a");
        String[] invalid = {
            "lib/arm64-v8a/../libescape.so", "lib/arm64-v8a/nested/libprobe.so",
            "lib/arm64-v8a/wrap.sh", "lib/libprobe.so"};
        for (int index = 0; index < invalid.length; index++) {
            PluginRepository repository = new PluginRepository(
                    new File(root, "invalid-" + index), config(), arm64);
            expectOutcome(repository.applyConfig(Collections.singletonList(spec(62 + index,
                    jar("classes.dex", payload(62), invalid[index], payload(63)), "ok", null))),
                    "NATIVE_LIBRARY_INVALID");
        }
        require(!new File(root, "libescape.so").exists()
                        && !new File(root, "invalid-0/libescape.so").exists(),
                "An entry must never be written outside the library directory");

        PluginSpec large = spec(70, arm64Only, "ok", null);
        PluginStore bounded = new PluginStore(new File(root, "bounded"), arm64, 1024L);
        expectCode("DISK_QUOTA", () -> bounded.install(large.descriptor, large.signature,
                publisher.getPublic(), new java.io.ByteArrayInputStream(arm64Only)));
    }

    private static void notConfiguredUntilServerAnswers(File root) throws Exception {
        PluginRepository repository = repository(root, config());
        expectCode("NOT_CONFIGURED", () -> repository.openActive(PLUGIN));
        require(!repository.isActive(PLUGIN), "Nothing is active before configuration");
        PluginRepository.SyncResult result = repository.applyConfig(
                Collections.singletonList(spec(1, payload(1), "ok", null)));
        require(result.isReady(PLUGIN), "Configured plugin must be ready: " + result);
        expectCode("NOT_CONFIGURED", () -> repository.openActive("dev.x2c.other"));
        require(repository.openActive(PLUGIN).dexFile.isFile(), "Active payload must open");
    }

    private static void downloadsVerifiesAndReusesInstalledPayload(File root) throws Exception {
        EVENTS.clear();
        PluginRepository repository = repository(root, config());
        byte[] payload = payload(2);
        PluginSpec spec = spec(2, payload, "ok", "com.example.Entry");
        PluginRepository.SyncResult first = repository.applyConfig(Collections.singletonList(spec));
        require(first.isReady(PLUGIN), "First sync failed: " + first);
        PluginPackage opened = repository.openActive(PLUGIN);
        require(java.util.Arrays.equals(payload, Files.readAllBytes(opened.dexFile.toPath())),
                "Installed bytes differ");
        require(!opened.dexFile.canWrite(), "Dynamic code must be read-only");
        require("com.example.Entry".equals(repository.entryClassName(PLUGIN)), "Entry class lost");
        require(event("x2c.plugin.download", X2cEvent.Status.SUCCESS) != null, "No download event");
        require("test".equals(event("x2c.plugin.config", null).attributes.get("channel")),
                "Common attributes must be merged");

        int requests = REQUESTS.size();
        PluginRepository restarted = repository(root, config());
        require(restarted.applyConfig(Collections.singletonList(spec)).isReady(PLUGIN),
                "Installed payload must be reused");
        require(REQUESTS.size() == requests, "Installed payload must not be downloaded again");
    }

    private static void resumesAfterDroppedConnection(File root) throws Exception {
        REQUESTS.clear();
        DROPS.set(1);
        PluginRepository repository = repository(root, config());
        PluginRepository.SyncResult result = repository.applyConfig(
                Collections.singletonList(spec(3, payload(3), "drop", null)));
        require(result.isReady(PLUGIN), "Resumed download failed: " + result);
        require(REQUESTS.size() == 2, "Expected one dropped and one resumed request: " + REQUESTS);
        require(REQUESTS.get(1).contains("Range=bytes=") && !REQUESTS.get(1).contains("bytes=0-"),
                "Second request must resume with an HTTP Range: " + REQUESTS);
        require(!new File(root, ".downloads").exists()
                        || new File(root, ".downloads").list().length == 0,
                "Partial file must be removed after install");
    }

    private static void rejectsTamperedPayloadAfterRetries(File root) throws Exception {
        PluginRepository repository = repository(root, config());
        PluginRepository.SyncResult result = repository.applyConfig(
                Collections.singletonList(spec(4, payload(4), "bad", null)));
        expectOutcome(result, "DIGEST_MISMATCH");
        require(!repository.isActive(PLUGIN), "Tampered plugin must not be active");
    }

    private static void enforcesTotalDeadline(File root) throws Exception {
        PluginRepository.Config slow = baseConfig().totalTimeoutMs(400L).readTimeoutMs(5_000)
                .build();
        PluginRepository.SyncResult result = repository(root, slow).applyConfig(
                Collections.singletonList(spec(5, payload(5), "slow", null)));
        expectOutcome(result, "DOWNLOAD_TIMEOUT");
    }

    private static void rejectsBadMetadataBeforeDownloading(File root) throws Exception {
        PluginRepository repository = repository(root, config());
        require(repository.applyConfig(Collections.singletonList(spec(7, payload(7), "ok", null)))
                .isReady(PLUGIN), "Setup install failed");
        REQUESTS.clear();
        expectOutcome(repository.applyConfig(
                Collections.singletonList(spec(6, payload(6), "ok", null))), "DOWNGRADE_REJECTED");
        expectOutcome(repository.applyConfig(
                Collections.singletonList(spec(7, payload(77), "ok", null))), "VERSION_REUSED");
        expectOutcome(repository.applyConfig(Collections.singletonList(
                signed(8, payload(8), "ok", attacker))), "SIGNATURE_INVALID");
        expectOutcome(repository.applyConfig(Collections.singletonList(
                spec(9, payload(9), "ok", null, PluginActivityRegistry.CURRENT_RUNTIME_ABI + 1))),
                "ABI_MISMATCH");
        require(REQUESTS.isEmpty(), "Rejected metadata must not download: " + REQUESTS);
    }

    private static void enforcesDiskQuota(File root) throws Exception {
        PluginRepository.Config tiny = baseConfig().diskQuotaBytes(1024L).build();
        expectOutcome(repository(root, tiny).applyConfig(
                Collections.singletonList(spec(10, payload(10), "ok", null))), "DISK_QUOTA");
        PluginRepository.Config small = baseConfig().maxPayloadBytes(1024L).build();
        expectOutcome(repository(root, small).applyConfig(
                Collections.singletonList(spec(11, payload(11), "ok", null))), "PAYLOAD_TOO_LARGE");
    }

    private static void cleansUpAndStagesNewVersionWhileLoaded(File root) throws Exception {
        PluginRepository repository = repository(root, config());
        PluginSpec v20 = spec(20, payload(20), "ok", null);
        require(repository.applyConfig(Collections.singletonList(v20)).isReady(PLUGIN), "v20");
        PluginPackage loaded = repository.openActive(PLUGIN);
        repository.markLoaded(loaded);

        PluginSpec v21 = spec(21, payload(21), "ok", null);
        PluginRepository.SyncResult staged = repository.applyConfig(Collections.singletonList(v21));
        require(staged.outcomes.get(PLUGIN).state == PluginRepository.State.PENDING_RESTART,
                "A loaded plugin must not be replaced in-process: " + staged);
        require(loaded.dexFile.isFile(), "Loaded payload must survive cleanup");

        // Next process: only the configured version remains after cleanup.
        PluginRepository next = repository(root, config());
        require(next.applyConfig(Collections.singletonList(v21)).isReady(PLUGIN), "v21 ready");
        require(!loaded.dexFile.getParentFile().exists(), "Unconfigured old version must be removed");
        next.applyConfig(Collections.<PluginSpec>emptyList());
        require(!next.isActive(PLUGIN), "Removed plugin is no longer loadable");
        require(new File(root, PLUGIN).exists(),
                "A version active earlier in this process survives until the next process");
        repository(root, config()).applyConfig(Collections.<PluginSpec>emptyList());
        require(!new File(root, PLUGIN).exists(), "Plugin removed from configuration is deleted");
        require(event("x2c.plugin.cleanup", null) != null, "Cleanup must be reported");
    }

    private static void timeoutFallbackIsBoundToHostVersion(File root) throws Exception {
        PluginSpec spec = spec(30, payload(30), "ok", "com.example.Entry");
        require(repository(root, config()).applyConfig(Collections.singletonList(spec))
                .isReady(PLUGIN), "Setup");
        // A payload installed by an older store has no metadata files; reuse must backfill them.
        File version = new File(new File(root, PLUGIN), spec.descriptor.installationDirectoryName());
        require(new File(version, PluginStore.DESCRIPTOR_FILE).delete()
                        && new File(version, PluginStore.SIGNATURE_FILE).delete(), "Setup metadata");
        require(repository(root, config()).applyConfig(Collections.singletonList(spec))
                .isReady(PLUGIN), "Reuse of a legacy install");
        require(new File(version, PluginStore.DESCRIPTOR_FILE).isFile()
                        && new File(version, PluginStore.SIGNATURE_FILE).isFile(),
                "Reusing a legacy install must backfill descriptor/signature");

        PluginRepository sameHost = repository(root, config());
        require(sameHost.applyTimeoutFallback().equals(Collections.singletonList(PLUGIN)),
                "Fallback must reuse the server-confirmed version");
        require(sameHost.openActive(PLUGIN).versionCode == 30, "Fallback opens confirmed version");
        require("com.example.Entry".equals(sameHost.entryClassName(PLUGIN)), "Fallback entry");

        EVENTS.clear();
        PluginRepository upgradedHost = repository(root,
                PluginRepository.Config.builder(publisher.getPublic(), HOST_VERSION + 1)
                        .allowCleartext(true).build());
        require(upgradedHost.applyTimeoutFallback().isEmpty(),
                "A host upgrade invalidates the confirmed set");
        X2cEvent changed = event("x2c.plugin.fallback", X2cEvent.Status.FAILURE);
        require(changed != null && "HOST_VERSION_CHANGED".equals(changed.errorCode),
                "Host version change must be reported");
        expectCode("NOT_CONFIGURED", () -> upgradedHost.openActive(PLUGIN));

        PluginRepository configured = repository(root, config());
        configured.applyConfig(Collections.<PluginSpec>emptyList());
        require(configured.applyTimeoutFallback().isEmpty(),
                "A late timeout must not override the server answer");
    }

    private static void rejectsCleartextAndHttpErrors(File root) throws Exception {
        PluginRepository strict = repository(root,
                PluginRepository.Config.builder(publisher.getPublic(), HOST_VERSION).build());
        expectOutcome(strict.applyConfig(
                Collections.singletonList(spec(40, payload(40), "ok", null))), "CONFIG_INVALID");
        expectOutcome(repository(root, config()).applyConfig(
                Collections.singletonList(spec(41, payload(41), "missing", null))), "DOWNLOAD_HTTP");
    }

    // ---------------------------------------------------------------------------------------------

    private static PluginRepository repository(File root, PluginRepository.Config config) {
        return new PluginRepository(root, config);
    }

    private static PluginRepository.Config.Builder baseConfig() {
        return PluginRepository.Config.builder(publisher.getPublic(), HOST_VERSION)
                .allowCleartext(true).retryBackoffMs(10L).minFreeSpaceBytes(0L);
    }

    private static PluginRepository.Config config() {
        return baseConfig().build();
    }

    private static byte[] payload(int seed) {
        byte[] bytes = new byte[96 * 1024 + seed];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    /** A ZIP of alternating entry names and contents, like the plugin DEX JAR. */
    private static byte[] jar(Object... namesAndContents) throws IOException {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            for (int index = 0; index < namesAndContents.length; index += 2) {
                zip.putNextEntry(new java.util.zip.ZipEntry((String) namesAndContents[index]));
                zip.write((byte[]) namesAndContents[index + 1]);
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static PluginSpec spec(long version, byte[] payload, String mode, String entry)
            throws Exception {
        return spec(version, payload, mode, entry, PluginActivityRegistry.CURRENT_RUNTIME_ABI);
    }

    private static PluginSpec spec(long version, byte[] payload, String mode, String entry, int abi)
            throws Exception {
        PluginDescriptor descriptor = new PluginDescriptor(PLUGIN, version, version + ".0", abi,
                PluginDescriptor.EMPTY_DEPENDENCY_CLOSURE_SHA256, sha256(payload));
        String name = PLUGIN + "-" + version + "-" + descriptor.sha256;
        PAYLOADS.put(name, payload);
        PluginSpec.Builder builder = PluginSpec.builder(descriptor.signedBytes(),
                sign(descriptor, publisher), base + "/" + mode + "/" + name)
                .payloadSize(payload.length).expect(PLUGIN, version);
        if (entry != null) builder.entryClassName(entry);
        return builder.build();
    }

    private static PluginSpec signed(long version, byte[] payload, String mode, KeyPair key)
            throws Exception {
        PluginDescriptor descriptor = new PluginDescriptor(PLUGIN, version, version + ".0",
                PluginActivityRegistry.CURRENT_RUNTIME_ABI,
                PluginDescriptor.EMPTY_DEPENDENCY_CLOSURE_SHA256, sha256(payload));
        String name = PLUGIN + "-" + version + "-" + descriptor.sha256;
        PAYLOADS.put(name, payload);
        return PluginSpec.builder(descriptor.signedBytes(), sign(descriptor, key),
                base + "/" + mode + "/" + name).build();
    }

    private static byte[] sign(PluginDescriptor descriptor, KeyPair key) throws Exception {
        Signature signer = Signature.getInstance(PluginDescriptor.SIGNATURE_ALGORITHM);
        signer.initSign(key.getPrivate());
        signer.update(descriptor.signedBytes());
        return signer.sign();
    }

    private static String sha256(byte[] bytes) throws Exception {
        return PluginStore.hex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /** Modes: ok (Range-aware), drop (truncates the first N responses), bad, slow, missing. */
    private static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", PluginRepositorySelfTest::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void handle(HttpExchange exchange) throws IOException {
        String[] path = exchange.getRequestURI().getPath().split("/", 3);
        String mode = path[1];
        String range = exchange.getRequestHeaders().getFirst("Range");
        REQUESTS.add(mode + " Range=" + range);
        byte[] payload = PAYLOADS.get(path[2]);
        if (payload == null || "missing".equals(mode)) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }
        if ("bad".equals(mode)) {
            payload = payload.clone();
            payload[payload.length / 2] ^= 0x5a;
        }
        int start = 0;
        if (range != null && range.startsWith("bytes=")) {
            start = Integer.parseInt(range.substring(6, range.indexOf('-')));
            exchange.getResponseHeaders().add("Content-Range",
                    "bytes " + start + "-" + (payload.length - 1) + "/" + payload.length);
            exchange.sendResponseHeaders(206, payload.length - start);
        } else {
            exchange.sendResponseHeaders(200, payload.length);
        }
        try (OutputStream body = exchange.getResponseBody()) {
            if ("drop".equals(mode) && DROPS.getAndDecrement() > 0) {
                body.write(payload, start, (payload.length - start) / 2);
                body.flush();
                throw new IOException("simulated connection drop");
            }
            int chunk = 8192;
            for (int offset = start; offset < payload.length; offset += chunk) {
                if ("slow".equals(mode)) sleep(150L);
                body.write(payload, offset, Math.min(chunk, payload.length - offset));
            }
        } catch (IOException dropped) {
            exchange.close();
        }
    }

    // ---------------------------------------------------------------------------------------------

    private interface Action {
        void run() throws Exception;
    }

    private static void expectCode(String code, Action action) throws Exception {
        try {
            action.run();
            throw new AssertionError("Expected " + code);
        } catch (PluginException expected) {
            require(code.equals(expected.errorCode),
                    "Expected " + code + " but got " + expected.errorCode + ": "
                            + expected.getMessage());
        }
    }

    private static void expectOutcome(PluginRepository.SyncResult result, String code) {
        PluginRepository.Outcome outcome = result.outcomes.get(PLUGIN);
        require(outcome != null && outcome.state == PluginRepository.State.FAILED
                        && outcome.error != null && code.equals(outcome.error.errorCode),
                "Expected " + code + " but got " + result);
        X2cEvent failure = null;
        for (X2cEvent event : EVENTS) {
            if (event.status == X2cEvent.Status.FAILURE && code.equals(event.errorCode)) {
                failure = event;
            }
        }
        require(failure != null, "Failure " + code + " must be reported to X2cMonitor");
    }

    private static X2cEvent event(String name, X2cEvent.Status status) {
        X2cEvent found = null;
        for (X2cEvent event : EVENTS) {
            if (event.name.equals(name) && (status == null || event.status == status)) {
                found = event;
            }
        }
        return found;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
