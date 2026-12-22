package dev.x2c.plugin.api;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Route syntax shared by the compiler and the router (pure Java).
 *
 * <p>A route path is {@code /segment[/segment...]}; segments use letters, digits, {@code _} and
 * {@code -}. URIs have the form {@code x2c://<pluginId>/<path>?key=value}; the authority
 * {@code host} addresses routes registered by the host application. An empty path or {@code /}
 * opens the plugin's entry page.</p>
 */
public final class PluginRoutes {
    public static final String SCHEME = "x2c";
    /** Authority of routes registered by the host application. */
    public static final String HOST = "host";

    private PluginRoutes() {}

    /** Returns the normalized path, or throws for invalid syntax. {@code ""} means entry page. */
    public static String normalizePath(String path) {
        if (path == null) return "";
        String value = path.trim();
        if (value.isEmpty() || value.equals("/")) return "";
        if (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        if (!isPath(value)) {
            throw new IllegalArgumentException("Invalid route path: " + path
                    + " (expected /segment[/segment...], segments [A-Za-z0-9_-])");
        }
        return value;
    }

    /**
     * {@code (/[A-Za-z0-9_-]+)+} without a regular expression: route URIs may come from deep links,
     * and java.util.regex overflows the stack on a repeated group over a very long input.
     */
    private static boolean isPath(String value) {
        boolean segmentOpen = false;
        for (int index = 0; index < value.length(); index++) {
            char c = value.charAt(index);
            if (c == '/') {
                if (index > 0 && !segmentOpen) return false;
                segmentOpen = false;
            } else if (index > 0 && (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z'
                    || c >= '0' && c <= '9' || c == '_' || c == '-')) {
                segmentOpen = true;
            } else {
                return false;
            }
        }
        return segmentOpen;
    }

    /** Parses {@code x2c://target/path?query}. */
    public static Target parse(String uri) {
        if (uri == null) throw new IllegalArgumentException("Route URI is null");
        String prefix = SCHEME + "://";
        if (!uri.startsWith(prefix)) {
            throw new IllegalArgumentException("Route URI must start with " + prefix + ": " + uri);
        }
        String rest = uri.substring(prefix.length());
        int fragment = rest.indexOf('#');
        if (fragment >= 0) rest = rest.substring(0, fragment);
        String query = "";
        int question = rest.indexOf('?');
        if (question >= 0) {
            query = rest.substring(question + 1);
            rest = rest.substring(0, question);
        }
        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash);
        String path = slash < 0 ? "" : rest.substring(slash);
        if (!authority.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("Invalid route target in " + uri);
        }
        return new Target(authority, normalizePath(path), parseQuery(query, uri));
    }

    private static Map<String, String> parseQuery(String query, String uri) {
        Map<String, String> values = new LinkedHashMap<String, String>();
        if (query.isEmpty()) return values;
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int equals = pair.indexOf('=');
            String key = decode(equals < 0 ? pair : pair.substring(0, equals), uri);
            String value = equals < 0 ? "" : decode(pair.substring(equals + 1), uri);
            if (key.isEmpty()) throw new IllegalArgumentException("Empty query key in " + uri);
            values.put(key, value);
        }
        return values;
    }

    private static String decode(String value, String uri) {
        try {
            return URLDecoder.decode(value, "UTF-8");
        } catch (UnsupportedEncodingException | IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid percent-encoding in " + uri, error);
        }
    }

    /** A parsed route: {@link #target} is a pluginId or {@link #HOST}. */
    public static final class Target {
        public final String target;
        public final String path;
        public final Map<String, String> query;

        public Target(String target, String path, Map<String, String> query) {
            this.target = target;
            this.path = path;
            this.query = Collections.unmodifiableMap(new LinkedHashMap<String, String>(query));
        }

        public boolean isHost() {
            return HOST.equals(target);
        }
    }
}
