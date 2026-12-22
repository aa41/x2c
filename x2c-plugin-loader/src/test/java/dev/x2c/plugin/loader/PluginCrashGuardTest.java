package dev.x2c.plugin.loader;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.x2c.runtime.X2cEvent;
import dev.x2c.runtime.X2cMonitor;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class PluginCrashGuardTest {
    private static final String LOAD = PluginCrashGuard.SCOPE_LOAD;
    private static final String PAGE = "sample.DetailActivity";
    /** Above any real pid_max, so /proc never contains it. */
    private static final int DEAD_PID = 99999999;

    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private final List<X2cEvent> events = new ArrayList<X2cEvent>();
    private final X2cMonitor.Listener listener = events::add;
    private long now = 1_000_000L;

    @Before public void listen() { X2cMonitor.addListener(listener); }
    @After public void stopListening() { X2cMonitor.removeListener(listener); }

    private PluginCrashGuard process() {
        return new PluginCrashGuard(
                new File(folder.getRoot(), "guard"), DEAD_PID, 3, 1_000L, () -> now);
    }

    private void crash(String phase, int times) {
        for (int index = 0; index < times; index++) process().begin(phase, "p", 7);
    }

    @Test public void consecutiveCrashesBlockOnlyThatVersion() {
        crash(PAGE, 2);
        assertFalse(process().isBlocked(PAGE, "p", 7));
        crash(PAGE, 1);
        PluginCrashGuard next = process();
        assertTrue(next.isBlocked(PAGE, "p", 7));
        assertFalse(next.isBlocked(PAGE, "p", 8));
        assertFalse(next.isBlocked(PAGE, "q", 7));
        assertEquals("PLUGIN_CRASHED", events.get(0).errorCode);
        assertEquals("PLUGIN_CRASH_BLOCKED", events.get(events.size() - 1).errorCode);
        assertEquals(PAGE, events.get(events.size() - 1).attributes.get("scope"));
    }

    @Test public void successResetsButContainedFailureDoesNot() {
        crash(LOAD, 2);
        PluginCrashGuard failing = process();
        failing.begin(LOAD, "p", 7);
        failing.end(LOAD, "p", 7, false);
        crash(LOAD, 1);
        PluginCrashGuard blocked = process();
        assertTrue(blocked.isBlocked(LOAD, "p", 7));
        blocked.end(LOAD, "p", 7, true);
        assertFalse(blocked.isBlocked(LOAD, "p", 7));
        assertFalse(process().isBlocked(LOAD, "p", 7));
    }

    @Test public void healthyScopesNeitherHideNorSufferFromACrashingPage() {
        for (int index = 0; index < 3; index++) {
            PluginCrashGuard guard = process();
            guard.begin(LOAD, "p", 7);
            guard.end(LOAD, "p", 7, true);
            guard.begin("sample.HomeActivity", "p", 7);
            guard.end("sample.HomeActivity", "p", 7, true);
            guard.begin(PAGE, "p", 7);
        }
        assertTrue(process().isBlocked(PAGE, "p", 7));
        assertFalse(process().isBlocked("sample.HomeActivity", "p", 7));
        assertFalse(process().isBlocked(LOAD, "p", 7));
    }

    @Test public void cooldownAllowsOneMoreAttempt() {
        crash(PAGE, 3);
        assertTrue(process().isBlocked(PAGE, "p", 7));
        now += 1_000L;
        assertFalse(process().isBlocked(PAGE, "p", 7));
        crash(PAGE, 1);
        assertTrue(process().isBlocked(PAGE, "p", 7));
        now = 0L; // Clock set backwards.
        assertFalse(process().isBlocked(PAGE, "p", 7));
    }

    @Test public void corruptFilesAndDisabledGuardNeverBlock() throws Exception {
        File directory = folder.newFolder("guard");
        Files.write(new File(directory, "crashes.properties").toPath(),
                "sample.DetailActivity@p@7.count=\\uZZZZ".getBytes("UTF-8"));
        Files.write(new File(directory, "junk.open").toPath(), new byte[0]);
        assertFalse(process().isBlocked(PAGE, "p", 7));
        crash(PAGE, 3);
        assertFalse(new PluginCrashGuard(directory, DEAD_PID, 0, 1_000L, () -> now)
                .isBlocked(PAGE, "p", 7));
    }

    @Test public void unwritableDirectoryDisablesOnlyTheProtection() throws Exception {
        File file = folder.newFile("not-a-directory");
        PluginCrashGuard guard = new PluginCrashGuard(file, DEAD_PID, 3, 1_000L, () -> now);
        guard.begin(PAGE, "p", 7);
        guard.end(PAGE, "p", 7, true);
        assertFalse(guard.isBlocked(PAGE, "p", 7));
    }
}
