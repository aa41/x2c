package dev.x2c.plugin.api;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

public final class PluginRoutesTest {
    @Test public void pathSyntaxAndHugeInputNeverOverflowTheStack() {
        StringBuilder huge = new StringBuilder();
        for (int index = 0; index < 50000; index++) huge.append("/a");
        org.junit.Assert.assertEquals(huge.toString(), PluginRoutes.normalizePath(huge.toString()));
        org.junit.Assert.assertEquals("/a-b_1/C", PluginRoutes.normalizePath("/a-b_1/C/"));
        for (String invalid : new String[] {"a", "//a", "/a//b", "/a b", "/a.b", "//", "/\u4e2d"}) {
            try {
                PluginRoutes.normalizePath(invalid);
            } catch (IllegalArgumentException expected) {
                continue;
            }
            org.junit.Assert.fail("Accepted " + invalid);
        }
    }

    @Test public void normalizesPaths() {
        assertEquals("", PluginRoutes.normalizePath(null));
        assertEquals("", PluginRoutes.normalizePath(""));
        assertEquals("", PluginRoutes.normalizePath("/"));
        assertEquals("/detail", PluginRoutes.normalizePath("/detail/"));
        assertEquals("/video/detail_v2", PluginRoutes.normalizePath(" /video/detail_v2 "));
    }

    @Test public void rejectsInvalidPaths() {
        for (String path : new String[] {"detail", "/a//b", "/a b", "/a?b", "/../x", "/a.b"}) {
            try {
                PluginRoutes.normalizePath(path);
                fail("Expected invalid path: " + path);
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("Invalid route path"));
            }
        }
    }

    @Test public void parsesPluginRoutesWithDecodedQuery() {
        PluginRoutes.Target target = PluginRoutes.parse(
                "x2c://com.example.checkout/order/detail?orderId=42&title=Hi%20%E4%BD%A0&flag#frag");
        assertEquals("com.example.checkout", target.target);
        assertEquals("/order/detail", target.path);
        assertEquals("42", target.query.get("orderId"));
        assertEquals("Hi 你", target.query.get("title"));
        assertEquals("", target.query.get("flag"));
        assertFalse(target.isHost());
    }

    @Test public void parsesEntryAndHostRoutes() {
        PluginRoutes.Target entry = PluginRoutes.parse("x2c://com.example.checkout");
        assertEquals("", entry.path);
        assertEquals("", PluginRoutes.parse("x2c://com.example.checkout/?a=1").path);
        PluginRoutes.Target host = PluginRoutes.parse("x2c://host/settings");
        assertTrue(host.isHost());
        assertEquals("/settings", host.path);
    }

    @Test public void rejectsMalformedUris() {
        for (String uri : new String[] {"https://example.com/a", "x2c:///detail", "x2c://a b/c",
                "x2c://plugin/a?%zz=1", "x2c://plugin/a?=1"}) {
            try {
                PluginRoutes.parse(uri);
                fail("Expected invalid URI: " + uri);
            } catch (IllegalArgumentException expected) {
                // expected
            }
        }
    }
}
