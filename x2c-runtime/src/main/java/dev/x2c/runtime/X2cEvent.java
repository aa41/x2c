package dev.x2c.runtime;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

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
        public static final String CONTAINER_RESTORE_FAILED = "CONTAINER_RESTORE_FAILED";
        public static final String UNSUPPORTED_ACTIVITY_API = "UNSUPPORTED_ACTIVITY_API";
        public static final String IMAGE_LOAD_FAILED = "IMAGE_LOAD_FAILED";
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
            if (name == null || name.trim().isEmpty()) {
                throw new IllegalArgumentException("Event name is required");
            }
            this.name = name;
        }

        public Builder status(Status value) {
            status = Objects.requireNonNull(value, "status");
            return this;
        }

        public Builder success() { return status(Status.SUCCESS); }

        /** Marks the event failed with a stable code; {@code cause} may be null. */
        public Builder failure(String code, Throwable cause) {
            status = Status.FAILURE;
            errorCode = Objects.requireNonNull(code, "code");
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
            attributes.put(Objects.requireNonNull(key, "key"), String.valueOf(value));
            return this;
        }

        public Builder timestampMs(long value) {
            timestampMs = value;
            return this;
        }

        public X2cEvent build() {
            if (status == Status.FAILURE && errorCode == null) {
                throw new IllegalStateException("Failure events require an error code");
            }
            return new X2cEvent(this, new LinkedHashMap<String, String>(attributes));
        }
    }
}
