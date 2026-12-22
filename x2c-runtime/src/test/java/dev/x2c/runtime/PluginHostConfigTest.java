package dev.x2c.runtime;

import org.junit.Test;

public final class PluginHostConfigTest {
    @Test public void configurationIsImmutableAndNormalizesHostStyleNames() throws Exception {
        configurationIsImmutableAndNormalizesHostStyleNamesScenario();
    }

    @Test public void equivalentConfigurationsHaveValueSemantics() throws Exception {
        equivalentConfigurationsHaveValueSemanticsScenario();
    }

    @Test public void invalidAndDuplicateEntriesAreReportedAndSkipped() throws Exception {
        invalidAndDuplicateEntriesAreReportedAndSkippedScenario();
    }

    private static void equivalentConfigurationsHaveValueSemanticsScenario() {
        PluginHostConfig first = PluginHostConfig.builder()
                .defaultActivityTheme("@style/HostPluginDefault")
                .activityTheme("commerce.detail.light.v1", 0x7f120001)
                .build();
        PluginHostConfig equivalent = PluginHostConfig.builder()
                .defaultActivityTheme("style/HostPluginDefault")
                .activityTheme("commerce.detail.light.v1", 0x7f120001)
                .build();
        PluginHostConfig different = PluginHostConfig.builder()
                .defaultActivityTheme("HostPluginDefault")
                .activityTheme("commerce.detail.light.v1", 0x7f120002)
                .build();

        if (!first.sameAs(equivalent)) {
            throw new AssertionError("Equivalent immutable host theme configurations must match");
        }
        if (first.sameAs(different)) {
            throw new AssertionError("Different host theme configurations must not match");
        }
    }

    private static void configurationIsImmutableAndNormalizesHostStyleNamesScenario() {
        PluginHostConfig.Builder builder = PluginHostConfig.builder()
                .defaultActivityTheme("@style/HostPluginDefault")
                .activityTheme("commerce.detail.light.v1", 0x7f120001);
        PluginHostConfig config = builder.build();
        builder.activityTheme("video.home.light.v1", "style/HostPluginVideo");

        assertEquals("HostPluginDefault", config.defaultActivityTheme.resourceName);
        assertEquals(1, config.activityThemes.size());
        assertEquals(
                0x7f120001,
                config.activityThemes.get("commerce.detail.light.v1").resourceId);
        try {
            config.activityThemes.clear();
            throw new AssertionError("Expected immutable Activity theme map");
        } catch (UnsupportedOperationException expected) {
            // Expected.
        }
    }

    private static void invalidAndDuplicateEntriesAreReportedAndSkippedScenario() {
        final java.util.List<String> problems = new java.util.ArrayList<String>();
        X2cMonitor.Listener listener = new X2cMonitor.Listener() {
            @Override public void onEvent(X2cEvent event) {
                if (X2cEvent.ErrorCodes.API_MISUSE.equals(event.errorCode)) {
                    problems.add(event.error.getMessage());
                }
            }
        };
        X2cMonitor.addListener(listener);
        PluginHostConfig config;
        try {
            config = PluginHostConfig.builder()
                    .defaultActivityTheme(0)
                    .defaultActivityTheme((String) null)
                    .defaultActivityTheme(1)
                    .defaultActivityTheme(2)
                    .activityTheme("bad key", 1)
                    .activityTheme(null, 1)
                    .activityTheme("valid.key", "other.package:style/Theme")
                    .activityTheme("valid.key", "@HostTheme")
                    .activityTheme("same.key", 1)
                    .activityTheme("same.key", 2)
                    .build();
        } finally {
            X2cMonitor.removeListener(listener);
        }
        assertEquals(1, config.defaultActivityTheme.resourceId);
        assertEquals(1, config.activityThemes.size());
        assertEquals(1, config.activityThemes.get("same.key").resourceId);
        assertEquals(8, problems.size());
    }

    private static void assertEquals(int expected, int actual) {
        if (expected != actual) {
            throw new AssertionError("Expected " + expected + " but was " + actual);
        }
    }

    private static void assertEquals(String expected, String actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected '" + expected + "' but was '" + actual + "'");
        }
    }
}
