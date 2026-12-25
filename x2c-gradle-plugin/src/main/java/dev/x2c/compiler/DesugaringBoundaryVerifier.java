package dev.x2c.compiler;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Rejects plugin bytecode that relies on Java 8 interface desugaring across the host boundary.
 *
 * <p>The host APK and the plugin DEX are desugared by separate D8/R8 runs. When the host's minSdk is
 * below 24, its D8 moves default and static interface method bodies into synthetic companion classes
 * (which R8 may also rename or remove), and only host classes receive forwarding methods. A plugin
 * class that inherits a default method from a host interface, calls a host interface static method,
 * makes an explicit {@code HostInterface.super.m()} call, or is a lambda for a host interface with
 * default methods therefore fails at runtime with {@code AbstractMethodError} or
 * {@code NoSuchMethodError} on every API level. Making the plugin depend on the host's synthetic
 * classes would only move the failure. Requiring explicit implementations removes the dependency.</p>
 */
public final class DesugaringBoundaryVerifier {
    private static final String LAMBDA_METAFACTORY = "java/lang/invoke/LambdaMetafactory";
    private static final int MAX_REPORTED = 25;

    private final Map<String, ClassShape> payload;
    private final Map<String, ClassSource> classpath;
    private final Set<String> platform;
    private final Map<String, ClassShape> classpathShapes = new HashMap<String, ClassShape>();

    private DesugaringBoundaryVerifier(
            Map<String, ClassShape> payload, Map<String, ClassSource> classpath,
            Set<String> platform) {
        this.payload = payload;
        this.classpath = classpath;
        this.platform = platform;
    }

    /**
     * @param payloadJar classes that become the plugin DEX
     * @param classpathArtifacts compile classpath (JARs or class directories); classes found here but
     *     not in the payload are host-owned
     * @param platformArtifacts boot classpath such as android.jar; never treated as host-owned
     */
    public static void verify(
            File payloadJar, Collection<File> classpathArtifacts, Collection<File> platformArtifacts)
            throws IOException {
        Map<String, ClassShape> payload = new TreeMap<String, ClassShape>();
        try (JarFile jar = new JarFile(payloadJar)) {
            for (JarEntry entry : Collections.list(jar.entries())) {
                if (!isClassEntry(entry.getName())) continue;
                try (InputStream input = jar.getInputStream(entry)) {
                    ClassShape shape = ClassShape.read(input, true);
                    payload.put(shape.name, shape);
                }
            }
        }
        Map<String, ClassSource> classpath = new HashMap<String, ClassSource>();
        for (File artifact : classpathArtifacts) index(artifact, classpath);
        Map<String, ClassSource> platformSources = new HashMap<String, ClassSource>();
        for (File artifact : platformArtifacts) index(artifact, platformSources);
        List<String> violations =
                new DesugaringBoundaryVerifier(payload, classpath, platformSources.keySet()).check();
        if (!violations.isEmpty()) {
            StringBuilder message = new StringBuilder(
                    "Plugin bytecode depends on Java 8 interface desugaring of host-owned interfaces. "
                            + "The host and the plugin are desugared separately, so these fail at "
                            + "runtime (AbstractMethodError/NoSuchMethodError). Implement the methods "
                            + "explicitly in plugin classes, replace host-interface lambdas with "
                            + "classes that override every default method, and avoid host interface "
                            + "static methods:");
            for (int index = 0; index < Math.min(MAX_REPORTED, violations.size()); index++) {
                message.append("\n  - ").append(violations.get(index));
            }
            if (violations.size() > MAX_REPORTED) {
                message.append("\n  ... and ").append(violations.size() - MAX_REPORTED).append(" more");
            }
            throw new ResourceCompilationException(message.toString());
        }
    }

    private List<String> check() throws IOException {
        List<String> violations = new ArrayList<String>();
        for (ClassShape shape : payload.values()) {
            if ((shape.access & (Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT)) == 0) {
                checkInheritedDefaults(shape, violations);
            }
            for (CallSite call : shape.calls) {
                checkCall(shape, call, violations);
            }
        }
        return violations;
    }

    /** A concrete payload class must implement every default method of reachable host interfaces. */
    private void checkInheritedDefaults(ClassShape shape, List<String> violations) throws IOException {
        Set<String> covered = new HashSet<String>();
        Deque<String> interfaces = new ArrayDeque<String>();
        String current = shape.name;
        Set<String> visitedClasses = new HashSet<String>();
        while (current != null && visitedClasses.add(current)) {
            ClassShape type = payload.get(current);
            if (type == null) {
                // A host or platform superclass already carries its own forwarders, and its own
                // implementations also answer for interfaces the payload class repeats.
                addHostImplementations(current, covered);
                break;
            }
            covered.addAll(type.concreteMethods);
            interfaces.addAll(type.interfaces);
            current = type.superName;
        }
        Map<String, String> required = new TreeMap<String, String>();
        Set<String> visitedInterfaces = new HashSet<String>();
        while (!interfaces.isEmpty()) {
            String name = interfaces.poll();
            if (!visitedInterfaces.add(name)) continue;
            ClassShape payloadInterface = payload.get(name);
            if (payloadInterface != null) {
                // Plugin-owned defaults are desugared consistently inside the plugin DEX.
                covered.addAll(payloadInterface.concreteMethods);
                interfaces.addAll(payloadInterface.interfaces);
                continue;
            }
            ClassShape host = hostShape(name);
            if (host == null) continue;
            for (String method : host.concreteMethods) {
                if (!required.containsKey(method)) required.put(method, name);
            }
            interfaces.addAll(host.interfaces);
        }
        for (Map.Entry<String, String> method : required.entrySet()) {
            if (!covered.contains(method.getKey())) {
                violations.add(dotted(shape.name) + " inherits default method "
                        + method.getKey() + " from host interface " + dotted(method.getValue())
                        + "; implement it explicitly");
            }
        }
    }

    private void addHostImplementations(String name, Set<String> covered) throws IOException {
        Set<String> visited = new HashSet<String>();
        String current = name;
        while (current != null && visited.add(current)) {
            ClassShape host = hostShape(current);
            if (host == null) return;
            covered.addAll(host.concreteMethods);
            for (String implemented : host.interfaces) covered.addAll(hostDefaults(implemented));
            current = host.superName;
        }
    }

    private void checkCall(ClassShape caller, CallSite call, List<String> violations)
            throws IOException {
        if (call.lambdaInterface != null) {
            ClassShape host = hostShape(call.lambdaInterface);
            if (host != null && !hostDefaults(call.lambdaInterface).isEmpty()) {
                violations.add(dotted(caller.name) + "." + call.method
                        + " creates a lambda/method reference for host interface "
                        + dotted(call.lambdaInterface) + " that has default methods "
                        + hostDefaults(call.lambdaInterface) + "; use a class that overrides them");
            }
            return;
        }
        if (!call.isInterface || hostShape(call.owner) == null) return;
        if (call.opcode == Opcodes.INVOKESTATIC) {
            violations.add(dotted(caller.name) + "." + call.method + " calls static method "
                    + call.name + call.descriptor + " of host interface " + dotted(call.owner));
        } else if (call.opcode == Opcodes.INVOKESPECIAL) {
            violations.add(dotted(caller.name) + "." + call.method + " calls "
                    + dotted(call.owner) + ".super." + call.name + call.descriptor
                    + " (host interface default method)");
        }
    }

    /** Default methods declared by a host interface and its host super-interfaces. */
    private Set<String> hostDefaults(String interfaceName) throws IOException {
        Set<String> result = new LinkedHashSet<String>();
        Deque<String> pending = new ArrayDeque<String>(Collections.singleton(interfaceName));
        Set<String> visited = new HashSet<String>();
        while (!pending.isEmpty()) {
            String name = pending.poll();
            if (!visited.add(name)) continue;
            ClassShape host = hostShape(name);
            if (host == null) continue;
            result.addAll(host.concreteMethods);
            pending.addAll(host.interfaces);
        }
        return result;
    }

    /** Shape of a host-owned interface, or null for payload, platform or unknown types. */
    private ClassShape hostShape(String name) throws IOException {
        if (payload.containsKey(name) || platform.contains(name)) return null;
        ClassSource source = classpath.get(name);
        if (source == null) return null;
        ClassShape shape = classpathShapes.get(name);
        if (shape == null) {
            try (InputStream input = source.open()) {
                shape = ClassShape.read(input, false);
            }
            classpathShapes.put(name, shape);
        }
        return (shape.access & Opcodes.ACC_INTERFACE) != 0 ? shape : null;
    }

    private static void index(File artifact, Map<String, ClassSource> classes) throws IOException {
        if (artifact.isDirectory()) {
            final java.nio.file.Path root = artifact.toPath();
            try (Stream<java.nio.file.Path> paths = Files.walk(root)) {
                for (java.nio.file.Path path : (Iterable<java.nio.file.Path>) paths::iterator) {
                    String relative = root.relativize(path).toString().replace(File.separatorChar, '/');
                    if (Files.isRegularFile(path) && isClassEntry(relative)) {
                        String name = relative.substring(0, relative.length() - ".class".length());
                        if (!classes.containsKey(name)) {
                            classes.put(name, ClassSource.file(path.toFile()));
                        }
                    }
                }
            }
        } else if (artifact.isFile() && artifact.getName().endsWith(".jar")) {
            try (JarFile jar = new JarFile(artifact)) {
                for (JarEntry entry : Collections.list(jar.entries())) {
                    String entryName = entry.getName();
                    if (!isClassEntry(entryName)) continue;
                    String name = entryName.substring(0, entryName.length() - ".class".length());
                    if (!classes.containsKey(name)) {
                        classes.put(name, ClassSource.jarEntry(artifact, entryName));
                    }
                }
            }
        }
    }

    private static boolean isClassEntry(String name) {
        return name.endsWith(".class") && !name.startsWith("META-INF/")
                && !name.endsWith("module-info.class") && !name.endsWith("package-info.class");
    }

    private static String dotted(String internalName) {
        return internalName.replace('/', '.');
    }

    /** Lazily opened class bytes from a directory or JAR. */
    private abstract static class ClassSource {
        abstract InputStream open() throws IOException;

        static ClassSource file(final File file) {
            return new ClassSource() {
                @Override InputStream open() throws IOException {
                    return Files.newInputStream(file.toPath());
                }
            };
        }

        static ClassSource jarEntry(final File jarFile, final String entry) {
            return new ClassSource() {
                @Override InputStream open() throws IOException {
                    final JarFile jar = new JarFile(jarFile);
                    JarEntry jarEntry = jar.getJarEntry(entry);
                    return new java.io.FilterInputStream(jar.getInputStream(jarEntry)) {
                        @Override public void close() throws IOException {
                            try {
                                super.close();
                            } finally {
                                jar.close();
                            }
                        }
                    };
                }
            };
        }
    }

    /** One invoke instruction, method handle or lambda creation in a payload method. */
    private static final class CallSite {
        final String method;
        final int opcode;
        final String owner;
        final String name;
        final String descriptor;
        final boolean isInterface;
        final String lambdaInterface;

        CallSite(String method, int opcode, String owner, String name, String descriptor,
                 boolean isInterface, String lambdaInterface) {
            this.method = method;
            this.opcode = opcode;
            this.owner = owner;
            this.name = name;
            this.descriptor = descriptor;
            this.isInterface = isInterface;
            this.lambdaInterface = lambdaInterface;
        }
    }

    private static final class ClassShape {
        int access;
        String name;
        String superName;
        final List<String> interfaces = new ArrayList<String>();
        /** Non-abstract instance methods (for interfaces: default methods), as name + descriptor. */
        final Set<String> concreteMethods = new HashSet<String>();
        final List<CallSite> calls = new ArrayList<CallSite>();

        static ClassShape read(InputStream input, final boolean withCode) throws IOException {
            final ClassShape shape = new ClassShape();
            new ClassReader(input).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override public void visit(int version, int access, String name, String signature,
                                            String superName, String[] interfaces) {
                    shape.access = access;
                    shape.name = name;
                    shape.superName = superName;
                    if (interfaces != null) Collections.addAll(shape.interfaces, interfaces);
                }

                @Override public MethodVisitor visitMethod(int access, final String name,
                                                           final String descriptor, String signature,
                                                           String[] exceptions) {
                    if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_STATIC)) == 0
                            && !"<init>".equals(name) && !"<clinit>".equals(name)) {
                        shape.concreteMethods.add(name + descriptor);
                    }
                    if (!withCode) return null;
                    final String method = name + descriptor;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override public void visitMethodInsn(int opcode, String owner,
                                                              String callName, String callDescriptor,
                                                              boolean isInterface) {
                            shape.calls.add(new CallSite(method, opcode, owner, callName,
                                    callDescriptor, isInterface, null));
                        }

                        @Override public void visitInvokeDynamicInsn(String indyName,
                                                                     String indyDescriptor,
                                                                     Handle bootstrap,
                                                                     Object... arguments) {
                            if (LAMBDA_METAFACTORY.equals(bootstrap.getOwner())) {
                                Type created = Type.getReturnType(indyDescriptor);
                                if (created.getSort() == Type.OBJECT) {
                                    shape.calls.add(new CallSite(method, -1, null, null, null,
                                            false, created.getInternalName()));
                                }
                            }
                            for (Object argument : arguments) visitHandle(argument);
                        }

                        @Override public void visitLdcInsn(Object value) {
                            visitHandle(value);
                        }

                        private void visitHandle(Object value) {
                            if (!(value instanceof Handle)) return;
                            Handle handle = (Handle) value;
                            int opcode = handle.getTag() == Opcodes.H_INVOKESTATIC
                                    ? Opcodes.INVOKESTATIC
                                    : handle.getTag() == Opcodes.H_INVOKESPECIAL
                                            ? Opcodes.INVOKESPECIAL : -1;
                            if (opcode < 0) return;
                            shape.calls.add(new CallSite(method, opcode, handle.getOwner(),
                                    handle.getName(), handle.getDesc(), handle.isInterface(), null));
                        }
                    };
                }
            }, withCode ? ClassReader.SKIP_FRAMES : ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
            return shape;
        }
    }
}
