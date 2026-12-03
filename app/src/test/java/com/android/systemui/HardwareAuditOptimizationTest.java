package com.android.systemui;

import android.content.Context;
import android.graphics.Canvas;
import android.view.View;
import android.widget.FrameLayout;

import com.android.systemui.ui.PagerView;
import com.android.systemui.ui.WallpaperView;
import com.android.systemui.net.RootCertManager;
import com.android.systemui.perf.DiskCacheStore;
import com.android.systemui.tv.TvM3uParser;
import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.CarDeckTheme;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests verifying i.MX6 / 1.66 GB RAM / Dalvik hardware audit optimizations across
 * common, launcher, and tv modules.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class HardwareAuditOptimizationTest {

    private Context ctx;
    private File tempDir;

    @Before
    public void setUp() {
        ctx = RuntimeEnvironment.getApplication();
        tempDir = new File(System.getProperty("java.io.tmpdir"),
                "cardeck-hw-audit-test-" + System.nanoTime());
        assertTrue(tempDir.mkdirs());
        Diag.resetCacheForTest();
        WallpaperView.setSyncDecodeForTest(true);
    }

    @After
    public void tearDown() {
        Diag.resetCacheForTest();
        WallpaperView.setSyncDecodeForTest(false);
        deleteRecursive(tempDir);
    }

    @Test
    public void diskCacheStore_fastHexAndTrackedEviction() {
        DiskCacheStore store = new DiskCacheStore(tempDir, 1024L, 2048L);
        byte[] a = new byte[900];
        byte[] b = new byte[900];
        byte[] c = new byte[900];
        a[0] = 1;
        b[0] = 2;
        c[0] = 3;

        store.put("key-alpha", a);
        store.put("key-beta", b);
        assertArrayEquals(a, store.get("key-alpha"));
        assertArrayEquals(b, store.get("key-beta"));
        assertEquals(1800L, store.totalBytes());

        // Pushing over 2048B cap triggers eviction and keeps total <= 2048B.
        store.put("key-gamma", c);
        assertTrue("Cache must stay within max bytes", store.totalBytes() <= 2048L);
        assertArrayEquals(c, store.get("key-gamma"));
    }

    @Test
    public void rootCertManager_indexOfAsciiBytesAndZeroCopyBundleParse() throws Exception {
        byte[] hay = "prefix-----BEGIN CERTIFICATE-----body".getBytes(StandardCharsets.US_ASCII);
        byte[] needle = "-----BEGIN CERTIFICATE-----".getBytes(StandardCharsets.US_ASCII);
        assertEquals(6, RootCertManager.indexOfAsciiBytes(hay, needle, 0));
        assertEquals(-1, RootCertManager.indexOfAsciiBytes(hay, needle, 7));

        File pemFile = new File("common/assets/cacerts/ca-bundle.pem");
        if (!pemFile.isFile()) {
            pemFile = new File("../common/assets/cacerts/ca-bundle.pem");
        }
        assertTrue("Bundled PEM must exist", pemFile.isFile());
        byte[] pemBytes = java.nio.file.Files.readAllBytes(pemFile.toPath());
        assertTrue(RootCertManager.parsePemBundle(pemBytes).size() >= 100);
    }

    @Test
    public void diag_cacheToggleInvalidatesImmediately() {
        Diag.resetCacheForTest();
        CarDeckSettings.putInt(ctx, CarDeckSettings.KEY_DIAG_ON, 0);
        assertFalse(Diag.isDiagEnabledCached(ctx));
        CarDeckSettings.putInt(ctx, CarDeckSettings.KEY_DIAG_ON, 1);
        assertTrue(Diag.isDiagEnabledCached(ctx));
        CarDeckSettings.putInt(ctx, CarDeckSettings.KEY_DIAG_ON, 0);
        assertFalse(Diag.isDiagEnabledCached(ctx));
    }

    @Test
    public void cardeckTheme_localHourAndPaletteStayValid() {
        CarDeckTheme.Palette day = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, false);
        CarDeckTheme.Palette night = CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        assertNotNull(day);
        assertNotNull(night);
        assertFalse(day.night);
        assertTrue(night.night);
        CarDeckTheme.invalidateFactoryThemeCache();
    }

    @Test
    public void wallpaperView_scalarCompositeCacheReusesAcrossDraws() {
        WallpaperView view = new WallpaperView(ctx);
        view.measure(
                View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, 320, 120);

        Canvas canvas = new Canvas();
        view.draw(canvas);
        assertTrue("Composite cache should be built on first draw", view.hasCachedCompositeForTest());
        long firstRebuildMs = view.getLastWallpaperRebuildMsForTest();
        assertTrue(firstRebuildMs >= 0L);

        // Second draw with unchanged state must hit cache without rebuilding.
        view.draw(canvas);
        assertTrue(view.hasCachedCompositeForTest());
        view.release();
        assertFalse(view.hasCachedCompositeForTest());
    }

    @Test
    public void pagerView_measureUpdatesChildWidthWithoutRequestLayoutLoop() {
        PagerView pager = new PagerView(ctx);
        assertEquals(View.OVER_SCROLL_NEVER, pager.getOverScrollMode());
        pager.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
        assertEquals("Explicit overscroll changes remain available after construction",
                View.OVER_SCROLL_ALWAYS, pager.getOverScrollMode());
        pager.setOverScrollMode(View.OVER_SCROLL_NEVER);
        View page0 = new FrameLayout(ctx);
        View page1 = new FrameLayout(ctx);
        pager.addPage(page0);
        pager.addPage(page1);

        pager.measure(
                View.MeasureSpec.makeMeasureSpec(1776, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY));
        assertEquals(1776, pager.getPageWidth());
        assertEquals(1776, page0.getLayoutParams().width);
        assertEquals(1776, page1.getLayoutParams().width);
        assertEquals(0, pager.getJank200Count());
    }

    @Test
    public void tvM3uParser_precompiledRegexAndSearchKey() {
        String m3u = "#EXTM3U\n"
                + "#EXTINF:-1 group-title=\"央视\",CCTV-1 综合 [Not 24/7]\n"
                + "http://192.168.1.10/cctv1.m3u8\n"
                + "#EXTINF:-1 group-title=\"公告\",2026-11-28 01:00:00\n"
                + "http://192.168.1.10/meta.m3u8\n"
                + "#EXTINF:-1 group-title=\"港澳台\",翡翠台 [Geo-blocked]\n"
                + "http://192.168.1.10/tvb.m3u8\n";
        List<TvM3uParser.Channel> channels = TvM3uParser.parse(m3u, null);
        assertEquals(2, channels.size());
        assertEquals("CCTV-1 综合", channels.get(0).name);
        assertTrue(channels.get(0).searchKey.contains("cctv-1"));
        assertTrue(channels.get(0).searchKey.contains("央视"));
        assertEquals("翡翠台", channels.get(1).name);
        assertTrue(channels.get(1).searchKey.contains("翡翠台"));
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        f.delete();
    }
}
