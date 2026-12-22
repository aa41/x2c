package dev.x2c.plugin.runtime;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import dev.x2c.runtime.X2cEvent;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Persists singleTask/singleInstance slot ownership so a dormant task container restored after
 * process death is not reassigned to another plugin Activity.
 */
final class PluginSlotPreferences implements PluginSlotAllocator.SlotStore {
    private static final String FILE = "dev.x2c.plugin.runtime.activity_slots";
    private final Context context;

    PluginSlotPreferences(Context context) {
        Context application = context.getApplicationContext();
        this.context = application == null ? context : application;
    }

    /** Persistence only protects dormant tasks; losing it must not fail a page launch. */
    @Override public Map<String, String> load() {
        try {
            return read();
        } catch (RuntimeException unavailable) {
            // For example credential-encrypted storage before the first unlock.
            report("load", unavailable);
            return new HashMap<String, String>();
        }
    }

    @Override public void save(Map<String, String> assignments) {
        try {
            write(assignments);
        } catch (RuntimeException unavailable) {
            report("save", unavailable);
        }
    }

    private static void report(String step, RuntimeException error) {
        RuntimeReports.contained("x2c.plugin.container.slots",
                X2cEvent.ErrorCodes.INTERNAL_ERROR, null,
                new IllegalStateException("Cannot " + step + " Activity slot ownership", error),
                PluginSlotPreferences.class);
    }

    private Map<String, String> read() {
        SharedPreferences preferences = preferences();
        if (!hasAppTasks()) {
            // Without any task no container instance can be restored; stale ownership would only
            // shrink the pool (e.g. after the user swiped the app away, which skips onDestroy).
            preferences.edit().clear().apply();
            return new HashMap<String, String>();
        }
        Map<String, String> result = new HashMap<String, String>();
        for (Map.Entry<String, ?> entry : preferences.getAll().entrySet()) {
            if (entry.getValue() instanceof String) {
                result.put(entry.getKey(), (String) entry.getValue());
            }
        }
        return result;
    }

    private void write(Map<String, String> assignments) {
        SharedPreferences.Editor editor = preferences().edit().clear();
        for (Map.Entry<String, String> entry : assignments.entrySet()) {
            editor.putString(entry.getKey(), entry.getValue());
        }
        editor.apply();
    }

    private SharedPreferences preferences() {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    private boolean hasAppTasks() {
        ActivityManager manager =
                (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager == null) return true;
        try {
            List<ActivityManager.AppTask> tasks = manager.getAppTasks();
            return tasks == null || !tasks.isEmpty();
        } catch (RuntimeException unavailable) {
            // Keep ownership when the task list cannot be inspected; stale entries are safer
            // than reassigning a slot that may still back a dormant task.
            return true;
        }
    }
}
