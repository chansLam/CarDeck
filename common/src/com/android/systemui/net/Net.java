package com.android.systemui.net;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.ConnectionSpec;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.OkUrlFactory;
import okhttp3.Protocol;
import okhttp3.TlsVersion;

/**
 * Tiny blocking HTTP GET for CarDeck (launcher / systemui), with the head-unit TLS fix from CarDeck
 * ({@code DiPlayUpdateClient.kt} L222-378, {@code wallpaper/OkHttpWallpaperTransport.kt} L81-108).
 *
 * <pre>
 *   Net.init(context);                                   // once per process, idempotent
 *   Net.Result r = Net.get(url, headers, "GBK");         // call on a worker thread
 *   if (r.ok()) use(r.text);                             // never throws
 * </pre>
 *
 * <ul>
 *   <li>{@code java.net.preferIPv4Stack=true}, {@code preferIPv6Addresses=false}; the legacy stack's
 *       DNS also sorts IPv4 first (i.MX6 IPv6 routes are often broken → AAAA timeouts).</li>
 *   <li>API &lt; 22: OkHttp 3.12 via {@link OkUrlFactory} with {@link LegacyTls} (bundled CA from
 *       {@code assets/cacerts/ca-bundle.pem} + TLS 1.2), {@code ConnectionSpec(MODERN_TLS).tlsVersions(TLS_1_2)}
 *       (+ CLEARTEXT for http), {@code HTTP_1_1}, no automatic redirects. API ≥ 22: system
 *       {@code HttpURLConnection}; a failure matching "No enabled protocols" + "SSLv3" is retried
 *       once on the legacy stack. Certificate / hostname / other handshake errors are not retried.
 *       Note: Android 4.4's platform {@code WebView} cannot have a custom {@code TrustManager}
 *       injected; other WebView apps on the device still depend on {@code /system/etc/security/cacerts/}.</li>
 *   <li>Connect 12 s, read 20 s, body size capped, connection always {@code disconnect()}ed.</li>
 * </ul>
 */
public final class Net {

    private static final String TAG = "CarDeck.Net";

    public static final int CONNECT_TIMEOUT_MS = 12_000;
    public static final int READ_TIMEOUT_MS = 20_000;
    public static final int DEFAULT_MAX_BYTES = 512 * 1024;
    private static final int MAX_REDIRECTS = 3;

    private static volatile Context sContext;
    private static OkUrlFactory sLegacy;

    private Net() {
    }

    /** Result of one GET. {@link #status} is -1 when no HTTP response was received. */
    public static final class Result {
        public final int status;
        public final byte[] body;
        /** Body decoded with the requested / declared charset; "" if none. */
        public final String text;
        /** Final URL after redirects. */
        public final String url;
        /** Non-null on transport failure or when the body exceeded the size cap. */
        public final Throwable error;
        /** "legacy" (OkHttp + TLS1.2), "system" or "legacy-retry" — for logs. */
        public final String stack;

        Result(int status, byte[] body, String text, String url, Throwable error, String stack) {
            this.status = status;
            this.body = body == null ? new byte[0] : body;
            this.text = text == null ? "" : text;
            this.url = url;
            this.error = error;
            this.stack = stack;
        }

        public boolean ok() {
            return error == null && status >= 200 && status < 300;
        }

        @Override
        public String toString() {
            return "Result{status=" + status + ", bytes=" + body.length + ", stack=" + stack
                    + (error != null ? ", error=" + error : "") + "}";
        }
    }

    /** Sets the IPv4 preference and remembers the app context (for the bundled CA). Idempotent. */
    public static void init(Context context) {
        try {
            if (context != null && sContext == null) {
                Context app = context.getApplicationContext();
                sContext = app != null ? app : context;
            }
            System.setProperty("java.net.preferIPv4Stack", "true");
            System.setProperty("java.net.preferIPv6Addresses", "false");
        } catch (Throwable t) {
            Log.w(TAG, "init failed", t);
        }
    }

    public static Result get(String url) {
        return get(url, null, null, DEFAULT_MAX_BYTES);
    }

    public static Result get(String url, Map<String, String> headers, String charset) {
        return get(url, headers, charset, DEFAULT_MAX_BYTES);
    }

    /**
     * Blocking GET; must not run on the main thread. Never throws — every failure is reported in
     * {@link Result#error}.
     *
     * @param charset body charset (e.g. "GBK"); null = Content-Type charset, else UTF-8.
     */
    public static Result get(String url, Map<String, String> headers, String charset, int maxBytes) {
        return get(url, headers, charset, maxBytes, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
    }

    /**
     * Blocking GET with custom connect/read timeouts (ms) and HTTP keep-alive enabled.
     */
    public static Result get(String url, Map<String, String> headers, String charset, int maxBytes,
            int connectTimeoutMs, int readTimeoutMs) {
        try {
            int cto = connectTimeoutMs > 0 ? connectTimeoutMs : CONNECT_TIMEOUT_MS;
            int rto = readTimeoutMs > 0 ? readTimeoutMs : READ_TIMEOUT_MS;
            return getInternal(url, headers, charset, maxBytes > 0 ? maxBytes : DEFAULT_MAX_BYTES,
                    cto, rto);
        } catch (Throwable t) {
            Log.w(TAG, "GET " + url + " failed: " + t);
            return new Result(-1, null, null, url, t, null);
        }
    }

    // ------------------------------------------------------------------ internals

    private static boolean useLegacy() {
        return Build.VERSION.SDK_INT < 22;
    }

    private static Result getInternal(String url, Map<String, String> headers, String charset,
            int maxBytes, int connectTimeoutMs, int readTimeoutMs) throws Exception {
        init(null);
        String next = url;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            URL candidate = new URL(next);
            String scheme = candidate.getProtocol().toLowerCase(Locale.US);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                throw new IOException("unsupported scheme: " + scheme);
            }
            String stack = useLegacy() ? "legacy" : "system";
            HttpURLConnection connection = open(candidate, useLegacy());
            configure(connection, headers, connectTimeoutMs, readTimeoutMs);
            int status;
            try {
                status = connection.getResponseCode();
            } catch (IOException failure) {
                connection.disconnect();
                // OEM Android 5+ frameworks can expose an SSLv3-only TLS fallback; retry exactly
                // that failure on the explicit TLS 1.2 stack. Never retry cert / hostname errors.
                if (useLegacy() || !isObsoleteSslv3Failure(failure)) {
                    throw failure;
                }
                Log.w(TAG, "System TLS offered only SSLv3; retrying TLS 1.2");
                stack = "legacy-retry";
                connection = open(candidate, true);
                configure(connection, headers, connectTimeoutMs, readTimeoutMs);
                try {
                    status = connection.getResponseCode();
                } catch (IOException retryFailure) {
                    connection.disconnect();
                    throw retryFailure;
                }
            }
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null) {
                    throw new IOException("redirect without Location");
                }
                URL target = new URL(candidate, location);
                if ("https".equals(scheme) && !"https".equalsIgnoreCase(target.getProtocol())) {
                    throw new IOException("refusing https -> http redirect");
                }
                next = target.toString();
                continue;
            }
            try {
                return read(connection, status, charset, maxBytes, next, stack);
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("too many redirects");
    }

    private static HttpURLConnection open(URL url, boolean legacy) throws Exception {
        if (legacy) {
            return legacyFactory().open(url);
        }
        return (HttpURLConnection) url.openConnection();
    }

    private static void configure(HttpURLConnection connection, Map<String, String> headers,
            int connectTimeoutMs, int readTimeoutMs)
            throws IOException {
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(connectTimeoutMs);
        connection.setReadTimeout(readTimeoutMs);
        connection.setUseCaches(false);
        connection.setRequestProperty("Connection", "keep-alive");
        connection.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android " + Build.VERSION.RELEASE + ") CarDeck/1.0");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    connection.setRequestProperty(e.getKey(), e.getValue());
                }
            }
        }
    }

    private static Result read(HttpURLConnection connection, int status, String charset,
            int maxBytes, String url, String stack) {
        InputStream stream = null;
        ByteArrayOutputStream data = new ByteArrayOutputStream(8192);
        Throwable error = null;
        try {
            int declared = connection.getContentLength();
            if (declared > maxBytes) {
                throw new IOException("response too large: " + declared);
            }
            try {
                stream = connection.getInputStream();
            } catch (IOException httpError) {
                stream = connection.getErrorStream();
            }
            if (stream != null) {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = stream.read(buffer)) >= 0) {
                    if (data.size() + n > maxBytes) {
                        throw new IOException("response exceeds " + maxBytes + " bytes");
                    }
                    data.write(buffer, 0, n);
                }
            }
        } catch (Throwable t) {
            error = t;
        } finally {
            if (stream != null) {
                try {
                    stream.close();
                } catch (Throwable ignored) {
                }
            }
        }
        byte[] bytes = data.toByteArray();
        String cs = charset != null ? charset : charsetOf(connection.getContentType());
        String text;
        try {
            text = new String(bytes, cs);
        } catch (Throwable t) {
            text = new String(bytes);
        }
        return new Result(status, bytes, text, url, error, stack);
    }

    private static String charsetOf(String contentType) {
        if (contentType != null) {
            for (String part : contentType.split(";")) {
                String p = part.trim();
                if (p.toLowerCase(Locale.US).startsWith("charset=")) {
                    String value = p.substring(8).trim().replace("\"", "");
                    if (value.length() > 0) {
                        return value;
                    }
                }
            }
        }
        return "UTF-8";
    }

    /** CarDeck {@code isObsoleteSslv3Failure}: walks up to 8 causes. */
    static boolean isObsoleteSslv3Failure(Throwable error) {
        Throwable cause = error;
        for (int i = 0; i < 8 && cause != null; i++) {
            String message = cause.getMessage();
            if (message != null) {
                String m = message.toLowerCase(Locale.US);
                if (m.contains("no enabled protocols") && m.contains("sslv3")) {
                    return true;
                }
            }
            cause = cause.getCause();
        }
        return false;
    }

    /** CarDeck {@code legacyHttp}: OkHttp 3.12 with an explicit TLS 1.2 spec. */
    @SuppressWarnings("deprecation")
    private static synchronized OkUrlFactory legacyFactory() {
        if (sLegacy != null) {
            return sLegacy;
        }
        ConnectionSpec modernTls = new ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
                .build();
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                // CLEARTEXT: plain-http sources (weather.com.cn) share this stack.
                .connectionSpecs(Arrays.asList(modernTls, ConnectionSpec.CLEARTEXT))
                .protocols(Collections.singletonList(Protocol.HTTP_1_1))
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(true)
                .dns(new Dns() {
                    @Override
                    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
                        List<InetAddress> addresses =
                                new ArrayList<InetAddress>(Dns.SYSTEM.lookup(hostname));
                        Collections.sort(addresses, new Comparator<InetAddress>() {
                            @Override
                            public int compare(InetAddress a, InetAddress b) {
                                return rank(a) - rank(b);
                            }
                        });
                        return addresses;
                    }
                })
                .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        try {
            LegacyTls tls = LegacyTls.get(sContext);
            builder.sslSocketFactory(tls.factory, tls.trust);
        } catch (Throwable t) {
            // Still enforce the TLS 1.2 spec on the platform default factory / trust.
            Log.w(TAG, "legacy TLS unavailable, using default socket factory", t);
        }
        sLegacy = new OkUrlFactory(builder.build());
        return sLegacy;
    }

    private static int rank(InetAddress address) {
        return address instanceof java.net.Inet4Address ? 0 : 1;
    }
}
