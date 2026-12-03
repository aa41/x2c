package dev.x2c.compiler;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

public final class DesugaringBoundaryVerifierSelfTest {
    private static final Handle METAFACTORY = new Handle(Opcodes.H_INVOKESTATIC,
            "java/lang/invoke/LambdaMetafactory", "metafactory",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;"
                    + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;"
                    + "Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
                    + "Ljava/lang/invoke/CallSite;", false);

    private static Path root;
    private static File host;
    private static File platform;

    @BeforeClass public static void createHostAndPlatform() throws Exception {
        root = Files.createTempDirectory("x2c-desugar-");
        Map<String, byte[]> hostClasses = new LinkedHashMap<String, byte[]>();
        // host.Callback { void run(); default void onError() {} static Callback none() }
        hostClasses.put("host/Callback", hostInterface("host/Callback", null, true, true));
        // host.Child extends Callback, no own defaults
        hostClasses.put("host/Child", hostInterface("host/Child", "host/Callback", false, false));
        // host.Plain { void run(); } has no defaults
        hostClasses.put("host/Plain", hostInterface("host/Plain", null, false, false));
        hostClasses.put("host/BaseImpl", concrete("host/BaseImpl", "java/lang/Object",
                new String[] {"host/Callback"}, true));
        host = jar("host.jar", hostClasses);
        platform = jar("android.jar", Collections.singletonMap("java/util/Comparator",
                platformInterface("java/util/Comparator")));
    }

    @AfterClass public static void deleteFiles() throws Exception {
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        }
    }

    @Test public void allowsExplicitOverride() throws Exception {
        pass("explicit override", concrete("plugin/Explicit", "java/lang/Object",
                new String[] {"host/Callback"}, true));
    }

    @Test public void allowsHostSuperclassForwarders() throws Exception {
        pass("host superclass carries forwarders", concrete("plugin/FromHostBase",
                "host/BaseImpl", new String[0], false));
    }

    @Test public void ignoresPlatformInterfaces() throws Exception {
        pass("platform interface defaults are not host-owned", concrete("plugin/Sorter",
                "java/lang/Object", new String[] {"java/util/Comparator"}, false));
    }

    @Test public void allowsLambdaForHostInterfaceWithoutDefaults() throws Exception {
        pass("lambda for a host interface without defaults",
                lambdaUser("plugin/PlainLambda", "host/Plain"));
    }

    @Test public void allowsPluginOwnedInterfaceDefaults() throws Exception {
        Map<String, byte[]> ownInterface = new LinkedHashMap<String, byte[]>();
        ownInterface.put("plugin/Own", hostInterface("plugin/Own", "host/Callback", true, false));
        ownInterface.put("plugin/UsesOwn", concrete("plugin/UsesOwn", "java/lang/Object",
                new String[] {"plugin/Own"}, false));
        expect(ownInterface, null);
    }

    @Test public void rejectsInheritedHostDefault() throws Exception {
        fail("inherited host default", concrete("plugin/Inherits", "java/lang/Object",
                new String[] {"host/Callback"}, false),
                "plugin.Inherits inherits default method onError()V from host interface "
                        + "host.Callback");
    }

    @Test public void rejectsDefaultInheritedThroughHostSubInterface() throws Exception {
        fail("inherited through host sub-interface", concrete("plugin/ViaChild",
                "java/lang/Object", new String[] {"host/Child"}, false),
                "inherits default method onError()V from host interface host.Callback");
    }

    @Test public void rejectsLambdaForHostInterfaceWithDefaults() throws Exception {
        fail("lambda for host interface with defaults",
                lambdaUser("plugin/CallbackLambda", "host/Callback"),
                "creates a lambda/method reference for host interface host.Callback");
    }

    @Test public void rejectsHostInterfaceStaticCall() throws Exception {
        fail("static host interface method", caller("plugin/StaticCaller",
                Opcodes.INVOKESTATIC, "none", "()Lhost/Callback;"),
                "calls static method none()Lhost/Callback; of host interface host.Callback");
    }

    @Test public void rejectsExplicitSuperDefaultCall() throws Exception {
        fail("explicit super default call", caller("plugin/SuperCaller",
                Opcodes.INVOKESPECIAL, "onError", "()V"),
                "host.Callback.super.onError()V");
    }

    @Test public void rejectsDefaultMissingBelowAbstractPluginBase() throws Exception {
        Map<String, byte[]> abstractChain = new LinkedHashMap<String, byte[]>();
        abstractChain.put("plugin/AbstractBase", abstractBase("plugin/AbstractBase"));
        abstractChain.put("plugin/Leaf", concrete("plugin/Leaf", "plugin/AbstractBase",
                new String[0], false));
        expect(abstractChain, "plugin.Leaf inherits default method onError()V");
    }

    private static void pass(String label, byte[] pluginClass) throws Exception {
        expect(Collections.singletonMap(nameOf(pluginClass), pluginClass), null);
    }

    private static void fail(String label, byte[] pluginClass, String message) throws Exception {
        expect(Collections.singletonMap(nameOf(pluginClass), pluginClass), message);
    }

    private static void expect(Map<String, byte[]> pluginClasses, String message) throws Exception {
        File payload = jar("payload-" + System.nanoTime() + ".jar", pluginClasses);
        try {
            DesugaringBoundaryVerifier.verify(payload, Collections.singleton(host),
                    Collections.singleton(platform));
            if (message != null) {
                throw new AssertionError("Expected desugaring failure: " + message);
            }
        } catch (ResourceCompilationException error) {
            if (message == null || !error.getMessage().contains(message)) {
                throw new AssertionError("Unexpected result for " + pluginClasses.keySet()
                        + ": " + error.getMessage(), error);
            }
        }
    }

    private static String nameOf(byte[] bytes) {
        return new org.objectweb.asm.ClassReader(bytes).getClassName();
    }

    private static byte[] hostInterface(
            String name, String superInterface, boolean withDefault, boolean withStatic) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT,
                name, null, "java/lang/Object",
                superInterface == null ? null : new String[] {superInterface});
        writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "run", "()V", null, null)
                .visitEnd();
        if (withDefault) {
            MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, "onError", "()V", null, null);
            method.visitCode();
            method.visitInsn(Opcodes.RETURN);
            method.visitMaxs(0, 0);
            method.visitEnd();
        }
        if (withStatic) {
            MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                    "none", "()L" + name + ";", null, null);
            method.visitCode();
            method.visitInsn(Opcodes.ACONST_NULL);
            method.visitInsn(Opcodes.ARETURN);
            method.visitMaxs(0, 0);
            method.visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] platformInterface(String name) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT,
                name, null, "java/lang/Object", null);
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, "reversed",
                "()Ljava/util/Comparator;", null, null);
        method.visitCode();
        method.visitInsn(Opcodes.ACONST_NULL);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    /** Concrete class implementing run(), optionally also overriding onError(). */
    private static byte[] concrete(
            String name, String superName, String[] interfaces, boolean overridesDefault) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, superName, interfaces);
        constructor(writer, superName);
        returning(writer, "run");
        if (overridesDefault) returning(writer, "onError");
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] abstractBase(String name) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, name, null,
                "java/lang/Object", new String[] {"host/Callback"});
        constructor(writer, "java/lang/Object");
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] lambdaUser(String name, String functionalInterface) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        constructor(writer, "java/lang/Object");
        MethodVisitor create = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "create", "()L" + functionalInterface + ";", null, null);
        create.visitCode();
        create.visitInvokeDynamicInsn("run", "()L" + functionalInterface + ";", METAFACTORY,
                Type.getType("()V"),
                new Handle(Opcodes.H_INVOKESTATIC, name, "body", "()V", false),
                Type.getType("()V"));
        create.visitInsn(Opcodes.ARETURN);
        create.visitMaxs(0, 0);
        create.visitEnd();
        MethodVisitor body = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC
                | Opcodes.ACC_SYNTHETIC, "body", "()V", null, null);
        body.visitCode();
        body.visitInsn(Opcodes.RETURN);
        body.visitMaxs(0, 0);
        body.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    /** Implements host.Callback fully and calls one host interface method with the given opcode. */
    private static byte[] caller(String name, int opcode, String method, String descriptor) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object",
                new String[] {"host/Callback"});
        constructor(writer, "java/lang/Object");
        returning(writer, "run");
        MethodVisitor onError = writer.visitMethod(Opcodes.ACC_PUBLIC, "onError", "()V", null, null);
        onError.visitCode();
        if (opcode == Opcodes.INVOKESPECIAL) onError.visitVarInsn(Opcodes.ALOAD, 0);
        onError.visitMethodInsn(opcode, "host/Callback", method, descriptor, true);
        if (Type.getReturnType(descriptor).getSort() != Type.VOID) onError.visitInsn(Opcodes.POP);
        onError.visitInsn(Opcodes.RETURN);
        onError.visitMaxs(0, 0);
        onError.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void constructor(ClassWriter writer, String superName) {
        MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
    }

    private static void returning(ClassWriter writer, String name) {
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, name, "()V", null, null);
        method.visitCode();
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    private static File jar(String fileName, Map<String, byte[]> classes) throws Exception {
        File file = root.resolve(fileName).toFile();
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(file)))) {
            for (Map.Entry<String, byte[]> entry : classes.entrySet()) {
                jar.putNextEntry(new JarEntry(entry.getKey() + ".class"));
                jar.write(entry.getValue());
                jar.closeEntry();
            }
        }
        return file;
    }
}
