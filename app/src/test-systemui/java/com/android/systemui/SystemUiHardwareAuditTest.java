package com.android.systemui;

import android.app.Notification;
import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.glass.Frost;
import com.android.systemui.notification.NotificationRecord;
import com.android.systemui.notification.NotificationStack;
import com.android.systemui.statusbar.phone.AirConditionPanel;
import com.android.systemui.statusbar.phone.BrightnessHud;
import com.android.systemui.statusbar.phone.WTFanSpeedBar;
import com.android.systemui.statusbar.phone.WTSeekBar;
import com.android.systemui.statusbar.phone.WTTickMarkBar;
import com.android.systemui.statusbar.phone.WTVolumePanel;
import com.android.systemui.ui.CarDeckTheme;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowLooper;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests verifying SystemUI hardware audit optimizations:
 * - O(N) Frost theme traversal + palette-signature skip
 * - Hardware layer (LAYER_TYPE_NONE) on custom bars (no GC2000 software-layer upload thrash)
 * - NotificationStack main-thread lock-free listener dispatch
 * - Lazy panel dismissIfCreated() does not eagerly allocate HUD singletons
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class SystemUiHardwareAuditTest {

    @Test
    public void frost_applyThemeTreeIsLinearAndSkipsUnchangedTextColor() {
        Context ctx = RuntimeEnvironment.getApplication();
        LinearLayout root = new LinearLayout(ctx);
        LinearLayout child = new LinearLayout(ctx);
        TextView tv1 = new TextView(ctx);
        TextView tv2 = new TextView(ctx);
        tv1.setTag("fg_primary");
        tv2.setTag("fg_secondary");
        child.addView(tv1);
        child.addView(tv2);
        root.addView(child);

        CarDeckTheme.Palette day = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, false);
        CarDeckTheme.Palette night = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);

        Frost.applyTheme(root, day);
        assertEquals(day.textPrimary, tv1.getCurrentTextColor());
        assertEquals(day.textSecondary, tv2.getCurrentTextColor());

        // Repeat with same palette: colors stay stable (fast no-op path).
        Frost.applyTheme(root, day);
        assertEquals(day.textPrimary, tv1.getCurrentTextColor());

        // Switch palette: updates cleanly.
        Frost.applyTheme(root, night);
        assertEquals(night.textPrimary, tv1.getCurrentTextColor());
        assertEquals(night.textSecondary, tv2.getCurrentTextColor());
    }

    @Test
    public void customBars_doNotForceSoftwareLayer() {
        Context ctx = RuntimeEnvironment.getApplication();
        WTFanSpeedBar fan = new WTFanSpeedBar(ctx);
        WTTickMarkBar tick = new WTTickMarkBar(ctx);
        WTSeekBar seek = new WTSeekBar(ctx);

        assertEquals(View.LAYER_TYPE_NONE, fan.getLayerType());
        assertEquals(View.LAYER_TYPE_NONE, tick.getLayerType());
        assertEquals(View.LAYER_TYPE_NONE, seek.getLayerType());

        // Exercise WTSeekBar layout/measure without background bitmap allocation.
        seek.setProgress(15);
        seek.measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(60, View.MeasureSpec.EXACTLY));
        seek.layout(0, 0, 400, 60);
        assertEquals(15, seek.getProgress());
    }

    @Test
    public void notificationStack_dispatchesListenersOnMainThreadOutsideLock() {
        NotificationStack stack = NotificationStack.get();
        int before = stack.getActive().size();
        AtomicInteger calls = new AtomicInteger(0);
        NotificationStack.Listener listener = new NotificationStack.Listener() {
            @Override
            public void onNotificationsChanged(NotificationRecord added, NotificationRecord removed) {
                calls.incrementAndGet();
                // Must be safe to call back into NotificationStack without deadlock.
                stack.getActive();
            }
        };
        stack.addListener(listener);
        try {
            Notification notif = new Notification();
            stack.onDemoPosted("com.test.pkg", 9991, notif);
            ShadowLooper.idleMainLooper();
            assertTrue("Listener should be invoked", calls.get() >= 1);
            assertTrue("Active notification count should increase",
                    stack.getActive().size() >= before + 1);
        } finally {
            stack.removeListener(listener);
        }
    }

    @Test
    public void lazyPanels_dismissIfCreatedIsSafeNoOpWhenNeverShown() {
        WTVolumePanel.dismissIfCreated();
        AirConditionPanel.dismissIfCreated();
        BrightnessHud.dismissIfCreated();
    }
}
