package dev.x2c.plugin.loader;

import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;

/** Pure-Java publisher signature verifier, separated from Android installation I/O for testing. */
public final class PluginSignatureVerifier {
    private PluginSignatureVerifier() {}

    public static void verify(
            PluginDescriptor descriptor, byte[] signature, PublicKey publisherKey)
            throws GeneralSecurityException {
        if (descriptor == null || signature == null || publisherKey == null) {
            throw new GeneralSecurityException("Descriptor, signature and publisher key are required");
        }
        Signature verifier = Signature.getInstance(PluginDescriptor.SIGNATURE_ALGORITHM);
        verifier.initVerify(publisherKey);
        verifier.update(descriptor.signedBytes());
        if (!verifier.verify(signature)) {
            throw new GeneralSecurityException("Plugin publisher signature is invalid");
        }
    }
}
