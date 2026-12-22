package dev.x2c.runtime;

import android.util.Log;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What X2C does with a call it cannot honor.
 *
 * <ul>
 *   <li><b>Integration misuse</b> (used before init, null argument, wrong thread, conflicting
 *       registration) never throws in any build. Such a call can hide behind a branch that only
 *       some users reach, so it is reported as {@code x2c.api.misuse} / {@code API_MISUSE}, logged as
 *       an error, and answered with a safe result.</li>
 *   <li><b>A name that does not exist</b> (string, layout, View ID...) is a bug of the calling page.
 *       It is reported as {@code x2c.resource.missing} / {@code RESOURCE_MISSING} and then throws in
 *       every build, like Android resources. An invented empty value or stand-in View would hide the
 *       bug and let business code continue with wrong data.</li>
 * </ul>
 */
public final class X2cSafety {
    private static final String TAG = "X2cSafety";
    private static final int MAX_REMEMBERED = 256;
    /** A misuse inside a loop or a list item must not flood the log and the host's pipeline. */
    private static final Set<String> REPORTED =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private X2cSafety() {}

    /** Reports a misuse of {@code api} once per process and message. Never throws. */
    public static void misuse(String api, String problem) {
        misuse(api, new IllegalStateException(problem));
    }

    /** Reports a misuse of {@code api} once per process and message. Never throws. */
    public static void misuse(String api, Throwable problem) {
        if (!firstTime(api + '\n' + problem)) return;
        log("X2C API misuse in " + api + "; the call was ignored or degraded", problem);
        X2cMonitor.report(X2cEvent.builder("x2c.api.misuse")
                .failure(X2cEvent.ErrorCodes.API_MISUSE, problem)
                .attribute("api", api));
    }

    /** Reports a name that does not exist and returns {@code problem} for the caller to throw. */
    static RuntimeException missingResource(
            String moduleName, String type, String name, RuntimeException problem) {
        if (firstTime(moduleName + '\n' + type + '/' + name)) {
            log("Missing X2C resource @" + type + '/' + name, problem);
            X2cMonitor.report(X2cEvent.builder("x2c.resource.missing")
                    .failure(X2cEvent.ErrorCodes.RESOURCE_MISSING, problem)
                    .attribute("module", moduleName)
                    .attribute("type", type)
                    .attribute("name", name));
        }
        return problem;
    }

    private static boolean firstTime(String key) {
        return REPORTED.size() < MAX_REMEMBERED ? REPORTED.add(key) : !REPORTED.contains(key);
    }

    private static void log(String message, Throwable problem) {
        try {
            Log.e(TAG, message, problem);
        } catch (RuntimeException | LinkageError unavailable) {
            // Plain JVM without the Android framework.
        }
    }
}
