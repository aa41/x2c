package dev.x2c.plugin.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public final class PluginServiceSlotsTest {
    private static final int NO_SLOT = PluginServiceSlots.NO_SLOT;
    private final PluginServiceSlots slots = new PluginServiceSlots(2);

    @Test public void finishedServicesReleaseTheirContainer() {
        assertEquals(0, slots.acquireForStart("p/A"));
        assertEquals("p/A", slots.created(0));
        slots.startSettled(0);
        assertEquals(1, slots.acquireForBind("p/B"));
        assertEquals(NO_SLOT, slots.acquireForStart("p/C"));
        slots.destroyed(0);
        assertEquals(0, slots.acquireForStart("p/C"));
        assertEquals(NO_SLOT, slots.find("p/A"));
        assertEquals("p/C", slots.created(0));
    }

    @Test public void undeliveredStartsAndConnectionsKeepTheSlot() {
        assertEquals(0, slots.acquireForStart("p/A"));
        assertEquals(1, slots.acquireForBind("p/B"));
        assertEquals(1, slots.acquireForBind("p/B"));
        slots.unbound(1);
        assertEquals(NO_SLOT, slots.acquireForBind("p/C"));
        slots.unbound(1);
        assertEquals(1, slots.acquireForBind("p/C"));
        // The system refused A's start: nothing will ever be created for it.
        slots.startSettled(0);
        assertEquals(0, slots.acquireForBind("p/D"));
    }

    @Test public void idleSlotsAreReclaimedLeastRecentlyUsedFirst() {
        slots.acquireForStart("p/A");
        slots.acquireForStart("p/B");
        slots.startSettled(0);
        slots.startSettled(1);
        assertEquals(0, slots.acquireForStart("p/A"));
        slots.startSettled(0);
        assertEquals(1, slots.acquireForStart("p/C"));
    }

    @Test public void unassignedContainerHasNoOwner() {
        assertNull(slots.created(1));
        slots.acquireForStart("p/A");
        assertNull(slots.created(1));
    }

    @Test public void removePluginOnlyDropsThatPlugin() {
        slots.acquireForStart("p/A");
        slots.acquireForStart("pq/A");
        slots.removePlugin("p");
        assertEquals(NO_SLOT, slots.find("p/A"));
        assertEquals(1, slots.find("pq/A"));
    }
}
