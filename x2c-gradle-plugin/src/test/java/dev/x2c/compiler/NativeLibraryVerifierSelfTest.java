package dev.x2c.compiler;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/** Native library packaging rules checked against synthetic ELF files; no NDK required. */
public final class NativeLibraryVerifierSelfTest {
    private static final int ARM64 = 183;
    private static final int ARM = 40;
    private static final int X86_64 = 62;
    private static final int SHARED = 3;
    private static final long PAGE_4K = 4096L;
    private static final long PAGE_16K = 16384L;

    private static Path root;

    @BeforeClass public static void createRoot() throws Exception {
        root = Files.createTempDirectory("x2c-native-");
    }

    @AfterClass public static void deleteRoot() throws Exception {
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        }
    }

    @Test public void acceptsSystemAndPackagedDependencies() throws Exception {
        File libraries = directory("accepted");
        write(libraries, "arm64-v8a/libprobe.so",
                elf(true, ARM64, SHARED, PAGE_16K, "libmath.so", "libc.so"));
        write(libraries, "arm64-v8a/libmath.so", elf(true, ARM64, SHARED, PAGE_16K, "libm.so"));
        // 32-bit processes never use 16 KB pages.
        write(libraries, "armeabi-v7a/libprobe.so", elf(false, ARM, SHARED, PAGE_4K, "liblog.so"));
        write(libraries, ".DS_Store", new byte[] {1});
        write(libraries, "arm64-v8a/.gitkeep", new byte[0]);

        List<NativeLibraryVerifier.Library> collected = NativeLibraryVerifier.collect(
                Arrays.asList(libraries, new File(libraries, "missing")), true);
        require(collected.size() == 3, "Expected three libraries: " + collected.size());
        require("lib/arm64-v8a/libmath.so".equals(collected.get(0).entryName())
                        && "lib/arm64-v8a/libprobe.so".equals(collected.get(1).entryName())
                        && "lib/armeabi-v7a/libprobe.so".equals(collected.get(2).entryName()),
                "Libraries must be sorted by payload entry name");
        require(collected.get(1).needed.equals(Arrays.asList("libmath.so", "libc.so")),
                "DT_NEEDED must be read in order: " + collected.get(1).needed);
        require(collected.get(1).loadAlignment == PAGE_16K && collected.get(1).sha256.length() == 64
                        && collected.get(2).loadAlignment == PAGE_4K,
                "Alignment and digest must be reported");
    }

    @Test public void rejectsLibrariesTheLinkerCannotLoad() throws Exception {
        rejected("wrong-abi", "arm64-v8a/libprobe.so", elf(true, X86_64, SHARED, PAGE_16K),
                "was not built for arm64-v8a");
        rejected("wrong-width", "arm64-v8a/libprobe.so", elf(false, ARM, SHARED, PAGE_16K),
                "was not built for arm64-v8a");
        rejected("executable", "arm64-v8a/libprobe.so", elf(true, ARM64, 2, PAGE_16K),
                "is not a shared library");
        rejected("not-elf", "arm64-v8a/libprobe.so", new byte[128], "is not an ELF file");
        rejected("page-size", "arm64-v8a/libprobe.so", elf(true, ARM64, SHARED, PAGE_4K),
                "aligned to 4096 bytes");
        File relaxed = directory("page-size-relaxed");
        write(relaxed, "arm64-v8a/libprobe.so", elf(true, ARM64, SHARED, PAGE_4K));
        require(NativeLibraryVerifier.collect(Collections.singleton(relaxed), false).size() == 1,
                "The 16 KB check must be optional");
    }

    @Test public void rejectsDependenciesOutsideThePlugin() throws Exception {
        rejected("host-dependency", "arm64-v8a/libprobe.so",
                elf(true, ARM64, SHARED, PAGE_16K, "libhost_sdk.so"),
                "depends on libhost_sdk.so");
        // A sibling packaged only for another ABI does not satisfy the dependency.
        File libraries = directory("other-abi-sibling");
        write(libraries, "arm64-v8a/libprobe.so",
                elf(true, ARM64, SHARED, PAGE_16K, "libmath.so"));
        write(libraries, "armeabi-v7a/libmath.so", elf(false, ARM, SHARED, PAGE_4K));
        expectFailure(Collections.singletonList(libraries), "depends on libmath.so");
    }

    @Test public void rejectsUnexpectedLayout() throws Exception {
        rejected("legacy-abi", "armeabi/libprobe.so", elf(false, ARM, SHARED, PAGE_4K),
                "must be laid out as <abi>/lib*.so");
        rejected("loose-file", "libprobe.so", elf(true, ARM64, SHARED, PAGE_16K),
                "must be laid out as <abi>/lib*.so");
        rejected("wrapper", "arm64-v8a/wrap.sh", new byte[] {'#'}, "Only lib*.so files");
        rejected("nested", "arm64-v8a/nested/libprobe.so", elf(true, ARM64, SHARED, PAGE_16K),
                "Only lib*.so files");
        File first = directory("duplicate-a");
        File second = directory("duplicate-b");
        write(first, "arm64-v8a/libprobe.so", elf(true, ARM64, SHARED, PAGE_16K));
        write(second, "arm64-v8a/libprobe.so", elf(true, ARM64, SHARED, PAGE_16K));
        expectFailure(Arrays.asList(first, second), "Duplicate plugin native library");
    }

    @Test public void nativeMethodsRequireAPackagedLibrary() throws Exception {
        File withNative = classJar("with-native.jar", true);
        File withoutNative = classJar("without-native.jar", false);
        require(NativeLibraryVerifier.nativeMethods(withNative)
                .equals(Collections.singletonList("plugin.Jni.call")), "Native method not found");
        NativeLibraryVerifier.requireLibrariesForNativeMethods(
                withoutNative, Collections.<NativeLibraryVerifier.Library>emptyList());
        try {
            NativeLibraryVerifier.requireLibrariesForNativeMethods(
                    withNative, Collections.<NativeLibraryVerifier.Library>emptyList());
            throw new AssertionError("Native methods without a library must fail");
        } catch (ResourceCompilationException expected) {
            require(expected.getMessage().contains("plugin.Jni.call")
                    && expected.getMessage().contains("jniLibs"), expected.getMessage());
        }
        File libraries = directory("for-native-methods");
        write(libraries, "arm64-v8a/libprobe.so", elf(true, ARM64, SHARED, PAGE_16K));
        NativeLibraryVerifier.requireLibrariesForNativeMethods(withNative,
                NativeLibraryVerifier.collect(Collections.singleton(libraries), true));
    }

    private static void rejected(String name, String path, byte[] content, String message)
            throws Exception {
        File libraries = directory(name);
        write(libraries, path, content);
        expectFailure(Collections.singletonList(libraries), message);
    }

    private static void expectFailure(List<File> roots, String message) throws Exception {
        try {
            NativeLibraryVerifier.collect(roots, true);
            throw new AssertionError("Expected native library failure: " + message);
        } catch (ResourceCompilationException error) {
            require(error.getMessage().contains(message),
                    "Expected '" + message + "' but got: " + error.getMessage());
        }
    }

    /**
     * Minimal shared object: ELF header, one PT_LOAD mapping the whole file at address 0, one
     * PT_DYNAMIC, the dynamic entries and their string table.
     */
    private static byte[] elf(boolean is64, int machine, int type, long alignment,
            String... needed) {
        int headerSize = 64;
        int programHeaderSize = is64 ? 56 : 32;
        int dynamicEntrySize = is64 ? 16 : 8;
        int dynamicOffset = headerSize + 2 * programHeaderSize;
        int dynamicSize = (needed.length + 2) * dynamicEntrySize;
        int stringsOffset = dynamicOffset + dynamicSize;
        StringBuilder strings = new StringBuilder("\0");
        int[] nameOffsets = new int[needed.length];
        for (int index = 0; index < needed.length; index++) {
            nameOffsets[index] = strings.length();
            strings.append(needed[index]).append('\0');
        }
        byte[] stringBytes = strings.toString().getBytes(StandardCharsets.UTF_8);
        int total = stringsOffset + stringBytes.length;
        ByteBuffer elf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        elf.put(new byte[] {0x7f, 'E', 'L', 'F', (byte) (is64 ? 2 : 1), 1, 1});
        elf.putShort(16, (short) type);
        elf.putShort(18, (short) machine);
        if (is64) {
            elf.putLong(32, headerSize);
            elf.putShort(54, (short) programHeaderSize);
            elf.putShort(56, (short) 2);
        } else {
            elf.putInt(28, headerSize);
            elf.putShort(42, (short) programHeaderSize);
            elf.putShort(44, (short) 2);
        }
        programHeader(elf, is64, headerSize, 1, 0, total, alignment);
        programHeader(elf, is64, headerSize + programHeaderSize, 2, dynamicOffset, dynamicSize, 8);
        int cursor = dynamicOffset;
        for (int nameOffset : nameOffsets) {
            cursor = dynamicEntry(elf, is64, cursor, 1, nameOffset);
        }
        cursor = dynamicEntry(elf, is64, cursor, 5, stringsOffset);
        dynamicEntry(elf, is64, cursor, 0, 0);
        elf.position(stringsOffset);
        elf.put(stringBytes);
        return elf.array();
    }

    private static void programHeader(ByteBuffer elf, boolean is64, int base, int type,
            long offset, long size, long alignment) {
        elf.putInt(base, type);
        if (is64) {
            elf.putLong(base + 8, offset);
            elf.putLong(base + 16, offset);
            elf.putLong(base + 32, size);
            elf.putLong(base + 40, size);
            elf.putLong(base + 48, alignment);
        } else {
            elf.putInt(base + 4, (int) offset);
            elf.putInt(base + 8, (int) offset);
            elf.putInt(base + 16, (int) size);
            elf.putInt(base + 20, (int) size);
            elf.putInt(base + 28, (int) alignment);
        }
    }

    private static int dynamicEntry(ByteBuffer elf, boolean is64, int cursor, long tag,
            long value) {
        if (is64) {
            elf.putLong(cursor, tag);
            elf.putLong(cursor + 8, value);
            return cursor + 16;
        }
        elf.putInt(cursor, (int) tag);
        elf.putInt(cursor + 4, (int) value);
        return cursor + 8;
    }

    private static File classJar(String fileName, boolean nativeMethod) throws Exception {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "plugin/Jni", null, "java/lang/Object",
                null);
        writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC
                        | (nativeMethod ? Opcodes.ACC_NATIVE : Opcodes.ACC_ABSTRACT),
                "call", "()I", null, null).visitEnd();
        writer.visitEnd();
        File file = root.resolve(fileName).toFile();
        try (JarOutputStream jar = new JarOutputStream(
                new BufferedOutputStream(new FileOutputStream(file)))) {
            jar.putNextEntry(new JarEntry("plugin/Jni.class"));
            jar.write(writer.toByteArray());
            jar.closeEntry();
        }
        return file;
    }

    private static File directory(String name) throws Exception {
        return Files.createDirectories(root.resolve(name)).toFile();
    }

    private static void write(File directory, String path, byte[] content) throws Exception {
        File file = new File(directory, path);
        Files.createDirectories(file.getParentFile().toPath());
        Files.write(file.toPath(), content);
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
