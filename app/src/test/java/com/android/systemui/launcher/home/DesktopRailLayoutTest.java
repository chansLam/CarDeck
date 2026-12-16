package com.android.systemui.launcher.home;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.res.Resources;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.provider.Settings;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.CarDeckActions;
import com.android.systemui.R;
import com.android.systemui.car.CarApp;
import com.android.systemui.perf.IdleFrameQueue;
import com.android.systemui.statusbar.phone.RailController;
import com.android.systemui.ui.DesktopRailView;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.HomeMetrics;
import com.android.systemui.ui.IconTrimmer;
import com.android.systemui.ui.PageIndicatorView;
import com.android.systemui.ui.PagerView;
import com.android.systemui.ui.WallpaperView;

import org.junit.Before;
import org.junit.Test;
import org.robolectric.util.ReflectionHelpers;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Verifies desktop-embedded left rail geometry, visibility, and dynamic content reflow:
 * <ul>
 *   <li>{@code cardeck_nav_rail=1}: {@link DesktopRailView} is {@code VISIBLE} at {@code 0..144}
 *       with a 116 px capsule and 84 px slots, active slot highlighted, while desktop pager +
 *       indicator occupy {@code 144..1920} ({@code 1776 px}) with zero card clipping;</li>
 *   <li>{@code cardeck_nav_rail=0}: {@link DesktopRailView} is {@code GONE}, desktop pager + indicator
 *       expand to {@code 0..1920} ({@code 1920 px}) and {@link WidgetsPage} uses the exact factory
 *       {@code 80..1840} card geometry;</li>
 *   <li>Runtime toggle {@code 1 -> 0 -> 1} via Settings observer and broadcast updates visibility
 *       and re-layouts content immediately.</li>
 * </ul>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class DesktopRailLayoutTest {

    private Context rawContext;
    private Context context;

    @Before
    public void setUp() {
        rawContext = RuntimeEnvironment.getApplication();
        context = new ResourceFallbackContext(rawContext);
        Settings.System.putInt(rawContext.getContentResolver(), "cardeck_nav_rail", 1);
        Settings.System.putString(rawContext.getContentResolver(), "cardeck_rail_apps",
                "com.autonavi.amapauto|com.wt.music");
        Settings.System.putString(rawContext.getContentResolver(), "cardeck_rail_active_pkg",
                "com.autonavi.amapauto");
    }

    @Test
    public void acTemperatureCentersDigitsAndFitsCompactCard() {
        WidgetsPage page = new WidgetsPage(context, true);
        TextView temp = ReflectionHelpers.getField(page, "mAcTemp");
        for (int width : new int[]{1920, 1440, 1920}) {
            for (String value : new String[]{"22.5°", "LOW", "HIGH", "--"}) {
                temp.setText(value);
                page.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY));
                page.layout(0, 0, width, 720);
                float degree = value.endsWith("°") ? temp.getPaint().measureText("°") : 0f;
                assertEquals(degree, temp.getPaddingLeft(), 1f);
                assertTrue(temp.getPaint().measureText(value) + temp.getPaddingLeft()
                        <= temp.getWidth());
                assertEquals(((View) temp.getParent()).getWidth(), temp.getLeft() + temp.getRight());
            }
        }
    }

    @Test
    public void railPolicyAndWidgetsPageHorizontalLayoutNeverClip() {
        assertEquals(144, DesktopView.resolveContentLeftPx(true));
        assertEquals(1776, DesktopView.resolveContentWidthPx(1920, true));
        assertEquals(0, DesktopView.resolveContentLeftPx(false));
        assertEquals(1920, DesktopView.resolveContentWidthPx(1920, false));

        // 1920 px full-width desktop (cardeck_nav_rail=0): exact factory coordinates 80..1840.
        int[] fullX = new int[6];
        int[] fullW = new int[6];
        WidgetsPage.computeHorizontalLayout(1920, fullX, fullW);
        assertEquals(80, fullX[0]);
        assertEquals(575, fullW[0]);
        assertEquals(675, fullX[1]);
        assertEquals(404, fullW[1]);
        assertEquals(80, fullX[3]);
        assertEquals(421, fullX[4]);
        assertEquals(762, fullX[5]);
        assertEquals(fullW[3], fullW[4]);
        assertEquals(fullW[4], fullW[5]);
        assertEquals(1106, fullX[2]);
        assertEquals(734, fullW[2]);
        assertEquals(1840, fullX[2] + fullW[2]);
        assertTrue(fullX[2] + fullW[2] <= 1920);

        // 1776 px desktop beside 144 px embedded rail (cardeck_nav_rail=1): fits cleanly with margin.
        int[] compactX = new int[6];
        int[] compactW = new int[6];
        WidgetsPage.computeHorizontalLayout(1776, compactX, compactW);
        for (int i = 0; i < 6; i++) {
            assertTrue("card " + i + " left must be inside page", compactX[i] >= 0);
            assertTrue("card " + i + " width must be positive", compactW[i] > 0);
            assertTrue("card " + i + " right must not exceed 1776",
                    compactX[i] + compactW[i] <= 1776);
        }
        // Nav card on the right stays clear of the left columns and inside 1776.
        assertTrue("nav card must sit to the right of weather/phone column",
                compactX[2] > compactX[1] + compactW[1]);

        int[] shortY = new int[6];
        int[] shortH = new int[6];
        WidgetsPage.computeVerticalLayout(660, shortY, shortH);
        for (int card = 3; card < 6; card++) {
            assertEquals("all lower cards shrink together", 210, shortH[card]);
            assertEquals(632, shortY[card] + shortH[card]);
        }
    }

    @Test
    public void desktopRailViewPreservesCapsuleSlotDimensionsAndActiveHighlight() {
        DesktopRailView rail = new DesktopRailView(context);
        LinearLayout plate = rail.getPlateView();
        assertNotNull(plate);
        assertEquals(R.id.cardeck_rail_plate, plate.getId());

        FrameLayout.LayoutParams plateLp = (FrameLayout.LayoutParams) plate.getLayoutParams();
        assertEquals(116, plateLp.width);
        assertEquals(10, plateLp.topMargin);
        assertEquals(10, plateLp.bottomMargin);

        RailController controller = rail.getController();
        assertEquals(2, controller.getPinnedPackages().size());
        assertEquals("com.autonavi.amapauto", controller.getActivePackage());

        // 2 pinned apps + 1 '+' add slot = 3 clickable slots of 84x84 px.
        View amapSlot = null;
        View musicSlot = null;
        int slotCount = 0;
        for (int i = 0; i < plate.getChildCount(); i++) {
            View child = plate.getChildAt(i);
            if (child.isClickable()) {
                slotCount++;
                assertEquals(84, child.getLayoutParams().width);
                assertEquals(84, child.getLayoutParams().height);
                if ("com.autonavi.amapauto".equals(child.getTag())) {
                    amapSlot = child;
                } else if ("com.wt.music".equals(child.getTag())) {
                    musicSlot = child;
                }
            }
        }
        assertEquals(3, slotCount);
        assertNotNull(amapSlot);
        assertNotNull(musicSlot);
        assertEquals(R.drawable.cardeck_rail_slot_active,
                ((ColorDrawable) amapSlot.getBackground()).getColor());
        assertEquals(R.drawable.cardeck_rail_slot,
                ((ColorDrawable) musicSlot.getBackground()).getColor());

        // Changing cardeck_rail_active_pkg updates the highlight live via refresh().
        Settings.System.putString(rawContext.getContentResolver(), "cardeck_rail_active_pkg",
                "com.wt.music");
        rail.refresh();
        assertEquals("com.wt.music", controller.getActivePackage());
        assertEquals(R.drawable.cardeck_rail_slot,
                ((ColorDrawable) amapSlot.getBackground()).getColor());
        assertEquals(R.drawable.cardeck_rail_slot_active,
                ((ColorDrawable) musicSlot.getBackground()).getColor());
        assertNotEquals(
                ((ColorDrawable) amapSlot.getBackground()).getColor(),
                ((ColorDrawable) musicSlot.getBackground()).getColor());
    }

    @Test
    public void railActiveHighlightClearsWhenReturningHomeOrNonPinnedAppForeground() {
        DesktopRailView rail = new DesktopRailView(context);
        RailController controller = rail.getController();
        assertEquals("com.autonavi.amapauto", controller.getActivePackage());

        // Returning to Home (cardeck_home_foreground=1) must clear active highlight and persisted key.
        Settings.System.putInt(rawContext.getContentResolver(), "cardeck_home_foreground", 1);
        rail.refresh();
        assertNull("active highlight must clear when Home is foreground",
                controller.getActivePackage());
        assertEquals("", Settings.System.getString(
                rawContext.getContentResolver(), "cardeck_rail_active_pkg"));

        // Non-pinned foreground task must also leave active highlight cleared.
        Settings.System.putInt(rawContext.getContentResolver(), "cardeck_home_foreground", 0);
        android.app.ActivityManager am = (android.app.ActivityManager)
                rawContext.getSystemService(Context.ACTIVITY_SERVICE);
        android.app.ActivityManager.RunningTaskInfo nonPinned =
                new android.app.ActivityManager.RunningTaskInfo();
        nonPinned.topActivity = new android.content.ComponentName(
                "com.thirdparty.unpinned", "com.thirdparty.unpinned.Main");
        org.robolectric.Shadows.shadowOf(am).setTasks(java.util.Collections.singletonList(nonPinned));
        rail.refresh();
        assertNull("non-pinned foreground app must not highlight any rail slot",
                controller.getActivePackage());

        // Pinned foreground task activates its slot.
        android.app.ActivityManager.RunningTaskInfo pinned =
                new android.app.ActivityManager.RunningTaskInfo();
        pinned.topActivity = new android.content.ComponentName(
                "com.wt.music", "com.wt.music.Main");
        org.robolectric.Shadows.shadowOf(am).setTasks(java.util.Collections.singletonList(pinned));
        rail.refresh();
        assertEquals("com.wt.music", controller.getActivePackage());
    }

    @Test
    public void wallpaperCompositeCacheAndIconTrimmerLruCacheAvoidRedrawOverhead() {
        WallpaperView wp = new WallpaperView(context);
        wp.setSyncDecodeForTest(true);
        measureAndLayout(wp, 1920, 720);
        android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(
                1920, 720, android.graphics.Bitmap.Config.RGB_565);
        wp.draw(new android.graphics.Canvas(out));
        assertTrue("WallpaperView must cache single-pass composite bitmap after draw",
                wp.hasCachedCompositeForTest());
        assertTrue("Wallpaper rebuild time should be recorded",
                wp.getLastWallpaperRebuildMsForTest() >= 0L);
        out.recycle();
        wp.release();

        android.graphics.Bitmap srcBmp = android.graphics.Bitmap.createBitmap(
                64, 64, android.graphics.Bitmap.Config.ARGB_8888);
        srcBmp.eraseColor(0xFF1A73E8);
        Drawable sample = new android.graphics.drawable.BitmapDrawable(context.getResources(), srcBmp);
        Drawable first = IconTrimmer.normalizeCached(context, "test.cached.pkg", sample, 96);
        Drawable second = IconTrimmer.normalizeCached(context, "test.cached.pkg", sample, 96);
        assertNotNull(first);
        assertNotNull(second);
        assertTrue("IconTrimmer cache must reuse the same underlying Bitmap instance",
                ((android.graphics.drawable.BitmapDrawable) first).getBitmap()
                        == ((android.graphics.drawable.BitmapDrawable) second).getBitmap());
        assertTrue("IconTrimmer LruCache size must be > 0", IconTrimmer.getAppCacheSizeForTest() > 0);
        IconTrimmer.evict("test.cached.pkg");
        srcBmp.recycle();
    }

    @Test
    public void desktopViewTogglesRailAndReflowsContentArea() {
        DesktopView desktop = new DesktopView(context);
        measureAndLayout(desktop, 1920, 720);

        DesktopRailView rail = desktop.getRailViewForTest();
        PagerView pager = desktop.getPagerViewForTest();
        PageIndicatorView indicator = desktop.getIndicatorViewForTest();
        WidgetsPage widgets = desktop.getWidgetsPageForTest();

        // Enabled (cardeck_nav_rail=1): rail occupies 0..144, pager occupies 144..1920 (width 1776).
        assertEquals(View.VISIBLE, rail.getVisibility());
        assertEquals(0, rail.getLeft());
        assertEquals(144, rail.getRight());
        assertEquals(144, ((FrameLayout.LayoutParams) pager.getLayoutParams()).leftMargin);
        assertEquals(144, ((FrameLayout.LayoutParams) indicator.getLayoutParams()).leftMargin);
        assertEquals(144, pager.getLeft());
        assertEquals(1920, pager.getRight());
        assertEquals(1776, pager.getPageWidth());
        assertEquals(1776, widgets.getWidth());

        // Start watchers (as HomeActivity.onResume does) and toggle cardeck_nav_rail=0 via Settings.
        desktop.onResume();
        Settings.System.putInt(rawContext.getContentResolver(), "cardeck_nav_rail", 0);
        ShadowLooper.idleMainLooper();
        measureAndLayout(desktop, 1920, 720);

        assertEquals(View.GONE, rail.getVisibility());
        assertEquals(0, ((FrameLayout.LayoutParams) pager.getLayoutParams()).leftMargin);
        assertEquals(0, ((FrameLayout.LayoutParams) indicator.getLayoutParams()).leftMargin);
        assertEquals(0, pager.getLeft());
        assertEquals(1920, pager.getRight());
        assertEquals(1920, pager.getPageWidth());
        assertEquals(1920, widgets.getWidth());

        // Re-enable via Settings + ACTION_RAIL_CHANGED broadcast: rail returns at 0..144.
        Settings.System.putInt(rawContext.getContentResolver(), "cardeck_nav_rail", 1);
        Intent intent = new Intent(CarDeckActions.ACTION_RAIL_CHANGED);
        intent.setPackage(rawContext.getPackageName());
        intent.putExtra(CarDeckActions.EXTRA_RAIL_ENABLED, true);
        rawContext.sendBroadcast(intent);
        ShadowLooper.idleMainLooper();
        measureAndLayout(desktop, 1920, 720);

        assertEquals(View.VISIBLE, rail.getVisibility());
        assertEquals(0, rail.getLeft());
        assertEquals(144, rail.getRight());
        assertEquals(144, pager.getLeft());
        assertEquals(1776, pager.getPageWidth());
        assertEquals(1776, widgets.getWidth());

        desktop.onPause();
    }

    @Test
    public void progressClockStaysQuietOffscreenAndDuringDrag() {
        WidgetsPage widgets = new WidgetsPage(context);
        widgets.setPageActive(false);
        ReflectionHelpers.setField(widgets, "mDescribedSecond", -1L);
        widgets.setQuietWhileSwiping(true);
        widgets.setQuietWhileSwiping(false);
        assertEquals(-1L, (long) ReflectionHelpers.getField(widgets, "mDescribedSecond"));
        widgets.setQuietWhileSwiping(true);
        widgets.setPageActive(true);
        assertEquals(-1L, (long) ReflectionHelpers.getField(widgets, "mDescribedSecond"));
        widgets.setQuietWhileSwiping(false);
        assertEquals(0L, (long) ReflectionHelpers.getField(widgets, "mDescribedSecond"));
    }

    @Test
    public void heldDragRemainsActiveUntilFingerUpAndSnap() {
        org.robolectric.android.controller.ActivityController<android.app.Activity> host =
                org.robolectric.Robolectric.buildActivity(android.app.Activity.class).setup();
        PagerView pager = new PagerView(host.get());
        host.get().setContentView(pager);
        android.view.MotionEvent touch = android.view.MotionEvent.obtain(
                0, 0, android.view.MotionEvent.ACTION_DOWN, 400f, 200f, 0);
        try {
            pager.onTouchEvent(touch);
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(400, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertTrue(pager.isScrollActive());
            touch.setAction(android.view.MotionEvent.ACTION_UP);
            pager.onTouchEvent(touch);
            assertTrue(pager.isScrollActive());
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(400, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertTrue(!pager.isScrollActive());
        } finally {
            touch.recycle();
            host.pause().stop().destroy();
        }
    }

    @Test
    public void coldDesktopMountsCardsOnceAndDefersGlassUntilDraw() {
        List<String> phases = new ArrayList<>();
        DesktopView desktop = new DesktopView(context, (name, elapsed) -> phases.add(name));
        try {
            assertNull(desktop.getRailViewForTest());
            assertTrue(desktop.mountNextStartupSlice());
            assertNotNull(desktop.getRailViewForTest());
            assertNull(desktop.getWidgetsPageForTest());
            desktop.onFirstFramePainted(); // An early signal must not consume the real callback.
            assertTrue(!desktop.mountNextStartupSlice());
            assertTrue(!desktop.mountNextStartupSlice());
            assertEquals(1, java.util.Collections.frequency(phases, "page_build"));
            assertEquals(1, desktop.getPagerViewForTest().getPageCount());
            WidgetsPage widgets = desktop.getWidgetsPageForTest();
            List<?> pending = ReflectionHelpers.getField(widgets, "mDeferredGlassCards");
            assertTrue(!pending.isEmpty());
            measureAndLayout(desktop, 1920, 720);
            desktop.onFirstFramePainted();
            desktop.onFirstFramePainted();
            assertTrue(pending.isEmpty());
        } finally {
            desktop.onDestroy();
        }
    }

    @Test
    public void earlyCatalogWaitsForCardsAndRespectsChangesDuringStartup() throws Exception {
        DesktopView desktop = new DesktopView(context, (name, elapsed) -> {});
        try {
            desktop.onResume();
            awaitCatalog();
            assertNotNull(ReflectionHelpers.getField(desktop, "mPendingCatalogBind"));
            assertNull(desktop.getWidgetsPageForTest());
            desktop.mountNextStartupSlice();
            desktop.mountNextStartupSlice();
            Settings.System.putString(rawContext.getContentResolver(),
                    "cardeck_desktop_hidden", "com.test.hidden");
            desktop.onFirstFramePainted();
            IdleFrameQueue queue = ReflectionHelpers.getField(desktop, "mIdleQueue");
            queue.drainFrameBudget();
            awaitCatalog();
            assertTrue((Boolean) ReflectionHelpers.getField(desktop, "mAppsLoaded"));
            List<?> hidden = ReflectionHelpers.getField(desktop, "mHidden");
            assertTrue(hidden.contains("com.test.hidden"));
        } finally {
            desktop.onDestroy();
        }
    }

    private static void awaitCatalog() throws InterruptedException {
        java.util.concurrent.Executor loader = ReflectionHelpers.getStaticField(
                DesktopView.class, "APP_LOADER");
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        loader.execute(done::countDown);
        assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS));
        ShadowLooper.idleMainLooper();
    }

    @Test
    public void themeEditsBeforeDeferredObserverRegistrationAreReconciled() {
        Settings.System.putInt(rawContext.getContentResolver(), CarDeckTheme.KEY_THEME_FOLLOW_FACTORY, 0);
        Settings.System.putInt(rawContext.getContentResolver(), CarDeckTheme.KEY_THEME_ID, 0);
        DesktopView desktop = new DesktopView(context);
        desktop.onResume();
        try {
            Settings.System.putInt(rawContext.getContentResolver(), CarDeckTheme.KEY_THEME_ID, 2);
            desktop.onFirstFramePainted();
            IdleFrameQueue queue = ReflectionHelpers.getField(desktop, "mIdleQueue");
            queue.drainFrameBudget();
            CarDeckTheme.Palette applied = ReflectionHelpers.getField(
                    desktop.getWidgetsPageForTest(), "mPalette");
            assertEquals("The first deferred pass picks up edits made before observation", 2,
                    applied.themeId);

            Settings.System.putInt(rawContext.getContentResolver(), CarDeckTheme.KEY_THEME_ID, 1);
            ShadowLooper.idleMainLooper();
            applied = ReflectionHelpers.getField(desktop.getWidgetsPageForTest(), "mPalette");
            assertEquals("Subsequent edits propagate through the shared theme observer", 1,
                    applied.themeId);
            queue.clear();
        } finally {
            desktop.onPause();
        }
    }

    @Test
    public void gridPageCentersCleanlyInBoth1776And1920Widths() {
        List<CarApp> entries = new ArrayList<CarApp>();
        for (int i = 0; i < 5; i++) {
            entries.add(new CarApp("id" + i, "App" + i, "pkg." + i, null, 0));
        }
        GridPage page = new GridPage(context, 1, entries, null);

        measureAndLayout(page, 1776, 720);
        View first1776 = page.getChildAt(0);
        View last1776 = page.getChildAt(4);
        int first1776Left = first1776.getLeft();
        int first1776Top = first1776.getTop();
        assertTrue("first cell inside 1776", first1776Left >= 0);
        assertTrue("last cell inside 1776", last1776.getRight() <= 1776);
        assertEquals(first1776Left, 1776 - last1776.getRight());

        measureAndLayout(page, 1920, 720);
        View first1920 = page.getChildAt(0);
        View last1920 = page.getChildAt(4);
        assertTrue("first cell inside 1920", first1920.getLeft() >= 0);
        assertTrue("last cell inside 1920", last1920.getRight() <= 1920);
        assertEquals(first1920.getLeft(), 1920 - last1920.getRight());

        // A page with a single app must stay anchored at the top-left slot (same top & left as col 0 row 0 at 1776).
        List<CarApp> single = new ArrayList<CarApp>();
        single.add(new CarApp("solo", "Solo", "pkg.solo", null, 0));
        GridPage singlePage = new GridPage(context, 2, single, null);
        measureAndLayout(singlePage, 1776, 720);
        assertEquals("single app top matches row 0 top", first1776Top, singlePage.getChildAt(0).getTop());
        assertEquals("single app left matches col 0 left", first1776Left, singlePage.getChildAt(0).getLeft());
    }

    @Test
    public void gridPageDistributesEvenlyAcrossScreenForAllRowColCombos() {
        int[] widths = {1776, 1920};
        try {
            for (int cols : new int[]{4, 5, 6}) {
                for (int rows : new int[]{2, 3, 4}) {
                    HomeMetrics.applyValues(cols, rows, 100, true);
                    List<CarApp> entries = new ArrayList<CarApp>();
                    for (int i = 0; i < cols * rows; i++) {
                        entries.add(new CarApp("id" + i, "App" + i, "pkg." + i, null, 0));
                    }
                    GridPage page = new GridPage(context, 1, entries, null);
                    for (int pageW : widths) {
                        measureAndLayout(page, pageW, 720);
                        View first = page.getChildAt(0);
                        View lastInRow0 = page.getChildAt(cols - 1);
                        View firstInLastRow = page.getChildAt((rows - 1) * cols);

                        // Symmetric horizontal spread across the full page width (not bunched in center).
                        assertEquals("symmetric X for " + cols + "x" + rows + " @" + pageW,
                                first.getLeft(), pageW - lastInRow0.getRight());
                        assertTrue("first col spreads near left edge for " + cols + "x" + rows,
                                first.getLeft() <= pageW / (2 * cols) + 1);
                        assertTrue("last col spreads near right edge for " + cols + "x" + rows,
                                lastInRow0.getRight() >= pageW - pageW / (2 * cols) - 1);

                        // Equal inter-column spacing within 1 px rounding tolerance.
                        int expectedStepX = page.getChildAt(1).getLeft() - first.getLeft();
                        for (int c = 1; c < cols; c++) {
                            int step = page.getChildAt(c).getLeft() - page.getChildAt(c - 1).getLeft();
                            assertTrue("even col step for " + cols + "x" + rows,
                                    Math.abs(step - expectedStepX) <= 1);
                        }

                        // Even vertical distribution inside [STATUS_BAR_RESERVED_HEIGHT, 720 - BOTTOM_STRIP].
                        assertTrue("top row below status bar for " + cols + "x" + rows,
                                first.getTop() >= HomeMetrics.STATUS_BAR_RESERVED_HEIGHT);
                        assertTrue("bottom row above indicator for " + cols + "x" + rows,
                                firstInLastRow.getBottom() <= 720 - WidgetsPage.BOTTOM_STRIP);
                        int topMargin = first.getTop() - HomeMetrics.STATUS_BAR_RESERVED_HEIGHT;
                        int bottomMargin = (720 - WidgetsPage.BOTTOM_STRIP) - firstInLastRow.getBottom();
                        assertTrue("symmetric vertical margins for " + cols + "x" + rows,
                                Math.abs(topMargin - bottomMargin) <= 1);
                    }
                }
            }
        } finally {
            HomeMetrics.resetDefaults();
        }
    }

    private static void measureAndLayout(View view, int w, int h) {
        view.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, w, h);
    }

    /**
     * Provides deterministic stub drawables/strings when Robolectric runs with {@code manifest=NONE}
     * (without compiled app resources), tagging each stub {@link ColorDrawable} with its resource ID.
     */
    private static final class ResourceFallbackContext extends ContextWrapper {
        private final Resources mResources;

        ResourceFallbackContext(Context base) {
            super(base);
            Resources baseRes = base.getResources();
            mResources = new Resources(baseRes.getAssets(), baseRes.getDisplayMetrics(),
                    baseRes.getConfiguration()) {
                @Override
                public CharSequence getText(int id) {
                    try {
                        return super.getText(id);
                    } catch (NotFoundException e) {
                        return "res#" + id;
                    }
                }

                @Override
                public Drawable getDrawable(int id) {
                    try {
                        return super.getDrawable(id);
                    } catch (NotFoundException e) {
                        return new ColorDrawable(id);
                    }
                }

                @Override
                public Drawable getDrawable(int id, Theme theme) {
                    try {
                        return super.getDrawable(id, theme);
                    } catch (NotFoundException e) {
                        return new ColorDrawable(id);
                    }
                }
            };
        }

        @Override
        public Resources getResources() {
            return mResources;
        }
    }
}
