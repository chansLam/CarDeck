package com.android.systemui.softsettings;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.provider.Settings;
import android.view.View;

import com.android.systemui.carplay.AirPlayPersistence;
import com.android.systemui.car.CarTypeProvider;
import com.android.systemui.carplay.CarPlayConnectService;
import com.android.systemui.carplay.CarPlayCore;
import com.android.systemui.carplay.CarPlayDiagnostics;
import com.android.systemui.carplay.CarPlayDock;
import com.android.systemui.carplay.DiagnosticExportStore;
import com.android.systemui.carplay.connect.DiagnosticDownloadServer;
import com.android.systemui.carplay.connect.DiagnosticDownloadServerKt;
import com.android.systemui.carplay.connect.DiagnosticHttpReply;
import com.android.systemui.carplay.connect.QrCode;
import com.android.systemui.launcher.home.PhoneLinkSource;
import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.HomeMetrics;
import com.android.systemui.ui.WallpaperView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests covering the new 4-tab Settings center logic:
 * <ul>
 *   <li>Dynamic grid layout computation across all 4/5/6 x 2/3/4 combinations & factory 5x2 invariance</li>
 *   <li>Icon map parsing / formatting / round-trip / malformed entry resilience</li>
 *   <li>Per-theme background source normalization, path resolution, and WallpaperView bitmap fallback</li>
 *   <li>Desktop visible / hidden / saved-order merge</li>
 *   <li>OnlineGallery URL builders & JSON parsers (items & update)</li>
 *   <li>CarPlay auto-connect flags & wire mode label resolution</li>
 *   <li>Theme mode label rename ("环境光") & DesktopPreviewView rendering</li>
 * </ul>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class SettingsCenterTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        HomeMetrics.resetDefaults();
    }

    @After
    public void tearDown() {
        HomeMetrics.resetDefaults();
    }

    @Test
    public void dynamicGridFitsAllRowColCombosAndPreservesFactory5x2() {
        // Default 5x2 must match factory constants verbatim.
        HomeMetrics.GridLayout def = HomeMetrics.computeGrid(5, 2);
        assertEquals(HomeMetrics.COLUMNS, def.columns);
        assertEquals(HomeMetrics.ROWS, def.rows);
        assertEquals(HomeMetrics.CELL_WIDTH, def.cellWidth);
        assertEquals(HomeMetrics.CELL_HEIGHT, def.cellHeight);
        assertEquals(HomeMetrics.CELL_MARGIN_LEFT, def.marginLeft);
        assertEquals(HomeMetrics.CELL_MARGIN_RIGHT, def.marginRight);
        assertEquals(HomeMetrics.CELL_MARGIN_TOP, def.marginTop);
        assertEquals(10, def.pageCapacity());

        // Every supported (cols, rows) in {4,5,6} x {2,3,4} stays within 1920x720 bounds and 1776 rail width.
        for (int cols : CarDeckSettings.GRID_COL_OPTIONS) {
            for (int rows : CarDeckSettings.GRID_ROW_OPTIONS) {
                HomeMetrics.GridLayout g = HomeMetrics.computeGrid(cols, rows);
                assertEquals(cols, g.columns);
                assertEquals(rows, g.rows);
                assertEquals(cols * rows, g.pageCapacity());
                assertTrue("cellWidth positive for " + cols + "x" + rows, g.cellWidth >= 140);
                assertTrue("cellHeight positive for " + cols + "x" + rows, g.cellHeight >= 112);
                assertTrue("left(0) >= PAGE_PAD_LEFT", g.left(0) >= HomeMetrics.PAGE_PAD_LEFT);
                assertTrue("right <= 1920 - PAGE_PAD_RIGHT for " + cols + "x" + rows,
                        g.left(cols - 1) + g.cellWidth <= HomeMetrics.CANVAS_WIDTH - HomeMetrics.PAGE_PAD_RIGHT);
                assertTrue("span fits rail-reduced 1776px page for " + cols + "x" + rows,
                        g.totalSpanWidth() <= 1776);
                assertTrue("top(0) >= PAGE_PAD_TOP", g.top(0) >= HomeMetrics.PAGE_PAD_TOP);
                assertTrue("bottom <= 720 - PAGE_PAD_BOTTOM for " + cols + "x" + rows,
                        g.totalBottom() <= HomeMetrics.CANVAS_HEIGHT - HomeMetrics.PAGE_PAD_BOTTOM);
            }
        }

        // Clamping out-of-range settings
        HomeMetrics.GridLayout clampedLow = HomeMetrics.computeGrid(1, 1);
        assertEquals(4, clampedLow.columns);
        assertEquals(2, clampedLow.rows);
        HomeMetrics.GridLayout clampedHigh = HomeMetrics.computeGrid(9, 9);
        assertEquals(6, clampedHigh.columns);
        assertEquals(4, clampedHigh.rows);

        // applyValues updates active HomeMetrics fields (including continuous icon sizes)
        HomeMetrics.applyValues(6, 4, 113, false);
        assertEquals(6, HomeMetrics.columns);
        assertEquals(4, HomeMetrics.rows);
        assertEquals(24, HomeMetrics.pageCapacity());
        assertEquals(113, HomeMetrics.iconSize);
        assertFalse(HomeMetrics.showLabels);

        assertEquals(CarDeckSettings.MIN_ICON_SIZE, CarDeckSettings.normalizeIconSize(40));
        assertEquals(95, CarDeckSettings.normalizeIconSize(95));
        assertEquals(132, CarDeckSettings.normalizeIconSize(132));
        assertEquals(CarDeckSettings.MAX_ICON_SIZE, CarDeckSettings.normalizeIconSize(200));
    }

    @Test
    public void iconMapParseFormatAndRoundTripHandleEdgeCases() {
        assertTrue(CarDeckSettings.parseIconMap(null).isEmpty());
        assertTrue(CarDeckSettings.parseIconMap("   ").isEmpty());
        assertTrue(CarDeckSettings.parseIconMap("bad;noequals;=missingpkg;missingpath=").isEmpty());

        String raw = "com.a=/sdcard/Pictures/a.png; com.b = /sdcard/Download/b=1.jpg ;invalid;com.c=/data/c.webp";
        Map<String, String> parsed = CarDeckSettings.parseIconMap(raw);
        assertEquals(3, parsed.size());
        assertEquals("/sdcard/Pictures/a.png", parsed.get("com.a"));
        assertEquals("/sdcard/Download/b=1.jpg", parsed.get("com.b"));
        assertEquals("/data/c.webp", parsed.get("com.c"));

        String formatted = CarDeckSettings.formatIconMap(parsed);
        Map<String, String> reparsed = CarDeckSettings.parseIconMap(formatted);
        assertEquals(parsed, reparsed);

        // setCustomIcon persists and removes cleanly
        CarDeckSettings.setCustomIcon(context, "com.test.app", "/sdcard/Pictures/icon.png");
        assertEquals("/sdcard/Pictures/icon.png", CarDeckSettings.getIconMap(context).get("com.test.app"));
        CarDeckSettings.setCustomIcon(context, "com.test.app", "");
        assertFalse(CarDeckSettings.getIconMap(context).containsKey("com.test.app"));

        Map<String, String> dirty = new LinkedHashMap<String, String>();
        dirty.put("", "/a.png");
        dirty.put("com.ok", "  /b.png ");
        dirty.put("com.empty", "");
        assertEquals("com.ok=/b.png", CarDeckSettings.formatIconMap(dirty));
    }

    @Test
    public void backgroundSourceResolutionAndWallpaperFallback() {
        assertEquals(CarDeckSettings.BG_DEFAULT, CarDeckSettings.normalizeBgSource(null));
        assertEquals(CarDeckSettings.BG_DEFAULT, CarDeckSettings.normalizeBgSource("unknown"));
        assertEquals(CarDeckSettings.BG_LOCAL, CarDeckSettings.normalizeBgSource("LOCAL"));
        assertEquals(CarDeckSettings.BG_ONLINE, CarDeckSettings.normalizeBgSource("online"));

        assertEquals(CarDeckSettings.ONLINE_RECOMMEND, CarDeckSettings.normalizeOnlineMode(null));
        assertEquals(CarDeckSettings.ONLINE_SEARCH, CarDeckSettings.normalizeOnlineMode("SEARCH"));
        assertEquals(CarDeckSettings.ONLINE_DAILY, CarDeckSettings.normalizeOnlineMode("daily"));

        // Per-theme keys are isolated
        assertEquals("cardeck_bg_source_t0", CarDeckSettings.bgSourceKey(0));
        assertEquals("cardeck_bg_image_t1", CarDeckSettings.bgImageKey(1));
        assertEquals("cardeck_bg_online_mode_t2", CarDeckSettings.bgOnlineModeKey(2));
        assertEquals("cardeck_bg_online_pick_t2", CarDeckSettings.bgOnlinePickKey(2));

        assertNull(CarDeckSettings.resolveBackgroundPath("default", "/a.jpg", "/b.jpg"));
        assertEquals("/a.jpg", CarDeckSettings.resolveBackgroundPath("local", "/a.jpg", "/b.jpg"));
        assertEquals("/b.jpg", CarDeckSettings.resolveBackgroundPath("online", "/a.jpg", "/b.jpg"));
        assertNull(CarDeckSettings.resolveBackgroundPath("local", "   ", "/b.jpg"));

        // Sample size helper prevents oversized decoding
        assertEquals(1, WallpaperView.computeInSampleSize(1920, 720, 1920, 720));
        assertEquals(2, WallpaperView.computeInSampleSize(3840, 1440, 1920, 720));
        assertEquals(4, WallpaperView.computeInSampleSize(7680, 2880, 1920, 720));

        // WallpaperView falls back cleanly to procedural rendering when path is missing
        WallpaperView wp = new WallpaperView(context);
        wp.applyBackgroundSource(CarDeckSettings.BG_LOCAL, "/nonexistent/path/missing.jpg");
        assertFalse(wp.isBitmapModeActiveForTest());
        wp.applyBackgroundSource(CarDeckSettings.BG_DEFAULT, null);
        assertFalse(wp.isBitmapModeActiveForTest());
        wp.release();
    }

    @Test
    public void mergeVisibleOrderRespectsHiddenAndSavedOrderAndAppendsNewApps() {
        List<String> all = Arrays.asList("a", "b", "c", "d", "e");
        List<String> savedOrder = Arrays.asList("d", "b", "gone", "c");
        List<String> hidden = Arrays.asList("c", "nonexistent");

        List<String> merged = CarDeckSettings.mergeVisibleOrder(all, savedOrder, hidden);
        assertEquals(Arrays.asList("d", "b", "a", "e"), merged);

        // Empty saved order keeps default order minus hidden
        assertEquals(Arrays.asList("a", "b", "d", "e"),
                CarDeckSettings.mergeVisibleOrder(all, Collections.<String>emptyList(), hidden));

        // CSV round-trip
        String csv = CarDeckSettings.joinCsv(merged);
        assertEquals("d,b,a,e", csv);
        assertEquals(merged, CarDeckSettings.parseCsv(csv));
    }

    @Test
    public void onlineGalleryBuildsUrlsAndParsesJsonSafely() {
        assertEquals("", OnlineGallery.buildGalleryUrl("", "recommend", ""));
        assertEquals("https://example.com/recommend",
                OnlineGallery.buildGalleryUrl("https://example.com///", "recommend", ""));
        assertEquals("https://example.com/daily",
                OnlineGallery.buildGalleryUrl("https://example.com", "daily", ""));
        assertEquals("https://example.com/search?q=night+car",
                OnlineGallery.buildGalleryUrl("https://example.com", "search", "night car"));
        assertEquals("https://example.com/update?version=9",
                OnlineGallery.buildUpdateUrl("https://example.com/", 9));

        String itemsJson = "{\"items\":["
                + "{\"id\":\"w1\",\"thumb\":\"https://a/t1.jpg\",\"url\":\"https://a/f1.jpg\",\"title\":\"Night\"},"
                + "{\"id\":\"w2\",\"url\":\"https://a/f2.jpg\",\"title\":\"\"},"
                + "{\"id\":\"bad\"}"
                + "]}";
        List<OnlineGallery.GalleryItem> items = OnlineGallery.parseItemsJson(itemsJson);
        assertEquals(2, items.size());
        assertEquals("w1", items.get(0).id);
        assertEquals("https://a/t1.jpg", items.get(0).thumb);
        assertEquals("https://a/f1.jpg", items.get(0).url);
        assertEquals("Night", items.get(0).title);
        assertEquals("https://a/f2.jpg", items.get(1).thumb);

        assertTrue(OnlineGallery.parseItemsJson("not-json").isEmpty());
        assertTrue(OnlineGallery.parseItemsJson("").isEmpty());

        String updateJson = "{\"version\":\"0.2.0\",\"url\":\"https://a/cardeck.apk\",\"notes\":\"Bug fixes\",\"size\":12345678}";
        OnlineGallery.UpdateInfo info = OnlineGallery.parseUpdateJson(updateJson);
        assertNotNull(info);
        assertEquals("0.2.0", info.version);
        assertEquals("https://a/cardeck.apk", info.url);
        assertEquals("Bug fixes", info.notes);
        assertEquals(12345678L, info.size);

        assertNull(OnlineGallery.parseUpdateJson("{}"));
        assertNull(OnlineGallery.parseUpdateJson("invalid"));

        String releaseJson = "{\"tag_name\":\"v0.2.0\",\"body\":\"修复连接\","
                + "\"assets\":["
                + "{\"name\":\"CarDeck-v0.2.0-desktop-release.apk\",\"size\":11,"
                + "\"browser_download_url\":\"https://example.com/desktop.apk\"},"
                + "{\"name\":\"CarDeck-v0.2.0-full-release.apk\",\"size\":22,"
                + "\"browser_download_url\":\"https://example.com/full.apk\"}"
                + "]}";
        OnlineGallery.UpdateInfo github = OnlineGallery.parseGithubRelease(releaseJson, "0.1.0", "full");
        assertNotNull(github);
        assertEquals("0.2.0", github.version);
        assertEquals("https://example.com/full.apk", github.url);
        assertEquals(22L, github.size);
        assertNull(OnlineGallery.parseGithubRelease(releaseJson, "0.2.0", "full"));
        assertNull(OnlineGallery.parseGithubRelease(releaseJson, "0.1.0", "desktop-tv"));

        // Built-in China free keyless API parsers: Bing CN daily, 360 wallpaper recommend, 360 image search
        String bingJson = "{\"images\":[{"
                + "\"startdate\":\"20261126\","
                + "\"url\":\"/th?id=OHR.FaceCanyon_1920x1080.jpg\","
                + "\"urlbase\":\"/th?id=OHR.FaceCanyon\","
                + "\"title\":\"灰金交织的峡谷\""
                + "}]}";
        List<OnlineGallery.GalleryItem> bingItems = OnlineGallery.parseBingJson(bingJson);
        assertEquals(1, bingItems.size());
        assertEquals("bing_20261126", bingItems.get(0).id);
        assertEquals("https://cn.bing.com/th?id=OHR.FaceCanyon_480x360.jpg", bingItems.get(0).thumb);
        assertEquals("https://cn.bing.com/th?id=OHR.FaceCanyon_1920x1080.jpg", bingItems.get(0).url);
        assertEquals("灰金交织的峡谷", bingItems.get(0).title);

        String w360Json = "{\"errno\":\"0\",\"data\":[{"
                + "\"id\":\"2054209\","
                + "\"url\":\"http://p2.qhimg.com/bdr/__85/t019.jpg\","
                + "\"img_1024_768\":\"http://p2.qhimg.com/bdm/1024_768_85/t019.jpg\","
                + "\"utag\":\"海洋天堂 日出东方\""
                + "}]}";
        List<OnlineGallery.GalleryItem> w360Items = OnlineGallery.parse360WallpaperJson(w360Json);
        assertEquals(1, w360Items.size());
        assertEquals("w360_2054209", w360Items.get(0).id);
        assertEquals("http://p2.qhimg.com/bdm/1024_768_85/t019.jpg", w360Items.get(0).thumb);
        assertEquals("http://p2.qhimg.com/bdr/__85/t019.jpg", w360Items.get(0).url);
        assertEquals("海洋天堂", w360Items.get(0).title);

        String soJson = "{\"list\":[{"
                + "\"id\":\"26f603791a60a32ae04f\","
                + "\"title\":\"<em>唯美</em>风景高清壁纸\","
                + "\"img\":\"http://p0.so.qhimg.com/t043.jpg\","
                + "\"thumb\":\"https://p1.ssl.qhimgs1.com/t043.jpg\""
                + "}]}";
        List<OnlineGallery.GalleryItem> soItems = OnlineGallery.parseSoSearchJson(soJson);
        assertEquals(1, soItems.size());
        assertEquals("so_26f603791a60a32a", soItems.get(0).id);
        assertEquals("https://p1.ssl.qhimgs1.com/t043.jpg", soItems.get(0).thumb);
        assertEquals("http://p0.so.qhimg.com/t043.jpg", soItems.get(0).url);
        assertEquals("唯美风景高清壁纸", soItems.get(0).title);

        // S311-style Wallhaven keyless search parser with widescreen resolution filter
        String whJson = "{\"data\":["
                + "{\"id\":\"abc123\",\"path\":\"https://w.wallhaven.cc/full/ab/wallhaven-abc123.jpg\","
                + "\"dimension_x\":2560,\"dimension_y\":1440,\"resolution\":\"2560x1440\","
                + "\"thumbs\":{\"large\":\"https://th.wallhaven.cc/lg/ab/abc123.jpg\"}},"
                + "{\"id\":\"small\",\"path\":\"https://w.wallhaven.cc/full/sm/small.jpg\","
                + "\"dimension_x\":800,\"dimension_y\":600,\"resolution\":\"800x600\","
                + "\"thumbs\":{\"large\":\"https://th.wallhaven.cc/lg/sm/small.jpg\"}}"
                + "]}";
        List<OnlineGallery.GalleryItem> whItems = OnlineGallery.parseWallhavenJson(whJson);
        assertEquals(1, whItems.size());
        assertEquals("wh_abc123", whItems.get(0).id);
        assertEquals("https://th.wallhaven.cc/lg/ab/abc123.jpg", whItems.get(0).thumb);
        assertEquals("https://w.wallhaven.cc/full/ab/wallhaven-abc123.jpg", whItems.get(0).url);
        assertEquals("2560x1440", whItems.get(0).title);
        assertEquals("landscape", OnlineGallery.mapCategoryToWallhavenQuery("风景"));
        assertTrue(OnlineGallery.buildWallhavenSearchUrl("landscape", "relevance").contains("atleast=1280x720"));
    }

    @Test
    public void carPlayTenSettingsDefaultsNormalizationAndCrossProcessSyncWork() {
        // Default CarDeck values
        assertEquals(300, CarDeckSettings.getCarPlayDisplaySize(context));
        assertEquals(100, CarDeckSettings.getCarPlayDisplayScale(context));
        assertEquals(30, CarDeckSettings.getCarPlayFps(context));
        assertEquals(CarDeckSettings.CARPLAY_DOCK_AUTOMATIC, CarDeckSettings.getCarPlayDock(context));
        assertEquals(3, CarDeckSettings.getCarPlayMediaChannel(context));
        assertEquals(10, CarDeckSettings.getCarPlayNavChannel(context));
        assertEquals(5, CarDeckSettings.getCarPlayCallChannel(context));
        assertFalse(CarDeckSettings.isCarPlayCallEcho(context));
        assertTrue(CarDeckSettings.isCarPlayAutoConnect(context));
        assertFalse(CarDeckSettings.isCarPlaySmoothVideo(context));
        assertTrue(PhoneLinkSource.isAutoConnectEnabled(context));

        // Normalization edge cases
        assertEquals(250, CarDeckSettings.normalizeCarPlayDisplaySize(220));
        assertEquals(300, CarDeckSettings.normalizeCarPlayDisplaySize(290));
        assertEquals(350, CarDeckSettings.normalizeCarPlayDisplaySize(400));
        assertEquals(50, CarDeckSettings.normalizeCarPlayDisplayScale(30));
        assertEquals(125, CarDeckSettings.normalizeCarPlayDisplayScale(120));
        assertEquals(150, CarDeckSettings.normalizeCarPlayDisplayScale(200));
        assertEquals(15, CarDeckSettings.normalizeCarPlayFps(15));
        assertEquals(30, CarDeckSettings.normalizeCarPlayFps(30));
        assertEquals(60, CarDeckSettings.normalizeCarPlayFps(60));
        assertEquals(30, CarDeckSettings.effectiveCarPlayFps(60, 19));
        assertEquals(60, CarDeckSettings.effectiveCarPlayFps(60, 29));
        assertEquals(CarDeckSettings.CARPLAY_DOCK_DRIVER_SIDE, CarDeckSettings.normalizeCarPlayDock("driver_side"));
        assertEquals(CarDeckSettings.CARPLAY_DOCK_BOTTOM, CarDeckSettings.normalizeCarPlayDock("BOTTOM"));
        assertEquals(CarDeckSettings.CARPLAY_DOCK_AUTOMATIC, CarDeckSettings.normalizeCarPlayDock("invalid"));
        assertEquals(3, CarDeckSettings.normalizeCarPlayChannel(99, 3));
        assertEquals(0, CarDeckSettings.normalizeCarPlayChannel(0, 3));
        assertEquals(10, CarDeckSettings.normalizeCarPlayChannel(10, 3));

        // Cross-process sync Intent -> CarPlayConnectService.applySettingsExtras updates :carplay stores
        Intent applyIntent = CarPlayCore.buildApplySettingsIntent(
                context, 250, 125, 15, CarDeckSettings.CARPLAY_DOCK_BOTTOM,
                4, 8, 2, true, false, true, false);
        assertEquals(CarPlayConnectService.ACTION_APPLY_SETTINGS, applyIntent.getAction());
        CarPlayConnectService.applySettingsExtras(context, applyIntent);

        assertEquals(250, AirPlayPersistence.INSTANCE.loadWidthPhysicalMm(context));
        assertEquals(125, AirPlayPersistence.INSTANCE.loadDisplayScalePercent(context));
        assertEquals(15, AirPlayPersistence.INSTANCE.loadFps(context));
        assertEquals(CarPlayDock.BOTTOM, CarPlayDock.Companion.load(context));
        assertEquals(4, AirPlayPersistence.INSTANCE.loadMediaAudioChannel(context));
        assertEquals(8, AirPlayPersistence.INSTANCE.loadNavigationAudioChannel(context));
        assertEquals(2, AirPlayPersistence.INSTANCE.loadCallAudioChannel(context));
        assertTrue(AirPlayPersistence.INSTANCE.loadCallEchoCancellation(context));
        assertFalse(AirPlayPersistence.INSTANCE.loadAutoStartOnBoot(context));
        assertTrue(AirPlayPersistence.INSTANCE.loadSmoothVideo(context));

        // Restore auto-connect flag check
        Settings.System.putInt(context.getContentResolver(), CarDeckSettings.KEY_CARPLAY_AUTOCONNECT, 0);
        assertFalse(PhoneLinkSource.isAutoConnectEnabled(context));
        Settings.System.putInt(context.getContentResolver(), CarDeckSettings.KEY_CARPLAY_AUTOCONNECT, 1);
        assertTrue(PhoneLinkSource.isAutoConnectEnabled(context));
    }

    @Test
    public void themeModeLabelAndPreviewViewRenderCleanly() {
        assertEquals("环境光", CarDeckTheme.MODE_NAMES[0]);
        assertEquals(CarDeckTheme.MODE_AUTO, CarDeckTheme.MODE_KEYS[0]);
        assertEquals("环境光", CarDeckTheme.modeDisplayName(CarDeckTheme.MODE_AUTO));
        assertEquals("日间", CarDeckTheme.modeDisplayName(CarDeckTheme.MODE_DAY));
        assertEquals("夜间", CarDeckTheme.modeDisplayName(CarDeckTheme.MODE_NIGHT));

        DesktopPreviewView preview = new DesktopPreviewView(context);
        java.util.ArrayList<com.android.systemui.car.CarApp> mockApps =
                new java.util.ArrayList<com.android.systemui.car.CarApp>();
        for (int i = 0; i < 12; i++) {
            mockApps.add(new com.android.systemui.car.CarApp(
                    "app_" + i, "应用" + i, "com.test.app" + i, null, 0));
        }
        preview.setAppsForTest(mockApps);
        preview.update(CarDeckTheme.palette(CarDeckTheme.THEME_SPORT, true),
                CarDeckSettings.BG_DEFAULT, "", 2, 5, 100, true, true);
        preview.measure(
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        assertEquals(640, preview.getMeasuredWidth());
        assertEquals(240, preview.getMeasuredHeight()); // exact 16:6 aspect
        preview.layout(0, 0, 640, 240);
        // Strictly 2 pages: Page 0 = widgets/cards, Page 1 = app grid (with rows*cols icons).
        assertEquals(2, preview.getPageCount());
        assertNotNull(preview.getWidgetsPageForTest());
        assertNotNull(preview.getAppGridPageForTest());
        // Always intercepts touches so children inside preview are strictly non-clickable
        android.view.MotionEvent down = android.view.MotionEvent.obtain(
                0L, 0L, android.view.MotionEvent.ACTION_DOWN, 320f, 120f, 0);
        assertTrue("preview must intercept touches so icons cannot be clicked",
                preview.onInterceptTouchEvent(down));
        down.recycle();
        // Programmatic / swipe page switch works cleanly across the 2 pages
        preview.setCurrentPage(0, false);
        assertEquals(0, preview.getCurrentPage());
        preview.setCurrentPage(1, false);
        assertEquals(1, preview.getCurrentPage());
        // Out-of-bounds page clamps cleanly to page 1 (2-page max)
        preview.setCurrentPage(2, false);
        assertEquals(1, preview.getCurrentPage());
        // Tap toggles between Page 0 and Page 1
        android.view.MotionEvent tapDown = android.view.MotionEvent.obtain(
                10L, 10L, android.view.MotionEvent.ACTION_DOWN, 200f, 120f, 0);
        android.view.MotionEvent tapUp = android.view.MotionEvent.obtain(
                10L, 40L, android.view.MotionEvent.ACTION_UP, 202f, 120f, 0);
        preview.onTouchEvent(tapDown);
        preview.onTouchEvent(tapUp);
        tapDown.recycle();
        tapUp.recycle();
        assertEquals(0, preview.getCurrentPage());
        Bitmap bmp = Bitmap.createBitmap(640, 240, Bitmap.Config.ARGB_8888);
        preview.draw(new Canvas(bmp));
        bmp.recycle();
    }

    @Test
    public void appsTabFillsViewportHeightAndKeepsFooterGapAt1920x720And1776x720() {
        org.robolectric.android.controller.ActivityController<SettingsActivity> ctrl =
                org.robolectric.Robolectric.buildActivity(SettingsActivity.class);
        SettingsActivity activity = ctrl.get();
        SettingsUiKit ui = new SettingsUiKit(activity, CarDeckTheme.palette(CarDeckTheme.THEME_SPORT, true));
        AppsTabController appsTab = new AppsTabController(activity, ui, new AppsTabController.Host() {
            @Override
            public void launchLocalIconPicker(String pkg, String label) {
            }
        });
        View page = appsTab.buildView();

        for (int width : new int[]{1721, 1577}) {
            // SettingsActivity split has left nav (136+1+10+16) and top/bottom padding 16+16=32 on 720p.
            int availH = 720 - 32;
            page.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(availH, View.MeasureSpec.EXACTLY));
            page.layout(0, 0, width, availH);
            View columnsRow = appsTab.getColumnsRowForTest();
            View footer = appsTab.getBottomCardForTest();
            assertNotNull(columnsRow);
            assertNotNull(footer);
            assertTrue("columns height must expand beyond legacy 372px cap at width=" + width
                            + ", got " + columnsRow.getHeight(),
                    columnsRow.getHeight() > 372);
            assertTrue("columns and footer must keep >= 16px gap at width=" + width,
                    footer.getTop() - columnsRow.getBottom() >= 16);
            assertEquals("footer bottom must anchor cleanly to page bottom at width=" + width,
                    availH, footer.getBottom());
        }
    }

    @Test
    public void carPlayTabSelectionAndPassiveQueryNeverAutoLaunchHost() {
        org.robolectric.android.controller.ActivityController<SettingsActivity> ctrl =
                org.robolectric.Robolectric.buildActivity(SettingsActivity.class);
        SettingsActivity activity = ctrl.get();
        SettingsUiKit ui = new SettingsUiKit(activity, CarDeckTheme.palette(CarDeckTheme.THEME_SPORT, true));
        CarPlayTabController tab = new CarPlayTabController(activity, ui);
        View page = tab.buildView();
        assertNotNull(page);
        assertNotNull("explicit open CarPlay button must exist", tab.getOpenCarPlayButtonForTest());
        // Entering/activating the CarPlay settings tab must NEVER launch CarPlayHostActivity.
        tab.setActive(true);
        assertNull("opening CarPlay settings tab must not start any Activity",
                org.robolectric.Shadows.shadowOf(activity).getNextStartedActivity());

        // Passive query-only CONNECTED broadcast updates status without launching host.
        Intent queryConnected = com.android.systemui.carplay.connect.ConnectBroadcasts.INSTANCE
                .connected(context, true);
        assertTrue(queryConnected.getBooleanExtra(
                com.android.systemui.carplay.connect.ConnectBroadcasts.EXTRA_STATE_QUERY_ONLY, false));
        context.sendBroadcast(queryConnected);
        org.robolectric.shadows.ShadowLooper.idleMainLooper();
        assertTrue("CarPlay tab should reflect connected session state", tab.isSessionConnectedForTest());
        assertNull("query-only CONNECTED broadcast must not auto-launch CarPlayHostActivity",
                org.robolectric.Shadows.shadowOf(activity).getNextStartedActivity());
        tab.setActive(false);
    }

    @Test
    public void diagnosticReportQrServerRedactorAndExportStoreWork() throws Exception {
        // 1. Pure-code QR encoder & bitmap renderer
        String sampleUrl = "http://192.168.43.1:18765/d/0123456789abcdef";
        QrCode qr = QrCode.encode(sampleUrl.getBytes("UTF-8"));
        assertTrue("QR version 1-6 size", qr.getSize() >= 21 && qr.getSize() <= 41);
        assertTrue("top-left finder corner is dark", qr.dark(0, 0));
        Bitmap qrBmp = CarPlayDiagnostics.renderQrBitmap(sampleUrl, 208);
        assertNotNull(qrBmp);
        assertEquals(qrBmp.getWidth(), qrBmp.getHeight());
        assertTrue(qrBmp.getWidth() >= 64);
        qrBmp.recycle();

        // 2. DiagnosticDownloadServer HTTP protocol & live loopback one-time download
        byte[] payload = "CarDeck diagnostic payload".getBytes("UTF-8");
        DiagnosticHttpReply badToken = DiagnosticDownloadServerKt.diagnosticHttpReply(
                "GET /d/wrong HTTP/1.1\r\nHost: x\r\n\r\n", payload, "CarDeck-test.txt", "goodtoken");
        assertTrue(new String(badToken.getHeader(), "US-ASCII").startsWith("HTTP/1.1 404"));
        assertFalse(badToken.getCompletedDownload());

        DiagnosticHttpReply okReply = DiagnosticDownloadServerKt.diagnosticHttpReply(
                "GET /d/goodtoken HTTP/1.1\r\nHost: x\r\n\r\n", payload, "CarDeck-test.txt", "goodtoken");
        String okHdr = new String(okReply.getHeader(), "US-ASCII");
        assertTrue(okHdr.startsWith("HTTP/1.1 200 OK"));
        assertTrue(okHdr.contains("Content-Disposition: attachment; filename=\"CarDeck-test.txt\""));
        assertTrue(okReply.getCompletedDownload());

        final java.util.concurrent.CountDownLatch downloaded = new java.util.concurrent.CountDownLatch(1);
        DiagnosticDownloadServer server = DiagnosticDownloadServer.start(
                payload, "CarDeck-live.txt", "127.0.0.1", () -> {
                    downloaded.countDown();
                    return kotlin.Unit.INSTANCE;
                });
        assertNotNull(server);
        try {
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(server.getUrl()).openConnection();
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            assertEquals(200, conn.getResponseCode());
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            java.io.InputStream is = conn.getInputStream();
            byte[] buf = new byte[256];
            int r;
            while ((r = is.read(buf)) > 0) baos.write(buf, 0, r);
            is.close();
            assertEquals("CarDeck diagnostic payload", baos.toString("UTF-8"));
            assertTrue("onDownloaded callback fired",
                    downloaded.await(2, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            server.close();
        }

        // 3. Redactor strips secrets/IPs/MACs and CarPlay report section contains all CarDeck blocks
        assertNull(CarPlayDiagnostics.redactLine("wifi passphrase=secret123"));
        assertNull(CarPlayDiagnostics.redactLine("TRACE raw bytes"));
        String redacted = CarPlayDiagnostics.redactLine("peer 192.168.43.25 mac aa:bb:cc:dd:ee:ff ok");
        assertNotNull(redacted);
        assertTrue(redacted.contains("[ip]"));
        assertTrue(redacted.contains("[address]"));

        String section = CarPlayDiagnostics.buildCarPlayReportSection(context);
        assertTrue(section.contains("--- Last crash ---"));
        assertTrue(section.contains("--- Legacy USB / wireless / TLS provider diagnostics ---"));
        assertTrue(section.contains("--- Last display negotiation"));
        assertTrue(section.contains("--- Last received boot and app-launch result ---"));
        assertTrue(section.contains("--- Recent own-app process exits (Android 11+) ---"));
        assertTrue(section.contains("Audio channels:"));

        // 4. DiagnosticExportStore writes cleanly to a chosen root & dedupes canonical paths
        java.io.File tmpRoot = new java.io.File(context.getCacheDir(), "diag-export-test");
        tmpRoot.mkdirs();
        String fileName = AboutTabController.reportFileName();
        assertTrue(fileName.startsWith("CarDeck-") && fileName.endsWith(".txt"));
        DiagnosticExportStore.SavedReport saved =
                CarPlayDiagnostics.saveReport(context, fileName, "hello-report", tmpRoot);
        assertNotNull(saved.getFilePath());
        java.io.File savedFile = new java.io.File(saved.getFilePath());
        assertTrue(savedFile.isFile());
        assertTrue(saved.delete(context));
        assertFalse(savedFile.exists());

        List<java.io.File> deduped = DiagnosticExportStore.dedupeExportRoots(
                Arrays.asList(tmpRoot, new java.io.File(tmpRoot, ".")));
        assertEquals(1, deduped.size());
    }

    @Test
    public void terminalTabCompleterHandlesCommandsPathsLcpAndCd() throws Exception {
        java.io.File sandbox = new java.io.File(context.getCacheDir(), "term-tab-test");
        java.io.File binDir = new java.io.File(sandbox, "bin");
        java.io.File workDir = new java.io.File(sandbox, "work");
        java.io.File subDir = new java.io.File(workDir, "scripts");
        binDir.mkdirs();
        subDir.mkdirs();

        // Populate synthetic PATH binaries & working directory files
        new java.io.File(binDir, "mytool").createNewFile();
        new java.io.File(binDir, "mytest_a").createNewFile();
        new java.io.File(binDir, "mytest_b").createNewFile();
        new java.io.File(workDir, "readme.txt").createNewFile();
        new java.io.File(workDir, "report_01.log").createNewFile();
        new java.io.File(workDir, "report_02.log").createNewFile();
        new java.io.File(workDir, ".hidden_cfg").createNewFile();
        new java.io.File(subDir, "deploy.sh").createNewFile();

        String pathEnv = binDir.getAbsolutePath();

        // 1. Unique builtin & unique PATH binary add trailing space
        TerminalTabCompleter.CompletionResult r1 =
                TerminalTabCompleter.complete("his", workDir, pathEnv);
        assertEquals("history ", r1.completedLine);
        assertTrue(r1.changed);
        assertEquals(Collections.singletonList("history"), r1.candidates);

        TerminalTabCompleter.CompletionResult r2 =
                TerminalTabCompleter.complete("myto", workDir, pathEnv);
        assertEquals("mytool ", r2.completedLine);
        assertTrue(r2.changed);

        // 2. Multiple PATH command matches expand to longest common prefix and return sorted candidates
        TerminalTabCompleter.CompletionResult r3 =
                TerminalTabCompleter.complete("myte", workDir, pathEnv);
        assertEquals("mytest_", r3.completedLine);
        assertTrue(r3.changed);
        assertEquals(Arrays.asList("mytest_a", "mytest_b"), r3.candidates);

        // 3. Command position after pipe/semicolon completes command names
        TerminalTabCompleter.CompletionResult rPipe =
                TerminalTabCompleter.complete("echo ok | myto", workDir, pathEnv);
        assertEquals("echo ok | mytool ", rPipe.completedLine);
        TerminalTabCompleter.CompletionResult rSemi =
                TerminalTabCompleter.complete("pwd; ec", workDir, pathEnv);
        assertEquals("pwd; echo ", rSemi.completedLine);

        // 4. Relative directory completion adds trailing '/' without space, then completes nested file
        TerminalTabCompleter.CompletionResult rDir =
                TerminalTabCompleter.complete("ls scr", workDir, pathEnv);
        assertEquals("ls scripts/", rDir.completedLine);
        assertEquals(Collections.singletonList("scripts/"), rDir.candidates);

        TerminalTabCompleter.CompletionResult rNested =
                TerminalTabCompleter.complete("cat scripts/dep", workDir, pathEnv);
        assertEquals("cat scripts/deploy.sh ", rNested.completedLine);

        // 5. Multiple file matches insert LCP and skip hidden dotfiles unless prefix starts with '.'
        TerminalTabCompleter.CompletionResult rFiles =
                TerminalTabCompleter.complete("cat rep", workDir, pathEnv);
        assertEquals("cat report_0", rFiles.completedLine);
        assertEquals(Arrays.asList("report_01.log", "report_02.log"), rFiles.candidates);

        TerminalTabCompleter.CompletionResult rAllVisible =
                TerminalTabCompleter.complete("ls ", workDir, pathEnv);
        assertFalse("dotfiles hidden by default", rAllVisible.candidates.contains(".hidden_cfg"));
        assertTrue(rAllVisible.candidates.contains("scripts/"));

        TerminalTabCompleter.CompletionResult rDot =
                TerminalTabCompleter.complete("cat .hid", workDir, pathEnv);
        assertEquals("cat .hidden_cfg ", rDot.completedLine);

        // 6. cd resolution and candidate formatting
        assertEquals(subDir.getCanonicalFile(), TerminalTabCompleter.resolveCdTarget(workDir, "scripts"));
        assertEquals(subDir.getCanonicalFile(), TerminalTabCompleter.resolveCdTarget(workDir, "\"scripts\""));
        assertEquals(sandbox.getCanonicalFile(), TerminalTabCompleter.resolveCdTarget(workDir, ".."));
        String formatted = TerminalTabCompleter.formatCandidates(Arrays.asList("a", "b", "c", "d", "e"));
        assertTrue(formatted.contains("a  b  c  d\ne"));
    }

    @Test
    public void bundledCaRootStoreHasNoExpiredCertsAndIncludesModernRoots() throws Exception {
        java.io.File caFile = new java.io.File("../launcher/res/raw/cardeck_ca_bundle.pem");
        assertTrue("cardeck_ca_bundle.pem must exist", caFile.isFile());
        byte[] bytes = java.nio.file.Files.readAllBytes(caFile.toPath());
        String pem = new String(bytes, "US-ASCII");
        java.security.cert.CertificateFactory cf =
                java.security.cert.CertificateFactory.getInstance("X.509");
        java.util.Date now = new java.util.Date();
        int total = 0;
        boolean hasIsrgX1 = false;
        boolean hasDigiCertG2 = false;
        boolean hasGtsR1 = false;
        boolean hasCfca = false;
        int from = 0;
        while (true) {
            int b = pem.indexOf("-----BEGIN CERTIFICATE-----", from);
            if (b < 0) break;
            int e = pem.indexOf("-----END CERTIFICATE-----", b);
            if (e < 0) break;
            from = e + "-----END CERTIFICATE-----".length();
            String block = pem.substring(b, from) + "\n";
            java.security.cert.X509Certificate cert = (java.security.cert.X509Certificate)
                    cf.generateCertificate(new java.io.ByteArrayInputStream(block.getBytes("US-ASCII")));
            total++;
            assertTrue("Bundled root cert must not be expired: " + cert.getSubjectX500Principal(),
                    cert.getNotAfter().after(now));
            String dn = cert.getSubjectX500Principal().getName();
            if (dn.contains("ISRG Root X1")) hasIsrgX1 = true;
            if (dn.contains("DigiCert Global Root G2")) hasDigiCertG2 = true;
            if (dn.contains("GTS Root R1")) hasGtsR1 = true;
            if (dn.contains("CFCA")) hasCfca = true;
        }
        assertTrue("Expected >= 140 bundled CA roots, found " + total, total >= 140);
        assertTrue("Must contain ISRG Root X1 (Let's Encrypt)", hasIsrgX1);
        assertTrue("Must contain DigiCert Global Root G2", hasDigiCertG2);
        assertTrue("Must contain GTS Root R1 (Google Trust Services)", hasGtsR1);
        assertTrue("Must contain CFCA EV ROOT", hasCfca);
    }

    @Test
    public void carTypeMapsS311OfflineIndexToFactoryName() {
        // Factory SettingsConstantsDef.strCA_S311_CarType_N: offline index 0..7 -> CARTYPE_1..8.
        assertEquals("CHANGAN_S311_CARTYPE_1", CarTypeProvider.mapS311Index(0));
        assertEquals("CHANGAN_S311_CARTYPE_8", CarTypeProvider.mapS311Index(7));
        assertNull(CarTypeProvider.mapS311Index(8));
        assertNull(CarTypeProvider.mapS311Index(-1));
    }

    @Test
    public void carTypeParsesOfflineConfigByte15LowFiveBits() {
        byte[] data = new byte[16];
        data[15] = 3;
        assertEquals("CHANGAN_S311_CARTYPE_4", CarTypeProvider.parseOffline(data));
        byte[] withHighBits = new byte[16];
        withHighBits[15] = (byte) 0x83;   // (0x83 & 255) & 31 == 3
        assertEquals("CHANGAN_S311_CARTYPE_4", CarTypeProvider.parseOffline(withHighBits));
    }

    @Test
    public void carTypeRejectsErasedOrShortOfflineConfig() {
        assertNull(CarTypeProvider.parseOffline(null));
        assertNull(CarTypeProvider.parseOffline(new byte[16]));   // erased file: do not guess
        assertNull(CarTypeProvider.parseOffline(new byte[5]));
    }

    @Test
    public void carTypeNormalizeDropsFactoryNotConfiguredValues() {
        assertNull(CarTypeProvider.normalize("wz"));      // strCA_CarType_WEIZHI
        assertNull(CarTypeProvider.normalize("unknown"));
        assertNull(CarTypeProvider.normalize("  "));
        assertEquals("CHANGAN_S311_CARTYPE_10", CarTypeProvider.normalize(" CHANGAN_S311_CARTYPE_10 "));
    }

    @Test
    public void dvr360TileOnlyEnabledForCartype10() {
        // Factory AppsConfig.mDisableCarTypeList = CARTYPE_1..9, 11..14.
        assertTrue(CarTypeProvider.isDvr360Visible("CHANGAN_S311_CARTYPE_10"));
        assertFalse(CarTypeProvider.isDvr360Visible("CHANGAN_S311_CARTYPE_2"));
        assertFalse(CarTypeProvider.isDvr360Visible("CHANGAN_S311_CARTYPE_14"));
        // Unknown type keeps the tile, and non-S311 customers are not our table.
        assertTrue(CarTypeProvider.isDvr360Visible(""));
        assertTrue(CarTypeProvider.isDvr360Visible("CHANGAN_S401_CARTYPE_1"));
    }

    @Test
    public void airConditionProfileFollowsFactoryAirConditionPanel() {
        // contains("10") -> high/dual-zone, 4/5/7/8/9 -> mid, 1/2/3/6 -> low.
        assertEquals(2, CarTypeProvider.airConditionProfile("CHANGAN_S311_CARTYPE_10"));
        assertEquals(1, CarTypeProvider.airConditionProfile("CHANGAN_S311_CARTYPE_7"));
        assertEquals(0, CarTypeProvider.airConditionProfile("CHANGAN_S311_CARTYPE_3"));
        assertEquals(2, CarTypeProvider.airConditionProfile(""));
    }
}
