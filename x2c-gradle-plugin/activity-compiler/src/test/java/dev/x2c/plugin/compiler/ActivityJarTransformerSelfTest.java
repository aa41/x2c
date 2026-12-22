package dev.x2c.plugin.compiler;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

public final class ActivityJarTransformerSelfTest {
    private static Path root;
    private static ActivityTransformResult result;
    private static byte[] firstOutput;
    private static byte[] secondOutput;
    private static Map<String, byte[]> classes;

    /** Transforms one representative input twice; most tests inspect that shared output. */
    @BeforeClass public static void transformSampleInput() throws Exception {
        root = Files.createTempDirectory("x2c-activity-transform-");
        Path input = root.resolve("input.jar");
        Path first = root.resolve("first.jar");
        Path second = root.resolve("second.jar");
        writeInput(input);
        result = new ActivityJarTransformer().transform(input.toFile(), first.toFile(), "sample.plugin");
        new ActivityJarTransformer().transform(input.toFile(), second.toFile(), "sample.plugin");
        firstOutput = Files.readAllBytes(first);
        secondOutput = Files.readAllBytes(second);
        classes = readJar(first.toFile());
    }

    @AfterClass public static void deleteRoot() throws Exception {
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.delete(path); } catch (Exception ignored) {}
            });
        }
    }

    @Test public void runtimeAbiIsCurrent() {
        require(ActivityJarTransformer.CURRENT_RUNTIME_ABI == 9,
                "Activity runtime ABI must be bumped when the host/plugin bridge changes");
    }

    @Test public void transformsEveryComponentDeterministically() {
        require(result.activities.size() == 4, "Expected four transformed Activities");
        require(result.services.size() == 2, "Expected two transformed Services");
        require(result.receivers.size() == 2, "Expected two transformed Receivers");
        require(result.providers.size() == 2, "Expected two transformed Providers");
        require("sample.plugin".equals(result.pluginId), "Wrong plugin ID");
        require(Arrays.equals(firstOutput, secondOutput), "Transformed JAR must be deterministic");
    }

    @Test public void recordsActivityMetadata() {
        verifyActivity(
                classes.get("sample/FirstActivity.class"),
                "SINGLE_TOP",
                "sample.detail.light.v1",
                "TRANSLUCENT");
        verifyActivity(classes.get("sample/SecondActivity.class"), "STANDARD", "", "OPAQUE");
    }

    @Test public void rewritesActivityHierarchies() {
        verifyActivityHierarchy(classes);
        verifySharedBaseHierarchy(classes);
    }

    @Test public void rewritesServiceReceiverAndProviderRoots() {
        verifySuperclass(classes.get("sample/ProbeService.class"),
                "dev/x2c/plugin/runtime/PluginService",
                "Service superclass was not transformed");
        verifySuperclass(classes.get("sample/ProbeReceiver.class"),
                "dev/x2c/plugin/runtime/PluginReceiver",
                "Receiver superclass was not transformed");
        verifySuperclass(classes.get("sample/ProbeProvider.class"),
                "dev/x2c/plugin/runtime/PluginContentProvider",
                "Provider superclass was not transformed");
        verifySuperclass(classes.get("sample/SharedProbeService.class"),
                "dev/x2c/plugin/base/BasePluginService",
                "Shared Service base must retain its host ClassLoader boundary");
        verifySuperclass(classes.get("sample/SharedProbeReceiver.class"),
                "dev/x2c/plugin/base/BasePluginReceiver",
                "Shared Receiver base must retain its host ClassLoader boundary");
        verifySuperclass(classes.get("sample/SharedProbeProvider.class"),
                "dev/x2c/plugin/base/BasePluginProvider",
                "Shared Provider base must retain its host ClassLoader boundary");
    }

    @Test public void bridgesFinalActivityApiCallSites() {
        verifyHelperCallSite(classes.get("sample/Helper.class"));
    }

    @Test public void rewritesMethodReferences() {
        verifyMethodReferences(classes.get("sample/MethodReferenceHelper.class"));
    }

    @Test public void virtualizesContentResolverCalls() {
        verifyContentResolverCallSite(classes.get("sample/ProviderClient.class"));
    }

    @Test public void generatesDirectRegistry() {
        verifyRegistry(classes.get("dev/x2c/generated/plugin/ComponentRegistry.class"));
    }

    @Test public void packagesExternalDependencyClosure() throws Exception {
        verifyExternalDependencyClosure(root);
    }

    @Test public void copiesMarkedCompileOnlyBaseClosure() throws Exception {
        verifyCompileOnlyBaseClosure(root);
    }

    @Test public void fallsBackToHostWithoutBusinessBase() throws Exception {
        verifyHostFallbackWithoutBusinessBase(root);
    }

    @Test public void closesCompileOnlyStructuralClosure() throws Exception {
        verifyCompileOnlyStructuralClosure(root);
    }

    @Test public void closesCompileOnlyAnonymousClasses() throws Exception {
        verifyCompileOnlyAnonymousClassClosure(root);
    }

    @Test public void enforcesActivityApiPolicy() throws Exception {
        verifyActivityApiPolicy(root);
    }

    @Test public void recordsConfigChangesAndCountsTheirContainersSeparately() throws Exception {
        Path input = root.resolve("config-changes.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(input.toFile())))) {
            for (int index = 0; index < 8; index++) {
                add(jar, "sample/Plain" + index + ".class",
                        configActivity("sample/Plain" + index));
                add(jar, "sample/Video" + index + ".class", configActivity(
                        "sample/Video" + index, "ORIENTATION", "SCREEN_SIZE"));
            }
        }
        Path output = root.resolve("config-changes-output.jar");
        ActivityTransformResult transformed = new ActivityJarTransformer().transform(
                input.toFile(), output.toFile(), "sample.plugin");
        TransformedActivity video = null;
        for (TransformedActivity activity : transformed.activities) {
            if (activity.className.equals("sample.Video0")) video = activity;
        }
        require(video != null && video.configChangesMask == 0x480
                        && video.configChanges.equals(Arrays.asList("ORIENTATION", "SCREEN_SIZE")),
                "configChanges must be recorded with ActivityInfo masks");
        final boolean[] emitted = {false};
        new org.objectweb.asm.ClassReader(readJar(output.toFile()).get(
                "dev/x2c/generated/plugin/ComponentRegistry.class")).accept(
                new org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
                    @Override public MethodVisitor visitMethod(int access, String name,
                            String descriptor, String signature, String[] exceptions) {
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override public void visitMethodInsn(int opcode, String owner,
                                    String method, String desc, boolean isInterface) {
                                if ("dev/x2c/plugin/api/PluginActivityInfo".equals(owner)
                                        && desc.endsWith(
                                                "PluginWindowProfile;ILjava/lang/String;Z)V")) {
                                    emitted[0] = true;
                                }
                            }
                        };
                    }
                }, 0);
        require(emitted[0], "Registry must construct PluginActivityInfo with the configChanges mask");

        // standard containers are shared at runtime, so page count is not limited by the pool.
        Path manyPages = root.resolve("config-many-pages.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(manyPages.toFile())))) {
            for (int index = 0; index < 9; index++) {
                add(jar, "sample/Rotating" + index + ".class",
                        configActivity("sample/Rotating" + index, "ORIENTATION"));
            }
        }
        new ActivityJarTransformer().transform(
                manyPages.toFile(), root.resolve("config-many-pages-output.jar").toFile(),
                "sample.many");

        Path unknown = root.resolve("config-unknown.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(unknown.toFile())))) {
            add(jar, "sample/Unknown.class", configActivity("sample/Unknown", "GRAMMATICAL_GENDER"));
        }
        expectFailure(unknown, root.resolve("config-unknown-output.jar"),
                "Unknown @X2cPluginActivity configChanges value GRAMMATICAL_GENDER");
    }

    @Test public void recordsRoutesAndRejectsInvalidRouteTables() throws Exception {
        Path input = root.resolve("routes.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(input.toFile())))) {
            add(jar, "sample/Home.class", routeActivity("sample/Home", "/home/", true));
            add(jar, "sample/Detail.class", routeActivity("sample/Detail", "/order/detail", false));
            add(jar, "sample/Hidden.class", routeActivity("sample/Hidden", null, false));
        }
        Path output = root.resolve("routes-output.jar");
        ActivityTransformResult transformed = new ActivityJarTransformer().transform(
                input.toFile(), output.toFile(), "sample.plugin");
        Map<String, TransformedActivity> byName = new HashMap<String, TransformedActivity>();
        for (TransformedActivity activity : transformed.activities) {
            byName.put(activity.className, activity);
        }
        require(byName.get("sample.Home").route.equals("/home") && byName.get("sample.Home").entry,
                "Entry route must be normalized and recorded");
        require(byName.get("sample.Detail").route.equals("/order/detail")
                        && !byName.get("sample.Detail").entry, "Route must be recorded");
        require(byName.get("sample.Hidden").route.isEmpty(), "Unrouted Activity keeps empty route");
        final boolean[] emitted = {false};
        new org.objectweb.asm.ClassReader(readJar(output.toFile()).get(
                "dev/x2c/generated/plugin/ComponentRegistry.class")).accept(
                new org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
                    @Override public MethodVisitor visitMethod(int access, String name,
                            String descriptor, String signature, String[] exceptions) {
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override public void visitMethodInsn(int opcode, String owner,
                                    String method, String desc, boolean isInterface) {
                                if ("dev/x2c/plugin/api/PluginActivityInfo".equals(owner)
                                        && desc.endsWith("ILjava/lang/String;Z)V")) {
                                    emitted[0] = true;
                                }
                            }
                        };
                    }
                }, 0);
        require(emitted[0], "Registry must construct PluginActivityInfo with route and entry");

        expectRouteFailure("routes-duplicate", "Duplicate plugin route /same",
                routeActivity("sample/A", "/same", false), routeActivity("sample/B", "/same/", false));
        expectRouteFailure("routes-entries", "More than one entry Activity",
                routeActivity("sample/A", "/a", true), routeActivity("sample/B", "/b", true));
        expectRouteFailure("routes-invalid", "Invalid @X2cPluginActivity route",
                routeActivity("sample/A", "detail", false));
    }

    private static void expectRouteFailure(String label, String message, byte[]... activities)
            throws Exception {
        Path input = root.resolve(label + ".jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(input.toFile())))) {
            for (byte[] activity : activities) {
                add(jar, new org.objectweb.asm.ClassReader(activity).getClassName() + ".class",
                        activity);
            }
        }
        expectFailure(input, root.resolve(label + "-output.jar"), message);
    }

    private static byte[] routeActivity(String name, String route, boolean entry) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
                name, null, "android/app/Activity", null);
        AnnotationVisitor annotation = writer.visitAnnotation(
                "Ldev/x2c/plugin/api/X2cPluginActivity;", false);
        if (route != null) annotation.visit("route", route);
        if (entry) annotation.visit("entry", Boolean.TRUE);
        annotation.visitEnd();
        MethodVisitor constructor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, "android/app/Activity", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] configActivity(String name, String... changes) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
                name, null, "android/app/Activity", null);
        AnnotationVisitor annotation = writer.visitAnnotation(
                "Ldev/x2c/plugin/api/X2cPluginActivity;", false);
        if (changes.length > 0) {
            AnnotationVisitor array = annotation.visitArray("configChanges");
            for (String change : changes) {
                array.visitEnum(null, "Ldev/x2c/plugin/api/PluginConfigChange;", change);
            }
            array.visitEnd();
        }
        annotation.visitEnd();
        MethodVisitor constructor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, "android/app/Activity", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    @Test public void failsClosed() throws Exception {
        verifyFailClosed(root);
    }

    private static void verifyExternalDependencyClosure(Path root) throws Exception {
        Path plugin = root.resolve("closure-plugin.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(plugin.toFile())))) {
            add(jar, "sample/ExternalDerivedActivity.class", activity(
                    "sample/ExternalDerivedActivity",
                    "business/BusinessBaseActivity", "SINGLE_TASK"));
        }
        Path dependency = root.resolve("business-base.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(dependency.toFile())))) {
            add(jar, "business/BusinessBaseActivity.class", baseActivity(
                    "business/BusinessBaseActivity", "android/app/Activity"));
        }
        Path output = root.resolve("closure-output.jar");
        ActivityTransformResult result = new ActivityJarTransformer().transform(
                plugin.toFile(), Collections.singleton(dependency.toFile()),
                output.toFile(), "sample.closure");
        require(result.dependencies.size() == 1,
                "Dependency closure metadata is missing");
        require(result.dependencyClosureSha256.matches("[0-9a-f]{64}"),
                "Dependency closure digest is missing");
        PackagedDependency metadata = result.dependencies.get(0);
        require("business-base.jar".equals(metadata.artifactName)
                        && "jar".equals(metadata.artifactType)
                        && metadata.classCount == 1
                        && metadata.classesSha256.matches("[0-9a-f]{64}"),
                "Dependency closure metadata is invalid");
        Map<String, byte[]> classes = readJar(output.toFile());
        verifySuperclass(classes.get("sample/ExternalDerivedActivity.class"),
                "business/BusinessBaseActivity",
                "Plugin entry must retain the external business base");
        verifySuperclass(classes.get("business/BusinessBaseActivity.class"),
                "dev/x2c/plugin/runtime/PluginActivity",
                "External business base root was not transformed");

        Path duplicate = root.resolve("duplicate-dependency.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(duplicate.toFile())))) {
            add(jar, "sample/ExternalDerivedActivity.class", activity(
                    "sample/ExternalDerivedActivity", "android/app/Activity", null));
        }
        expectDependencyFailure(plugin, duplicate, root.resolve("duplicate-output.jar"),
                "Duplicate plugin-private class sample.ExternalDerivedActivity");

        Path resourceAar = root.resolve("resource-base.aar");
        try (JarOutputStream aar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(resourceAar.toFile())))) {
            add(aar, "res/layout/base.xml", new byte[] {1});
        }
        expectDependencyFailure(plugin, resourceAar, root.resolve("resource-output.jar"),
                "only accepts resource-free AARs");

        Path androidX = root.resolve("androidx-base.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(androidX.toFile())))) {
            add(jar, "androidx/sample/Unsupported.class", baseActivity(
                    "androidx/sample/Unsupported", "android/app/Activity"));
        }
        expectDependencyFailure(plugin, androidX, root.resolve("androidx-output.jar"),
                "does not support AndroidX/AppCompat/Material");
    }

    private static void verifyCompileOnlyBaseClosure(Path root) throws Exception {
        Path plugin = root.resolve("compile-only-plugin.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(plugin.toFile())))) {
            add(jar, "sample/CompileOnlyDerivedActivity.class", activity(
                    "sample/CompileOnlyDerivedActivity",
                    "business/MarkedBusinessBaseActivity", "SINGLE_TASK"));
        }
        Path compileOnly = root.resolve("compile-only-business.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(compileOnly.toFile())))) {
            add(jar, "business/MarkedBusinessBaseActivity.class",
                    markedBaseActivity(
                            "business/MarkedBusinessBaseActivity",
                            "android/app/Activity",
                            "business/BaseHelper",
                            "business/ReflectiveHelper"));
            add(jar, "business/BaseHelper.class", plainObject("business/BaseHelper"));
            add(jar, "business/ReflectiveHelper.class",
                    plainObject("business/ReflectiveHelper"));
            add(jar, "business/UnrelatedHelper.class",
                    plainObject("business/UnrelatedHelper"));
        }

        Path output = root.resolve("compile-only-output.jar");
        ActivityTransformResult result = new ActivityJarTransformer().transform(
                plugin.toFile(), Collections.<File>emptyList(),
                Collections.singleton(compileOnly.toFile()),
                output.toFile(), "sample.compile-only");
        require(result.dependencies.size() == 1,
                "Selected compileOnly closure metadata is missing");
        PackagedDependency metadata = result.dependencies.get(0);
        require("compile-only-business.jar".equals(metadata.artifactName)
                        && "compileOnly-jar".equals(metadata.artifactType)
                        && metadata.classCount == 2,
                "Selected compileOnly closure metadata is invalid");
        Map<String, byte[]> classes = readJar(output.toFile());
        verifySuperclass(classes.get("business/MarkedBusinessBaseActivity.class"),
                "dev/x2c/plugin/runtime/PluginActivity",
                "Marked compileOnly Activity root was not transformed");
        require(!classes.containsKey("business/BaseHelper.class"),
                "Host-fallback dependency leaked into the plugin-private payload");
        require(classes.containsKey("business/ReflectiveHelper.class"),
                "Explicit @X2cPluginBase.include helper was not selected");
        require(!classes.containsKey("business/UnrelatedHelper.class"),
                "Unrelated compileOnly project class leaked into the payload");
        Path invalidPlugin = root.resolve("invalid-compile-only-plugin.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(invalidPlugin.toFile())))) {
            add(jar, "sample/InvalidDerivedActivity.class", activity(
                    "sample/InvalidDerivedActivity", "business/MarkedNonActivityBase", null));
        }
        Path invalidCompileOnly = root.resolve("invalid-compile-only-base.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(invalidCompileOnly.toFile())))) {
            add(jar, "business/MarkedNonActivityBase.class",
                    markedBaseActivity("business/MarkedNonActivityBase", "java/lang/Object",
                            null, null));
        }
        expectCompileOnlyFailure(
                invalidPlugin,
                invalidCompileOnly,
                root.resolve("invalid-compile-only-output.jar"),
                "currently supports only Activity inheritance roots");
    }

    private static void verifyHostFallbackWithoutBusinessBase(Path root) throws Exception {
        Path plugin = root.resolve("direct-host-fallback-plugin.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(plugin.toFile())))) {
            add(jar, "sample/DirectHostDependencyActivity.class", activityWithHostDependency(
                    "sample/DirectHostDependencyActivity", "business/DirectHostDependency"));
        }
        Path compileOnly = root.resolve("direct-host-dependency.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(compileOnly.toFile())))) {
            add(jar, "business/DirectHostDependency.class",
                    plainObject("business/DirectHostDependency"));
        }
        Path output = root.resolve("direct-host-fallback-output.jar");
        ActivityTransformResult result = new ActivityJarTransformer().transform(
                plugin.toFile(), Collections.<File>emptyList(),
                Collections.singleton(compileOnly.toFile()), output.toFile(),
                "sample.direct-host-fallback");
        require(result.dependencies.isEmpty(),
                "Direct host dependency was reported as a plugin-private dependency");
        require(!readJar(output.toFile()).containsKey("business/DirectHostDependency.class"),
                "Direct host dependency leaked into the plugin output");
    }

    private static void verifyCompileOnlyStructuralClosure(Path root) throws Exception {
        Path plugin = root.resolve("structural-base-plugin.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(plugin.toFile())))) {
            add(jar, "sample/StructuralActivity.class", activity(
                    "sample/StructuralActivity", "business/StructuralBaseActivity", null));
        }
        Path compileOnly = root.resolve("structural-base.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(compileOnly.toFile())))) {
            add(jar, "business/StructuralBaseActivity.class",
                    markedBaseWithNest("business/StructuralBaseActivity",
                            "business/StructuralBaseActivity$State"));
            add(jar, "business/StructuralBaseActivity$State.class",
                    nestedObject("business/StructuralBaseActivity$State",
                            "business/StructuralBaseActivity"));
        }
        Path output = root.resolve("structural-base-output.jar");
        ActivityTransformResult result = new ActivityJarTransformer().transform(
                plugin.toFile(), Collections.<File>emptyList(),
                Collections.singleton(compileOnly.toFile()), output.toFile(),
                "sample.structural-base");
        require(result.dependencies.size() == 1
                        && result.dependencies.get(0).classCount == 2,
                "BaseActivity nest must remain one plugin-private transform unit");
        require(readJar(output.toFile()).containsKey(
                        "business/StructuralBaseActivity$State.class"),
                "BaseActivity structural nest member was not copied");
    }

    private static void verifyCompileOnlyAnonymousClassClosure(Path root) throws Exception {
        Path plugin = root.resolve("anonymous-base-plugin.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(plugin.toFile())))) {
            add(jar, "sample/AnonymousActivity.class", activity(
                    "sample/AnonymousActivity", "business/AnonymousBaseActivity", null));
        }
        Path compileOnly = root.resolve("anonymous-base.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(compileOnly.toFile())))) {
            add(jar, "business/AnonymousBaseActivity.class",
                    markedBaseWithAnonymousClass("business/AnonymousBaseActivity",
                            "business/AnonymousBaseActivity$1"));
            add(jar, "business/AnonymousBaseActivity$1.class",
                    anonymousObject("business/AnonymousBaseActivity$1",
                            "business/AnonymousBaseActivity"));
        }
        Path output = root.resolve("anonymous-base-output.jar");
        ActivityTransformResult result = new ActivityJarTransformer().transform(
                plugin.toFile(), Collections.<File>emptyList(),
                Collections.singleton(compileOnly.toFile()), output.toFile(),
                "sample.anonymous-base");
        require(result.dependencies.size() == 1
                        && result.dependencies.get(0).classCount == 2,
                "BaseActivity and its Java 8 anonymous class must remain one transform unit");
        require(readJar(output.toFile()).containsKey(
                        "business/AnonymousBaseActivity$1.class"),
                "BaseActivity Java 8 anonymous class was not copied");
    }

    private static void writeInput(Path path) throws Exception {
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(path.toFile())))) {
            add(jar, "sample/FirstActivity.class", activity(
                    "sample/FirstActivity", "android/app/Activity", "SINGLE_TOP",
                    "sample.detail.light.v1", "TRANSLUCENT"));
            add(jar, "sample/SecondActivity.class", activity("sample/SecondActivity", null));
            add(jar, "sample/RootBaseActivity.class", baseActivity(
                    "sample/RootBaseActivity", "android/app/Activity"));
            add(jar, "sample/MiddleBaseActivity.class", baseActivity(
                    "sample/MiddleBaseActivity", "sample/RootBaseActivity"));
            add(jar, "sample/DerivedActivity.class", activity(
                    "sample/DerivedActivity", "sample/MiddleBaseActivity", "SINGLE_TASK"));
            add(jar, "sample/SharedBaseActivity.class", activity(
                    "sample/SharedBaseActivity",
                    "dev/x2c/plugin/base/BasePluginActivity", "SINGLE_INSTANCE"));
            add(jar, "sample/Helper.class", helper());
            add(jar, "sample/MethodReferenceHelper.class", methodReferenceHelper(
                    "sample/MethodReferenceHelper", "getApplication",
                    "()Landroid/app/Application;"));
            add(jar, "sample/ProbeService.class", component(
                    "sample/ProbeService", "android/app/Service",
                    "Ldev/x2c/plugin/api/X2cPluginService;", null));
            add(jar, "sample/ProbeReceiver.class", component(
                    "sample/ProbeReceiver", "android/content/BroadcastReceiver",
                    "Ldev/x2c/plugin/api/X2cPluginReceiver;", null));
            add(jar, "sample/ProbeProvider.class", component(
                    "sample/ProbeProvider", "android/content/ContentProvider",
                    "Ldev/x2c/plugin/api/X2cPluginProvider;", "sample.provider"));
            add(jar, "sample/SharedProbeService.class", component(
                    "sample/SharedProbeService", "dev/x2c/plugin/base/BasePluginService",
                    "Ldev/x2c/plugin/api/X2cPluginService;", null));
            add(jar, "sample/SharedProbeReceiver.class", component(
                    "sample/SharedProbeReceiver", "dev/x2c/plugin/base/BasePluginReceiver",
                    "Ldev/x2c/plugin/api/X2cPluginReceiver;", null));
            add(jar, "sample/SharedProbeProvider.class", component(
                    "sample/SharedProbeProvider", "dev/x2c/plugin/base/BasePluginProvider",
                    "Ldev/x2c/plugin/api/X2cPluginProvider;", "sample.shared.provider"));
            add(jar, "sample/ProviderClient.class", providerClient());
        }
    }

    private static byte[] component(
            String name, String superName, String annotationName, String authority) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
                name, null, superName, null);
        AnnotationVisitor annotation = writer.visitAnnotation(annotationName, false);
        if (authority != null) annotation.visit("authority", authority);
        annotation.visitEnd();
        MethodVisitor constructor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] activity(String name, String launchMode) {
        return activity(name, "android/app/Activity", launchMode, "", "OPAQUE");
    }

    private static byte[] activity(String name, String superName, String launchMode) {
        return activity(name, superName, launchMode, "", "OPAQUE");
    }

    private static byte[] activity(
            String name, String superName, String launchMode, String themeKey) {
        return activity(name, superName, launchMode, themeKey, "OPAQUE");
    }

    private static byte[] activity(
            String name,
            String superName,
            String launchMode,
            String themeKey,
            String windowProfile) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
                name, null, superName, null);
        AnnotationVisitor annotation = writer.visitAnnotation(
                "Ldev/x2c/plugin/api/X2cPluginActivity;", false);
        if (launchMode != null) {
            annotation.visitEnum("launchMode", "Ldev/x2c/plugin/api/PluginLaunchMode;", launchMode);
        }
        if (themeKey != null && !themeKey.isEmpty()) {
            annotation.visit("themeKey", themeKey);
        }
        if (windowProfile != null && !"OPAQUE".equals(windowProfile)) {
            annotation.visitEnum(
                    "windowProfile",
                    "Ldev/x2c/plugin/api/PluginWindowProfile;",
                    windowProfile);
        }
        annotation.visitEnd();
        MethodVisitor constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL,
                superName, "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        MethodVisitor create = writer.visitMethod(
                Opcodes.ACC_PROTECTED, "onCreate", "(Landroid/os/Bundle;)V", null, null);
        create.visitCode();
        create.visitVarInsn(Opcodes.ALOAD, 0);
        create.visitVarInsn(Opcodes.ALOAD, 1);
        create.visitMethodInsn(Opcodes.INVOKESPECIAL,
                superName, "onCreate", "(Landroid/os/Bundle;)V", false);
        create.visitInsn(Opcodes.RETURN);
        create.visitMaxs(0, 0);
        create.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] baseActivity(String name, String superName) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                name, null, superName, null);
        MethodVisitor constructor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        MethodVisitor create = writer.visitMethod(
                Opcodes.ACC_PROTECTED, "onCreate", "(Landroid/os/Bundle;)V", null, null);
        create.visitCode();
        create.visitVarInsn(Opcodes.ALOAD, 0);
        create.visitVarInsn(Opcodes.ALOAD, 1);
        create.visitMethodInsn(
                Opcodes.INVOKESPECIAL, superName, "onCreate", "(Landroid/os/Bundle;)V", false);
        if ("android/app/Activity".equals(superName)) {
            create.visitVarInsn(Opcodes.ALOAD, 0);
            create.visitInsn(Opcodes.ICONST_0);
            create.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "android/app/Activity", "setFinishOnTouchOutside", "(Z)V", false);
        }
        create.visitInsn(Opcodes.RETURN);
        create.visitMaxs(0, 0);
        create.visitEnd();
        if ("android/app/Activity".equals(superName)) {
            MethodVisitor application = writer.visitMethod(
                    Opcodes.ACC_PROTECTED, "baseApplication",
                    "()Landroid/app/Application;", null, null);
            application.visitCode();
            application.visitVarInsn(Opcodes.ALOAD, 0);
            application.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "android/app/Activity", "getApplication",
                    "()Landroid/app/Application;", false);
            application.visitInsn(Opcodes.ARETURN);
            application.visitMaxs(0, 0);
            application.visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] markedBaseActivity(
            String name, String superName, String helperName, String includedName) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                name, null, superName, null);
        AnnotationVisitor marker = writer.visitAnnotation(
                "Ldev/x2c/plugin/api/X2cPluginBase;", false);
        if (includedName != null) {
            AnnotationVisitor include = marker.visitArray("include");
            include.visit(null, org.objectweb.asm.Type.getObjectType(includedName));
            include.visitEnd();
        }
        marker.visitEnd();
        if (helperName != null) {
            writer.visitField(Opcodes.ACC_PRIVATE, "helper", "L" + helperName + ";",
                    null, null).visitEnd();
        }
        MethodVisitor constructor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        if (helperName != null) {
            constructor.visitVarInsn(Opcodes.ALOAD, 0);
            constructor.visitTypeInsn(Opcodes.NEW, helperName);
            constructor.visitInsn(Opcodes.DUP);
            constructor.visitMethodInsn(
                    Opcodes.INVOKESPECIAL, helperName, "<init>", "()V", false);
            constructor.visitFieldInsn(
                    Opcodes.PUTFIELD, name, "helper", "L" + helperName + ";");
        }
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] plainObject(String name) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
                name, null, "java/lang/Object", null);
        MethodVisitor constructor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] activityWithHostDependency(String name, String hostDependency) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
                name, null, "android/app/Activity", null);
        writer.visitAnnotation("Ldev/x2c/plugin/api/X2cPluginActivity;", false).visitEnd();
        writer.visitField(Opcodes.ACC_PRIVATE, "hostDependency", "L" + hostDependency + ";",
                null, null).visitEnd();
        MethodVisitor constructor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, "android/app/Activity", "<init>", "()V", false);
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitTypeInsn(Opcodes.NEW, hostDependency);
        constructor.visitInsn(Opcodes.DUP);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, hostDependency, "<init>", "()V", false);
        constructor.visitFieldInsn(
                Opcodes.PUTFIELD, name, "hostDependency", "L" + hostDependency + ";");
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] markedBaseWithNest(String name, String member) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V11, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                name, null, "android/app/Activity", null);
        writer.visitNestMember(member);
        writer.visitInnerClass(member, name, "State", Opcodes.ACC_STATIC);
        writer.visitAnnotation("Ldev/x2c/plugin/api/X2cPluginBase;", false).visitEnd();
        MethodVisitor constructor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, "android/app/Activity", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] nestedObject(String name, String host) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V11, Opcodes.ACC_FINAL,
                name, null, "java/lang/Object", null);
        writer.visitNestHost(host);
        writer.visitInnerClass(name, host, "State", Opcodes.ACC_STATIC);
        MethodVisitor constructor = writer.visitMethod(
                Opcodes.ACC_PRIVATE, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] markedBaseWithAnonymousClass(String name, String anonymousName) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                name, null, "android/app/Activity", null);
        writer.visitInnerClass(anonymousName, null, null, 0);
        writer.visitAnnotation("Ldev/x2c/plugin/api/X2cPluginBase;", false).visitEnd();
        MethodVisitor constructor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, "android/app/Activity", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        writer.visitMethod(0, "packagePrivateHook", "()V", null, null).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] anonymousObject(String name, String owner) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                name, null, "java/lang/Object", new String[] {"java/lang/Runnable"});
        writer.visitOuterClass(owner, null, null);
        writer.visitInnerClass(name, null, null, 0);
        writer.visitField(Opcodes.ACC_FINAL | Opcodes.ACC_SYNTHETIC,
                "this$0", "L" + owner + ";", null, null).visitEnd();
        MethodVisitor constructor = writer.visitMethod(
                0, "<init>", "(L" + owner + ";)V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitVarInsn(Opcodes.ALOAD, 1);
        constructor.visitFieldInsn(
                Opcodes.PUTFIELD, name, "this$0", "L" + owner + ";");
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        MethodVisitor run = writer.visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null);
        run.visitCode();
        run.visitVarInsn(Opcodes.ALOAD, 0);
        run.visitFieldInsn(Opcodes.GETFIELD, name, "this$0", "L" + owner + ";");
        run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, "packagePrivateHook", "()V", false);
        run.visitInsn(Opcodes.RETURN);
        run.visitMaxs(0, 0);
        run.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] helper() {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "sample/Helper", null,
                "java/lang/Object", null);
        MethodVisitor application = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "application",
                "(Lsample/FirstActivity;)Landroid/app/Application;",
                null,
                null);
        application.visitCode();
        application.visitVarInsn(Opcodes.ALOAD, 0);
        application.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "sample/FirstActivity", "getApplication", "()Landroid/app/Application;", false);
        application.visitInsn(Opcodes.ARETURN);
        application.visitMaxs(0, 0);
        application.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] providerClient() {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "sample/ProviderClient", null,
                "java/lang/Object", null);
        MethodVisitor query = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "query",
                "(Landroid/content/ContentResolver;Landroid/net/Uri;)Landroid/database/Cursor;",
                null,
                null);
        query.visitCode();
        query.visitVarInsn(Opcodes.ALOAD, 0);
        query.visitVarInsn(Opcodes.ALOAD, 1);
        query.visitInsn(Opcodes.ACONST_NULL);
        query.visitInsn(Opcodes.ACONST_NULL);
        query.visitInsn(Opcodes.ACONST_NULL);
        query.visitInsn(Opcodes.ACONST_NULL);
        query.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "android/content/ContentResolver", "query",
                "(Landroid/net/Uri;[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;Ljava/lang/String;)Landroid/database/Cursor;",
                false);
        query.visitInsn(Opcodes.ARETURN);
        query.visitMaxs(0, 0);
        query.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void verifyActivity(
            byte[] bytes,
            String expectedMode,
            String expectedThemeKey,
            String expectedWindowProfile) {
        require(bytes != null, "Missing transformed Activity");
        final boolean[] rewrittenSuperCall = {false};
        final String[] launchMode = {"STANDARD"};
        final String[] themeKey = {""};
        final String[] windowProfile = {"OPAQUE"};
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public void visit(
                    int version, int access, String name, String signature,
                    String superName, String[] interfaces) {
                require("dev/x2c/plugin/runtime/PluginActivity".equals(superName),
                        "Activity superclass was not rewritten");
            }

            @Override public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                if (!"Ldev/x2c/plugin/api/X2cPluginActivity;".equals(descriptor)) return null;
                return new AnnotationVisitor(Opcodes.ASM9) {
                    @Override public void visit(String name, Object value) {
                        if ("themeKey".equals(name)) themeKey[0] = String.valueOf(value);
                    }

                    @Override public void visitEnum(String name, String descriptor, String value) {
                        if ("launchMode".equals(name)) launchMode[0] = value;
                        if ("windowProfile".equals(name)) windowProfile[0] = value;
                    }
                };
            }

            @Override public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitMethodInsn(
                            int opcode, String owner, String methodName,
                            String methodDescriptor, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESPECIAL
                                && "dev/x2c/plugin/runtime/PluginActivity".equals(owner)) {
                            rewrittenSuperCall[0] = true;
                        }
                    }
                };
            }
        }, 0);
        require(rewrittenSuperCall[0], "Activity super calls were not rewritten");
        require(expectedMode.equals(launchMode[0]), "Activity launchMode annotation changed");
        require(expectedThemeKey.equals(themeKey[0]), "Activity themeKey annotation changed");
        require(expectedWindowProfile.equals(windowProfile[0]),
                "Activity windowProfile annotation changed");
    }

    private static void verifyActivityHierarchy(Map<String, byte[]> classes) {
        verifySuperclass(classes.get("sample/DerivedActivity.class"),
                "sample/MiddleBaseActivity", "Derived Activity must retain its direct base class");
        verifySuperclass(classes.get("sample/MiddleBaseActivity.class"),
                "sample/RootBaseActivity", "Middle base class must remain in the hierarchy");
        verifySuperclass(classes.get("sample/RootBaseActivity.class"),
                "dev/x2c/plugin/runtime/PluginActivity",
                "Only the framework boundary base must be rewritten");

        final boolean[] rootSuperRewritten = {false};
        final boolean[] baseFinalApiRewritten = {false};
        final boolean[] finishOnTouchOutsideUsesVirtualDispatch = {false};
        new ClassReader(classes.get("sample/RootBaseActivity.class")).accept(
                new ClassVisitor(Opcodes.ASM9) {
                    @Override public MethodVisitor visitMethod(
                            int access, String name, String descriptor, String signature,
                            String[] exceptions) {
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override public void visitMethodInsn(
                                    int opcode, String owner, String methodName,
                                    String methodDescriptor, boolean isInterface) {
                                if (opcode == Opcodes.INVOKESPECIAL
                                        && "dev/x2c/plugin/runtime/PluginActivity".equals(owner)) {
                                    rootSuperRewritten[0] = true;
                                }
                                if (opcode == Opcodes.INVOKESTATIC
                                        && "dev/x2c/plugin/runtime/ActivityApiBridge".equals(owner)
                                        && "getApplication".equals(methodName)
                                        && "(Landroid/app/Activity;)Landroid/app/Application;"
                                                .equals(methodDescriptor)) {
                                    baseFinalApiRewritten[0] = true;
                                }
                                if (opcode == Opcodes.INVOKEVIRTUAL
                                        && "android/app/Activity".equals(owner)
                                        && "setFinishOnTouchOutside".equals(methodName)) {
                                    finishOnTouchOutsideUsesVirtualDispatch[0] = true;
                                }
                            }
                        };
                    }
                }, 0);
        require(rootSuperRewritten[0], "Root BaseActivity super calls were not rewritten");
        require(baseFinalApiRewritten[0], "BaseActivity final API call was not bridged");
        require(finishOnTouchOutsideUsesVirtualDispatch[0],
                "Non-final Activity API must retain virtual dispatch to PluginActivity override");
    }

    private static void verifySharedBaseHierarchy(Map<String, byte[]> classes) {
        verifySuperclass(classes.get("sample/SharedBaseActivity.class"),
                "dev/x2c/plugin/base/BasePluginActivity",
                "Host-owned plugin base must retain its ClassLoader boundary");
    }

    private static void verifySuperclass(byte[] bytes, String expected, String message) {
        require(bytes != null, "Missing class for superclass verification");
        final String[] actual = {null};
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public void visit(
                    int version, int access, String name, String signature,
                    String superName, String[] interfaces) {
                actual[0] = superName;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        require(expected.equals(actual[0]), message + ": " + actual[0]);
    }

    private static void verifyHelperCallSite(byte[] bytes) {
        require(bytes != null, "Missing transformed helper");
        final boolean[] rewritten = {false};
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitMethodInsn(
                            int opcode, String owner, String methodName,
                            String methodDescriptor, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC
                                && "dev/x2c/plugin/runtime/ActivityApiBridge".equals(owner)
                                && "getApplication".equals(methodName)
                                && "(Landroid/app/Activity;)Landroid/app/Application;"
                                        .equals(methodDescriptor)) {
                            rewritten[0] = true;
                        }
                    }
                };
            }
        }, 0);
        require(rewritten[0], "Final Activity API call in helper class was not rewritten");
    }

    private static final Handle LAMBDA_METAFACTORY = new Handle(
            Opcodes.H_INVOKESTATIC,
            "java/lang/invoke/LambdaMetafactory",
            "metafactory",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;"
                    + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;"
                    + "Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
                    + "Ljava/lang/invoke/CallSite;",
            false);

    /**
     * {@code activity::<method>} as a bound Supplier (what javac/kotlinc emit for method
     * references) plus an ldc constant MethodHandle to {@code ContentResolver#getType}.
     */
    private static byte[] methodReferenceHelper(
            String className, String activityMethod, String activityDescriptor) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, className, null,
                "java/lang/Object", null);
        MethodVisitor supplier = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "supplier",
                "(Lsample/FirstActivity;)Ljava/util/function/Supplier;",
                null,
                null);
        supplier.visitCode();
        supplier.visitVarInsn(Opcodes.ALOAD, 0);
        supplier.visitInvokeDynamicInsn(
                "get",
                "(Lsample/FirstActivity;)Ljava/util/function/Supplier;",
                LAMBDA_METAFACTORY,
                Type.getType("()Ljava/lang/Object;"),
                new Handle(Opcodes.H_INVOKEVIRTUAL, "sample/FirstActivity",
                        activityMethod, activityDescriptor, false),
                Type.getType(activityDescriptor.replace(")V", ")Ljava/lang/Object;")));
        supplier.visitInsn(Opcodes.ARETURN);
        supplier.visitMaxs(0, 0);
        supplier.visitEnd();
        MethodVisitor handle = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "typeHandle",
                "()Ljava/lang/invoke/MethodHandle;",
                null,
                null);
        handle.visitCode();
        handle.visitLdcInsn(new Handle(Opcodes.H_INVOKEVIRTUAL,
                "android/content/ContentResolver", "getType",
                "(Landroid/net/Uri;)Ljava/lang/String;", false));
        handle.visitInsn(Opcodes.ARETURN);
        handle.visitMaxs(0, 0);
        handle.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void verifyMethodReferences(byte[] bytes) {
        require(bytes != null, "Missing transformed method reference helper");
        final boolean[] activityBridge = {false};
        final boolean[] resolverHelper = {false};
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitInvokeDynamicInsn(
                            String indyName, String indyDescriptor, Handle bootstrap,
                            Object... arguments) {
                        Handle implementation = (Handle) arguments[1];
                        activityBridge[0] = implementation.getTag() == Opcodes.H_INVOKESTATIC
                                && "dev/x2c/plugin/runtime/ActivityApiBridge"
                                        .equals(implementation.getOwner())
                                && "getApplication".equals(implementation.getName())
                                && "(Landroid/app/Activity;)Landroid/app/Application;"
                                        .equals(implementation.getDesc());
                    }

                    @Override public void visitLdcInsn(Object value) {
                        if (!(value instanceof Handle)) return;
                        Handle handle = (Handle) value;
                        resolverHelper[0] = handle.getTag() == Opcodes.H_INVOKESTATIC
                                && "dev/x2c/plugin/runtime/PluginContentResolver"
                                        .equals(handle.getOwner())
                                && "getType".equals(handle.getName())
                                && ("(Landroid/content/ContentResolver;Landroid/net/Uri;)"
                                        + "Ljava/lang/String;").equals(handle.getDesc());
                    }
                };
            }
        }, 0);
        require(activityBridge[0], "Activity method reference was not bridged");
        require(resolverHelper[0], "ContentResolver method handle was not virtualized");
    }

    private static void verifyContentResolverCallSite(byte[] bytes) {
        require(bytes != null, "Missing transformed ContentResolver client");
        final boolean[] rewritten = {false};
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitMethodInsn(
                            int opcode, String owner, String methodName,
                            String methodDescriptor, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC
                                && "dev/x2c/plugin/runtime/PluginContentResolver".equals(owner)
                                && "query".equals(methodName)) {
                            rewritten[0] = true;
                        }
                    }
                };
            }
        }, 0);
        require(rewritten[0], "ContentResolver URI call was not virtualized");
    }

    private static void verifyRegistry(byte[] bytes) {
        require(bytes != null, "Generated registry is missing");
        final boolean[] contract = {false};
        final int[] emittedRuntimeAbi = {-1};
        final Set<String> methods = new HashSet<String>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public void visit(
                    int version, int access, String name, String signature,
                    String superName, String[] interfaces) {
                contract[0] = Arrays.asList(interfaces).contains(
                        "dev/x2c/plugin/api/PluginComponentRegistry");
            }

            @Override public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                methods.add(name);
                if (!"runtimeAbiVersion".equals(name) || !"()I".equals(descriptor)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitLdcInsn(Object value) {
                        if (value instanceof Integer) {
                            emittedRuntimeAbi[0] = ((Integer) value).intValue();
                        }
                    }
                };
            }
        }, 0);
        Set<String> required = new HashSet<String>(Arrays.asList(
                "runtimeAbiVersion", "pluginId", "contains", "info", "activities", "create",
                "containsService", "createService",
                "containsReceiver", "createReceiver",
                "containsProvider", "providerInfo", "providers", "createProvider"));
        require(contract[0] && methods.containsAll(required),
                "Generated registry contract is incomplete: " + methods);
        require(emittedRuntimeAbi[0] == ActivityJarTransformer.CURRENT_RUNTIME_ABI,
                "Generated registry runtime ABI does not match the compiler ABI");
    }

    /** One call or override inside a synthesized plugin Activity. */
    private interface ActivityBody {
        void write(ClassWriter writer, String name);
    }

    private static void verifyActivityApiPolicy(Path root) throws Exception {
        // Supported surface: forwarded callback override, redirected API (direct call and method
        // reference) and a framework-typed helper receiving a runtime guard.
        Path supported = root.resolve("policy-supported.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(supported.toFile())))) {
            add(jar, "sample/PolicyActivity.class", policyActivity("sample/PolicyActivity",
                    (writer, name) -> {
                        MethodVisitor keyDown = writer.visitMethod(Opcodes.ACC_PUBLIC,
                                "onKeyDown", "(ILandroid/view/KeyEvent;)Z", null, null);
                        keyDown.visitCode();
                        keyDown.visitVarInsn(Opcodes.ALOAD, 0);
                        keyDown.visitVarInsn(Opcodes.ILOAD, 1);
                        keyDown.visitVarInsn(Opcodes.ALOAD, 2);
                        keyDown.visitMethodInsn(Opcodes.INVOKESPECIAL, "android/app/Activity",
                                "onKeyDown", "(ILandroid/view/KeyEvent;)Z", false);
                        keyDown.visitInsn(Opcodes.IRETURN);
                        keyDown.visitMaxs(0, 0);
                        keyDown.visitEnd();
                        callingMethod(writer, "multiWindow", "()Z", Opcodes.INVOKEVIRTUAL, name,
                                "isInMultiWindowMode", "()Z");
                        MethodVisitor reference = writer.visitMethod(Opcodes.ACC_PUBLIC,
                                "multiWindowSupplier", "()Ljava/util/function/Supplier;",
                                null, null);
                        reference.visitCode();
                        reference.visitVarInsn(Opcodes.ALOAD, 0);
                        reference.visitInvokeDynamicInsn("get",
                                "(L" + name + ";)Ljava/util/function/Supplier;",
                                LAMBDA_METAFACTORY,
                                Type.getType("()Ljava/lang/Object;"),
                                new Handle(Opcodes.H_INVOKEVIRTUAL, name,
                                        "getReferrer", "()Landroid/net/Uri;", false),
                                Type.getType("()Ljava/lang/Object;"));
                        reference.visitInsn(Opcodes.ARETURN);
                        reference.visitMaxs(0, 0);
                        reference.visitEnd();
                    }));
            add(jar, "sample/PolicyHelper.class", activityHelper("sample/PolicyHelper"));
        }
        Path supportedOutput = root.resolve("policy-supported-output.jar");
        new ActivityJarTransformer().transform(
                supported.toFile(), supportedOutput.toFile(), "sample.plugin");
        Map<String, byte[]> classes = readJar(supportedOutput.toFile());
        Map<String, java.util.List<String>> activity =
                calls(classes.get("sample/PolicyActivity.class"));
        require(activity.get("onKeyDown").contains(
                        "INVOKESPECIAL dev/x2c/plugin/runtime/PluginActivity.onKeyDown"
                                + "(ILandroid/view/KeyEvent;)Z"),
                "Forwarded callback super call must reach PluginActivity: " + activity);
        require(activity.get("multiWindow").contains("INVOKESTATIC sample/PolicyActivity."
                        + "x2c$activity$redirect$0(Landroid/app/Activity;)Z"),
                "Redirected Activity API must call the synthetic helper: " + activity);
        require(activity.get("multiWindowSupplier").contains(
                        "HANDLE " + Opcodes.H_INVOKESTATIC + " sample/PolicyActivity."
                                + "x2c$activity$redirect$1(Landroid/app/Activity;)"
                                + "Landroid/net/Uri;"),
                "Redirected method reference must target the synthetic helper: " + activity);
        require(activity.get("x2c$activity$redirect$0").equals(Arrays.asList(
                        "INVOKESTATIC dev/x2c/plugin/runtime/ActivityApiBridge.redirectTarget"
                                + "(Landroid/app/Activity;)Landroid/app/Activity;",
                        "INVOKEVIRTUAL android/app/Activity.isInMultiWindowMode()Z")),
                "Redirect helper must run the API on the container: " + activity);
        Map<String, java.util.List<String>> helper =
                calls(classes.get("sample/PolicyHelper.class"));
        require(helper.get("caller").contains("INVOKESTATIC sample/PolicyHelper."
                        + "x2c$activity$guard$0(Landroid/app/Activity;)"
                        + "Landroid/content/ComponentName;"),
                "Framework-typed unsupported API needs a runtime guard: " + helper);
        require(helper.get("x2c$activity$guard$0").contains(
                        "INVOKESTATIC dev/x2c/plugin/runtime/ActivityApiBridge."
                                + "requireFrameworkActivity(Landroid/app/Activity;"
                                + "Ljava/lang/String;)Landroid/app/Activity;"),
                "Guard helper must reject plugin receivers: " + helper);
        require(helper.get("title").contains(
                        "INVOKEVIRTUAL android/app/Activity.getWindow()Landroid/view/Window;"),
                "APIs implemented by PluginActivity keep virtual dispatch: " + helper);
        require(helper.get("multiWindow").contains("INVOKESTATIC sample/PolicyHelper."
                        + "x2c$activity$redirect$1(Landroid/app/Activity;)Z"),
                "Redirect applies to framework-typed receivers too: " + helper);

        expectPolicyFailure(root, "policy-unsupported-call", (writer, name) ->
                callingMethod(writer, "scene", "()Landroid/transition/Scene;",
                        Opcodes.INVOKEVIRTUAL, name, "getContentScene",
                        "()Landroid/transition/Scene;"),
                "Unsupported Activity API on a plugin Activity: "
                        + "getContentScene()Landroid/transition/Scene;");
        expectPolicyFailure(root, "policy-denied-call", (writer, name) ->
                callingMethod(writer, "caller", "()Landroid/content/ComponentName;",
                        Opcodes.INVOKEVIRTUAL, name, "getCallingActivity",
                        "()Landroid/content/ComponentName;"),
                "pass caller identity in Intent extras");
        expectPolicyFailure(root, "policy-super-call", (writer, name) ->
                callingMethod(writer, "fragments", "()Landroid/app/FragmentManager;",
                        Opcodes.INVOKESPECIAL, "android/app/Activity", "getFragmentManager",
                        "()Landroid/app/FragmentManager;"),
                "Framework Fragments are not supported");
        expectPolicyFailure(root, "policy-unforwarded-override", (writer, name) ->
                returningOverride(writer, "onKeyMultiple", "(IILandroid/view/KeyEvent;)Z"),
                "overrides onKeyMultiple(IILandroid/view/KeyEvent;)Z, which the host container "
                        + "never forwards");
        expectPolicyFailure(root, "policy-redirect-override", (writer, name) ->
                returningOverride(writer, "isInMultiWindowMode", "()Z"),
                "overrides isInMultiWindowMode()Z");

        // A newer compileSdk adds Activity methods; the platform JAR makes them checked.
        Path futurePlatform = root.resolve("future-android.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(futurePlatform.toFile())))) {
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "android/app/Activity", null,
                    "java/lang/Object", null);
            writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                    "futureActivityApi", "()V", null, null).visitEnd();
            writer.visitEnd();
            add(jar, "android/app/Activity.class", writer.toByteArray());
        }
        Path future = root.resolve("policy-future.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(future.toFile())))) {
            add(jar, "sample/FutureActivity.class", policyActivity("sample/FutureActivity",
                    (writer, name) -> callingMethod(writer, "future", "()V",
                            Opcodes.INVOKEVIRTUAL, name, "futureActivityApi", "()V")));
        }
        new ActivityJarTransformer().transform(
                future.toFile(), root.resolve("policy-future-unchecked.jar").toFile(),
                "sample.plugin");
        try {
            new ActivityJarTransformer().transform(
                    future.toFile(), Collections.<File>emptyList(), Collections.<File>emptyList(),
                    Collections.singleton(futurePlatform.toFile()),
                    root.resolve("policy-future-output.jar").toFile(), "sample.plugin");
            throw new AssertionError("New compileSdk Activity API must be checked");
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains("futureActivityApi()V"),
                    "Unexpected platform policy failure: " + expected.getMessage());
        }
    }

    private static void expectPolicyFailure(
            Path root, String label, ActivityBody body, String message) throws Exception {
        Path input = root.resolve(label + ".jar");
        String name = "sample/" + label.replace("-", "_");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(input.toFile())))) {
            add(jar, name + ".class", policyActivity(name, body));
        }
        expectFailure(input, root.resolve(label + "-output.jar"), message);
    }

    private static byte[] policyActivity(String name, ActivityBody body) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
                name, null, "android/app/Activity", null);
        writer.visitAnnotation("Ldev/x2c/plugin/api/X2cPluginActivity;", false).visitEnd();
        MethodVisitor constructor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, "android/app/Activity", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        body.write(writer, name);
        writer.visitEnd();
        return writer.toByteArray();
    }

    /** {@code R method() { return this.<api>(); }} through the given owner and opcode. */
    private static void callingMethod(
            ClassWriter writer, String method, String descriptor, int opcode,
            String owner, String api, String apiDescriptor) {
        MethodVisitor visitor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, method, descriptor, null, null);
        visitor.visitCode();
        visitor.visitVarInsn(Opcodes.ALOAD, 0);
        visitor.visitMethodInsn(opcode, owner, api, apiDescriptor, false);
        Type returnType = Type.getReturnType(descriptor);
        visitor.visitInsn(returnType.getOpcode(Opcodes.IRETURN));
        visitor.visitMaxs(0, 0);
        visitor.visitEnd();
    }

    private static void returningOverride(ClassWriter writer, String method, String descriptor) {
        MethodVisitor visitor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, method, descriptor, null, null);
        visitor.visitCode();
        visitor.visitInsn(Opcodes.ICONST_0);
        visitor.visitInsn(Opcodes.IRETURN);
        visitor.visitMaxs(0, 0);
        visitor.visitEnd();
    }

    private static byte[] activityHelper(String name) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        String[][] methods = {
                {"caller", "getCallingActivity", "()Landroid/content/ComponentName;"},
                {"title", "getWindow", "()Landroid/view/Window;"},
                {"multiWindow", "isInMultiWindowMode", "()Z"},
        };
        for (String[] method : methods) {
            String returnDescriptor = method[2].substring(method[2].indexOf(')') + 1);
            MethodVisitor visitor = writer.visitMethod(
                    Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, method[0],
                    "(Landroid/app/Activity;)" + returnDescriptor, null, null);
            visitor.visitCode();
            visitor.visitVarInsn(Opcodes.ALOAD, 0);
            visitor.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "android/app/Activity", method[1], method[2], false);
            visitor.visitInsn(Type.getType(returnDescriptor).getOpcode(Opcodes.IRETURN));
            visitor.visitMaxs(0, 0);
            visitor.visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static final String[] INVOKE_NAMES = {
            "INVOKEVIRTUAL", "INVOKESPECIAL", "INVOKESTATIC", "INVOKEINTERFACE"};

    /** Method name -> invoke instructions and invokedynamic implementation handles. */
    private static Map<String, java.util.List<String>> calls(byte[] bytes) {
        require(bytes != null, "Missing transformed class");
        final Map<String, java.util.List<String>> result =
                new HashMap<String, java.util.List<String>>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                final java.util.List<String> instructions = new java.util.ArrayList<String>();
                result.put(name, instructions);
                if (name.startsWith("x2c$activity$")) {
                    int expected = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC
                            | Opcodes.ACC_SYNTHETIC;
                    require(access == expected, "Synthetic helper has wrong access: " + name);
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitMethodInsn(
                            int opcode, String owner, String method, String desc,
                            boolean isInterface) {
                        instructions.add(INVOKE_NAMES[opcode - Opcodes.INVOKEVIRTUAL]
                                + " " + owner + "." + method + desc);
                    }

                    @Override public void visitInvokeDynamicInsn(
                            String method, String desc, Handle bootstrap, Object... arguments) {
                        for (Object argument : arguments) {
                            if (argument instanceof Handle) {
                                Handle handle = (Handle) argument;
                                instructions.add("HANDLE " + handle.getTag() + " "
                                        + handle.getOwner() + "." + handle.getName()
                                        + handle.getDesc());
                            }
                        }
                    }
                };
            }
        }, 0);
        return result;
    }

    private static void verifyFailClosed(Path root) throws Exception {
        Path missingAnnotation = root.resolve("missing-annotation.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(missingAnnotation.toFile())))) {
            add(jar, "sample/MissingAnnotation.class", plainActivity("sample/MissingAnnotation"));
        }
        expectFailure(missingAnnotation, root.resolve("missing-output.jar"),
                "No @X2cPlugin* Android components found");

        Path tooMany = root.resolve("too-many.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(tooMany.toFile())))) {
            for (int index = 0; index < 9; index++) {
                String name = "sample/Overflow" + index;
                add(jar, name + ".class", activity(name, "SINGLE_INSTANCE"));
            }
        }
        expectFailure(tooMany, root.resolve("overflow-output.jar"), "more than 8");

        Path invalidThemeKey = root.resolve("invalid-theme-key.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(invalidThemeKey.toFile())))) {
            add(jar, "sample/BadThemeActivity.class", activity(
                    "sample/BadThemeActivity", "android/app/Activity", null, "bad theme/key"));
        }
        expectFailure(
                invalidThemeKey,
                root.resolve("invalid-theme-key-output.jar"),
                "themeKey must contain 1-128");

        Path unsupportedFinalApi = root.resolve("unsupported-final-api.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(unsupportedFinalApi.toFile())))) {
            add(jar, "sample/FirstActivity.class", activity("sample/FirstActivity", null));
            add(jar, "sample/UnsupportedHelper.class", unsupportedFinalApiHelper());
        }
        expectFailure(unsupportedFinalApi, root.resolve("unsupported-final-api-output.jar"),
                "Unsupported final Activity API in plugin bytecode: showDialog(I)V");

        Path unsupportedReference = root.resolve("unsupported-method-reference.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(unsupportedReference.toFile())))) {
            add(jar, "sample/FirstActivity.class", activity("sample/FirstActivity", null));
            add(jar, "sample/UnsupportedReference.class", methodReferenceHelper(
                    "sample/UnsupportedReference", "removeDialog", "(I)V"));
        }
        expectFailure(unsupportedReference,
                root.resolve("unsupported-method-reference-output.jar"),
                "Unsupported final Activity API in plugin bytecode: removeDialog(I)V");

        Path receiverAwareFinalApi = root.resolve("receiver-aware-final-api.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(receiverAwareFinalApi.toFile())))) {
            add(jar, "sample/FirstActivity.class", activity("sample/FirstActivity", null));
            add(jar, "sample/AmbiguousHelper.class", ambiguousFinalApiHelper());
        }
        Path receiverAwareOutput = root.resolve("receiver-aware-final-api-output.jar");
        new ActivityJarTransformer().transform(
                receiverAwareFinalApi.toFile(), receiverAwareOutput.toFile(), "sample.receiver");
        verifyHelperCallSite(readJar(receiverAwareOutput.toFile()).get(
                "sample/AmbiguousHelper.class"));

        Path externalBase = root.resolve("external-base.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(externalBase.toFile())))) {
            add(jar, "sample/ExternalDerivedActivity.class", activity(
                    "sample/ExternalDerivedActivity", "external/HostBaseActivity", null));
        }
        expectFailure(externalBase, root.resolve("external-base-output.jar"),
                "base class must be packaged in the plugin payload closure");

        Path copiedHostBase = root.resolve("copied-host-base.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(copiedHostBase.toFile())))) {
            add(jar, "sample/SharedBaseActivity.class", activity(
                    "sample/SharedBaseActivity",
                    "dev/x2c/plugin/base/BasePluginActivity", null));
            add(jar, "dev/x2c/plugin/base/BasePluginActivity.class", baseActivity(
                    "dev/x2c/plugin/base/BasePluginActivity",
                    "dev/x2c/plugin/runtime/PluginActivity"));
        }
        expectFailure(copiedHostBase, root.resolve("copied-host-base-output.jar"),
                "Host-owned X2C API/runtime/base class must not be packaged");

        Path missingSharedAnnotation = root.resolve("missing-shared-annotation.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(
                        missingSharedAnnotation.toFile())))) {
            add(jar, "sample/FirstActivity.class", activity("sample/FirstActivity", null));
            add(jar, "sample/UnregisteredService.class", plainComponent(
                    "sample/UnregisteredService", "dev/x2c/plugin/base/BasePluginService"));
        }
        expectFailure(missingSharedAnnotation,
                root.resolve("missing-shared-annotation-output.jar"),
                "Every concrete Service in a plugin JAR must use @X2cPluginService");

        Path tooManyServices = root.resolve("too-many-services.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(tooManyServices.toFile())))) {
            for (int index = 0; index < 9; index++) {
                String name = "sample/OverflowService" + index;
                add(jar, name + ".class", component(
                        name, "android/app/Service",
                        "Ldev/x2c/plugin/api/X2cPluginService;", null));
            }
        }
        expectFailure(tooManyServices, root.resolve("service-overflow-output.jar"),
                "more than 8 Services");

        Path providerClient = root.resolve("provider-client.jar");
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(providerClient.toFile())))) {
            add(jar, "sample/FirstActivity.class", activity("sample/FirstActivity", null));
            add(jar, "sample/UnsupportedProviderClient.class", unsupportedProviderClient());
        }
        expectFailure(providerClient, root.resolve("provider-client-output.jar"),
                "ContentProviderClient acquisition is not supported");
    }

    private static byte[] unsupportedProviderClient() {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "sample/UnsupportedProviderClient", null,
                "java/lang/Object", null);
        MethodVisitor acquire = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "acquire",
                "(Landroid/content/ContentResolver;Landroid/net/Uri;)Landroid/content/ContentProviderClient;",
                null,
                null);
        acquire.visitCode();
        acquire.visitVarInsn(Opcodes.ALOAD, 0);
        acquire.visitVarInsn(Opcodes.ALOAD, 1);
        acquire.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "android/content/ContentResolver", "acquireContentProviderClient",
                "(Landroid/net/Uri;)Landroid/content/ContentProviderClient;", false);
        acquire.visitInsn(Opcodes.ARETURN);
        acquire.visitMaxs(0, 0);
        acquire.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] unsupportedFinalApiHelper() {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "sample/UnsupportedHelper", null,
                "java/lang/Object", null);
        MethodVisitor show = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "show",
                "(Lsample/FirstActivity;)V",
                null,
                null);
        show.visitCode();
        show.visitVarInsn(Opcodes.ALOAD, 0);
        show.visitInsn(Opcodes.ICONST_1);
        show.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "sample/FirstActivity", "showDialog", "(I)V", false);
        show.visitInsn(Opcodes.RETURN);
        show.visitMaxs(0, 0);
        show.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] ambiguousFinalApiHelper() {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "sample/AmbiguousHelper", null,
                "java/lang/Object", null);
        MethodVisitor application = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "application",
                "(Landroid/app/Activity;)Landroid/app/Application;",
                null,
                null);
        application.visitCode();
        application.visitVarInsn(Opcodes.ALOAD, 0);
        application.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "android/app/Activity", "getApplication", "()Landroid/app/Application;", false);
        application.visitInsn(Opcodes.ARETURN);
        application.visitMaxs(0, 0);
        application.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] plainActivity(String name) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
                name, null, "android/app/Activity", null);
        MethodVisitor constructor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, "android/app/Activity", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] plainComponent(String name, String superName) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
                name, null, superName, null);
        MethodVisitor constructor = writer.visitMethod(
                Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(
                Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void expectFailure(Path input, Path output, String message) throws Exception {
        try {
            new ActivityJarTransformer().transform(input.toFile(), output.toFile(), "sample.plugin");
            throw new AssertionError("Expected transform failure containing: " + message);
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains(message),
                    "Unexpected transform failure: " + expected.getMessage());
        }
    }

    private static void expectDependencyFailure(
            Path input, Path dependency, Path output, String message) throws Exception {
        try {
            new ActivityJarTransformer().transform(
                    input.toFile(), Collections.singleton(dependency.toFile()),
                    output.toFile(), "sample.plugin");
            throw new AssertionError("Expected dependency closure failure containing: " + message);
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains(message),
                    "Unexpected dependency closure failure: " + expected.getMessage());
        }
    }

    private static void expectCompileOnlyFailure(
            Path input, Path compileOnly, Path output, String message) throws Exception {
        try {
            new ActivityJarTransformer().transform(
                    input.toFile(), Collections.<File>emptyList(),
                    Collections.singleton(compileOnly.toFile()),
                    output.toFile(), "sample.plugin");
            throw new AssertionError(
                    "Expected compileOnly closure failure containing: " + message);
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains(message),
                    "Unexpected compileOnly closure failure: " + expected.getMessage());
        }
    }

    private static void add(JarOutputStream jar, String name, byte[] bytes) throws Exception {
        JarEntry entry = new JarEntry(name);
        entry.setTime(0L);
        jar.putNextEntry(entry);
        jar.write(bytes);
        jar.closeEntry();
    }

    private static Map<String, byte[]> readJar(File file) throws Exception {
        Map<String, byte[]> classes = new HashMap<String, byte[]>();
        try (JarFile jar = new JarFile(file)) {
            java.util.Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (!entry.isDirectory()) {
                    try (java.io.InputStream input = jar.getInputStream(entry)) {
                        classes.put(entry.getName(), read(input));
                    }
                }
            }
        }
        return classes;
    }

    private static byte[] read(java.io.InputStream input) throws Exception {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = input.read(buffer)) >= 0) output.write(buffer, 0, count);
        return output.toByteArray();
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
