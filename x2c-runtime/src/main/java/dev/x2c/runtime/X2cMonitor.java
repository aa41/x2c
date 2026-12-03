package dev.x2c.runtime;

import java.util.Map;
import java.util.Objects;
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

    private X2cMonitor() {}

    public static void addListener(Listener listener) {
        LISTENERS.addIfAbsent(Objects.requireNonNull(listener, "listener"));
    }

    public static void removeListener(Listener listener) {
        LISTENERS.remove(listener);
    }

    /** Sets or clears ({@code null}) the provider of attributes merged into every event. */
    public static void setAttributeProvider(AttributeProvider provider) {
        attributeProvider = provider;
    }

    /** Reports an X2C or business event to every listener. Never throws for listener failures. */
    public static void report(X2cEvent event) {
        Objects.requireNonNull(event, "event");
        if (LISTENERS.isEmpty()) return;
        X2cEvent dispatched = event;
        AttributeProvider provider = attributeProvider;
        if (provider != null) {
            try {
                dispatched = event.withCommonAttributes(provider.commonAttributes());
            } catch (RuntimeException ignored) {
                // A broken attribute provider must not drop the event itself.
            }
        }
        for (Listener listener : LISTENERS) {
            try {
                listener.onEvent(dispatched);
            } catch (RuntimeException ignored) {
                // Observability is best effort and must never break the reported operation.
            }
        }
    }

    /** Convenience for {@code report(event.build())}. */
    public static void report(X2cEvent.Builder event) {
        report(event.build());
    }
}
