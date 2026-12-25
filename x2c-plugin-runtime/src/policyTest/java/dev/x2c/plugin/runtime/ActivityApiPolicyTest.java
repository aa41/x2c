package dev.x2c.plugin.runtime;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.Test;

/**
 * Keeps the compiler's plugin Activity proxy table in lockstep with the runtime and compileSdk.
 *
 * <p>System properties: {@code x2c.policyFile}, {@code x2c.snapshotFile}, and
 * {@code x2c.updateActivityApi=true} to rewrite the snapshot from the current android.jar after a
 * compileSdk upgrade.</p>
 */
public final class ActivityApiPolicyTest {
    private static final List<String> failures = new ArrayList<String>();

    @Test public void policyTableMatchesRuntimeAndCompileSdk() throws Exception {
        failures.clear();
        Path policyFile = Paths.get(System.getProperty("x2c.policyFile"));
        Path snapshotFile = Paths.get(System.getProperty("x2c.snapshotFile"));
        boolean update = Boolean.getBoolean("x2c.updateActivityApi");
        ClassLoader loader = ActivityApiPolicyTest.class.getClassLoader();
        Class<?> activity = Class.forName("android.app.Activity", false, loader);
        Class<?> pluginActivity = Class.forName(
                "dev.x2c.plugin.runtime.PluginActivity", false, loader);
        Class<?> container = Class.forName(
                "dev.x2c.plugin.runtime.PluginContainerActivity", false, loader);

        Map<String, String> activityApi = activityApi(activity);
        verifySnapshot(snapshotFile, activityApi, update);

        Map<String, String> policy = readPolicy(policyFile);
        Set<String> pluginOverrides = declared(pluginActivity);
        pluginOverrides.retainAll(activityApi.keySet());
        Set<String> containerMethods = declared(container);

        Set<String> runtimeEntries = new TreeSet<String>();
        for (Map.Entry<String, String> entry : policy.entrySet()) {
            String signature = entry.getKey();
            String kind = entry.getValue();
            String access = activityApi.get(signature);
            if (access == null) {
                fail(kind + " entry is not an android.app.Activity method: " + signature);
                continue;
            }
            if ("callback".equals(kind) || "delegate".equals(kind)) {
                runtimeEntries.add(signature);
            }
            if ("callback".equals(kind) && !containerMethods.contains(signature)) {
                fail("callback is not forwarded by PluginContainerActivity: " + signature);
            }
            if ("redirect".equals(kind)
                    && (!access.startsWith("public ") || access.contains(" final "))) {
                fail("redirect must target a public non-final Activity API: " + signature);
            }
            if (("redirect".equals(kind) || "deny".equals(kind))
                    && pluginOverrides.contains(signature)) {
                fail(kind + " entry is overridden by PluginActivity; list it as callback "
                        + "or delegate instead: " + signature);
            }
        }
        for (String signature : pluginOverrides) {
            if (!runtimeEntries.contains(signature)) {
                fail("PluginActivity overrides an Activity method missing from the policy "
                        + "table as callback/delegate: " + signature);
            }
        }
        for (String signature : runtimeEntries) {
            if (!pluginOverrides.contains(signature)) {
                fail("callback/delegate entry is not overridden by PluginActivity: " + signature);
            }
        }
        if (!failures.isEmpty()) {
            StringBuilder message = new StringBuilder("Activity API policy is inconsistent:");
            for (String failure : failures) message.append("\n  - ").append(failure);
            throw new AssertionError(message.toString());
        }
        System.out.println("ActivityApiPolicyTest: passed (" + activityApi.size()
                + " Activity APIs, " + policy.size() + " policy entries)");
    }

    /** The compiler rejects business methods that would override a final method of these roots. */
    @Test public void reservedMethodsMatchTheRuntimeRoots() throws Exception {
        Path file = Paths.get(System.getProperty("x2c.policyFile"))
                .resolveSibling("plugin-reserved-methods.txt");
        ClassLoader loader = ActivityApiPolicyTest.class.getClassLoader();
        List<String> expected = new ArrayList<String>();
        expected.add("# <component> <signature>: final methods of the X2C runtime component roots.");
        expected.add("# Regenerate with -Px2c.updateActivityApi=true.");
        for (String[] root : new String[][] {{"Activity", "PluginActivity"},
                {"Service", "PluginService"}, {"Receiver", "PluginReceiver"},
                {"Provider", "PluginContentProvider"}}) {
            Set<String> signatures = new TreeSet<String>();
            for (Method method : Class.forName(
                    "dev.x2c.plugin.runtime." + root[1], false, loader).getDeclaredMethods()) {
                int modifiers = method.getModifiers();
                if (Modifier.isFinal(modifiers) && !method.isSynthetic()
                        && (Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers))) {
                    signatures.add(signature(method));
                }
            }
            for (String signature : signatures) expected.add(root[0] + ' ' + signature);
        }
        if (Boolean.getBoolean("x2c.updateActivityApi")) {
            Files.write(file, expected, StandardCharsets.UTF_8);
        }
        org.junit.Assert.assertEquals(expected, Files.readAllLines(file, StandardCharsets.UTF_8));
    }

    /** Signature -> snapshot line for every public/protected instance method of Activity. */
    private static Map<String, String> activityApi(Class<?> activity) {
        Map<String, String> result = new TreeMap<String, String>();
        for (Method method : activity.getDeclaredMethods()) {
            int modifiers = method.getModifiers();
            if (Modifier.isStatic(modifiers) || method.isSynthetic() || method.isBridge()
                    || !(Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers))) {
                continue;
            }
            String signature = signature(method);
            result.put(signature, (Modifier.isPublic(modifiers) ? "public" : "protected")
                    + (Modifier.isFinal(modifiers) ? " final " : " ") + signature);
        }
        return result;
    }

    private static void verifySnapshot(
            Path snapshotFile, Map<String, String> activityApi, boolean update)
            throws IOException {
        List<String> header = new ArrayList<String>();
        Set<String> current = new TreeSet<String>();
        for (String line : Files.readAllLines(snapshotFile, StandardCharsets.UTF_8)) {
            if (line.startsWith("#") || line.trim().isEmpty()) header.add(line);
            else current.add(line.trim());
        }
        Set<String> expected = new TreeSet<String>(activityApi.values());
        if (current.equals(expected)) return;
        if (update) {
            List<String> lines = new ArrayList<String>(header);
            lines.addAll(expected);
            Files.write(snapshotFile, lines, StandardCharsets.UTF_8);
            System.out.println("Updated Activity API snapshot: " + snapshotFile);
            return;
        }
        Set<String> added = new TreeSet<String>(expected);
        added.removeAll(current);
        Set<String> removed = new TreeSet<String>(current);
        removed.removeAll(expected);
        fail("Activity API snapshot differs from the compileSdk android.jar. Review the new "
                + "APIs for the proxy table, then rerun with -Px2c.updateActivityApi=true.\n"
                + "    added: " + added + "\n    removed: " + removed);
    }

    private static Map<String, String> readPolicy(Path policyFile) throws IOException {
        Map<String, String> result = new LinkedHashMap<String, String>();
        for (String line : Files.readAllLines(policyFile, StandardCharsets.UTF_8)) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] parts = line.split(" ", 3);
            if (result.put(parts[1], parts[0]) != null) {
                fail("duplicate policy entry: " + parts[1]);
            }
        }
        return result;
    }

    private static Set<String> declared(Class<?> type) {
        Set<String> result = new TreeSet<String>();
        for (Method method : type.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers()) && !method.isBridge()
                    && !method.isSynthetic()) {
                result.add(signature(method));
            }
        }
        return result;
    }

    private static String signature(Method method) {
        StringBuilder descriptor = new StringBuilder(method.getName()).append('(');
        for (Class<?> parameter : method.getParameterTypes()) {
            descriptor.append(descriptor(parameter));
        }
        return descriptor.append(')').append(descriptor(method.getReturnType())).toString();
    }

    private static String descriptor(Class<?> type) {
        if (type.isArray()) return "[" + descriptor(type.getComponentType());
        if (type == void.class) return "V";
        if (type == boolean.class) return "Z";
        if (type == byte.class) return "B";
        if (type == char.class) return "C";
        if (type == short.class) return "S";
        if (type == int.class) return "I";
        if (type == long.class) return "J";
        if (type == float.class) return "F";
        if (type == double.class) return "D";
        return "L" + type.getName().replace('.', '/') + ";";
    }

    private static void fail(String message) {
        failures.add(message);
    }
}
