package dev.x2c.plugin.runtime;

/**
 * Assignment of plugin Services to the fixed host Service containers (pure Java).
 *
 * <p>A slot stays assigned while its container may exist or may still be created: an instance is
 * running, a start has not been delivered yet, or a connection is bound. A full pool reclaims the
 * least recently used slot that is none of those, so the capacity limits concurrently used
 * Services, not the number of Services ever used in the process.</p>
 */
final class PluginServiceSlots {
    static final int NO_SLOT = -1;

    private static final class Slot {
        String key;
        boolean active;
        int pendingStarts;
        int connections;
        long lastUse;

        boolean isIdle() {
            return !active && pendingStarts == 0 && connections == 0;
        }
    }

    private final Slot[] slots;
    private long clock;

    PluginServiceSlots(int capacity) {
        slots = new Slot[capacity];
        for (int index = 0; index < capacity; index++) slots[index] = new Slot();
    }

    /** The slot currently assigned to {@code key}, or {@link #NO_SLOT}. */
    synchronized int find(String key) {
        for (int index = 0; index < slots.length; index++) {
            if (key.equals(slots[index].key)) return index;
        }
        return NO_SLOT;
    }

    /** Assigns a slot and counts one undelivered start; {@link #NO_SLOT} when all are in use. */
    synchronized int acquireForStart(String key) {
        int slot = acquire(key);
        if (slot != NO_SLOT) slots[slot].pendingStarts++;
        return slot;
    }

    /** Assigns a slot and counts one connection; {@link #NO_SLOT} when all are in use. */
    synchronized int acquireForBind(String key) {
        int slot = acquire(key);
        if (slot != NO_SLOT) slots[slot].connections++;
        return slot;
    }

    private int acquire(String key) {
        int slot = find(key);
        if (slot == NO_SLOT) {
            for (int index = 0; index < slots.length; index++) {
                Slot candidate = slots[index];
                if (!candidate.isIdle()) continue;
                if (slot == NO_SLOT || candidate.lastUse < slots[slot].lastUse) slot = index;
            }
            if (slot == NO_SLOT) return NO_SLOT;
            slots[slot].key = key;
        }
        slots[slot].lastUse = ++clock;
        return slot;
    }

    /** The start reached the container, or the system refused it. */
    synchronized void startSettled(int slot) {
        if (slots[slot].pendingStarts > 0) slots[slot].pendingStarts--;
    }

    /** A connection was unbound, or the system refused the bind. */
    synchronized void unbound(int slot) {
        if (slots[slot].connections > 0) slots[slot].connections--;
    }

    /** The key of the container that is being created, or null for an unassigned slot. */
    synchronized String created(int slot) {
        slots[slot].active = slots[slot].key != null;
        return slots[slot].key;
    }

    /** The system only destroys a Service without outstanding starts or auto-create bindings. */
    synchronized void destroyed(int slot) {
        slots[slot].active = false;
        slots[slot].pendingStarts = 0;
        slots[slot].connections = 0;
    }

    synchronized void removePlugin(String pluginId) {
        for (Slot slot : slots) {
            if (slot.key != null && slot.key.startsWith(pluginId + '/')) {
                slot.key = null;
                slot.active = false;
                slot.pendingStarts = 0;
                slot.connections = 0;
            }
        }
    }
}
