package com.android.systemui.tv;

import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Streaming-friendly M3U / M3U8 &amp; TVBox-TXT channel playlist parser and category classifier
 * for Mainland China (央视 / 卫视 / 地方) and HK / MO / TW (港澳台) live IPTV playlists.
 */
public final class TvM3uParser {

    private static final String TAG = "CarDeck.TvParser";
    private static final Pattern PATTERN_META_DATE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}.*");
    private static final Pattern PATTERN_CLEAN_TAG = Pattern.compile("\\s*\\[(?:Geo-blocked|Not 24/7)\\]");

    public static final String CAT_ALL      = "全部";
    public static final String CAT_FAV      = "收藏";
    public static final String CAT_CCTV     = "央视";
    public static final String CAT_SATELLITE = "卫视";
    public static final String CAT_HKMOTW   = "港澳台";
    public static final String CAT_LOCAL    = "地方";
    public static final String CAT_OTHER    = "综合";

    public static final String[] STANDARD_CATEGORIES = {
            CAT_ALL, CAT_FAV, CAT_CCTV, CAT_SATELLITE, CAT_HKMOTW, CAT_LOCAL, CAT_OTHER
    };

    /** One logical TV channel that may aggregate multiple backup stream URLs (自动切源). */
    public static final class Channel {
        public final String name;
        public final String category;
        public final String groupTitle;
        public final String logo;
        /** Pre-lowercased "name\ngroup" for zero-alloc search filtering on Dalvik. */
        public final String searchKey;
        public final List<StreamSource> sources = new ArrayList<StreamSource>();

        public Channel(String name, String category, String groupTitle, String logo) {
            this.name = name;
            this.category = category;
            this.groupTitle = groupTitle == null ? "" : groupTitle;
            this.logo = logo == null ? "" : logo;
            String n = name == null ? "" : name.toLowerCase(Locale.US);
            String g = this.groupTitle.isEmpty() ? "" : this.groupTitle.toLowerCase(Locale.US);
            this.searchKey = g.isEmpty() ? n : (n + "\n" + g);
        }

        public void addSource(String url, String userAgent, String referer) {
            if (TextUtils.isEmpty(url)) return;
            for (StreamSource s : sources) {
                if (url.equals(s.url)) return;
            }
            sources.add(new StreamSource(url, userAgent, referer));
        }

        public String primaryUrl() {
            return sources.isEmpty() ? "" : sources.get(0).url;
        }
    }

    public static final class StreamSource {
        public final String url;
        public final String userAgent;
        public final String referer;

        public StreamSource(String url, String userAgent, String referer) {
            this.url = url;
            this.userAgent = userAgent == null ? "" : userAgent;
            this.referer = referer == null ? "" : referer;
        }
    }

    private TvM3uParser() {
    }

    /**
     * Parses either standard {@code #EXTM3U} playlists or Chinese IPTV {@code genre,#genre# /
     * Name,http://...} TXT lists, merging duplicate channel names into multi-line failover lists
     * and skipping IPv6-literal URLs (incompatible with i.MX6 IPv4-only car networks).
     *
     * @param content        raw M3U or TXT text
     * @param forcedCategory optional forced category (e.g. {@link #CAT_HKMOTW} for HK/MO/TW feeds),
     *                       or {@code null} to auto-classify by group-title and channel name.
     */
    public static List<Channel> parse(String content, String forcedCategory) {
        long t0 = SystemClock.uptimeMillis();
        Map<String, Channel> merged = new LinkedHashMap<String, Channel>();
        mergeInto(merged, content, forcedCategory);
        List<Channel> result = new ArrayList<Channel>(merged.values());
        if (!result.isEmpty()) {
            Log.i(TAG, "PERF.tv.parse=" + (SystemClock.uptimeMillis() - t0)
                    + "ms channels=" + result.size());
        }
        return result;
    }

    /** Merges parsed channels into an existing name-keyed map so multiple M3U feeds combine cleanly. */
    public static void mergeInto(Map<String, Channel> target, String content, String forcedCategory) {
        if (TextUtils.isEmpty(content) || target == null) return;
        String[] lines = content.split("\\r?\\n");
        boolean isM3u = content.contains("#EXTINF");

        if (!isM3u) {
            parseTxtFormat(target, lines, forcedCategory);
            return;
        }

        String pendingName = null;
        String pendingGroup = "";
        String pendingLogo = "";
        String pendingUa = "";
        String pendingReferer = "";

        for (String rawLine : lines) {
            if (rawLine == null) continue;
            String line = rawLine.trim();
            if (line.isEmpty()) continue;

            if (line.startsWith("#EXTINF")) {
                pendingGroup = extractAttr(line, "group-title");
                pendingLogo = extractAttr(line, "tvg-logo");
                pendingUa = extractAttr(line, "http-user-agent");
                pendingReferer = extractAttr(line, "http-referrer");
                if (pendingReferer.isEmpty()) {
                    pendingReferer = extractAttr(line, "http-referer");
                }
                int comma = line.lastIndexOf(',');
                pendingName = (comma >= 0 && comma + 1 < line.length())
                        ? cleanChannelName(line.substring(comma + 1))
                        : "";
                if (pendingName.isEmpty()) {
                    pendingName = cleanChannelName(extractAttr(line, "tvg-name"));
                }
            } else if (line.startsWith("#EXTVLCOPT:")) {
                String opt = line.substring("#EXTVLCOPT:".length()).trim();
                String lower = opt.toLowerCase(Locale.US);
                if (lower.startsWith("http-user-agent=")) {
                    pendingUa = opt.substring("http-user-agent=".length()).trim();
                } else if (lower.startsWith("http-referrer=")) {
                    pendingReferer = opt.substring("http-referrer=".length()).trim();
                } else if (lower.startsWith("http-referer=")) {
                    pendingReferer = opt.substring("http-referer=".length()).trim();
                }
            } else if (line.startsWith("#")) {
                // Other comments / metadata
                continue;
            } else if (pendingName != null) {
                String url = stripUrlFragment(line);
                if (isPlayableIpv4HttpUrl(url) && !isMetadataEntry(pendingName, pendingGroup)) {
                    String cat = !TextUtils.isEmpty(forcedCategory)
                            ? forcedCategory
                            : classify(pendingName, pendingGroup);
                    String key = normalizeKey(pendingName);
                    Channel ch = target.get(key);
                    if (ch == null) {
                        ch = new Channel(pendingName, cat, pendingGroup, pendingLogo);
                        target.put(key, ch);
                    }
                    ch.addSource(url, pendingUa, pendingReferer);
                }
                pendingName = null;
                pendingGroup = "";
                pendingLogo = "";
                pendingUa = "";
                pendingReferer = "";
            }
        }
    }

    private static void parseTxtFormat(Map<String, Channel> target, String[] lines, String forcedCategory) {
        String currentGroup = "";
        for (String rawLine : lines) {
            if (rawLine == null) continue;
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int comma = line.indexOf(',');
            if (comma <= 0 || comma >= line.length() - 1) continue;
            String left = line.substring(0, comma).trim();
            String right = line.substring(comma + 1).trim();
            if ("#genre#".equalsIgnoreCase(right)) {
                currentGroup = left;
                continue;
            }
            // TXT format may have multiple URLs separated by '#'
            String name = cleanChannelName(left);
            if (name.isEmpty() || isMetadataEntry(name, currentGroup)) continue;
            String[] urls = right.split("#");
            for (String u : urls) {
                String url = stripUrlFragment(u.trim());
                if (!isPlayableIpv4HttpUrl(url)) continue;
                String cat = !TextUtils.isEmpty(forcedCategory)
                        ? forcedCategory
                        : classify(name, currentGroup);
                String key = normalizeKey(name);
                Channel ch = target.get(key);
                if (ch == null) {
                    ch = new Channel(name, cat, currentGroup, "");
                    target.put(key, ch);
                }
                ch.addSource(url, "", "");
            }
        }
    }

    /** Classifies a channel into 央视 / 卫视 / 港澳台 / 地方 / 综合. */
    public static String classify(String name, String groupTitle) {
        String n = name == null ? "" : name;
        String g = groupTitle == null ? "" : groupTitle;
        String nUp = n.toUpperCase(Locale.US);
        String gUp = g.toUpperCase(Locale.US);

        if (containsAny(g, "港澳", "香港", "台湾", "台灣", "澳門", "澳门")
                || containsAny(gUp, "HK", "TW", "MO", "HONG KONG", "TAIWAN", "MACAU")
                || containsAny(n,
                "翡翠", "明珠台", "凤凰", "鳳凰", "无线", "無線", "港台", "香港", "澳视", "澳視",
                "澳亚", "澳亞", "澳门", "澳門", "莲花", "蓮花", "中天", "东森", "東森", "民视",
                "民視", "台视", "台視", "华视", "華視", "中视", "中視", "三立", "纬来", "緯來",
                "年代", "壹电视", "壹電視", "公视", "公視", "大爱", "大愛", "寰宇", "非凡",
                "八大", "东亚", "有线", "有線", "星卫", "星衛", "美亚", "美亞", "天映")
                || containsAny(nUp, "TVB", "VIUTV", "HOY", "RTHK", "TDM", "NOWTV", "CTI", "EBC", "FTV", "TTV", "CTS", "SETN", "PHOENIX")) {
            return CAT_HKMOTW;
        }
        if (nUp.contains("CCTV") || nUp.contains("CGTN")
                || containsAny(n, "央视", "央視", "中央")
                || containsAny(g, "央视", "央視", "中央")) {
            return CAT_CCTV;
        }
        if (containsAny(n, "卫视", "衛視") || containsAny(g, "卫视", "衛視")) {
            return CAT_SATELLITE;
        }
        if (containsAny(g, "地方", "广东", "北京", "上海", "浙江", "江苏", "湖南", "湖北", "四川",
                "重庆", "天津", "福建", "山东", "河南", "河北", "辽宁", "吉林", "黑龙江", "安徽",
                "江西", "广西", "云南", "贵州", "陕西", "山西", "甘肃", "海南", "新疆", "内蒙古")
                || containsAny(n, "广东", "珠江", "南方", "广州", "深圳", "北京", "上海", "东方",
                "浙江", "钱江", "江苏", "湖南", "湖北", "四川", "重庆", "天津", "山东", "福建", "东南")) {
            return CAT_LOCAL;
        }
        return CAT_OTHER;
    }

    /** True only for HTTP/HTTPS URLs that are IPv4 or domain names (skips IPv6 literals &amp; rtmp). */
    public static boolean isPlayableIpv4HttpUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String lower = url.trim().toLowerCase(Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return false;
        }
        int hostStart = lower.indexOf("://") + 3;
        if (hostStart >= lower.length()) return false;
        // Skip bracketed IPv6 literal hosts like http://[2409:...]/... which stall on IPv4 car Wi-Fi
        return lower.charAt(hostStart) != '[';
    }

    private static boolean isMetadataEntry(String name, String group) {
        if (TextUtils.isEmpty(name)) return true;
        if (containsAny(group, "更新时间", "更新日期", "公告", "说明")) return true;
        // Filter pure timestamps like "2026-08-27 14:06:22"
        if (PATTERN_META_DATE.matcher(name).matches()) return true;
        return false;
    }

    private static String stripUrlFragment(String url) {
        if (url == null) return "";
        // Strip IPTV metadata suffix after '$' (e.g. http://...m3u8$高清)
        int dollar = url.indexOf('$');
        if (dollar > 0) {
            url = url.substring(0, dollar);
        }
        return url.trim();
    }

    static String cleanChannelName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        // Strip common trailing quality/status tags like " [Geo-blocked]" or " [Not 24/7]"
        if (s.indexOf('[') >= 0) {
            s = PATTERN_CLEAN_TAG.matcher(s).replaceAll("");
        }
        return s.trim();
    }

    static String normalizeKey(String name) {
        if (name == null) return "";
        String s = name.toUpperCase(Locale.US)
                .replace(" ", "")
                .replace("-", "")
                .replace("_", "")
                .replace("高清", "")
                .replace("超清", "")
                .replace("HD", "")
                .replace("FHD", "");
        return s.isEmpty() ? name.toUpperCase(Locale.US) : s;
    }

    private static String extractAttr(String line, String attrName) {
        String token = attrName + "=\"";
        int start = line.indexOf(token);
        if (start < 0) return "";
        start += token.length();
        int end = line.indexOf('"', start);
        if (end < 0) return "";
        return line.substring(start, end).trim();
    }

    private static boolean containsAny(String haystack, String... needles) {
        if (TextUtils.isEmpty(haystack)) return false;
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }
}
