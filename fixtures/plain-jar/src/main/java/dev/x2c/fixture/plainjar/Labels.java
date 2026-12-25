package dev.x2c.fixture.plainjar;

/** Plugin-private helper that reaches the payload through a plain JAR dependency. */
public final class Labels {
    private Labels() {}

    public static String quote(String value) {
        return '"' + value + '"';
    }
}
