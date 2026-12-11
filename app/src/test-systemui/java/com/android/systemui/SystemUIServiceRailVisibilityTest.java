package com.android.systemui;

import android.content.Context;
import android.content.res.Configuration;
import android.provider.Settings;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

import com.android.systemui.bridge.WindowTypes;
import com.android.systemui.statusbar.phone.DropDownMenuView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the windowless rail architecture:
 * <ul>
 *   <li>{@link SystemUIService} NEVER adds a {@code TYPE_NAVIGATION_BAR} window (nor any rail
 *       window) across cold boot, {@code onStartCommand}, HOME foreground transitions,
 *       {@code cardeck_nav_rail} toggles, or configuration changes, ensuring {@code PhoneWindowManager}
 *       reserves zero navigation inset;</li>
 *   <li>Desktop rail visibility policy matrix matches {@code homeForeground && navRailEnabled};</li>
 *   <li>First non-HOME reconciliation logs {@code RAIL.nonhome} once;</li>
 *   <li>{@link DropDownMenuView#resolveLeftOffsetPx(boolean, boolean)} returns 144 only on HOME
 *       with {@code cardeck_nav_rail != 0} and 0 in all other states.</li>
 * </ul>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class SystemUIServiceRailVisibilityTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        Settings.System.putInt(context.getContentResolver(), "cardeck_nav_rail", 1);
        Settings.System.putInt(context.getContentResolver(), "cardeck_home_foreground", 0);
        Settings.System.putInt(context.getContentResolver(), "cardeck_gesture_nav", 1);
    }

    @Test
    public void policyMatrixMatchesHomeAndRailToggle() {
        // HOME + rail enabled -> desktop rail shown (144 px)
        assertTrue(SystemUIService.shouldShowNavRail(true, true));
        assertEquals(SystemUIService.OEM_NAV_RAIL_WIDTH_PX,
                SystemUIService.resolveRailWidthForState(true, true));
        assertEquals(144, SystemUIService.OEM_NAV_RAIL_WIDTH_PX);

        // Non-HOME + rail enabled -> no rail (0 px)
        assertFalse(SystemUIService.shouldShowNavRail(false, true));
        assertEquals(0, SystemUIService.resolveRailWidthForState(false, true));

        // HOME + rail disabled -> no rail (0 px)
        assertFalse(SystemUIService.shouldShowNavRail(true, false));
        assertEquals(0, SystemUIService.resolveRailWidthForState(true, false));

        // Non-HOME + rail disabled -> no rail (0 px)
        assertFalse(SystemUIService.shouldShowNavRail(false, false));
        assertEquals(0, SystemUIService.resolveRailWidthForState(false, false));
    }

    @Test
    public void neverCreatesNavigationBarWindowAcrossAllStateTransitions() {
        ServiceController<SystemUIService> controller =
                Robolectric.buildService(SystemUIService.class).create();
        SystemUIService service = controller.get();
        RecordingWindowManager wm = new RecordingWindowManager(
                (WindowManager) context.getSystemService(Context.WINDOW_SERVICE));
        service.setWindowManagerForTest(wm);

        // 1) Initial non-HOME reconciliation: zero windows added, first non-HOME diag emitted.
        service.reconcileNavRailForTest();
        assertFalse(service.hasNavigationBarWindowForTest());
        assertTrue("first non-HOME reconciliation must emit RAIL.nonhome",
                service.isNonHomeDiagLoggedForTest());
        assertEquals(0, wm.addedViews.size());

        // 2) Enter HOME with cardeck_nav_rail=1: SystemUI still adds NO navigation bar window.
        Settings.System.putInt(context.getContentResolver(), "cardeck_home_foreground", 1);
        service.reconcileNavRailForTest();
        assertFalse(service.hasNavigationBarWindowForTest());
        assertNoNavigationBarWindowAdded(wm);

        // 3) Leave HOME -> return HOME -> toggle cardeck_nav_rail 0 -> 1: still never adds a nav window.
        Settings.System.putInt(context.getContentResolver(), "cardeck_home_foreground", 0);
        service.reconcileNavRailForTest();
        Settings.System.putInt(context.getContentResolver(), "cardeck_home_foreground", 1);
        service.reconcileNavRailForTest();
        Settings.System.putInt(context.getContentResolver(), "cardeck_nav_rail", 0);
        service.reconcileNavRailForTest();
        Settings.System.putInt(context.getContentResolver(), "cardeck_nav_rail", 1);
        service.reconcileNavRailForTest();

        assertEquals("reconcileRailState must not add any window directly", 0, wm.addedViews.size());
        assertEquals("reconcileRailState must not remove any window directly", 0, wm.removedViews.size());
        assertNoNavigationBarWindowAdded(wm);

        // 4) Configuration change (day/night) must not recreate a TYPE_NAVIGATION_BAR window.
        service.onConfigurationChanged(new Configuration(context.getResources().getConfiguration()));
        assertNoNavigationBarWindowAdded(wm);

        ShadowLooper.idleMainLooper();
        controller.destroy();
    }

    @Test
    public void onStartCommandAndObserverNeverAddNavigationBarWindow() {
        ServiceController<SystemUIService> controller =
                Robolectric.buildService(SystemUIService.class).create();
        SystemUIService service = controller.get();
        RecordingWindowManager wm = new RecordingWindowManager(
                (WindowManager) context.getSystemService(Context.WINDOW_SERVICE));
        service.setWindowManagerForTest(wm);

        // Cold boot with HOME foreground: onStartCommand must NOT add TYPE_NAVIGATION_BAR.
        Settings.System.putInt(context.getContentResolver(), "cardeck_home_foreground", 1);
        controller.startCommand(0, 1);
        assertFalse(service.hasNavigationBarWindowForTest());
        assertFalse("non-HOME diag should not fire while HOME is foreground",
                service.isNonHomeDiagLoggedForTest());
        assertNoNavigationBarWindowAdded(wm);

        // Switching away from HOME via Settings.System observer logs non-HOME once and adds no nav bar.
        Settings.System.putInt(context.getContentResolver(), "cardeck_home_foreground", 0);
        ShadowLooper.idleMainLooper();
        assertTrue("leaving HOME must trigger RAIL.nonhome diag",
                service.isNonHomeDiagLoggedForTest());
        assertNoNavigationBarWindowAdded(wm);

        // Returning to HOME and toggling cardeck_nav_rail via observer still never creates TYPE_NAVIGATION_BAR.
        Settings.System.putInt(context.getContentResolver(), "cardeck_home_foreground", 1);
        ShadowLooper.idleMainLooper();
        Settings.System.putInt(context.getContentResolver(), "cardeck_nav_rail", 0);
        ShadowLooper.idleMainLooper();
        Settings.System.putInt(context.getContentResolver(), "cardeck_nav_rail", 1);
        ShadowLooper.idleMainLooper();
        assertNoNavigationBarWindowAdded(wm);

        controller.destroy();
    }

    @Test
    public void dropDownMenuLeftOffsetDependsOnlyOnHomeAndRailSetting() {
        assertEquals(144, DropDownMenuView.resolveLeftOffsetPx(true, true));
        assertEquals(0, DropDownMenuView.resolveLeftOffsetPx(false, true));
        assertEquals(0, DropDownMenuView.resolveLeftOffsetPx(true, false));
        assertEquals(0, DropDownMenuView.resolveLeftOffsetPx(false, false));
    }

    @Test
    public void gestureNavigationLeftEdgeBackWorksWithoutRightEdgeAndWithoutNavBar() {
        ServiceController<SystemUIService> controller =
                Robolectric.buildService(SystemUIService.class).create();
        SystemUIService service = controller.get();
        RecordingWindowManager wm = new RecordingWindowManager(
                (WindowManager) context.getSystemService(Context.WINDOW_SERVICE));
        service.setWindowManagerForTest(wm);

        Settings.System.putInt(context.getContentResolver(), "cardeck_gesture_nav", 1);
        Settings.System.putInt(context.getContentResolver(), "cardeck_home_foreground", 0);
        controller.startCommand(0, 1);
        assertNull("Gesture strips belong to the launcher, not SystemUI",
                service.getGestureNavigationForTest());
        assertNoNavigationBarWindowAdded(wm);

        // Verify synthetic inward swipe on left strip invokes onGestureBack() via raw coordinates.
        final int[] backHits = new int[] { 0 };
        com.android.systemui.gesture.GestureNavigation directNav =
                new com.android.systemui.gesture.GestureNavigation(context, wm,
                        new com.android.systemui.gesture.GestureNavigation.Callback() {
                            @Override public void onGestureHome() {}
                            @Override public void onGestureBack() { backHits[0]++; }
                            @Override public void onGestureRecents() {}
                            @Override public void onGesturePanel() {}
                        });
        directNav.attach();
        directNav.setLeftEdgeEnabled(true);
        assertTrue("GestureNavigation must attach from the launcher module", directNav.isAttached());
        assertTrue("Left-edge back strip must be attached", directNav.isLeftStripAttached());
        assertFalse("Right-edge back strip must NOT exist to avoid false triggers",
                directNav.hasRightStrip());
        assertTrue("Left-edge grab width must be tuned in 24..40px for 1920px screen",
                directNav.getLeftEdgeWidthPx() >= 24 && directNav.getLeftEdgeWidthPx() <= 40);

        boolean sawLeft = false;
        for (WindowManager.LayoutParams lp : wm.addedParams) {
            String title = lp.getTitle() == null ? "" : lp.getTitle().toString();
            assertFalse("Legacy right-edge back strip must never be added",
                    "CarDeck.GestureBack".equals(title));
            if ("CarDeck.GestureBackLeft".equals(title)) {
                sawLeft = true;
                assertEquals(directNav.getLeftEdgeWidthPx(), lp.width);
                assertTrue("Strip must use TYPE_SYSTEM_ERROR or TYPE_SYSTEM_ALERT (not nav bar panel)",
                        lp.type == WindowTypes.TYPE_SYSTEM_ERROR
                                || lp.type == WindowTypes.TYPE_SYSTEM_ALERT);
            }
        }
        assertTrue("CarDeck.GestureBackLeft window must be added", sawLeft);

        View leftStrip = directNav.getLeftStripViewForTest();
        assertTrue(leftStrip != null);

        long t = 1000L;
        android.view.MotionEvent down = android.view.MotionEvent.obtain(
                t, t, android.view.MotionEvent.ACTION_DOWN, 8f, 300f, 0);
        android.view.MotionEvent move = android.view.MotionEvent.obtain(
                t, t + 40L, android.view.MotionEvent.ACTION_MOVE, 96f, 305f, 0);
        android.view.MotionEvent up = android.view.MotionEvent.obtain(
                t, t + 60L, android.view.MotionEvent.ACTION_UP, 110f, 306f, 0);
        leftStrip.onTouchEvent(down);
        leftStrip.onTouchEvent(move);
        leftStrip.onTouchEvent(up);
        down.recycle();
        move.recycle();
        up.recycle();
        assertEquals("Inward left-edge swipe must trigger onGestureBack once", 1, backHits[0]);

        directNav.detach();
        controller.destroy();
    }

    private static void assertNoNavigationBarWindowAdded(RecordingWindowManager wm) {
        for (WindowManager.LayoutParams lp : wm.addedParams) {
            assertFalse("TYPE_NAVIGATION_BAR window must never be added",
                    lp.type == WindowTypes.TYPE_NAVIGATION_BAR);
            assertFalse("NavigationBar titled window must never be added",
                    "NavigationBar".equals(lp.getTitle()));
        }
    }

    private static final class RecordingWindowManager implements WindowManager {
        private final WindowManager delegate;
        final List<View> addedViews = new ArrayList<View>();
        final List<LayoutParams> addedParams = new ArrayList<LayoutParams>();
        final List<View> removedViews = new ArrayList<View>();
        int updateLayoutCalls;

        RecordingWindowManager(WindowManager delegate) {
            this.delegate = delegate;
        }

        @Override
        public Display getDefaultDisplay() {
            return delegate.getDefaultDisplay();
        }

        @Override
        public void addView(View view, ViewGroup.LayoutParams params) {
            addedViews.add(view);
            addedParams.add((LayoutParams) params);
        }

        @Override
        public void updateViewLayout(View view, ViewGroup.LayoutParams params) {
            updateLayoutCalls++;
        }

        @Override
        public void removeView(View view) {
            removedViews.add(view);
        }

        @Override
        public void removeViewImmediate(View view) {
            removedViews.add(view);
        }
    }
}
