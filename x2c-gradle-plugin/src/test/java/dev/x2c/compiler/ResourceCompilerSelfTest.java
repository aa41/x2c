package dev.x2c.compiler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.tools.ToolProvider;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Resource compiler tests: parsing, code generation, fail-closed rejections and compilation. */
public final class ResourceCompilerSelfTest {
  private Path temporaryDirectory;

  @Before
  public void createTemporaryDirectory() throws IOException {
    temporaryDirectory = Files.createTempDirectory("x2c-compiler-test-");
  }

  @After
  public void deleteTemporaryDirectory() throws IOException {
    deleteTree(temporaryDirectory);
  }

  @Test
  public void compilesValuesShapeAndLayoutDeterministically() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/content.xml"),
        """
        <resources>
            <string name="title">Hello</string>
            <color name="accent">#0F9D58</color>
            <dimen name="space">8dp</dimen>
        </resources>
        """);
    write(
        res.resolve("drawable/panel.xml"),
        """
        <shape xmlns:android="http://schemas.android.com/apk/res/android">
            <solid android:color="@color/accent" />
            <corners android:radius="@dimen/space" />
        </shape>
        """);
    write(
        res.resolve("layout/content.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent"
            android:background="@drawable/panel"
            android:orientation="vertical">
            <TextView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="@string/title"
                android:textColor="@color/accent" />
        </LinearLayout>
        """);

    Path first = temporaryDirectory.resolve("first");
    Path second = temporaryDirectory.resolve("second");
    new ResourceCompiler()
        .compile(
            List.of(res.toFile()),
            "sample.generated",
            "sample",
            null,
            null,
            21,
            true,
            first.resolve("src").toFile(),
            first.resolve("report").toFile());
    new ResourceCompiler()
        .compile(
            List.of(res.toFile()),
            "sample.generated",
            "sample",
            null,
            null,
            21,
            true,
            second.resolve("src").toFile(),
            second.resolve("report").toFile());

    assertEquals(treeDigest(first), treeDigest(second));
    String layout = Files.readString(first.resolve("src/sample/generated/X2cLayouts.java"));
    assertContains(layout, "X2cModule.provider().getString(\"title\")");
    assertContains(layout, "X2cModule.provider().getDrawable(context, \"panel\")");
    assertFalse(
        layout.contains("private static int dp("),
        "Generated layouts must not contain unused helpers");
    assertContains(Files.readString(first.resolve("report/report.json")), "\"unsupported=0\"");
    assertGeneratedSourcesCompile(first.resolve("src"));
  }

  @Test
  public void decodesAndroidTextEscapes() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/strings.xml"),
        """
        <resources>
            <string name="escaped">first\\nsecond\\tpath\\\\tail</string>
        </resources>
        """);
    write(
        res.resolve("layout/screen.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <TextView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="alpha\\nbeta" />
        </FrameLayout>
        """);

    compile(res, null);
    Path generated = temporaryDirectory.resolve("generated/sample/generated");
    assertContains(
        Files.readString(generated.resolve("X2cValues.java")),
        "public static final String escaped = \"first\\nsecond\\tpath\\\\tail\";");
    assertContains(
        Files.readString(generated.resolve("X2cLayouts.java")), ".setText(\"alpha\\nbeta\");");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void rejectsUnknownAndroidTextEscape() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/screen.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <TextView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="bad\\x" />
        </FrameLayout>
        """);
    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(),
        "Unsupported Android text escape sequence: \\x");
  }

  @Test
  public void processesStringWhitespaceAndQuotesLikeAapt2() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/strings.xml"),
        """
        <resources>
            <string name="collapsed">
                Hello
                   world\t again   </string>
            <string name="quoted">"  keep  spaces "</string>
            <string name="mixed">a "  b" c</string>
            <string name="escaped_apostrophe">Don\\'t</string>
            <string name="quoted_apostrophe">"Don't"</string>
            <string name="escaped_space">\\u0020lead\\u0020</string>
            <string name="escaped_newline">  one\\n  two  </string>
            <string-array name="items">
                <item>  first   item </item>
                <item>"  second"</item>
            </string-array>
            <plurals name="count">
                <item quantity="other">  %d   items </item>
            </plurals>
        </resources>
        """);
    compile(res, null);
    String values =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cValues.java"));
    assertContains(values, "String collapsed = \"Hello world again\";");
    assertContains(values, "String quoted = \"  keep  spaces \";");
    assertContains(values, "String mixed = \"a   b c\";");
    assertContains(values, "String escaped_apostrophe = \"Don't\";");
    assertContains(values, "String quoted_apostrophe = \"Don't\";");
    assertContains(values, "String escaped_space = \" lead \";");
    assertContains(values, "String escaped_newline = \"one\\n two\";");
    assertContains(values, "\"first item\"");
    assertContains(values, "\"  second\"");
    assertContains(values, "\"%d items\"");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void rejectsUnescapedApostrophe() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/strings.xml"),
        """
        <resources>
            <string name="bad">Don't</string>
        </resources>
        """);
    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(), "Unescaped apostrophe");
  }

  @Test
  public void detectsFullFormatterSyntax() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/strings.xml"),
        """
        <resources>
            <string name="precision">Price: %.2f</string>
            <string name="grouping">Total %,d</string>
            <string name="width">[%5s]</string>
            <string name="left">[%-3d]</string>
            <string name="positional">%1$s and %2$.1f</string>
            <string name="multiline">line\\n%s</string>
            <string name="date">%tY</string>
            <string name="percent">100%%</string>
            <string name="plain">50 percent</string>
        </resources>
        """);
    // Normal mode formats through Android Resources.
    compile(res, null);
    String values =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cValues.java"));
    for (String name :
        List.of("precision", "grouping", "width", "left", "positional", "multiline", "date",
            "percent")) {
      assertContains(values, "public static String format_" + name + "(Object... args)");
    }
    assertNotContains(values, "format_plain");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void emitsInputTypeClassBits() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/screen.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <EditText
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:inputType="textMultiLine" />
            <EditText
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:inputType="numberDecimal|numberSigned" />
        </LinearLayout>
        """);
    compile(res, null);
    String layouts =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(layouts, "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE");
    assertContains(layouts, "InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL");
    assertContains(layouts, "InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void appliesBackgroundBeforePadding() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("drawable/padded.xml"),
        """
        <shape xmlns:android="http://schemas.android.com/apk/res/android">
            <solid android:color="#FF000000" />
            <padding android:left="9dp" android:top="9dp" android:right="9dp" android:bottom="9dp" />
        </shape>
        """);
    write(
        res.resolve("layout/screen.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent"
            android:background="@drawable/padded"
            android:padding="0dp" />
        """);
    compile(res, null);
    String layouts =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertBefore(layouts, "view0.setBackground(", "view0.setPadding(");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void followsAndroidPaddingPrecedence() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/screen.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <View
                android:layout_width="1px"
                android:layout_height="1px"
                android:padding="8px"
                android:paddingTop="1px" />
            <Button
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:paddingTop="4px" />
            <View
                android:layout_width="1px"
                android:layout_height="1px"
                android:padding="8px"
                android:paddingStart="2px" />
        </LinearLayout>
        """);
    compile(res, null);
    String layouts =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    // `padding` beats the absolute individual sides.
    assertContains(
        layouts,
        "view1.setPadding(px(8.0f), px(8.0f), px(8.0f), px(8.0f));");
    // Undeclared sides keep the widget/background padding instead of being reset to 0.
    assertContains(
        layouts,
        "view2.setPadding(view2.getPaddingLeft(), px(4.0f), view2.getPaddingRight(),"
            + " view2.getPaddingBottom());");
    // paddingStart still overrides the horizontal start side.
    assertContains(
        layouts,
        "view3.setPaddingRelative(px(2.0f), view3.getPaddingTop(), view3.getPaddingEnd(),"
            + " view3.getPaddingBottom());");
    assertBefore(layouts, "view3.setPadding(", "view3.setPaddingRelative(");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void followsAndroidMarginPrecedence() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/dimens.xml"),
        """
        <resources>
            <dimen name="gap">6px</dimen>
        </resources>
        """);
    write(
        res.resolve("layout/screen.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <View
                android:layout_width="1px"
                android:layout_height="1px"
                android:layout_margin="8px"
                android:layout_marginTop="1px"
                android:layout_marginStart="2px" />
            <View
                android:layout_width="1px"
                android:layout_height="1px"
                android:layout_margin="-4px"
                android:layout_marginTop="3px" />
            <View
                android:layout_width="1px"
                android:layout_height="1px"
                android:layout_margin="@dimen/gap"
                android:layout_marginBottom="5px" />
        </LinearLayout>
        """);
    compile(res, null);
    String layouts =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    // A non-negative layout_margin wins over every individual margin, including start/end.
    assertContains(
        layouts,
        "view1Params.setMargins(px(8.0f), px(8.0f), px(8.0f),"
            + " px(8.0f));");
    assertNotContains(layouts, "view1Params.setMarginStart(");
    // A negative layout_margin is ignored, like MarginLayoutParams(Context, AttributeSet).
    assertContains(
        layouts,
        "view2Params.setMargins(px(0.0f), px(3.0f), px(0.0f),"
            + " px(0.0f));");
    // References are resolved at runtime and keep the same precedence.
    assertContains(layouts, "int view3ParamsMargin = ");
    assertContains(layouts, "if (view3ParamsMargin >= 0) {");
    assertContains(layouts, "} else {");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void rollsBackPartialModuleRegistration() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/screen.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent" />
        """);
    for (boolean pluginMode : new boolean[] {true, false}) {
      deleteTree(temporaryDirectory.resolve("generated"));
      compile(res, null, null, pluginMode);
      String module =
          Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cModule.java"));
      assertBefore(module, "X2C.registerResourceProvider(NAME, created);", "registered = true;");
      assertBefore(module, "registered = true;", "X2C.registerLayout(NAME, \"screen\"");
      assertBefore(
          module, "X2C.registerLayout(NAME, \"screen\"", "catch (RuntimeException | Error failure)");
      assertContains(module, "if (registered) X2C.unregisterModule(NAME);");
      assertBefore(module, "throw failure;", "initialized = true;");
      assertGeneratedSourcesCompile();
    }
  }

  /**
   * Compiles every generated source together with the x2c-runtime sources against android.jar,
   * so emitted Java is verified by javac rather than only by string assertions.
   */
  private void assertGeneratedSourcesCompile() throws Exception {
    assertGeneratedSourcesCompile(temporaryDirectory.resolve("generated"));
  }

  private void assertGeneratedSourcesCompile(Path generatedRoot) throws Exception {
    Path androidJar = androidJar();
    if (androidJar == null) {
      System.out.println("  (skipped generated-source compilation: Android SDK not found)");
      return;
    }
    List<Path> sources = new java.util.ArrayList<>();
    try (var paths = Files.walk(generatedRoot)) {
      paths.filter(path -> path.toString().endsWith(".java")).sorted().forEach(sources::add);
    }
    for (String module : List.of("x2c-runtime", "x2c-plugin-api")) {
      try (var paths = Files.walk(moduleSourceRoot(module))) {
        paths.filter(path -> path.toString().endsWith(".java")).sorted().forEach(sources::add);
      }
    }
    Path classes = temporaryDirectory.resolve("generated-classes");
    Files.createDirectories(classes);
    List<String> arguments = new java.util.ArrayList<>(List.of(
        "-d", classes.toString(),
        "--release", "8",
        "-classpath", androidJar.toString(),
        "-proc:none", "-nowarn", "-Xlint:none", "-encoding", "UTF-8"));
    for (Path source : sources) arguments.add(source.toString());
    var compiler = ToolProvider.getSystemJavaCompiler();
    if (compiler == null) throw new AssertionError("Tests require a JDK Java compiler");
    var errors = new java.io.ByteArrayOutputStream();
    int result = compiler.run(null, null, errors, arguments.toArray(new String[0]));
    if (result != 0) {
      throw new AssertionError(
          "Generated sources do not compile:\n" + errors.toString(StandardCharsets.UTF_8));
    }
  }

  private static Path moduleSourceRoot(String module) {
    for (Path candidate :
        List.of(
            Path.of("..", module, "src/main/java"), Path.of(module, "src/main/java"))) {
      if (Files.isDirectory(candidate)) return candidate.toAbsolutePath().normalize();
    }
    throw new AssertionError("Cannot locate " + module + " sources from " + Path.of("").toAbsolutePath());
  }

  private static Path androidJar() throws IOException {
    List<Path> roots = new java.util.ArrayList<>();
    for (String variable : List.of("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
      String value = System.getenv(variable);
      if (value != null && !value.isBlank()) roots.add(Path.of(value));
    }
    for (Path properties :
        List.of(Path.of("../local.properties"), Path.of("local.properties"))) {
      if (!Files.isRegularFile(properties)) continue;
      var loaded = new java.util.Properties();
      try (var input = Files.newInputStream(properties)) {
        loaded.load(input);
      }
      String sdk = loaded.getProperty("sdk.dir");
      if (sdk != null && !sdk.isBlank()) roots.add(Path.of(sdk));
    }
    roots.add(Path.of(System.getProperty("user.home"), "Library/Android/sdk"));
    roots.add(Path.of(System.getProperty("user.home"), "Android/Sdk"));
    for (Path root : roots) {
      Path platforms = root.resolve("platforms");
      if (!Files.isDirectory(platforms)) continue;
      try (var entries = Files.list(platforms)) {
        Path best =
            entries
                .filter(path -> path.getFileName().toString().matches("android-\\d+"))
                .filter(path -> Files.isRegularFile(path.resolve("android.jar")))
                .max(
                    Comparator.comparingInt(
                        path -> Integer.parseInt(path.getFileName().toString().substring(8))))
                .orElse(null);
        if (best != null) return best.resolve("android.jar");
      }
    }
    return null;
  }

  @Test
  public void generatesStableSyntheticIdsAndR2() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/ids.xml"),
        """
        <resources><item type="id" name="declared_anchor" /></resources>
        """);
    write(
        res.resolve("layout/content.xml"),
        """
        <RelativeLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:id="@+id/root"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <TextView
                android:id="@id/declared_anchor"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content" />
            <TextView
                android:id="@+id/later"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:layout_below="@id/declared_anchor" />
            <View
                android:id="@android:id/content"
                android:layout_width="1dp"
                android:layout_height="1dp" />
        </RelativeLayout>
        """);
    compile(res, null);

    String r2 = Files.readString(temporaryDirectory.resolve("generated/sample/generated/R2.java"));
    String layout =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(r2, "public static final int declared_anchor = 0x70");
    assertContains(r2, "public static final int later = 0x70");
    assertContains(r2, "public static final int content = 0x7E");
    assertContains(layout, ".setId(R2.id.declared_anchor)");
    assertContains(layout, ".addRule(RelativeLayout.BELOW, R2.id.declared_anchor)");
    assertContains(layout, ".setId(android.R.id.content)");
    assertFalse(
        Files.exists(temporaryDirectory.resolve("generated/sample/generated/X2cIds.java")),
        "X2cIds.java should not duplicate the canonical R2 namespace");
  }

  @Test
  public void namespacesSyntheticViewIdsForAndroidApis() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/ids.xml"),
        """
        <resources><item type="id" name="runtime_state" /></resources>
        """);
    write(
        res.resolve("layout/content.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <View
                android:id="@id/runtime_state"
                android:layout_width="1dp"
                android:layout_height="1dp" />
        </FrameLayout>
        """);
    compile(res, null);

    String firstSource =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/R2.java"));
    int first = generatedIntConstant(firstSource, "runtime_state");
    assertTrue(
        (first >>> 24) == 0x70,
        "Plugin View IDs must use the 0x70 package byte accepted by keyed View tags");

    Path otherSource = temporaryDirectory.resolve("other-generated");
    new ResourceCompiler()
        .compile(
            List.of(res.toFile()),
            "other.generated",
            "other",
            null,
            null,
            21,
            true,
            otherSource.toFile(),
            temporaryDirectory.resolve("other-report").toFile());
    int other =
        generatedIntConstant(
            Files.readString(otherSource.resolve("other/generated/R2.java")), "runtime_state");
    assertTrue((other >>> 24) == 0x70, "Every plugin module must use the View ID namespace");
    assertTrue(
        first != other,
        "The generated package must participate in cross-module synthetic ID allocation");
  }

  @Test
  public void generatesMultipleLayoutsAndModuleRegistry() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    for (String name : List.of("activity_main", "dialog_account", "row_profile")) {
      write(
          res.resolve("layout/" + name + ".xml"),
          """
          <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
              android:layout_width="match_parent"
              android:layout_height="wrap_content" />
          """);
    }
    compile(res, null);

    Path generated = temporaryDirectory.resolve("generated/sample/generated");
    String layouts = Files.readString(generated.resolve("X2cLayouts.java"));
    String r2 = Files.readString(generated.resolve("R2.java"));
    String module = Files.readString(generated.resolve("X2cModule.java"));
    String provider = Files.readString(generated.resolve("X2cResourceProviderImpl.java"));
    for (String name : List.of("activity_main", "dialog_account", "row_profile")) {
      assertContains(layouts, "public static View " + name + "(Context context)");
      assertContains(
          layouts, "public static View " + name + "(Context context, ViewGroup parent)");
      assertContains(r2, "public static final int " + name + " = 0x7E");
      assertContains(module, "X2C.registerLayout(NAME, \"" + name + "\", R2.layout." + name);
      assertContains(module, "return X2cLayouts." + name + "(factoryContext)");
      assertContains(
          module, "return X2cLayouts." + name + "(factoryContext, parent)");
      assertContains(provider, "case \"" + name + "\": return R2.layout." + name);
    }
    assertContains(module, "X2cResourceProvider created = X2C.createPluginResourceProvider(");
    assertContains(module, "context, new X2cResourceProviderImpl())");
    assertContains(module, "private static volatile X2cResourceProvider provider");
    assertContains(module, "static X2cResourceProvider provider()");
    assertContains(module, "X2C.registerResourceProvider(NAME, created)");
    assertContains(module, "X2C.requireInitialized(context)");
    assertFalse(
        module.contains("X2C.init(context)"),
        "Generated modules must not repeat process-wide host initialization");
    assertFalse(
        Files.exists(generated.resolve("X2C.java")),
        "The generated X2C facade duplicates the host-owned runtime API");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void generatesAutomaticModuleBootstrap() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/screen.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent" />
        """);
    new ResourceCompiler()
        .compile(
            List.of(res.toFile()),
            "sample.internal.generated",
            "sample.business",
            null,
            null,
            21,
            true,
            temporaryDirectory.resolve("generated").toFile(),
            temporaryDirectory.resolve("report").toFile());

    Path bootstrap =
        temporaryDirectory.resolve("generated/sample/business/x2c/X2cModuleBootstrap.java");
    assertTrue(Files.isRegularFile(bootstrap), "The Android namespace bootstrap must be generated");
    String source = Files.readString(bootstrap);
    assertContains(source, "package sample.business.x2c;");
    assertContains(source, "sample.internal.generated.X2cModule.init(context)");
    assertContains(source, "return sample.internal.generated.X2cModule.NAME");
  }

  @Test
  public void omitsGeneratedFacadeAndEmptyHelpers() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/screen.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="wrap_content">
            <TextView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="literal" />
        </LinearLayout>
        """);
    compile(res, null);

    Path generated = temporaryDirectory.resolve("generated/sample/generated");
    for (String required :
        List.of("R2.java", "X2cLayouts.java", "X2cModule.java", "X2cResourceProviderImpl.java")) {
      assertTrue(Files.isRegularFile(generated.resolve(required)), required + " must be generated");
    }
    for (String unnecessary :
        List.of(
            "X2C.java",
            "X2cValues.java",
            "X2cColorStateLists.java",
            "X2cDrawables.java",
            "X2cImages.java")) {
      assertFalse(
          Files.exists(generated.resolve(unnecessary)),
          unnecessary + " must not be emitted when it has no content");
    }
    assertFalse(
        Files.readString(generated.resolve("X2cModule.java")).contains("X2cImages.register()"),
        "Modules without CDN images must not reference an image bridge");
  }

  @Test
  public void generatesCompletePluginR2Namespace() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/resources.xml"),
        """
        <resources>
            <string name="title">Title</string>
            <color name="accent">#112233</color>
            <dimen name="spacing">8dp</dimen>
            <bool name="enabled">true</bool>
            <integer name="count">3</integer>
            <string-array name="labels"><item>A</item></string-array>
            <plurals name="items"><item quantity="other">%d items</item></plurals>
            <fraction name="width">50%</fraction>
            <item type="id" name="anchor" />
        </resources>
        """);
    write(
        res.resolve("drawable/panel.xml"),
        """
        <shape xmlns:android="http://schemas.android.com/apk/res/android">
            <solid android:color="@color/accent" />
        </shape>
        """);
    write(
        res.resolve("layout/screen.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent" android:layout_height="match_parent" />
        """);
    compile(res, null);
    String r2 = Files.readString(temporaryDirectory.resolve("generated/sample/generated/R2.java"));
    for (String type :
        List.of(
            "id",
            "layout",
            "string",
            "color",
            "drawable",
            "dimen",
            "bool",
            "integer",
            "array",
            "plurals",
            "fraction")) {
      assertContains(r2, "public static final class " + type);
    }
    assertContains(r2, "public static final int title = 0x71");
    assertContains(r2, "public static final int accent = 0x72");
    assertContains(r2, "public static final int panel = 0x73");
    assertContains(r2, "public static final int labels = 0x77");
    assertFalse(r2.contains("getIdentifier("), "Plugin R2 must not use host resource lookup");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void generatesHostBackedR2() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/resources.xml"),
        """
        <resources>
            <string name="title">Title</string>
            <color name="accent">#112233</color>
            <item type="id" name="anchor" />
        </resources>
        """);
    write(
        res.resolve("layout/screen.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:id="@id/anchor"
            android:layout_width="match_parent" android:layout_height="match_parent" />
        """);
    compile(res, null, null, false);
    Path generated = temporaryDirectory.resolve("generated/sample/generated");
    String r2 = Files.readString(generated.resolve("R2.java"));
    String module = Files.readString(generated.resolve("X2cModule.java"));
    String provider = Files.readString(generated.resolve("X2cResourceProviderImpl.java"));
    String layout = Files.readString(generated.resolve("X2cLayouts.java"));
    assertContains(r2, "private static int identifier(Context context, String type, String name)");
    assertContains(r2, "return X2cModule.identifier(context, type, name)");
    assertFalse(
        r2.contains("X2cModule.init(context)"),
        "Normal R2 lookups must use the module's lock-free initialized fast path");
    assertContains(r2, "public static int screen(Context context)");
    assertContains(r2, "return identifier(context, \"layout\", \"screen\")");
    assertContains(r2, "public static int title(Context context)");
    assertFalse(r2.contains("R2.init"), "Normal R2 must not own global initialization state");
    assertFalse(
        r2.contains("getResources().getIdentifier"),
        "Normal R2 must delegate all ID resolution to the resource provider");
    assertFalse(
        r2.contains("public static int screen;"),
        "Normal R2 must not expose mutable process-global ID fields");
    assertFalse(
        r2.contains("public static final int screen"),
        "Host resource IDs cannot be Java compile-time constants");
    assertFalse(module.contains("R2.init(context)"), "X2cModule must not initialize R2 state");
    assertContains(
        module, "X2cResourceProviderImpl created = new X2cResourceProviderImpl(context)");
    assertFalse(
        module.contains("createPluginResourceProvider"),
        "Normal mode must not install the plugin-only plugin-first provider");
    assertContains(module, "private static volatile X2cResourceProviderImpl provider");
    assertContains(module, "private static volatile boolean initialized");
    assertContains(module, "public static void init(Context context)");
    assertContains(module, "synchronized (X2cModule.class)");
    assertContains(module, "created.getIdentifier(\"layout\", \"screen\")");
    assertContains(module, "static int identifier(Context context, String type, String name)");
    assertContains(module, "if (!initialized) init(context)");
    assertContains(module, "static int identifier(String type, String name)");
    assertContains(provider, "X2cResourceProviderImpl(Context context)");
    assertContains(
        provider, "context.getResources().getIdentifier(name, type, context.getPackageName())");
    assertContains(provider, "public int getIdentifier(String type, String name)");
    assertContains(provider, "Integer cached = identifiers.get(key)");
    assertContains(provider, "synchronized (identifiers)");
    assertContains(provider, "identifiers.put(key, Integer.valueOf(identifier))");
    assertContains(provider, "case \"screen\": return;");
    assertFalse(
        provider.contains("return R2.layout.screen"),
        "Normal provider must resolve identifiers directly through host Resources");
    assertContains(layout, "setId(X2cModule.identifier(\"id\", \"anchor\"))");
    assertFalse(
        layout.contains("R2.id.anchor"),
        "Normal generated layouts must resolve IDs through the module provider");
    assertContains(provider, "return host.getString(name, arguments);");
    assertFalse(
        Files.exists(generated.resolve("X2cValues.java")),
        "Normal values belong to the host resource table, not to generated constants");
    assertContains(
        Files.readString(temporaryDirectory.resolve("report/report.json")),
        "\"mode\": \"HOST_RESOURCE_IDS\"");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void rejectsUndeclaredSyntheticId() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/content.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:id="@id/missing"
            android:layout_width="match_parent"
            android:layout_height="match_parent" />
        """);
    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(), "Unknown ID reference: @id/missing");
  }

  @Test
  public void compilesFrameworkViewGroupMatrix() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/matrix.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent" android:layout_height="match_parent">
            <FrameLayout android:layout_width="match_parent" android:layout_height="40dp">
                <TextView android:layout_width="wrap_content" android:layout_height="wrap_content"
                    android:layout_gravity="center" android:text="frame" />
            </FrameLayout>
            <RelativeLayout android:layout_width="match_parent" android:layout_height="40dp">
                <TextView android:id="@+id/anchor" android:layout_width="wrap_content"
                    android:layout_height="wrap_content" />
                <TextView android:layout_width="wrap_content" android:layout_height="wrap_content"
                    android:layout_toEndOf="@id/anchor" />
            </RelativeLayout>
            <GridLayout android:layout_width="match_parent" android:layout_height="wrap_content"
                android:columnCount="2">
                <Button android:layout_width="0dp" android:layout_height="wrap_content"
                    android:layout_column="0" android:layout_columnWeight="1" android:text="button" />
                <CheckBox android:layout_width="wrap_content" android:layout_height="wrap_content"
                    android:layout_column="1" android:checked="true" android:text="check" />
            </GridLayout>
            <TableLayout android:layout_width="match_parent" android:layout_height="wrap_content">
                <TableRow android:layout_width="match_parent" android:layout_height="wrap_content">
                    <TextView android:layout_width="wrap_content" android:layout_height="wrap_content"
                        android:layout_column="1" />
                </TableRow>
            </TableLayout>
            <RadioGroup android:layout_width="match_parent" android:layout_height="wrap_content">
                <RadioButton android:layout_width="wrap_content" android:layout_height="wrap_content" />
            </RadioGroup>
            <HorizontalScrollView android:layout_width="match_parent" android:layout_height="40dp">
                <LinearLayout android:layout_width="wrap_content" android:layout_height="match_parent" />
            </HorizontalScrollView>
        </LinearLayout>
        """);
    compile(res, null);
    String layout =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(layout, "FrameLayout.LayoutParams");
    assertContains(layout, "RelativeLayout.LayoutParams");
    assertContains(layout, "GridLayout.LayoutParams");
    assertContains(layout, "TableLayout.LayoutParams");
    assertContains(layout, "TableRow.LayoutParams");
    assertContains(layout, "RadioGroup.LayoutParams");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void compilesExtendedValuesAndDrawables() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/resources.xml"),
        """
        <resources>
            <string name="title">Title</string>
            <color name="start">#112233</color><color name="end">#445566</color>
            <integer name="step">7</integer><bool name="enabled">true</bool><dimen name="gap">4dp</dimen>
            <fraction name="width">75%</fraction>
            <string-array name="labels"><item>@string/title</item><item>Literal</item></string-array>
            <integer-array name="steps"><item>@integer/step</item><item>9</item></integer-array>
            <array name="mixed"><item>@color/start</item><item>@dimen/gap</item><item>@fraction/width</item></array>
            <plurals name="items"><item quantity="one">one</item><item quantity="other">%1$d items</item></plurals>
        </resources>
        """);
    write(
        res.resolve("drawable/gradient.xml"),
        """
        <shape xmlns:android="http://schemas.android.com/apk/res/android" android:shape="rectangle">
            <gradient android:startColor="@color/start" android:endColor="@color/end" android:angle="315" />
            <corners android:topLeftRadius="@dimen/gap" android:bottomRightRadius="8dp" />
            <stroke android:width="1dp" android:color="@color/start"
                android:dashWidth="4dp" android:dashGap="2dp" />
            <padding android:left="2dp" android:right="2dp" />
        </shape>
        """);
    write(
        res.resolve("color/interactive.xml"),
        """
        <selector xmlns:android="http://schemas.android.com/apk/res/android">
            <item android:color="@color/end" android:state_pressed="true" />
            <item android:color="@color/start" />
        </selector>
        """);
    write(
        res.resolve("drawable/state.xml"),
        """
        <selector xmlns:android="http://schemas.android.com/apk/res/android" android:enterFadeDuration="90">
            <item android:state_pressed="true"><shape><solid android:color="@color/end" /></shape></item>
            <item android:drawable="@drawable/gradient" />
        </selector>
        """);
    write(
        res.resolve("drawable/layers.xml"),
        """
        <layer-list xmlns:android="http://schemas.android.com/apk/res/android">
            <item android:drawable="@drawable/gradient" />
            <item android:drawable="@drawable/state" android:left="2dp" />
        </layer-list>
        """);
    compile(res, null);
    String values =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cValues.java"));
    String drawables =
        Files.readString(
            temporaryDirectory.resolve("generated/sample/generated/X2cDrawables.java"));
    String colorStates =
        Files.readString(
            temporaryDirectory.resolve("generated/sample/generated/X2cColorStateLists.java"));
    assertContains(values, "public static final class TypedArrays");
    assertContains(values, "public static final class Plurals");
    assertContains(values, "public static float width(float base, float parentBase)");
    assertContains(drawables, "drawable.setCornerRadii");
    assertContains(drawables, "drawable.setStroke(px(");
    assertContains(drawables, "drawable.setEnterFadeDuration(90)");
    assertContains(drawables, "LayerDrawable drawable");
    assertContains(colorStates, "ColorStateList interactive()");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void rejectsRingSizingBelowApi29() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("drawable/ring.xml"),
        """
        <shape xmlns:android="http://schemas.android.com/apk/res/android"
            android:shape="ring" android:innerRadius="8dp" android:thickness="2dp" />
        """);
    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(), "requires x2c.minApi >= 29");
  }

  @Test
  public void emitsCustomViewConstructorsAndCommonProperties() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/content.xml"),
        """
        <resources>
            <string name="title">Custom title</string>
            <bool name="enabled">true</bool>
            <color name="hint">#667788</color>
        </resources>
        """);
    write(
        res.resolve("layout/content.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            xmlns:app="http://schemas.android.com/apk/res-auto"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <sample.ContextOnlyView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                app:label="@string/title" />
            <view
                class="sample.ContextAttrsView"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content" />
            <sample.StyledView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content" />
            <TextView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:hint="@string/title"
                android:textColorHint="@color/hint"
                android:textIsSelectable="true" />
            <View
                android:layout_width="match_parent"
                android:layout_height="1dp"
                android:accessibilityLiveRegion="polite"
                android:clipToOutline="true"
                android:duplicateParentState="@bool/enabled"
                android:filterTouchesWhenObscured="true"
                android:hapticFeedbackEnabled="false"
                android:isScrollContainer="false"
                android:overScrollMode="ifContentScrolls"
                android:scrollbars="horizontal|vertical"
                android:soundEffectsEnabled="false"
                android:transitionName="divider" />
        </LinearLayout>
        """);
    Path customViews = temporaryDirectory.resolve("custom-views.json");
    write(
        customViews,
        """
        {
          "schema": 1,
          "views": [
            {
              "tag": "sample.ContextOnlyView",
              "constructor": "CONTEXT",
              "attributes": [
                { "name": "label", "setter": "setLabel", "type": "STRING" }
              ]
            },
            {
              "tag": "sample.ContextAttrsView",
              "constructor": "CONTEXT_ATTRS"
            },
            {
              "tag": "sample.StyledView",
              "constructor": "CONTEXT_ATTRS_DEF_STYLE"
            }
          ]
        }
        """);

    compile(res, null, customViews);

    String layout =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(layout, "new sample.ContextOnlyView(context)");
    assertContains(layout, "new sample.ContextAttrsView(context, null)");
    assertContains(layout, "new sample.StyledView(context, null, 0)");
    assertContains(layout, ".setTextIsSelectable(true)");
    assertContains(layout, ".setHintTextColor(X2cModule.provider().getColorStateList(\"hint\"))");
    assertContains(layout, ".setLabel(X2cModule.provider().getString(\"title\"))");
    assertContains(
        layout, ".setDuplicateParentStateEnabled(X2cModule.provider().getBoolean(\"enabled\"))");
    assertContains(layout, ".setFilterTouchesWhenObscured(true)");
    assertContains(layout, ".setHapticFeedbackEnabled(false)");
    assertContains(layout, ".setScrollContainer(false)");
    assertContains(layout, ".setSoundEffectsEnabled(false)");
    assertContains(layout, ".setClipToOutline(true)");
    assertContains(layout, ".setTransitionName(\"divider\")");
    assertContains(layout, ".setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS)");
    assertContains(layout, ".setHorizontalScrollBarEnabled(true)");
    assertContains(layout, ".setVerticalScrollBarEnabled(true)");
    assertContains(layout, ".setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE)");
    assertContains(
        Files.readString(temporaryDirectory.resolve("report/report.json")), "\"customViews\": 3");
  }

  @Test
  public void compilesLayoutInflaterCompatibleInclude() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/title.xml"),
        """
        <TextView xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="120dp"
            android:layout_height="40dp"
            android:layout_margin="6dp"
            android:layout_gravity="bottom"
            android:text="included" />
        """);
    write(
        res.resolve("layout/screen.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="320dp" android:layout_height="252dp">
            <include
                layout="@layout/title"
                android:id="@+id/included_title"
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:layout_gravity="top"
                android:text="must_be_ignored"
                android:visibility="gone" />
            <include
                layout="@layout/title"
                android:id="@+id/fallback_title"
                android:layout_width="match_parent"
                android:text="also_ignored" />
        </FrameLayout>
        """);

    compile(res, null);

    String layout =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(layout, "view1.setId(R2.id.included_title)");
    assertContains(layout, "view1.setVisibility(View.GONE)");
    assertContains(layout, "view1Params.gravity = Gravity.TOP");
    assertContains(layout, "view1.setText(\"included\")");
    assertContains(layout, "view2.setId(R2.id.fallback_title)");
    assertContains(layout, "view2.setText(\"included\")");
    assertContains(layout, "view2Params.gravity = Gravity.BOTTOM");
    assertContains(layout, "view2Params.setMargins(px(TypedValue.applyDimension(");
    assertNotContains(layout, "must_be_ignored");
    assertNotContains(layout, "also_ignored");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void rejectsUnsupportedIncludeAttribute() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/title.xml"),
        """
        <TextView xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:text="included" />
        """);
    write(
        res.resolve("layout/screen.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent" android:layout_height="match_parent">
            <include layout="@layout/title" android:visiblity="gone" />
        </FrameLayout>
        """);

    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(),
        "Unsupported attribute on <include>: android:visiblity");
  }

  @Test
  public void generatesParentAwareRootLayoutParams() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/screen.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="252dp" />
        """);

    compile(res, null);

    String layout =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(layout, "public static View screen(Context context, ViewGroup parent)");
    assertContains(layout, "view0.setLayoutParams(new ViewGroup.LayoutParams(");

    write(
        res.resolve("layout/screen.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="252dp"
            android:layout_gravity="center"
            android:layout_margin="8dp" />
        """);
    compile(res, null);
    layout = Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(layout, "else if (parent instanceof FrameLayout)");
    assertContains(layout, "FrameLayout.LayoutParams view0Params");
    assertContains(layout, "view0Params.gravity = Gravity.CENTER");
    assertContains(layout, "view0Params.setMargins(px(TypedValue.applyDimension(");
    assertContains(layout, "view0.setLayoutParams(view0Params)");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void rejectsCyclicLayoutIncludes() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/first.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent" android:layout_height="match_parent">
            <include layout="@layout/second"
                android:layout_width="match_parent" android:layout_height="match_parent" />
        </FrameLayout>
        """);
    write(
        res.resolve("layout/second.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent" android:layout_height="match_parent">
            <include layout="@layout/first"
                android:layout_width="match_parent" android:layout_height="match_parent" />
        </FrameLayout>
        """);

    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(),
        "Cyclic <include> layout reference");
  }

  @Test
  public void inheritsFrameworkBehaviorForCustomViews() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/content.xml"),
        """
        <resources>
            <string name="label">Custom label</string>
            <color name="accent">#ff00ff</color>
            <dimen name="icon_gap">6dp</dimen>
        </resources>
        """);
    write(
        res.resolve("drawable/icon.xml"),
        """
        <shape xmlns:android="http://schemas.android.com/apk/res/android">
            <solid android:color="@color/accent" />
            <size android:width="8dp" android:height="8dp" />
        </shape>
        """);
    write(
        res.resolve("layout/screen.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent" android:layout_height="match_parent">
            <sample.LabelView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:drawableStart="@drawable/icon"
                android:drawablePadding="@dimen/icon_gap"
                android:text="@string/label"
                android:textColor="@color/accent" />
        </FrameLayout>
        """);
    Path customViews = temporaryDirectory.resolve("custom-views.json");
    write(
        customViews,
        """
        {
          "schema": 1,
          "views": [{
            "tag": "sample.LabelView",
            "frameworkBase": "TextView",
            "constructor": "CONTEXT"
          }]
        }
        """);

    compile(res, null, customViews);

    String layout =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(layout, "sample.LabelView view1 = new sample.LabelView(context)");
    assertContains(layout, "view1.setText(X2cModule.provider().getString(\"label\"))");
    assertContains(layout, "view1.setCompoundDrawablesRelativeWithIntrinsicBounds(");
    assertContains(layout, "X2cModule.provider().getDrawable(context, \"icon\")");
    assertContains(layout, "view1.setCompoundDrawablePadding(px(");
  }

  @Test
  public void infersHostResourcesInPluginLayouts() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/screen.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="@dimen/host_width"
            android:layout_height="wrap_content"
            android:background="@drawable/host_panel">
            <TextView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="@string/host_title"
                android:textColor="@color/host_text" />
        </FrameLayout>
        """);
    compile(res, null, null, true);

    String layout =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(layout, "X2cModule.provider().getDimension(context, \"host_width\")");
    assertContains(layout, "X2cModule.provider().getDrawable(context, \"host_panel\")");
    assertContains(layout, "X2cModule.provider().getString(\"host_title\")");
    assertContains(layout, "X2cModule.provider().getColorStateList(\"host_text\")");
    String report = Files.readString(temporaryDirectory.resolve("report/report.json"));
    assertContains(report, "\"inferredHostResources\": 4");
    assertContains(report, "\"host-resource-dependencies=inferred-and-preflighted\"");
    assertNotContains(report, "declaredHostResources");
    assertNotContains(report, "usedHostResources");
    String module =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cModule.java"));
    assertContains(module, "created.getIdentifier(\"string\", \"host_title\")");
    assertContains(module, "created.getIdentifier(\"drawable\", \"host_panel\")");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void emitsRuntimeHostBooleanRules() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/screen.xml"),
        """
        <RelativeLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent" android:layout_height="match_parent">
            <View android:layout_width="1dp" android:layout_height="1dp"
                android:layout_centerInParent="@bool/host_center" />
        </RelativeLayout>
        """);
    compile(res, null, null, true);
    String layout =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(layout, "if (X2cModule.provider().getBoolean(\"host_center\"))");
    assertContains(layout, "view1Params.addRule(RelativeLayout.CENTER_IN_PARENT)");
  }

  @Test
  public void rejectsAmbiguousFrameworkAndCustomContainerContracts() throws Exception {
    Path customViews = temporaryDirectory.resolve("custom-views.json");
    write(
        customViews,
        """
        {
          "schema": 1,
          "views": [{
            "tag": "sample.CustomLayout",
            "frameworkBase": "LinearLayout",
            "constructor": "CONTEXT",
            "container": {}
          }]
        }
        """);
    assertContains(
        expectFailure(
                () -> compile(temporaryDirectory.resolve("res"), null, customViews))
            .getMessage(),
        "frameworkBase and container cannot be combined");
  }

  @Test
  public void normalizesBlankFrameworkBase() throws Exception {
    Path customViews = temporaryDirectory.resolve("custom-views.json");
    write(
        customViews,
        """
        {
          "schema": 1,
          "views": [{
            "tag": "sample.CustomLayout",
            "frameworkBase": "   ",
            "container": {}
          }]
        }
        """);

    compile(temporaryDirectory.resolve("res"), null, customViews);
  }

  @Test
  public void rejectsUnknownResourcesInNormalLayouts() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/screen.xml"),
        """
        <TextView xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:text="@string/host_title" />
        """);
    assertContains(
        expectFailure(() -> compile(res, null, null, false)).getMessage(),
        "Unknown string reference: @string/host_title");
  }

  @Test
  public void rejectsHostResourcesInsideGeneratedDrawables() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("drawable/panel.xml"),
        """
        <shape xmlns:android="http://schemas.android.com/apk/res/android">
            <solid android:color="@color/host_panel_color" />
        </shape>
        """);
    assertContains(
        expectFailure(() -> compile(res, null, null, true)).getMessage(),
        "Unknown color reference: @color/host_panel_color");
  }

  @Test
  public void rejectsInvalidScrollbarFlags() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/content.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent" android:layout_height="match_parent">
            <View android:layout_width="1dp" android:layout_height="1dp"
                android:scrollbars="vertical|none" />
        </FrameLayout>
        """);
    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(),
        "scrollbars must be none, horizontal, vertical, or horizontal|vertical");
  }

  @Test
  public void supportsGenericAndCustomLayoutParamsViewGroups() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/content.xml"),
        """
        <resources><integer name="span">2</integer></resources>
        """);
    write(
        res.resolve("layout/content.xml"),
        """
        <sample.FlowLayout xmlns:android="http://schemas.android.com/apk/res/android"
            xmlns:app="http://schemas.android.com/apk/res-auto"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <sample.GenericGroup
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:layout_margin="4dp"
                app:layout_pinned="true"
                app:layout_span="@integer/span">
                <TextView
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="nested" />
            </sample.GenericGroup>
        </sample.FlowLayout>
        """);
    write(
        res.resolve("layout/piece.xml"),
        """
        <TextView xmlns:android="http://schemas.android.com/apk/res/android"
            xmlns:app="http://schemas.android.com/apk/res-auto"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_margin="4dp"
            app:layout_pinned="true"
            app:layout_span="@integer/span"
            android:text="detached custom child" />
        """);
    Path customViews = temporaryDirectory.resolve("custom-views.json");
    write(
        customViews,
        """
        {
          "schema": 1,
          "views": [
            {
              "tag": "sample.FlowLayout",
              "container": {
                "layoutParamsClass": "sample.FlowLayout.LayoutParams",
                "marginLayoutParams": true,
                "childrenFinishedSetter": "onX2cChildrenReady",
                "layoutAttributes": [
                  { "name": "layout_pinned", "setter": "setPinned", "type": "BOOLEAN" },
                  { "name": "layout_span", "field": "span", "type": "INTEGER" }
                ]
              }
            },
            {
              "tag": "sample.GenericGroup",
              "container": {}
            }
          ]
        }
        """);

    compile(res, null, customViews);

    String layout =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(layout, "sample.FlowLayout view0 = new sample.FlowLayout(context)");
    assertContains(
        layout, "sample.FlowLayout.LayoutParams view1Params = new sample.FlowLayout.LayoutParams(");
    assertContains(layout, "view1Params.setMargins(px(TypedValue.applyDimension(");
    assertContains(layout, "view1Params.setPinned(true)");
    assertContains(layout, "view1Params.span = X2cModule.provider().getInteger(\"span\")");
    assertContains(
        layout,
        "android.view.ViewGroup.LayoutParams view2Params = new"
            + " android.view.ViewGroup.LayoutParams(");
    assertContains(layout, "view0.onX2cChildrenReady()");
    assertContains(layout, "else if (parent instanceof sample.FlowLayout)");
    assertContains(layout, "sample.FlowLayout.LayoutParams view0Params");
    assertContains(layout, "view0Params.setPinned(true)");
    assertContains(layout, "view0Params.span = X2cModule.provider().getInteger(\"span\")");
    assertBefore(layout, "view1.addView(view2, view2Params)", "view0.addView(view1, view1Params)");
    assertBefore(layout, "view0.addView(view1, view1Params)", "view0.onX2cChildrenReady()");
  }

  @Test
  public void rejectsUndeclaredLayoutParamsAttribute() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/content.xml"),
        """
        <sample.FlowLayout xmlns:android="http://schemas.android.com/apk/res/android"
            xmlns:app="http://schemas.android.com/apk/res-auto"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <TextView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                app:layout_unknown="1" />
        </sample.FlowLayout>
        """);
    Path customViews = temporaryDirectory.resolve("custom-views.json");
    write(
        customViews,
        """
        { "schema": 1, "views": [{ "tag": "sample.FlowLayout", "container": {} }] }
        """);
    assertContains(
        expectFailure(() -> compile(res, null, customViews)).getMessage(),
        "Unsupported LayoutParams attribute for parent sample.FlowLayout: app:layout_unknown");
  }

  @Test
  public void rejectsInvalidContainerContract() throws Exception {
    Path incompleteFactory = temporaryDirectory.resolve("incomplete-factory.json");
    write(
        incompleteFactory,
        """
        {
          "schema": 1,
          "views": [{
            "tag": "sample.FlowLayout",
            "container": { "layoutParamsFactoryClass": "sample.ParamsFactory" }
          }]
        }
        """);
    assertContains(
        expectFailure(() -> compile(temporaryDirectory.resolve("res"), null, incompleteFactory))
            .getMessage(),
        "layoutParamsFactoryClass and layoutParamsFactoryMethod must be declared together");

    Path invalidMargins = temporaryDirectory.resolve("invalid-margins.json");
    write(
        invalidMargins,
        """
        {
          "schema": 1,
          "views": [{
            "tag": "sample.FlowLayout",
            "container": { "marginLayoutParams": true }
          }]
        }
        """);
    assertContains(
        expectFailure(() -> compile(temporaryDirectory.resolve("res"), null, invalidMargins))
            .getMessage(),
        "marginLayoutParams requires a ViewGroup.MarginLayoutParams subclass");
  }

  @Test
  public void rejectsResourceClassBytecodeReferences() throws Exception {
    Path classes =
        compileJava(
            Map.of(
                "sample/R.java",
                    """
                    package sample;
                    public final class R {
                        public static final class string { public static int title = 7; }
                    }
                    """,
                "sample/UsesResources.java",
                    """
                    package sample;
                    public final class UsesResources {
                        public int title() { return R.string.title; }
                    }
                    """));
    byte[] bytes = Files.readAllBytes(classes.resolve("sample/UsesResources.class"));
    assertContains(
        expectFailure(() -> new ClassContractVerifier().verify("sample/UsesResources.class", bytes))
            .getMessage(),
        "Android resource class reference is forbidden: sample.R$string");
  }

  @Test
  public void rejectsDynamicResourceApiBytecodeReferences() throws Exception {
    Path classes =
        compileJava(
            Map.of(
                "android/content/res/Resources.java",
                    """
                    package android.content.res;
                    public class Resources {
                        public int getIdentifier(String name, String type, String owner) { return 0; }
                    }
                    """,
                "sample/UsesDynamicResources.java",
                    """
                    package sample;
                    public final class UsesDynamicResources {
                        public int find(android.content.res.Resources resources) {
                            return resources.getIdentifier("title", "string", "sample");
                        }
                    }
                    """));
    byte[] bytes = Files.readAllBytes(classes.resolve("sample/UsesDynamicResources.class"));
    assertContains(
        expectFailure(
                () ->
                    new ClassContractVerifier().verify("sample/UsesDynamicResources.class", bytes))
            .getMessage(),
        "Dynamic/styleable resource API is forbidden: android.content.res.Resources.getIdentifier");
  }

  @Test
  public void rejectsStyleableAndThemeReferences() throws Exception {
    Path styleableRes = temporaryDirectory.resolve("styleable/res");
    write(
        styleableRes.resolve("values/attrs.xml"),
        """
        <resources>
            <declare-styleable name="Widget"><attr name="tone" format="color" /></declare-styleable>
        </resources>
        """);
    assertContains(
        expectFailure(() -> compile(styleableRes, null)).getMessage(),
        "style/theme/styleable resources are not supported");

    Path themeRes = temporaryDirectory.resolve("theme/res");
    write(
        themeRes.resolve("layout/content.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <TextView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="?attr/windowTitle" />
        </LinearLayout>
        """);
    assertContains(
        expectFailure(() -> compile(themeRes, null)).getMessage(),
        "custom theme attribute references need a resource table");
  }

  @Test
  public void inlinesPluginStylesWithAndroidPrecedence() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/styles.xml"),
        """
        <resources>
            <style name="Base">
                <item name="android:textColor">#ff111111</item>
                <item name="android:textSize">14sp</item>
                <item name="android:padding">4dp</item>
            </style>
            <style name="Base.Title">
                <item name="android:textSize">20sp</item>
                <item name="android:layout_width">match_parent</item>
            </style>
            <style name="Appearance" parent="">
                <item name="android:textColor">#ff222222</item>
                <item name="android:textStyle">bold</item>
            </style>
        </resources>
        """);
    write(
        res.resolve("layout/content.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <TextView
                style="@style/Base.Title"
                android:textAppearance="@style/Appearance"
                android:layout_height="wrap_content"
                android:padding="8dp"
                android:text="Title" />
        </LinearLayout>
        """);

    compile(res, null);

    String layouts =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(layouts, "TypedValue.COMPLEX_UNIT_SP, 20.0f");
    assertNotContains(layouts, "14.0f");
    assertContains(layouts, "0xFF111111");
    assertNotContains(layouts, "0xFF222222");
    assertContains(layouts, "Typeface.BOLD");
    assertContains(layouts, "8.0f");
    assertNotContains(layouts, "4.0f");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void rejectsStylesThatCannotBeInlined() throws Exception {
    String[][] cases = {
        {"<style name=\"A\" parent=\"@android:style/Widget.TextView\" />",
            "extends framework style"},
        {"<style name=\"A\" parent=\"Theme.AppCompat\" />", "extends unknown or non-plugin style"},
        {"<style name=\"A\"><item name=\"tone\">#ff000000</item></style>",
            "is a custom attribute"},
        {"<style name=\"A\"><item name=\"android:textColor\">?attr/brand</item></style>",
            "references custom theme attribute"},
        {"<style name=\"A\" parent=\"B\" /><style name=\"B\" parent=\"A\" />",
            "Cyclic style parent chain"},
        {"<style name=\"Missing.Child\" />", "implies parent style Missing"},
    };
    for (String[] item : cases) {
      Path res = temporaryDirectory.resolve("res-" + Math.abs(item[0].hashCode()));
      write(res.resolve("values/styles.xml"), "<resources>" + item[0] + "</resources>");
      assertContains(expectFailure(() -> compile(res, null)).getMessage(), item[1]);
    }
    Path unknown = temporaryDirectory.resolve("unknown-style");
    write(
        unknown.resolve("layout/content.xml"),
        """
        <TextView xmlns:android="http://schemas.android.com/apk/res/android"
            style="@style/Nope"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />
        """);
    assertContains(
        expectFailure(() -> compile(unknown, null)).getMessage(), "Unknown style: @style/Nope");
    Path framework = temporaryDirectory.resolve("framework-style");
    write(
        framework.resolve("layout/content.xml"),
        """
        <TextView xmlns:android="http://schemas.android.com/apk/res/android"
            style="@android:style/TextAppearance.Small"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content" />
        """);
    assertContains(
        expectFailure(() -> compile(framework, null)).getMessage(),
        "Only plugin styles (@style/Name) can be applied");
  }

  @Test
  public void resolvesFrameworkThemeAttributesAtRuntime() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/content.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="?android:attr/listPreferredItemHeight"
            android:background="?android:attr/selectableItemBackground"
            android:paddingStart="?android:attr/listPreferredItemPaddingStart">
            <TextView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:textColor="?android:attr/textColorPrimary"
                android:textSize="?android:textSize" />
        </LinearLayout>
        """);

    compile(res, null);

    String layouts =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    String helper = "dev.x2c.runtime.X2cThemeAttributes.";
    assertContains(layouts, helper + "drawable(context, android.R.attr.selectableItemBackground");
    assertContains(layouts, helper + "dimension(context, android.R.attr.listPreferredItemHeight");
    assertContains(
        layouts, helper + "dimension(context, android.R.attr.listPreferredItemPaddingStart");
    assertContains(layouts, helper + "colorStateList(context, android.R.attr.textColorPrimary");
    assertContains(layouts, "TypedValue.COMPLEX_UNIT_PX, " + helper + "dimension(context, android.R.attr.textSize");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void compilesRippleDrawable() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/colors.xml"),
        "<resources><color name=\"surface\">#ffffffff</color></resources>");
    write(
        res.resolve("drawable/surface.xml"),
        """
        <shape xmlns:android="http://schemas.android.com/apk/res/android">
            <solid android:color="@color/surface" />
        </shape>
        """);
    write(
        res.resolve("drawable/touch.xml"),
        """
        <ripple xmlns:android="http://schemas.android.com/apk/res/android"
            android:color="?android:attr/colorControlHighlight"
            android:radius="24dp">
            <item android:drawable="@drawable/surface" />
            <item android:id="@android:id/mask">
                <shape><solid android:color="#ff000000" /></shape>
            </item>
        </ripple>
        """);
    write(
        res.resolve("drawable/plain_ripple.xml"),
        """
        <ripple xmlns:android="http://schemas.android.com/apk/res/android"
            android:color="#33000000" />
        """);
    write(
        res.resolve("layout/content.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="48dp"
            android:background="@drawable/touch" />
        """);

    compile(res, null);

    String drawables =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cDrawables.java"));
    assertContains(
        drawables,
        "new RippleDrawable(dev.x2c.runtime.X2cThemeAttributes.colorStateList(context, "
            + "android.R.attr.colorControlHighlight, \"colorControlHighlight\"), surface(context), "
            + "touch_item_1(context));");
    assertContains(drawables, "if (android.os.Build.VERSION.SDK_INT >= 23)");
    assertContains(drawables, "drawable.setRadius(");
    assertContains(
        drawables,
        "new RippleDrawable(android.content.res.ColorStateList.valueOf(0x33000000), null, null);");
    assertContains(
        Files.readString(temporaryDirectory.resolve("report/report.json")),
        "\"rippleDrawables\": 2");
    assertGeneratedSourcesCompile();

    Path twoMasks = temporaryDirectory.resolve("two-masks");
    write(
        twoMasks.resolve("drawable/bad.xml"),
        """
        <ripple xmlns:android="http://schemas.android.com/apk/res/android" android:color="#33000000">
            <item android:id="@android:id/mask"><shape><solid android:color="#ff000000" /></shape></item>
            <item android:id="@android:id/mask"><shape><solid android:color="#ff000000" /></shape></item>
        </ripple>
        """);
    assertContains(
        expectFailure(() -> compile(twoMasks, null)).getMessage(), "more than one @android:id/mask");
  }

  @Test
  public void rejectsDrawableKindCollision() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/colors.xml"),
        "<resources><color name=\"red\">#ff0000</color></resources>");
    write(
        res.resolve("drawable/shared.xml"),
        """
        <shape xmlns:android="http://schemas.android.com/apk/res/android">
            <solid android:color="@color/red" />
        </shape>
        """);
    writePng(res.resolve("drawable/shared.png"));
    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(),
        "Conflicting @drawable/shared resources");
  }

  @Test
  public void compilesDrawableSelector() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/colors.xml"),
        """
        <resources>
            <color name="normal">#eeeeee</color>
            <color name="pressed">#cccccc</color>
        </resources>
        """);
    write(
        res.resolve("drawable/button_normal.xml"),
        """
        <shape xmlns:android="http://schemas.android.com/apk/res/android">
            <solid android:color="@color/normal" />
        </shape>
        """);
    write(
        res.resolve("drawable/button_pressed.xml"),
        """
        <shape xmlns:android="http://schemas.android.com/apk/res/android">
            <solid android:color="@color/pressed" />
        </shape>
        """);
    write(
        res.resolve("drawable/button_background.xml"),
        """
        <selector xmlns:android="http://schemas.android.com/apk/res/android">
            <item android:state_pressed="true" android:drawable="@drawable/button_pressed" />
            <item android:drawable="@drawable/button_normal" />
        </selector>
        """);
    write(
        res.resolve("layout/content.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent"
            android:background="@drawable/button_background" />
        """);

    compile(res, null);

    String drawables =
        Files.readString(
            temporaryDirectory.resolve("generated/sample/generated/X2cDrawables.java"));
    assertContains(drawables, "StateListDrawable drawable = new StateListDrawable()");
    assertContains(drawables, "new int[] {android.R.attr.state_pressed}, button_pressed(context)");
    assertContains(drawables, "new int[] {}, button_normal(context)");
    assertContains(
        Files.readString(temporaryDirectory.resolve("report/report.json")),
        "\"selectorDrawables\": 1");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void rejectsBitmapInsideDrawableSelector() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    writePng(res.resolve("drawable/hero.png"));
    write(
        res.resolve("drawable/hero_state.xml"),
        """
        <selector xmlns:android="http://schemas.android.com/apk/res/android">
            <item android:drawable="@drawable/hero" />
        </selector>
        """);
    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(),
        "Drawable selector cannot synchronously include CDN bitmap: @drawable/hero");
  }

  @Test
  public void rejectsPluginBitmapCompoundDrawable() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    writePng(res.resolve("drawable/icon.png"));
    write(
        res.resolve("layout/content.xml"),
        """
        <TextView xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:drawableStart="@drawable/icon"
            android:text="Plugin bitmap" />
        """);

    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(),
        "CDN bitmap cannot be used as a synchronous TextView compound drawable: @drawable/icon");
  }

  @Test
  public void compilesNormalBitmapCompoundDrawable() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    writePng(res.resolve("drawable/icon.png"));
    write(
        res.resolve("layout/content.xml"),
        """
        <TextView xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:drawableStart="@drawable/icon"
            android:text="Normal bitmap" />
        """);

    compile(res, null, null, false);

    String layout =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(layout, "X2cModule.values(context).getDrawable(context, \"icon\")");
    assertNotContains(layout, "X2cDrawables.icon(context)");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void prefersPluginDrawableOverHostFallback() throws Exception {
    Path shapeRes = temporaryDirectory.resolve("shape-res");
    write(
        shapeRes.resolve("values/colors.xml"),
        "<resources><color name=\"panel\">#336699</color></resources>");
    write(
        shapeRes.resolve("drawable/shared.xml"),
        """
        <shape xmlns:android="http://schemas.android.com/apk/res/android">
            <solid android:color="@color/panel" />
        </shape>
        """);
    write(
        shapeRes.resolve("layout/content.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent"
            android:background="@drawable/shared" />
        """);

    compile(shapeRes, null, null, true);
    String report = Files.readString(temporaryDirectory.resolve("report/report.json"));
    assertContains(report, "\"inferredHostResources\": 0");

    Path bitmapRes = temporaryDirectory.resolve("bitmap-res");
    writePng(bitmapRes.resolve("drawable/shared.png"));
    write(
        bitmapRes.resolve("layout/content.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent"
            android:background="@drawable/shared" />
        """);
    assertContains(
        expectFailure(() -> compile(bitmapRes, null, null, true)).getMessage(),
        "Expected a synchronous generated drawable, got: @drawable/shared");
  }

  @Test
  public void rejectsCyclicDrawableSelector() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("drawable/first.xml"),
        """
        <selector xmlns:android="http://schemas.android.com/apk/res/android">
            <item android:drawable="@drawable/second" />
        </selector>
        """);
    write(
        res.resolve("drawable/second.xml"),
        """
        <selector xmlns:android="http://schemas.android.com/apk/res/android">
            <item android:drawable="@drawable/first" />
        </selector>
        """);
    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(), "Cyclic drawable selector reference");
  }

  @Test
  public void rejectsInvalidBitmapSignature() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(res.resolve("drawable/fake.png"), "not a png");
    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(),
        "does not match .png format signature");
  }

  @Test
  public void rejectsUnregisteredCustomView() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/content.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <sample.UnknownView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content" />
        </LinearLayout>
        """);
    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(), "Unregistered custom View");
  }

  @Test
  public void rejectsUndeclaredCustomAttribute() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("layout/content.xml"),
        """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            xmlns:app="http://schemas.android.com/apk/res-auto"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <sample.CustomView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                app:unknown="value" />
        </LinearLayout>
        """);
    Path customViews = temporaryDirectory.resolve("custom-views.json");
    write(
        customViews,
        """
        { "schema": 1, "views": [{ "tag": "sample.CustomView" }] }
        """);
    assertContains(
        expectFailure(() -> compile(res, null, customViews)).getMessage(),
        "Unsupported custom attribute");
  }

  @Test
  public void rejectsInvalidCustomViewConstructor() throws Exception {
    Path customViews = temporaryDirectory.resolve("custom-views.json");
    write(
        customViews,
        """
        {
          "schema": 1,
          "views": [{ "tag": "sample.CustomView", "constructor": "REFLECTION" }]
        }
        """);
    assertContains(
        expectFailure(() -> compile(temporaryDirectory.resolve("res"), null, customViews))
            .getMessage(),
        "Unsupported constructor");
  }

  @Test
  public void rejectsInvalidCustomAttributeType() throws Exception {
    Path customViews = temporaryDirectory.resolve("custom-views.json");
    write(
        customViews,
        """
        {
          "schema": 1,
          "views": [{
            "tag": "sample.CustomView",
            "attributes": [{ "name": "value", "setter": "setValue", "type": "OBJECT" }]
          }]
        }
        """);
    assertContains(
        expectFailure(() -> compile(temporaryDirectory.resolve("res"), null, customViews))
            .getMessage(),
        "Unsupported custom attribute type");
  }

  @Test
  public void rejectsQualifiers() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values-zh/strings.xml"),
        "<resources><string name=\"title\">title</string></resources>");
    assertContains(
        expectFailure(() -> compile(res, null)).getMessage(), "qualifiers are not supported");
  }

  @Test
  public void rejectsBitmapWithoutImmutableLock() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    writePng(res.resolve("drawable/hero.png"));
    assertContains(expectFailure(() -> compile(res, null)).getMessage(), "assetLockFile");
  }

  @Test
  public void keepsBitmapHostBackedInNormalMode() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    writePng(res.resolve("drawable/local_product.png"));
    write(
        res.resolve("values/normal-only.xml"),
        """
        <resources>
            <attr name="heroAsset" format="reference" />
            <declare-styleable name="ImageConsumer">
                <attr name="heroAsset" />
            </declare-styleable>
            <style name="HostTheme">
                <item name="android:textColor">?android:attr/textColorPrimary</item>
            </style>
        </resources>
        """);
    write(
        res.resolve("layout/product.xml"),
        """
        <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
            xmlns:app="http://schemas.android.com/apk/res-auto"
            android:layout_width="match_parent" android:layout_height="match_parent">
            <ImageView
                android:layout_width="match_parent"
                android:layout_height="120dp"
                android:src="@drawable/local_product" />
            <sample.ImageConsumer
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                app:heroAsset="@drawable/local_product" />
        </FrameLayout>
        """);
    Path customViews = temporaryDirectory.resolve("custom-views.json");
    write(
        customViews,
        """
        {
          "schema": 1,
          "views": [{
            "tag": "sample.ImageConsumer",
            "attributes": [{
              "name": "heroAsset",
              "setter": "setHeroAsset",
              "type": "IMAGE_ASSET"
            }]
          }]
        }
        """);
    compile(res, null, customViews, false);

    Path generated = temporaryDirectory.resolve("generated/sample/generated");
    String layout = Files.readString(generated.resolve("X2cLayouts.java"));
    String provider = Files.readString(generated.resolve("X2cResourceProviderImpl.java"));
    String module = Files.readString(generated.resolve("X2cModule.java"));
    assertContains(
        layout, ".setImageDrawable(X2cModule.values(context).getDrawable(context, \"local_product\"))");
    assertContains(
        layout, ".setHeroAsset(X2cModule.values(context).getDrawable(context, \"local_product\"))");
    assertContains(provider, "return host.getDrawable(context, name);");
    assertContains(module, "new X2cResourceProviderImpl(context)");
    assertFalse(
        Files.exists(generated.resolve("X2cImages.java")),
        "Normal AAR bitmaps must remain host resources, not CDN registrations");
    assertFalse(
        Files.exists(temporaryDirectory.resolve("report/assets-candidates.json")),
        "Normal AAR bitmaps must not be emitted as upload candidates");
    assertContains(
        Files.readString(temporaryDirectory.resolve("report/report.json")),
        "\"bitmap=host-resource-table\"");
  }

  /** Values and drawables of a normal AAR behave like Android's, whatever X2C itself can compile. */
  @Test
  public void normalModeLeavesValuesAndDrawablesToAndroid() throws Exception {
    Path main = temporaryDirectory.resolve("main/res");
    Path debug = temporaryDirectory.resolve("debug/res");
    write(main.resolve("values/strings.xml"),
        "<resources><string name=\"appTitle\">A <b>bold</b> title</string>"
            + "<color name=\"link\">@android:color/white</color>"
            + "<item type=\"dimen\" name=\"gap\">8dp</item></resources>");
    write(main.resolve("values-night/colors.xml"),
        "<resources><color name=\"link\">#fff</color></resources>");
    write(debug.resolve("values/strings.xml"),
        "<resources><string name=\"appTitle\">Debug</string></resources>");
    write(main.resolve("drawable/ic_arrow.xml"),
        "<vector xmlns:android=\"http://schemas.android.com/apk/res/android\" "
            + "android:width=\"24dp\" android:height=\"24dp\"/>");
    write(main.resolve("xml/paths.xml"), "<paths/>");
    writePng(main.resolve("drawable-xxhdpi/panel.9.png"));
    String layout =
        "<TextView xmlns:android=\"http://schemas.android.com/apk/res/android\" "
            + "android:layout_width=\"wrap_content\" android:layout_height=\"wrap_content\" "
            + "android:text=\"@string/appTitle\" android:textColor=\"@color/link\" "
            + "android:background=\"@drawable/panel\" android:drawableStart=\"@drawable/ic_arrow\" "
            + "android:padding=\"@dimen/gap\" android:maxLines=\"%s\"/>";
    write(main.resolve("layout/row.xml"), String.format(layout, 1));
    write(debug.resolve("layout/row.xml"), String.format(layout, 2));

    new ResourceCompiler().compile(List.of(main.toFile(), debug.toFile()), "sample.generated",
        "sample", null, null, 21, false, temporaryDirectory.resolve("generated").toFile(),
        temporaryDirectory.resolve("report").toFile());

    String generated =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertContains(generated, ".setText(X2cModule.values(context).getText(\"appTitle\"));");
    assertContains(generated, "X2cModule.values(context).getColorStateList(\"link\")");
    assertContains(generated, "X2cModule.values(context).getDrawable(context, \"panel\")");
    assertContains(generated, "px(X2cModule.values(context).getDimension(context, \"gap\"))");
    assertContains(generated, ".setMaxLines(2);");
    assertNotContains(generated, ".setMaxLines(1);");
    assertGeneratedSourcesCompile();

    write(main.resolve("layout-land/row.xml"), String.format(layout, 1));
    assertContains(
        expectFailure(() -> compile(main, null, null, false)).getMessage(), "x2cEnable=false");
  }

  @Test
  public void resolvesValueAliasesInsteadOfShowingTheReference() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(res.resolve("values/values.xml"),
        "<resources><string name=\"b\">@string/a</string><string name=\"a\">@string/c</string>"
            + "<string name=\"c\" formatted=\"false\">Hi</string>"
            + "<string name=\"handle\">\\@user</string><string name=\"plain\">@user</string>"
            + "<color name=\"y\">@color/x</color><color name=\"x\">#123456</color>"
            + "<dimen name=\"d2\">@dimen/d1</dimen><dimen name=\"d1\">3dp</dimen>"
            + "<integer name=\"i2\">@integer/i1</integer><integer name=\"i1\">010</integer>"
            + "<bool name=\"f2\">@bool/f1</bool><bool name=\"f1\">true</bool>"
            + "<integer-array name=\"n\"><item>010</item><item>08</item></integer-array>"
            + "<string name=\"java\">%d</string><string name=\"null\">x</string></resources>");
    compile(res, null);
    String values =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cValues.java"));
    assertContains(values, "String b = \"Hi\";");
    assertContains(values, "String handle = \"@user\";");
    assertContains(values, "String plain = \"@user\";");
    assertContains(values, "int y = 0xFF123456;");
    assertContains(values, "int i2 = 10;");
    assertContains(values, "boolean f2 = true;");
    assertContains(values, "new int[] {10, 8}");
    assertGeneratedSourcesCompile();

    for (String[] invalid : new String[][] {
        {"<string name=\"a\">@string/b</string><string name=\"b\">@string/a</string>", "Cyclic"},
        {"<string name=\"a\">@string/none</string>", "unknown @string/none"},
        {"<string name=\"a\">@android:string/ok</string>", "may only refer to another @string/"},
        {"<color name=\"a\">?attr/colorPrimary</color>", "may only refer to another @color/"},
        {"<string name=\"a\">@string/b</string><string name=\"a\">x</string>"
            + "<string name=\"b\">y</string>", "Duplicate string"}}) {
      write(res.resolve("values/values.xml"), "<resources>" + invalid[0] + "</resources>");
      assertContains(expectFailure(() -> compile(res, null)).getMessage(), invalid[1]);
    }
  }

  @Test
  public void drawablesStartInTheStateXmlInflationProduces() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    String ns = " xmlns:android=\"http://schemas.android.com/apk/res/android\" ";
    String shape = "<shape><solid android:color=\"#f00\"/></shape>";
    write(res.resolve("drawable/arrow.xml"),
        "<rotate" + ns + "android:fromDegrees=\"45\" android:toDegrees=\"45\">" + shape + "</rotate>");
    write(res.resolve("drawable/ring.xml"),
        "<shape" + ns + "android:shape=\"ring\" android:useLevel=\"false\">"
            + "<stroke android:width=\"0.1dp\" android:color=\"#f00\"/></shape>");
    write(res.resolve("drawable/bar.xml"),
        "<scale" + ns + "android:scaleWidth=\"100%\">" + shape + "</scale>");
    write(res.resolve("drawable/levels.xml"),
        "<level-list" + ns + "><item>" + shape + "</item></level-list>");
    compile(res, null);
    String drawables =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cDrawables.java"));
    assertBefore(drawables, "drawable.setPivotYRelative", "drawable.setLevel(1);");
    assertContains(drawables, "protected boolean onLevelChange(int level)");
    assertNotContains(drawables, "setUseLevel(false)");
    assertContains(drawables, "drawable.setStroke(px(");
    assertContains(drawables, "Gravity.LEFT, 1.0f, -1.0f)");
    assertContains(drawables, "drawable.addLevel(0, 0,");
    assertGeneratedSourcesCompile();

    write(res.resolve("drawable/levels.xml"),
        "<level-list" + ns + "><item android:drawable=\"@color/x\"/></level-list>");
    assertContains(expectFailure(() -> compile(res, null)).getMessage(), "levels.xml");
    write(res.resolve("drawable/levels.xml"), "<shape" + ns
        + "><corners android:radius=\"?android:dialogCornerRadius\"/></shape>");
    assertContains(expectFailure(() -> compile(res, null)).getMessage(), "?android:dialogCornerRadius");
  }

  @Test
  public void widgetDefaultsAndSetterOrderFollowTheXmlConstructors() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    String size = "android:layout_width=\"wrap_content\" android:layout_height=\"wrap_content\" ";
    write(res.resolve("values/v.xml"), "<resources><bool name=\"one\">true</bool></resources>");
    write(res.resolve("layout/form.xml"),
        "<RadioGroup xmlns:android=\"http://schemas.android.com/apk/res/android\" "
            + "xmlns:tools=\"http://schemas.android.com/tools\" tools:context=\".Form\" " + size + ">"
            + "<Button " + size + "android:minHeight=\"0dp\" android:minWidth=\"0dp\"/>"
            + "<TextView " + size + "android:maxLines=\"2\" android:singleLine=\"false\"/>"
            + "<TextView " + size + "android:maxLines=\"3\" android:singleLine=\"true\" "
            + "tools:text=\"sample\"/>"
            + "<TextView " + size + "android:lines=\"4\" android:singleLine=\"@bool/one\"/>"
            + "<RatingBar " + size + "android:rating=\"3\" android:numStars=\"10\"/>"
            + "<ImageView " + size + "android:enabled=\"false\"/>"
            + "<RelativeLayout " + size + "><View " + size + "android:layout_below=\"@+id/tvHead\"/>"
            + "<TextView android:id=\"@id/tvHead\" " + size + "/></RelativeLayout>"
            + "<TableLayout " + size + "><TableRow><TextView android:text=\"x\"/></TableRow>"
            + "</TableLayout></RadioGroup>");
    compile(res, null);
    String layout =
        Files.readString(temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
    assertNotContains(layout, "setOrientation(");
    assertContains(layout, "view1.setMinHeight(");
    assertContains(layout, "view1.setMinWidth(");
    assertBefore(layout, "view2.setSingleLine(false);", "view2.setMaxLines(2);");
    assertBefore(layout, "view3.setMaxLines(3);", "view3.setSingleLine(true);");
    assertContains(layout, "view3.setEllipsize(TextUtils.TruncateAt.END);");
    assertBefore(layout, "view4.setSingleLine(false);", "view4.setLines(4);");
    assertBefore(layout, "view4.setLines(4);", "view4.setSingleLine(true);");
    assertBefore(layout, "view5.setNumStars(10);", "view5.setStepSize(0.5f);");
    assertBefore(layout, "view5.setStepSize(0.5f);", "view5.setRating(");
    assertNotContains(layout, "setEnabled(");
    assertContains(layout, "R2.id.tvHead");
    assertNotContains(layout, "sample\"");
    assertGeneratedSourcesCompile();
  }

  @Test
  public void rejectsColorSelectorAsBackgroundWithoutBlamingTheHost() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    String ns = " xmlns:android=\"http://schemas.android.com/apk/res/android\" ";
    write(res.resolve("color/tint.xml"),
        "<selector" + ns + "><item android:color=\"#f00\"/></selector>");
    write(res.resolve("layout/a.xml"), "<View" + ns + "android:layout_width=\"1dp\" "
        + "android:layout_height=\"1dp\" android:background=\"@color/tint\"/>");
    for (boolean pluginMode : new boolean[] {true, false}) {
      assertContains(expectFailure(() -> compile(res, null, null, pluginMode)).getMessage(),
          "color selector cannot be a background");
    }
  }

  @Test
  public void largeResourceSetsStayBelowTheMethodSizeLimit() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    StringBuilder values = new StringBuilder("<resources>");
    for (int index = 0; index < 3000; index++) {
      values.append("<string name=\"text_").append(index).append("\">v").append(index)
          .append("</string><item type=\"id\" name=\"view_").append(index).append("\"/>");
    }
    write(res.resolve("values/values.xml"), values.append("</resources>").toString());
    for (boolean pluginMode : new boolean[] {true, false}) {
      deleteTree(temporaryDirectory.resolve("generated"));
      compile(res, null, null, pluginMode);
      assertGeneratedSourcesCompile();
    }
  }

  @Test
  public void hugeLayoutsAreDividedIntoMethods() throws Exception {
    String view = """
        <TextView android:id="@+id/item_%d" android:layout_width="match_parent"
            android:layout_height="48dp" android:layout_marginTop="8dp" android:paddingStart="16dp"
            android:paddingEnd="16dp" android:gravity="center_vertical" android:maxLines="2"
            android:ellipsize="end" android:text="Item %d" android:textColor="#FF123456"
            android:textSize="14sp" android:background="#FFFFFFFF" android:elevation="2dp" />
        """;
    StringBuilder wide = new StringBuilder();
    for (int index = 0; index < 2000; index++) wide.append(String.format(view, index, index));
    // Every level has siblings before and after the nested container.
    StringBuilder deep = new StringBuilder();
    for (int index = 0; index < 150; index++) {
      deep.append(String.format(view, index, index)).append("<FrameLayout ").append(SIZE).append(">")
          .append(String.format(view, index, index)).append("<LinearLayout ").append(SIZE).append(">");
    }
    for (int index = 0; index < 150; index++) {
      deep.append("</LinearLayout></FrameLayout>").append(String.format(view, index, index));
    }
    StringBuilder radio = new StringBuilder();
    for (int index = 0; index < 400; index++) {
      radio.append(String.format(view, index, index).replace("TextView", "RadioButton"));
    }
    Path res = temporaryDirectory.resolve("res");
    write(res.resolve("layout/wide.xml"), hugeRoot("LinearLayout", "", wide));
    write(res.resolve("layout/deep.xml"), hugeRoot("LinearLayout", "", deep));
    write(res.resolve("layout/radio.xml"),
        hugeRoot("RadioGroup", "android:checkedButton=\"@id/item_399\"", radio));
    write(res.resolve("layout/small.xml"), hugeRoot("LinearLayout", "", String.format(view, 1, 1)));
    for (boolean pluginMode : new boolean[] {true, false}) {
      deleteTree(temporaryDirectory.resolve("generated"));
      compile(res, null, null, pluginMode);
      assertGeneratedSourcesCompile();
      String layouts = Files.readString(
          temporaryDirectory.resolve("generated/sample/generated/X2cLayouts.java"));
      assertTrue(assertSameTreeWhenInlined(layouts, "wide") == 2001, "All Views are created");
      assertTrue(assertSameTreeWhenInlined(layouts, "deep") == 1 + 150 * 5, "All Views are created");
      assertTrue(assertSameTreeWhenInlined(layouts, "radio") == 401, "All Views are created");
      assertTrue(assertSameTreeWhenInlined(layouts, "small") == 2, "All Views are created");
      assertTrue(!layouts.contains("small$part"), "Small layouts stay one method");
      for (String name : List.of("wide", "deep", "radio")) {
        assertContains(layouts, "private static void " + name + "$part");
      }
      List<String> radioBody = inlined(layouts, "radio");
      assertContains(radioBody.get(radioBody.size() - 2), "view0.check(");
    }
  }

  private static final String SIZE =
      "android:layout_width=\"match_parent\" android:layout_height=\"wrap_content\"";

  private static String hugeRoot(String tag, String attributes, CharSequence children) {
    return "<" + tag + " xmlns:android=\"http://schemas.android.com/apk/res/android\" " + SIZE + " "
        + attributes + ">" + children + "</" + tag + ">";
  }

  /** Checks creation order, nesting and variable visibility; returns the number of Views. */
  private static int assertSameTreeWhenInlined(String layouts, String name) {
    var create = java.util.regex.Pattern.compile("(\\w+) (view\\d+) = new \\1\\(context\\);");
    var add = java.util.regex.Pattern.compile("(view\\d+)\\.addView\\((view\\d+), .*");
    var open = new java.util.ArrayDeque<String>();
    int created = 0;
    for (String line : inlined(layouts, name)) {
      var matcher = create.matcher(line);
      if (matcher.matches()) {
        assertEquals("view" + created++, matcher.group(2));
        open.push(matcher.group(2));
        continue;
      }
      matcher = add.matcher(line);
      if (matcher.matches()) {
        assertEquals(open.pop(), matcher.group(2));
        assertEquals(open.peek(), matcher.group(1));
      }
    }
    assertEquals("[view0]", open.toString());
    return created;
  }

  /** Trimmed statements of a layout method with its helper calls replaced by the helper bodies. */
  private static List<String> inlined(String layouts, String method) {
    String signature = " " + method + "(Context context, ";
    int start = layouts.indexOf(signature);
    assertTrue(start >= 0 && layouts.indexOf(signature, start + 1) < 0, "One method " + method);
    int body = layouts.indexOf('\n', start) + 1;
    List<String> result = new java.util.ArrayList<>();
    for (String line : layouts.substring(body, layouts.indexOf("\n    }\n", body)).split("\n")) {
      String statement = line.trim();
      if (statement.matches("\\w+\\$part\\d+\\(context, view\\d+\\);")) {
        result.addAll(inlined(layouts, statement.substring(0, statement.indexOf('('))));
      } else {
        result.add(statement);
      }
    }
    return result;
  }

  @Test
  public void keepsReportsOfOtherTasks() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(res.resolve("values/values.xml"), "<resources><string name=\"a\">b</string></resources>");
    write(temporaryDirectory.resolve("report/activities.json"), "{}");
    compile(res, null);
    assertTrue(Files.exists(temporaryDirectory.resolve("report/activities.json")),
        "The report directory is shared with the packaging tasks");
  }

  @Test
  public void rejectsExternalEntities() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    write(
        res.resolve("values/content.xml"),
        """
        <!DOCTYPE resources [<!ENTITY secret SYSTEM "file:///etc/passwd">]>
        <resources><string name="title">&secret;</string></resources>
        """);
    assertContains(expectFailure(() -> compile(res, null)).getMessage(), "Cannot parse XML");
  }

  @Test
  public void verifiesBitmapDigestAgainstLock() throws Exception {
    Path res = temporaryDirectory.resolve("res");
    writePng(res.resolve("drawable/hero.png"));
    Path lock = temporaryDirectory.resolve("x2c-assets.lock.json");
    write(
        lock,
        """
        {
          "schema": 1,
          "assets": [{
            "name": "hero",
            "url": "https://cdn.example.invalid/wrong.png",
            "sha256": "deadbeef",
            "mime": "image/png",
            "bytes": 13
          }]
        }
        """);
    assertContains(expectFailure(() -> compile(res, lock)).getMessage(), "does not match");
  }

  @Test
  public void rejectsManifestComponents() throws Exception {
    Path manifest = temporaryDirectory.resolve("AndroidManifest.xml");
    write(
        manifest,
        """
        <manifest xmlns:android="http://schemas.android.com/apk/res/android">
            <application><service android:name=".SyncService" /></application>
        </manifest>
        """);
    ResourceCompilationException failure =
        expectFailure(() -> new ManifestVerifier().verify(List.of(manifest.toFile())));
    assertContains(failure.getMessage(), "cannot preserve <application>");
  }

  @Test
  public void allowsManifestComponentsInNormalMode() throws Exception {
    Path manifest = temporaryDirectory.resolve("AndroidManifest.xml");
    write(
        manifest,
        """
        <manifest xmlns:android="http://schemas.android.com/apk/res/android">
            <application><activity android:name=".LibraryActivity" /></application>
        </manifest>
        """);
    new ManifestVerifier().verify(List.of(manifest.toFile()), false);
  }

  private void compile(Path res, Path lock) throws IOException {
    compile(res, lock, null);
  }

  private void compile(Path res, Path lock, Path customViews) throws IOException {
    compile(res, lock, customViews, true);
  }

  private void compile(Path res, Path lock, Path customViews, boolean pluginMode)
      throws IOException {
    new ResourceCompiler()
        .compile(
            List.of(res.toFile()),
            "sample.generated",
            "sample",
            lock == null ? null : lock.toFile(),
            customViews == null ? null : customViews.toFile(),
            21,
            pluginMode,
            temporaryDirectory.resolve("generated").toFile(),
            temporaryDirectory.resolve("report").toFile());
  }

  private static ResourceCompilationException expectFailure(ThrowingRunnable action)
      throws Exception {
    try {
      action.run();
    } catch (ResourceCompilationException expected) {
      return expected;
    }
    throw new AssertionError("Expected ResourceCompilationException");
  }

  private static void assertContains(String value, String expected) {
    if (!value.contains(expected)) {
      throw new AssertionError("Expected value to contain '" + expected + "': " + value);
    }
  }

  private static void assertNotContains(String value, String unexpected) {
    if (value.contains(unexpected)) {
      throw new AssertionError("Expected value not to contain '" + unexpected + "': " + value);
    }
  }

  private static void assertFalse(boolean value, String message) {
    if (value) {
      throw new AssertionError(message);
    }
  }

  private static void assertTrue(boolean value, String message) {
    if (!value) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(String expected, String actual) {
    if (!expected.equals(actual)) {
      throw new AssertionError("Expected " + expected + " but got " + actual);
    }
  }

  private static int generatedIntConstant(String source, String name) {
    String marker = "public static final int " + name + " = ";
    int start = source.indexOf(marker);
    if (start < 0) {
      throw new AssertionError("Missing generated constant: " + name);
    }
    start += marker.length();
    int end = source.indexOf(';', start);
    if (end < 0) {
      throw new AssertionError("Unterminated generated constant: " + name);
    }
    return (int) Long.parseLong(source.substring(start + 2, end), 16);
  }

  private static void assertBefore(String value, String first, String second) {
    int firstIndex = value.indexOf(first);
    int secondIndex = value.indexOf(second);
    if (firstIndex < 0 || secondIndex < 0 || firstIndex >= secondIndex) {
      throw new AssertionError("Expected '" + first + "' before '" + second + "': " + value);
    }
  }

  private static void write(Path path, String value) throws IOException {
    Files.createDirectories(path.getParent());
    Files.writeString(path, value, StandardCharsets.UTF_8);
  }

  private static void writePng(Path path) throws IOException {
    Files.createDirectories(path.getParent());
    Files.write(
        path,
        Base64.getDecoder()
            .decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAAXNSR0IArs4c6QAAAERlWElmTU0AKgAAAAgAAYdpAAQAAAABAAAAGgAAAAAAA6ABAAMAAAABAAEAAKACAAQAAAABAAAAAqADAAQAAAABAAAAAgAAAADtGLyqAAAAF0lEQVQIHWPmnxshefkH44+fvx49fgYAMDIIg/FV88QAAAAASUVORK5CYII="));
  }

  private Path compileJava(Map<String, String> sources) throws IOException {
    Path sourceRoot = temporaryDirectory.resolve("bytecode-source");
    Path classRoot = temporaryDirectory.resolve("bytecode-classes");
    Files.createDirectories(classRoot);
    for (Map.Entry<String, String> source : sources.entrySet()) {
      write(sourceRoot.resolve(source.getKey()), source.getValue());
    }
    var compiler = ToolProvider.getSystemJavaCompiler();
    if (compiler == null) {
      throw new AssertionError("Tests require a JDK Java compiler");
    }
    String[] arguments = new String[4 + sources.size()];
    arguments[0] = "-d";
    arguments[1] = classRoot.toString();
    arguments[2] = "-source";
    arguments[3] = "17";
    int index = 4;
    for (String source : sources.keySet().stream().sorted().toList()) {
      arguments[index++] = sourceRoot.resolve(source).toString();
    }
    int result = compiler.run(null, null, null, arguments);
    if (result != 0) {
      throw new AssertionError("Fixture Java compilation failed with exit code " + result);
    }
    return classRoot;
  }

  private static String treeDigest(Path root) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    try (var paths = Files.walk(root)) {
      for (Path path : paths.filter(Files::isRegularFile).sorted().toList()) {
        digest.update(root.relativize(path).toString().getBytes(StandardCharsets.UTF_8));
        digest.update(Files.readAllBytes(path));
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void deleteTree(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var paths = Files.walk(root)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
