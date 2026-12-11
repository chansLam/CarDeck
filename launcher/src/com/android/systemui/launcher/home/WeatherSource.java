package com.android.systemui.launcher.home;

import com.android.systemui.Diag;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import com.android.systemui.net.Net;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * Weather feed for the 天气 card (same shape as {@link TireSignalSource}: worker thread, Settings
 * observer, main-thread {@link Listener}).
 *
 * <h3>Sources, in order</h3>
 * <ol>
 *   <li>weather.com.cn live ({@code http}, GBK, {@code Referer: http://www.weather.com.cn/}):
 *       device location → IP/geo city code → {@code http://d1.weather.com.cn/sk_2d/<cityCode>.html}
 *       → {@code var dataSK={...}};
 *       fields {@code temp, weather, cityname, SD, WD, WS, time, aqi}.</li>
 *   <li>Open-Meteo ({@code https}, exercises {@link Net}'s TLS 1.2 stack):
 *       {@code current=temperature_2m,weather_code}; WMO code mapped to Chinese.</li>
 *   <li>Last successful snapshot (SharedPreferences JSON) → shown as 离线缓存.</li>
 *   <li>Placeholder ({@code --°}).</li>
 * </ol>
 *
 * <h3>Settings.System</h3>
 * <ul>
 *   <li>{@value #KEY_SOURCE}: {@code auto} (default, 1→2→3→4), {@code live} (1→2, failures keep the
 *       last value on screen marked offline), {@code cache} (3→4, no network). Observed live.</li>
 *   <li>{@value #KEY_CITY}: optional weather.com.cn city code. When unset, the current
 *       device/network location selects the city; read on every refresh.</li>
 *   <li>{@value #KEY_LATLON}: optional {@code "lat,lon"} for Open-Meteo; when unset, the located
 *       city is geocoded.</li>
 *   <li>{@value #KEY_SIM}: overrides the condition text + icon (中文 such as {@code 晴} /
 *       {@code 雷阵雨}, or a WMO code such as {@code 95}); {@code auto} / empty = off. Observed live;
 *       a change re-publishes the last snapshot without a network fetch.</li>
 * </ul>
 */
final class WeatherSource {

    private static final String TAG = "CarDeck.Weather";

    static final String KEY_SOURCE = "cardeck_weather_source";
    static final String KEY_CITY = "cardeck_weather_city";
    static final String KEY_LATLON = "cardeck_weather_latlon";
    /** Screenshot/debug override: 中文天气 or WMO code string; {@code auto}/empty = real weather. */
    static final String KEY_SIM = "cardeck_weather_sim_condition";
    private static final String IP_LOCATION_URL = "http://wgeo.weather.com.cn/ip/";
    private static final String CITY_SEARCH_URL = "http://toy1.weather.com.cn/search?cityname=";
    private static final String GEOCODE_URL =
            "https://geocoding-api.open-meteo.com/v1/search?count=1&language=zh&format=json&name=";

    private static final String PREFS = "cardeck_weather";
    private static final String PREF_LAST = "last_json";
    private static final String PREF_LOCATION = "located_city";

    /** Resolved from GPS, network/IP location, or the explicit Settings override. */
    private static final class Place {
        String city = "";
        String code = "";
        String lat = "";
        String lon = "";
        boolean preciseLocation;
    }

    static final int ORIGIN_PLACEHOLDER = 0;
    static final int ORIGIN_LIVE = 1;
    static final int ORIGIN_LIVE_BACKUP = 2;
    static final int ORIGIN_CACHE = 3;

    /** One snapshot the card renders. Strings are never null ("" = unknown). */
    static final class Snapshot {
        int origin = ORIGIN_PLACEHOLDER;
        /** Rounded °C, or {@link Integer#MIN_VALUE} if unknown. */
        int temp = Integer.MIN_VALUE;
        String weather = "";
        String city = "";
        String humidity = "";
        String wind = "";
        String aqi = "";
        /** Observation time HH:mm (local). */
        String time = "";
        /** "cn" / "meteo". */
        String provider = "";
        long fetchedAt;
        /** True while a refresh is in flight (card shows 正在更新…). */
        boolean refreshing;
        /** WMO weather_code from Open-Meteo, -1 if not from that source. */
        int weatherCode = -1;
        /** Icon bucket ({@code WeatherIconView.KIND_*}), resolved in {@link #publish}. */
        int kind = WeatherIconView.KIND_UNKNOWN;
        /** True when {@value #KEY_SIM} overrides the real condition. */
        boolean simulated;

        Snapshot copy() {
            Snapshot s = new Snapshot();
            s.weatherCode = weatherCode;
            s.kind = kind;
            s.simulated = simulated;
            s.origin = origin;
            s.temp = temp;
            s.weather = weather;
            s.city = city;
            s.humidity = humidity;
            s.wind = wind;
            s.aqi = aqi;
            s.time = time;
            s.provider = provider;
            s.fetchedAt = fetchedAt;
            s.refreshing = refreshing;
            return s;
        }

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("temp", temp);
            o.put("weather", weather);
            o.put("city", city);
            o.put("humidity", humidity);
            o.put("wind", wind);
            o.put("aqi", aqi);
            o.put("time", time);
            o.put("provider", provider);
            o.put("fetchedAt", fetchedAt);
            o.put("weatherCode", weatherCode);
            return o;
        }

        static Snapshot fromJson(String json) {
            try {
                JSONObject o = new JSONObject(json);
                Snapshot s = new Snapshot();
                s.temp = o.optInt("temp", Integer.MIN_VALUE);
                s.weather = o.optString("weather", "");
                s.city = o.optString("city", "");
                s.humidity = o.optString("humidity", "");
                s.wind = o.optString("wind", "");
                s.aqi = o.optString("aqi", "");
                s.time = o.optString("time", "");
                s.provider = o.optString("provider", "");
                s.fetchedAt = o.optLong("fetchedAt", 0L);
                s.weatherCode = o.optInt("weatherCode", -1);
                return s.temp == Integer.MIN_VALUE ? null : s;
            } catch (Throwable t) {
                return null;
            }
        }
    }

    interface Listener {
        void onWeather(Snapshot snapshot);
    }

    private final Context mContext;
    private final Listener mListener;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private volatile Handler mWorker;
    private HandlerThread mThread;
    private ContentObserver mObserver;
    private ContentObserver mSimObserver;
    private volatile boolean mRunning;

    // Worker-thread state.
    private Snapshot mLastLive;
    private Place mPlace;
    /** Last raw (pre-override) snapshot handed to {@link #publish}; re-published on sim change. */
    private Snapshot mLastRaw;

    private final Runnable mRefresh = new Runnable() {
        @Override
        public void run() {
            try {
                refreshLocked();
            } catch (Throwable t) {
                Log.w(TAG, "refresh crashed", t);
            }
        }
    };

    WeatherSource(Context context, Listener listener) {
        mContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        mListener = listener;
        Net.init(mContext);
    }

    void start() {
        if (mRunning) {
            return;
        }
        mRunning = true;
        mThread = new HandlerThread("cardeck-weather", android.os.Process.THREAD_PRIORITY_BACKGROUND);
        mThread.start();
        mWorker = new Handler(mThread.getLooper());
        mObserver = new ContentObserver(mWorker) {
            @Override
            public void onChange(boolean selfChange) {
                mRefresh.run();
            }
        };
        mSimObserver = new ContentObserver(mWorker) {
            @Override
            public void onChange(boolean selfChange) {
                Snapshot last = mLastRaw;
                publish(last != null ? last : new Snapshot());
            }
        };
        com.android.systemui.core.perf.MainThreadAndObservers.registerSystemObserversSafe(
                mContext, mObserver, KEY_SOURCE);
        com.android.systemui.core.perf.MainThreadAndObservers.registerSystemObserversSafe(
                mContext, mSimObserver, KEY_SIM);
        refresh();
    }

    void stop() {
        if (!mRunning) {
            return;
        }
        mRunning = false;
        com.android.systemui.core.perf.MainThreadAndObservers
                .unregisterObserverSafe(mContext, mObserver);
        com.android.systemui.core.perf.MainThreadAndObservers
                .unregisterObserverSafe(mContext, mSimObserver);
        mWorker.removeCallbacks(mRefresh);
        mThread.quitSafely();
        mWorker = null;
        mThread = null;
    }

    /** Manual refresh (card click / long press). Coalesced; failures keep the old value. */
    void refresh() {
        Handler worker = mWorker;
        if (worker != null) {
            worker.removeCallbacks(mRefresh);
            worker.post(mRefresh);
        }
    }

    // ------------------------------------------------------------------ worker thread

    private String setting(String key, String def) {
        try {
            String v = Settings.System.getString(mContext.getContentResolver(), key);
            return v == null || v.trim().length() == 0 ? def : v.trim();
        } catch (Throwable t) {
            return def;
        }
    }

    private void refreshLocked() {
        String mode = setting(KEY_SOURCE, "auto").toLowerCase(Locale.US);
        Snapshot cached = readCache();
        boolean network = !"cache".equals(mode);

        if (network) {
            Place place = resolvePlace(cached);
            // Show the current best value with a 正在更新… hint while the request runs.
            Snapshot pending = mLastLive != null ? mLastLive.copy()
                    : cached != null ? asCache(cached) : new Snapshot();
            if (place.city.length() > 0) {
                pending.city = place.city;
            } else if (place.preciseLocation) {
                // Do not show the previous IP city while an exact GPS refresh is pending.
                pending.city = "";
            }
            pending.refreshing = true;
            publish(pending);

            // weather.com.cn's IP endpoint follows the ethernet exit node. On the car this can
            // be Nanjing while the GPS is in Guangdong, so GPS/explicit coordinates must use the
            // coordinate weather source directly.
            Snapshot live = place.preciseLocation ? null : fetchWeatherCn(place);
            if (live == null) {
                live = fetchOpenMeteo(place, cached);
            }
            if (live != null) {
                mLastLive = live;
                writeCache(live);
                publish(live);
                return;
            }
            Log.w(TAG, "all live sources failed (mode=" + mode + ")");
            if ("live".equals(mode) && mLastLive != null) {
                // live-only: keep the last live reading on screen, labelled as offline.
                publish(asCache(mLastLive));
                return;
            }
        }
        if (!"live".equals(mode) && cached != null) {
            publish(asCache(cached));
            return;
        }
        publish(new Snapshot());
    }

    private static Snapshot asCache(Snapshot s) {
        Snapshot c = s.copy();
        c.origin = ORIGIN_CACHE;
        c.refreshing = false;
        return c;
    }

    /**
     * Resolves the current place without a baked-in city. An explicit Settings code/lat-lon wins;
     * otherwise GPS/network location is reverse-geocoded, then weather.com.cn's IP location and
     * Open-Meteo geocoding supply the coordinates. Worker thread only.
     */
    private Place resolvePlace(Snapshot cached) {
        Place place = new Place();
        String overrideCity = setting(KEY_CITY, "");
        Location device = lastDeviceLocation();
        String locatedCity = "";
        try {
            locatedCity = prefs().getString(PREF_LOCATION, "");
        } catch (Throwable ignored) {
        }
        String configuredLatLon = setting(KEY_LATLON, "");
        String[] configured = configuredLatLon.split(",");
        boolean hasConfiguredLatLon = configured.length == 2
                && configured[0].trim().length() > 0 && configured[1].trim().length() > 0;
        if (overrideCity.length() > 0) {
            place.code = overrideCity;
        } else if (device != null) {
            geocodeCoordinates(place, device.getLatitude(), device.getLongitude());
            place.preciseLocation = true;
            place.city = cityFromDeviceLocation(device);
            if (blankCity(place.city)) {
                place.city = reverseCity(device.getLatitude(), device.getLongitude());
            }
        } else if (hasConfiguredLatLon) {
            place.lat = configured[0].trim();
            place.lon = configured[1].trim();
            place.preciseLocation = true;
        }

        if (overrideCity.length() == 0 && !place.preciseLocation) {
            Map<String, String> locationHeaders = new HashMap<String, String>();
            locationHeaders.put("Referer", "http://www.weather.com.cn/");
            Net.Result ip = Net.get(IP_LOCATION_URL + "?_=" + System.currentTimeMillis(),
                    locationHeaders, "UTF-8");
            if (ip.ok()) {
                String id = jsStringVar(ip.text, "id");
                String address = jsStringVar(ip.text, "addr");
                if (id.length() > 0) {
                    place.code = id;
                }
                String[] parts = address.split(",");
                if (parts.length > 1 && parts[1].trim().length() > 0 && !blankCity(parts[1])) {
                    place.city = parts[1].trim();
                }
            }
        }
        if (place.code.length() == 0 && place.city.length() > 0) {
            place.code = cityCodeFor(place.city);
        }

        if (hasConfiguredLatLon && !place.preciseLocation) {
            place.lat = configured[0].trim();
            place.lon = configured[1].trim();
        } else if (place.code.length() == 0
                && (place.lat.length() == 0 || place.lon.length() == 0)
                && place.city.length() > 0) {
            geocodeCity(place);
        }
        if (place.city.length() == 0 && place.code.length() > 0) {
            place.city = cityForCode(place.code);
        }
        if (place.city.length() == 0 && !place.preciseLocation) {
            place.city = locatedCity;
        }
        if (place.code.length() > 0 || place.lat.length() > 0) {
            mPlace = place;
            writeLocatedCity(place.city);
        } else if (mPlace != null) {
            place = mPlace;
        }
        return place;
    }

    /** Best-effort city label for GPS; the weather values still use the exact coordinates. */
    private String cityFromDeviceLocation(Location location) {
        if (location == null) {
            return "";
        }
        try {
            Geocoder geocoder = new Geocoder(mContext, Locale.SIMPLIFIED_CHINESE);
            java.util.List<Address> addresses = geocoder.getFromLocation(
                    location.getLatitude(), location.getLongitude(), 1);
            if (addresses != null && !addresses.isEmpty()) {
                Address address = addresses.get(0);
                String city = address.getLocality();
                if (city == null || city.trim().length() == 0) {
                    city = address.getSubAdminArea();
                }
                if (city == null || city.trim().length() == 0) {
                    city = address.getAdminArea();
                }
                return city == null ? "" : city.trim();
            }
        } catch (Throwable t) {
            Log.i(TAG, "GPS reverse geocode unavailable; keeping coordinate weather", t);
        }
        return "";
    }

    /** "---" / "--" from a failed IP lookup is not a place name. */
    static boolean blankCity(String city) {
        if (city == null) {
            return true;
        }
        String t = city.trim();
        return t.length() == 0 || "--".equals(t) || "---".equals(t) || "—".equals(t)
                || "null".equalsIgnoreCase(t);
    }

    /** Network reverse geocode when the head unit has no Geocoder backend. */
    private static String reverseCity(double latitude, double longitude) {
        String url = "https://api.bigdatacloud.net/data/reverse-geocode-client?localityLanguage=zh"
                + "&latitude=" + latitude + "&longitude=" + longitude;
        Net.Result response = Net.get(url, null, "UTF-8");
        if (!response.ok()) {
            return "";
        }
        try {
            org.json.JSONObject object = new org.json.JSONObject(response.text);
            String city = object.optString("city", "").trim();
            if (blankCity(city)) {
                city = object.optString("locality", "").trim();
            }
            if (blankCity(city)) {
                city = object.optString("principalSubdivision", "").trim();
            }
            return blankCity(city) ? "" : city;
        } catch (Throwable t) {
            Log.i(TAG, "reverse geocode parse failed", t);
            return "";
        }
    }

    private Location lastDeviceLocation() {
        try {
            LocationManager manager = (LocationManager)
                    mContext.getSystemService(Context.LOCATION_SERVICE);
            if (manager == null) {
                return null;
            }
            for (String provider : new String[] {
                    LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER,
                    LocationManager.PASSIVE_PROVIDER}) {
                Location location = manager.getLastKnownLocation(provider);
                if (location != null && Math.abs(location.getLatitude()) > 0.01f
                        && Math.abs(location.getLongitude()) > 0.01f) {
                    return location;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "device location unavailable", t);
        }
        return null;
    }

    /** Reads {@code var key="value";} from weather.com.cn's IP-location JavaScript. */
    private static String jsStringVar(String script, String key) {
        int start = script.indexOf("var " + key + "=");
        if (start < 0) {
            return "";
        }
        start = script.indexOf('"', start) + 1;
        int end = start > 0 ? script.indexOf('"', start) : -1;
        return start > 0 && end > start ? script.substring(start, end) : "";
    }

    /** Looks up the weather.com.cn city code for a Chinese city name. */
    private static String cityCodeFor(String city) {
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("Referer", "http://www.weather.com.cn/");
        Net.Result response = Net.get(CITY_SEARCH_URL + encodeQueryParam(city), headers, "UTF-8");
        if (!response.ok()) {
            return "";
        }
        int open = response.text.indexOf('[');
        int close = response.text.lastIndexOf(']');
        if (open < 0 || close <= open) {
            return "";
        }
        try {
            org.json.JSONArray results = new org.json.JSONArray(response.text.substring(open, close + 1));
            if (results.length() == 0) {
                return "";
            }
            String ref = results.getJSONObject(0).optString("ref", "");
            int split = ref.indexOf('~');
            return split > 0 ? ref.substring(0, split) : "";
        } catch (Throwable t) {
            return "";
        }
    }

    /** Looks up the display city name for a configured weather.com.cn code. */
    private static String cityForCode(String code) {
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("Referer", "http://www.weather.com.cn/");
        Net.Result response = Net.get(
                "http://www.weather.com.cn/data/sk/" + encodeQueryParam(code) + ".html", headers, "UTF-8");
        if (!response.ok()) {
            return "";
        }
        try {
            return new JSONObject(response.text).getJSONObject("weatherinfo")
                    .optString("city", "").trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void geocodeCity(Place place) {
        Net.Result response = Net.get(GEOCODE_URL + encodeQueryParam(place.city), null, "UTF-8");
        if (!response.ok()) {
            return;
        }
        try {
            org.json.JSONArray results = new JSONObject(response.text)
                    .optJSONArray("results");
            if (results == null || results.length() == 0) {
                return;
            }
            JSONObject first = results.getJSONObject(0);
            place.lat = String.valueOf(first.getDouble("latitude"));
            place.lon = String.valueOf(first.getDouble("longitude"));
        } catch (Throwable t) {
            Log.w(TAG, "geocode failed", t);
        }
    }

    private static void geocodeCoordinates(Place place, double latitude, double longitude) {
        place.lat = String.valueOf(latitude);
        place.lon = String.valueOf(longitude);
    }

    private Snapshot fetchWeatherCn(Place place) {
        if (place == null || place.code.length() == 0) {
            return null;
        }
        String url = "http://d1.weather.com.cn/sk_2d/" + encodeQueryParam(place.code) + ".html?_="
                + System.currentTimeMillis();
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("Referer", "http://www.weather.com.cn/");
        Net.Result r = Net.get(url, headers, "GBK");
        if (!r.ok()) {
            Log.w(TAG, "weather.com.cn failed: " + r);
            return null;
        }
        try {
            // Spec says GBK, but the endpoint currently serves UTF-8 bytes with a bare
            // "text/html" Content-Type. Decode strict UTF-8 first, fall back to GBK.
            String text = decodeUtf8OrGbk(r.body);
            int start = text.indexOf('{');
            int end = text.lastIndexOf('}');
            if (start < 0 || end <= start) {
                throw new IllegalArgumentException("no dataSK object");
            }
            JSONObject o = new JSONObject(text.substring(start, end + 1));
            Snapshot s = new Snapshot();
            s.origin = ORIGIN_LIVE;
            s.provider = "cn";
            s.temp = Math.round(Float.parseFloat(o.getString("temp").trim()));
            s.weather = o.optString("weather", "").trim();
            s.city = o.optString("cityname", "").trim();
            if (blankCity(s.city)) {
                s.city = place.city;
            }
            s.humidity = o.optString("SD", "").trim();
            String wd = o.optString("WD", "").trim();
            String ws = o.optString("WS", "").trim();
            s.wind = formatWind(wd, ws, o.optString("wse", "").trim());
            s.aqi = o.optString("aqi", "").trim();
            s.time = o.optString("time", "").trim();
            s.fetchedAt = System.currentTimeMillis();
            if (s.weather.length() == 0) {
                throw new IllegalArgumentException("empty weather");
            }
            Log.i(TAG, "weather.com.cn ok: " + s.city + " " + s.temp + "° " + s.weather
                    + " @" + s.time + " via " + r.stack);
            return s;
        } catch (Throwable t) {
            Log.w(TAG, "weather.com.cn parse failed: " + t);
            return null;
        }
    }

    private Snapshot fetchOpenMeteo(Place place, Snapshot cached) {
        if (place == null || place.lat.length() == 0 || place.lon.length() == 0) {
            return null;
        }
        String lat = place.lat;
        String lon = place.lon;
        String url = "https://api.open-meteo.com/v1/forecast?latitude=" + encodeQueryParam(lat)
                + "&longitude=" + encodeQueryParam(lon)
                + "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m";
        Net.Result r = Net.get(url, null, "UTF-8");
        if (!r.ok()) {
            Log.w(TAG, "open-meteo failed: " + r);
            return null;
        }
        try {
            JSONObject root = new JSONObject(r.text);
            JSONObject current = root.getJSONObject("current");
            Snapshot s = new Snapshot();
            s.origin = ORIGIN_LIVE_BACKUP;
            s.provider = "meteo";
            s.temp = (int) Math.round(current.getDouble("temperature_2m"));
            s.weatherCode = current.optInt("weather_code", -1);
            s.weather = wmoToChinese(s.weatherCode);
            double humidity = current.optDouble("relative_humidity_2m", Double.NaN);
            double wind = current.optDouble("wind_speed_10m", Double.NaN);
            if (!Double.isNaN(humidity)) {
                s.humidity = Math.round((float) humidity) + "%";
            } else if (cached != null) {
                s.humidity = cached.humidity;
            }
            if (!Double.isNaN(wind)) {
                s.wind = Math.round((float) wind) + " km/h";
            } else if (cached != null) {
                s.wind = cached.wind;
            }
            s.aqi = cached != null ? cached.aqi : fetchCurrentAqi(lat, lon);
            s.city = place.city.length() > 0 ? place.city
                    : place.preciseLocation ? "" : cached != null ? cached.city : "";
            s.time = localTime(current.optString("time", ""),
                    root.optInt("utc_offset_seconds", 0));
            s.fetchedAt = System.currentTimeMillis();
            Log.i(TAG, "open-meteo ok: " + s.temp + "° " + s.weather + " @" + s.time
                    + " via " + r.stack);
            return s;
        } catch (Throwable t) {
            Log.w(TAG, "open-meteo parse failed: " + t);
            return null;
        }
    }

    /** Strict UTF-8 (malformed input → error), else GBK. */
    static String decodeUtf8OrGbk(byte[] bytes) {
        try {
            return java.nio.charset.Charset.forName("UTF-8").newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (Throwable notUtf8) {
            try {
                return new String(bytes, "GBK");
            } catch (Throwable t) {
                return new String(bytes);
            }
        }
    }

    /** Current wind as a compact speed for the three-metric card, e.g. {@code 12 km/h}. */
    static String formatWind(String direction, String speed, String speedEnglish) {
        String value = speedEnglish.length() > 0 ? speedEnglish : speed;
        int start = 0;
        while (start < value.length()
                && (value.charAt(start) < '0' || value.charAt(start) > '9')) {
            start++;
        }
        int end = start;
        while (end < value.length() && value.charAt(end) >= '0' && value.charAt(end) <= '9') {
            end++;
        }
        String level = speed.replace("级", "").trim();
        if (start == end && level.length() > 0 && level.matches("\\d+")) {
            // weather.com.cn reports a Beaufort level; round its conventional midpoint to km/h.
            return Math.round(Integer.parseInt(level) * 3f) + " km/h";
        }
        return start == end ? (direction + " " + speed).trim()
                : value.substring(start, end) + " km/h";
    }

    /** Current US AQI from Open-Meteo's air-quality endpoint; empty when unavailable. */
    private static String fetchCurrentAqi(String lat, String lon) {
        String url = "https://air-quality-api.open-meteo.com/v1/air-quality?latitude="
                + encodeQueryParam(lat) + "&longitude=" + encodeQueryParam(lon) + "&current=us_aqi";
        Net.Result r = Net.get(url, null, "UTF-8");
        if (!r.ok()) {
            return "";
        }
        try {
            JSONObject current = new JSONObject(r.text).getJSONObject("current");
            double aqi = current.optDouble("us_aqi", Double.NaN);
            return Double.isNaN(aqi) ? "" : String.valueOf(Math.round((float) aqi));
        } catch (Throwable t) {
            return "";
        }
    }

    /** WMO weather interpretation code → 中文. */
    static String wmoToChinese(int code) {
        if (code == 0) return "晴";
        if (code >= 1 && code <= 3) return "多云";
        if (code >= 45 && code <= 48) return "雾";
        if (code >= 51 && code <= 67) return "雨";
        if (code >= 71 && code <= 77) return "雪";
        if (code >= 80 && code <= 82) return "阵雨";
        if (code >= 85 && code <= 86) return "阵雪";
        if (code >= 95 && code <= 99) return "雷雨";
        return "未知";
    }

    /** "2026-11-24T17:30" in (UTC + offset) → device-local "HH:mm"; falls back to now. */
    private static String localTime(String iso, int utcOffsetSeconds) {
        SimpleDateFormat out = new SimpleDateFormat("HH:mm", Locale.US);
        try {
            SimpleDateFormat in = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US);
            in.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date d = in.parse(iso);
            return out.format(new Date(d.getTime() - utcOffsetSeconds * 1000L));
        } catch (Throwable t) {
            return out.format(new Date());
        }
    }

    private static String encodeQueryParam(String value) {
        if (value == null) {
            return "";
        }
        try {
            return java.net.URLEncoder.encode(value, "UTF-8");
        } catch (Throwable ignored) {
            return value;
        }
    }

    private SharedPreferences prefs() {
        return mContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private void writeLocatedCity(String city) {
        if (city.length() == 0) {
            return;
        }
        try {
            prefs().edit().putString(PREF_LOCATION, city).apply();
        } catch (Throwable ignored) {
        }
    }

    private Snapshot readCache() {
        try {
            String json = prefs().getString(PREF_LAST, null);
            return json == null ? null : Snapshot.fromJson(json);
        } catch (Throwable t) {
            return null;
        }
    }

    private void writeCache(Snapshot s) {
        try {
            prefs().edit().putString(PREF_LAST, s.toJson().toString()).apply();
        } catch (Throwable t) {
            Log.w(TAG, "cache write failed", t);
        }
    }

    /**
     * Icon bucket for a snapshot: Open-Meteo code first, else 中文 keywords; no data → 未知.
     */
    static int kindOf(Snapshot s) {
        if (s.weatherCode >= 0) {
            int kind = WeatherIconView.kindForCode(s.weatherCode);
            if (kind != WeatherIconView.KIND_UNKNOWN) {
                return kind;
            }
        }
        return WeatherIconView.kindForText(s.weather);
    }

    /** Raw snapshot → what the card shows (icon bucket + optional sim override). Worker thread. */
    private Snapshot resolve(Snapshot raw) {
        Snapshot s = raw.copy();
        String sim = setting(KEY_SIM, "");
        if (sim.length() > 0 && !"auto".equalsIgnoreCase(sim)) {
            int code = WeatherIconView.parseCode(sim);
            s.simulated = true;
            s.weatherCode = code;
            s.weather = code >= 0 ? wmoToChinese(code) : sim;
            s.kind = code >= 0 ? WeatherIconView.kindForCode(code)
                    : WeatherIconView.kindForText(sim);
        } else {
            s.simulated = false;
            s.kind = kindOf(s);
        }
        return s;
    }

    private void publish(Snapshot raw) {
        mLastRaw = raw;
        final Snapshot snapshot = resolve(raw);
        Diag.data(mContext, "WEATHER", "origin=" + snapshot.origin + " temp=" + snapshot.temp
                + " text=" + snapshot.weather + " city=" + snapshot.city + " aqi="
                + snapshot.aqi + " humidity=" + snapshot.humidity + " wind=" + snapshot.wind
                + " provider=" + snapshot.provider + " simulated=" + snapshot.simulated
                + " refreshing=" + snapshot.refreshing);
        mMain.post(new Runnable() {
            @Override
            public void run() {
                if (mRunning) {
                    mListener.onWeather(snapshot);
                }
            }
        });
    }
}
