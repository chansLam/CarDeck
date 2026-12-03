/*
 * compileOnly stub — the real android.view.InputChannel is @hide in the framework and is
 * absent from the public SDK, so the app compiles against this declaration and binds to the
 * real class at runtime (the jar is never packaged into the APK).
 */
package android.view;

public class InputChannel {
    public void dispose() {
        throw new UnsupportedOperationException("stub");
    }
}
