package com.android.systemui.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.util.Log;

import com.android.systemui.net.Net;
import com.android.systemui.perf.CarDeckBgPool;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * Manages Mainland China &amp; HK/MO/TW free M3U live sources (all reachable from mainland China
 * via domestic domains, jsDelivr CDN, and gh-proxy mirrors), custom user M3U URLs, cached channel
 * lists, and favorite channels.
 */
public final class TvSourceRepository {

    private static final String TAG = "CarDeck.TvRepo";
    private static final String PREFS = "cardeck_tv_prefs";
    private static final String KEY_SOURCE_ID = "selected_source_id";
    private static final String KEY_CUSTOM_URL = "custom_m3u_url";
    private static final String KEY_FAVORITES = "favorite_channels_json";
    private static final String KEY_CACHE_PREFIX = "cache_v1_";
    /** Disk JSON channel cache under context.getCacheDir() (version + mtime, <= 2 MB). */
    public static final String CACHE_FILE_NAME = "tv_channels.json";
    public static final int CACHE_SCHEMA_VERSION = 1;
    private static final int MAX_CACHE_FILE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_M3U_BYTES = 4 * 1024 * 1024;
    private static final Executor CACHE_WRITER = CarDeckBgPool.newSerialExecutor();

    public static final String SOURCE_RECOMMENDED = "recommended";
    public static final String SOURCE_GUOVIN      = "guovin";
    public static final String SOURCE_SUXUANG     = "suxuang";
    public static final String SOURCE_ZBDS        = "zbds";
    public static final String SOURCE_HKMOTW      = "hkmotw";
    public static final String SOURCE_CUSTOM      = "custom";

    public static final class SourcePreset {
        public final String id;
        public final String label;
        public final String description;
        /** Each entry is { url, forcedCategoryOrEmpty }. Multiple URLs are merged in order. */
        public final String[][] feeds;

        SourcePreset(String id, String label, String description, String[][] feeds) {
            this.id = id;
            this.label = label;
            this.description = description;
            this.feeds = feeds;
        }
    }

    /**
     * Curated free M3U presets verified reachable from China (IPv4-first, multi-mirror fallback).
     */
    public static final List<SourcePreset> PRESETS;

    static {
        List<SourcePreset> list = new ArrayList<SourcePreset>();
        // 1. Recommended combined feed: Mainland CCTV + Satellite + Local + HK/MO/TW
        list.add(new SourcePreset(
                SOURCE_RECOMMENDED,
                "综合推荐 (内地+港澳台)",
                "自动聚合国内高速源 + 港澳台频道，单台多线路自动切换",
                new String[][]{
                        {"https://cdn.jsdelivr.net/gh/Guovin/iptv-api@gd/output/result.m3u", ""},
                        {"https://live.zbds.top/tv/iptv4.m3u", ""},
                        {"https://cdn.jsdelivr.net/gh/suxuang/myIPTV@main/ipv4.m3u", ""},
                        {"https://cdn.jsdelivr.net/gh/iptv-org/iptv@master/streams/hk.m3u", TvM3uParser.CAT_HKMOTW},
                        {"https://cdn.jsdelivr.net/gh/iptv-org/iptv@master/streams/mo.m3u", TvM3uParser.CAT_HKMOTW},
                        {"https://cdn.jsdelivr.net/gh/iptv-org/iptv@master/streams/tw.m3u", TvM3uParser.CAT_HKMOTW},
                }
        ));
        // 2. Guovin IPv4 auto-tested feed (with gh-proxy mirror)
        list.add(new SourcePreset(
                SOURCE_GUOVIN,
                "Guovin 国内测速源",
                "每日自动测速更新，覆盖央视、卫视、各省地方与港澳台",
                new String[][]{
                        {"https://cdn.jsdelivr.net/gh/Guovin/iptv-api@gd/output/result.m3u", ""},
                        {"https://gh-proxy.com/https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/result.m3u", ""},
                }
        ));
        // 3. Suxuang myIPTV IPv4 (rich HK/MO/TW + 4K + CCTV + Satellite)
        list.add(new SourcePreset(
                SOURCE_SUXUANG,
                "myIPTV 精选 (含港澳台)",
                "包含央视、卫视、港澳台翡翠/凤凰/中天等丰富频道",
                new String[][]{
                        {"https://cdn.jsdelivr.net/gh/suxuang/myIPTV@main/ipv4.m3u", ""},
                        {"https://gh-proxy.com/https://raw.githubusercontent.com/suxuang/myIPTV/main/ipv4.m3u", ""},
                }
        ));
        // 4. ZBDS domestic direct IPv4 feed
        list.add(new SourcePreset(
                SOURCE_ZBDS,
                "ZBDS 国内直连源",
                "国内直连域名，无需 CDN 镜像，适合央视与卫视",
                new String[][]{
                        {"https://live.zbds.top/tv/iptv4.m3u", ""},
                        {"https://cdn.jsdelivr.net/gh/vbskycn/iptv@master/tv/iptv4.m3u", ""},
                }
        ));
        // 5. Dedicated HK / MO / TW feed
        list.add(new SourcePreset(
                SOURCE_HKMOTW,
                "港澳台专线",
                "香港 / 澳门 / 台湾公开直播源聚合",
                new String[][]{
                        {"https://cdn.jsdelivr.net/gh/iptv-org/iptv@master/streams/hk.m3u", TvM3uParser.CAT_HKMOTW},
                        {"https://cdn.jsdelivr.net/gh/iptv-org/iptv@master/streams/mo.m3u", TvM3uParser.CAT_HKMOTW},
                        {"https://cdn.jsdelivr.net/gh/iptv-org/iptv@master/streams/tw.m3u", TvM3uParser.CAT_HKMOTW},
                        {"https://cdn.jsdelivr.net/gh/hujingguang/ChinaIPTV@main/cnTV_AutoUpdate.m3u8", ""},
                }
        ));
        // 6. User custom M3U URL
        list.add(new SourcePreset(
                SOURCE_CUSTOM,
                "自定义 M3U 源",
                "输入任意可访问的 .m3u / .m3u8 / .txt 订阅地址",
                new String[0][]
        ));
        PRESETS = Collections.unmodifiableList(list);
    }

    private final Context mContext;
    private final SharedPreferences mPrefs;
    private Set<String> mFavorites;

    public TvSourceRepository(Context context) {
        mContext = context.getApplicationContext();
        mPrefs = mContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public String getSelectedSourceId() {
        return mPrefs.getString(KEY_SOURCE_ID, SOURCE_RECOMMENDED);
    }

    public void setSelectedSourceId(String id) {
        if (!TextUtils.isEmpty(id)) {
            mPrefs.edit().putString(KEY_SOURCE_ID, id).apply();
        }
    }

    public String getCustomUrl() {
        return mPrefs.getString(KEY_CUSTOM_URL, "");
    }

    public void setCustomUrl(String url) {
        mPrefs.edit().putString(KEY_CUSTOM_URL, url == null ? "" : url.trim()).apply();
    }

    public static SourcePreset findPreset(String id) {
        for (SourcePreset p : PRESETS) {
            if (p.id.equals(id)) return p;
        }
        return PRESETS.get(0);
    }

    // ------------------------------------------------------------------ Favorites

    public synchronized Set<String> getFavorites() {
        if (mFavorites == null) {
            mFavorites = new LinkedHashSet<String>();
            String raw = mPrefs.getString(KEY_FAVORITES, "");
            if (!TextUtils.isEmpty(raw)) {
                try {
                    JSONArray arr = new JSONArray(raw);
                    for (int i = 0; i < arr.length(); i++) {
                        String n = arr.optString(i, "");
                        if (!n.isEmpty()) mFavorites.add(n);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return mFavorites;
    }

    public synchronized boolean isFavorite(String channelName) {
        if (TextUtils.isEmpty(channelName)) return false;
        return getFavorites().contains(TvM3uParser.normalizeKey(channelName));
    }

    public synchronized boolean toggleFavorite(String channelName) {
        if (TextUtils.isEmpty(channelName)) return false;
        String key = TvM3uParser.normalizeKey(channelName);
        Set<String> favs = getFavorites();
        boolean added;
        if (favs.contains(key)) {
            favs.remove(key);
            added = false;
        } else {
            favs.add(key);
            added = true;
        }
        JSONArray arr = new JSONArray();
        for (String f : favs) arr.put(f);
        mPrefs.edit().putString(KEY_FAVORITES, arr.toString()).apply();
        return added;
    }

    // ------------------------------------------------------------------ Network Fetch & Cache

    public static final class LoadResult {
        public final List<TvM3uParser.Channel> channels;
        public final boolean fromCache;
        // Only a cache hit before any network attempt needs a background refresh.
        final boolean refreshNeeded;
        public final int feedsOk;
        public final int feedsTotal;
        public final String message;

        LoadResult(List<TvM3uParser.Channel> channels, boolean fromCache,
                   int feedsOk, int feedsTotal, String message, boolean refreshNeeded) {
            this.refreshNeeded = refreshNeeded;
            this.channels = channels;
            this.fromCache = fromCache;
            this.feedsOk = feedsOk;
            this.feedsTotal = feedsTotal;
            this.message = message;
        }
    }

    /**
     * Fetches and parses the selected M3U source on a background thread using CarDeck {@link Net}
     * (Conscrypt TLS 1.2/1.3 + updated bundled Mozilla CA roots, IPv4-first). Falls back to cached
     * channels or built-in starter channels if offline.
     */
    public LoadResult fetchChannels(String sourceId, boolean forceNetwork) {
        Net.init(mContext);
        SourcePreset preset = findPreset(sourceId);
        List<String[]> feeds = new ArrayList<String[]>();
        // Capture the address once: it can change while a feed is being fetched.
        String custom = SOURCE_CUSTOM.equals(preset.id) ? getCustomUrl() : null;
        if (custom != null) {
            if (!TextUtils.isEmpty(custom)) {
                feeds.add(new String[]{custom, ""});
            }
        } else {
            Collections.addAll(feeds, preset.feeds);
        }

        if (!forceNetwork) {
            List<TvM3uParser.Channel> cached = loadCached(preset.id, custom);
            if (!cached.isEmpty()) {
                return new LoadResult(cached, true, 0, feeds.size(), "已从本地缓存加载", true);
            }
        }

        Map<String, TvM3uParser.Channel> merged = new LinkedHashMap<String, TvM3uParser.Channel>();
        int ok = 0;
        boolean stopOnFirstSuccess = SOURCE_GUOVIN.equals(preset.id)
                || SOURCE_SUXUANG.equals(preset.id)
                || SOURCE_ZBDS.equals(preset.id);

        for (String[] feed : feeds) {
            String url = feed[0];
            String forcedCat = feed.length > 1 ? feed[1] : "";
            Net.Result r = Net.get(url, null, "UTF-8", MAX_M3U_BYTES);
            if (r.ok() && !TextUtils.isEmpty(r.text)) {
                int before = merged.size();
                TvM3uParser.mergeInto(merged, r.text, forcedCat);
                if (merged.size() > before || !merged.isEmpty()) {
                    ok++;
                    if (stopOnFirstSuccess) {
                        break;
                    }
                }
            } else {
                Log.w(TAG, "M3U feed failed source=" + preset.id + " status=" + r.status);
            }
        }

        List<TvM3uParser.Channel> result = new ArrayList<TvM3uParser.Channel>(merged.values());
        if (!result.isEmpty()) {
            saveCache(preset.id, custom, result);
            return new LoadResult(result, false, ok, feeds.size(),
                    "已更新 " + result.size() + " 个频道", false);
        }

        // Fallback to cache, then built-in verified starter list
        List<TvM3uParser.Channel> cached = loadCached(preset.id, custom);
        if (!cached.isEmpty()) {
            return new LoadResult(cached, true, 0, feeds.size(), "网络加载失败，已使用上次缓存", false);
        }
        List<TvM3uParser.Channel> fallback = builtInFallbackChannels();
        return new LoadResult(fallback, true, 0, feeds.size(), "网络不可用，已加载内置备用频道", false);
    }

    /** Small verified starter list so the player is usable even on a cold offline launch. */
    public static List<TvM3uParser.Channel> builtInFallbackChannels() {
        List<TvM3uParser.Channel> list = new ArrayList<TvM3uParser.Channel>();
        addBuiltIn(list, "CCTV-1 综合", TvM3uParser.CAT_CCTV,
                "http://63.141.230.178:82/gslb/zbdq5.m3u8?id=cctv1hd",
                "http://38.75.136.137:98/gslb/dsdqbv/cctv1hd.m3u8?auth=test20251009");
        addBuiltIn(list, "CCTV-13 新闻", TvM3uParser.CAT_CCTV,
                "http://ali-m-l.cztv.com/channels/lantian/channel21/1080p.m3u8");
        addBuiltIn(list, "浙江卫视", TvM3uParser.CAT_SATELLITE,
                "https://ali-m-l.cztv.com/channels/lantian/channel001/1080p.m3u8",
                "http://63.141.230.178:82/gslb/zbdq5.m3u8?id=zjwshd");
        addBuiltIn(list, "东方卫视", TvM3uParser.CAT_SATELLITE,
                "http://bp-resource-dfl.bestv.cn/148/3/video.m3u8");
        addBuiltIn(list, "翡翠台", TvM3uParser.CAT_HKMOTW,
                "http://r.jdshipin.com/62WM7");
        addBuiltIn(list, "澳视澳门 (TDM)", TvM3uParser.CAT_HKMOTW,
                "https://live3.tdm.com.mo/ch3/ch3.live/playlist.m3u8");
        return list;
    }

    private static void addBuiltIn(List<TvM3uParser.Channel> list, String name, String cat, String... urls) {
        TvM3uParser.Channel ch = new TvM3uParser.Channel(name, cat, cat, "");
        for (String u : urls) {
            ch.addSource(u, "", "");
        }
        list.add(ch);
    }

    /** Returns the disk JSON cache file ({@code <cacheDir>/tv_channels.json}). */
    public File getCacheFile() {
        File cacheDir = mContext.getCacheDir();
        return new File(cacheDir != null ? cacheDir : mContext.getFilesDir(), CACHE_FILE_NAME);
    }

    /** Public helper for unit tests and diagnostics to inspect cached channels immediately. */
    public List<TvM3uParser.Channel> loadCachedChannels(String sourceId) {
        return loadCached(sourceId, SOURCE_CUSTOM.equals(sourceId) ? getCustomUrl() : null);
    }

    /** Persists a channel list into {@code <cacheDir>/tv_channels.json} synchronously (for tests/CLI). */
    public void saveCacheSync(String sourceId, List<TvM3uParser.Channel> channels) {
        writeCacheToDisk(sourceId, SOURCE_CUSTOM.equals(sourceId) ? getCustomUrl() : null, channels);
    }

    private void saveCache(final String sourceId, final String custom, final List<TvM3uParser.Channel> channels) {
        final List<TvM3uParser.Channel> snapshot = new ArrayList<TvM3uParser.Channel>(channels);
        CACHE_WRITER.execute(new Runnable() {
            @Override
            public void run() {
                writeCacheToDisk(sourceId, custom, snapshot);
            }
        });
    }

    private synchronized void writeCacheToDisk(String sourceId, String custom, List<TvM3uParser.Channel> channels) {
        try {
            File file = getCacheFile();
            JSONObject root = readRootJson(file);
            root.put("version", CACHE_SCHEMA_VERSION);
            root.put("mtime", System.currentTimeMillis());
            JSONObject sourcesObj = root.optJSONObject("sources");
            if (sourcesObj == null) {
                sourcesObj = new JSONObject();
                root.put("sources", sourcesObj);
            }
            int limit = Math.min(channels.size(), 800);
            JSONArray arr = new JSONArray();
            for (int i = 0; i < limit; i++) {
                TvM3uParser.Channel ch = channels.get(i);
                JSONObject o = new JSONObject();
                o.put("n", ch.name);
                o.put("c", ch.category);
                o.put("g", ch.groupTitle);
                JSONArray srcs = new JSONArray();
                int maxSrc = Math.min(ch.sources.size(), 5);
                for (int k = 0; k < maxSrc; k++) {
                    TvM3uParser.StreamSource s = ch.sources.get(k);
                    JSONObject so = new JSONObject();
                    so.put("u", s.url);
                    if (!s.userAgent.isEmpty()) so.put("ua", s.userAgent);
                    if (!s.referer.isEmpty()) so.put("rf", s.referer);
                    srcs.put(so);
                }
                o.put("s", srcs);
                arr.put(o);
            }
            JSONObject entry = new JSONObject();
            entry.put("mtime", System.currentTimeMillis());
            if (custom != null) {
                if (custom.isEmpty() || !custom.equals(getCustomUrl())) return;
                entry.put("addressDigest", addressDigest(custom));
            }
            entry.put("channels", arr);
            sourcesObj.put(sourceId, entry);

            byte[] bytes = root.toString().getBytes("UTF-8");
            if (bytes.length > MAX_CACHE_FILE_BYTES) {
                // Keep only the current source if multiple sources pushed the file over 2 MB
                JSONObject trimmed = new JSONObject();
                trimmed.put("version", CACHE_SCHEMA_VERSION);
                trimmed.put("mtime", System.currentTimeMillis());
                JSONObject single = new JSONObject();
                single.put(sourceId, entry);
                trimmed.put("sources", single);
                bytes = trimmed.toString().getBytes("UTF-8");
            }
            if (bytes.length > MAX_CACHE_FILE_BYTES) {
                Log.w(TAG, "saveCache skipped: payload exceeds 2 MB (" + bytes.length + ")");
                return;
            }
            com.android.systemui.core.storage.CarDeckIo.writeAtomic(file, bytes);
        } catch (Throwable t) {
            Log.w(TAG, "saveCache failed", t);
        }
    }

    private static String addressDigest(String address) throws java.security.NoSuchAlgorithmException {
        return com.android.systemui.core.util.CarDeckUtils.toHexLower(
                java.security.MessageDigest.getInstance("SHA-256")
                        .digest(address.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private List<TvM3uParser.Channel> loadCached(String sourceId, String custom) {
        List<TvM3uParser.Channel> out = loadCachedFromDisk(sourceId, custom);
        if (custom != null || !out.isEmpty()) {
            return out;
        }
        // Fallback migration read from legacy SharedPreferences if disk JSON not written yet
        String raw = mPrefs.getString(KEY_CACHE_PREFIX + sourceId, "");
        if (TextUtils.isEmpty(raw)) return out;
        try {
            parseChannelArray(new JSONArray(raw), out);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private synchronized List<TvM3uParser.Channel> loadCachedFromDisk(String sourceId, String custom) {
        List<TvM3uParser.Channel> out = new ArrayList<TvM3uParser.Channel>();
        File file = getCacheFile();
        try {
            JSONObject root = readRootJson(file);
            JSONObject sourcesObj = root.optJSONObject("sources");
            if (sourcesObj == null) return out;
            JSONObject entry = sourcesObj.optJSONObject(sourceId);
            if (entry == null) return out;
            if (custom != null && (custom.isEmpty()
                    || !addressDigest(custom).equals(entry.optString("addressDigest")))) return out;
            JSONArray arr = entry.optJSONArray("channels");
            if (arr != null) {
                parseChannelArray(arr, out);
            }
        } catch (Throwable t) {
            Log.w(TAG, "loadCachedFromDisk failed", t);
        }
        return out;
    }

    private static JSONObject readRootJson(File file) {
        if (file == null || !file.isFile() || file.length() <= 0L
                || file.length() > MAX_CACHE_FILE_BYTES) {
            return new JSONObject();
        }
        try {
            byte[] data = com.android.systemui.core.storage.CarDeckIo.readFileBytesQuietly(file);
            if (data == null || data.length == 0) {
                return new JSONObject();
            }
            JSONObject root = new JSONObject(new String(data, "UTF-8"));
            // A write must not relabel other sources from an incompatible schema.
            return root.optInt("version", 0) == CACHE_SCHEMA_VERSION ? root : new JSONObject();
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }

    private static void parseChannelArray(JSONArray arr, List<TvM3uParser.Channel> out) {
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String name = o.optString("n", "");
            String cat = o.optString("c", TvM3uParser.CAT_OTHER);
            String grp = o.optString("g", "");
            if (name.isEmpty()) continue;
            TvM3uParser.Channel ch = new TvM3uParser.Channel(name, cat, grp, "");
            JSONArray srcs = o.optJSONArray("s");
            if (srcs != null) {
                for (int k = 0; k < srcs.length(); k++) {
                    JSONObject so = srcs.optJSONObject(k);
                    if (so == null) continue;
                    ch.addSource(so.optString("u", ""), so.optString("ua", ""), so.optString("rf", ""));
                }
            }
            if (!ch.sources.isEmpty()) {
                out.add(ch);
            }
        }
    }
}
