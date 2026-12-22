package dev.x2c.runtime;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public final class X2cMonitorTest {
    @Test public void listenerErrorsNeverEscapeAndOtherListenersStillRun() {
        final List<X2cEvent> received = new ArrayList<X2cEvent>();
        X2cMonitor.Listener linkageFailure = new X2cMonitor.Listener() {
            @Override public void onEvent(X2cEvent event) {
                throw new NoClassDefFoundError("listener compiled against another API");
            }
        };
        X2cMonitor.Listener recording = new X2cMonitor.Listener() {
            @Override public void onEvent(X2cEvent event) {
                received.add(event);
            }
        };
        X2cMonitor.addListener(linkageFailure);
        X2cMonitor.addListener(recording);
        X2cMonitor.setAttributeProvider(new X2cMonitor.AttributeProvider() {
            @Override public java.util.Map<String, String> commonAttributes() {
                throw new AbstractMethodError("provider compiled against another API");
            }
        });
        try {
            X2cMonitor.report(X2cEvent.builder("test.linkage").success());
        } finally {
            X2cMonitor.setAttributeProvider(null);
            X2cMonitor.removeListener(linkageFailure);
            X2cMonitor.removeListener(recording);
        }
        check(received.size() == 1, "healthy listener must still receive the event");
    }

    @Test public void reportingFromInsideAListenerDoesNotRecurse() {
        final int[] calls = {0};
        X2cMonitor.Listener forwarding = new X2cMonitor.Listener() {
            @Override public void onEvent(X2cEvent event) {
                calls[0]++;
                X2cMonitor.report(X2cEvent.builder("test.nested").success());
            }
        };
        X2cMonitor.addListener(forwarding);
        try {
            X2cMonitor.report(X2cEvent.builder("test.outer").success());
        } finally {
            X2cMonitor.removeListener(forwarding);
        }
        check(calls[0] == 1, "nested report must be dropped, got " + calls[0] + " calls");
        // The guard is per dispatch: a later top-level report is delivered again.
        X2cMonitor.addListener(forwarding);
        try {
            X2cMonitor.report(X2cEvent.builder("test.again").success());
        } finally {
            X2cMonitor.removeListener(forwarding);
        }
        check(calls[0] == 2, "guard must reset after dispatch");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
