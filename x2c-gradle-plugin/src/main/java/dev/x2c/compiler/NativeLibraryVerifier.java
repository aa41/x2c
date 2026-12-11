package dev.x2c.compiler;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Collects the native libraries packaged into a plugin payload and rejects the ones a host could
 * install but never load.
 *
 * <p>A plugin library is loaded from an app-private directory through the plugin ClassLoader's own
 * linker namespace. That namespace only sees the libraries of the same payload and the public NDK
 * system libraries, so every {@code DT_NEEDED} dependency must be one of those. Each library must be
 * a little-endian shared object for the ABI of its directory, and 64-bit libraries must be aligned
 * for 16 KB pages.</p>
 */
public final class NativeLibraryVerifier {
    private static final Pattern LIBRARY_NAME = Pattern.compile("lib[A-Za-z0-9._+-]+\\.so");
    private static final long PAGE_16_KB = 16384L;
    private static final int PT_LOAD = 1;
    private static final int PT_DYNAMIC = 2;
    private static final int DT_NEEDED = 1;
    private static final int DT_STRTAB = 5;
    private static final int MAX_REPORTED = 10;

    /** ABI directory name to ELF machine and word size. */
    private static final Map<String, int[]> ABIS = new LinkedHashMap<String, int[]>();
    static {
        ABIS.put("arm64-v8a", new int[] {183, 64});
        ABIS.put("armeabi-v7a", new int[] {40, 32});
        ABIS.put("x86", new int[] {3, 32});
        ABIS.put("x86_64", new int[] {62, 64});
        ABIS.put("riscv64", new int[] {243, 64});
    }

    /** Public NDK libraries every app linker namespace can resolve. */
    private static final Set<String> SYSTEM_LIBRARIES = new HashSet<String>(Arrays.asList(
            "libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libz.so",
            "libstdc++.so", "libjnigraphics.so", "libEGL.so", "libGLESv1_CM.so", "libGLESv2.so",
            "libGLESv3.so", "libvulkan.so", "libOpenSLES.so", "libOpenMAXAL.so", "libmediandk.so",
            "libcamera2ndk.so", "libaaudio.so", "libamidi.so", "libnativewindow.so",
            "libneuralnetworks.so", "libbinder_ndk.so", "libsync.so", "libnativehelper.so",
            "libicu.so"));

    private NativeLibraryVerifier() {}

    /** One validated library and its payload location. */
    public static final class Library {
        public final String abi;
        public final String name;
        public final File file;
        public final long size;
        public final String sha256;
        /** Smallest PT_LOAD alignment in bytes. */
        public final long loadAlignment;
        public final List<String> needed;

        Library(String abi, String name, File file, long size, String sha256,
                long loadAlignment, List<String> needed) {
            this.abi = abi;
            this.name = name;
            this.file = file;
            this.size = size;
            this.sha256 = sha256;
            this.loadAlignment = loadAlignment;
            this.needed = Collections.unmodifiableList(needed);
        }

        public String entryName() {
            return "lib/" + abi + "/" + name;
        }
    }

    /**
     * @param roots directories laid out as {@code <abi>/lib*.so}; missing directories are ignored
     * @param require16KbAlignment reject 64-bit libraries whose loadable segments are not aligned
     *     for 16 KB pages
     * @return the validated libraries sorted by payload entry name
     */
    public static List<Library> collect(Collection<File> roots, boolean require16KbAlignment)
            throws IOException {
        TreeMap<String, Library> libraries = new TreeMap<String, Library>();
        List<File> sortedRoots = new ArrayList<File>(roots);
        Collections.sort(sortedRoots);
        for (File root : sortedRoots) {
            for (File abiDirectory : children(root)) {
                String abi = abiDirectory.getName();
                if (!abiDirectory.isDirectory() || !ABIS.containsKey(abi)) {
                    throw new ResourceCompilationException(
                            "Native libraries must be laid out as <abi>/lib*.so with an ABI of "
                                    + ABIS.keySet() + ": " + abiDirectory);
                }
                for (File file : children(abiDirectory)) {
                    if (!file.isFile() || !LIBRARY_NAME.matcher(file.getName()).matches()) {
                        throw new ResourceCompilationException(
                                "Only lib*.so files can be packaged as plugin native libraries: "
                                        + file);
                    }
                    Library library = read(abi, file, require16KbAlignment);
                    Library previous = libraries.put(library.entryName(), library);
                    if (previous != null) {
                        throw new ResourceCompilationException("Duplicate plugin native library "
                                + library.entryName() + ": " + previous.file + " and " + file);
                    }
                }
            }
        }
        verifyDependencies(libraries);
        return new ArrayList<Library>(libraries.values());
    }

    /** Fully qualified native methods declared by payload classes, in JAR order. */
    public static List<String> nativeMethods(File payloadJar) throws IOException {
        final List<String> methods = new ArrayList<String>();
        try (JarFile jar = new JarFile(payloadJar)) {
            for (JarEntry entry : Collections.list(jar.entries())) {
                if (entry.isDirectory() || !entry.getName().endsWith(".class")) continue;
                try (InputStream input = jar.getInputStream(entry)) {
                    new ClassReader(input).accept(new ClassVisitor(Opcodes.ASM9) {
                        private String owner;

                        @Override public void visit(int version, int access, String name,
                                String signature, String superName, String[] interfaces) {
                            owner = name.replace('/', '.');
                        }

                        @Override public MethodVisitor visitMethod(int access, String name,
                                String descriptor, String signature, String[] exceptions) {
                            if ((access & Opcodes.ACC_NATIVE) != 0) methods.add(owner + '.' + name);
                            return null;
                        }
                    }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                }
            }
        }
        return methods;
    }

    /**
     * Fails when payload classes declare native methods but no library is packaged: such a method
     * can never be bound, because a host library is not visible to the plugin ClassLoader.
     */
    public static void requireLibrariesForNativeMethods(File payloadJar, List<Library> libraries)
            throws IOException {
        if (!libraries.isEmpty()) return;
        List<String> methods = nativeMethods(payloadJar);
        if (methods.isEmpty()) return;
        throw new ResourceCompilationException(
                "Plugin classes declare native methods but the payload packages no native library: "
                        + methods.subList(0, Math.min(MAX_REPORTED, methods.size()))
                        + (methods.size() > MAX_REPORTED ? " and more" : "")
                        + ". Put lib*.so files under src/<sourceSet>/jniLibs/<abi>/ or add their "
                        + "directory to x2c.nativeLibraryDirectories.");
    }

    private static List<File> children(File directory) {
        File[] files = directory.listFiles();
        if (files == null) return Collections.emptyList();
        List<File> visible = new ArrayList<File>();
        for (File file : files) {
            if (!file.getName().startsWith(".")) visible.add(file);
        }
        Collections.sort(visible);
        return visible;
    }

    private static void verifyDependencies(Map<String, Library> libraries) {
        for (Library library : libraries.values()) {
            for (String needed : library.needed) {
                if (SYSTEM_LIBRARIES.contains(needed)
                        || libraries.containsKey("lib/" + library.abi + "/" + needed)) {
                    continue;
                }
                throw new ResourceCompilationException(library.entryName() + " depends on " + needed
                        + ", which is neither packaged for " + library.abi + " in this plugin nor a "
                        + "public NDK system library. A plugin library cannot link against a host "
                        + "library; package the dependency in the plugin or link it statically.");
            }
        }
    }

    private static Library read(String abi, File file, boolean require16KbAlignment)
            throws IOException {
        byte[] bytes = Files.readAllBytes(file.toPath());
        ByteBuffer elf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (bytes.length < 64 || bytes[0] != 0x7f || bytes[1] != 'E' || bytes[2] != 'L'
                || bytes[3] != 'F') {
            throw invalid(file, "is not an ELF file");
        }
        boolean is64 = bytes[4] == 2;
        if ((bytes[4] != 1 && bytes[4] != 2) || bytes[5] != 1) {
            throw invalid(file, "is not a little-endian 32-bit or 64-bit ELF file");
        }
        if (unsigned16(elf, 16) != 3) {
            throw invalid(file, "is not a shared library (ELF type ET_DYN)");
        }
        int[] expected = ABIS.get(abi);
        if (unsigned16(elf, 18) != expected[0] || is64 != (expected[1] == 64)) {
            throw invalid(file, "was not built for " + abi + " (ELF machine "
                    + unsigned16(elf, 18) + ", " + (is64 ? 64 : 32) + "-bit)");
        }
        long headerOffset = is64 ? elf.getLong(32) : unsigned32(elf, 28);
        int headerSize = unsigned16(elf, is64 ? 54 : 42);
        int headerCount = unsigned16(elf, is64 ? 56 : 44);
        if (headerSize < (is64 ? 56 : 32) || headerOffset < 0
                || headerOffset + (long) headerSize * headerCount > bytes.length) {
            throw invalid(file, "has a truncated program header table");
        }
        List<long[]> loads = new ArrayList<long[]>();
        long alignment = Long.MAX_VALUE;
        long dynamicOffset = -1L;
        long dynamicSize = 0L;
        for (int index = 0; index < headerCount; index++) {
            int base = (int) (headerOffset + (long) index * headerSize);
            long type = unsigned32(elf, base);
            long offset = is64 ? elf.getLong(base + 8) : unsigned32(elf, base + 4);
            long address = is64 ? elf.getLong(base + 16) : unsigned32(elf, base + 8);
            long fileSize = is64 ? elf.getLong(base + 32) : unsigned32(elf, base + 16);
            long align = is64 ? elf.getLong(base + 48) : unsigned32(elf, base + 28);
            if (type == PT_LOAD) {
                loads.add(new long[] {address, fileSize, offset});
                alignment = Math.min(alignment, align);
            } else if (type == PT_DYNAMIC) {
                dynamicOffset = offset;
                dynamicSize = fileSize;
            }
        }
        if (loads.isEmpty() || dynamicOffset < 0) {
            throw invalid(file, "has no loadable segment or no dynamic section");
        }
        if (is64 && require16KbAlignment && alignment < PAGE_16_KB) {
            throw invalid(file, "has a loadable segment aligned to " + alignment + " bytes; "
                    + "devices with 16 KB pages (Android 15+) cannot load it. Rebuild with NDK r28+ "
                    + "or -Wl,-z,max-page-size=16384, or set "
                    + "x2c.requireNative16KbAlignment=false to accept the limitation");
        }
        List<String> needed = dynamicNeeded(
                file, elf, bytes.length, is64, dynamicOffset, dynamicSize, loads);
        return new Library(abi, file.getName(), file, bytes.length, sha256(bytes), alignment,
                needed);
    }

    private static List<String> dynamicNeeded(
            File file, ByteBuffer elf, int length, boolean is64,
            long dynamicOffset, long dynamicSize, List<long[]> loads) {
        int entrySize = is64 ? 16 : 8;
        if (dynamicOffset + dynamicSize > length || dynamicSize < 0) {
            throw invalid(file, "has a truncated dynamic section");
        }
        List<Long> nameOffsets = new ArrayList<Long>();
        long stringTableAddress = -1L;
        for (long cursor = dynamicOffset; cursor + entrySize <= dynamicOffset + dynamicSize;
                cursor += entrySize) {
            long tag = is64 ? elf.getLong((int) cursor) : unsigned32(elf, (int) cursor);
            long value = is64 ? elf.getLong((int) cursor + 8) : unsigned32(elf, (int) cursor + 4);
            if (tag == 0) break;
            if (tag == DT_NEEDED) nameOffsets.add(value);
            if (tag == DT_STRTAB) stringTableAddress = value;
        }
        List<String> needed = new ArrayList<String>();
        if (nameOffsets.isEmpty()) return needed;
        long stringTableOffset = -1L;
        for (long[] load : loads) {
            if (stringTableAddress >= load[0] && stringTableAddress < load[0] + load[1]) {
                stringTableOffset = load[2] + (stringTableAddress - load[0]);
            }
        }
        if (stringTableOffset < 0) throw invalid(file, "has no readable dynamic string table");
        for (long nameOffset : nameOffsets) {
            long start = stringTableOffset + nameOffset;
            long end = start;
            while (end < length && elf.get((int) end) != 0) end++;
            if (start < 0 || start >= length || end >= length) {
                throw invalid(file, "has a dependency name outside the file");
            }
            byte[] name = new byte[(int) (end - start)];
            for (int index = 0; index < name.length; index++) {
                name[index] = elf.get((int) start + index);
            }
            needed.add(new String(name, StandardCharsets.UTF_8));
        }
        return needed;
    }

    private static ResourceCompilationException invalid(File file, String reason) {
        return new ResourceCompilationException("Plugin native library " + file + " " + reason);
    }

    private static int unsigned16(ByteBuffer buffer, int offset) {
        return buffer.getShort(offset) & 0xffff;
    }

    private static long unsigned32(ByteBuffer buffer, int offset) {
        return buffer.getInt(offset) & 0xffffffffL;
    }

    private static String sha256(byte[] bytes) {
        try {
            StringBuilder hex = new StringBuilder();
            for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) {
                hex.append(Character.forDigit((value >> 4) & 0xf, 16));
                hex.append(Character.forDigit(value & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
