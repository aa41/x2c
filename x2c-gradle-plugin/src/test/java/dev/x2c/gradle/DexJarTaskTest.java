package dev.x2c.gradle;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;
import org.gradle.api.GradleException;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

public final class DexJarTaskTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private DexJarTask task;
    private File input;

    @Before public void createTask() throws Exception {
        File sdk = new File(System.getProperty("user.home"), "Library/Android/sdk");
        for (String variable : new String[] {"ANDROID_HOME", "ANDROID_SDK_ROOT"}) {
            if (System.getenv(variable) != null) sdk = new File(System.getenv(variable));
        }
        Assume.assumeTrue("Android SDK not found", new File(sdk, "build-tools").isDirectory());
        File d8 = DexJarTask.findD8(sdk);
        input = temporary.newFile("input.jar");
        task = ProjectBuilder.builder().withProjectDir(temporary.newFolder("project")).build()
                .getTasks().create("dex", DexJarTask.class);
        task.getInputJar().set(input);
        task.getD8Executable().set(d8);
        task.getD8ImplementationJar().set(new File(d8.getParentFile(), "lib/d8.jar"));
        task.getMinApi().set(21);
        task.getPluginMode().set(true);
        task.getRequireNative16KbAlignment().set(true);
        task.getOutputJar().set(temporary.getRoot().toPath().resolve("out.jar").toFile());
        task.getNativeReportFile().set(temporary.getRoot().toPath().resolve("native.json").toFile());
    }

    @Test public void payloadsAbove64KMethodsKeepEveryClass() throws Exception {
        writeInput(new byte[][] {type("a/A", 35000), type("a/B", 35000)});
        task.dex();
        try (JarFile output = new JarFile(task.getOutputJar().get().getAsFile())) {
            List<String> names = Collections.list(output.entries()).stream()
                    .map(JarEntry::getName).collect(Collectors.toList());
            assertEquals(Arrays.asList("classes.dex", "classes2.dex"), names);
        }
    }

    @Test public void d8ErrorsReachTheUser() throws Exception {
        // Two definitions of one type are rejected by D8 itself.
        writeInput(new byte[][] {type("a/A", 1), type("a/A", 2)});
        try {
            task.dex();
        } catch (GradleException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("a.A"));
            return;
        }
        throw new AssertionError("D8 accepted a duplicate class");
    }

    private void writeInput(byte[][] classes) throws Exception {
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(input.toPath()))) {
            for (int index = 0; index < classes.length; index++) {
                jar.putNextEntry(new JarEntry("a/" + (char) ('A' + index) + ".class"));
                jar.write(classes[index]);
                jar.closeEntry();
            }
        }
    }

    private static byte[] type(String name, int methods) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        for (int index = 0; index < methods; index++) {
            MethodVisitor method = writer.visitMethod(
                    Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "m" + index, "()V", null, null);
            method.visitCode();
            method.visitInsn(Opcodes.RETURN);
            method.visitMaxs(0, 0);
            method.visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }
}
