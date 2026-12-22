package dev.x2c.compiler;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

/**
 * Checks the resource names that plugin code passes to {@code X2cResources} as constants.
 *
 * <p>Names are plain strings, so neither javac nor AAPT2 notices a typo and the page would throw at
 * runtime. View IDs, layouts, plurals and images only exist inside the plugin: an undeclared name
 * fails the build. Other types may come from the host; they are checked against every supplied host
 * symbol list, or listed as unverified when there is none. Names computed at runtime are counted
 * but cannot be checked.</p>
 */
public final class ResourceNameVerifier {
    /** Types {@code PluginFirstX2cResourceProvider} resolves through the host when undeclared. */
    private static final Set<String> HOST_TYPES = new HashSet<String>(Arrays.asList(
            "string", "color", "bool", "integer", "dimen", "fraction", "array", "drawable"));
    /** Bitmaps registered with X2cImages; a subset of the declared drawables. */
    private static final String IMAGE = "image";
    private static final String RESOURCES = "dev/x2c/runtime/X2cResources";
    private static final String X2C = "dev/x2c/runtime/X2C";
    private static final int MAX_REPORTED = 25;
    private static final Gson GSON =
            new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    /** X2cResources method -> resource type; the name is the first String parameter. */
    private static final Map<String, String> LOOKUPS = new HashMap<String, String>();

    static {
        lookups("string", "string", "getString", "getText");
        lookups("color", "color", "getColor", "colorStateList", "getColorStateList");
        lookups("bool", "bool", "getBoolean");
        lookups("integer", "integer", "getInteger");
        lookups("dimen", "dimension", "getDimension", "getDimensionPixelOffset",
                "getDimensionPixelSize");
        lookups("fraction", "fraction", "getFraction");
        lookups("array", "stringArray", "getStringArray", "getTextArray", "integerArray",
                "getIntArray", "array", "getArray");
        lookups("plurals", "plural", "getQuantityText", "getQuantityString");
        lookups("drawable", "drawable", "getDrawable");
        lookups(IMAGE, "image", "loadImage");
        lookups("id", "id", "requireView");
        lookups("layout", "layout", "setContentView", "getView", "inflate");
    }

    private static void lookups(String type, String... methods) {
        for (String method : methods) LOOKUPS.put(method, type);
    }

    /** Names known to the resource compiler; written by the generate task, read when packaging. */
    public static final class Names {
        int schema = 1;
        Map<String, Collection<String>> declared = new TreeMap<String, Collection<String>>();
        Map<String, Collection<String>> layoutHostResources =
                new TreeMap<String, Collection<String>>();

        public static String toJson(
                Map<String, ? extends Collection<String>> declared, Collection<String> images,
                Map<String, ? extends Collection<String>> layoutHostResources) {
            Names names = new Names();
            names.declared.putAll(declared);
            names.declared.put(IMAGE, new TreeSet<String>(images));
            names.layoutHostResources.putAll(layoutHostResources);
            return GSON.toJson(names) + "\n";
        }

        public static Names read(File file) throws IOException {
            try {
                Names names = GSON.fromJson(new String(
                        Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8), Names.class);
                if (names != null && names.schema == 1 && names.declared != null
                        && names.layoutHostResources != null) {
                    return names;
                }
            } catch (JsonParseException malformed) {
                throw new IOException("Malformed X2C resource names: " + file, malformed);
            }
            throw new IOException("Unsupported X2C resource names: " + file);
        }

        private boolean declares(String type, String name) {
            Collection<String> names = declared.get(type);
            return names != null && names.contains(name);
        }
    }

    /** Machine-readable result; also lists what the host must provide. */
    public static final class Report {
        int schema = 1;
        /** Host symbol lists the names were checked against. */
        List<String> verifiedAgainst = new ArrayList<String>();
        /** {@code type/name} -> places that use it. */
        Map<String, Set<String>> hostResources = new TreeMap<String, Set<String>>();
        /** Unverified host names that closely resemble a name the plugin declares. */
        Set<String> likelyTypos = new TreeSet<String>();
        /** Lookups whose name is computed at runtime. */
        int dynamicLookups;

        public String toJson() {
            return GSON.toJson(this) + "\n";
        }

        /** Host names nobody checked, or an empty list. */
        public List<String> unverified() {
            return verifiedAgainst.isEmpty()
                    ? new ArrayList<String>(hostResources.keySet()) : new ArrayList<String>();
        }

        public Collection<String> likelyTypos() {
            return likelyTypos;
        }
    }

    private static final class Lookup {
        final String type;
        final String name;
        final String place;
        final Receiver receiver;

        Lookup(String type, String name, String place, Receiver receiver) {
            this.type = type;
            this.name = name;
            this.place = place;
            this.receiver = receiver;
        }
    }

    /**
     * Where the handle of one lookup came from. A handle for the host resource table, or for a module
     * addressed by name, resolves names outside the plugin. Parameters and return values are treated
     * as the plugin's own handle, which is what {@code X2C.resources(MyPage.class)} returns.
     */
    private static final class Receiver {
        boolean foreign;
        final Set<String> fields = new HashSet<String>();
    }

    private final Set<String> foreignFields = new HashSet<String>();
    private final List<Lookup> lookups = new ArrayList<Lookup>();
    /** {@code type/name} probed with hasResource/findIdentifier: the code handles its absence. */
    private final Set<String> optional = new HashSet<String>();
    private final Report report = new Report();
    private ResourceNameVerifier() {}

    /**
     * @param classes class file name to bytes of the plugin's own code
     * @param hostSymbolFiles one {@code R.txt} per supported host version; a host resource must exist
     *     in every one of them
     * @param ignored {@code type/name} entries that are not checked
     */
    public static Report verify(
            Map<String, byte[]> classes, Names names, Collection<File> hostSymbolFiles,
            Collection<String> ignored) throws IOException {
        ResourceNameVerifier verifier = new ResourceNameVerifier();
        for (byte[] bytes : classes.values()) verifier.scan(bytes);
        return verifier.check(names, hostSymbolFiles, new HashSet<String>(ignored));
    }

    private Report check(Names names, Collection<File> hostSymbolFiles, Set<String> ignored)
            throws IOException {
        Map<String, Set<String>> hosts = new LinkedHashMap<String, Set<String>>();
        for (File file : hostSymbolFiles) hosts.put(file.getPath(), readHostSymbols(file));
        // Paths differ between machines; the report only needs to say how many lists were used.
        for (int index = 1; index <= hosts.size(); index++) {
            report.verifiedAgainst.add("host-symbols-" + index);
        }
        Set<String> violations = new TreeSet<String>();
        for (Map.Entry<String, Collection<String>> entry : names.layoutHostResources.entrySet()) {
            for (String name : entry.getValue()) {
                String key = entry.getKey() + '/' + name;
                if (!ignored.contains(key)) requireHost(key, "layout XML", names, hosts, violations);
            }
        }
        for (Lookup lookup : lookups) {
            String key = lookup.type + '/' + lookup.name;
            boolean foreign = lookup.receiver.foreign
                    || !Collections.disjoint(lookup.receiver.fields, foreignFields);
            if ((!foreign && names.declares(lookup.type, lookup.name)) || ignored.contains(key)
                    || optional.contains(key)) {
                continue;
            }
            if (HOST_TYPES.contains(lookup.type) || foreign) {
                requireHost(key, lookup.place, names, hosts, violations);
            } else {
                violations.add("@" + key + " used in " + lookup.place
                        + " is not declared by the plugin" + suggestion(names, lookup.type, lookup.name));
            }
        }
        if (violations.isEmpty()) return report;
        StringBuilder message = new StringBuilder(
                "Plugin code uses resource names that do not exist; the page would throw at runtime. "
                        + "Fix the name, probe optional resources with hasResource/findIdentifier, or "
                        + "list intentional exceptions in x2c.ignoredResourceNames (type/name):");
        int count = 0;
        for (String violation : violations) {
            if (++count > MAX_REPORTED) break;
            message.append("\n  - ").append(violation);
        }
        if (violations.size() > MAX_REPORTED) {
            message.append("\n  ... and ").append(violations.size() - MAX_REPORTED).append(" more");
        }
        throw new ResourceCompilationException(message.toString());
    }

    private void requireHost(
            String key, String place, Names names, Map<String, Set<String>> hosts,
            Set<String> violations) {
        Set<String> places = report.hostResources.get(key);
        if (places == null) {
            places = new TreeSet<String>();
            report.hostResources.put(key, places);
        }
        places.add(place);
        List<String> missing = new ArrayList<String>();
        // X2C images are ordinary drawables in a host resource table.
        String symbol = key.startsWith(IMAGE + '/')
                ? "drawable" + key.substring(IMAGE.length()) : key;
        for (Map.Entry<String, Set<String>> host : hosts.entrySet()) {
            // aapt2 writes '.' in names as '_'.
            if (!host.getValue().contains(symbol.replace('.', '_'))) missing.add(host.getKey());
        }
        int separator = key.indexOf('/');
        String suggestion = suggestion(
                names, key.substring(0, separator), key.substring(separator + 1));
        if (hosts.isEmpty() && !suggestion.isEmpty()) {
            report.likelyTypos.add("@" + key + " used in " + place + suggestion);
        }
        if (missing.isEmpty()) return;
        violations.add("@" + key + " used in " + place + " does not exist in host " + missing
                + suggestion);
    }

    /** {@code int type name value} lines of R.txt, or hand-written {@code type name} lines. */
    private static Set<String> readHostSymbols(File file) throws IOException {
        Set<String> symbols = new HashSet<String>();
        for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
            String[] parts = line.trim().split("\\s+");
            if (parts[0].isEmpty() || parts[0].startsWith("#") || parts[0].equals("int[]")) continue;
            int type = parts[0].equals("int") ? 1 : 0;
            if (parts.length < type + 2) {
                throw new ResourceCompilationException(
                        "Unrecognized line in host symbol list " + file + ": " + line);
            }
            symbols.add(parts[type] + '/' + parts[type + 1].replace('.', '_'));
        }
        if (symbols.isEmpty()) {
            throw new ResourceCompilationException("Host symbol list has no resources: " + file);
        }
        return symbols;
    }

    private static String suggestion(Names names, String type, String name) {
        Collection<String> candidates = names.declared.get(type);
        String best = null;
        // Two edits cover a swapped pair of letters, the most common typo.
        int bestDistance = (name.length() < 4 ? 1 : Math.max(2, name.length() / 4)) + 1;
        if (candidates != null) {
            for (String candidate : candidates) {
                int distance = distance(name, candidate);
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = candidate;
                }
            }
        }
        return best == null ? "" : "; did you mean \"" + best + "\"?";
    }

    private static int distance(String left, String right) {
        int[] previous = new int[right.length() + 1];
        for (int index = 0; index < previous.length; index++) previous[index] = index;
        for (int row = 1; row <= left.length(); row++) {
            int[] current = new int[right.length() + 1];
            current[0] = row;
            for (int column = 1; column <= right.length(); column++) {
                int replaced = previous[column - 1]
                        + (left.charAt(row - 1) == right.charAt(column - 1) ? 0 : 1);
                current[column] = Math.min(replaced,
                        Math.min(previous[column], current[column - 1]) + 1);
            }
            previous = current;
        }
        return previous[right.length()];
    }

    private void scan(byte[] bytes) {
        ClassReader reader = new ClassReader(bytes);
        ClassNode type = new ClassNode();
        reader.accept(type, ClassReader.SKIP_FRAMES);
        for (MethodNode method : type.methods) {
            boolean relevant = false;
            for (AbstractInsnNode instruction : method.instructions) {
                if (instruction instanceof MethodInsnNode) {
                    String owner = ((MethodInsnNode) instruction).owner;
                    relevant |= owner.equals(RESOURCES) || owner.equals(X2C);
                } else if (instruction instanceof FieldInsnNode) {
                    relevant |= ((FieldInsnNode) instruction).desc.equals("L" + RESOURCES + ";");
                }
            }
            if (relevant) scan(type, method);
        }
    }

    private void scan(ClassNode type, MethodNode method) {
        Frame<SourceValue>[] frames;
        try {
            frames = new Analyzer<SourceValue>(new OriginInterpreter()).analyze(type.name, method);
        } catch (AnalyzerException error) {
            throw new ResourceCompilationException("Cannot analyze resource names in "
                    + type.name.replace('/', '.') + '.' + method.name + ": " + error.getMessage(), error);
        }
        int line = 0;
        for (int index = 0; index < frames.length; index++) {
            AbstractInsnNode instruction = method.instructions.get(index);
            if (instruction instanceof LineNumberNode) line = ((LineNumberNode) instruction).line;
            if (frames[index] == null) continue;
            if (instruction instanceof FieldInsnNode) {
                FieldInsnNode field = (FieldInsnNode) instruction;
                boolean write = field.getOpcode() == Opcodes.PUTFIELD
                        || field.getOpcode() == Opcodes.PUTSTATIC;
                if (write && field.desc.equals("L" + RESOURCES + ";")
                        && receiver(frames[index].getStack(frames[index].getStackSize() - 1))
                                .foreign) {
                    foreignFields.add(field.owner + '.' + field.name);
                }
            } else if (instruction instanceof MethodInsnNode) {
                String place = type.name.replace('/', '.') + '.' + method.name
                        + (line == 0 ? "" : ":" + line);
                call((MethodInsnNode) instruction, frames[index], place);
            }
        }
    }

    private void call(MethodInsnNode call, Frame<SourceValue> frame, String place) {
        Type[] parameters = Type.getArgumentTypes(call.desc);
        if (call.owner.equals(X2C)) {
            // The overloads with a module name address that module explicitly and are not checked.
            if (call.name.equals("setContentView")
                    && call.desc.equals("(Landroid/app/Activity;Ljava/lang/String;)V")) {
                lookup("layout", constants(frame, parameters, 1), place, new Receiver());
            }
            return;
        }
        if (!call.owner.equals(RESOURCES)) return;
        Receiver receiver = receiver(
                frame.getStack(frame.getStackSize() - parameters.length - 1));
        boolean typeFirst = call.name.equals("identifier");
        if (typeFirst || call.name.equals("getIdentifier") || call.name.equals("findIdentifier")
                || call.name.equals("hasResource")) {
            Set<String> names = constants(frame, parameters, typeFirst ? 1 : 0);
            Set<String> types = constants(frame, parameters, typeFirst ? 0 : 1);
            boolean probe = call.name.equals("findIdentifier") || call.name.equals("hasResource");
            if (names == null || types == null) {
                if (!probe) report.dynamicLookups++;
                return;
            }
            for (String type : types) {
                if (!probe) {
                    lookup(type, names, place, receiver);
                    continue;
                }
                for (String name : names) {
                    optional.add(type + '/' + name);
                    if (type.equals("drawable")) optional.add(IMAGE + '/' + name);
                }
            }
            return;
        }
        String type = LOOKUPS.get(call.name);
        if (type == null) return;
        for (int index = 0; index < parameters.length; index++) {
            if (parameters[index].getDescriptor().equals("Ljava/lang/String;")) {
                lookup(type, constants(frame, parameters, index), place, receiver);
                return;
            }
        }
    }

    private static Receiver receiver(SourceValue value) {
        Receiver receiver = new Receiver();
        for (AbstractInsnNode source : value.insns) {
            if (source instanceof MethodInsnNode) {
                MethodInsnNode call = (MethodInsnNode) source;
                receiver.foreign |= call.owner.equals(X2C)
                        && (call.name.equals("resources") || call.name.equals("loadModule"))
                        && !call.desc.contains("Ljava/lang/Class;");
            } else if (source instanceof FieldInsnNode) {
                FieldInsnNode field = (FieldInsnNode) source;
                receiver.fields.add(field.owner + '.' + field.name);
            }
        }
        return receiver;
    }

    private void lookup(String type, Set<String> names, String place, Receiver receiver) {
        if (names == null) {
            report.dynamicLookups++;
            return;
        }
        for (String name : names) lookups.add(new Lookup(type, name, place, receiver));
    }

    /** Every constant the argument can hold, or null when any path computes it at runtime. */
    private static Set<String> constants(
            Frame<SourceValue> frame, Type[] parameters, int parameter) {
        SourceValue value = frame.getStack(
                frame.getStackSize() - parameters.length + parameter);
        if (value.insns.isEmpty()) return null;
        Set<String> result = new TreeSet<String>();
        for (AbstractInsnNode source : value.insns) {
            if (!(source instanceof LdcInsnNode)
                    || !(((LdcInsnNode) source).cst instanceof String)) {
                return null;
            }
            result.add((String) ((LdcInsnNode) source).cst);
        }
        return result;
    }

    /** Follows a value through local variables back to the instruction that produced it. */
    private static final class OriginInterpreter extends SourceInterpreter {
        OriginInterpreter() {
            super(Opcodes.ASM9);
        }

        @Override public SourceValue copyOperation(AbstractInsnNode instruction, SourceValue value) {
            return value.insns.isEmpty()
                    ? new SourceValue(value.size, Collections.singleton(instruction)) : value;
        }

        @Override public SourceValue unaryOperation(AbstractInsnNode instruction, SourceValue value) {
            // A Kotlin or generic cast does not change which constant is passed.
            return instruction.getOpcode() == Opcodes.CHECKCAST
                    ? value : super.unaryOperation(instruction, value);
        }
    }
}
