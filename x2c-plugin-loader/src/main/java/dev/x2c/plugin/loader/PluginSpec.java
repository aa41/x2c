package dev.x2c.plugin.loader;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Objects;

/**
 * One plugin entry of the server configuration, already parsed by the host.
 *
 * <p>X2C does not define or call the configuration API. The host fetches and parses its own
 * response, then passes one spec per plugin the server allows for this host version. The signed
 * descriptor and signature travel in the configuration; only the payload is downloaded.</p>
 */
public final class PluginSpec {
    public final String pluginId;
    public final long versionCode;
    public final PluginDescriptor descriptor;
    final byte[] descriptorBytes;
    final byte[] signature;
    public final String payloadUrl;
    /** Expected payload size in bytes, or -1 when the configuration does not provide it. */
    public final long payloadSize;
    /**
     * Optional fixed entry class from the signed server catalog, used to register the plugin's X2C
     * resource module eagerly. Null keeps lazy module discovery.
     */
    public final String entryClassName;

    private PluginSpec(Builder builder) throws PluginException {
        if (builder.descriptor == null || builder.descriptor.length == 0) {
            throw new PluginException("CONFIG_INVALID", "Missing plugin descriptor");
        }
        try {
            descriptor = PluginDescriptor.parse(new ByteArrayInputStream(builder.descriptor));
        } catch (IOException error) {
            throw new PluginException("CONFIG_INVALID", "Invalid plugin descriptor", error);
        }
        pluginId = descriptor.pluginId;
        versionCode = descriptor.versionCode;
        if (builder.expectedPluginId != null && !builder.expectedPluginId.equals(pluginId)) {
            throw new PluginException("CONFIG_INVALID", "Configuration pluginId "
                    + builder.expectedPluginId + " does not match descriptor " + pluginId);
        }
        if (builder.expectedVersionCode > 0 && builder.expectedVersionCode != versionCode) {
            throw new PluginException("CONFIG_INVALID", "Configuration versionCode "
                    + builder.expectedVersionCode + " does not match descriptor " + versionCode
                    + " for " + pluginId);
        }
        if (builder.signature == null || builder.signature.length == 0) {
            throw new PluginException("CONFIG_INVALID", "Missing signature for " + pluginId);
        }
        if (builder.payloadUrl == null || builder.payloadUrl.trim().isEmpty()) {
            throw new PluginException("CONFIG_INVALID", "Missing payload URL for " + pluginId);
        }
        if (builder.entryClassName != null
                && !builder.entryClassName.matches("[A-Za-z_$][A-Za-z0-9_$.]*")) {
            throw new PluginException("CONFIG_INVALID",
                    "Invalid entry class for " + pluginId + ": " + builder.entryClassName);
        }
        descriptorBytes = builder.descriptor.clone();
        signature = builder.signature.clone();
        payloadUrl = builder.payloadUrl.trim();
        payloadSize = builder.payloadSize;
        entryClassName = builder.entryClassName;
    }

    /**
     * @param descriptor the signed seven-line descriptor bytes
     * @param signature the publisher signature over the descriptor
     * @param payloadUrl immutable URL of the DEX JAR (content-addressed URLs are recommended)
     */
    public static Builder builder(byte[] descriptor, byte[] signature, String payloadUrl) {
        return new Builder(descriptor, signature, payloadUrl);
    }

    /** Identity of this exact signed payload. */
    String key() {
        return pluginId + '@' + versionCode + '#' + descriptor.sha256;
    }

    @Override public boolean equals(Object other) {
        if (!(other instanceof PluginSpec)) return false;
        PluginSpec that = (PluginSpec) other;
        return Arrays.equals(descriptorBytes, that.descriptorBytes)
                && Arrays.equals(signature, that.signature)
                && payloadUrl.equals(that.payloadUrl)
                && Objects.equals(entryClassName, that.entryClassName);
    }

    @Override public int hashCode() {
        return Arrays.hashCode(descriptorBytes) * 31 + payloadUrl.hashCode();
    }

    @Override public String toString() {
        return "PluginSpec{" + pluginId + '@' + versionCode + ", " + payloadUrl + '}';
    }

    public static final class Builder {
        private final byte[] descriptor;
        private final byte[] signature;
        private final String payloadUrl;
        private long payloadSize = -1L;
        private String entryClassName;
        private String expectedPluginId;
        private long expectedVersionCode;

        private Builder(byte[] descriptor, byte[] signature, String payloadUrl) {
            this.descriptor = descriptor;
            this.signature = signature;
            this.payloadUrl = payloadUrl;
        }

        public Builder payloadSize(long bytes) {
            payloadSize = bytes;
            return this;
        }

        public Builder entryClassName(String className) {
            entryClassName = className;
            return this;
        }

        /** Cross-checks the configuration's own pluginId/versionCode fields with the descriptor. */
        public Builder expect(String pluginId, long versionCode) {
            expectedPluginId = pluginId;
            expectedVersionCode = versionCode;
            return this;
        }

        public PluginSpec build() throws PluginException {
            return new PluginSpec(this);
        }
    }
}
