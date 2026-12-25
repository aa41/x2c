package dev.x2c.compiler.resource;

import static dev.x2c.compiler.resource.FileSupport.fail;
import static dev.x2c.compiler.resource.ResourceValueParser.*;
import static dev.x2c.compiler.resource.XmlSupport.*;
import static dev.x2c.compiler.resource.CollectionSupport.setOf;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.TreeMap;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

/** Parses and validates values XML into the shared compilation model. */
final class ValuesResourceParser {
    private static final Set<String> UNSUPPORTED_STYLE_RESOURCE_TYPES = setOf("attr", "declare-styleable");

    private ValuesResourceParser() {}

    static void parseValues(ResourceFile source, Model model, boolean pluginMode) {
        Document document = parseXml(source.file);
        if (pluginMode) {
            rejectThemeSyntax(source.file, document);
        }
        Element root = document.getDocumentElement();
        requireTag(source.file, root, "resources");
        rejectAttributes(source.file, root, setOf());
        for (Element element : childElements(root)) {
            String type = element.getTagName();
            if (UNSUPPORTED_STYLE_RESOURCE_TYPES.contains(type)) {
                if (pluginMode) {
                    throw fail(source.file, "style/theme/styleable resources are not supported in strict JAR mode: <"
                            + type + ">");
                }
                // The normal AAR keeps the original resource file for AAPT2. X2C does not need to
                // model declarations that are only used to make custom XML attributes linkable.
                continue;
            }
            if (type.equals("style")) {
                parseStyle(source, element, model);
                continue;
            }
            String name = requireResourceName(source.file, element);
            switch (type) {
                case "string":
                    rejectAttributes(source.file, element, setOf("name", "translatable", "formatted"));
                    rejectChildElements(source.file, element);
                    if (parseAlias(source.file, element, "string", name, model)) break;
                    putUnique(model.strings, name,
                            decodeAndroidString(source.file, element.getTextContent()),
                            source.file, "string");
                    break;
                case "color":
                    rejectAttributes(source.file, element, setOf("name"));
                    rejectChildElements(source.file, element);
                    registerColorName(model, name, "scalar", source.file);
                    if (parseAlias(source.file, element, "color", name, model)) break;
                    putUnique(model.colors, name, parseColor(source.file, element.getTextContent()), source.file, "color");
                    break;
                case "bool":
                    rejectAttributes(source.file, element, setOf("name"));
                    rejectChildElements(source.file, element);
                    if (parseAlias(source.file, element, "bool", name, model)) break;
                    String value = element.getTextContent().trim();
                    if (!value.equals("true") && !value.equals("false")) {
                        throw fail(source.file, "bool " + name + " must be true or false");
                    }
                    putUnique(model.bools, name, Boolean.valueOf(value), source.file, "bool");
                    break;
                case "integer":
                    rejectAttributes(source.file, element, setOf("name"));
                    rejectChildElements(source.file, element);
                    if (parseAlias(source.file, element, "integer", name, model)) break;
                    try {
                        putUnique(model.integers, name, Integer.valueOf(element.getTextContent().trim()), source.file, "integer");
                    } catch (NumberFormatException error) {
                        throw fail(source.file, "integer " + name + " is outside the signed 32-bit range");
                    }
                    break;
                case "dimen":
                    rejectAttributes(source.file, element, setOf("name"));
                    rejectChildElements(source.file, element);
                    if (parseAlias(source.file, element, "dimen", name, model)) break;
                    putUnique(model.dimens, name, parseDimension(source.file, element.getTextContent()), source.file, "dimen");
                    break;
                case "item":
                    rejectAttributes(source.file, element, setOf("name", "type"));
                    rejectChildElements(source.file, element);
                    String itemType = element.getAttribute("type");
                    if (!itemType.equals("id")) {
                        throw fail(source.file, "Only <item type=\"id\"> is supported; got type=" + itemType);
                    }
                    if (!element.getTextContent().trim().isEmpty()) {
                        throw fail(source.file, "<item type=\"id\"> must not contain a value: " + name);
                    }
                    model.declaredIds.add(name);
                    break;
                case "string-array": parseStringArray(source.file, element, name, model); break;
                case "integer-array": parseIntegerArray(source.file, element, name, model); break;
                case "array": parseTypedArray(source.file, element, name, model); break;
                case "plurals": parsePlurals(source.file, element, name, model); break;
                case "fraction":
                    rejectAttributes(source.file, element, setOf("name"));
                    rejectChildElements(source.file, element);
                    putUnique(model.fractions, name, parseFraction(source.file, element.getTextContent()),
                            source.file, "fraction");
                    break;
                default:
                    if (pluginMode) {
                        throw fail(source.file, "Unsupported values resource type: " + type);
                    }
                    // Preserve normal-AAR-only values through AAPT2 without pretending X2C can
                    // expose them from the generated resource provider.
                    break;
            }
        }
    }

    /** AAPT2 reads such text as a reference instead of literal characters. */
    private static final Pattern REFERENCE = Pattern.compile(
            "@[+*]?(?:[A-Za-z_][A-Za-z0-9_.]*:)?[a-z][a-z-]*/\\S+|@(?:null|empty)"
                    + "|\\?(?:[A-Za-z_][A-Za-z0-9_.]*:)?attr/\\S+");

    /** Records {@code <type name="a">@type/b</type>}; false when the element holds a value. */
    private static boolean parseAlias(
            File file, Element element, String type, String name, Model model) {
        String text = element.getTextContent().trim();
        if (!REFERENCE.matcher(text).matches()) return false;
        if (!text.startsWith("@" + type + '/')) {
            throw fail(file, "<" + type + " name=\"" + name + "\"> may only refer to another @" + type
                    + "/ resource of this module, got: " + text);
        }
        putUnique(model.valueAliases, type + '/' + name,
                new ValueAlias(file, referenceName(text, type)), file, type);
        return true;
    }

    /** Copies the value behind every alias, so later stages only see plain values. */
    static void resolveAliases(Model model) {
        for (Map.Entry<String, ValueAlias> alias : model.valueAliases.entrySet()) {
            String type = alias.getKey().substring(0, alias.getKey().indexOf('/'));
            String name = alias.getKey().substring(type.length() + 1);
            Set<String> visited = new java.util.LinkedHashSet<>();
            String target = name;
            ValueAlias next = alias.getValue();
            while (next != null) {
                if (!visited.add(target)) {
                    throw fail(alias.getValue().file, "Cyclic @" + type + " reference: " + visited);
                }
                target = next.target;
                next = model.valueAliases.get(type + '/' + target);
            }
            copyValue(valuesOf(model, type), name, target, type, alias.getValue().file);
        }
    }

    private static <T> void copyValue(
            Map<String, T> values, String name, String target, String type, File file) {
        T value = values.get(target);
        if (value == null) {
            throw fail(file, "@" + type + '/' + name + " refers to unknown @" + type + '/' + target);
        }
        putUnique(values, name, value, file, type);
    }

    private static Map<String, ?> valuesOf(Model model, String type) {
        switch (type) {
            case "string": return model.strings;
            case "color": return model.colors;
            case "bool": return model.bools;
            case "integer": return model.integers;
            case "dimen": return model.dimens;
            default: throw new IllegalStateException("Unhandled X2C compiler case: " + type);
        }
    }

    /**
     * Normal mode: values stay in the AAR and are read through Android Resources, which applies host
     * overrides, locales and night mode. Only the declared names matter, so every construct AAPT2
     * accepts is accepted here and a name may repeat across qualifiers and source sets.
     */
    static void collectValueNames(ResourceFile source, Model model) {
        Element root = parseXml(source.file).getDocumentElement();
        requireTag(source.file, root, "resources");
        for (Element element : childElements(root)) {
            String type = element.getTagName();
            if (type.equals("style")) {
                // Only unqualified styles are inlined; a repeated one is replaced by the later root.
                if (!source.qualified) {
                    model.styles.remove(element.getAttribute("name").trim());
                    parseStyle(source, element, model);
                }
                continue;
            }
            if (type.equals("item")) type = element.getAttribute("type");
            String name = element.getAttribute("name");
            if (!name.matches("[A-Za-z_][A-Za-z0-9_]*")) continue;
            switch (type) {
                case "string": model.strings.putIfAbsent(name, ""); break;
                case "bool": model.bools.putIfAbsent(name, false); break;
                case "integer": model.integers.putIfAbsent(name, 0); break;
                case "dimen": model.dimens.putIfAbsent(name, new Dimension("0", "px")); break;
                case "fraction": model.fractions.putIfAbsent(name, new Fraction("0", false)); break;
                case "id": model.declaredIds.add(name); break;
                case "color":
                    model.colors.putIfAbsent(name, 0);
                    model.colorKinds.putIfAbsent(name, "scalar");
                    break;
                case "drawable":
                    model.drawableKinds.putIfAbsent(name, "host");
                    model.declaredDrawables.add(name);
                    break;
                case "array":
                case "string-array":
                case "integer-array":
                    model.typedArrays.putIfAbsent(name, java.util.Collections.<TypedValueItem>emptyList());
                    break;
                case "plurals":
                    model.plurals.putIfAbsent(name, java.util.Collections.singletonMap("other", ""));
                    break;
                default: break;
            }
        }
    }

    static void parseStringArray(File file, Element element, String name, Model model) {
        rejectAttributes(file, element, setOf("name"));
        List<String> values = new ArrayList<>();
        for (Element item : childElements(element)) {
            requireTag(file, item, "item");
            rejectAttributes(file, item, setOf());
            rejectChildElements(file, item);
            values.add(decodeAndroidString(file, item.getTextContent()));
        }
        putUnique(model.stringArrays, name, values, file, "string-array");
    }

    static void parseIntegerArray(File file, Element element, String name, Model model) {
        rejectAttributes(file, element, setOf("name"));
        List<String> values = new ArrayList<>();
        for (Element item : childElements(element)) {
            requireTag(file, item, "item");
            rejectAttributes(file, item, setOf());
            rejectChildElements(file, item);
            values.add(item.getTextContent().trim());
        }
        putUnique(model.integerArrays, name, values, file, "integer-array");
    }

    static void parseTypedArray(File file, Element element, String name, Model model) {
        rejectAttributes(file, element, setOf("name"));
        List<TypedValueItem> values = new ArrayList<>();
        for (Element item : childElements(element)) {
            requireTag(file, item, "item");
            rejectAttributes(file, item, setOf());
            rejectChildElements(file, item);
            values.add(parseTypedValueItem(file, item.getTextContent()));
        }
        putUnique(model.typedArrays, name, values, file, "array");
    }

    static void parsePlurals(File file, Element element, String name, Model model) {
        rejectAttributes(file, element, setOf("name"));
        Map<String, String> values = new TreeMap<>();
        for (Element item : childElements(element)) {
            requireTag(file, item, "item");
            rejectAttributes(file, item, setOf("quantity"));
            rejectChildElements(file, item);
            String quantity = item.getAttribute("quantity");
            requireOneOf(file, "plural quantity", quantity, "zero", "one", "two", "few", "many", "other");
            if (values.putIfAbsent(quantity,
                    decodeAndroidString(file, item.getTextContent())) != null) {
                throw fail(file, "Duplicate plural quantity " + quantity + " for " + name);
            }
        }
        if (!values.containsKey("other")) {
            throw fail(file, "Plural " + name + " requires an 'other' quantity");
        }
        putUnique(model.plurals, name, values, file, "plurals");
    }

    static TypedValueItem parseTypedValueItem(File file, String raw) {
        String value = raw.trim();
        if (value.startsWith("@string/")) return new TypedValueItem("STRING", value);
        if (value.startsWith("@color/") || value.startsWith("#")) return new TypedValueItem("COLOR", value);
        if (value.startsWith("@dimen/") || value.matches("[-+]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:dp|dip|sp|px)")) {
            return new TypedValueItem("DIMENSION", value);
        }
        if (value.startsWith("@bool/") || value.equals("true") || value.equals("false")) {
            return new TypedValueItem("BOOLEAN", value);
        }
        if (value.startsWith("@integer/") || value.matches("[-+]?\\d+")) {
            return new TypedValueItem("INTEGER", value);
        }
        if (value.startsWith("@fraction/") || value.endsWith("%") || value.endsWith("%p")) {
            return new TypedValueItem("FRACTION", value);
        }
        if (value.startsWith("@")) {
            throw fail(file, "Unsupported typed-array reference: " + value);
        }
        return new TypedValueItem("STRING", decodeAndroidString(file, raw));
    }

    static void validateValueReferences(Model model) {
        for (List<String> values : model.stringArrays.values()) {
            for (String value : values) if (value.trim().startsWith("@")) resolveString(null, value.trim(), model);
        }
        for (List<String> values : model.integerArrays.values()) {
            for (String value : values) resolveInteger(null, value, model, "integer-array item");
        }
        for (Map<String, String> values : model.plurals.values()) {
            for (String value : values.values()) if (value.trim().startsWith("@")) resolveString(null, value.trim(), model);
        }
        for (List<TypedValueItem> values : model.typedArrays.values()) {
            for (TypedValueItem value : values) {
                switch (value.kind) {
                    case "STRING":
                        if (value.value.trim().startsWith("@")) resolveString(null, value.value.trim(), model);
                        break;
                    case "COLOR": resolveColor(null, value.value, model); break;
                    case "DIMENSION": resolveDimension(null, value.value, model); break;
                    case "BOOLEAN": resolveBoolean(null, value.value, model, "array item"); break;
                    case "INTEGER": resolveInteger(null, value.value, model, "array item"); break;
                    case "FRACTION": resolveFraction(null, value.value, model); break;
                    default: throw new IllegalStateException("Unhandled X2C compiler case: " + value.kind);
                }
            }
        }
    }

    /**
     * Records a {@code <style>} for build-time inlining. Validation happens when the style is used
     * (and for every style in plugin mode), so normal-mode theme styles do not break the build.
     */
    private static void parseStyle(ResourceFile source, Element element, Model model) {
        String name = element.getAttribute("name").trim();
        if (!name.matches("[A-Za-z_][A-Za-z0-9_.]*")) {
            throw fail(source.file, "Invalid style name: " + name);
        }
        StyleResource style = new StyleResource();
        style.file = source.file;
        style.parent = element.hasAttribute("parent") ? element.getAttribute("parent") : null;
        for (Element item : childElements(element)) {
            requireTag(source.file, item, "item");
            String attribute = item.getAttribute("name").trim();
            if (attribute.isEmpty()) {
                throw fail(source.file, "Style " + name + " has an <item> without name");
            }
            if (style.items.put(attribute, item.getTextContent().trim()) != null) {
                throw fail(source.file, "Style " + name + " declares " + attribute + " twice");
            }
        }
        putUnique(model.styles, name, style, source.file, "style");
    }
}
