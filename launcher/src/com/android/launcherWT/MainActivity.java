package com.android.launcherWT;

/**
 * Factory launcher entry point kept for the -PoemHome build.
 *
 * <p>The stock SystemUI and the car services start {@code com.android.launcherWT/.MainActivity}
 * explicitly, so a replacement package has to keep that exact component name. Behaviour is the
 * normal CarDeck desktop: this class only forwards to it.</p>
 */
public class MainActivity extends com.android.systemui.launcher.HomeActivity {
}
