package dev.x2c.plugin.runtime;

import dev.x2c.plugin.api.PluginLaunchMode;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Thread-safe slot assignment shared by all installed plugins in this process.
 *
 * <p>A slot is one manifest container class. Android reuses singleTop/singleTask/singleInstance
 * containers by class, so the plugin Activity that owns a slot must stay stable for as long as
 * an instance of that class may exist:</p>
 * <ul>
 *   <li>A recreated container re-{@link #claim claims} its slot from its own Intent, so a slot
 *       restored after process death is never handed to another plugin Activity.</li>
 *   <li>singleTask/singleInstance instances can stay dormant in a task across process death
 *       without being recreated, so their assignments are persisted through {@link SlotStore}
 *       and {@link #release released} only when the instance really finishes.</li>
 * </ul>
 *
 * <p>The pool is shared by every plugin, and the number of delivered pages is not known when the host
 * ships, so a full pool is a normal state rather than an error. {@link #allocate} then reclaims the
 * least recently used slot that has no live container. standard/singleTop containers may also share
 * a live slot, because each instance resolves its plugin Activity from its own Intent and a
 * misrouted {@code onNewIntent} is redirected. A live singleTask/singleInstance slot is never taken
 * over; {@link #NO_SLOT} asks the caller to degrade the launch instead.</p>
 */
final class PluginSlotAllocator {
    /** Every slot of a singleTask/singleInstance pool backs a live container. */
    static final int NO_SLOT = -1;

    /** Persistence boundary for assignments that must survive process death. */
    interface SlotStore {
        /** Returns persisted {@link #encodeSlot slot keys} mapped to {@code pluginId/class}. */
        Map<String, String> load();

        /** Replaces the persisted snapshot. Called with the allocator lock held. */
        void save(Map<String, String> assignments);
    }

    private final int capacity;
    private final EnumMap<ContainerFamily,
            EnumMap<PluginLaunchMode, Map<String, Integer>>> slots =
            new EnumMap<ContainerFamily,
                    EnumMap<PluginLaunchMode, Map<String, Integer>>>(ContainerFamily.class);
    /** Live container instances per {@link #encodeSlot slot} in this process. */
    private final Map<String, Integer> live = new java.util.HashMap<String, Integer>();
    private SlotStore store;

    PluginSlotAllocator(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacity;
        for (ContainerFamily profile : ContainerFamily.values()) {
            EnumMap<PluginLaunchMode, Map<String, Integer>> profileSlots =
                    new EnumMap<PluginLaunchMode, Map<String, Integer>>(PluginLaunchMode.class);
            for (PluginLaunchMode mode : PluginLaunchMode.values()) {
                // Access order: iteration starts at the least recently launched or claimed key.
                profileSlots.put(mode, new LinkedHashMap<String, Integer>(16, 0.75f, true));
            }
            slots.put(profile, profileSlots);
        }
    }

    /** Attaches persistence once; persisted assignments never override live in-memory ones. */
    synchronized void attachStore(SlotStore value) {
        if (value == null) throw new NullPointerException("store");
        if (store != null) return;
        store = value;
        Map<String, String> persisted = value.load();
        if (persisted != null) {
            for (Map.Entry<String, String> entry : persisted.entrySet()) {
                restorePersisted(entry.getKey(), entry.getValue());
            }
        }
        persist();
    }

    synchronized boolean hasStore() {
        return store != null;
    }

    /** Returns the slot for this plugin Activity, or {@link #NO_SLOT}. */
    synchronized int allocate(
            String pluginId,
            String activityClass,
            ContainerFamily profile,
            PluginLaunchMode mode) {
        requireKey(pluginId, activityClass, profile, mode);
        Map<String, Integer> modeSlots = slots.get(profile).get(mode);
        String key = key(pluginId, activityClass);
        Integer existing = modeSlots.get(key);
        if (existing != null) return existing.intValue();
        int free = 0;
        while (free < capacity && modeSlots.containsValue(Integer.valueOf(free))) free++;
        if (free == capacity) {
            free = reclaimable(profile, mode, modeSlots);
            if (free == NO_SLOT) return NO_SLOT;
            evictSlot(modeSlots, free);
        }
        modeSlots.put(key, Integer.valueOf(free));
        if (isPersisted(mode)) persist();
        return free;
    }

    private int reclaimable(
            ContainerFamily profile, PluginLaunchMode mode, Map<String, Integer> modeSlots) {
        for (Integer slot : modeSlots.values()) {
            if (!live.containsKey(encodeSlot(profile, mode, slot.intValue()))) return slot;
        }
        return isPersisted(mode) ? NO_SLOT : modeSlots.values().iterator().next().intValue();
    }

    /** Counts a container instance created in this process. */
    synchronized void containerCreated(ContainerFamily profile, PluginLaunchMode mode, int slot) {
        String key = encodeSlot(profile, mode, slot);
        Integer count = live.get(key);
        live.put(key, Integer.valueOf(count == null ? 1 : count.intValue() + 1));
    }

    /** Balances {@link #containerCreated}. */
    synchronized void containerDestroyed(ContainerFamily profile, PluginLaunchMode mode, int slot) {
        String key = encodeSlot(profile, mode, slot);
        Integer count = live.get(key);
        if (count == null) return;
        if (count.intValue() <= 1) live.remove(key);
        else live.put(key, Integer.valueOf(count.intValue() - 1));
    }

    /**
     * Records that the container in {@code slot} hosts this plugin Activity. Any other key that
     * was assigned the same slot is evicted and will receive a fresh slot on its next launch.
     */
    synchronized void claim(
            String pluginId,
            String activityClass,
            ContainerFamily profile,
            PluginLaunchMode mode,
            int slot) {
        requireKey(pluginId, activityClass, profile, mode);
        requireSlot(slot);
        Map<String, Integer> modeSlots = slots.get(profile).get(mode);
        String key = key(pluginId, activityClass);
        Integer current = modeSlots.get(key);
        if (current != null && current.intValue() == slot) return;
        evictSlot(modeSlots, slot);
        modeSlots.put(key, Integer.valueOf(slot));
        if (isPersisted(mode)) persist();
    }

    /** Frees {@code slot} only if it is still assigned to this plugin Activity. */
    synchronized void release(
            String pluginId,
            String activityClass,
            ContainerFamily profile,
            PluginLaunchMode mode,
            int slot) {
        requireKey(pluginId, activityClass, profile, mode);
        requireSlot(slot);
        Map<String, Integer> modeSlots = slots.get(profile).get(mode);
        String key = key(pluginId, activityClass);
        Integer current = modeSlots.get(key);
        if (current == null || current.intValue() != slot) return;
        modeSlots.remove(key);
        if (isPersisted(mode)) persist();
    }

    /** Returns {@code pluginId/activityClass} assigned to the slot, or null. */
    synchronized String owner(ContainerFamily profile, PluginLaunchMode mode, int slot) {
        for (Map.Entry<String, Integer> entry : slots.get(profile).get(mode).entrySet()) {
            if (entry.getValue().intValue() == slot) return entry.getKey();
        }
        return null;
    }

    synchronized void removePlugin(String pluginId) {
        String prefix = pluginId + '/';
        for (EnumMap<PluginLaunchMode, Map<String, Integer>> profileSlots : slots.values()) {
            for (Map<String, Integer> modeSlots : profileSlots.values()) {
                Iterator<String> keys = modeSlots.keySet().iterator();
                while (keys.hasNext()) {
                    if (keys.next().startsWith(prefix)) keys.remove();
                }
            }
        }
        persist();
    }

    static boolean isPersisted(PluginLaunchMode mode) {
        return mode == PluginLaunchMode.SINGLE_TASK || mode == PluginLaunchMode.SINGLE_INSTANCE;
    }

    static String encodeSlot(ContainerFamily profile, PluginLaunchMode mode, int slot) {
        return profile.name() + '/' + mode.name() + '/' + slot;
    }

    private void restorePersisted(String encodedSlot, String owner) {
        if (encodedSlot == null || owner == null) return;
        String[] parts = encodedSlot.split("/", -1);
        if (parts.length != 3) return;
        ContainerFamily profile;
        PluginLaunchMode mode;
        int slot;
        try {
            profile = ContainerFamily.valueOf(parts[0]);
            mode = PluginLaunchMode.valueOf(parts[1]);
            slot = Integer.parseInt(parts[2]);
        } catch (IllegalArgumentException invalid) {
            return;
        }
        int separator = owner.indexOf('/');
        if (!isPersisted(mode) || slot < 0 || slot >= capacity
                || separator <= 0 || separator == owner.length() - 1) {
            return;
        }
        Map<String, Integer> modeSlots = slots.get(profile).get(mode);
        if (modeSlots.containsKey(owner) || modeSlots.containsValue(Integer.valueOf(slot))) return;
        modeSlots.put(owner, Integer.valueOf(slot));
    }

    private void persist() {
        if (store == null) return;
        Map<String, String> snapshot = new TreeMap<String, String>();
        for (Map.Entry<ContainerFamily, EnumMap<PluginLaunchMode, Map<String, Integer>>>
                profileSlots : slots.entrySet()) {
            for (Map.Entry<PluginLaunchMode, Map<String, Integer>> modeSlots
                    : profileSlots.getValue().entrySet()) {
                if (!isPersisted(modeSlots.getKey())) continue;
                for (Map.Entry<String, Integer> entry : modeSlots.getValue().entrySet()) {
                    snapshot.put(encodeSlot(profileSlots.getKey(), modeSlots.getKey(),
                            entry.getValue().intValue()), entry.getKey());
                }
            }
        }
        store.save(snapshot);
    }

    private static void evictSlot(Map<String, Integer> modeSlots, int slot) {
        Iterator<Map.Entry<String, Integer>> entries = modeSlots.entrySet().iterator();
        while (entries.hasNext()) {
            if (entries.next().getValue().intValue() == slot) entries.remove();
        }
    }

    private void requireSlot(int slot) {
        if (slot < 0 || slot >= capacity) {
            throw new IllegalArgumentException("Invalid slot " + slot + "; capacity is " + capacity);
        }
    }

    private static void requireKey(
            String pluginId,
            String activityClass,
            ContainerFamily profile,
            PluginLaunchMode mode) {
        if (pluginId == null || activityClass == null || profile == null || mode == null) {
            throw new NullPointerException("slot key, windowProfile and launchMode must not be null");
        }
    }

    private static String key(String pluginId, String activityClass) {
        return pluginId + '/' + activityClass;
    }
}
