package com.android.systemui;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.SeekBar;

import com.android.systemui.bridge.WindowTypes;
import com.android.systemui.car.AppCatalog;
import com.android.systemui.car.CarApp;
import com.android.systemui.car.CarPackages;
import com.android.systemui.car.DesktopApps;
import com.android.systemui.car.OemAppIcons;
import com.android.systemui.gesture.GestureNavigation;
import com.android.systemui.glass.Frost;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowPackageManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Regression suite covering all 5 CarDeck launcher / SystemUI fixes:
 * 1. Dropdown media card / seekbar uniform fill across full width (day & night).
 * 2. ES File Explorer (com.estrongs.android.pop) appears unhijacked with real label & activity.
 * 3. Explicit 4-app OEM icon mapping (升级/工程模式/系统日志/QQ音乐), no theme icon engine.
 * 4. Left-edge swipe-right back triggers KEYCODE_BACK; right edge is never attached/triggered.
 * 5. All-apps list enumerates PackageManager LAUNCHER apps directly with raw icons.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class LauncherAndSystemUiFixesTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        Settings.System.putInt(context.getContentResolver(), "cardeck_gesture_nav", 1);
        Settings.System.putInt(context.getContentResolver(), "cardeck_nav_rail", 1);
        Settings.System.putInt(context.getContentResolver(), "cardeck_home_foreground", 1);
    }

    // ---- Fix 1: Dropdown media card & seekbar uniform fill (day & night) ------------------

    @Test
    public void insetPillAndMediaSeekBarRenderUniformHorizontalFillDayAndNight() {
        for (boolean night : new boolean[] {false, true}) {
            CarDeckTheme.Palette palette = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, night);

            // 1) GlassSurface.forInset (frost_pill) must use a vertical-only fill shader with no
            //    asymmetric horizontal dome/bounce shading in both day and night modes.
            GlassSurface pill = GlassSurface.forInset(palette, 24f);
            pill.setBounds(0, 0, 800, 88);
            Bitmap bmp = Bitmap.createBitmap(800, 88, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            pill.draw(canvas);
            assertTrue("inset pill fill must be vertical LinearGradient (night=" + night + ")",
                    pill.getFillShaderForTest() instanceof android.graphics.LinearGradient);
            assertNull("inset pill must omit left-biased dome shader (night=" + night + ")",
                    pill.getDomeShaderForTest());
            assertNull("inset pill must omit right-biased bounce shader (night=" + night + ")",
                    pill.getBounceShaderForTest());
            assertTrue("inset pill fill alpha > 0 (night=" + night + ")",
                    pill.getFillTopAlpha() > 0f && pill.getFillBottomAlpha() > 0f);
            bmp.recycle();

            // 2) SeekBar background + progress layers tinted cleanly by Frost.tintSeekBar.
            SeekBar bar = new SeekBar(context);
            Drawable bg = new ColorDrawable(0xFFFFFFFF);
            Drawable sec = new ColorDrawable(0xFFFFFFFF);
            Drawable prog = new ColorDrawable(0xFFFFFFFF);
            LayerDrawable layers = new LayerDrawable(new Drawable[] {bg, sec, prog});
            layers.setId(0, android.R.id.background);
            layers.setId(1, android.R.id.secondaryProgress);
            layers.setId(2, android.R.id.progress);
            bar.setProgressDrawable(layers);

            Frost.tintSeekBar(bar, palette);
            LayerDrawable after = (LayerDrawable) bar.getProgressDrawable();
            assertNotNull("background layer tinted", after.findDrawableByLayerId(android.R.id.background).getColorFilter());
            assertNotNull("progress layer tinted", after.findDrawableByLayerId(android.R.id.progress).getColorFilter());
            assertNotNull("thumb assigned", bar.getThumb());
        }
    }

    // ---- Fix 2, 3, 5: ES Explorer, 4 OEM icons, pure PackageManager app list --------------

    @Test
    public void esExplorerIsUnhijackedAndOnlyFourOemIconsAreMapped() {
        assertFalse("CarPackages.DESKTOP_MAP must not hijack ES File Explorer",
                "com.estrongs.android.pop".equals(CarPackages.DESKTOP_MAP));
        assertFalse("CarPackages.DESKTOP_RADIO must not hijack CarPlay",
                "com.shihab.diplay".equals(CarPackages.DESKTOP_RADIO));

        assertEquals(R.drawable.ic_oem_update, OemAppIcons.iconResFor("com.coagent.update"));
        assertEquals(R.drawable.ic_oem_engineering, OemAppIcons.iconResFor("com.coagent.tool"));
        assertEquals(R.drawable.ic_oem_syslogs, OemAppIcons.iconResFor("com.coagent.logs"));
        assertEquals(R.drawable.ic_oem_qqmusic, OemAppIcons.iconResFor("com.wt.music"));
        assertEquals(R.drawable.ic_oem_qqmusic, OemAppIcons.iconResFor("com.tencent.qqmusiccar"));
        assertEquals(R.drawable.ic_oem_map, OemAppIcons.iconResFor("com.autonavi.amapauto"));
        assertEquals(0, OemAppIcons.iconResFor("com.estrongs.android.pop"));

        ShadowPackageManager spm = Shadows.shadowOf(context.getPackageManager());
        Drawable rawEsIcon = new ColorDrawable(0xFF1E88E5);
        addLauncherApp(spm, "com.estrongs.android.pop",
                "com.estrongs.android.pop.view.FileExplorerActivity", "ES 文件浏览器", rawEsIcon);
        addLauncherApp(spm, "com.coagent.update", "com.coagent.update.MainActivity", "升级", null);
        addLauncherApp(spm, "com.coagent.tool", "com.coagent.tool.MainActivity", "工程模式", null);
        addLauncherApp(spm, "com.coagent.logs", "com.coagent.logs.MainActivity", "系统日志", null);
        addLauncherApp(spm, "com.wt.music", "com.wt.music.activity.MainActivity", "QQ音乐", null);

        // Even if legacy cardeck_desktop_whitelist is set, DesktopApps ignores factory slot tables.
        Settings.System.putString(context.getContentResolver(), DesktopApps.KEY_WHITELIST, "com.coagent.update");
        assertTrue("factory tokens list must be disconnected", DesktopApps.tokens(context).isEmpty());

        List<CarApp> tiles = DesktopApps.load(context);
        Map<String, CarApp> byPkg = new HashMap<String, CarApp>();
        for (CarApp app : tiles) {
            byPkg.put(app.pkg, app);
        }

        CarApp es = byPkg.get("com.estrongs.android.pop");
        assertNotNull("ES File Explorer must appear in DesktopApps", es);
        assertEquals("ES 文件浏览器", es.label);
        assertEquals("com.estrongs.android.pop.view.FileExplorerActivity", es.cls);
        assertEquals("ES must not use any preset icon resource", 0, es.icon);
        assertNotNull("Non-OEM app must have its raw PackageManager icon drawable", es.iconDrawable);
        assertFalse("Non-OEM app icon must not be processed by IconTrimmer into a BitmapDrawable",
                es.iconDrawable instanceof android.graphics.drawable.BitmapDrawable);

        assertEquals(R.drawable.ic_oem_update, byPkg.get("com.coagent.update").icon);
        assertEquals(R.drawable.ic_oem_engineering, byPkg.get("com.coagent.tool").icon);
        assertEquals(R.drawable.ic_oem_syslogs, byPkg.get("com.coagent.logs").icon);
        assertEquals(R.drawable.ic_oem_qqmusic, byPkg.get("com.wt.music").icon);
    }

    // ---- Fix 4: Left-edge swipe back, no right edge, fallback window type, service reg ----

    @Test
    public void leftEdgeSwipeTriggersBackAndRightEdgeIsNeverAttached() {
        StubWindowManager wm = new StubWindowManager(
                (WindowManager) context.getSystemService(Context.WINDOW_SERVICE));
        // Simulate KitKat rejecting TYPE_SYSTEM_ERROR so fallback to TYPE_SYSTEM_ALERT is verified.
        wm.failType = WindowTypes.TYPE_SYSTEM_ERROR;

        final AtomicInteger backCount = new AtomicInteger();
        final AtomicInteger homeCount = new AtomicInteger();
        GestureNavigation nav = new GestureNavigation(context, wm, new GestureNavigation.Callback() {
            @Override
            public void onGestureHome() {
                homeCount.incrementAndGet();
            }

            @Override
            public void onGestureBack() {
                backCount.incrementAndGet();
            }

            @Override
            public void onGestureRecents() {
            }

            @Override
            public void onGesturePanel() {
            }
        });
        nav.attach();

        assertTrue("left edge strip must attach by default", nav.isLeftStripAttached());
        assertFalse("right edge strip must never be enabled", nav.hasRightStrip());
        assertTrue("edge grab width must be 24..40 px for 1920 wide screen",
                nav.getLeftEdgeWidthPx() >= 24 && nav.getLeftEdgeWidthPx() <= 40);

        boolean sawLeft = false;
        for (WindowManager.LayoutParams lp : wm.addedParams) {
            int horizGravity = lp.gravity & Gravity.HORIZONTAL_GRAVITY_MASK;
            assertFalse("right edge strip must never be attached (title=" + lp.getTitle() + ")",
                    horizGravity == Gravity.RIGHT);
            assertEquals("fallback window type must succeed", WindowTypes.TYPE_SYSTEM_ALERT, lp.type);
            if ("CarDeck.GestureBackLeft".equals(lp.getTitle())) {
                sawLeft = true;
                assertEquals(GestureNavigation.LEFT_EDGE_PX, lp.width);
                assertEquals(Gravity.LEFT, horizGravity);
            }
        }
        assertTrue("CarDeck.GestureBackLeft must be registered", sawLeft);

        View leftStrip = nav.getLeftStripViewForTest();
        assertNotNull(leftStrip);

        // Short horizontal stroke (< 64 px) must NOT trigger Back.
        long t = SystemClock.uptimeMillis();
        leftStrip.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 6f, 360f, 0));
        leftStrip.onTouchEvent(MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_MOVE, 35f, 360f, 0));
        leftStrip.onTouchEvent(MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_UP, 40f, 360f, 0));
        assertEquals(0, backCount.get());

        // Mostly vertical stroke must NOT trigger Back.
        t += 100;
        leftStrip.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 8f, 200f, 0));
        leftStrip.onTouchEvent(MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_MOVE, 80f, 340f, 0));
        leftStrip.onTouchEvent(MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_UP, 80f, 360f, 0));
        assertEquals(0, backCount.get());

        // Clean left-edge inward swipe (>= 64 px) triggers Back exactly once.
        t += 100;
        leftStrip.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 8f, 360f, 0));
        leftStrip.onTouchEvent(MotionEvent.obtain(t, t + 16, MotionEvent.ACTION_MOVE, 96f, 368f, 0));
        leftStrip.onTouchEvent(MotionEvent.obtain(t, t + 32, MotionEvent.ACTION_UP, 120f, 370f, 0));
        assertEquals(1, backCount.get());

        // Fast flick that crosses threshold on ACTION_UP also triggers Back.
        t += 100;
        leftStrip.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 4f, 360f, 0));
        leftStrip.onTouchEvent(MotionEvent.obtain(t, t + 16, MotionEvent.ACTION_UP, 84f, 362f, 0));
        assertEquals(2, backCount.get());

        nav.detach();
        assertNull(nav.getLeftStripViewForTest());
    }

    @Test
    public void systemUiServiceRegistersLeftEdgeBackEvenOnHomeWithNoNavBar() {
        ServiceController<SystemUIService> controller =
                Robolectric.buildService(SystemUIService.class).create();
        SystemUIService service = controller.get();
        StubWindowManager wm = new StubWindowManager(
                (WindowManager) context.getSystemService(Context.WINDOW_SERVICE));
        service.setWindowManagerForTest(wm);

        controller.startCommand(0, 1);
        GestureNavigation nav = service.getGestureNavigationForTest();
        assertNotNull("SystemUIService must register GestureNavigation", nav);
        assertTrue("Left-edge back must be attached even when home_foreground=1",
                nav.isLeftStripAttached());

        controller.destroy();
    }

    private static void addLauncherApp(ShadowPackageManager spm, String pkg, String cls,
                                       String label, Drawable icon) {
        PackageInfo pi = new PackageInfo();
        pi.packageName = pkg;
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = pkg;
        ai.nonLocalizedLabel = label;
        ai.enabled = true;
        pi.applicationInfo = ai;
        spm.installPackage(pi);
        if (icon != null) {
            spm.setApplicationIcon(pkg, icon);
        }

        ActivityInfo act = new ActivityInfo();
        act.packageName = pkg;
        act.name = cls;
        act.applicationInfo = ai;
        act.nonLocalizedLabel = label;

        ResolveInfo ri = new ResolveInfo();
        ri.activityInfo = act;
        ri.nonLocalizedLabel = label;
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        spm.addResolveInfoForIntent(main, ri);
    }

    private static final class StubWindowManager implements WindowManager {
        private final WindowManager delegate;
        int failType = -1;
        final List<View> addedViews = new ArrayList<View>();
        final List<LayoutParams> addedParams = new ArrayList<LayoutParams>();

        StubWindowManager(WindowManager delegate) {
            this.delegate = delegate;
        }

        @Override
        public Display getDefaultDisplay() {
            return delegate.getDefaultDisplay();
        }

        @Override
        public void addView(View view, ViewGroup.LayoutParams params) {
            LayoutParams lp = (LayoutParams) params;
            if (lp.type == failType) {
                throw new RuntimeException("simulated window type rejected: " + lp.type);
            }
            addedViews.add(view);
            addedParams.add(lp);
        }

        @Override
        public void updateViewLayout(View view, ViewGroup.LayoutParams params) {
        }

        @Override
        public void removeView(View view) {
            addedViews.remove(view);
        }

        @Override
        public void removeViewImmediate(View view) {
            addedViews.remove(view);
        }
    }
}
