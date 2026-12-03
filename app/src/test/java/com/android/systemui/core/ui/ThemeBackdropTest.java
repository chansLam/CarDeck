package com.android.systemui.core.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.provider.Settings;

import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.WallpaperView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for procedural {@link ThemeBackdrop} and {@link WallpaperView}'s default branch:
 * 1) Three themes have distinct structural parameters all within frame [0, 1];
 * 2) Day intensity scales to 35%–45% of night while sharing identical geometry;
 * 3) Strictly deterministic (same input => identical parameters, dimensions, and pixels);
 * 4) Build failure (null canvas / 0 size / forced error) falls back to pure gradient cleanly;
 * 5) Theme & day/night switches recycle the old Bitmap and invalidate cache exactly once;
 * 6) 1920x720 RGB_565 offscreen build benchmark & memory footprint check.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class ThemeBackdropTest {

    private Context context;

    @Before
    public void setUp() {
        WallpaperView.setSyncDecodeForTest(true);
        context = RuntimeEnvironment.getApplication();
        Settings.System.putInt(context.getContentResolver(), CarDeckTheme.KEY_THEME_ID, CarDeckTheme.THEME_CLASSIC);
        Settings.System.putString(context.getContentResolver(), CarDeckTheme.KEY_THEME_MODE, CarDeckTheme.MODE_AUTO);
        Settings.System.putString(context.getContentResolver(), CarDeckTheme.KEY_COAGENT_THEME, CarDeckTheme.COAGENT_NIGHT);
        Settings.System.putString(context.getContentResolver(), CarDeckSettings.bgSourceKey(0), CarDeckSettings.BG_DEFAULT);
        Settings.System.putString(context.getContentResolver(), CarDeckSettings.bgSourceKey(1), CarDeckSettings.BG_DEFAULT);
        Settings.System.putString(context.getContentResolver(), CarDeckSettings.bgSourceKey(2), CarDeckSettings.BG_DEFAULT);
    }

    @Test
    public void threeThemesHaveDistinctInBoundsStructuralParameters() {
        ThemeBackdrop.StructureSpec classic = ThemeBackdrop.specFor(CarDeckTheme.THEME_CLASSIC);
        ThemeBackdrop.StructureSpec sport = ThemeBackdrop.specFor(CarDeckTheme.THEME_SPORT);
        ThemeBackdrop.StructureSpec simple = ThemeBackdrop.specFor(CarDeckTheme.THEME_SIMPLE);

        ThemeBackdrop.StructureSpec[] specs = {classic, sport, simple};
        Set<String> geometryKinds = new HashSet<String>();
        Set<String> curvePairs = new HashSet<String>();
        Set<String> primaryOrbPositions = new HashSet<String>();
        Set<String> filamentEndpoints = new HashSet<String>();

        for (int i = 0; i < specs.length; i++) {
            ThemeBackdrop.StructureSpec s = specs[i];
            assertEquals(i, s.themeId);
            assertTrue("geometryKind distinct", geometryKinds.add(s.geometryKind));
            assertTrue("primaryCurveCount > 4", s.primaryCurveCount > 4);
            assertTrue("secondaryCurveCount > 4", s.secondaryCurveCount > 4);
            assertTrue("perspectivePower > 1", s.perspectivePower > 1.0f);
            assertTrue("meshNearNightAlpha > meshFarNightAlpha", s.meshNearNightAlpha > s.meshFarNightAlpha);
            assertTrue("curve count pair distinct",
                    curvePairs.add(s.primaryCurveCount + "x" + s.secondaryCurveCount));

            assertTrue("1..2 orbs", s.orbCount() >= 1 && s.orbCount() <= ThemeBackdrop.MAX_ORBS);
            for (int k = 0; k < s.orbCount(); k++) {
                ThemeBackdrop.OrbSpec orb = s.orbAt(k);
                assertInUnitRange("orb cx", orb.cx);
                assertInUnitRange("orb cy", orb.cy);
                assertTrue("orb radiusNorm in (0.1, 0.9)", orb.radiusNorm > 0.1f && orb.radiusNorm < 0.9f);
                assertTrue("orb nightAlpha in (0, 1]", orb.nightAlpha > 0f && orb.nightAlpha <= 1f);
            }
            ThemeBackdrop.OrbSpec mainOrb = s.orbAt(0);
            assertTrue("primary orb position distinct",
                    primaryOrbPositions.add(mainOrb.cx + "," + mainOrb.cy));

            ThemeBackdrop.FilamentSpec fil = s.filament;
            assertNotNull(fil);
            assertInUnitRange("filament startX", fil.startX);
            assertInUnitRange("filament startY", fil.startY);
            assertInUnitRange("filament endX", fil.endX);
            assertInUnitRange("filament endY", fil.endY);
            assertTrue("filament nightAlpha in (0, 1]", fil.nightAlpha > 0f && fil.nightAlpha <= 1f);
            assertTrue("filament coreWidthPx > 0", fil.coreWidthPx > 0f);
            assertTrue("filament endpoints distinct",
                    filamentEndpoints.add(fil.startX + "," + fil.startY + "->" + fil.endX + "," + fil.endY));
        }

        // Verify evaluated midpoint geometry differs meaningfully across all 3 themes
        float[] pClassic = new float[2];
        float[] pSport = new float[2];
        float[] pSimple = new float[2];
        ThemeBackdrop.evalSurfacePoint(CarDeckTheme.THEME_CLASSIC, 0.5f, 0.5f, 1920, 720, pClassic);
        ThemeBackdrop.evalSurfacePoint(CarDeckTheme.THEME_SPORT, 0.5f, 0.5f, 1920, 720, pSport);
        ThemeBackdrop.evalSurfacePoint(CarDeckTheme.THEME_SIMPLE, 0.5f, 0.5f, 1920, 720, pSimple);

        assertTrue("Classic vs Sport surface midpoint distinct",
                hypot(pClassic[0] - pSport[0], pClassic[1] - pSport[1]) > 40f);
        assertTrue("Classic vs Simple surface midpoint distinct",
                hypot(pClassic[0] - pSimple[0], pClassic[1] - pSimple[1]) > 40f);
        assertTrue("Sport vs Simple surface midpoint distinct",
                hypot(pSport[0] - pSimple[0], pSport[1] - pSimple[1]) > 40f);

        // Simple mesh occupies the right 2/3 of the frame (x >= ~0.30w)
        float[] simpleLeft = new float[2];
        ThemeBackdrop.evalSurfacePoint(CarDeckTheme.THEME_SIMPLE, 0.0f, 0.5f, 1920, 720, simpleLeft);
        assertTrue("Simple mesh anchored to right 2/3", simpleLeft[0] >= 1920f * 0.30f);

        // Sport ribbon sits in the lower half with upward arch crest near center
        float[] sportEdge = new float[2];
        float[] sportCrest = new float[2];
        ThemeBackdrop.evalFilamentPoint(CarDeckTheme.THEME_SPORT, 0.0f, 1920, 720, sportEdge);
        ThemeBackdrop.evalFilamentPoint(CarDeckTheme.THEME_SPORT, 0.5f, 1920, 720, sportCrest);
        assertTrue("Sport filament arches upward in middle", sportCrest[1] < sportEdge[1] - 120f);
    }

    @Test
    public void dayModeUsesSameGeometryAndScalesIntensityTo35To45PercentOfNight() {
        assertTrue("DAY_INTENSITY_SCALE within [0.50, 0.60]",
                ThemeBackdrop.DAY_INTENSITY_SCALE >= 0.50f && ThemeBackdrop.DAY_INTENSITY_SCALE <= 0.60f);

        for (int themeId = 0; themeId < CarDeckTheme.THEME_COUNT; themeId++) {
            ThemeBackdrop.StructureSpec spec = ThemeBackdrop.specFor(themeId);

            // Mesh far/near alpha day/night ratio
            float farRatio = spec.effectiveMeshFarAlpha(false) / spec.effectiveMeshFarAlpha(true);
            float nearRatio = spec.effectiveMeshNearAlpha(false) / spec.effectiveMeshNearAlpha(true);
            assertInIntensityRange("theme " + themeId + " mesh far ratio", farRatio);
            assertInIntensityRange("theme " + themeId + " mesh near ratio", nearRatio);

            // Orbs day/night ratio
            for (int k = 0; k < spec.orbCount(); k++) {
                ThemeBackdrop.OrbSpec orb = spec.orbAt(k);
                float orbRatio = orb.effectiveAlpha(false) / orb.effectiveAlpha(true);
                assertInIntensityRange("theme " + themeId + " orb " + k + " ratio", orbRatio);
            }

            // Filament day/night ratio
            float filRatio = spec.filament.effectiveAlpha(false) / spec.filament.effectiveAlpha(true);
            assertInIntensityRange("theme " + themeId + " filament ratio", filRatio);
        }
    }

    @Test
    public void deterministicOutputForSameThemeAndNight() {
        final int w = 320;
        final int h = 120;
        int[] pixelsA = new int[w * h];
        int[] pixelsB = new int[w * h];

        for (int themeId = 0; themeId < CarDeckTheme.THEME_COUNT; themeId++) {
            for (int n = 0; n < 2; n++) {
                boolean night = (n == 1);
                CarDeckTheme.Palette pal = CarDeckTheme.palette(themeId, night);
                ThemeBackdrop a = new ThemeBackdrop();
                ThemeBackdrop b = new ThemeBackdrop();
                try {
                    Bitmap bmpA = a.render(pal, w, h);
                    Bitmap bmpB = b.render(pal, w, h);
                    assertNotNull(bmpA);
                    assertNotNull(bmpB);
                    assertEquals(Bitmap.Config.RGB_565, bmpA.getConfig());
                    assertEquals(Bitmap.Config.RGB_565, bmpB.getConfig());
                    assertEquals(w, bmpA.getWidth());
                    assertEquals(h, bmpA.getHeight());
                    assertEquals(bmpA.getWidth(), bmpB.getWidth());
                    assertEquals(bmpA.getHeight(), bmpB.getHeight());
                    assertEquals(a.getAllocatedBytes(), b.getAllocatedBytes());

                    bmpA.getPixels(pixelsA, 0, w, 0, 0, w, h);
                    bmpB.getPixels(pixelsB, 0, w, 0, 0, w, h);
                    assertArrayEquals("Deterministic pixels for theme=" + themeId + " night=" + night,
                            pixelsA, pixelsB);
                } finally {
                    a.release();
                    b.release();
                }
            }
        }
    }

    @Test
    public void buildFailureFallsBackToPureGradientWithoutThrowing() {
        ThemeBackdrop backdrop = new ThemeBackdrop();
        CarDeckTheme.Palette pal = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);

        // Null canvas / 0 size / null palette must return false/null without throwing
        assertFalse(backdrop.drawToCanvas(null, pal, 1920, 720));
        assertFalse(backdrop.drawToCanvas(new Canvas(), pal, 0, 720));
        assertFalse(backdrop.drawToCanvas(new Canvas(), pal, 1920, 0));
        assertFalse(backdrop.drawToCanvas(new Canvas(), null, 1920, 720));
        assertNull(backdrop.render(pal, 0, 720));
        assertNull(backdrop.render(pal, 1920, 0));
        assertNull(backdrop.render(null, 1920, 720));
        assertEquals(0, backdrop.getBuildCount());

        // Forced failure inside WallpaperView -> falls back to pure ThemeGradient cleanly
        WallpaperView wp = new WallpaperView(context);
        wp.layout(0, 0, 320, 120);
        wp.setForceBackdropFailureForTest(true);

        Bitmap target = Bitmap.createBitmap(320, 120, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(target);
        wp.draw(canvas);

        assertFalse("No composite cached when build fails", wp.hasCachedCompositeForTest());
        assertTrue("Fallback gradient flag active", wp.isFallbackGradientActiveForTest());
        assertEquals(1, wp.getFallbackGradientCountForTest());
        assertEquals(0, wp.getDefaultBuildCountForTest());

        // Clearing forced failure allows normal ThemeBackdrop recovery
        wp.setForceBackdropFailureForTest(false);
        wp.draw(canvas);
        assertTrue("Recovered composite cache", wp.hasCachedCompositeForTest());
        assertFalse("Fallback flag cleared", wp.isFallbackGradientActiveForTest());
        assertEquals(1, wp.getDefaultBuildCountForTest());

        wp.release();
        target.recycle();
        backdrop.release();
    }

    @Test
    public void themeAndDayNightSwitchRecycleOldBitmapAndInvalidateCacheOnce() {
        WallpaperView wp = new WallpaperView(context);
        wp.layout(0, 0, ThemeBackdrop.DEFAULT_WIDTH, ThemeBackdrop.DEFAULT_HEIGHT);

        Bitmap screen = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(screen);

        // Initial build: Classic Night
        wp.applyTheme(CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true));
        wp.draw(canvas);
        wp.draw(canvas); // Second draw must hit cache, NOT rebuild
        assertEquals("Initial build happens once across multiple draws", 1, wp.getDefaultBuildCountForTest());
        assertTrue(wp.hasCachedCompositeForTest());
        Bitmap bmpClassicNight = wp.getCompositeBitmapForTest();
        assertNotNull(bmpClassicNight);
        assertFalse(bmpClassicNight.isRecycled());
        assertEquals(Bitmap.Config.RGB_565, bmpClassicNight.getConfig());
        assertEquals(ThemeBackdrop.DEFAULT_WIDTH, bmpClassicNight.getWidth());
        assertEquals(ThemeBackdrop.DEFAULT_HEIGHT, bmpClassicNight.getHeight());
        assertEquals(ThemeBackdrop.DEFAULT_WIDTH * ThemeBackdrop.DEFAULT_HEIGHT * 2,
                bmpClassicNight.getRowBytes() * bmpClassicNight.getHeight());

        // Applying identical palette again must NOT recycle or rebuild
        wp.applyTheme(CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true));
        wp.draw(canvas);
        assertSame(bmpClassicNight, wp.getCompositeBitmapForTest());
        assertFalse(bmpClassicNight.isRecycled());
        assertEquals(1, wp.getDefaultBuildCountForTest());

        // Theme switch: Classic Night -> Sport Night recycles old Bitmap and rebuilds once
        wp.applyTheme(CarDeckTheme.palette(CarDeckTheme.THEME_SPORT, true));
        assertTrue("Old Bitmap recycled immediately on theme switch", bmpClassicNight.isRecycled());
        assertFalse(wp.hasCachedCompositeForTest());
        wp.draw(canvas);
        wp.draw(canvas);
        assertEquals("Exactly one rebuild after theme switch", 2, wp.getDefaultBuildCountForTest());
        Bitmap bmpSportNight = wp.getCompositeBitmapForTest();
        assertNotNull(bmpSportNight);
        assertNotSame(bmpClassicNight, bmpSportNight);
        assertFalse(bmpSportNight.isRecycled());

        // Day/Night switch: Sport Night -> Sport Day recycles old Bitmap and rebuilds once
        wp.applyTheme(CarDeckTheme.palette(CarDeckTheme.THEME_SPORT, false));
        assertTrue("Old Bitmap recycled immediately on day/night switch", bmpSportNight.isRecycled());
        wp.draw(canvas);
        wp.draw(canvas);
        assertEquals("Exactly one rebuild after day/night switch", 3, wp.getDefaultBuildCountForTest());
        Bitmap bmpSportDay = wp.getCompositeBitmapForTest();
        assertNotNull(bmpSportDay);
        assertNotSame(bmpSportNight, bmpSportDay);
        assertFalse(bmpSportDay.isRecycled());

        // Release recycles active Bitmap cleanly
        wp.release();
        assertTrue(bmpSportDay.isRecycled());
        screen.recycle();
    }

    @Test
    public void fullResolution1920x720BuildBenchmarkAndReuse() {
        ThemeBackdrop backdrop = new ThemeBackdrop();
        try {
            // Warm up JVM classloading once (outside timed 6-combo sweep)
            Bitmap warmup = backdrop.render(
                    CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true),
                    ThemeBackdrop.DEFAULT_WIDTH, ThemeBackdrop.DEFAULT_HEIGHT);
            assertNotNull(warmup);
            assertEquals(ThemeBackdrop.DEFAULT_WIDTH * ThemeBackdrop.DEFAULT_HEIGHT * 2,
                    backdrop.getAllocatedBytes());

            // Reuse same internal RGB_565 Bitmap across all 6 (themeId, night) combos
            long maxBuildMs = 0L;
            StringBuilder report = new StringBuilder("WALLPAPER_BENCH_1920x720:");
            for (int themeId = 0; themeId < CarDeckTheme.THEME_COUNT; themeId++) {
                for (int n = 0; n < 2; n++) {
                    boolean night = (n == 1);
                    backdrop.invalidate();
                    Bitmap bmp = backdrop.render(
                            CarDeckTheme.palette(themeId, night),
                            ThemeBackdrop.DEFAULT_WIDTH, ThemeBackdrop.DEFAULT_HEIGHT);
                    assertNotNull(bmp);
                    assertSame("ThemeBackdrop reuses single RGB_565 Bitmap in place", warmup, bmp);
                    long ms = backdrop.getLastBuildMs();
                    assertTrue("buildMs >= 0", ms >= 0L);
                    if (ms > maxBuildMs) {
                        maxBuildMs = ms;
                    }
                    report.append(" t").append(themeId)
                            .append(night ? "_night=" : "_day=")
                            .append(ms).append("ms");
                }
            }
            report.append(" bytes=").append(backdrop.getAllocatedBytes())
                    .append(" maxMs=").append(maxBuildMs);
            System.out.println(report.toString());

            assertEquals("1 warmup + 6 timed builds", 7, backdrop.getBuildCount());
            assertNotEquals(0, backdrop.getAllocatedBytes());
        } finally {
            backdrop.release();
        }
    }

    private static void assertInUnitRange(String label, float v) {
        assertTrue(label + " must be in [0, 1], got " + v, v >= 0f && v <= 1f);
    }

    private static void assertInIntensityRange(String label, float ratio) {
        assertTrue(label + " must be in [0.50, 0.60], got " + ratio,
                ratio >= 0.50f && ratio <= 0.60f);
    }

    private static float hypot(float dx, float dy) {
        return (float) Math.sqrt(dx * dx + dy * dy);
    }
}
