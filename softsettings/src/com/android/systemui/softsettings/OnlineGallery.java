package com.android.systemui.softsettings;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.LruCache;

import com.android.systemui.core.storage.CarDeckIo;
import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.core.ui.CarDeckBitmapUtils;
import com.android.systemui.net.Net;
import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.perf.DiskCacheStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight HTTP+JSON client for online wallpapers and app updates (API 19 compatible, backed
 * by {@link Net} for KitKat TLS 1.2 + bundled CA roots, background thread, main-thread callbacks).
 *
 * <p>When {@code cardeck_online_base} is empty, built-in free keyless China-accessible wallpaper APIs
 * are used automatically:
 * <ul>
 *   <li>{@code daily}: Bing China official daily wallpaper API ({@code cn.bing.com});</li>
 *   <li>{@code recommend}: 360 Wallpaper landscape/featured category API ({@code wallpaper.apc.360.cn}),
 *       falling back to Bing China if unavailable;</li>
 *   <li>{@code search}: 360 Image Search widescreen wallpaper JSON API ({@code image.so.com}),
 *       falling back to Bing China if unavailable.</li>
 * </ul>
 * A non-empty custom {@code cardeck_online_base} overrides the built-in sources cleanly.
 */
public final class OnlineGallery {

    private static final String TAG = "CarDeck.OnlineGallery";
    private static final int MAX_JSON_BYTES = 512 * 1024;
    private static final int MAX_THUMB_BYTES = 2 * 1024 * 1024;
    private static final int MAX_IMAGE_BYTES = 12 * 1024 * 1024;
    private static final int MAX_APK_BYTES = 128 * 1024 * 1024;
    private static final int MAX_SHA256SUMS_BYTES = 64 * 1024;
    private static final int APK_READ_TIMEOUT_MS = 60_000;
    /** Target thumbnail size matching 1920x720 (8:3) cards decoded as RGB_565 (~75 KB each). */
    public static final int THUMB_TARGET_W = 320;
    public static final int THUMB_TARGET_H = 120;
    /** Full-wallpaper decode ceiling for 1920x720 display. */
    public static final int FULL_TARGET_W = 1920;
    public static final int FULL_TARGET_H = 720;
    /** 8 MB in-memory LRU cache for thumbnails. */
    public static final int MEM_LRU_BYTES = 8 * 1024 * 1024;
    /** 5-minute in-memory TTL for recommend/search/daily list responses. */
    public static final long LIST_CACHE_TTL_MS = 5 * 60 * 1000L;
    /** Hardware-tuned HTTP timeouts: 5 s connect, 8 s read, max 1 retry. */
    public static final int HTTP_CONNECT_TIMEOUT_MS = 5_000;
    public static final int HTTP_READ_TIMEOUT_MS = 8_000;
    public static final int MAX_HTTP_RETRIES = 1;
    /** Bounded concurrency for wallpaper network IO on shared cardeck-bg pool. */
    public static final int MAX_CONCURRENCY = 2;

    static final String BING_CN_ORIGIN = "https://cn.bing.com";
    static final String BING_CN_DAILY_URL =
            "https://cn.bing.com/HPImageArchive.aspx?format=js&idx=0&n=8&mkt=zh-CN";
    /** Wallhaven free keyless search API (matching S311 WallpaperCatalog, 1280x720+ widescreen). */
    static final String WALLHAVEN_SEARCH_URL = "https://wallhaven.cc/api/v1/search";
    static final String WALLPAPER_360_RECOMMEND_URL =
            "http://wallpaper.apc.360.cn/index.php?c=WallPaper&a=getAppsByCategory&cid=9&start=0&count=18&from=360chrome";
    static final String SEARCH_360_BASE_URL =
            "https://image.so.com/j?src=srp&pn=18&sn=0&width=1920&height=1080&q=";
    static final String DEFAULT_SEARCH_KEYWORD = "风景壁纸";

    /** Quick category presets matching S311 WallpaperDialog. */
    static final String[] CATEGORY_LABELS = {
            "热门", "风景", "城市", "夜景", "二次元", "汽车", "抽象"
    };
    static final String[] CATEGORY_QUERIES = {
            "wallpaper", "landscape", "city night", "night sky", "anime", "car", "abstract"
    };
    static final int MIN_WALLPAPER_W = 1280;
    static final int MIN_WALLPAPER_H = 720;

    public static final class GalleryItem {
        public final String id;
        public final String thumb;
        public final String url;
        public final String title;

        public GalleryItem(String id, String thumb, String url, String title) {
            this.id = id;
            this.thumb = thumb;
            this.url = url;
            this.title = title;
        }
    }

    public static final class UpdateInfo {
        public final String version;
        public final String url;
        public final String notes;
        public final long size;
        public final String sha256;

        public UpdateInfo(String version, String url, String notes, long size) {
            this(version, url, notes, size, "");
        }

        public UpdateInfo(String version, String url, String notes, long size, String sha256) {
            this.version = version;
            this.url = url;
            this.notes = notes;
            this.size = size;
            this.sha256 = sha256 == null ? "" : sha256;
        }
    }

    public interface ListCallback {
        void onResult(List<GalleryItem> items, String statusMessage);
    }

    public interface DownloadCallback {
        void onResult(File file, String statusMessage);
    }

    public interface ThumbCallback {
        void onBitmap(Bitmap bitmap);
    }

    public interface UpdateCallback {
        void onResult(UpdateInfo info, String statusMessage);
    }

    interface ByteFetcher {
        HttpResult fetch(String url, int maxBytes);
    }

    private static final class ListCacheEntry {
        final List<GalleryItem> items;
        final long savedAtMs;

        ListCacheEntry(List<GalleryItem> items, long savedAtMs) {
            this.items = items;
            this.savedAtMs = savedAtMs;
        }
    }

    /** Drops expired list pages and keeps only the newest few search/recommend keys. */
    private static void pruneListCache(long nowMs) {
        java.util.Iterator<Map.Entry<String, ListCacheEntry>> it =
                LIST_MEM_CACHE.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ListCacheEntry> entry = it.next();
            if (nowMs - entry.getValue().savedAtMs >= LIST_CACHE_TTL_MS) {
                it.remove();
            }
        }
        while (LIST_MEM_CACHE.size() > LIST_CACHE_MAX_ENTRIES) {
            String oldestKey = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<String, ListCacheEntry> entry : LIST_MEM_CACHE.entrySet()) {
                if (entry.getValue().savedAtMs < oldestAt) {
                    oldestAt = entry.getValue().savedAtMs;
                    oldestKey = entry.getKey();
                }
            }
            if (oldestKey == null) break;
            LIST_MEM_CACHE.remove(oldestKey);
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    // A long thumbnail backlog must not delay a selected wallpaper or app update.
    private static final Executor THUMBS = CarDeckBgPool.newLimitedExecutor(MAX_CONCURRENCY);
    private static final Executor EXEC = CarDeckBgPool.newSerialExecutor();
    private static final LruCache<String, Bitmap> THUMB_MEM_LRU =
            new LruCache<String, Bitmap>(MEM_LRU_BYTES) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    if (value == null || value.isRecycled()) return 0;
                    return value.getRowBytes() * value.getHeight();
                }
            };
    private static final Map<String, List<ThumbCallback>> IN_FLIGHT_THUMBS =
            new HashMap<String, List<ThumbCallback>>();
    private static final Map<String, ListCacheEntry> LIST_MEM_CACHE =
            new HashMap<String, ListCacheEntry>();
    private static final int LIST_CACHE_MAX_ENTRIES = 8;
    private static final AtomicBoolean sFirstImageLogged = new AtomicBoolean(false);
    private static volatile long sGallerySessionStartMs = 0L;
    private static volatile DiskCacheStore sDiskCache;
    private static volatile ByteFetcher sFetcherOverride;
    private static volatile Context sAppContext;

    private OnlineGallery() {
    }

    /** Initializes disk LRU cache under {@code cacheDir/online_gallery} (<=40 MB total, <=2 MB/file). */
    public static void init(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        sAppContext = app != null ? app : context;
        Net.init(sAppContext);
        if (sDiskCache == null) {
            synchronized (OnlineGallery.class) {
                if (sDiskCache == null) {
                    sDiskCache = new DiskCacheStore(sAppContext, "online_gallery");
                }
            }
        }
    }

    /** Marks the start of an online-gallery open so first-thumbnail latency is measured accurately. */
    public static void markGalleryOpened() {
        sGallerySessionStartMs = SystemClock.uptimeMillis();
        sFirstImageLogged.set(false);
    }

    /** Exposed for unit tests to inject a deterministic fetcher / disk store and reset caches. */
    static void resetForTest(DiskCacheStore diskCache, ByteFetcher fetcherOverride) {
        sDiskCache = diskCache;
        sFetcherOverride = fetcherOverride;
        THUMB_MEM_LRU.evictAll();
        synchronized (IN_FLIGHT_THUMBS) {
            IN_FLIGHT_THUMBS.clear();
        }
        synchronized (LIST_MEM_CACHE) {
            LIST_MEM_CACHE.clear();
        }
        sGallerySessionStartMs = 0L;
        sFirstImageLogged.set(false);
    }

    static Bitmap getCachedThumbForTest(String url) {
        return url == null ? null : THUMB_MEM_LRU.get(url);
    }

    static String serializeItemsJson(List<GalleryItem> items) {
        JSONObject root = new JSONObject();
        JSONArray arr = new JSONArray();
        if (items != null) {
            for (int i = 0; i < items.size(); i++) {
                GalleryItem it = items.get(i);
                if (it == null) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", it.id);
                    o.put("thumb", it.thumb);
                    o.put("url", it.url);
                    o.put("title", it.title);
                    arr.put(o);
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            root.put("items", arr);
        } catch (Throwable ignored) {
        }
        return root.toString();
    }

    public static String normalizeBase(String base) {
        if (base == null) return "";
        String trimmed = base.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    public static String buildGalleryUrl(String base, String mode, String query) {
        String norm = normalizeBase(base);
        if (norm.isEmpty()) return "";
        if ("daily".equals(mode)) {
            return norm + "/daily";
        }
        if ("search".equals(mode)) {
            String encoded = "";
            try {
                encoded = URLEncoder.encode(query == null ? "" : query.trim(), "UTF-8");
            } catch (Throwable ignored) {
                encoded = query == null ? "" : query.trim();
            }
            return norm + "/search?q=" + encoded;
        }
        return norm + "/recommend";
    }

    public static final String GITHUB_RELEASES_LATEST =
            "https://api.github.com/repos/chansLam/CarDeck/releases/latest";

    public static String buildUpdateUrl(String base, int versionCode) {
        String norm = normalizeBase(base);
        if (norm.isEmpty()) return "";
        return norm + "/update?version=" + versionCode;
    }

    /** Release asset slug for the package that is running. */
    public static String installedReleaseSlug() {
        boolean systemUi = com.android.systemui.BuildConfig.HAS_SYSTEMUI;
        boolean tv = com.android.systemui.BuildConfig.HAS_TV;
        if (systemUi && tv) return "full";
        if (systemUi) return "desktop-systemui";
        if (tv) return "desktop-tv";
        return "desktop";
    }

    /** Parses {@code {"items":[{"id","thumb","url","title"}]}}. Pure & unit-testable. */
    public static List<GalleryItem> parseItemsJson(String body) {
        List<GalleryItem> out = new ArrayList<GalleryItem>();
        if (body == null || body.trim().isEmpty()) {
            return out;
        }
        try {
            JSONObject root = new JSONObject(body);
            JSONArray arr = root.optJSONArray("items");
            if (arr == null) {
                return out;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                String id = obj.optString("id", "").trim();
                String thumb = obj.optString("thumb", "").trim();
                String url = obj.optString("url", "").trim();
                String title = obj.optString("title", "").trim();
                if (id.isEmpty()) id = "img_" + i;
                if (url.isEmpty() && !thumb.isEmpty()) url = thumb;
                if (thumb.isEmpty()) thumb = url;
                if (!url.isEmpty()) {
                    out.add(new GalleryItem(id, thumb, url, title));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "parseItemsJson failed: " + t);
        }
        return out;
    }

    /**
     * Parses Bing China {@code HPImageArchive.aspx?format=js} response. Pure & unit-testable.
     */
    public static List<GalleryItem> parseBingJson(String body) {
        List<GalleryItem> out = new ArrayList<GalleryItem>();
        if (body == null || body.trim().isEmpty()) {
            return out;
        }
        try {
            JSONObject root = new JSONObject(body);
            JSONArray images = root.optJSONArray("images");
            if (images == null) {
                return out;
            }
            for (int i = 0; i < images.length(); i++) {
                JSONObject img = images.optJSONObject(i);
                if (img == null) continue;
                String relUrl = img.optString("url", "").trim();
                String urlBase = img.optString("urlbase", "").trim();
                if (relUrl.isEmpty() && urlBase.isEmpty()) continue;
                String fullUrl = relUrl.isEmpty()
                        ? resolveBingUrl(urlBase + "_1920x1080.jpg")
                        : resolveBingUrl(relUrl);
                String thumbUrl = !urlBase.isEmpty()
                        ? resolveBingUrl(urlBase + "_480x360.jpg")
                        : fullUrl;
                String startDate = img.optString("startdate", "").trim();
                String id = startDate.isEmpty() ? ("bing_" + i) : ("bing_" + startDate);
                String title = img.optString("title", "").trim();
                if (title.isEmpty()) {
                    String cp = img.optString("copyright", "").trim();
                    int paren = cp.indexOf('(');
                    title = paren > 0 ? cp.substring(0, paren).trim() : cp;
                }
                if (title.isEmpty()) {
                    title = "必应每日壁纸";
                }
                out.add(new GalleryItem(id, thumbUrl, fullUrl, title));
            }
        } catch (Throwable t) {
            Log.w(TAG, "parseBingJson failed: " + t);
        }
        return out;
    }

    private static String resolveBingUrl(String path) {
        if (path == null) return "";
        String p = path.trim();
        if (p.startsWith("http://") || p.startsWith("https://")) {
            return p;
        }
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        return BING_CN_ORIGIN + p;
    }

    /**
     * Parses 360 Wallpaper ({@code wallpaper.apc.360.cn}) response. Pure & unit-testable.
     */
    public static List<GalleryItem> parse360WallpaperJson(String body) {
        List<GalleryItem> out = new ArrayList<GalleryItem>();
        if (body == null || body.trim().isEmpty()) {
            return out;
        }
        try {
            JSONObject root = new JSONObject(body);
            JSONArray data = root.optJSONArray("data");
            if (data == null) {
                return out;
            }
            for (int i = 0; i < data.length(); i++) {
                JSONObject obj = data.optJSONObject(i);
                if (obj == null) continue;
                String id = obj.optString("id", "").trim();
                String url = obj.optString("url", "").trim();
                String thumb = obj.optString("img_1024_768", "").trim();
                if (thumb.isEmpty()) {
                    thumb = obj.optString("url_thumb", "").trim();
                }
                if (url.isEmpty()) url = thumb;
                if (thumb.isEmpty()) thumb = url;
                if (url.isEmpty()) continue;
                if (id.isEmpty()) id = "w360_" + i;
                else id = "w360_" + id;
                String title = clean360Title(obj.optString("utag", ""), obj.optString("tag", ""));
                out.add(new GalleryItem(id, thumb, url, title));
            }
        } catch (Throwable t) {
            Log.w(TAG, "parse360WallpaperJson failed: " + t);
        }
        return out;
    }

    private static String clean360Title(String utag, String tag) {
        String raw = utag != null ? utag.trim() : "";
        if (!raw.isEmpty()) {
            String[] parts = raw.split("\\s+");
            if (parts.length > 0 && !parts[0].trim().isEmpty()) {
                return parts[0].trim();
            }
            return raw;
        }
        if (tag != null) {
            String cleaned = tag.replace("_全部_", "")
                    .replace("_category_", " ")
                    .replace("_", " ")
                    .trim();
            String[] parts = cleaned.split("\\s+");
            if (parts.length > 0 && !parts[0].trim().isEmpty()) {
                return parts[0].trim();
            }
        }
        return "精选风景壁纸";
    }

    /**
     * Parses 360 Image Search ({@code image.so.com/j}) response. Pure & unit-testable.
     */
    public static List<GalleryItem> parseSoSearchJson(String body) {
        List<GalleryItem> out = new ArrayList<GalleryItem>();
        if (body == null || body.trim().isEmpty()) {
            return out;
        }
        try {
            JSONObject root = new JSONObject(body);
            JSONArray list = root.optJSONArray("list");
            if (list == null) {
                return out;
            }
            for (int i = 0; i < list.length(); i++) {
                JSONObject obj = list.optJSONObject(i);
                if (obj == null) continue;
                String id = obj.optString("id", "").trim();
                String url = obj.optString("img", "").trim();
                String thumb = obj.optString("thumb", "").trim();
                if (thumb.isEmpty()) thumb = obj.optString("thumb_bak", "").trim();
                if (url.isEmpty()) url = thumb;
                if (thumb.isEmpty()) thumb = url;
                if (url.isEmpty()) continue;
                if (id.isEmpty()) id = "so_" + i;
                else if (id.length() > 16) id = "so_" + id.substring(0, 16);
                else id = "so_" + id;
                String title = obj.optString("title", "").trim();
                title = title.replaceAll("<[^>]+>", "").trim();
                if (title.isEmpty()) title = "高清壁纸";
                out.add(new GalleryItem(id, thumb, url, title));
            }
        } catch (Throwable t) {
            Log.w(TAG, "parseSoSearchJson failed: " + t);
        }
        return out;
    }

    /** Builds the Wallhaven free keyless search URL (reference: S311 WallpaperCatalog). */
    public static String buildWallhavenSearchUrl(String query, String sorting) {
        StringBuilder sb = new StringBuilder(WALLHAVEN_SEARCH_URL)
                .append("?purity=100&categories=100&atleast=1280x720&page=1");
        String sort = (sorting == null || sorting.trim().isEmpty()) ? "relevance" : sorting.trim();
        sb.append("&sorting=").append(sort);
        if (query != null && !query.trim().isEmpty()) {
            try {
                sb.append("&q=").append(URLEncoder.encode(query.trim(), "UTF-8"));
            } catch (Throwable ignored) {
            }
        }
        return sb.toString();
    }

    /** Maps common Chinese quick-tag queries to S311 Wallhaven English search keywords. */
    static String mapCategoryToWallhavenQuery(String raw) {
        if (raw == null) return "";
        String q = raw.trim();
        for (int i = 0; i < CATEGORY_LABELS.length; i++) {
            if (CATEGORY_LABELS[i].equals(q)) {
                return CATEGORY_QUERIES[i];
            }
        }
        return q;
    }

    /** Parses Wallhaven {@code /api/v1/search} JSON response. Pure & unit-testable. */
    public static List<GalleryItem> parseWallhavenJson(String body) {
        return parseWallhavenJson(body, MIN_WALLPAPER_W, MIN_WALLPAPER_H);
    }

    /** Parses Wallhaven JSON keeping widescreen images meeting {@code minW x minH}. */
    public static List<GalleryItem> parseWallhavenJson(String body, int minW, int minH) {
        List<GalleryItem> out = new ArrayList<GalleryItem>();
        if (body == null || body.trim().isEmpty()) {
            return out;
        }
        try {
            JSONObject root = new JSONObject(body);
            JSONArray data = root.optJSONArray("data");
            if (data == null) {
                return out;
            }
            for (int i = 0; i < data.length() && out.size() < 18; i++) {
                JSONObject obj = data.optJSONObject(i);
                if (obj == null) continue;
                String id = obj.optString("id", "").trim();
                String full = obj.optString("path", "").trim();
                int dimX = obj.optInt("dimension_x", 0);
                int dimY = obj.optInt("dimension_y", 0);
                if (full.isEmpty()) continue;
                if (dimX > 0 && dimY > 0 && (dimX < minW || dimY < minH)) {
                    continue;
                }
                JSONObject thumbs = obj.optJSONObject("thumbs");
                String thumb = thumbs != null ? thumbs.optString("large", "").trim() : "";
                if (thumb.isEmpty() && thumbs != null) {
                    thumb = thumbs.optString("original", "").trim();
                }
                if (thumb.isEmpty()) thumb = full;
                String res = obj.optString("resolution", "").trim();
                String title = res.isEmpty() ? ("Wallhaven #" + id) : res;
                out.add(new GalleryItem(
                        "wh_" + (id.isEmpty() ? String.valueOf(i) : id),
                        thumb,
                        full,
                        title));
            }
        } catch (Throwable t) {
            Log.w(TAG, "parseWallhavenJson failed: " + t);
        }
        return out;
    }

    private static boolean isMostlyAscii(String s) {
        if (s == null || s.isEmpty()) return false;
        int ascii = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < 128) ascii++;
        }
        return ascii * 2 >= s.length();
    }

    static String buildBuiltInSearchUrl(String query) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            q = DEFAULT_SEARCH_KEYWORD;
        } else if (!q.contains("壁纸")) {
            q = q + " 壁纸";
        }
        String encoded;
        try {
            encoded = URLEncoder.encode(q, "UTF-8");
        } catch (Throwable ignored) {
            encoded = q;
        }
        return SEARCH_360_BASE_URL + encoded;
    }

    /** Returns true only for HTTPS update manifest / APK download URLs. */
    public static boolean isSecureUpdateUrl(String url) {
        if (url == null) return false;
        String trimmed = url.trim();
        return trimmed.length() > 8 && trimmed.toLowerCase(Locale.US).startsWith("https://");
    }

    static String normalizeSha256(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        if (s.startsWith("sha256:")) {
            s = s.substring(7).trim();
        }
        if (s.isEmpty()) return "";
        if (s.length() != 64) return null;
        for (int i = 0; i < 64; i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) return null;
        }
        return s;
    }

    /** Extracts a 64-hex SHA-256 for {@code assetName} from SHA256SUMS.txt or release notes. */
    static String extractSha256ForAsset(String text, String assetName) {
        if (text == null || text.isEmpty() || assetName == null || assetName.isEmpty()) return "";
        String[] lines = text.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || !line.contains(assetName)) continue;
            // Format: "<64-hex>  <filename>" or "<64-hex> *<filename>" or "<filename>: <64-hex>"
            String[] tokens = line.split("[\\s:,=]+");
            for (int j = 0; j < tokens.length; j++) {
                String cand = normalizeSha256(tokens[j]);
                if (cand != null && cand.length() == 64) {
                    return cand;
                }
            }
        }
        return "";
    }

    /** Parses {@code {"version","url","notes","size","sha256"}}. Returns null when no update available. */
    public static UpdateInfo parseUpdateJson(String body) {
        if (body == null || body.trim().isEmpty()) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(body);
            String version = obj.optString("version", "").trim();
            String url = obj.optString("url", "").trim();
            String notes = obj.optString("notes", "").trim();
            long size = obj.optLong("size", 0L);
            if (version.isEmpty() || !isSecureUpdateUrl(url)) {
                return null;
            }
            String rawSha = obj.optString("sha256", "").trim();
            if (rawSha.isEmpty()) {
                rawSha = obj.optString("sha256sum", "").trim();
            }
            String sha256 = normalizeSha256(rawSha);
            if (sha256 == null) {
                Log.w(TAG, "parseUpdateJson rejected malformed sha256");
                return null;
            }
            return new UpdateInfo(version, url, notes, size, sha256);
        } catch (Throwable t) {
            Log.w(TAG, "parseUpdateJson failed: " + t);
            return null;
        }
    }

    /**
     * Picks this build's APK from a GitHub release payload. Returns null when the release is not
     * newer than {@code currentVersion}, uses a non-HTTPS URL, or has no matching asset.
     */
    public static UpdateInfo parseGithubRelease(String body, String currentVersion, String assetSlug) {
        if (body == null || body.trim().isEmpty() || assetSlug == null || assetSlug.trim().isEmpty()) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(body);
            String tag = root.optString("tag_name", "").trim();
            String version = tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
            if (version.isEmpty() || compareVersions(version, currentVersion) <= 0) {
                return null;
            }
            String marker = "-" + assetSlug.trim() + "-release.apk";
            JSONArray assets = root.optJSONArray("assets");
            if (assets == null) return null;
            String releaseBody = root.optString("body", "");
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) continue;
                String name = asset.optString("name", "");
                if (!name.endsWith(marker)) continue;
                String url = asset.optString("browser_download_url", "").trim();
                if (!isSecureUpdateUrl(url)) return null;
                String notes = firstLine(releaseBody);
                String rawSha = asset.optString("sha256", "").trim();
                if (rawSha.isEmpty()) {
                    rawSha = asset.optString("digest", "").trim();
                }
                String sha256 = normalizeSha256(rawSha);
                if (sha256 == null) {
                    sha256 = "";
                }
                if (sha256.isEmpty()) {
                    sha256 = extractSha256ForAsset(releaseBody, name);
                }
                return new UpdateInfo(version, url, notes, asset.optLong("size", 0L), sha256);
            }
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "parseGithubRelease failed: " + t);
            return null;
        }
    }

    /** Numeric dotted versions. A missing side is older. Suffixes such as {@code -avd} are ignored. */
    public static int compareVersions(String left, String right) {
        int[] a = versionParts(left);
        int[] b = versionParts(right);
        int length = Math.max(a.length, b.length);
        for (int i = 0; i < length; i++) {
            int av = i < a.length ? a[i] : 0;
            int bv = i < b.length ? b[i] : 0;
            if (av != bv) return av > bv ? 1 : -1;
        }
        return 0;
    }

    private static int[] versionParts(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.startsWith("v") || text.startsWith("V")) text = text.substring(1);
        int dash = text.indexOf('-');
        if (dash >= 0) text = text.substring(0, dash);
        if (text.isEmpty()) return new int[0];
        String[] pieces = text.split("\\.");
        int[] parts = new int[pieces.length];
        for (int i = 0; i < pieces.length; i++) {
            try {
                parts[i] = Integer.parseInt(pieces[i]);
            } catch (Throwable ignored) {
                parts[i] = 0;
            }
        }
        return parts;
    }

    private static String firstLine(String body) {
        if (body == null) return "";
        String line = body.trim();
        int newline = line.indexOf('\n');
        if (newline >= 0) line = line.substring(0, newline).trim();
        if (line.length() > 80) line = line.substring(0, 80);
        return line;
    }

    public static void fetchList(final String base, final String mode, final String query,
                                 final ListCallback cb) {
        final String norm = normalizeBase(base);
        final String cacheKey = "list|" + norm + "|" + (mode == null ? "" : mode)
                + "|" + (query == null ? "" : query.trim());
        final long nowMs = SystemClock.uptimeMillis();
        if (sGallerySessionStartMs == 0L) {
            markGalleryOpened();
        }

        // 1) Fast 5-minute in-memory cache hit for recommend/search/daily
        synchronized (LIST_MEM_CACHE) {
            pruneListCache(nowMs);
            ListCacheEntry cached = LIST_MEM_CACHE.get(cacheKey);
            if (cached != null && !cached.items.isEmpty()) {
                postList(cb, new ArrayList<GalleryItem>(cached.items), null);
                return;
            }
        }

        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                // 2) Instant disk-cached list on open, followed by silent background refresh
                boolean deliveredDiskCache = false;
                try {
                    DiskCacheStore disk = sDiskCache;
                    if (disk != null) {
                        byte[] raw = disk.get(cacheKey);
                        if (raw != null && raw.length > 0) {
                            List<GalleryItem> cachedItems = parseItemsJson(decodeUtf8(raw));
                            if (!cachedItems.isEmpty()) {
                                deliveredDiskCache = true;
                                postList(cb, cachedItems, null);
                            }
                        }
                    }

                    List<GalleryItem> items;
                    String lastError = null;
                    if (!norm.isEmpty()) {
                        String customUrl = buildGalleryUrl(norm, mode, query);
                        HttpResult r = httpGetBytes(customUrl, MAX_JSON_BYTES);
                        if (!r.ok) {
                            if (!deliveredDiskCache) {
                                postList(cb, new ArrayList<GalleryItem>(), r.errorMessage);
                            }
                            return;
                        }
                        items = parseItemsJson(decodeUtf8(r.bytes));
                        if (items.isEmpty() && !deliveredDiskCache) {
                            postList(cb, items, "暂无图片");
                            return;
                        }
                    } else {
                        // Built-in free keyless APIs: Bing CN + Wallhaven (S311) + 360 China CDN fallback
                        items = new ArrayList<GalleryItem>();
                        String q = query == null ? "" : query.trim();
                        if ("daily".equals(mode)) {
                            HttpResult r = httpGetBytes(BING_CN_DAILY_URL, MAX_JSON_BYTES);
                            if (r.ok) {
                                items = parseBingJson(decodeUtf8(r.bytes));
                            } else {
                                lastError = r.errorMessage;
                            }
                            if (items.isEmpty()) {
                                HttpResult fb = httpGetBytes(WALLPAPER_360_RECOMMEND_URL, MAX_JSON_BYTES);
                                if (fb.ok) {
                                    items = parse360WallpaperJson(decodeUtf8(fb.bytes));
                                }
                            }
                        } else if ("search".equals(mode)) {
                            String whQuery = mapCategoryToWallhavenQuery(q);
                            boolean tryWallhavenFirst = isMostlyAscii(whQuery);
                            if (tryWallhavenFirst) {
                                HttpResult wh = httpGetBytes(
                                        buildWallhavenSearchUrl(whQuery, "relevance"), MAX_JSON_BYTES);
                                if (wh.ok) {
                                    items = parseWallhavenJson(decodeUtf8(wh.bytes));
                                } else {
                                    lastError = wh.errorMessage;
                                }
                            }
                            if (items.isEmpty()) {
                                String searchUrl = buildBuiltInSearchUrl(q);
                                HttpResult r = httpGetBytes(searchUrl, MAX_JSON_BYTES);
                                if (r.ok) {
                                    items = parseSoSearchJson(decodeUtf8(r.bytes));
                                } else if (lastError == null) {
                                    lastError = r.errorMessage;
                                }
                            }
                            if (items.isEmpty() && !tryWallhavenFirst && !whQuery.isEmpty()) {
                                HttpResult wh = httpGetBytes(
                                        buildWallhavenSearchUrl(whQuery, "relevance"), MAX_JSON_BYTES);
                                if (wh.ok) {
                                    items = parseWallhavenJson(decodeUtf8(wh.bytes));
                                }
                            }
                            if (items.isEmpty()) {
                                HttpResult fb = httpGetBytes(BING_CN_DAILY_URL, MAX_JSON_BYTES);
                                if (fb.ok) {
                                    items = parseBingJson(decodeUtf8(fb.bytes));
                                }
                            }
                        } else {
                            // Recommend: S311 Wallhaven toplist/category -> 360 China CDN -> Bing CN
                            String whQuery = mapCategoryToWallhavenQuery(q);
                            String whUrl = buildWallhavenSearchUrl(
                                    whQuery.isEmpty() ? "wallpaper" : whQuery,
                                    whQuery.isEmpty() ? "toplist" : "relevance");
                            HttpResult wh = httpGetBytes(whUrl, MAX_JSON_BYTES);
                            if (wh.ok) {
                                items = parseWallhavenJson(decodeUtf8(wh.bytes));
                            } else {
                                lastError = wh.errorMessage;
                            }
                            if (items.isEmpty() && !q.isEmpty()
                                    && !"热门".equals(q) && !"wallpaper".equalsIgnoreCase(q)) {
                                HttpResult so = httpGetBytes(buildBuiltInSearchUrl(q), MAX_JSON_BYTES);
                                if (so.ok) {
                                    items = parseSoSearchJson(decodeUtf8(so.bytes));
                                }
                            }
                            if (items.isEmpty()) {
                                HttpResult r = httpGetBytes(WALLPAPER_360_RECOMMEND_URL, MAX_JSON_BYTES);
                                if (r.ok) {
                                    items = parse360WallpaperJson(decodeUtf8(r.bytes));
                                } else if (lastError == null) {
                                    lastError = r.errorMessage;
                                }
                            }
                            if (items.isEmpty()) {
                                HttpResult fb = httpGetBytes(BING_CN_DAILY_URL, MAX_JSON_BYTES);
                                if (fb.ok) {
                                    items = parseBingJson(decodeUtf8(fb.bytes));
                                } else if (lastError == null) {
                                    lastError = fb.errorMessage;
                                }
                            }
                        }
                    }

                    if (items.isEmpty()) {
                        if (!deliveredDiskCache) {
                            postList(cb, items, lastError != null ? lastError : "暂无图片，点击重试");
                        }
                        return;
                    }

                    synchronized (LIST_MEM_CACHE) {
                        LIST_MEM_CACHE.put(cacheKey, new ListCacheEntry(
                                new ArrayList<GalleryItem>(items), SystemClock.uptimeMillis()));
                        pruneListCache(SystemClock.uptimeMillis());
                    }
                    if (disk != null) {
                        try {
                            disk.putAsync(cacheKey, serializeItemsJson(items).getBytes("UTF-8"));
                        } catch (Throwable ignored) {
                        }
                    }
                    if (!deliveredDiskCache) {
                        postList(cb, items, null);
                    }
                } catch (RuntimeException failure) {
                    Log.w(TAG, "Gallery list failed: " + failure.getClass().getSimpleName());
                    if (!deliveredDiskCache) {
                        postList(cb, new ArrayList<GalleryItem>(), null);
                    }
                }
            }
        });
    }

    public static void loadThumb(final String url, final ThumbCallback cb) {
        if (url == null || url.trim().isEmpty() || cb == null) return;
        final String key = url.trim();

        // 1) In-memory 8 MB LRU hit
        Bitmap mem = THUMB_MEM_LRU.get(key);
        if (mem != null && !mem.isRecycled()) {
            logFirstThumbIfNeeded(true);
            final Bitmap hit = mem;
            MAIN.post(new Runnable() {
                @Override
                public void run() {
                    cb.onBitmap(hit);
                }
            });
            return;
        }

        // 2) In-flight URL deduplication: coalesce concurrent requests for the same URL
        synchronized (IN_FLIGHT_THUMBS) {
            List<ThumbCallback> waiters = IN_FLIGHT_THUMBS.get(key);
            if (waiters != null) {
                waiters.add(cb);
                return;
            }
            waiters = new ArrayList<ThumbCallback>(2);
            waiters.add(cb);
            IN_FLIGHT_THUMBS.put(key, waiters);
        }

        THUMBS.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap bmp = null;
                try {
                    bmp = readThumb(key);
                } catch (RuntimeException | OutOfMemoryError failure) {
                    // A failed request must release the URL so future scrolls can retry it.
                    Log.w(TAG, "Thumbnail failed: " + failure.getClass().getSimpleName());
                }
                final Bitmap result = bmp;
                final List<ThumbCallback> callbacks;
                synchronized (IN_FLIGHT_THUMBS) {
                    callbacks = IN_FLIGHT_THUMBS.remove(key);
                }
                if (callbacks == null || callbacks.isEmpty()) return;
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        for (int i = 0; i < callbacks.size(); i++) {
                            try {
                                callbacks.get(i).onBitmap(result);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                });
            }
        });
    }

    private static Bitmap readThumb(String key) {
        Bitmap bmp = null;
        boolean fromCache = false;
        DiskCacheStore disk = sDiskCache;
        if (disk != null) {
            byte[] cachedBytes = disk.get("thumb|" + key);
            if (cachedBytes != null && cachedBytes.length > 0) {
                bmp = decodeThumbBitmap(cachedBytes);
                if (bmp != null) {
                    fromCache = true;
                }
            }
        }
        if (bmp == null) {
            HttpResult r = httpGetBytes(key, MAX_THUMB_BYTES);
            if (r.ok && r.bytes != null && r.bytes.length > 0) {
                bmp = decodeThumbBitmap(r.bytes);
                if (bmp != null && disk != null) {
                    byte[] toCache = r.bytes.length <= DiskCacheStore.MAX_FILE_BYTES
                            ? r.bytes : compressJpeg(bmp, 82);
                    if (toCache != null) {
                        disk.putAsync("thumb|" + key, toCache);
                    }
                }
            }
        }
        if (bmp != null) {
            THUMB_MEM_LRU.put(key, bmp);
            logFirstThumbIfNeeded(fromCache);
        }
        return bmp;
    }

    static Bitmap decodeThumbBitmap(byte[] bytes) {
        return CarDeckBitmapUtils.decodeSampledBytes(
                bytes, THUMB_TARGET_W, THUMB_TARGET_H, Bitmap.Config.RGB_565, true);
    }

    private static byte[] compressJpeg(Bitmap bmp, int quality) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(32 * 1024);
            if (bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)) {
                return baos.toByteArray();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void logFirstThumbIfNeeded(boolean cached) {
        if (sFirstImageLogged.compareAndSet(false, true)) {
            long start = sGallerySessionStartMs;
            long elapsed = start > 0L ? Math.max(0L, SystemClock.uptimeMillis() - start) : 0L;
            Log.i(TAG, "WALLPAPER.firstImage=" + elapsed + " cached=" + cached);
        }
    }

    /** Downloads full wallpaper to {@code getFilesDir()/wallpapers/<id>.jpg}. */
    public static void downloadWallpaper(final Context context, final GalleryItem item,
                                         final DownloadCallback cb) {
        if (context == null || item == null || item.url == null || item.url.trim().isEmpty()) {
            postDownload(cb, null, "下载参数无效");
            return;
        }
        final Context app = context.getApplicationContext();
        Net.init(app);
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                File dir = new File(app.getFilesDir(), "wallpapers");
                if (!dir.exists()) {
                    dir.mkdirs();
                }
                String safeId = sanitizeFileToken(item.id);
                File target = new File(dir, safeId + ".jpg");
                String err = downloadToFile(item.url, target, MAX_IMAGE_BYTES, true);
                if (err != null && item.thumb != null && !item.thumb.equals(item.url)) {
                    // Fallback to thumb/CDN mirror if full URL failed
                    err = downloadToFile(item.thumb, target, MAX_IMAGE_BYTES, true);
                }
                if (err != null) {
                    postDownload(cb, null, err);
                } else {
                    postDownload(cb, target, null);
                }
            }
        });
    }

    /**
     * Uses a configured update server when one is set, otherwise the CarDeck GitHub Release.
     */
    public static void checkPreferredUpdate(final Context context, final String currentVersion,
                                            final int versionCode, final UpdateCallback cb) {
        if (context != null) {
            Context app = context.getApplicationContext();
            sAppContext = app != null ? app : context;
            Net.init(sAppContext);
        }
        String base = CarDeckSettings.getString(context, CarDeckSettings.KEY_UPDATE_BASE);
        if (normalizeBase(base).isEmpty()) {
            base = CarDeckSettings.getString(context, CarDeckSettings.KEY_ONLINE_BASE);
        }
        if (normalizeBase(base).isEmpty()) {
            checkGithubUpdate(currentVersion, cb);
            return;
        }
        checkUpdate(base, versionCode, cb);
    }

    /** Checks the CarDeck GitHub Release when no private update server is configured. */
    public static void checkGithubUpdate(final String currentVersion, final UpdateCallback cb) {
        final String slug = installedReleaseSlug();
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                HttpResult r = httpGetBytes(GITHUB_RELEASES_LATEST, MAX_JSON_BYTES, githubHeaders());
                if (!r.ok) {
                    String message = r.errorMessage;
                    if (message != null && message.contains("HTTP 404")) {
                        message = "还没有可安装的发行版本";
                    }
                    postUpdate(cb, null, message);
                    return;
                }
                String body = decodeUtf8(r.bytes);
                UpdateInfo info = parseGithubRelease(body, currentVersion, slug);
                if (info == null && githubAssetMissing(body, slug)) {
                    postUpdate(cb, null, "这个发行里没有当前组合的安装包");
                    return;
                }
                if (info != null && info.sha256.isEmpty()) {
                    String resolvedSha = fetchGithubSha256Sums(body, slug);
                    if (!resolvedSha.isEmpty()) {
                        info = new UpdateInfo(info.version, info.url, info.notes, info.size,
                                resolvedSha);
                    }
                }
                postUpdate(cb, info, info == null ? "已是最新版本" : null);
            }
        });
    }

    private static String fetchGithubSha256Sums(String releaseJson, String slug) {
        try {
            JSONObject root = new JSONObject(releaseJson);
            JSONArray assets = root.optJSONArray("assets");
            if (assets == null) return "";
            String marker = "-" + slug.trim() + "-release.apk";
            String assetName = "";
            String sumsUrl = "";
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) continue;
                String name = asset.optString("name", "").trim();
                if (name.endsWith(marker)) {
                    assetName = name;
                } else if ("SHA256SUMS.txt".equalsIgnoreCase(name)
                        || "SHA256SUMS".equalsIgnoreCase(name)) {
                    String dl = asset.optString("browser_download_url", "").trim();
                    if (isSecureUpdateUrl(dl)) {
                        sumsUrl = dl;
                    }
                }
            }
            if (assetName.isEmpty() || sumsUrl.isEmpty()) return "";
            HttpResult r = httpGetBytes(sumsUrl, MAX_SHA256SUMS_BYTES);
            if (!r.ok || r.bytes == null || r.bytes.length == 0) return "";
            return extractSha256ForAsset(decodeUtf8(r.bytes), assetName);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static boolean githubAssetMissing(String body, String slug) {
        try {
            JSONObject root = new JSONObject(body);
            String tag = root.optString("tag_name", "").trim();
            String version = tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
            if (version.isEmpty()) return false;
            JSONArray assets = root.optJSONArray("assets");
            if (assets == null) return true;
            String marker = "-" + slug + "-release.apk";
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset != null && asset.optString("name", "").endsWith(marker)) return false;
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Map<String, String> githubHeaders() {
        Map<String, String> headers = defaultHeaders();
        headers.put("User-Agent", "CarDeck");
        headers.put("Accept", "application/vnd.github+json");
        return headers;
    }

    public static void checkUpdate(final String base, final int versionCode,
                                   final UpdateCallback cb) {
        final String norm = normalizeBase(base);
        if (norm.isEmpty()) {
            postUpdate(cb, null, "未配置更新服务器");
            return;
        }
        final String url = buildUpdateUrl(norm, versionCode);
        if (!isSecureUpdateUrl(url)) {
            postUpdate(cb, null, "更新服务器地址必须使用 HTTPS");
            return;
        }
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                HttpResult r = httpGetBytes(url, MAX_JSON_BYTES);
                if (!r.ok) {
                    postUpdate(cb, null, r.errorMessage);
                    return;
                }
                UpdateInfo info = parseUpdateJson(decodeUtf8(r.bytes));
                if (info == null) {
                    postUpdate(cb, null, "已是最新版本");
                } else {
                    postUpdate(cb, info, null);
                }
            }
        });
    }

    /** Downloads APK to app-private {@code filesDir/updates/cardeck-<version>.apk}. */
    public static void downloadUpdateApk(final UpdateInfo info, final DownloadCallback cb) {
        downloadUpdateApk(sAppContext, info, cb);
    }

    /**
     * Streams the update APK directly to app-private {@code filesDir/updates/} over HTTPS,
     * verifying optional SHA-256 and setting {@code 0711}/{@code 0644} permissions for API 19
     * {@code system_server}.
     */
    public static void downloadUpdateApk(final Context context, final UpdateInfo info,
                                         final DownloadCallback cb) {
        if (info == null || !isSecureUpdateUrl(info.url)) {
            postDownload(cb, null, "下载地址无效或未使用 HTTPS");
            return;
        }
        final Context app = context != null
                ? (context.getApplicationContext() != null ? context.getApplicationContext() : context)
                : sAppContext;
        if (app == null) {
            postDownload(cb, null, "应用存储不可用");
            return;
        }
        Net.init(app);
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                File filesDir = app.getFilesDir();
                File dir = new File(filesDir, "updates");
                if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
                    postDownload(cb, null, "无法创建更新目录");
                    return;
                }
                File target = new File(dir, "cardeck-" + sanitizeFileToken(info.version) + ".apk");
                Net.DownloadResult r = Net.downloadToFile(
                        info.url, defaultHeaders(), target, MAX_APK_BYTES,
                        HTTP_CONNECT_TIMEOUT_MS, APK_READ_TIMEOUT_MS, true);
                if (!r.ok() || r.bytesWritten <= 0L) {
                    if (r.status <= 0 || r.status >= 500) {
                        r = Net.downloadToFile(
                                info.url, defaultHeaders(), target, MAX_APK_BYTES,
                                HTTP_CONNECT_TIMEOUT_MS, APK_READ_TIMEOUT_MS, true);
                    }
                }
                if (!r.ok() || r.bytesWritten <= 0L) {
                    if (target.exists()) target.delete();
                    if (r.status > 0) {
                        postDownload(cb, null, "下载失败 (HTTP " + r.status + ")");
                    } else {
                        Log.w(TAG, "update APK download failed " + info.url + ": " + r);
                        postDownload(cb, null, "网络不可用");
                    }
                    return;
                }
                if (!info.sha256.isEmpty() && !info.sha256.equalsIgnoreCase(r.sha256Hex)) {
                    target.delete();
                    Log.w(TAG, "update APK sha256 mismatch expected=" + info.sha256
                            + " actual=" + r.sha256Hex);
                    postDownload(cb, null, "安装包校验失败");
                    return;
                }
                prepareApkPermissionsForSystemServer(filesDir, dir, target);
                postDownload(cb, target, null);
            }
        });
    }

    /** Sets 0711 on app-private dirs and 0644 on the APK so API 19 system_server can read it. */
    static void prepareApkPermissionsForSystemServer(File appFilesDir, File subDir, File apk) {
        try {
            if (appFilesDir != null && appFilesDir.isDirectory()) {
                appFilesDir.setExecutable(true, false);
            }
            if (subDir != null && subDir.isDirectory()) {
                subDir.setReadable(false, false);
                subDir.setWritable(false, false);
                subDir.setExecutable(true, false);
                subDir.setReadable(true, true);
                subDir.setWritable(true, true);
                subDir.setExecutable(true, true);
            }
            if (apk != null && apk.isFile()) {
                apk.setWritable(false, false);
                apk.setExecutable(false, false);
                apk.setReadable(true, false);
                apk.setWritable(true, true);
            }
        } catch (Throwable ignored) {
        }
    }

    static String sanitizeFileToken(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "file";
        return raw.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private static String decodeUtf8(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        try {
            return new String(bytes, "UTF-8");
        } catch (Throwable t) {
            return new String(bytes);
        }
    }

    static final class HttpResult {
        final boolean ok;
        final byte[] bytes;
        final String errorMessage;

        HttpResult(boolean ok, byte[] bytes, String errorMessage) {
            this.ok = ok;
            this.bytes = bytes;
            this.errorMessage = errorMessage;
        }
    }

    private static Map<String, String> defaultHeaders() {
        Map<String, String> h = new HashMap<String, String>();
        h.put("Accept", "*/*");
        h.put("Connection", "keep-alive");
        return h;
    }

    private static HttpResult httpGetBytes(String urlStr, int maxBytes) {
        return httpGetBytes(urlStr, maxBytes, defaultHeaders());
    }

    private static HttpResult httpGetBytes(String urlStr, int maxBytes, Map<String, String> headers) {
        ByteFetcher override = sFetcherOverride;
        if (override != null) {
            return override.fetch(urlStr, maxBytes);
        }
        Net.Result last = null;
        for (int attempt = 0; attempt <= MAX_HTTP_RETRIES; attempt++) {
            Net.Result r = Net.get(urlStr, headers, "UTF-8", maxBytes,
                    HTTP_CONNECT_TIMEOUT_MS, HTTP_READ_TIMEOUT_MS);
            last = r;
            if (r.ok()) {
                return new HttpResult(true, r.body, null);
            }
            if (r.status >= 400 && r.status < 500) {
                break; // client error, do not retry
            }
        }
        if (last != null && last.status > 0) {
            return new HttpResult(false, null, "加载失败 (HTTP " + last.status + ")，点击重试");
        }
        Log.w(TAG, "HTTP GET failed " + urlStr + ": " + last);
        return new HttpResult(false, null, "网络不可用，点击重试");
    }

    private static String downloadToFile(String urlStr, File target, int maxBytes) {
        return downloadToFile(urlStr, target, maxBytes, false);
    }

    private static String downloadToFile(String urlStr, File target, int maxBytes,
                                         boolean validateImage) {
        Net.DownloadResult r = Net.downloadToFile(
                urlStr, defaultHeaders(), target, maxBytes,
                HTTP_CONNECT_TIMEOUT_MS, HTTP_READ_TIMEOUT_MS, false);
        if (!r.ok() || r.bytesWritten <= 0L) {
            // Retry once on transient network/5xx failure
            if (r.status <= 0 || r.status >= 500) {
                r = Net.downloadToFile(
                        urlStr, defaultHeaders(), target, maxBytes,
                        HTTP_CONNECT_TIMEOUT_MS, HTTP_READ_TIMEOUT_MS, false);
            }
        }
        if (!r.ok() || r.bytesWritten <= 0L) {
            if (r.status > 0) {
                return "下载失败 (HTTP " + r.status + ")";
            }
            Log.w(TAG, "download failed " + urlStr + ": " + r);
            return "网络不可用";
        }
        if (validateImage) {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(target.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                target.delete();
                Log.w(TAG, "downloaded file is not a valid image: " + urlStr);
                return "图片格式无效";
            }
            // Downscale oversized 4K wallpapers via inSampleSize + RGB_565 so eMMC and launcher RAM stay low
            int sample = CarDeckBitmapUtils.computeInSampleSize(
                    bounds.outWidth, bounds.outHeight, FULL_TARGET_W, FULL_TARGET_H);
            if (sample > 1) {
                try {
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inSampleSize = sample;
                    opts.inPreferredConfig = Bitmap.Config.RGB_565;
                    Bitmap scaled = BitmapFactory.decodeFile(target.getAbsolutePath(), opts);
                    if (scaled != null) {
                        byte[] reencoded = compressJpeg(scaled, 88);
                        scaled.recycle();
                        if (reencoded != null && reencoded.length > 0
                                && reencoded.length < target.length()) {
                            CarDeckIo.writeAtomic(target, reencoded);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static void postList(final ListCallback cb, final List<GalleryItem> items,
                                 final String msg) {
        if (cb == null) return;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                cb.onResult(items, msg);
            }
        });
    }

    private static void postDownload(final DownloadCallback cb, final File file, final String msg) {
        if (cb == null) return;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                cb.onResult(file, msg);
            }
        });
    }

    private static void postUpdate(final UpdateCallback cb, final UpdateInfo info, final String msg) {
        if (cb == null) return;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                cb.onResult(info, msg);
            }
        });
    }
}
