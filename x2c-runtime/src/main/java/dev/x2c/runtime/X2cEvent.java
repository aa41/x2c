package dev.x2c.runtime;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One immutable observability event from the X2C runtime, plugin delivery pipeline, or business code.
 *
 * <p>{@link #name} identifies the operation (for example {@code x2c.plugin.download}); failures carry a
 * stable {@link #errorCode} from {@link ErrorCodes} that is safe to aggregate on dashboards.</p>
 */
public final class X2cEvent {
    public enum Status { SUCCESS, FAILURE, INFO }

    /** Stable failure codes emitted by X2C. Business events may use their own codes. */
    public static final class ErrorCodes {
        public static final String CONFIG_INVALID = "CONFIG_INVALID";
        public static final String NOT_CONFIGURED = "NOT_CONFIGURED";
        public static final String HOST_VERSION_CHANGED = "HOST_VERSION_CHANGED";
        public static final String SIGNATURE_INVALID = "SIGNATURE_INVALID";
        public static final String ABI_MISMATCH = "ABI_MISMATCH";
        public static final String DOWNGRADE_REJECTED = "DOWNGRADE_REJECTED";
        public static final String VERSION_REUSED = "VERSION_REUSED";
        public static final String DOWNLOAD_HTTP = "DOWNLOAD_HTTP";
        public static final String DOWNLOAD_IO = "DOWNLOAD_IO";
        public static final String DOWNLOAD_TIMEOUT = "DOWNLOAD_TIMEOUT";
        public static final String DOWNLOAD_CANCELLED = "DOWNLOAD_CANCELLED";
        public static final String DIGEST_MISMATCH = "DIGEST_MISMATCH";
        public static final String PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE";
        public static final String DISK_QUOTA = "DISK_QUOTA";
        public static final String DISK_SPACE = "DISK_SPACE";
        public static final String INSTALL_IO = "INSTALL_IO";
        public static final String INSTALLED_PAYLOAD_INVALID = "INSTALLED_PAYLOAD_INVALID";
        /** The payload packages native libraries, but none for an ABI this process can load. */
        public static final String NATIVE_ABI_UNSUPPORTED = "NATIVE_ABI_UNSUPPORTED";
        /** A {@code lib/} entry of the payload is not a plain {@code lib/<abi>/lib*.so} file. */
        public static final String NATIVE_LIBRARY_INVALID = "NATIVE_LIBRARY_INVALID";
        public static final String LOAD_FAILED = "LOAD_FAILED";
        /**
         * An unexpected exception inside X2C (an SDK bug or an unforeseen environment) that was
         * contained instead of crashing the host. Always carries the cause.
         */
        public static final String INTERNAL_ERROR = "INTERNAL_ERROR";
        /**
         * A framework-delivered Service start/bind, broadcast or provider call targeted a plugin
         * component that is not available in this process (plugin not loaded yet, or removed by an
         * upgrade). The call was dropped or answered with an empty result.
         */
        public static final String COMPONENT_UNAVAILABLE = "COMPONENT_UNAVAILABLE";
        /** A plugin used a component API the container cannot honor; X2C applied a safe default. */
        public static final String UNSUPPORTED_COMPONENT_API = "UNSUPPORTED_COMPONENT_API";
        /** A plugin set a style that is not a host-registered plugin theme; the call was ignored. */
        public static final String THEME_REJECTED = "THEME_REJECTED";
        /** All host containers of one kind are in use; the launch was degraded or refused. */
        public static final String CONTAINER_POOL_EXHAUSTED = "CONTAINER_POOL_EXHAUSTED";
        /** The previous process died while this plugin version was loading or opening a page. */
        public static final String PLUGIN_CRASHED = "PLUGIN_CRASHED";
        /** Consecutive {@link #PLUGIN_CRASHED} deaths; the version is refused for a cooldown. */
        public static final String PLUGIN_CRASH_BLOCKED = "PLUGIN_CRASH_BLOCKED";
        /** The current theme lacks a referenced android attribute; a platform default was used. */
        public static final String THEME_ATTRIBUTE_MISSING = "THEME_ATTRIBUTE_MISSING";
        /** The host or a plugin used an X2C API incorrectly; see {@link X2cSafety}. */
        public static final String API_MISUSE = "API_MISUSE";
        /** A resource was requested by a name neither the plugin nor the host defines. */
        public static final String RESOURCE_MISSING = "RESOURCE_MISSING";
        /** Used when a failure event was reported without an error code. */
        public static final String UNSPECIFIED = "UNSPECIFIED";
        public static final String CONTAINER_RESTORE_FAILED = "CONTAINER_RESTORE_FAILED";
        /** A reused container could not relaunch an Intent meant for another plugin Activity. */
        public static final String CONTAINER_REDIRECT_FAILED = "CONTAINER_REDIRECT_FAILED";
        public static final String UNSUPPORTED_ACTIVITY_API = "UNSUPPORTED_ACTIVITY_API";
        public static final String IMAGE_LOAD_FAILED = "IMAGE_LOAD_FAILED";
        /**
         * A generated layout root was inflated into a parent without a compiled LayoutParams
         * contract; only size and margins were kept. Declare the parent in x2c.customViewsFile.
         */
        public static final String LAYOUT_PARAMS_FALLBACK = "LAYOUT_PARAMS_FALLBACK";
        public static final String ROUTE_INVALID = "ROUTE_INVALID";
        public static final String ROUTE_NOT_FOUND = "ROUTE_NOT_FOUND";
        public static final String ROUTE_INTERCEPTED = "ROUTE_INTERCEPTED";
        public static final String ROUTE_WAIT_TIMEOUT = "ROUTE_WAIT_TIMEOUT";
        public static final String ROUTE_LAUNCH_FAILED = "ROUTE_LAUNCH_FAILED";

        private ErrorCodes() {}
    }

    public final String name;
    public final Status status;
    public final String pluginId;
    /** Plugin versionCode, or 0 when the event is not about one plugin version. */
    public final long versionCode;
    /** Operation duration, or -1 when not measured. */
    public final long durationMs;
    public final String errorCode;
    public final Throwable error;
    /** Event attributes merged with the monitor's common attributes at dispatch time. */
    public final Map<String, String> attributes;
    public final long timestampMs;

    private X2cEvent(Builder builder, Map<String, String> attributes) {
        this.name = builder.name;
        this.status = builder.status;
        this.pluginId = builder.pluginId;
        this.versionCode = builder.versionCode;
        this.durationMs = builder.durationMs;
        this.errorCode = builder.errorCode;
        this.error = builder.error;
        this.attributes = Collections.unmodifiableMap(attributes);
        this.timestampMs = builder.timestampMs;
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    /** Returns a copy whose attributes are {@code common} overridden by this event's own values. */
    X2cEvent withCommonAttributes(Map<String, String> common) {
        if (common == null || common.isEmpty()) return this;
        Map<String, String> merged = new LinkedHashMap<String, String>(common);
        merged.putAll(attributes);
        Builder copy = new Builder(name);
        copy.status = status;
        copy.pluginId = pluginId;
        copy.versionCode = versionCode;
        copy.durationMs = durationMs;
        copy.errorCode = errorCode;
        copy.error = error;
        copy.timestampMs = timestampMs;
        return new X2cEvent(copy, merged);
    }

    @Override public String toString() {
        StringBuilder text = new StringBuilder(name).append(' ').append(status);
        if (pluginId != null) text.append(' ').append(pluginId).append('@').append(versionCode);
        if (errorCode != null) text.append(" code=").append(errorCode);
        if (durationMs >= 0) text.append(" durationMs=").append(durationMs);
        if (!attributes.isEmpty()) text.append(' ').append(attributes);
        if (error != null) text.append(" error=").append(error);
        return text.toString();
    }

    public static final class Builder {
        private final String name;
        private Status status = Status.INFO;
        private String pluginId;
        private long versionCode;
        private long durationMs = -1L;
        private String errorCode;
        private Throwable error;
        private final Map<String, String> attributes = new LinkedHashMap<String, String>();
        private long timestampMs = System.currentTimeMillis();

        private Builder(String name) {
            // Reporting must never fail its caller; incomplete events stay recognizable instead.
            this.name = name == null || name.trim().isEmpty() ? "x2c.unnamed" : name;
        }

        public Builder status(Status value) {
            if (value != null) status = value;
            return this;
        }

        public Builder success() { return status(Status.SUCCESS); }

        /** Marks the event failed with a stable code; {@code cause} may be null. */
        public Builder failure(String code, Throwable cause) {
            status = Status.FAILURE;
            errorCode = code == null ? ErrorCodes.UNSPECIFIED : code;
            error = cause;
            return this;
        }

        public Builder plugin(String id, long version) {
            pluginId = id;
            versionCode = version;
            return this;
        }

        public Builder durationMs(long value) {
            durationMs = value;
            return this;
        }

        public Builder attribute(String key, Object value) {
            if (key != null) attributes.put(key, String.valueOf(value));
            return this;
        }

        public Builder timestampMs(long value) {
            timestampMs = value;
            return this;
        }

        public X2cEvent build() {
            if (status == Status.FAILURE && errorCode == null) {
                errorCode = ErrorCodes.UNSPECIFIED;
            }
            return new X2cEvent(this, new LinkedHashMap<String, String>(attributes));
        }
    }
}
