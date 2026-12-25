package dev.x2c.plugin.loader;

import android.util.Base64;
import dev.x2c.runtime.X2cSafety;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;

/** Pure-Java publisher signature verifier, separated from Android installation I/O for testing. */
public final class PluginSignatureVerifier {
    private PluginSignatureVerifier() {}

    /**
     * The publisher's RSA public key from the output of {@code openssl rsa -pubout}: PEM text, or the
     * Base64 of its DER form. An unusable key is reported and returns null, with which
     * {@code PluginRepository.Config} rejects every plugin.
     */
    public static PublicKey publicKey(String pemOrBase64) {
        try {
            String encoded = pemOrBase64.replaceAll("-----[A-Z ]+-----", "");
            return KeyFactory.getInstance("RSA").generatePublic(
                    new X509EncodedKeySpec(Base64.decode(encoded, Base64.DEFAULT)));
        } catch (GeneralSecurityException | RuntimeException unusable) {
            X2cSafety.misuse("PluginSignatureVerifier.publicKey", unusable);
            return null;
        }
    }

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
