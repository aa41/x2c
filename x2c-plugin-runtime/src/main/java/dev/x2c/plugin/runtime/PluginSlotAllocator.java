package dev.x2c.plugin.runtime;

import dev.x2c.plugin.api.PluginLaunchMode;
import dev.x2c.plugin.api.PluginWindowProfile;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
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
 */
final class PluginSlotAllocator {
    /** Persistence boundary for assignments that must survive process death. */
    interface SlotStore {
        /** Returns persisted {@link #encodeSlot slot keys} mapped to {@code pluginId/class}. */
        Map<String, String> load();

        /** Replaces the persisted snapshot. Called with the allocator lock held. */
        void save(Map<String, String> assignments);
    }

    private final int capacity;
    private final EnumMap<PluginWindowProfile,
            EnumMap<PluginLaunchMode, Map<String, Integer>>> slots =
            new EnumMap<PluginWindowProfile,
                    EnumMap<PluginLaunchMode, Map<String, Integer>>>(PluginWindowProfile.class);
    private SlotStore store;

    PluginSlotAllocator(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacity;
        for (PluginWindowProfile profile : PluginWindowProfile.values()) {
            EnumMap<PluginLaunchMode, Map<String, Integer>> profileSlots =
                    new EnumMap<PluginLaunchMode, Map<String, Integer>>(PluginLaunchMode.class);
            for (PluginLaunchMode mode : PluginLaunchMode.values()) {
                profileSlots.put(mode, new HashMap<String, Integer>());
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

    synchronized int allocate(
            String pluginId,
            String activityClass,
            PluginWindowProfile profile,
            PluginLaunchMode mode) {
        requireKey(pluginId, activityClass, profile, mode);
        Map<String, Integer> modeSlots = slots.get(profile).get(mode);
        String key = key(pluginId, activityClass);
        Integer existing = modeSlots.get(key);
        if (existing != null) return existing.intValue();
        if (modeSlots.size() >= capacity) {
            throw new IllegalStateException(
                    "No free " + profile + ' ' + mode
                            + " plugin Activity container; configured capacity is " + capacity);
        }
        int free = 0;
        while (modeSlots.containsValue(Integer.valueOf(free))) free++;
        modeSlots.put(key, Integer.valueOf(free));
        if (isPersisted(mode)) persist();
        return free;
    }

    /**
     * Records that the container in {@code slot} hosts this plugin Activity. Any other key that
     * was assigned the same slot is evicted and will receive a fresh slot on its next launch.
     */
    synchronized void claim(
            String pluginId,
            String activityClass,
            PluginWindowProfile profile,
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
            PluginWindowProfile profile,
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
    synchronized String owner(PluginWindowProfile profile, PluginLaunchMode mode, int slot) {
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

    static String encodeSlot(PluginWindowProfile profile, PluginLaunchMode mode, int slot) {
        return profile.name() + '/' + mode.name() + '/' + slot;
    }

    private void restorePersisted(String encodedSlot, String owner) {
        if (encodedSlot == null || owner == null) return;
        String[] parts = encodedSlot.split("/", -1);
        if (parts.length != 3) return;
        PluginWindowProfile profile;
        PluginLaunchMode mode;
        int slot;
        try {
            profile = PluginWindowProfile.valueOf(parts[0]);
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
        for (Map.Entry<PluginWindowProfile, EnumMap<PluginLaunchMode, Map<String, Integer>>>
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
            PluginWindowProfile profile,
            PluginLaunchMode mode) {
        if (pluginId == null || activityClass == null || profile == null || mode == null) {
            throw new NullPointerException("slot key, windowProfile and launchMode must not be null");
        }
    }

    private static String key(String pluginId, String activityClass) {
        return pluginId + '/' + activityClass;
    }
}
