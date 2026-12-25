package dev.x2c.compiler.resource;

import static dev.x2c.compiler.resource.JavaExpressions.*;

import java.util.Map;

/** Generates the private adapter between generated implementation classes and x2c-runtime. */
final class ResourceProviderSourceGenerator {
    private ResourceProviderSourceGenerator() {}

    static String generateResourceProvider(String packageName, Model model, boolean pluginMode) {
        JavaSource out = new JavaSource(packageName, "X2cResourceProviderImpl");
        out.line("import android.content.Context;");
        out.line("import android.content.res.ColorStateList;");
        out.line("import android.content.res.Resources;");
        out.line("import android.graphics.drawable.Drawable;");
        out.line("import dev.x2c.runtime.X2cQuantity;");
        out.line("import dev.x2c.runtime.X2cResourceProvider;");
        if (!pluginMode) {
            out.line("import dev.x2c.runtime.X2C;");
            out.line("import java.util.Objects;");
            out.line("import java.util.concurrent.ConcurrentHashMap;");
            out.line("import java.util.concurrent.ConcurrentMap;");
        }
        out.blank();
        out.open("final class X2cResourceProviderImpl implements X2cResourceProvider");

        if (!pluginMode) {
            out.line("private final Context context;");
            out.line("private final X2cResourceProvider host;");
            out.line("private final ConcurrentMap<String, Integer> identifiers = new ConcurrentHashMap<String, Integer>();");
            out.blank();
            out.open("X2cResourceProviderImpl(Context context)");
            out.line("Context application = Objects.requireNonNull(context, \"context\").getApplicationContext();");
            out.line("this.context = application == null ? context : application;");
            out.line("this.host = X2C.hostResourceProvider(this.context);");
            out.close();
        }

        generateIdentifier(out, model, pluginMode);
        if (pluginMode) {
            generateDesugaredDefaultBridges(out);
            generateStrings(out, model);
            generateColors(out, model);
            generateBooleans(out, model);
            generateIntegers(out, model);
            generateDimensions(out, model);
            generateFractions(out, model);
            generateStringArrays(out, model);
            generateIntegerArrays(out, model);
            generateTypedArrays(out, model);
            generatePlurals(out, model);
            generateDrawables(out, model);
        } else {
            generateHostDelegates(out);
        }

        out.blank();
        out.open("private static IllegalArgumentException unknown(String type, String name)");
        out.line("return new IllegalArgumentException(\"Unknown X2C resource @" + packageName
                + ":\" + type + \"/\" + name);");
        out.close();
        out.close();
        return out.toString();
    }

    /**
     * Interface default methods are desugared independently in the host APK and plugin DEX.
     * Emitting concrete methods avoids AbstractMethodError across that ClassLoader boundary.
     */
    private static void generateDesugaredDefaultBridges(JavaSource out) {
        out.blank();
        out.line("@Override");
        out.open("public int findIdentifier(String type, String name)");
        out.open("try");
        out.line("return getIdentifier(type, name);");
        out.close();
        out.open("catch (IllegalArgumentException | Resources.NotFoundException missing)");
        out.line("return 0;");
        out.close();
        out.close();
        out.blank();
        out.line("@Override");
        out.open("public boolean hasResource(String type, String name)");
        out.line("return findIdentifier(type, name) != 0;");
        out.close();
        out.blank();
        out.line("@Override");
        out.open("public CharSequence getText(String name)");
        out.line("return getString(name);");
        out.close();
        out.blank();
        out.line("@Override");
        out.open("public int getDimensionPixelOffset(Context context, String name)");
        out.line("return (int) getDimension(context, name);");
        out.close();
        out.blank();
        out.line("@Override");
        out.open("public int getDimensionPixelSize(Context context, String name)");
        out.line("float value = getDimension(context, name);");
        out.line("int rounded = (int) (value + 0.5f);");
        out.line("if (rounded != 0) return rounded;");
        out.line("if (value == 0f) return 0;");
        out.line("return value > 0f ? 1 : -1;");
        out.close();
        out.blank();
        out.line("@Override");
        out.open("public CharSequence[] getTextArray(String name)");
        out.line("return getStringArray(name);");
        out.close();
        out.blank();
        out.line("@Override");
        out.open("public int[] getIntArray(String name)");
        out.line("return getIntegerArray(name);");
        out.close();
        out.blank();
        out.line("@Override");
        out.open("public CharSequence getQuantityText(String name, X2cQuantity quantity)");
        out.line("return getPlural(name, quantity);");
        out.close();
        out.blank();
        out.line("@Override");
        out.open("public String getQuantityString(String name, X2cQuantity quantity, Object... arguments)");
        out.line("return getPlural(name, quantity, arguments);");
        out.close();
    }

    /**
     * Normal mode: the merged host resource table owns every value, so app overrides, qualifiers and
     * styled text behave as in any other AAR. Only undeclared names are rejected here.
     */
    private static void generateHostDelegates(JavaSource out) {
        String[][] methods = {
            {"CharSequence", "getText", "string", "String name", "name"},
            {"String", "getString", "string", "String name, Object... arguments", "name, arguments"},
            {"int", "getColor", "color", "String name", "name"},
            {"ColorStateList", "getColorStateList", "color", "String name", "name"},
            {"boolean", "getBoolean", "bool", "String name", "name"},
            {"int", "getInteger", "integer", "String name", "name"},
            {"float", "getDimension", "dimen", "Context context, String name", "context, name"},
            {"int", "getDimensionPixelOffset", "dimen", "Context context, String name", "context, name"},
            {"int", "getDimensionPixelSize", "dimen", "Context context, String name", "context, name"},
            {"float", "getFraction", "fraction", "String name, float base, float parentBase",
                    "name, base, parentBase"},
            {"String[]", "getStringArray", "array", "String name", "name"},
            {"CharSequence[]", "getTextArray", "array", "String name", "name"},
            {"int[]", "getIntegerArray", "array", "String name", "name"},
            {"int[]", "getIntArray", "array", "String name", "name"},
            {"Object[]", "getArray", "array", "Context context, String name", "context, name"},
            {"String", "getPlural", "plurals", "String name, X2cQuantity quantity, Object... arguments",
                    "name, quantity, arguments"},
            {"CharSequence", "getQuantityText", "plurals", "String name, X2cQuantity quantity",
                    "name, quantity"},
            {"String", "getQuantityString", "plurals",
                    "String name, X2cQuantity quantity, Object... arguments",
                    "name, quantity, arguments"},
            {"Drawable", "getDrawable", "drawable", "Context context, String name", "context, name"},
        };
        for (String[] method : methods) {
            out.blank();
            out.line("@Override");
            out.open("public " + method[0] + " " + method[1] + "(" + method[3] + ")");
            out.line("requireDeclared(\"" + method[2] + "\", name);");
            out.line("return host." + method[1] + "(" + method[4] + ");");
            out.close();
        }
    }

    private static java.util.TreeMap<String, String> cases(
            Iterable<String> names, java.util.function.Function<String, String> statement) {
        java.util.TreeMap<String, String> cases = new java.util.TreeMap<String, String>();
        for (String name : names) cases.put(name, statement.apply(name));
        return cases;
    }

    private static void generateIdentifier(JavaSource out, Model model, boolean pluginMode) {
        out.blank();
        out.line("@Override");
        out.open("public int getIdentifier(String type, String name)");
        if (!pluginMode) {
            out.line("requireDeclared(type, name);");
            out.line("String key = type + '/' + name;");
            out.line("Integer cached = identifiers.get(key);");
            out.line("if (cached != null) return cached.intValue();");
            out.open("synchronized (identifiers)");
            out.line("cached = identifiers.get(key);");
            out.line("if (cached != null) return cached.intValue();");
            out.line("int identifier = context.getResources().getIdentifier(name, type, context.getPackageName());");
            out.line("if (identifier == 0) throw new Resources.NotFoundException(\"Missing host resource @\" + type + \"/\" + name + \" in \" + context.getPackageName());");
            out.line("identifiers.put(key, Integer.valueOf(identifier));");
            out.line("return identifier;");
            out.close();
            out.close();
            out.blank();
            out.open("private static void requireDeclared(String type, String name)");
            out.line("switch (type) {");
            out.indent();
            for (String type : model.r2Ids.keySet()) {
                out.line("case " + javaString(type) + ": requireDeclared_" + javaName(type) + "(name); return;");
            }
            out.line("default: throw unknown(type, name);");
            out.unindent();
            out.line("}");
            out.close();
            for (Map.Entry<String, Map<String, Integer>> type : model.r2Ids.entrySet()) {
                String method = "requireDeclared_" + javaName(type.getKey());
                out.blank();
                out.nameSwitch("private static void " + method + "(String name)", method, "void",
                        "String name", "name", cases(type.getValue().keySet(), name -> "return;"),
                        "throw unknown(" + javaString(type.getKey()) + ", name);");
            }
            return;
        }
        out.line("switch (type) {");
        out.indent();
        for (String type : model.r2Ids.keySet()) {
            out.line("case " + javaString(type) + ": return identifier_" + javaName(type) + "(name);");
        }
        out.line("default: throw unknown(type, name);");
        out.unindent();
        out.line("}");
        out.close();
        for (Map.Entry<String, Map<String, Integer>> type : model.r2Ids.entrySet()) {
            String method = "identifier_" + javaName(type.getKey());
            out.blank();
            out.nameSwitch("private static int " + method + "(String name)", method, "int",
                    "String name", "name", cases(type.getValue().keySet(),
                            name -> "return R2." + type.getKey() + "." + javaName(name) + ";"),
                    "throw unknown(" + javaString(type.getKey()) + ", name);");
        }
    }

    private static void generateStrings(JavaSource out, Model model) {
        lookup(out, "String", "getString", "String name, Object... arguments", "name, arguments",
                "string", cases(model.strings.keySet(), name -> {
                    String field = "X2cValues.Strings." + javaName(name);
                    return containsFormatSpecifier(model.strings.get(name))
                            ? "return arguments.length == 0 ? " + field + " : X2cValues.Strings.format_"
                                    + javaName(name) + "(arguments);"
                            : "return " + field + ";";
                }));
    }

    private static void generateColors(JavaSource out, Model model) {
        out.blank();
        out.line("@Override");
        out.open("public int getColor(String name)");
        out.line("return getColorStateList(name).getDefaultColor();");
        out.close();
        lookup(out, "ColorStateList", "getColorStateList", "String name", "name", "color",
                cases(model.colorKinds.keySet(), name -> "selector".equals(model.colorKinds.get(name))
                        ? "return X2cColorStateLists." + javaName(name) + "();"
                        : "return ColorStateList.valueOf(X2cValues.Colors." + javaName(name) + ");"));
    }

    private static void generateBooleans(JavaSource out, Model model) {
        lookup(out, "boolean", "getBoolean", "String name", "name", "bool",
                cases(model.bools.keySet(), name -> "return X2cValues.Bools." + javaName(name) + ";"));
    }

    private static void generateIntegers(JavaSource out, Model model) {
        lookup(out, "int", "getInteger", "String name", "name", "integer",
                cases(model.integers.keySet(),
                        name -> "return X2cValues.Integers." + javaName(name) + ";"));
    }

    private static void generateDimensions(JavaSource out, Model model) {
        lookup(out, "float", "getDimension", "Context context, String name", "context, name", "dimen",
                cases(model.dimens.keySet(),
                        name -> "return X2cValues.Dimens." + javaName(name) + "(context);"));
    }

    private static void generateFractions(JavaSource out, Model model) {
        lookup(out, "float", "getFraction", "String name, float base, float parentBase",
                "name, base, parentBase", "fraction", cases(model.fractions.keySet(),
                        name -> "return X2cValues.Fractions." + javaName(name) + "(base, parentBase);"));
    }

    private static void generateStringArrays(JavaSource out, Model model) {
        lookup(out, "String[]", "getStringArray", "String name", "name", "string-array",
                cases(model.stringArrays.keySet(),
                        name -> "return X2cValues.StringArrays." + javaName(name) + "();"));
    }

    private static void generateIntegerArrays(JavaSource out, Model model) {
        lookup(out, "int[]", "getIntegerArray", "String name", "name", "integer-array",
                cases(model.integerArrays.keySet(),
                        name -> "return X2cValues.IntegerArrays." + javaName(name) + "();"));
    }

    private static void generateTypedArrays(JavaSource out, Model model) {
        lookup(out, "Object[]", "getArray", "Context context, String name", "context, name", "array",
                cases(model.typedArrays.keySet(),
                        name -> "return X2cValues.TypedArrays." + javaName(name) + "(context);"));
    }

    private static void generatePlurals(JavaSource out, Model model) {
        lookup(out, "String", "getPlural", "String name, X2cQuantity quantity, Object... arguments",
                "name, quantity, arguments", "plurals", cases(model.plurals.keySet(),
                        name -> "return X2cValues.Plurals." + javaName(name)
                                + "(X2cValues.Quantity.valueOf(quantity.name()), arguments);"));
    }

    private static void generateDrawables(JavaSource out, Model model) {
        java.util.TreeMap<String, String> cases = new java.util.TreeMap<String, String>();
        for (Map.Entry<String, String> item : model.drawableKinds.entrySet()) {
            if (!"bitmap".equals(item.getValue())) {
                cases.put(item.getKey(),
                        "return X2cDrawables." + javaName(item.getKey()) + "(context);");
            }
        }
        lookup(out, "Drawable", "getDrawable", "Context context, String name", "context, name",
                "drawable (CDN bitmaps use image())", cases);
    }

    private static void lookup(JavaSource out, String returnType, String method, String parameters,
            String arguments, String type, java.util.TreeMap<String, String> cases) {
        out.blank();
        out.line("@Override");
        out.nameSwitch("public " + returnType + " " + method + "(" + parameters + ")", method,
                returnType, parameters, arguments, cases, "throw unknown(\"" + type + "\", name);");
    }
}
