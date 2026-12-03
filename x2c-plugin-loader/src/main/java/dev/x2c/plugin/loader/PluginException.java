package dev.x2c.plugin.loader;

import java.util.Objects;

/** A plugin delivery failure with a stable {@link dev.x2c.runtime.X2cEvent.ErrorCodes} value. */
public final class PluginException extends Exception {
    private static final long serialVersionUID = 1L;

    public final String errorCode;

    public PluginException(String errorCode, String message) {
        this(errorCode, message, null);
    }

    public PluginException(String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
    }

    /** Security failures must never be retried or bypassed by fallback logic. */
    public boolean isSecurityFailure() {
        return "SIGNATURE_INVALID".equals(errorCode)
                || "ABI_MISMATCH".equals(errorCode)
                || "DOWNGRADE_REJECTED".equals(errorCode)
                || "VERSION_REUSED".equals(errorCode)
                || "DIGEST_MISMATCH".equals(errorCode);
    }
}
