/*
 * compileOnly stub — android.view.InputEventReceiver is @hide. Both the API 19 one-argument
 * callback and the later two-argument (event, flags) callback are declared so the override
 * binds whichever signature the device's framework actually dispatches; the extra method is
 * harmless when the runtime class does not have it.
 */
package android.view;

import android.os.Looper;

public abstract class InputEventReceiver {
    public InputEventReceiver(InputChannel inputChannel, Looper looper) {
        throw new UnsupportedOperationException("stub");
    }

    public void onInputEvent(InputEvent event, int flags) {
        onInputEvent(event);
    }

    public void onInputEvent(InputEvent event) {
    }

    public void finishInputEvent(InputEvent event, boolean handled) {
    }

    public void dispose() {
    }
}
