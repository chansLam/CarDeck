package com.android.systemui.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;

import com.android.systemui.core.ui.ThemeGradient;
import com.android.systemui.R;
import com.android.systemui.launcher.home.CarOutlineView;
import com.android.systemui.launcher.home.PhoneCard;
import com.android.systemui.launcher.home.PhoneLinkIconView;
import com.android.systemui.launcher.home.WidgetsPage;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.util.ReflectionHelpers;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class CarDeckThemeTest {

    private Context context;

    @Before
    public void setUp() {
        BackdropBlur.clearForTest();
        context = RuntimeEnvironment.getApplication();
        Settings.System.putInt(context.getContentResolver(), CarDeckTheme.KEY_THEME_ID, CarDeckTheme.THEME_CLASSIC);
        Settings.System.putString(context.getContentResolver(), CarDeckTheme.KEY_THEME_MODE, CarDeckTheme.MODE_AUTO);
        Settings.System.putString(context.getContentResolver(), CarDeckTheme.KEY_COAGENT_THEME, CarDeckTheme.COAGENT_NIGHT);
    }

    @Test
    public void threeFactoryThemesMatchExactPalettesAndContrast() {
        assertEquals(3, CarDeckTheme.THEME_COUNT);
        assertEquals("经典", CarDeckTheme.THEME_NAMES[CarDeckTheme.THEME_CLASSIC]);
        assertEquals("运动", CarDeckTheme.THEME_NAMES[CarDeckTheme.THEME_SPORT]);
        assertEquals("简约", CarDeckTheme.THEME_NAMES[CarDeckTheme.THEME_SIMPLE]);

        // Classic (0): Linear 135° diagonal, accent #4A86B9 (bright #76A4CA, soft #334A86B9)
        CarDeckTheme.Palette cDay = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, false);
        assertEquals(0xFFE0E6EB, cDay.gradient.colorAt(0));
        assertEquals(0xFFD7D5D6, cDay.gradient.colorAt(1));
        assertEquals(0xFFD2B1B7, cDay.gradient.colorAt(2));
        assertEquals(0xFF4A86B9, cDay.accent);
        assertEquals(0xFF76A4CA, cDay.accentBright);
        assertEquals(0x334A86B9, cDay.accentSoft);
        assertEquals(0x2E000000, cDay.glassTint);
        assertEquals(0x47FFFFFF, cDay.cardStroke);
        assertEquals(0xFFF2F6FC, cDay.textPrimary);
        assertEquals(0xCCE6EDF5, cDay.textSecondary);
        assertEquals(0x59FFFFFF, cDay.carArtStroke);

        CarDeckTheme.Palette cNight = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        assertEquals(0xFF4880B1, cNight.gradient.colorAt(0));
        assertEquals(0xFF2B2728, cNight.gradient.colorAt(1));
        assertEquals(0xFF9C3548, cNight.gradient.colorAt(2));
        assertEquals(0xFF4A86B9, cNight.accent);
        assertEquals(0xFF76A4CA, cNight.accentBright);
        assertEquals(0x334A86B9, cNight.accentSoft);
        assertEquals(0x2E000000, cNight.glassTint);
        assertEquals(0x38FFFFFF, cNight.cardStroke);
        assertEquals(0xFFF4F7FC, cNight.textPrimary);
        assertEquals(0xCCE6EDF5, cNight.textSecondary);
        assertEquals(0x59FFFFFF, cNight.carArtStroke);
        // Same gradient geometry in day and night.
        assertEquals(cDay.gradient.type, cNight.gradient.type);
        assertEquals(cDay.gradient.angleDeg, cNight.gradient.angleDeg, 0.0001f);

        // Sport (1): Radial from bottom-center (0.5, 1.0), accent #B73F0B (bright #F1530F, soft #33B73F0B)
        CarDeckTheme.Palette sDay = CarDeckTheme.palette(CarDeckTheme.THEME_SPORT, false);
        assertEquals(0xFFF2E1D9, sDay.gradient.colorAt(0));
        assertEquals(0xFFE4D1C8, sDay.gradient.colorAt(1));
        assertEquals(0xFFC2C2C2, sDay.gradient.colorAt(2));
        assertEquals(0xFFB73F0B, sDay.accent);
        assertEquals(0xFFF1530F, sDay.accentBright);
        assertEquals(0x33B73F0B, sDay.accentSoft);
        assertEquals(0x2E000000, sDay.glassTint);
        assertEquals(0x47FFFFFF, sDay.cardStroke);
        assertEquals(0xFFF5F7FA, sDay.textPrimary);
        assertEquals(0xCCE6EDF5, sDay.textSecondary);
        assertEquals(0x59FFFFFF, sDay.carArtStroke);

        CarDeckTheme.Palette sNight = CarDeckTheme.palette(CarDeckTheme.THEME_SPORT, true);
        assertEquals(0xFFB9400A, sNight.gradient.colorAt(0));
        assertEquals(0xFF73351A, sNight.gradient.colorAt(1));
        assertEquals(0xFF050505, sNight.gradient.colorAt(2));
        assertEquals(0xFFB73F0B, sNight.accent);
        assertEquals(0xFFF1530F, sNight.accentBright);
        assertEquals(0x33B73F0B, sNight.accentSoft);
        assertEquals(0x2E000000, sNight.glassTint);
        assertEquals(0x38FFFFFF, sNight.cardStroke);
        assertEquals(0xFFF7F4EE, sNight.textPrimary);
        assertEquals(0xCCE6EDF5, sNight.textSecondary);
        assertEquals(0x59FFFFFF, sNight.carArtStroke);
        assertEquals(sDay.gradient.type, sNight.gradient.type);
        assertEquals(sDay.gradient.centerX, sNight.gradient.centerX, 0.0001f);
        assertEquals(sDay.gradient.centerY, sNight.gradient.centerY, 0.0001f);

        // Simple (2): Linear 90° vertical, accent #096683 (bright #0D93BC, soft #33096683)
        CarDeckTheme.Palette pDay = CarDeckTheme.palette(CarDeckTheme.THEME_SIMPLE, false);
        assertEquals(0xFFD9ECF2, pDay.gradient.colorAt(0));
        assertEquals(0xFFC4D5E8, pDay.gradient.colorAt(1));
        assertEquals(0xFFA5BBDF, pDay.gradient.colorAt(2));
        assertEquals(0xFF096683, pDay.accent);
        assertEquals(0xFF0D93BC, pDay.accentBright);
        assertEquals(0x33096683, pDay.accentSoft);
        assertEquals(0x2E000000, pDay.glassTint);
        assertEquals(0x47FFFFFF, pDay.cardStroke);
        assertEquals(0xFFF2F7FA, pDay.textPrimary);
        assertEquals(0xCCE6EDF5, pDay.textSecondary);
        assertEquals(0x59FFFFFF, pDay.carArtStroke);

        CarDeckTheme.Palette pNight = CarDeckTheme.palette(CarDeckTheme.THEME_SIMPLE, true);
        assertEquals(0xFF096784, pNight.gradient.colorAt(0));
        assertEquals(0xFF051930, pNight.gradient.colorAt(1));
        assertEquals(0xFF020B1A, pNight.gradient.colorAt(2));
        assertEquals(0xFF096683, pNight.accent);
        assertEquals(0xFF0D93BC, pNight.accentBright);
        assertEquals(0x33096683, pNight.accentSoft);
        assertEquals(0x2E000000, pNight.glassTint);
        assertEquals(0x38FFFFFF, pNight.cardStroke);
        assertEquals(0xFFF4F7FC, pNight.textPrimary);
        assertEquals(0xCCE6EDF5, pNight.textSecondary);
        assertEquals(0x59FFFFFF, pNight.carArtStroke);
        assertEquals(pDay.gradient.type, pNight.gradient.type);
        assertEquals(pDay.gradient.angleDeg, pNight.gradient.angleDeg, 0.0001f);
    }

    @Test
    public void themeGradientGeometryStopsLuminanceAccentAndShaderCacheContracts() {
        // 1. Gradient types, angles, and radial center match factory WT-Launcher specs.
        ThemeGradient classicNight = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true).gradient;
        ThemeGradient classicDay = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, false).gradient;
        assertEquals(ThemeGradient.Type.LINEAR, classicNight.type);
        assertEquals(135f, classicNight.angleDeg, 0.0001f);
        assertEquals(ThemeGradient.Type.LINEAR, classicDay.type);
        assertEquals(135f, classicDay.angleDeg, 0.0001f);

        ThemeGradient sportNight = CarDeckTheme.palette(CarDeckTheme.THEME_SPORT, true).gradient;
        ThemeGradient sportDay = CarDeckTheme.palette(CarDeckTheme.THEME_SPORT, false).gradient;
        assertEquals(ThemeGradient.Type.RADIAL, sportNight.type);
        assertEquals(0.5f, sportNight.centerX, 0.0001f);
        assertEquals(1.0f, sportNight.centerY, 0.0001f);
        assertEquals(ThemeGradient.Type.RADIAL, sportDay.type);
        assertEquals(0.5f, sportDay.centerX, 0.0001f);
        assertEquals(1.0f, sportDay.centerY, 0.0001f);

        ThemeGradient simpleNight = CarDeckTheme.palette(CarDeckTheme.THEME_SIMPLE, true).gradient;
        ThemeGradient simpleDay = CarDeckTheme.palette(CarDeckTheme.THEME_SIMPLE, false).gradient;
        assertEquals(ThemeGradient.Type.LINEAR, simpleNight.type);
        assertEquals(90f, simpleNight.angleDeg, 0.0001f);
        assertEquals(ThemeGradient.Type.LINEAR, simpleDay.type);
        assertEquals(90f, simpleDay.angleDeg, 0.0001f);

        // 2. Night 3-stop hex values match factory WT-Launcher ground truth verbatim.
        assertEquals(0xFF4880B1, classicNight.colorAt(0));
        assertEquals(0xFF2B2728, classicNight.colorAt(1));
        assertEquals(0xFF9C3548, classicNight.colorAt(2));

        assertEquals(0xFFB9400A, sportNight.colorAt(0));
        assertEquals(0xFF73351A, sportNight.colorAt(1));
        assertEquals(0xFF050505, sportNight.colorAt(2));

        assertEquals(0xFF096784, simpleNight.colorAt(0));
        assertEquals(0xFF051930, simpleNight.colorAt(1));
        assertEquals(0xFF020B1A, simpleNight.colorAt(2));

        // 3. Day 3-stop luminance thresholds + mid-stop >= 0.78 + WCAG contrast >= 7:1 vs #0E141E.
        double darkInkRelLum = relativeLuminance(0xFF0E141E);
        for (int id = 0; id < CarDeckTheme.THEME_COUNT; id++) {
            ThemeGradient dayG = CarDeckTheme.palette(id, false).gradient;
            assertTrue("day stop0 linear lum >= 0.85 for theme " + id,
                    luminance(dayG.colorAt(0)) >= 0.85);
            assertTrue("day stop1 (mid) linear lum >= 0.78 for theme " + id,
                    luminance(dayG.colorAt(1)) >= 0.78);
            assertTrue("day stop2 linear lum >= 0.70 for theme " + id,
                    luminance(dayG.colorAt(2)) >= 0.70);
            for (int s = 0; s < dayG.stopCount(); s++) {
                double rel = relativeLuminance(dayG.colorAt(s));
                double contrast = (rel + 0.05) / (darkInkRelLum + 0.05);
                assertTrue("day stop " + s + " contrast >= 7:1 for theme " + id + " got " + contrast,
                        contrast >= 7.0);
            }
        }

        // 4. Each theme accent equals its own factory dominant color.
        assertEquals(0xFF4A86B9, CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, false).accent);
        assertEquals(0xFF4A86B9, CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true).accent);
        assertEquals(0xFFB73F0B, CarDeckTheme.palette(CarDeckTheme.THEME_SPORT, false).accent);
        assertEquals(0xFFB73F0B, CarDeckTheme.palette(CarDeckTheme.THEME_SPORT, true).accent);
        assertEquals(0xFF096683, CarDeckTheme.palette(CarDeckTheme.THEME_SIMPLE, false).accent);
        assertEquals(0xFF096683, CarDeckTheme.palette(CarDeckTheme.THEME_SIMPLE, true).accent);

        // 5. shader(w, h) caches per dimensions, rebuilds on resize, and invalidates on theme switch.
        CarDeckTheme.clearGradientCaches();
        Shader s1 = classicNight.shader(1920, 720);
        Shader s2 = classicNight.shader(1920, 720);
        assertNotNull(s1);
        assertTrue("classic shader must be LinearGradient", s1 instanceof LinearGradient);
        assertSame("same dimensions must reuse cached Shader instance", s1, s2);

        Shader sResized = classicNight.shader(960, 360);
        assertNotNull(sResized);
        assertNotSame("different dimensions must rebuild Shader", s1, sResized);

        Shader sportShader = sportNight.shader(1920, 720);
        assertTrue("sport shader must be RadialGradient", sportShader instanceof RadialGradient);

        Shader beforeSwitch = classicNight.shader(1920, 720);
        CarDeckTheme.setThemeId(context, CarDeckTheme.THEME_SPORT);
        Shader afterSwitch = classicNight.shader(1920, 720);
        assertNotSame("theme switch must invalidate cached Shader", beforeSwitch, afterSwitch);

        // 6. All gradient stop positions are strictly monotonic, starting at 0f and ending at 1f.
        for (int id = 0; id < CarDeckTheme.THEME_COUNT; id++) {
            for (boolean night : new boolean[]{false, true}) {
                ThemeGradient g = CarDeckTheme.palette(id, night).gradient;
                assertEquals(3, g.stopCount());
                assertEquals(0f, g.positionAt(0), 0.0001f);
                assertEquals(1f, g.positionAt(g.stopCount() - 1), 0.0001f);
                for (int i = 1; i < g.stopCount(); i++) {
                    assertTrue("stops must strictly increase for theme " + id,
                            g.positionAt(i) > g.positionAt(i - 1));
                }
            }
        }
    }

    @Test
    public void threeThemesHaveDistinctDayAndNightHighContrastPalettes() {
        Set<Integer> bgColors = new HashSet<Integer>();
        Set<Integer> accents = new HashSet<Integer>();
        for (int id = 0; id < CarDeckTheme.THEME_COUNT; id++) {
            CarDeckTheme.Palette day = CarDeckTheme.palette(id, false);
            CarDeckTheme.Palette night = CarDeckTheme.palette(id, true);

            assertFalse(day.night);
            assertTrue(night.night);
            assertEquals(id, day.themeId);
            assertEquals(id, night.themeId);

            // Day: light card surfaces + dark ink; Night: dark mid/ambient tone + light ink.
            assertTrue("day bg luminance > 0.78 for theme " + id,
                    luminance(day.gradient.colorAt(0)) > 0.78);
            assertTrue("day text luminance > 0.80 for theme " + id, luminance(day.textPrimary) > 0.80);
            assertTrue("night mid bg luminance < 0.35 for theme " + id,
                    luminance(night.gradient.colorAt(1)) < 0.35);
            assertTrue("night text luminance > 0.80 for theme " + id, luminance(night.textPrimary) > 0.80);

            // Unified monochrome glass tint: black in both day and night (dark backdrop).
            assertEquals(0x000000, night.glassTint & 0xFFFFFF);

            bgColors.add(day.gradient.colorAt(0));
            bgColors.add(night.gradient.colorAt(0));
            accents.add(day.accent);
            assertEquals("accent matches across day/night for theme " + id, day.accent, night.accent);
        }
        assertEquals(6, bgColors.size());
        assertEquals(3, accents.size());
    }

    @Test
    public void autoModeFollowsCoagentHeadlightThemeAndManualOverrides() {
        CarDeckTheme.setThemeId(context, CarDeckTheme.THEME_SPORT);
        CarDeckTheme.setThemeMode(context, CarDeckTheme.MODE_AUTO);

        Settings.System.putString(context.getContentResolver(), CarDeckTheme.KEY_COAGENT_THEME, CarDeckTheme.COAGENT_DAY);
        CarDeckTheme.Palette pDay = CarDeckTheme.current(context);
        assertEquals(CarDeckTheme.THEME_SPORT, pDay.themeId);
        assertFalse(pDay.night);

        Settings.System.putString(context.getContentResolver(), CarDeckTheme.KEY_COAGENT_THEME, CarDeckTheme.COAGENT_NIGHT);
        CarDeckTheme.Palette pNight = CarDeckTheme.current(context);
        assertEquals(CarDeckTheme.THEME_SPORT, pNight.themeId);
        assertTrue(pNight.night);

        CarDeckTheme.setThemeId(context, CarDeckTheme.THEME_SIMPLE);
        CarDeckTheme.setThemeMode(context, CarDeckTheme.MODE_DAY);
        CarDeckTheme.Palette forcedDay = CarDeckTheme.current(context);
        assertEquals(CarDeckTheme.THEME_SIMPLE, forcedDay.themeId);
        assertFalse(forcedDay.night);

        CarDeckTheme.setThemeMode(context, CarDeckTheme.MODE_NIGHT);
        CarDeckTheme.Palette forcedNight = CarDeckTheme.current(context);
        assertEquals(CarDeckTheme.THEME_SIMPLE, forcedNight.themeId);
        assertTrue(forcedNight.night);
    }

    @Test
    public void drivingModeFollowsFactoryThemeProtocolAndAllowsManualOverride() {
        // Factory mapping: 1=经典(0), 2=运动(1), 3=简约(2)
        assertEquals(CarDeckTheme.THEME_CLASSIC, CarDeckTheme.factoryThemeToCarDeckId(1));
        assertEquals(CarDeckTheme.THEME_SPORT, CarDeckTheme.factoryThemeToCarDeckId(2));
        assertEquals(CarDeckTheme.THEME_SIMPLE, CarDeckTheme.factoryThemeToCarDeckId(3));
        assertEquals(-1, CarDeckTheme.factoryThemeToCarDeckId(0));

        CarDeckTheme.setFollowFactoryTheme(context, true);
        assertTrue(CarDeckTheme.isFollowFactoryTheme(context));

        Settings.System.putInt(context.getContentResolver(), CarDeckTheme.KEY_HU_THEME, 2);
        assertEquals(CarDeckTheme.THEME_SPORT, CarDeckTheme.getThemeId(context));

        Settings.System.putInt(context.getContentResolver(), CarDeckTheme.KEY_HU_THEME, 3);
        assertEquals(CarDeckTheme.THEME_SIMPLE, CarDeckTheme.getThemeId(context));

        // Secondary factory monitor key also works when HU_THEME is unset
        Settings.System.putInt(context.getContentResolver(), CarDeckTheme.KEY_HU_THEME, 0);
        Settings.System.putInt(context.getContentResolver(), CarDeckTheme.KEY_THEME_MONITOR, 2);
        assertEquals(CarDeckTheme.THEME_SPORT, CarDeckTheme.getThemeId(context));

        // Manual override disables follow-factory and locks the chosen theme
        CarDeckTheme.setThemeId(context, CarDeckTheme.THEME_CLASSIC);
        assertFalse(CarDeckTheme.isFollowFactoryTheme(context));
        assertEquals(CarDeckTheme.THEME_CLASSIC, CarDeckTheme.getThemeId(context));

        // Re-enabling follow-factory immediately picks up factory driving mode again
        CarDeckTheme.setFollowFactoryTheme(context, true);
        assertEquals(CarDeckTheme.THEME_SPORT, CarDeckTheme.getThemeId(context));

        // Clean up factory keys so other tests stay isolated
        Settings.System.putInt(context.getContentResolver(), CarDeckTheme.KEY_HU_THEME, 0);
        Settings.System.putInt(context.getContentResolver(), CarDeckTheme.KEY_THEME_MONITOR, 0);
    }

    @Test
    public void drivingModeWithoutAThemeLandsOnClassicFromEitherSide() {
        assertEquals(CarDeckTheme.THEME_CLASSIC,
                CarDeckTheme.followedThemeId(4, 2, 0, CarDeckTheme.THEME_SPORT));
        assertEquals(CarDeckTheme.THEME_CLASSIC,
                CarDeckTheme.followedThemeId(2, 4, 0, CarDeckTheme.THEME_CLASSIC));
        assertEquals(CarDeckTheme.THEME_SPORT,
                CarDeckTheme.followedThemeId(2, 0, 0, CarDeckTheme.THEME_CLASSIC));
        assertTrue(CarDeckTheme.isUnmappedDrivingMode(4));
        assertFalse(CarDeckTheme.isUnmappedDrivingMode(2));
        assertFalse(CarDeckTheme.isUnmappedDrivingMode(0));
    }

    @Test
    public void glassSurfaceEnforcesAlphaStrokeNoiseAndLazyInit() {
        GlassSurface.resetNoiseCacheForTest();

        assertEquals(0.18f, GlassSurface.ALPHA_CARD, 0.0001f);
        assertEquals(0.24f, GlassSurface.ALPHA_HUD, 0.0001f);
        assertEquals(0f, GlassSurface.BASE_CARD_ALPHA_DAY, 0.0001f);
        assertEquals(0f, GlassSurface.BASE_CARD_ALPHA_NIGHT, 0.0001f);
        assertEquals(0.82f, GlassSurface.BASE_OVERLAY_ALPHA_NIGHT, 0.0001f);
        assertEquals(0.84f, GlassSurface.BASE_OVERLAY_ALPHA_DAY, 0.0001f);
        assertEquals(0.93f, GlassSurface.SHADE_ALPHA_DAY, 0.0001f);
        assertEquals(0.90f, GlassSurface.SHADE_ALPHA_NIGHT, 0.0001f);
        assertEquals(0.20f, GlassSurface.CARD_TOP_ALPHA_DAY, 0.0001f);
        assertEquals(0.10f, GlassSurface.CARD_BOTTOM_ALPHA_DAY, 0.0001f);
        assertEquals(0.26f, GlassSurface.CARD_TOP_ALPHA_NIGHT, 0.0001f);
        assertEquals(0.12f, GlassSurface.CARD_BOTTOM_ALPHA_NIGHT, 0.0001f);
        assertEquals(0.34f, GlassSurface.HIGHLIGHT_TOP_ALPHA_DAY, 0.0001f);
        assertEquals(0.35f, GlassSurface.HIGHLIGHT_TOP_ALPHA_NIGHT, 0.0001f);

        for (int id = 0; id < CarDeckTheme.THEME_COUNT; id++) {
            for (boolean night : new boolean[]{false, true}) {
                CarDeckTheme.Palette p = CarDeckTheme.palette(id, night);
                GlassSurface card = GlassSurface.forCard(p, GlassSurface.RADIUS_LARGE_CARD);
                GlassSurface hud = GlassSurface.forHud(p, GlassSurface.RADIUS_SMALL_HUD);

                assertEquals(0.18f, card.getEffectiveAlpha(), 0.0001f);
                assertEquals(0.24f, hud.getEffectiveAlpha(), 0.0001f);
                assertEquals(0f, card.getBaseAlpha(), 0.0001f);
                assertEquals(night ? 0.26f : 0.20f, card.getFillTopAlpha(), 0.0001f);
                assertEquals(night ? 0.12f : 0.10f, card.getFillBottomAlpha(), 0.0001f);
                assertEquals(night ? 0.35f : 0.34f, card.getHighlightTopAlpha(), 0.0001f);
                assertEquals(0x000000, card.getTintColor() & 0xFFFFFF);
                assertEquals(0x000000, hud.getTintColor() & 0xFFFFFF);
                assertEquals(night ? 0xFF000000 : 0xFFFFFFFF, hud.getBaseColor());
                assertEquals(night ? 0.82f : 0.84f, hud.getBaseAlpha(), 0.0001f);

                // Neutral light rim. Accent lives on selected controls, not the card frame.
                assertTrue("gradient stroke enabled", card.hasGradientStroke());
                assertEquals(0xFFFFFF, card.getStrokeColor() & 0xFFFFFF);
                assertEquals((night ? 0x38 : 0x47) / 255f, card.getStrokeAlpha(), 0.005f);
                assertEquals(0f, card.getStrokeEndAlpha(), 0.0001f);
                assertTrue("stroke width <= 1 px", card.getStrokeWidthPx() <= 1f);
                assertTrue("noise alpha in [0.03, 0.06]",
                        card.getNoiseAlpha() >= 0.03f && card.getNoiseAlpha() <= 0.06f);
            }
        }

        // Lazy init: constructing GlassSurface must NOT allocate the noise bitmap/shader yet.
        assertFalse("noise bitmap must not be allocated in constructor",
                GlassSurface.isNoiseInitializedForTest());

        GlassSurface card = GlassSurface.forCard(CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, false), 20);
        card.setBounds(0, 0, 200, 120);
        Bitmap bmp = Bitmap.createBitmap(200, 120, Bitmap.Config.ARGB_8888);
        card.draw(new Canvas(bmp));
        assertTrue("noise bitmap should initialize lazily on first draw()",
                GlassSurface.isNoiseInitializedForTest());
        assertTrue("card fill must use vertical LinearGradient shader",
                card.getFillShaderForTest() instanceof LinearGradient);
        assertTrue("border stroke must use LinearGradient shader",
                card.getStrokeShaderForTest() instanceof LinearGradient);

        // Live theme switch updates stroke, tint, card gradient, and overlay base in place.
        CarDeckTheme.Palette night = CarDeckTheme.palette(CarDeckTheme.THEME_SPORT, true);
        card.applyTheme(night);
        assertEquals(night.glassTint, card.getTintColor());
        assertEquals(night.cardStroke, card.getStrokeColor());
        assertEquals(0f, card.getBaseAlpha(), 0.0001f);
        assertEquals(0.26f, card.getFillTopAlpha(), 0.0001f);

        GlassSurface overlay = GlassSurface.forOverlay(CarDeckTheme.palette(CarDeckTheme.THEME_SIMPLE, false), 20);
        assertEquals(0xFFFFFFFF, overlay.getBaseColor());
        assertEquals(0.84f, overlay.getBaseAlpha(), 0.0001f);
        overlay.applyTheme(night);
        assertEquals(0xFF000000, overlay.getBaseColor());
        assertEquals(0.82f, overlay.getBaseAlpha(), 0.0001f);

        // Inset pills (used by shade volume/brightness strips) must use a vertical-only LinearGradient
        // fill with zero asymmetric horizontal dome/bounce shaders in both day and night modes.
        for (boolean isNight : new boolean[]{false, true}) {
            CarDeckTheme.Palette p = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, isNight);
            GlassSurface inset = GlassSurface.forInset(p, 44f);
            inset.setBounds(0, 0, 760, 88);
            Bitmap insetBmp = Bitmap.createBitmap(760, 88, Bitmap.Config.ARGB_8888);
            inset.draw(new Canvas(insetBmp));
            assertTrue("inset pill fill must use vertical LinearGradient (night=" + isNight + ")",
                    inset.getFillShaderForTest() instanceof LinearGradient);
            assertTrue("inset pill must have positive top fill alpha (night=" + isNight + ")",
                    inset.getFillTopAlpha() > 0f);
            assertTrue("inset pill must have positive bottom fill alpha (night=" + isNight + ")",
                    inset.getFillBottomAlpha() > 0f);
            assertTrue("inset pill must omit asymmetric dome shader (night=" + isNight + ")",
                    inset.getDomeShaderForTest() == null);
            assertTrue("inset pill must omit asymmetric bounce shader (night=" + isNight + ")",
                    inset.getBounceShaderForTest() == null);
            insetBmp.recycle();
        }
    }

    @Test
    public void wallpaperViewDrawsAllThemesDayAndNightWithoutCrash() {
        WallpaperView wallpaper = new WallpaperView(context);
        wallpaper.measure(
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY));
        wallpaper.layout(0, 0, 1920, 720);
        Bitmap bmp = Bitmap.createBitmap(64, 24, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);

        for (int id = 0; id < CarDeckTheme.THEME_COUNT; id++) {
            CarDeckTheme.Palette day = CarDeckTheme.palette(id, false);
            wallpaper.applyTheme(day);
            assertEquals(day, wallpaper.getAppliedPaletteForTest());
            wallpaper.draw(canvas);

            CarDeckTheme.Palette night = CarDeckTheme.palette(id, true);
            wallpaper.applyTheme(night);
            assertEquals(night, wallpaper.getAppliedPaletteForTest());
            wallpaper.draw(canvas);
        }
        wallpaper.release();
    }

    @Test
    public void widgetsPageVerticalMarginsAndPhoneCardCentering() {
        // Desktop 1920x720: reserved status top=60 (above top-edge borderless status bar 0..52),
        // row1 h=342 (60..402), gap=20, row2 h=270 (422..692), nav h=632 (60..692), bottom=28.
        WidgetsPage page = new WidgetsPage(context);
        page.measure(
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY));
        page.layout(0, 0, 1920, 720);
        assertEquals(6, page.getChildCount());
        int statusBottom = HomeMetrics.CLUSTER_TOP
                + HomeMetrics.CLUSTER_HEIGHT;
        assertEquals(0, HomeMetrics.CLUSTER_TOP);
        // Row 1 cards: TIRE(0), WEATHER(1)
        int[] row1 = {0, 1};
        for (int idx : row1) {
            View c = page.getChildAt(idx);
            assertEquals("row1 top=" + idx, 60, c.getTop());
            assertTrue("row1 below status bar=" + idx, c.getTop() >= statusBottom);
            assertEquals("row1 height=" + idx, 342, c.getHeight());
        }
        // Nav(2): full height 632
        View nav = page.getChildAt(2);
        assertEquals(60, nav.getTop());
        assertTrue("nav below status bar", nav.getTop() >= statusBottom);
        assertEquals(632, nav.getHeight());
        assertEquals(692, nav.getBottom());
        // Row 2 cards: AC(3), MEDIA(4), PHONE(5)
        int[] row2 = {3, 4, 5};
        for (int idx : row2) {
            View c = page.getChildAt(idx);
            assertEquals("row2 top=" + idx, 422, c.getTop());
            assertEquals("row2 height=" + idx, 270, c.getHeight());
            assertEquals("row2 bottom=" + idx, 692, c.getBottom());
        }

        // Top-edge status bar geometry sits at y=0 and widgets start at STATUS_BAR_RESERVED_HEIGHT.
        assertEquals(60, HomeMetrics.STATUS_BAR_RESERVED_HEIGHT);
        assertTrue(HomeMetrics.STATUS_BAR_RESERVED_HEIGHT >= statusBottom);

        // PhoneCard icon must be centered horizontally & vertically within its slot.
        PhoneCard phoneCard = (PhoneCard) page.getChildAt(5);
        FrameLayout iconSlot = (FrameLayout) phoneCard.getChildAt(0);
        PhoneLinkIconView icon = (PhoneLinkIconView) iconSlot.getChildAt(0);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) icon.getLayoutParams();
        assertEquals(Gravity.CENTER, lp.gravity);
        int slotCenterX = iconSlot.getWidth() / 2;
        int slotCenterY = iconSlot.getHeight() / 2;
        int iconCenterX = (icon.getLeft() + icon.getRight()) / 2;
        int iconCenterY = (icon.getTop() + icon.getBottom()) / 2;
        assertTrue("phone icon horizontally centered: slot=" + slotCenterX + " icon=" + iconCenterX,
                Math.abs(slotCenterX - iconCenterX) <= 1);
        assertTrue("phone icon vertically centered: slot=" + slotCenterY + " icon=" + iconCenterY,
                Math.abs(slotCenterY - iconCenterY) <= 1);
    }

    @Test
    public void phonePanelBuildsOnDemandAndRetainsRowsForRepeatedTheme() {
        PhoneCard card = new PhoneCard(context);
        com.android.systemui.launcher.home.PhoneConnectedPanel panel =
                ReflectionHelpers.getField(card, "mPanel");
        FrameLayout middle = ReflectionHelpers.getField(panel, "mMiddle");
        android.widget.TextView button = ReflectionHelpers.getField(card, "mButton");
        android.graphics.drawable.Drawable background = button.getBackground();
        CarDeckTheme.Palette initial = ReflectionHelpers.getField(card, "mPalette");

        assertEquals("Hidden panel must not build Wi-Fi rows during desktop construction",
                0, middle.getChildCount());
        card.applyTheme(initial);
        assertSame(background, button.getBackground());

        card.onBtLinked(true);
        assertEquals(View.VISIBLE, panel.getVisibility());
        assertEquals(1, middle.getChildCount());
        View rows = middle.getChildAt(0);
        card.applyTheme(initial);
        assertSame("Repeated theme propagation must preserve existing rows",
                rows, middle.getChildAt(0));

        card.onBtLinked(false);
        CarDeckTheme.Palette changed = CarDeckTheme.palette(CarDeckTheme.THEME_SIMPLE, false);
        card.applyTheme(changed);
        assertSame("Theme changes leave hidden rows for the next refresh",
                rows, middle.getChildAt(0));
        card.onBtLinked(true);
        assertNotSame(rows, middle.getChildAt(0));
        assertSame(changed, ReflectionHelpers.getField(panel, "mPalette"));
        android.widget.TextView connect = ReflectionHelpers.getField(panel, "mConnect");
        connect.performClick();
        View connecting = ReflectionHelpers.getField(card, "mConnecting");
        assertEquals(View.VISIBLE, connecting.getVisibility());
        card.onConnectResult(false, "test failure");
        assertEquals(View.GONE, connecting.getVisibility());
        assertEquals(View.VISIBLE, panel.getVisibility());
    }

    @Test
    public void widgetIconsReuseGlassOnlyForControlsWithBackgrounds() {
        WidgetsPage page = new WidgetsPage(context);
        View favorite = ReflectionHelpers.getField(page, "mMediaFavorite");
        View play = ReflectionHelpers.getField(page, "mMediaPlay");
        Object normal = ReflectionHelpers.getField(play, "mNormalOrb");
        Object pressed = ReflectionHelpers.getField(play, "mPressedOrb");
        CarDeckTheme.Palette initial = ReflectionHelpers.getField(page, "mPalette");
        assertNull(ReflectionHelpers.getField(favorite, "mNormalOrb"));
        assertNull(ReflectionHelpers.getField(favorite, "mPressedOrb"));
        assertNotNull(normal);
        assertNotNull(pressed);
        page.applyTheme(initial);
        assertSame(normal, ReflectionHelpers.getField(play, "mNormalOrb"));
        assertSame(pressed, ReflectionHelpers.getField(play, "mPressedOrb"));

        CarDeckTheme.Palette changed = CarDeckTheme.palette(CarDeckTheme.THEME_SIMPLE, false);
        page.applyTheme(changed);
        assertNotSame(normal, ReflectionHelpers.getField(play, "mNormalOrb"));
        assertNotSame(pressed, ReflectionHelpers.getField(play, "mPressedOrb"));
        assertNull(ReflectionHelpers.getField(favorite, "mNormalOrb"));
        assertNull(ReflectionHelpers.getField(favorite, "mPressedOrb"));
    }

    @Test
    public void carOutlineViewFollowsDayAndNightArtStroke() {
        CarOutlineView car = new CarOutlineView(context);
        CarDeckTheme.Palette day = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, false);
        car.applyTheme(day);
        assertEquals(0x59FFFFFF, car.getArtStrokeColor());

        CarDeckTheme.Palette night = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        car.applyTheme(night);
        assertEquals(0x59FFFFFF, car.getArtStrokeColor());
    }

    @Test
    public void carOutlineUsesReferenceArtworkForEachThemeAndPreservesWheelStates() {
        CarOutlineView car = new CarOutlineView(context);
        car.setTireState(CarOutlineView.WHEEL_FL, CarOutlineView.STATE_ALARM);
        int[] resources = {R.drawable.tpms_car_classic_reference,
                R.drawable.tpms_car_sport_reference, R.drawable.tpms_car_simple_reference};
        RectF[] bounds = new RectF[CarDeckTheme.THEME_COUNT];
        for (int theme = 0; theme < CarDeckTheme.THEME_COUNT; theme++) {
            car.applyTheme(CarDeckTheme.palette(theme, false));
            int resource = ReflectionHelpers.getField(car, "mArtResource");
            assertEquals(resources[theme], resource);
            RectF artwork = ReflectionHelpers.getField(car, "mArtworkBounds");
            bounds[theme] = new RectF(artwork);
            android.graphics.Rect source = ReflectionHelpers.getField(car, "mSourceRegion");
            assertEquals("reference aspect ratio", (float) source.width() / source.height(),
                    artwork.width() / artwork.height(), 0.001f);
            assertTrue(artwork.width() <= 360f);
            assertTrue(artwork.height() <= 160f);
            assertEquals(CarOutlineView.STATE_ALARM, car.getTireState(CarOutlineView.WHEEL_FL));
        }
        assertFalse(bounds[0].equals(bounds[1]));
        assertFalse(bounds[1].equals(bounds[2]));
        assertFalse(bounds[0].equals(bounds[2]));
        car.applyTheme(CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true));
        RectF restored = ReflectionHelpers.getField(car, "mArtworkBounds");
        assertEquals(bounds[CarDeckTheme.THEME_CLASSIC], restored);
    }

    @Test
    public void backdropBlurSmoothsHighFrequencyPatternAndRendersInGlassSurface() {
        BackdropBlur.clearForTest();

        // High-frequency checkerboard pattern: alternating pure black and pure white.
        int w = 48;
        int h = 24;
        Bitmap checker = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                checker.setPixel(x, y, ((x + y) & 1) == 0 ? Color.WHITE : Color.BLACK);
            }
        }
        BackdropBlur.stackBlurInPlace(checker, 5);
        int center = checker.getPixel(w / 2, h / 2);
        int lum = Color.red(center);
        assertTrue("checkerboard blur should converge toward mid-gray, got " + lum,
                lum > 90 && lum < 165);

        // Edge-case tiny bitmaps must not crash.
        Bitmap tiny = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        BackdropBlur.stackBlurInPlace(tiny, 8);

        // Procedural wallpaper blur populates shared BackdropBlur cache and GlassSurface draws cleanly.
        CarDeckTheme.Palette day = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, false);
        assertTrue(BackdropBlur.updateFromProcedural(day, 1920, 720));
        assertTrue(BackdropBlur.getBitmap() != null);
        assertEquals(BackdropBlur.BLUR_WIDTH, BackdropBlur.getBitmap().getWidth());
        assertEquals(BackdropBlur.BLUR_HEIGHT, BackdropBlur.getBitmap().getHeight());

        GlassSurface card = GlassSurface.forCard(day, GlassSurface.RADIUS_LARGE_CARD);
        card.setBounds(0, 0, 240, 120);
        Bitmap target = Bitmap.createBitmap(240, 120, Bitmap.Config.ARGB_8888);
        card.draw(new Canvas(target));
        assertTrue("card must bind blurred BitmapShader when BackdropBlur is active",
                card.getBackdropShaderForTest() instanceof android.graphics.BitmapShader);

        // Frosted backdrop mode on WallpaperView renders cleanly for both day and night.
        WallpaperView wv = new WallpaperView(context);
        wv.setFrostedBackdrop(true);
        assertTrue(wv.isFrostedBackdrop());
        wv.measure(
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY));
        wv.layout(0, 0, 1920, 720);
        Bitmap wb = Bitmap.createBitmap(64, 24, Bitmap.Config.ARGB_8888);
        wv.draw(new Canvas(wb));
        wv.release();
        BackdropBlur.clearForTest();
    }

    @Test
    public void glassSurfaceRimLightGrammarMatchesReferenceSpec() {
        CarDeckTheme.Palette night = CarDeckTheme.palette(CarDeckTheme.THEME_SPORT, true);
        CarDeckTheme.Palette day = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, false);
        Bitmap bmp = Bitmap.createBitmap(317, 306, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);

        // 1) Night card: specular rim tinted by the theme accent, 2 px border, dim corners, neutral fill.
        GlassSurface nightCard = GlassSurface.forCard(night, GlassSurface.RADIUS_LARGE_CARD);
        nightCard.setBounds(0, 0, 317, 306);
        nightCard.draw(canvas);
        assertEquals(2.0f, nightCard.getVisualStrokeWidthPxForTest(), 0.01f);
        assertEquals(night.accentBright & 0x00FFFFFF, nightCard.getRimSweepPeakRgbForTest());
        assertTrue("rim highlight must be the theme accent, never neutral white",
                nightCard.getRimSweepPeakRgbForTest() != 0xE8ECF3);
        assertTrue("night rim sweep shader must be LinearGradient",
                nightCard.getRimSweepShaderForTest() instanceof LinearGradient);
        assertTrue("night card must not draw secondary bottom container rim",
                nightCard.getBottomRimSweepShaderForTest() == null);
        assertTrue("corners must be far dimmer than peak",
                nightCard.getRimSweepCornerAlphaForTest() < nightCard.getRimSweepPeakAlphaForTest() / 4);
        // Side alpha (0.20..0.30) > bottom alpha (0.08..0.12)
        int sideA = Color.alpha(nightCard.getStrokeColorAtStopForTest(1));
        int botA = Color.alpha(nightCard.getStrokeColorAtStopForTest(2));
        assertTrue("side alpha in [0.20, 0.30]", sideA >= 51 && sideA <= 77);
        assertTrue("bottom alpha in [0.08, 0.12]", botA >= 20 && botA <= 34);

        // 2) Day card: accent-tinted specular (lighter than night), brighter peak, smoked dark body.
        GlassSurface dayCard = GlassSurface.forCard(day, GlassSurface.RADIUS_LARGE_CARD);
        dayCard.setBounds(0, 0, 317, 306);
        dayCard.draw(canvas);
        assertEquals(day.accentBright & 0x00FFFFFF, dayCard.getRimSweepPeakRgbForTest());
        assertTrue("day rim must be noticeably brighter than night rim",
                dayCard.getRimSweepPeakAlphaForTest() > nightCard.getRimSweepPeakAlphaForTest());
        int dayMidFill = dayCard.getFillColorAtStopForTest(1);
        assertTrue("day card body must remain smoked dark glass (not white)",
                Color.red(dayMidFill) < 64 && Color.alpha(dayMidFill) >= 178 && Color.alpha(dayMidFill) <= 217);

        // 3) Outer container (OVERLAY): stronger rim than card + bottom rim sweep.
        GlassSurface overlay = GlassSurface.forOverlay(day, GlassSurface.RADIUS_DIALOG);
        overlay.setBounds(0, 0, 317, 306);
        overlay.draw(canvas);
        assertTrue("outer container top rim must be stronger than card",
                overlay.getRimSweepPeakAlphaForTest() > dayCard.getRimSweepPeakAlphaForTest());
        assertTrue("outer container must draw secondary bottom rim sweep",
                overlay.getBottomRimSweepShaderForTest() instanceof LinearGradient);

        // 4) Dual-layer inner tile / inset: 1 px subtle perimeter + 1 px top highlight + brighter fill than card.
        GlassSurface innerTile = GlassSurface.forTile(night, false, false, 16f);
        innerTile.setBounds(0, 0, 140, 120);
        innerTile.draw(canvas);
        assertEquals(1.0f, innerTile.getVisualStrokeWidthPxForTest(), 0.01f);
        assertEquals(1.0f, innerTile.getRimSweepStrokeWidthPxForTest(), 0.01f);
        assertTrue("inner tile fill must be brighter than outer card fill",
                Color.red(innerTile.getFillColorAtStopForTest(1))
                        > Color.red(nightCard.getFillColorAtStopForTest(1)));

        // 5) Active tile: solid accent fill, 1 px light hairline, accent top sweep, bottom glow.
        GlassSurface activeTile = GlassSurface.forTile(night, true, false, 16f);
        activeTile.setBounds(0, 0, 140, 120);
        activeTile.draw(canvas);
        assertEquals(1.0f, activeTile.getVisualStrokeWidthPxForTest(), 0.01f);
        assertEquals(night.accentBright & 0x00FFFFFF, activeTile.getFillColorAtStopForTest(0) & 0x00FFFFFF);
        assertEquals(0xFF, Color.alpha(activeTile.getFillColorAtStopForTest(0)));
        assertEquals(night.accentBright & 0x00FFFFFF, activeTile.getRimSweepPeakRgbForTest());
        assertTrue("active tile must draw the bottom half-disc glow",
                activeTile.getSemiGlowShaderForTest() instanceof android.graphics.RadialGradient);
        assertNull("border-hugging inner glow must stay removed",
                activeTile.getInnerGlowShaderForTest());
        assertEquals(0x73, Color.alpha(activeTile.getStrokeColorAtStopForTest(0)));
        assertEquals(0x40, Color.alpha(activeTile.getStrokeColorAtStopForTest(1)));
        assertEquals(0x26, Color.alpha(activeTile.getStrokeColorAtStopForTest(2)));

        bmp.recycle();
    }

    private static double luminance(int color) {        double r = Color.red(color) / 255.0;
        double g = Color.green(color) / 255.0;
        double b = Color.blue(color) / 255.0;
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    /** WCAG 2.1 sRGB relative luminance (equivalent to API 26 {@code Color.luminance(int)}). */
    private static double relativeLuminance(int color) {
        double r = srgbChannel(Color.red(color) / 255.0);
        double g = srgbChannel(Color.green(color) / 255.0);
        double b = srgbChannel(Color.blue(color) / 255.0);
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    private static double srgbChannel(double c) {
        return c <= 0.03928 ? (c / 12.92) : Math.pow((c + 0.055) / 1.055, 2.4);
    }
}
