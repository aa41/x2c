package dev.x2c.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Process-wide observability hub for X2C and for business-defined events.
 *
 * <p>X2C reports plugin delivery (config, download, install, load, cleanup), container restore,
 * unsupported Activity API guards and image failures here. Hosts register listeners that forward
 * events to their own crash/analytics pipeline, and may add common attributes such as channel or
 * experiment ID. Host and plugin code can report custom events through {@link #report}.</p>
 *
 * <p>Listeners run synchronously on the reporting thread (often a background download thread or the
 * main thread) and must return quickly. A listener exception is swallowed so observability can never
 * break the reported operation.</p>
 */
public final class X2cMonitor {
    /** Receives every event; implementations should hand work off to their own executor. */
    public interface Listener {
        void onEvent(X2cEvent event);
    }

    /** Supplies attributes added to every event, evaluated at dispatch time. */
    public interface AttributeProvider {
        Map<String, String> commonAttributes();
    }

    private static final CopyOnWriteArrayList<Listener> LISTENERS =
            new CopyOnWriteArrayList<Listener>();
    private static volatile AttributeProvider attributeProvider;
    /** Guards against a listener that reports from inside onEvent (infinite recursion). */
    private static final ThreadLocal<Boolean> DISPATCHING = new ThreadLocal<Boolean>();

    private static final int MAX_EARLY_FAILURES = 32;
    /** Failures reported before any listener was registered; also guards {@link #listenerSeen}. */
    private static final List<X2cEvent> EARLY_FAILURES = new ArrayList<X2cEvent>();
    private static volatile boolean listenerSeen;

    private X2cMonitor() {}

    /**
     * Registers a listener. The first one also receives the failures reported before it existed, so
     * an initialization problem is not lost to the order of calls in Application.onCreate.
     */
    public static void addListener(Listener listener) {
        if (listener == null) return;
        List<X2cEvent> missed;
        synchronized (EARLY_FAILURES) {
            LISTENERS.addIfAbsent(listener);
            if (listenerSeen) return;
            listenerSeen = true;
            missed = new ArrayList<X2cEvent>(EARLY_FAILURES);
            EARLY_FAILURES.clear();
        }
        for (X2cEvent event : missed) report(event);
    }

    public static void removeListener(Listener listener) {
        LISTENERS.remove(listener);
    }

    /** Sets or clears ({@code null}) the provider of attributes merged into every event. */
    public static void setAttributeProvider(AttributeProvider provider) {
        attributeProvider = provider;
    }

    /**
     * Reports an X2C or business event to every listener. Never throws for listener or attribute
     * provider failures, including linkage errors from listeners compiled against another API.
     * An event reported from inside a listener on the same thread is dropped to avoid recursion.
     */
    public static void report(X2cEvent event) {
        if (event == null) return;
        if (!listenerSeen && event.status == X2cEvent.Status.FAILURE) {
            synchronized (EARLY_FAILURES) {
                if (!listenerSeen) {
                    if (EARLY_FAILURES.size() < MAX_EARLY_FAILURES) EARLY_FAILURES.add(event);
                    return;
                }
            }
        }
        if (LISTENERS.isEmpty() || DISPATCHING.get() != null) return;
        DISPATCHING.set(Boolean.TRUE);
        try {
            X2cEvent dispatched = event;
            AttributeProvider provider = attributeProvider;
            if (provider != null) {
                try {
                    dispatched = event.withCommonAttributes(provider.commonAttributes());
                } catch (Throwable ignored) {
                    rethrowIfFatal(ignored);
                    // A broken attribute provider must not drop the event itself.
                }
            }
            for (Listener listener : LISTENERS) {
                try {
                    listener.onEvent(dispatched);
                } catch (Throwable ignored) {
                    rethrowIfFatal(ignored);
                    // Observability is best effort and must never break the reported operation.
                }
            }
        } finally {
            DISPATCHING.remove();
        }
    }

    /** Only VM resource exhaustion is allowed to escape; everything else is contained. */
    private static void rethrowIfFatal(Throwable error) {
        if (error instanceof VirtualMachineError && !(error instanceof StackOverflowError)) {
            throw (VirtualMachineError) error;
        }
    }

    /** Convenience for {@code report(event.build())}. */
    public static void report(X2cEvent.Builder event) {
        if (event != null) report(event.build());
    }
}
