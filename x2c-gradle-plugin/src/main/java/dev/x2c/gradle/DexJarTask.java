package dev.x2c.gradle;

import com.google.gson.GsonBuilder;
import dev.x2c.compiler.NativeLibraryVerifier;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

public abstract class DexJarTask extends DefaultTask {
    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getInputJar();

    @InputFiles
    @PathSensitive(PathSensitivity.NONE)
    public abstract ConfigurableFileCollection getBootClasspath();

    /**
     * Module compile classpath. Classes found here but not in the payload are host-owned; the
     * desugaring boundary check uses them before D8 runs.
     */
    @Classpath
    public abstract ConfigurableFileCollection getClasspath();

    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getD8Executable();

    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getD8ImplementationJar();

    @Input
    public abstract Property<Integer> getMinApi();

    @Input
    public abstract Property<Boolean> getPluginMode();

    /** Directories laid out as {@code <abi>/lib*.so}; packaged as {@code lib/<abi>/} entries. */
    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getNativeLibraryDirectories();

    @Input
    public abstract Property<Boolean> getRequireNative16KbAlignment();

    @OutputFile
    public abstract RegularFileProperty getOutputJar();

    /** Lists every packaged native library with its ABI, size, digest and dependencies. */
    @OutputFile
    public abstract RegularFileProperty getNativeReportFile();

    @TaskAction
    public void dex() throws IOException {
        if (!getPluginMode().get()) {
            throw new GradleException(
                    "x2c<Variant>DexJar requires x2c.pluginMode=true. "
                            + "Normal integration mode must publish and consume the AAR.");
        }
        List<NativeLibraryVerifier.Library> nativeLibraries;
        try {
            dev.x2c.compiler.DesugaringBoundaryVerifier.verify(
                    getInputJar().get().getAsFile(),
                    getClasspath().getFiles(),
                    getBootClasspath().getFiles());
            nativeLibraries = NativeLibraryVerifier.collect(
                    getNativeLibraryDirectories().getFiles(),
                    getRequireNative16KbAlignment().get());
            NativeLibraryVerifier.requireLibrariesForNativeMethods(
                    getInputJar().get().getAsFile(), nativeLibraries);
        } catch (dev.x2c.compiler.ResourceCompilationException error) {
            throw new GradleException(error.getMessage(), error);
        }
        Path work = getTemporaryDir().toPath().resolve("d8-output");
        if (Files.exists(work)) {
            try (Stream<Path> paths = Files.walk(work)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.delete(path);
                    } catch (IOException error) {
                        throw new GradleException("Cannot clean D8 work directory", error);
                    }
                });
            }
        }
        Files.createDirectories(work);

        List<String> arguments = new ArrayList<String>();
        // Not the d8 script: it runs whatever "java" is on PATH, while findD8() selected an
        // implementation for the JVM running Gradle.
        arguments.add(new File(System.getProperty("java.home"),
                isWindows() ? "bin/java.exe" : "bin/java").getAbsolutePath());
        arguments.add("-cp");
        arguments.add(getD8ImplementationJar().get().getAsFile().getAbsolutePath());
        arguments.add("com.android.tools.r8.D8");
        arguments.add("--release");
        arguments.add("--min-api");
        arguments.add(String.valueOf(getMinApi().get()));
        for (File bootFile : getBootClasspath().getFiles()) {
            arguments.add("--lib");
            arguments.add(bootFile.getAbsolutePath());
        }
        arguments.add("--output");
        arguments.add(work.toAbsolutePath().toString());
        arguments.add(getInputJar().get().getAsFile().getAbsolutePath());
        runD8(arguments);

        Path dex = work.resolve("classes.dex");
        if (!Files.isRegularFile(dex)) {
            throw new GradleException("D8 did not produce classes.dex");
        }
        File output = getOutputJar().get().getAsFile();
        Files.createDirectories(output.toPath().getParent());
        try (JarOutputStream jar = new JarOutputStream(new BufferedOutputStream(new FileOutputStream(output)))) {
            // One DEX file holds 65536 method references; D8 continues in classes2.dex and so on,
            // which DexClassLoader reads from the same JAR.
            for (int index = 1; Files.isRegularFile(dex); index++) {
                JarEntry entry = new JarEntry(dex.getFileName().toString());
                entry.setTime(0L);
                jar.putNextEntry(entry);
                Files.copy(dex, jar);
                jar.closeEntry();
                dex = work.resolve("classes" + (index + 1) + ".dex");
            }
            // The host extracts these for its process ABI; the payload digest covers them.
            for (NativeLibraryVerifier.Library library : nativeLibraries) {
                JarEntry nativeEntry = new JarEntry(library.entryName());
                nativeEntry.setTime(0L);
                jar.putNextEntry(nativeEntry);
                Files.copy(library.file.toPath(), jar);
                jar.closeEntry();
            }
        }
        writeNativeReport(nativeLibraries);
    }

    private void writeNativeReport(List<NativeLibraryVerifier.Library> libraries)
            throws IOException {
        List<Map<String, Object>> entries = new ArrayList<Map<String, Object>>();
        for (NativeLibraryVerifier.Library library : libraries) {
            Map<String, Object> entry = new LinkedHashMap<String, Object>();
            entry.put("abi", library.abi);
            entry.put("name", library.name);
            entry.put("size", library.size);
            entry.put("sha256", library.sha256);
            entry.put("loadAlignment", library.loadAlignment);
            entry.put("needed", library.needed);
            entries.add(entry);
        }
        Map<String, Object> report = new LinkedHashMap<String, Object>();
        report.put("nativeLibraries", entries);
        File file = getNativeReportFile().get().getAsFile();
        Files.createDirectories(file.toPath().getParent());
        Files.write(file.toPath(), (new GsonBuilder().setPrettyPrinting().create().toJson(report)
                + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static void runD8(List<String> arguments) throws IOException {
        // Inherited output of a Gradle daemon never reaches the user's console.
        Process process = new ProcessBuilder(arguments).redirectErrorStream(true).start();
        process.getOutputStream().close();
        java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
        try (InputStream output = process.getInputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = output.read(buffer)) >= 0) captured.write(buffer, 0, count);
        }
        String messages = new String(captured.toByteArray(), StandardCharsets.UTF_8).trim();
        try {
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new GradleException("D8 failed with exit code " + exitCode
                        + (messages.isEmpty() ? "" : ":\n" + messages));
            }
            if (!messages.isEmpty()) {
                org.gradle.api.logging.Logging.getLogger(DexJarTask.class).info(messages);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new GradleException("Interrupted while waiting for D8", error);
        }
    }

    public static File findD8(File sdkDirectory) {
        File buildTools = new File(sdkDirectory, "build-tools");
        File[] versions = buildTools.listFiles(File::isDirectory);
        if (versions == null) {
            throw new GradleException("Android SDK has no build-tools directory: " + sdkDirectory);
        }
        java.util.Arrays.sort(versions, Comparator.comparing(File::getName).reversed());
        for (File version : versions) {
            File executable = new File(version, isWindows() ? "d8.bat" : "d8");
            File implementation = new File(version, "lib/d8.jar");
            if (executable.isFile() && isCompatibleWithCurrentJava(implementation)) {
                return executable;
            }
        }
        throw new GradleException(
                "Cannot find a D8 installation compatible with Java "
                        + System.getProperty("java.specification.version")
                        + " in Android SDK: " + sdkDirectory);
    }

    private static boolean isCompatibleWithCurrentJava(File implementation) {
        if (!implementation.isFile()) {
            return false;
        }
        try (JarFile jar = new JarFile(implementation)) {
            JarEntry d8Class = jar.getJarEntry("com/android/tools/r8/D8.class");
            if (d8Class == null) {
                return false;
            }
            try (InputStream input = jar.getInputStream(d8Class);
                    DataInputStream data = new DataInputStream(input)) {
                if (data.readInt() != 0xCAFEBABE) {
                    return false;
                }
                data.readUnsignedShort();
                int requiredClassVersion = data.readUnsignedShort();
                int currentClassVersion = (int) Double.parseDouble(
                        System.getProperty("java.class.version"));
                return requiredClassVersion <= currentClassVersion;
            }
        } catch (IOException | NumberFormatException ignored) {
            return false;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win");
    }
}
