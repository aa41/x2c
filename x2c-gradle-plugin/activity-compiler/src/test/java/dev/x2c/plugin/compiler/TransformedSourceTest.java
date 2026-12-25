package dev.x2c.plugin.compiler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Compiles business source with javac, transforms it and links the result against the real runtime
 * sources. The JVM verifier then rejects what would be a VerifyError or IncompatibleClassChangeError
 * on the device.
 */
public final class TransformedSourceTest {
    private static final String IMPORTS = "package p; import android.app.*; import android.content.*; "
            + "import android.database.*; import android.net.Uri; import android.os.*; "
            + "import dev.x2c.plugin.api.*; ";
    private static final String PAGE =
            IMPORTS + "@X2cPluginActivity public class Page extends Activity {}";

    private static Path root;
    private static File androidJar;
    private static File runtime;
    private int directories;

    @BeforeClass public static void compileRuntime() throws Exception {
        androidJar = androidJar();
        Assume.assumeTrue("Android SDK not found", androidJar != null);
        root = Files.createTempDirectory("x2c-transformed-source-");
        List<Path> sources = new ArrayList<Path>();
        for (String module : new String[] {
                "x2c-runtime", "x2c-plugin-api", "x2c-plugin-loader", "x2c-plugin-runtime",
                "x2c-plugin-base"}) {
            Path directory = Paths.get("../..", module, "src/main/java");
            try (Stream<Path> files = Files.walk(directory)) {
                sources.addAll(files.filter(file -> file.toString().endsWith(".java"))
                        .collect(Collectors.toList()));
            }
        }
        Path resources = root.resolve("R.java");
        Files.write(resources, ("package dev.x2c.plugin.runtime; final class R { static final class "
                + "style { static final int X2cPluginContainer_Opaque = 1, "
                + "X2cPluginContainer_Translucent = 2; } }").getBytes(StandardCharsets.UTF_8));
        sources.add(resources);
        runtime = root.resolve("runtime").toFile();
        javac(sources, runtime, androidJar);
    }

    @AfterClass public static void deleteTemporaryFiles() throws IOException {
        if (root == null) return;
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.sorted(Collections.reverseOrder()).collect(Collectors.toList())) {
                Files.delete(file);
            }
        }
    }

    @Test public void finalComponentApisAcceptAnyReceiver() throws Exception {
        File jar = transform(Collections.<File>emptyList(),
                IMPORTS + "@X2cPluginService public class Sync extends Service {"
                        + " public IBinder onBind(Intent i) { stopCompat(this); return null; }"
                        + " static void stopCompat(Service s) { s.stopForeground(true); s.stopSelf(); }"
                        + " int type() { Runnable r = this::stopSelf; r.run();"
                        + " return getForegroundServiceType(); } }",
                IMPORTS + "@X2cPluginService public class Shared extends"
                        + " dev.x2c.plugin.base.BasePluginService {"
                        + " public IBinder onBind(Intent i) { super.stopSelf(); return null; } }",
                IMPORTS + "public class Notifications { static void stop(Service s) { s.stopSelf(1); }"
                        + " static boolean ordered(BroadcastReceiver r) { return r.isOrderedBroadcast(); } }",
                IMPORTS + "@X2cPluginReceiver public class Refresh extends BroadcastReceiver {"
                        + " public void onReceive(Context c, Intent i) { if (is(this)) goAsync(); }"
                        + " static boolean is(BroadcastReceiver r) { return r.isOrderedBroadcast(); } }");
        link(jar);
        Set<String> calls = calls(jar);
        assertTrue(calls.toString(),
                calls.contains("dev/x2c/plugin/runtime/ServiceApiBridge.stopSelf(Landroid/app/Service;)V"));
        assertTrue(calls.toString(), calls.contains("dev/x2c/plugin/runtime/ReceiverApiBridge"
                + ".isOrderedBroadcast(Landroid/content/BroadcastReceiver;)Z"));
        for (String call : calls) {
            assertFalse(call, call.matches("(android/app/Service|dev/x2c/plugin/base/.*)\\.stop.*"));
        }
    }

    @Test public void platformServicesReceiveTheContainer() throws Exception {
        File jar = transform(Collections.<File>emptyList(),
                IMPORTS + "@X2cPluginActivity public class Page extends Activity {"
                        + " void open(android.view.View v) { startActivity(new Intent(),"
                        + " ActivityOptions.makeSceneTransitionAnimation(this, v, \"x\").toBundle()); }"
                        + " void unlock(KeyguardManager k) { k.requestDismissKeyguard(this, null); } }");
        link(jar);
        assertTrue(calls(jar).contains("dev/x2c/plugin/runtime/ActivityApiBridge"
                + ".platformArgument(Landroid/app/Activity;)Landroid/app/Activity;"));
    }

    @Test public void providerCursorsAndObserversUseRoutedUris() throws Exception {
        File jar = transform(Collections.<File>emptyList(),
                IMPORTS + "@X2cPluginProvider(authority = \"p.data\") public class Data extends"
                        + " ContentProvider { static class Rows extends MatrixCursor {"
                        + " Rows() { super(new String[0]); } }"
                        + " public boolean onCreate() { return true; }"
                        + " public Cursor query(Uri u, String[] a, String b, String[] c, String d) {"
                        + " Cursor any = new MatrixCursor(a); any.setNotificationUri(resolver(), u);"
                        + " Rows own = new Rows(); own.setNotificationUri(resolver(), u); return own; }"
                        + " ContentResolver resolver() { return getContext().getContentResolver(); }"
                        + " void stop(ContentObserver o) { resolver().unregisterContentObserver(o); }"
                        + " public String getType(Uri u) { return null; }"
                        + " public Uri insert(Uri u, ContentValues v) { return null; }"
                        + " public int delete(Uri u, String s, String[] a) { return 0; }"
                        + " public int update(Uri u, ContentValues v, String s, String[] a) { return 0; } }");
        link(jar);
        for (String call : calls(jar)) {
            assertFalse(call, call.contains("setNotificationUri(Landroid/content/ContentResolver;L"));
            assertFalse(call, call.startsWith("android/content/ContentResolver."));
        }
    }

    @Test public void methodsReservedByTheRuntimeAreRejected() throws Exception {
        for (String source : new String[] {
                "@X2cPluginActivity public class A extends Activity { public String getPluginId()"
                        + " { return \"\"; } }",
                "@X2cPluginReceiver public class A extends BroadcastReceiver {"
                        + " protected static String getPluginId() { return \"\"; }"
                        + " public void onReceive(Context c, Intent i) {} }"}) {
            String message = failure(Collections.<File>emptyList(), IMPORTS + source);
            assertTrue(message, message.contains("getPluginId") && message.contains("rename it"));
        }
        // Private methods never override.
        link(transform(Collections.<File>emptyList(), IMPORTS + "@X2cPluginActivity public class A"
                + " extends Activity { private String getPluginId() { return \"\"; }"
                + " public String id() { return getPluginId(); } }"));
    }

    @Test public void copiedBaseMustNotDependOnHostInternals() throws Exception {
        String page = "package p; @dev.x2c.plugin.api.X2cPluginActivity"
                + " public class Page extends b.Base {}";
        File hidden = compile(new File[] {androidJar, runtime},
                "package b; @dev.x2c.plugin.api.X2cPluginBase public class Base"
                        + " extends android.app.Activity { void go() { new Tracker().hit(); } }",
                "package b; class Tracker { void hit() {} }");
        String message = failure(Collections.singletonList(hidden), page);
        assertTrue(message, message.contains("b.Tracker") && message.contains("is not public")
                && message.contains("include = b.Tracker.class"));

        File mentioning = compile(new File[] {androidJar, runtime},
                "package b; @dev.x2c.plugin.api.X2cPluginBase public class Base"
                        + " extends android.app.Activity { void go() { BaseUtil.hello(this); } }",
                "package b; public class BaseUtil { public static void hello(Base base) {} }");
        message = failure(Collections.singletonList(mentioning), page);
        assertTrue(message, message.contains("expects the host's own b.Base"));

        File included = compile(new File[] {androidJar, runtime},
                "package b; @dev.x2c.plugin.api.X2cPluginBase(include = Tracker.class) public class Base"
                        + " extends android.app.Activity { void go() { new Tracker().hit();"
                        + " Host.log(1); } }",
                "package b; class Tracker { void hit() {} }",
                "package b; public class Host { public static void log(int value) {} }",
                "package b; public abstract class HostCallback { protected HostCallback() {}"
                        + " protected void done() {} }");
        link(transform(Collections.singletonList(included), page,
                "package p; class Callback extends b.HostCallback {"
                        + " @Override protected void done() { super.done(); } }"), included);
    }

    @Test public void sharedRuntimeBaseCanBeTheRootOfAMarkedBase() throws Exception {
        File base = compile(new File[] {androidJar, runtime},
                "package b; @dev.x2c.plugin.api.X2cPluginBase public class Base"
                        + " extends dev.x2c.plugin.base.BasePluginActivity {}");
        link(transform(Arrays.asList(base, runtime), "package p; @dev.x2c.plugin.api.X2cPluginActivity"
                + " public class Page extends b.Base {}"));
    }

    @Test public void conflictingHostOnlyClassesDoNotMatter() throws Exception {
        File first = compile(new File[0], "package z; public class U { public int a; }");
        File second = compile(new File[0], "package z; public class U { public int b; }");
        link(transform(Arrays.asList(first, second), PAGE));
    }

    private File transform(List<File> compileOnly, String... sources) throws Exception {
        List<File> classpath = new ArrayList<File>(compileOnly);
        classpath.add(runtime);
        classpath.add(androidJar);
        File classes = compile(classpath.toArray(new File[0]), sources);
        File input = jar(classes);
        File output = new File(directory(), "output.jar");
        new ActivityJarTransformer().transform(input, Collections.<File>emptyList(), compileOnly,
                Collections.singletonList(androidJar), output, "sample.plugin");
        return output;
    }

    private String failure(List<File> compileOnly, String... sources) throws Exception {
        try {
            transform(compileOnly, sources);
        } catch (IllegalStateException expected) {
            return expected.getMessage();
        }
        throw new AssertionError("Expected the transformation to fail");
    }

    /** Loads and verifies every class of the payload. */
    private static void link(File jar, File... host) throws Exception {
        List<URL> urls = new ArrayList<URL>();
        for (File file : new File[] {jar, runtime, androidJar}) urls.add(file.toURI().toURL());
        for (File file : host) urls.add(file.toURI().toURL());
        try (URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]),
                ClassLoader.getSystemClassLoader().getParent())) {
            int linked = 0;
            for (String entry : classEntries(jar)) {
                Class<?> type = loader.loadClass(
                        entry.substring(0, entry.length() - 6).replace('/', '.'));
                Class.forName(type.getName(), true, loader);
                linked++;
            }
            assertTrue("payload is empty", linked > 0);
        }
    }

    private static Set<String> calls(File jar) throws IOException {
        final Set<String> calls = new TreeSet<String>();
        try (JarFile file = new JarFile(jar)) {
            for (String entry : classEntries(jar)) {
                if (entry.startsWith("dev/x2c/generated/")) continue;
                new ClassReader(file.getInputStream(file.getJarEntry(entry))).accept(
                        new ClassVisitor(Opcodes.ASM9) {
                            @Override public MethodVisitor visitMethod(int access, String name,
                                    String descriptor, String signature, String[] exceptions) {
                                return new MethodVisitor(Opcodes.ASM9) {
                                    @Override public void visitMethodInsn(int opcode, String owner,
                                            String method, String type, boolean isInterface) {
                                        calls.add(owner + '.' + method + type);
                                    }
                                };
                            }
                        }, 0);
            }
        }
        return calls;
    }

    private static List<String> classEntries(File jar) throws IOException {
        try (JarFile file = new JarFile(jar)) {
            return Collections.list(file.entries()).stream().map(JarEntry::getName)
                    .filter(name -> name.endsWith(".class")).collect(Collectors.toList());
        }
    }

    private File compile(File[] classpath, String... sources) throws Exception {
        File directory = directory();
        List<Path> files = new ArrayList<Path>();
        for (String source : sources) {
            java.util.regex.Matcher name = java.util.regex.Pattern
                    .compile("(?:public |; |abstract )class (\\w+)").matcher(source);
            assertTrue(source, name.find());
            Path file = directory.toPath().resolve(name.group(1) + ".java");
            Files.write(file, source.getBytes(StandardCharsets.UTF_8));
            files.add(file);
        }
        File classes = new File(directory, "classes");
        javac(files, classes, classpath);
        return classes;
    }

    private static void javac(List<Path> sources, File output, File... classpath)
            throws IOException {
        Files.createDirectories(output.toPath());
        List<String> arguments = new ArrayList<String>(Arrays.asList("-d", output.getPath(),
                "--release", "8", "-nowarn", "-proc:none", "-Xlint:none", "-encoding", "UTF-8",
                "-classpath", Arrays.stream(classpath).map(File::getPath)
                        .collect(Collectors.joining(File.pathSeparator))));
        for (Path source : sources) arguments.add(source.toString());
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int result = ToolProvider.getSystemJavaCompiler().run(
                null, null, errors, arguments.toArray(new String[0]));
        assertEquals(new String(errors.toByteArray(), StandardCharsets.UTF_8), 0, result);
    }

    private File jar(File classes) throws IOException {
        File jar = new File(directory(), "input.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar.toPath()));
                Stream<Path> files = Files.walk(classes.toPath())) {
            for (Path file : files.filter(Files::isRegularFile).collect(Collectors.toList())) {
                output.putNextEntry(new JarEntry(classes.toPath().relativize(file).toString()
                        .replace(File.separatorChar, '/')));
                Files.copy(file, output);
                output.closeEntry();
            }
        }
        return jar;
    }

    private File directory() throws IOException {
        return Files.createTempDirectory(root, "case" + directories++).toFile();
    }

    private static File androidJar() throws IOException {
        List<String> roots = new ArrayList<String>(Arrays.asList(
                System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"),
                System.getProperty("user.home") + "/Library/Android/sdk",
                System.getProperty("user.home") + "/Android/Sdk"));
        File local = new File("../../local.properties");
        if (local.isFile()) {
            Properties properties = new Properties();
            properties.load(new java.io.StringReader(
                    new String(Files.readAllBytes(local.toPath()), StandardCharsets.UTF_8)));
            roots.add(0, properties.getProperty("sdk.dir"));
        }
        for (String sdk : roots) {
            if (sdk == null) continue;
            File jar = new File(sdk, "platforms/android-36/android.jar");
            if (jar.isFile()) return jar;
        }
        return null;
    }
}
