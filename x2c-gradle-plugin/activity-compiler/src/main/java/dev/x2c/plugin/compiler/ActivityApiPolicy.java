package dev.x2c.plugin.compiler;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Which {@code android.app.Activity} instance APIs a plugin Activity may call or override.
 *
 * <p>The plugin delegate is never attached by the framework, so an Activity method that neither
 * {@code PluginActivity} overrides nor the transformer redirects would run against null framework
 * state. The policy turns that silent misbehavior into a build failure.</p>
 */
final class ActivityApiPolicy {
    enum Kind { CALLBACK, DELEGATE, REDIRECT, DENY }

    /** Access of one Activity-declared instance method. */
    static final class ActivityMethod {
        final boolean isPublic;
        final boolean isFinal;

        ActivityMethod(boolean isPublic, boolean isFinal) {
            this.isPublic = isPublic;
            this.isFinal = isFinal;
        }
    }

    static final String SNAPSHOT_RESOURCE = "activity-api.txt";
    static final String POLICY_RESOURCE = "plugin-activity-api.txt";
    static final String RESERVED_RESOURCE = "plugin-reserved-methods.txt";

    private final Map<String, ActivityMethod> activityMethods;
    private final Map<String, Kind> kinds;
    private final Map<String, String> denyReasons;

    private ActivityApiPolicy(
            Map<String, ActivityMethod> activityMethods,
            Map<String, Kind> kinds,
            Map<String, String> denyReasons) {
        this.activityMethods = activityMethods;
        this.kinds = kinds;
        this.denyReasons = denyReasons;
    }

    /**
     * Loads the bundled snapshot plus the Activity class of every supplied platform JAR. A newer
     * compileSdk therefore adds its new Activity methods to the checked surface automatically.
     */
    static ActivityApiPolicy load(Collection<File> platformArtifacts) throws IOException {
        Map<String, ActivityMethod> methods = new HashMap<String, ActivityMethod>();
        readSnapshot(methods);
        for (File artifact : platformArtifacts) {
            readPlatformActivity(artifact, methods);
        }
        Map<String, Kind> kinds = new HashMap<String, Kind>();
        Map<String, String> reasons = new HashMap<String, String>();
        readPolicy(kinds, reasons);
        for (Map.Entry<String, Kind> entry : kinds.entrySet()) {
            ActivityMethod method = methods.get(entry.getKey());
            if (method == null) {
                throw new IllegalStateException(
                        "Activity API policy entry is not an Activity method: " + entry.getKey());
            }
            if (entry.getValue() == Kind.REDIRECT && (!method.isPublic || method.isFinal)) {
                throw new IllegalStateException(
                        "Redirected Activity API must be public and non-final: " + entry.getKey());
            }
        }
        return new ActivityApiPolicy(
                Collections.unmodifiableMap(methods),
                Collections.unmodifiableMap(kinds),
                Collections.unmodifiableMap(reasons));
    }

    /** Returns null when {@code signature} (name + descriptor) is not declared by Activity. */
    ActivityMethod activityMethod(String signature) {
        return activityMethods.get(signature);
    }

    /** Returns null when the method is not listed, which means unsupported. */
    Kind kind(String signature) {
        return kinds.get(signature);
    }

    /** PluginActivity provides an implementation that plugin code may call and override. */
    boolean isOverriddenByRuntime(String signature) {
        Kind kind = kinds.get(signature);
        return kind == Kind.CALLBACK || kind == Kind.DELEGATE;
    }

    String unsupportedMessage(String signature, String context) {
        String reason = denyReasons.get(signature);
        return "Unsupported Activity API on a plugin Activity: " + signature + " in " + context
                + ". " + (reason != null ? reason
                : "The plugin delegate is not attached by the framework and the host container "
                        + "does not proxy this API. Call it on X2C.frameworkActivity(activity)."
                        + signature.substring(0, signature.indexOf('('))
                        + "(...) explicitly if running it on the host container is correct.");
    }

    String unsupportedOverrideMessage(String signature, String className) {
        String reason = denyReasons.get(signature);
        return "Plugin Activity " + className.replace('/', '.') + " overrides " + signature
                + ", which the host container never forwards to plugin Activities, so the "
                + "override would silently never run. "
                + (reason != null ? reason : "Remove the override or move the logic to a "
                        + "supported callback.");
    }

    private static void readSnapshot(Map<String, ActivityMethod> methods) throws IOException {
        for (String line : lines(SNAPSHOT_RESOURCE)) {
            String[] parts = line.split(" ");
            boolean isFinal = parts.length == 3 && "final".equals(parts[1]);
            if (parts.length != (isFinal ? 3 : 2)
                    || !("public".equals(parts[0]) || "protected".equals(parts[0]))) {
                throw new IllegalStateException("Malformed Activity API snapshot line: " + line);
            }
            methods.put(parts[parts.length - 1],
                    new ActivityMethod("public".equals(parts[0]), isFinal));
        }
    }

    private static void readPolicy(Map<String, Kind> kinds, Map<String, String> reasons)
            throws IOException {
        for (String line : lines(POLICY_RESOURCE)) {
            String[] parts = line.split(" ", 3);
            if (parts.length < 2) {
                throw new IllegalStateException("Malformed Activity API policy line: " + line);
            }
            Kind kind = Kind.valueOf(parts[0].toUpperCase(java.util.Locale.ROOT));
            if ((kind == Kind.DENY) != (parts.length == 3)) {
                throw new IllegalStateException(
                        "Only deny entries carry a reason in the Activity API policy: " + line);
            }
            if (kinds.put(parts[1], kind) != null) {
                throw new IllegalStateException("Duplicate Activity API policy entry: " + parts[1]);
            }
            if (kind == Kind.DENY) reasons.put(parts[1], parts[2]);
        }
    }

    /** Final methods the runtime root of {@code component} (Activity, Service, ...) adds. */
    static java.util.Set<String> reservedMethods(String component) {
        java.util.Set<String> result = new java.util.HashSet<String>();
        try {
            for (String line : lines(RESERVED_RESOURCE)) {
                String[] parts = line.split(" ", 2);
                if (parts[0].equals(component)) result.add(parts[1]);
            }
        } catch (IOException missing) {
            throw new IllegalStateException(missing);
        }
        return result;
    }

    private static java.util.List<String> lines(String resource) throws IOException {
        InputStream input = ActivityApiPolicy.class.getResourceAsStream(resource);
        if (input == null) throw new IOException("Missing compiler resource " + resource);
        java.util.List<String> result = new java.util.ArrayList<String>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty() && !line.startsWith("#")) result.add(line);
            }
        }
        return result;
    }

    private static void readPlatformActivity(File artifact, final Map<String, ActivityMethod> methods)
            throws IOException {
        if (!artifact.isFile()) return;
        try (JarFile jar = new JarFile(artifact)) {
            JarEntry entry = jar.getJarEntry("android/app/Activity.class");
            if (entry == null) return;
            try (InputStream input = jar.getInputStream(entry)) {
                new ClassReader(input).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override public MethodVisitor visitMethod(
                            int access, String name, String descriptor, String signature,
                            String[] exceptions) {
                        if (isInstanceApi(access, name)) {
                            methods.put(name + descriptor, new ActivityMethod(
                                    (access & Opcodes.ACC_PUBLIC) != 0,
                                    (access & Opcodes.ACC_FINAL) != 0));
                        }
                        return null;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            }
        }
    }

    static boolean isInstanceApi(int access, String name) {
        return (access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC
                | Opcodes.ACC_BRIDGE)) == 0
                && (access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0
                && !"<init>".equals(name);
    }
}
