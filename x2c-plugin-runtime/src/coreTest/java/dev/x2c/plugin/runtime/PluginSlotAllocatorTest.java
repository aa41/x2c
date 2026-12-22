package dev.x2c.plugin.runtime;

import dev.x2c.plugin.api.PluginLaunchMode;
import dev.x2c.plugin.api.PluginConfigChange;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

public final class PluginSlotAllocatorTest {
    @Test public void configHandlingFamiliesHaveTheirOwnSlots() {
        PluginSlotAllocator allocator = new PluginSlotAllocator(8);
        assertEquals(0, allocator.allocate(
                "one", "A", ContainerFamily.OPAQUE, PluginLaunchMode.STANDARD));
        assertEquals(0, allocator.allocate(
                "one", "B", ContainerFamily.OPAQUE_CONFIG, PluginLaunchMode.STANDARD));
        assertEquals(ContainerFamily.OPAQUE_CONFIG, ContainerFamily.of(
                dev.x2c.plugin.api.PluginWindowProfile.OPAQUE, PluginConfigChange.ORIENTATION.mask));
        assertEquals(ContainerFamily.TRANSLUCENT, ContainerFamily.of(
                dev.x2c.plugin.api.PluginWindowProfile.TRANSLUCENT, 0));
    }

    @Test public void declaredChangesAreForwardedAndOthersRecreate() {
        int rotation = PluginConfigChange.mask(PluginConfigChange.ORIENTATION,
                PluginConfigChange.SCREEN_SIZE, PluginConfigChange.SMALLEST_SCREEN_SIZE,
                PluginConfigChange.SCREEN_LAYOUT);
        // Rotation diff as reported by Configuration.diff, including hidden window bits.
        int rotationDiff = rotation | 0x20000000;
        if (ConfigChangePolicy.requiresRecreate(rotationDiff, rotation)) {
            throw new AssertionError("Declared rotation changes must be forwarded");
        }
        if (!ConfigChangePolicy.requiresRecreate(rotationDiff | PluginConfigChange.UI_MODE.mask,
                rotation)) {
            throw new AssertionError("An undeclared uiMode change must recreate");
        }
        if (ConfigChangePolicy.requiresRecreate(0x20000000, 0)) {
            throw new AssertionError("Hidden-only bits never recreate");
        }
        assertEquals(0x40007FFF, PluginConfigChange.ALL_MASK);
    }

    @Test public void allocationIsStableAndProfilesAndLaunchModesAreIndependent() {
        allocationIsStableAndProfilesAndLaunchModesAreIndependentScenario();
    }

    @Test public void uninstallReleasesOnlyThatPluginsSlots() {
        uninstallReleasesOnlyThatPluginsSlotsScenario();
    }

    @Test public void recreatedContainerClaimsItsSlotAfterProcessDeath() {
        recreatedContainerClaimsItsSlotAfterProcessDeathScenario();
    }

    @Test public void singleTaskOwnershipSurvivesProcessDeath() {
        singleTaskOwnershipSurvivesProcessDeathScenario();
    }

    @Test public void releaseOnlyFreesTheCurrentOwner() {
        releaseOnlyFreesTheCurrentOwnerScenario();
    }

    @Test public void persistenceIgnoresInvalidAndConflictingEntries() {
        persistenceIgnoresInvalidAndConflictingEntriesScenario();
    }

    @Test public void standardAndSingleTopAreNotPersisted() {
        standardAndSingleTopAreNotPersistedScenario();
    }

    private static void allocationIsStableAndProfilesAndLaunchModesAreIndependentScenario() {
        PluginSlotAllocator allocator = new PluginSlotAllocator(8);
        assertEquals(0, allocator.allocate(
                "one", "A", ContainerFamily.OPAQUE, PluginLaunchMode.STANDARD));
        assertEquals(0, allocator.allocate(
                "one", "A", ContainerFamily.OPAQUE, PluginLaunchMode.STANDARD));
        assertEquals(1, allocator.allocate(
                "two", "A", ContainerFamily.OPAQUE, PluginLaunchMode.STANDARD));
        assertEquals(0, allocator.allocate(
                "one", "A", ContainerFamily.OPAQUE, PluginLaunchMode.SINGLE_TOP));
        assertEquals(0, allocator.allocate(
                "one", "A", ContainerFamily.TRANSLUCENT, PluginLaunchMode.STANDARD));
    }

    private static PluginSlotAllocator full(PluginLaunchMode mode, boolean live) {
        PluginSlotAllocator allocator = new PluginSlotAllocator(8);
        for (int index = 0; index < 8; index++) {
            assertEquals(index, allocator.allocate("p" + index, "A", OPAQUE, mode));
            if (live) allocator.containerCreated(OPAQUE, mode, index);
        }
        return allocator;
    }

    @Test public void fullPoolReclaimsTheLeastRecentlyUsedIdleSlot() {
        for (PluginLaunchMode mode : PluginLaunchMode.values()) {
            PluginSlotAllocator allocator = full(mode, false);
            allocator.containerCreated(OPAQUE, mode, 0);
            allocator.allocate("p1", "A", OPAQUE, mode); // p1 becomes the most recent.
            assertEquals(2, allocator.allocate("extra", "A", OPAQUE, mode));
            assertEquals("p0/A", allocator.owner(OPAQUE, mode, 0));
            assertEquals("p1/A", allocator.owner(OPAQUE, mode, 1));
            assertEquals("extra/A", allocator.owner(OPAQUE, mode, 2));
        }
    }

    @Test public void liveStandardAndSingleTopSlotsAreShared() {
        for (PluginLaunchMode mode : new PluginLaunchMode[] {
                PluginLaunchMode.STANDARD, PluginLaunchMode.SINGLE_TOP}) {
            PluginSlotAllocator allocator = full(mode, true);
            assertEquals(0, allocator.allocate("extra", "A", OPAQUE, mode));
            // Redirect after a misrouted onNewIntent: the hosted Activity pins its slot, and the
            // relaunch must resolve to another container or it would loop.
            allocator.claim("p0", "A", OPAQUE, mode, 0);
            assertEquals(1, allocator.allocate("extra", "A", OPAQUE, mode));
        }
    }

    @Test public void liveSingleInstanceSlotsAreNeverTakenOver() {
        for (PluginLaunchMode mode : new PluginLaunchMode[] {
                PluginLaunchMode.SINGLE_TASK, PluginLaunchMode.SINGLE_INSTANCE}) {
            PluginSlotAllocator allocator = full(mode, true);
            assertEquals(PluginSlotAllocator.NO_SLOT,
                    allocator.allocate("extra", "A", OPAQUE, mode));
            assertEquals(3, allocator.allocate("p3", "A", OPAQUE, mode));
            allocator.containerCreated(OPAQUE, mode, 5);
            allocator.containerDestroyed(OPAQUE, mode, 5);
            assertEquals(PluginSlotAllocator.NO_SLOT,
                    allocator.allocate("extra", "A", OPAQUE, mode));
            allocator.containerDestroyed(OPAQUE, mode, 5);
            assertEquals(5, allocator.allocate("extra", "A", OPAQUE, mode));
        }
    }

    private static void uninstallReleasesOnlyThatPluginsSlotsScenario() {
        PluginSlotAllocator allocator = new PluginSlotAllocator(8);
        assertEquals(0, allocator.allocate(
                "one", "A", ContainerFamily.OPAQUE, PluginLaunchMode.SINGLE_INSTANCE));
        assertEquals(1, allocator.allocate(
                "two", "A", ContainerFamily.OPAQUE, PluginLaunchMode.SINGLE_INSTANCE));
        allocator.removePlugin("one");
        assertEquals(0, allocator.allocate(
                "three", "A", ContainerFamily.OPAQUE, PluginLaunchMode.SINGLE_INSTANCE));
        assertEquals(1, allocator.allocate(
                "two", "A", ContainerFamily.OPAQUE, PluginLaunchMode.SINGLE_INSTANCE));
    }

    private static final ContainerFamily OPAQUE = ContainerFamily.OPAQUE;

    /** Process 1: A=0, B=1. Process 2 recreates B (top) first; later launches must not reuse 1. */
    private static void recreatedContainerClaimsItsSlotAfterProcessDeathScenario() {
        PluginSlotAllocator before = new PluginSlotAllocator(8);
        assertEquals(0, before.allocate("p", "A", OPAQUE, PluginLaunchMode.SINGLE_TOP));
        assertEquals(1, before.allocate("p", "B", OPAQUE, PluginLaunchMode.SINGLE_TOP));

        PluginSlotAllocator after = new PluginSlotAllocator(8);
        after.claim("p", "B", OPAQUE, PluginLaunchMode.SINGLE_TOP, 1);
        assertEquals(0, after.allocate("p", "C", OPAQUE, PluginLaunchMode.SINGLE_TOP));
        assertEquals(2, after.allocate("p", "A", OPAQUE, PluginLaunchMode.SINGLE_TOP));
        assertEquals("p/B", after.owner(OPAQUE, PluginLaunchMode.SINGLE_TOP, 1));

        // A misrouted onNewIntent pins slot 1 to its hosted delegate and evicts the stale key.
        after.claim("p", "A", OPAQUE, PluginLaunchMode.SINGLE_TOP, 1);
        after.claim("p", "B", OPAQUE, PluginLaunchMode.SINGLE_TOP, 1);
        assertEquals("p/B", after.owner(OPAQUE, PluginLaunchMode.SINGLE_TOP, 1));
        assertEquals(2, after.allocate("p", "A", OPAQUE, PluginLaunchMode.SINGLE_TOP));
    }

    /** Dormant singleTask containers are never recreated before the next launch. */
    private static void singleTaskOwnershipSurvivesProcessDeathScenario() {
        MemoryStore disk = new MemoryStore();
        PluginSlotAllocator before = new PluginSlotAllocator(8);
        before.attachStore(disk);
        assertEquals(0, before.allocate("p", "A", OPAQUE, PluginLaunchMode.SINGLE_TASK));
        assertEquals(1, before.allocate("p", "B", OPAQUE, PluginLaunchMode.SINGLE_TASK));
        assertEquals("p/B", disk.values.get(
                PluginSlotAllocator.encodeSlot(OPAQUE, PluginLaunchMode.SINGLE_TASK, 1)));

        PluginSlotAllocator after = new PluginSlotAllocator(8);
        after.attachStore(disk.copy());
        assertEquals(2, after.allocate("p", "C", OPAQUE, PluginLaunchMode.SINGLE_TASK));
        assertEquals(1, after.allocate("p", "B", OPAQUE, PluginLaunchMode.SINGLE_TASK));
        assertEquals(0, after.allocate("p", "A", OPAQUE, PluginLaunchMode.SINGLE_TASK));
    }

    private static void releaseOnlyFreesTheCurrentOwnerScenario() {
        MemoryStore disk = new MemoryStore();
        PluginSlotAllocator allocator = new PluginSlotAllocator(8);
        allocator.attachStore(disk);
        assertEquals(0, allocator.allocate("p", "A", OPAQUE, PluginLaunchMode.SINGLE_INSTANCE));
        allocator.claim("p", "B", OPAQUE, PluginLaunchMode.SINGLE_INSTANCE, 0);
        // A's finishing container must not free a slot that B now owns.
        allocator.release("p", "A", OPAQUE, PluginLaunchMode.SINGLE_INSTANCE, 0);
        assertEquals("p/B", allocator.owner(OPAQUE, PluginLaunchMode.SINGLE_INSTANCE, 0));
        allocator.release("p", "B", OPAQUE, PluginLaunchMode.SINGLE_INSTANCE, 0);
        assertNull(allocator.owner(OPAQUE, PluginLaunchMode.SINGLE_INSTANCE, 0));
        assertEquals(0, disk.values.size());
    }

    private static void persistenceIgnoresInvalidAndConflictingEntriesScenario() {
        MemoryStore disk = new MemoryStore();
        disk.values.put("OPAQUE/SINGLE_TASK/3", "p/A");
        disk.values.put("OPAQUE/SINGLE_TASK/99", "p/B");
        disk.values.put("UNKNOWN/SINGLE_TASK/1", "p/C");
        disk.values.put("OPAQUE/STANDARD/1", "p/D");
        disk.values.put("OPAQUE/SINGLE_TASK/x", "p/E");
        disk.values.put("OPAQUE/SINGLE_TASK/4", "no-separator");
        PluginSlotAllocator allocator = new PluginSlotAllocator(8);
        // Live in-memory ownership wins over the persisted snapshot.
        allocator.claim("p", "Live", OPAQUE, PluginLaunchMode.SINGLE_TASK, 3);
        allocator.attachStore(disk);
        assertEquals("p/Live", allocator.owner(OPAQUE, PluginLaunchMode.SINGLE_TASK, 3));
        assertEquals(1, disk.values.size());
        assertEquals("p/Live", disk.values.get("OPAQUE/SINGLE_TASK/3"));
    }

    private static void standardAndSingleTopAreNotPersistedScenario() {
        MemoryStore disk = new MemoryStore();
        PluginSlotAllocator allocator = new PluginSlotAllocator(8);
        allocator.attachStore(disk);
        allocator.allocate("p", "A", OPAQUE, PluginLaunchMode.STANDARD);
        allocator.allocate("p", "B", OPAQUE, PluginLaunchMode.SINGLE_TOP);
        assertEquals(0, disk.values.size());
    }

    private static final class MemoryStore implements PluginSlotAllocator.SlotStore {
        final Map<String, String> values = new HashMap<String, String>();

        @Override public Map<String, String> load() {
            return new HashMap<String, String>(values);
        }

        @Override public void save(Map<String, String> assignments) {
            values.clear();
            values.putAll(assignments);
        }

        MemoryStore copy() {
            MemoryStore copy = new MemoryStore();
            copy.values.putAll(values);
            return copy;
        }
    }

    private static void assertNull(Object actual) {
        if (actual != null) throw new AssertionError("Expected null but was " + actual);
    }

    private static void assertEquals(int expected, int actual) {
        if (expected != actual) {
            throw new AssertionError("Expected " + expected + " but was " + actual);
        }
    }

    private static void assertEquals(Enum<?> expected, Enum<?> actual) {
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
