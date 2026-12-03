package android.view;

import java.util.ArrayList;
import java.util.List;

/** Test double: only the attach-listener list used as a per-view strong owner. */
public class View {
    public interface OnAttachStateChangeListener {
        void onViewAttachedToWindow(View view);

        void onViewDetachedFromWindow(View view);
    }

    private final List<OnAttachStateChangeListener> attachListeners =
            new ArrayList<OnAttachStateChangeListener>();

    public void addOnAttachStateChangeListener(OnAttachStateChangeListener listener) {
        attachListeners.add(listener);
    }

    public int attachListenerCount() {
        return attachListeners.size();
    }
}
