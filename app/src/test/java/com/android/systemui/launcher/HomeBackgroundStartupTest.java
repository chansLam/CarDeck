package com.android.systemui.launcher;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Looper;
import android.view.View;

import com.android.systemui.launcher.home.DesktopView;
import com.android.systemui.ui.WallpaperView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, manifest = Config.NONE, qualifiers = "w1280dp-h480dp-xhdpi")
@ConscryptMode(ConscryptMode.Mode.OFF)
@LooperMode(LooperMode.Mode.PAUSED)
public class HomeBackgroundStartupTest {
    @Before
    public void setUp() {
        WallpaperView.setSyncDecodeForTest(true);
    }

    @After
    public void tearDown() {
        WallpaperView.setSyncDecodeForTest(false);
    }

    @Test
    public void wallpaperDrawPrecedesDesktopAndReusesItsComposite() {
        ActivityController<HomeActivity> controller = Robolectric.buildActivity(HomeActivity.class).create();
        HomeActivity activity = controller.get();
        Bitmap frame = Bitmap.createBitmap(1920, 720, Bitmap.Config.RGB_565);
        try {
            WallpaperView wallpaper = ReflectionHelpers.getField(activity, "mStartupWallpaper");
            assertNotNull(wallpaper);
            assertNull(ReflectionHelpers.getField(activity, "mDesktop"));
            wallpaper.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY));
            wallpaper.layout(0, 0, 1920, 720);
            wallpaper.getViewTreeObserver().dispatchOnPreDraw();
            wallpaper.draw(new Canvas(frame));
            Bitmap composite = wallpaper.getCompositeBitmapForTest();
            assertNotNull(composite);
            assertNull("Construct cards only after the wallpaper traversal finishes",
                    ReflectionHelpers.getField(activity, "mDesktop"));

            Shadows.shadowOf(Looper.getMainLooper()).idle();

            DesktopView desktop = ReflectionHelpers.getField(activity, "mDesktop");
            assertNotNull(desktop);
            assertSame(wallpaper, desktop.getChildAt(0));
            assertSame(composite, wallpaper.getCompositeBitmapForTest());
            assertFalse(composite.isRecycled());
            assertNull(ReflectionHelpers.getField(activity, "mStartupWallpaper"));
            assertFalse("Paused activities must not start card data sources",
                    ReflectionHelpers.<Boolean>getField(desktop, "mResumed"));
            controller.start().resume();
            assertTrue(ReflectionHelpers.<Boolean>getField(desktop, "mResumed"));
            controller.pause().stop();
            assertFalse(ReflectionHelpers.<Boolean>getField(desktop, "mResumed"));
        } finally {
            controller.destroy();
            frame.recycle();
        }
    }

    @Test
    public void destructionCancelsDesktopBuildQueuedAfterBackgroundDraw() {
        ActivityController<HomeActivity> controller = Robolectric.buildActivity(HomeActivity.class).create();
        HomeActivity activity = controller.get();
        WallpaperView wallpaper = ReflectionHelpers.getField(activity, "mStartupWallpaper");
        wallpaper.getViewTreeObserver().dispatchOnPreDraw();

        controller.destroy();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertNull(ReflectionHelpers.getField(activity, "mDesktop"));
        assertNull(ReflectionHelpers.getField(activity, "mStartupWallpaper"));
    }
}
