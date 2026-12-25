package android.util;

/** JVM double of the framework class, which is not on the unit-test classpath. */
public final class Base64 {
    public static final int DEFAULT = 0;

    private Base64() {}

    public static byte[] decode(String value, int flags) {
        return java.util.Base64.getMimeDecoder().decode(value);
    }
}
