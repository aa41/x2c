package dev.x2c.compiler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

public final class ResourceNameVerifierTest {
    private static final String RES = "dev/x2c/runtime/X2cResources";
    private static final String STRING = "Ljava/lang/String;";

    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test public void declaredNamesPass() throws Exception {
        ResourceNameVerifier.Report report = verify(code -> {
            get(code, "getString", "title", "(" + STRING + "[Ljava/lang/Object;)" + STRING, true);
            get(code, "layout", "home", "(" + STRING + ")I", false);
        });
        assertTrue(report.unverified().isEmpty());
    }

    @Test public void misspelledPluginOnlyNamesFailWithLocationAndSuggestion() throws Exception {
        String message = failure(code -> {
            Label line = new Label();
            code.visitLabel(line);
            code.visitLineNumber(42, line);
            get(code, "layout", "hmoe", "(" + STRING + ")I", false);
        });
        assertTrue(message, message.contains("@layout/hmoe used in sample.Page.show:42"));
        assertTrue(message, message.contains("did you mean \"home\"?"));
        assertTrue(failure(code -> get(code, "id", "nope", "(" + STRING + ")I", false))
                .contains("@id/nope"));
        // An XML drawable is declared, but only bitmaps are registered as X2C images.
        assertTrue(failure(code -> get(code, "image", "shape",
                "(" + STRING + ")Ldev/x2c/runtime/ImageAsset;", false)).contains("@image/shape"));
        verify(code -> get(code, "image", "hero",
                "(" + STRING + ")Ldev/x2c/runtime/ImageAsset;", false));
    }

    @Test public void hostNamesAreUnverifiedWithoutAListAndCheckedAgainstEveryList()
            throws Exception {
        Consumer<MethodVisitor> body = code ->
                get(code, "getColor", "brand", "(" + STRING + ")I", false);
        assertEquals(Collections.singletonList("color/brand"), verify(body).unverified());

        File current = host("new.txt", "int color brand 0x7f010001\nint[] styleable X { 0x1 }\n");
        File old = host("old.txt", "int color other 0x7f010001\n");
        assertTrue(verify(body, Collections.singletonList(current)).unverified().isEmpty());
        String message = failure(body, Arrays.asList(current, old), "");
        assertTrue(message, message.contains("@color/brand"));
        assertTrue(message, message.contains("old.txt"));
        assertFalse(message, message.contains("new.txt"));
        // The documented exception list.
        verify(body, Collections.singletonList(old), Collections.singletonList("color/brand"));
    }

    @Test public void hostNamesInferredFromLayoutsAreCheckedToo() throws Exception {
        File host = host("host.txt", "string app_name\n");
        ResourceNameVerifier.Names names = names(Collections.singletonMap(
                "string", (Collection<String>) Arrays.asList("app_name", "removed")));
        try {
            ResourceNameVerifier.verify(classes(code -> {}), names,
                    Collections.singletonList(host), Collections.<String>emptyList());
        } catch (ResourceCompilationException expected) {
            assertTrue(expected.getMessage().contains("@string/removed used in layout XML"));
            assertFalse(expected.getMessage().contains("app_name"));
            return;
        }
        fail("A host resource missing from the host must fail the build");
    }

    @Test public void probedNamesAreOptional() throws Exception {
        verify(code -> {
            code.visitVarInsn(Opcodes.ALOAD, 0);
            code.visitLdcInsn("beta_page");
            code.visitLdcInsn("layout");
            code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RES, "hasResource",
                    "(" + STRING + STRING + ")Z", false);
            code.visitInsn(Opcodes.POP);
            get(code, "layout", "beta_page", "(" + STRING + ")I", false);
        });
    }

    @Test public void constantsAreFollowedThroughLocalsAndBranches() throws Exception {
        String message = failure(code -> {
            Label otherwise = new Label();
            Label done = new Label();
            code.visitVarInsn(Opcodes.ALOAD, 0);
            code.visitJumpInsn(Opcodes.IFNULL, otherwise);
            code.visitLdcInsn("home");
            code.visitJumpInsn(Opcodes.GOTO, done);
            code.visitLabel(otherwise);
            code.visitLdcInsn("home_wide");
            code.visitLabel(done);
            code.visitVarInsn(Opcodes.ASTORE, 2);
            code.visitVarInsn(Opcodes.ALOAD, 0);
            code.visitVarInsn(Opcodes.ALOAD, 2);
            code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RES, "layout", "(" + STRING + ")I", false);
            code.visitInsn(Opcodes.POP);
        });
        assertTrue(message, message.contains("@layout/home_wide"));
    }

    @Test public void computedNamesAreCountedInsteadOfGuessed() throws Exception {
        ResourceNameVerifier.Report report = verify(code -> {
            code.visitVarInsn(Opcodes.ALOAD, 0);
            code.visitVarInsn(Opcodes.ALOAD, 1);
            code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RES, "layout", "(" + STRING + ")I", false);
            code.visitInsn(Opcodes.POP);
        });
        assertEquals(1, report.dynamicLookups);
    }

    @Test public void onlyLookupsOnAHostHandleMayAddressHostLayouts() throws Exception {
        Consumer<MethodVisitor> body = code -> {
            hostHandle(code);
            code.visitLdcInsn("host_page");
            code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RES, "layout", "(" + STRING + ")I", false);
            code.visitInsn(Opcodes.POP);
        };
        assertEquals(Collections.singletonList("layout/host_page"), verify(body).unverified());
        assertTrue(failure(body, Collections.singletonList(host("h.txt", "layout main\n")), "")
                .contains("@layout/host_page"));

        // A host handle elsewhere in the plugin must not relax its own lookups.
        String message = failure(code -> {
            body.accept(code);
            get(code, "layout", "hmoe", "(" + STRING + ")I", false);
        });
        assertTrue(message, message.contains("@layout/hmoe"));
        assertFalse(message, message.contains("host_page"));
    }

    @Test public void hostHandlesAreFollowedThroughFields() throws Exception {
        Consumer<MethodVisitor> read = code -> {
            code.visitFieldInsn(Opcodes.GETSTATIC, "sample/Page", "host", "L" + RES + ";");
            code.visitLdcInsn("host_page");
            code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RES, "layout", "(" + STRING + ")I", false);
            code.visitInsn(Opcodes.POP);
        };
        failure(read);
        assertEquals(1, verify(code -> {
            read.accept(code);
            hostHandle(code);
            code.visitFieldInsn(Opcodes.PUTSTATIC, "sample/Page", "host", "L" + RES + ";");
        }).unverified().size());
    }

    @Test public void unverifiedNamesResemblingADeclaredOneAreFlagged() throws Exception {
        ResourceNameVerifier.Report report = verify(code -> get(code, "getText", "titel",
                "(" + STRING + ")Ljava/lang/CharSequence;", false));
        assertEquals(1, report.likelyTypos().size());
        assertTrue(report.likelyTypos().toString().contains("did you mean \"title\"?"));
    }

    private static void hostHandle(MethodVisitor code) {
        code.visitInsn(Opcodes.ACONST_NULL);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, "dev/x2c/runtime/X2C", "resources",
                "(Landroid/content/Context;)L" + RES + ";", false);
    }

    @Test public void malformedHostListsFail() throws Exception {
        for (String content : new String[] {"", "# only a comment\n", "garbage\n"}) {
            failure(code -> {}, Collections.singletonList(host("bad.txt", content)), "");
        }
    }

    private static void get(
            MethodVisitor code, String method, String name, String descriptor, boolean varargs) {
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitLdcInsn(name);
        if (varargs) code.visitInsn(Opcodes.ACONST_NULL);
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RES, method, descriptor, false);
        code.visitInsn(Opcodes.POP);
    }

    private File host(String name, String content) throws Exception {
        File file = new File(folder.getRoot(), name);
        Files.write(file.toPath(), content.getBytes("UTF-8"));
        return file;
    }

    private ResourceNameVerifier.Names names(Map<String, Collection<String>> layoutHostResources)
            throws Exception {
        Map<String, Collection<String>> declared = new HashMap<String, Collection<String>>();
        declared.put("string", Collections.singletonList("title"));
        declared.put("layout", Collections.singletonList("home"));
        declared.put("id", Collections.singletonList("root"));
        declared.put("drawable", Arrays.asList("hero", "shape"));
        // Round trip through the file the two Gradle tasks exchange.
        return ResourceNameVerifier.Names.read(host("names.json", ResourceNameVerifier.Names.toJson(
                declared, Collections.singletonList("hero"), layoutHostResources)));
    }

    private ResourceNameVerifier.Report verify(Consumer<MethodVisitor> body) throws Exception {
        return verify(body, Collections.<File>emptyList());
    }

    private ResourceNameVerifier.Report verify(Consumer<MethodVisitor> body, Collection<File> hosts)
            throws Exception {
        return verify(body, hosts, Collections.<String>emptyList());
    }

    private ResourceNameVerifier.Report verify(
            Consumer<MethodVisitor> body, Collection<File> hosts, Collection<String> ignored)
            throws Exception {
        return ResourceNameVerifier.verify(classes(body),
                names(Collections.<String, Collection<String>>emptyMap()), hosts, ignored);
    }

    private String failure(Consumer<MethodVisitor> body) throws Exception {
        return failure(body, Collections.<File>emptyList(), "do not exist");
    }

    private String failure(Consumer<MethodVisitor> body, Collection<File> hosts, String expected)
            throws Exception {
        try {
            verify(body, hosts);
        } catch (ResourceCompilationException error) {
            assertTrue(error.getMessage(), error.getMessage().contains(expected));
            return error.getMessage();
        }
        throw new AssertionError("Expected the build to fail");
    }

    /** {@code static void show(X2cResources resources, String computed)} with the given body. */
    private static Map<String, byte[]> classes(Consumer<MethodVisitor> body) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC, "sample/Page", null, "java/lang/Object", null);
        MethodVisitor code = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "show",
                "(L" + RES + ";" + STRING + ")V", null, null);
        code.visitCode();
        body.accept(code);
        code.visitInsn(Opcodes.RETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        writer.visitEnd();
        return Collections.singletonMap("sample/Page.class", writer.toByteArray());
    }
}
