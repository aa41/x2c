package dev.x2c.compiler.resource;

import static dev.x2c.compiler.resource.FileSupport.fail;
import static dev.x2c.compiler.resource.XmlSupport.ANDROID_NS;
import static dev.x2c.compiler.resource.XmlSupport.childElements;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.w3c.dom.Attr;
import org.w3c.dom.Element;

/**
 * Applies {@code style="@style/Name"} and {@code android:textAppearance="@style/Name"} at build
 * time by copying the resolved {@code android:} items onto the element.
 *
 * <p>Precedence matches Android: explicit attributes, then the style chain (parent first, child
 * overrides), then the text appearance. Afterwards the element is parsed and validated exactly as
 * if the attributes had been written inline. Framework/AppCompat parents and custom attributes
 * cannot be inlined (they need a resource table or styleable) and fail the build.</p>
 */
final class StyleInliner {
    private StyleInliner() {}

    /** Fail-closed validation of every plugin style, referenced or not. */
    static void validateAll(Model model) {
        for (Map.Entry<String, StyleResource> style : model.styles.entrySet()) {
            resolve(style.getValue().file, style.getKey(), model, new LinkedHashSet<String>());
        }
    }

    static void inline(File file, Element element, Model model) {
        Attr style = element.getAttributeNode("style");
        if (style != null) {
            String value = style.getValue().trim();
            if (!value.startsWith("@style/")) {
                throw fail(file, "Only plugin styles (@style/Name) can be applied; got style=\""
                        + value + "\". Framework and theme styles need a resource table.");
            }
            Map<String, String> items = resolve(
                    file, styleName(file, value), model, new LinkedHashSet<String>());
            element.removeAttributeNode(style);
            applyMissing(element, items);
        }
        String appearance = element.getAttributeNS(ANDROID_NS, "textAppearance").trim();
        if (appearance.startsWith("@style/")) {
            Map<String, String> items = resolve(
                    file, styleName(file, appearance), model, new LinkedHashSet<String>());
            element.removeAttributeNS(ANDROID_NS, "textAppearance");
            applyMissing(element, items);
        }
        for (Element child : childElements(element)) {
            inline(file, child, model);
        }
    }

    /** Style names, unlike other resource names, may contain capitals and dots. */
    private static String styleName(File file, String reference) {
        String name = reference.substring("@style/".length());
        if (!name.matches("[A-Za-z_][A-Za-z0-9_.]*")) {
            throw fail(file, "Invalid style reference: " + reference);
        }
        return name;
    }

    private static void applyMissing(Element element, Map<String, String> items) {
        for (Map.Entry<String, String> item : items.entrySet()) {
            if (!element.hasAttributeNS(ANDROID_NS, item.getKey())) {
                element.setAttributeNS(ANDROID_NS, "android:" + item.getKey(), item.getValue());
            }
        }
    }

    /** Merged {@code android:} items (local name to raw value) of a style and its parents. */
    private static Map<String, String> resolve(
            File usage, String name, Model model, Set<String> stack) {
        StyleResource style = model.styles.get(name);
        if (style == null) throw fail(usage, "Unknown style: @style/" + name);
        if (!stack.add(name)) {
            throw fail(style.file, "Cyclic style parent chain: " + stack + " -> " + name);
        }
        Map<String, String> merged = new LinkedHashMap<String, String>();
        String parent = parentName(style, name, model);
        if (parent != null) merged.putAll(resolve(style.file, parent, model, stack));
        for (Map.Entry<String, String> item : style.items.entrySet()) {
            String attribute = item.getKey();
            if (!attribute.startsWith("android:")) {
                throw fail(style.file, "Style " + name + " item " + attribute
                        + " is a custom attribute; plugin styles can only set android: attributes");
            }
            String value = item.getValue();
            if (value.startsWith("?") && !value.startsWith("?android:")) {
                throw fail(style.file, "Style " + name + " item " + attribute + " references custom "
                        + "theme attribute " + value + "; only ?android:attr/... can be resolved");
            }
            merged.put(attribute.substring("android:".length()), value);
        }
        stack.remove(name);
        return merged;
    }

    private static String parentName(StyleResource style, String name, Model model) {
        String raw = style.parent;
        if (raw == null) {
            int dot = name.lastIndexOf('.');
            if (dot < 0) return null;
            String implicit = name.substring(0, dot);
            if (!model.styles.containsKey(implicit)) {
                throw fail(style.file, "Style " + name + " implies parent style " + implicit
                        + ", which is not a plugin style. Set parent=\"\" to declare no parent");
            }
            return implicit;
        }
        String value = raw.trim();
        if (value.isEmpty()) return null;
        if (value.startsWith("@android:") || value.startsWith("android:")) {
            throw fail(style.file, "Style " + name + " extends framework style " + value
                    + "; only plugin styles can be inlined at build time");
        }
        String parent = value.startsWith("@style/") ? value.substring("@style/".length())
                : value.startsWith("style/") ? value.substring("style/".length()) : value;
        if (!model.styles.containsKey(parent)) {
            throw fail(style.file, "Style " + name + " extends unknown or non-plugin style "
                    + value + " (AppCompat/Material/host styles cannot be inlined)");
        }
        return parent;
    }
}
