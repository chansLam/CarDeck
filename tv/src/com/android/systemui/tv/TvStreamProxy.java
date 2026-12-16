package com.android.systemui.tv;

import android.content.Context;
import android.os.Build;
import android.text.TextUtils;
import android.util.Log;

import com.android.systemui.net.LegacyTls;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.ConnectionPool;
import okhttp3.ConnectionSpec;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.TlsVersion;

/**
 * Tiny localhost HTTP streaming proxy that lets Android 4.4 (API 19) {@code MediaPlayer} play
 * modern HTTPS HLS ({@code .m3u8}), HTTP→HTTPS 302 redirects, and MPEG-TS streams seamlessly.
 *
 * <p>Why this matters on API 19 (and Android 5.x/6.x with expired system CA roots):
 * <ul>
 *   <li>Stagefright's native {@code MediaPlayer} links against 2013 OpenSSL + system CA store, so
 *       modern HTTPS live streams fail TLS 1.2/1.3 negotiation or reject ISRG / DigiCert G2/G3 /
 *       GlobalSign R46 / Sectigo R46 / GTS / Certum / CFCA / TrustAsia certificates.</li>
 *   <li>Even {@code http://} IPTV URLs frequently 301/302-redirect to {@code https://} CDN nodes
 *       or serve {@code .m3u8} playlists whose sub-playlists, {@code .ts} segments, or
 *       {@code #EXT-X-KEY} URIs use {@code https://}. Routing ALL HTTP/HTTPS streams through the
 *       loopback proxy on API &lt; 24 eliminates every direct Stagefright OpenSSL code path.</li>
 *   <li>Many IPTV streams also send {@code HEAD} probes from Stagefright, require custom
 *       {@code User-Agent} / {@code Referer} headers, or use chunked/unknown-length TS responses.</li>
 *   <li>This proxy binds strictly to {@code 127.0.0.1} on an ephemeral port, fetches upstream via
 *       OkHttp + Conscrypt TLS 1.3/1.2 + our updated bundled Mozilla CA roots ({@code 158} roots
 *       valid through 2049), rewrites every sub-URI inside {@code .m3u8} manifests (including
 *       {@code #EXT-X-KEY}, {@code #EXT-X-MAP}, {@code #EXT-X-MEDIA}, {@code #EXT-X-I-FRAME-STREAM-INF},
 *       and variant/segment URLs) back through the loopback proxy, and streams binary segments with
 *       zero RAM buffering.</li>
 * </ul>
 */
public final class TvStreamProxy {

    private static final String TAG = "CarDeck.TvProxy";
    private static final String DEFAULT_UA = "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36";
    private static final int MAX_M3U8_BYTES = 2 * 1024 * 1024;
    private static final int MAX_HEADER_LINES = 64;
    private static final int MAX_HEADER_LINE_BYTES = 8 * 1024;
    private static final int MAX_ACCEPT_ERRORS = 10;
    private static final int MAX_WORKERS = 6;

    private final Context mContext;
    private final String mToken;
    private volatile boolean mRunning;
    private volatile boolean mClosed;
    private final java.util.Set<Socket> mClients = new java.util.HashSet<>();
    private final java.util.Set<okhttp3.Call> mCalls = new java.util.HashSet<>();
    private final Object mTlsLock = new Object();
    private ServerSocket mServer;
    private int mPort;
    private ExecutorService mPool;
    private OkHttpClient mClient;
    private volatile String mTlsProvider = "";
    private volatile int mBundledRoots = 0;

    public TvStreamProxy(Context context) {
        mContext = context.getApplicationContext();
        mToken = generateToken();
    }

    String getTokenForTest() {
        return mToken;
    }

    private static String generateToken() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            if (v < 16) sb.append('0');
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }

    public String getTlsSummary() {
        if (!TextUtils.isEmpty(mTlsProvider)) {
            return mTlsProvider + " / " + mBundledRoots + " 根证书";
        }
        return "TLS 1.3/1.2 代理就绪";
    }

    /** Eagerly warms up LegacyTls (Conscrypt + 158 bundled CA roots) on a background thread. */
    public void warmupTls() {
        try {
            getClient();
        } catch (Throwable t) {
            Log.w(TAG, "TLS warmup failed: " + t.getMessage());
        }
    }

    public synchronized void start() throws IOException {
        if (mClosed) throw new IOException("Proxy closed");
        if (mRunning) return;
        mServer = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        mPort = mServer.getLocalPort();
        mRunning = true;
        final AtomicInteger seq = new AtomicInteger(1);
        // A ThreadPoolExecutor only grows past corePoolSize once its queue is FULL, so the old
        // (core 2, max 6, queue 16) pool was effectively capped at 2 concurrent streams: a third
        // request (playlist refresh + 2 segment fetches + key) waited behind a long-lived segment
        // download. Use core == max with idle core timeout so all 6 workers are really available
        // and still drain to zero when TV is idle. Keep core > 0 (see history: core 0 queued the
        // first playlist request until the prepare timeout).
        ThreadPoolExecutor workerPool = new ThreadPoolExecutor(
                MAX_WORKERS, MAX_WORKERS, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(16),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "cardeck-tv-worker-" + seq.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                },
                new ThreadPoolExecutor.AbortPolicy());
        workerPool.allowCoreThreadTimeOut(true);
        mPool = workerPool;
        final ServerSocket listener = mServer;
        Thread acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                int consecutiveErrors = 0;
                while (mRunning) {
                    try {
                        final Socket client = listener.accept();
                        consecutiveErrors = 0;
                        synchronized (TvStreamProxy.this) {
                            if (mClosed || listener != mServer) {
                                client.close();
                                break;
                            }
                            mClients.add(client);
                        }
                        try {
                            workerPool.execute(new Runnable() {
                                @Override
                                public void run() {
                                    handleClient(client);
                                }
                            });
                        } catch (RejectedExecutionException rej) {
                            synchronized (TvStreamProxy.this) { mClients.remove(client); }
                            Log.w(TAG, "PERF.tv.proxy.reject queue full, closing client");
                            try { client.close(); } catch (Throwable ignored) {}
                        }
                    } catch (IOException e) {
                        if (!mRunning) break;
                        consecutiveErrors++;
                        Log.w(TAG, "accept error (" + consecutiveErrors + "): " + e.getMessage());
                        ServerSocket server = mServer;
                        if (server == null || server.isClosed()
                                || consecutiveErrors >= MAX_ACCEPT_ERRORS) {
                            Log.e(TAG, "stopping proxy accept loop after repeated errors");
                            synchronized (TvStreamProxy.this) {
                                if (listener == mServer) stop();
                            }
                            break;
                        }
                        try {
                            Thread.sleep(Math.min(500L, 50L * consecutiveErrors));
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }
        }, "cardeck-tv-proxy");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "PERF.tv.proxy.start port=" + mPort + " maxWorkers=" + MAX_WORKERS);
    }

    /** Terminal for this Activity. Queued URL preparation must never reopen the listener. */
    public synchronized void stop() {
        mClosed = true;
        mRunning = false;
        for (Socket socket : mClients) {
            try { socket.close(); } catch (IOException ignored) {}
        }
        mClients.clear();
        for (okhttp3.Call call : mCalls) call.cancel();
        mCalls.clear();
        if (mServer != null) {
            try {
                mServer.close();
            } catch (Throwable ignored) {
            }
            mServer = null;
        }
        if (mPool != null) {
            mPool.shutdownNow();
            mPool = null;
        }
        if (mClient != null) {
            try {
                mClient.connectionPool().evictAll();
            } catch (Throwable ignored) {
            }
            try {
                mClient.dispatcher().executorService().shutdown();
            } catch (Throwable ignored) {
            }
            mClient = null;
        }
    }

    /**
     * Returns a playable URL for {@code MediaPlayer}. Routes through the local Conscrypt TLS 1.3/1.2
     * &amp; bundled-CA proxy whenever:
     * <ul>
     *   <li>Running on Android &lt; 7.0 (API &lt; 24) for ANY {@code http://} or {@code https://}
     *       stream — this catches both direct {@code https://} streams AND {@code http://} URLs
     *       that 301/302-redirect to {@code https://} or return {@code .m3u8} playlists containing
     *       {@code https://} segments/keys, AND ensures our IPv4-first DNS + Conscrypt TLS 1.3/1.2
     *       + 158 bundled CA roots handle every hop; OR</li>
     *   <li>Running on any Android version for an {@code https://} stream (protects older Android
     *       7–10 devices whose system CA store lacks newer roots like Sectigo R46 / GlobalSign R46
     *       / ISRG X2), OR</li>
     *   <li>The stream specifies a custom {@code User-Agent} or {@code Referer} header.</li>
     * </ul>
     */
    public String wrapUrl(String rawUrl, String userAgent, String referer) {
        if (TextUtils.isEmpty(rawUrl)) return rawUrl;
        boolean needProxy = needsProxy(rawUrl, userAgent, referer,
                com.android.systemui.PlatformSdk.get());
        if (!needProxy) {
            return rawUrl;
        }
        if (!mRunning) {
            try {
                start();
            } catch (IOException e) {
                Log.w(TAG, "proxy start failed, falling back to direct URL", e);
                return rawUrl;
            }
        }
        return buildProxyUrl(mPort, mToken, rawUrl, userAgent, referer);
    }

    public static boolean needsProxy(String url, String ua, String ref, int sdkInt) {
        if (TextUtils.isEmpty(url)) return false;
        String lower = url.trim().toLowerCase(Locale.US);
        boolean isHttp = lower.startsWith("http://");
        boolean isHttps = lower.startsWith("https://");
        if (!isHttp && !isHttps) return false;
        // Avoid double-wrapping already-proxied loopback URLs
        if (lower.startsWith("http://127.0.0.1:") || lower.startsWith("http://localhost:")) {
            return false;
        }
        boolean hasHeaders = !TextUtils.isEmpty(ua) || !TextUtils.isEmpty(ref);
        // On API < 24 (Android 4.4 / 5.x / 6.x): proxy ALL http & https streams so Stagefright
        // never hits 2013 OpenSSL on 302 HTTP->HTTPS redirects or HTTPS segments inside HTTP m3u8.
        // On API >= 24: still proxy all https:// streams (and custom-header streams) so devices
        // with aging system CA stores (e.g. Android 7-10 missing Sectigo R46 / GlobalSign R46 /
        // ISRG X2) also benefit from our Conscrypt TLS 1.3/1.2 + 158 bundled Mozilla CA roots.
        return sdkInt < 24 || isHttps || hasHeaders;
    }

    public static String buildProxyUrl(int port, String rawUrl, String ua, String ref) {
        return buildProxyUrl(port, null, rawUrl, ua, ref);
    }

    public static String buildProxyUrl(int port, String token, String rawUrl, String ua, String ref) {
        try {
            // Preserve .m3u8 hint in path when applicable: Stagefright on API 19 inspects the
            // URL path extension in addition to Content-Type to select NuPlayer / HLS demuxer.
            String suffix = looksLikePlaylistUrl(rawUrl) ? "/stream.m3u8" : "/stream";
            String path = !TextUtils.isEmpty(token) ? ("/" + token + suffix) : suffix;
            StringBuilder sb = new StringBuilder();
            sb.append("http://127.0.0.1:").append(port)
                    .append(path).append("?u=").append(URLEncoder.encode(rawUrl, "UTF-8"));
            if (!TextUtils.isEmpty(ua)) {
                sb.append("&ua=").append(URLEncoder.encode(ua, "UTF-8"));
            }
            if (!TextUtils.isEmpty(ref)) {
                sb.append("&rf=").append(URLEncoder.encode(ref, "UTF-8"));
            }
            return sb.toString();
        } catch (Throwable t) {
            return rawUrl;
        }
    }

    /**
     * Validates upstream stream URLs: strictly http/https and never loopback (127.0.0.0/8, ::1,
     * localhost, 0.0.0.0) to prevent SSRF and self-proxy recursion.
     */
    public static boolean isAllowedUpstreamUrl(String rawUrl) {
        if (TextUtils.isEmpty(rawUrl)) return false;
        HttpUrl parsed = HttpUrl.parse(rawUrl.trim());
        if (parsed == null) return false;
        String scheme = parsed.scheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return false;
        }
        String host = parsed.host();
        if (TextUtils.isEmpty(host)) return false;
        return !isLoopbackHost(host);
    }

    static boolean isLoopbackHost(String host) {
        if (TextUtils.isEmpty(host)) return true;
        String h = host.trim().toLowerCase(Locale.US);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        if (h.isEmpty()) return true;
        if ("localhost".equals(h) || h.endsWith(".localhost")) return true;
        if ("::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h) || "::".equals(h) || "0.0.0.0".equals(h)) {
            return true;
        }
        if (h.startsWith("127.") || h.startsWith("::ffff:127.") || h.startsWith("0:0:0:0:0:ffff:127.")) {
            return true;
        }
        return false;
    }

    static String sanitizeHeaderValue(String value, String fallback) {
        if (value == null) return fallback;
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') continue;
            sb.append(c);
        }
        String cleaned = sb.toString().trim();
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    private static boolean looksLikePlaylistUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String u = url.trim().toLowerCase(Locale.US);
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        return u.endsWith(".m3u8") || u.endsWith(".m3u");
    }

    /** Lowest-BANDWIDTH variant of a master playlist, or null when [manifest] is already media. */
    public static String pickLowestVariant(String manifest, String baseUrl) {
        if (TextUtils.isEmpty(manifest) || !manifest.contains("#EXT-X-STREAM-INF")) return null;
        String[] lines = manifest.split("\\r?\\n");
        String best = null;
        int bestBw = Integer.MAX_VALUE;
        Integer pending = null;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pending = Integer.valueOf(parseBandwidth(line));
            } else if (pending != null && !line.isEmpty() && !line.startsWith("#")) {
                int bw = pending.intValue();
                pending = null;
                if (bw <= bestBw) {
                    bestBw = bw;
                    best = resolveUri(baseUrl, line);
                }
            }
        }
        return best;
    }

    public static List<String> mediaSegmentUrls(String manifest, String baseUrl) {
        List<String> out = new ArrayList<String>();
        if (TextUtils.isEmpty(manifest)) return out;
        String[] lines = manifest.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            out.add(resolveUri(baseUrl, line));
        }
        return out;
    }

    private static int parseBandwidth(String inf) {
        int idx = inf.indexOf("BANDWIDTH=");
        if (idx < 0) return Integer.MAX_VALUE - 1;
        int start = idx + "BANDWIDTH=".length();
        int end = start;
        while (end < inf.length() && inf.charAt(end) >= '0' && inf.charAt(end) <= '9') end++;
        if (end == start) return Integer.MAX_VALUE - 1;
        try {
            return Integer.parseInt(inf.substring(start, end));
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE - 1;
        }
    }

    /**
     * Rewrites all segment, sub-playlist, key, and map URIs inside an HLS {@code .m3u8} manifest
     * to route via the loopback proxy so Stagefright never opens a direct TLS connection even when
     * an {@code http://} entry redirects to {@code https://} or serves {@code https://} segments.
     */
    public static String rewriteM3u8Manifest(String manifest, String baseUrl, int proxyPort,
                                             String ua, String ref) {
        return rewriteM3u8Manifest(manifest, baseUrl, proxyPort, ua, ref, false);
    }

    /**
     * When {@code lowestVariantOnly} is set (API 19), a master playlist collapses to the single
     * lowest-BANDWIDTH media playlist instead of being forwarded with every variant. KitKat's
     * NuPlayer HLS decoder feeds one whole decoded frame per codec input buffer and aborts
     * mediaserver ({@code ACodec CHECK_LE buffer->size() <= capacity}, 64 KB) whenever an IDR/P
     * frame is larger. Low-bitrate variants keep access units under that cap far more often than
     * 1080p sources, and the proxy still fetches everything server-side so the device never picks
     * a heavy rendition itself.
     */
    public static String rewriteM3u8Manifest(String manifest, String baseUrl, int proxyPort,
                                             String ua, String ref, boolean lowestVariantOnly) {
        return rewriteM3u8Manifest(manifest, baseUrl, proxyPort, ua, ref, lowestVariantOnly, null);
    }

    public static String rewriteM3u8Manifest(String manifest, String baseUrl, int proxyPort,
                                             String ua, String ref, boolean lowestVariantOnly,
                                             String token) {
        if (TextUtils.isEmpty(manifest)) return "";
        if (lowestVariantOnly && manifest.contains("#EXT-X-STREAM-INF")) {
            String collapsed = collapseToLowestVariant(manifest, baseUrl, proxyPort, ua, ref, token);
            if (collapsed != null) return collapsed;
        }
        String[] lines = manifest.split("\\r?\\n");
        StringBuilder out = new StringBuilder(manifest.length() + 512);
        for (String rawLine : lines) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty()) {
                out.append('\n');
                continue;
            }
            if (trimmed.startsWith("#")) {
                // Rewrite all URI="..." attributes inside #EXT-X-KEY / #EXT-X-MEDIA /
                // #EXT-X-MAP / #EXT-X-I-FRAME-STREAM-INF / #EXT-X-SESSION-KEY tags.
                if (trimmed.contains("URI=\"")) {
                    out.append(rewriteUriAttribute(trimmed, baseUrl, proxyPort, ua, ref, token))
                            .append('\n');
                } else {
                    out.append(trimmed).append('\n');
                }
            } else {
                String resolved = resolveUri(baseUrl, trimmed);
                // Always keep sub-playlists and segments inside the proxy when proxy is active so
                // HTTP->HTTPS redirects, IPv4-first DNS, and custom headers remain intact.
                String lower = resolved.toLowerCase(Locale.US);
                if (lower.startsWith("http://") || lower.startsWith("https://")) {
                    out.append(playlistUrl(baseUrl, proxyPort, token, resolved, ua, ref)).append('\n');
                } else {
                    out.append(resolved).append('\n');
                }
            }
        }
        return out.toString();
    }

    /**
     * Collapses a master playlist to its lowest-BANDWIDTH variant while keeping it a valid master
     * playlist: the chosen {@code #EXT-X-STREAM-INF} stays paired with its (proxied) URI. A bare
     * URI without that tag is parsed by KitKat's M3UParser as a media playlist item lacking
     * {@code #EXTINF} and rejected as ERROR_MALFORMED. Other variants (and their URIs) and
     * I-frame playlists are dropped; session-level tags such as {@code #EXT-X-MEDIA} are kept
     * (URIs proxied) so the kept variant's AUDIO/SUBTITLES group references stay resolvable.
     *
     * @return the collapsed playlist, or null when no STREAM-INF/URI pair was found.
     */
    static String collapseToLowestVariant(String manifest, String baseUrl, int proxyPort,
                                          String ua, String ref, String token) {
        String[] lines = manifest.split("\\r?\\n");
        int chosenInf = -1;
        int chosenUri = -1;
        int bestBw = Integer.MAX_VALUE;
        int pendingInf = -1;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingInf = i;
            } else if (pendingInf >= 0 && !line.isEmpty() && !line.startsWith("#")) {
                int bw = parseBandwidth(lines[pendingInf].trim());
                // Same tie-break as pickLowestVariant(): the last of equal bandwidths wins.
                if (bw <= bestBw) {
                    bestBw = bw;
                    chosenInf = pendingInf;
                    chosenUri = i;
                }
                pendingInf = -1;
            }
        }
        if (chosenInf < 0 || chosenUri < 0) return null;
        StringBuilder out = new StringBuilder(manifest.length() + 256);
        boolean skipNextUri = false;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.isEmpty()) continue;
            if (i == chosenInf) {
                out.append(trimmed).append('\n');
            } else if (i == chosenUri) {
                String resolved = resolveUri(baseUrl, trimmed);
                String lower = resolved.toLowerCase(Locale.US);
                if (lower.startsWith("http://") || lower.startsWith("https://")) {
                    out.append(playlistUrl(baseUrl, proxyPort, token, resolved, ua, ref)).append('\n');
                } else {
                    out.append(resolved).append('\n');
                }
            } else if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                skipNextUri = true; // a heavier variant: drop the tag and its URI
            } else if (trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF")) {
                // Trick-play renditions are never used by MediaPlayer; drop them.
            } else if (trimmed.startsWith("#")) {
                if (trimmed.contains("URI=\"")) {
                    out.append(rewriteUriAttribute(trimmed, baseUrl, proxyPort, ua, ref, token))
                            .append('\n');
                } else {
                    out.append(trimmed).append('\n');
                }
            } else if (skipNextUri) {
                skipNextUri = false;
            }
            // A stray URI line outside any STREAM-INF pair is not valid in a master playlist; drop it.
        }
        return out.toString();
    }

    private static String rewriteUriAttribute(String line, String baseUrl, int port,
                                              String ua, String ref, String token) {
        int searchFrom = 0;
        StringBuilder sb = new StringBuilder(line.length() + 96);
        while (true) {
            int idx = line.indexOf("URI=\"", searchFrom);
            if (idx < 0) {
                sb.append(line.substring(searchFrom));
                break;
            }
            int start = idx + 5;
            int end = line.indexOf('"', start);
            if (end < 0) {
                sb.append(line.substring(searchFrom));
                break;
            }
            sb.append(line.substring(searchFrom, start));
            String orig = line.substring(start, end);
            String resolved = resolveUri(baseUrl, orig);
            String lower = resolved.toLowerCase(Locale.US);
            if (lower.startsWith("http://") || lower.startsWith("https://")) {
                sb.append(playlistUrl(baseUrl, port, token, resolved, ua, ref));
            } else {
                sb.append(orig);
            }
            searchFrom = end;
        }
        return sb.toString();
    }

    private static String playlistUrl(String base, int port, String token, String target,
            String ua, String ref) {
        boolean preserve = sameOrigin(HttpUrl.parse(base), HttpUrl.parse(target));
        return buildProxyUrl(port, token, target, preserve ? ua : null, preserve ? ref : null);
    }

    static String resolveUri(String baseUrl, String relative) {
        if (TextUtils.isEmpty(relative)) return baseUrl;
        String lower = relative.toLowerCase(Locale.US);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return relative;
        }
        try {
            return URI.create(baseUrl).resolve(relative).toString();
        } catch (Throwable ignored) {
            return relative;
        }
    }

    private void handleClient(Socket socket) {
        okhttp3.Call call = null;
        boolean headersSent = false;
        try {
            socket.setSoTimeout(15_000);
            InputStream clientIn = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            String requestLine = readLineBounded(clientIn, MAX_HEADER_LINE_BYTES);
            if (requestLine == null) return;
            String rangeHeader = null;
            int headerCount = 0;
            String hdr;
            while ((hdr = readLineBounded(clientIn, MAX_HEADER_LINE_BYTES)) != null && !hdr.isEmpty()) {
                headerCount++;
                if (headerCount > MAX_HEADER_LINES) {
                    headersSent = true;
                    sendError(out, 431, "Request Header Fields Too Large");
                    return;
                }
                if (hdr.toLowerCase(Locale.US).startsWith("range:")) {
                    rangeHeader = sanitizeHeaderValue(hdr.substring(6), null);
                }
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                headersSent = true;
                sendError(out, 400, "Bad Request");
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            boolean isHead = "HEAD".equals(method);
            if (!"GET".equals(method) && !isHead) {
                headersSent = true;
                sendError(out, 405, "Method Not Allowed");
                return;
            }
            String pathAndQuery = parts[1];
            int qIdx = pathAndQuery.indexOf('?');
            if (qIdx < 0) {
                headersSent = true;
                sendError(out, 403, "Forbidden");
                return;
            }
            String reqPath = pathAndQuery.substring(0, qIdx);
            String pathToken = extractPathToken(reqPath);
            String queryToken = "";
            String targetUrl = "";
            String ua = "";
            String rf = "";
            for (String kv : pathAndQuery.substring(qIdx + 1).split("&")) {
                int eq = kv.indexOf('=');
                if (eq <= 0) continue;
                String k = kv.substring(0, eq);
                String v = URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
                if ("u".equals(k)) targetUrl = v;
                else if ("ua".equals(k)) ua = sanitizeHeaderValue(v, "");
                else if ("rf".equals(k)) rf = sanitizeHeaderValue(v, "");
                else if ("t".equals(k)) queryToken = v;
            }
            String suppliedToken = !TextUtils.isEmpty(pathToken) ? pathToken : queryToken;
            if (!constantTimeTokenEquals(mToken, suppliedToken)) {
                headersSent = true;
                sendError(out, 403, "Forbidden");
                return;
            }
            if (!isAllowedUpstreamUrl(targetUrl)) {
                headersSent = true;
                sendError(out, 403, "Forbidden");
                return;
            }

            OkHttpClient client = getClient();
            Request.Builder req = new Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", !TextUtils.isEmpty(ua) ? ua : DEFAULT_UA)
                    .header("Accept", "*/*");
            if (isHead) {
                req.head();
            }
            if (!TextUtils.isEmpty(rf)) {
                req.header("Referer", rf);
            }
            if (!TextUtils.isEmpty(rangeHeader)) {
                req.header("Range", rangeHeader);
            }

            call = client.newCall(req.build());
            synchronized (this) {
                if (mClosed) return;
                mCalls.add(call);
            }
            Response resp = call.execute();
            try {
                ResponseBody body = resp.body();
                if (!resp.isSuccessful() || (!isHead && body == null)) {
                    headersSent = true;
                    sendError(out, resp.code(), sanitizeHeaderValue(resp.message(), "Error"));
                    return;
                }
                String ct = sanitizeHeaderValue(resp.header("Content-Type"), "application/octet-stream");
                String finalUrl = resp.request().url().toString();
                // Never put stripped request headers back into nested playlists.
                ua = resp.request().header("User-Agent");
                rf = resp.request().header("Referer");
                if (!isAllowedUpstreamUrl(finalUrl)) {
                    headersSent = true;
                    sendError(out, 403, "Forbidden");
                    return;
                }
                boolean isM3u8 = isPlaylistResponse(ct, finalUrl);

                if (isHead) {
                    StringBuilder h = new StringBuilder();
                    h.append("HTTP/1.1 ").append(resp.code()).append(" OK\r\n");
                    h.append("Content-Type: ")
                            .append(isM3u8 ? "application/vnd.apple.mpegurl" : ct).append("\r\n");
                    if (!isM3u8 && body != null && body.contentLength() >= 0) {
                        h.append("Content-Length: ").append(body.contentLength()).append("\r\n");
                    }
                    h.append("Accept-Ranges: bytes\r\n");
                    h.append("Connection: close\r\n\r\n");
                    headersSent = true;
                    out.write(h.toString().getBytes("US-ASCII"));
                    out.flush();
                    return;
                }

                // Some IPTV servers return playlists with Content-Type: application/octet-stream
                // and extension-less URLs (e.g. /live/play?id=cctv1). Sniff the first 64 bytes for
                // #EXTM3U so we never miss rewriting HTTPS segments inside extension-less playlists.
                if (isM3u8) {
                    if (body.contentLength() > MAX_M3U8_BYTES) {
                        headersSent = true;
                        sendError(out, 502, "Playlist Too Large");
                        return;
                    }
                    String text = readBoundedUtf8(body.byteStream(), null, 0, MAX_M3U8_BYTES);
                    headersSent = true;
                    writeRewrittenPlaylist(out, text, finalUrl, ua, rf);
                } else {
                    InputStream in = body.byteStream();
                    byte[] firstBuf = new byte[16 * 1024];
                    int firstRead = in.read(firstBuf);
                    if (firstRead > 0 && looksLikeM3u8Prefix(firstBuf, firstRead)) {
                        String text = readBoundedUtf8(in, firstBuf, firstRead, MAX_M3U8_BYTES);
                        headersSent = true;
                        writeRewrittenPlaylist(out, text, finalUrl, ua, rf);
                    } else {
                        StringBuilder h = new StringBuilder();
                        h.append("HTTP/1.1 ").append(resp.code()).append(" ")
                                .append(resp.code() == 206 ? "Partial Content" : "OK").append("\r\n");
                        h.append("Content-Type: ").append(ct).append("\r\n");
                        long len = body.contentLength();
                        if (len >= 0) {
                            h.append("Content-Length: ").append(len).append("\r\n");
                        }
                        String cr = sanitizeHeaderValue(resp.header("Content-Range"), null);
                        if (!TextUtils.isEmpty(cr)) {
                            h.append("Content-Range: ").append(cr).append("\r\n");
                        }
                        h.append("Connection: close\r\n\r\n");
                        headersSent = true;
                        out.write(h.toString().getBytes("US-ASCII"));
                        if (firstRead > 0) {
                            out.write(firstBuf, 0, firstRead);
                        }
                        byte[] buf = new byte[16 * 1024];
                        int n;
                        while (mRunning && (n = in.read(buf)) >= 0) {
                            out.write(buf, 0, n);
                        }
                        out.flush();
                    }
                }
            } finally {
                resp.close();
            }
        } catch (Throwable t) {
            if (mRunning) {
                Log.w(TAG, "proxy stream error: " + t.getClass().getSimpleName());
            }
            if (!headersSent) {
                try {
                    sendError(socket.getOutputStream(), 502, "Upstream TLS/IO Error");
                } catch (Throwable ignored) {
                }
            }
        } finally {
            synchronized (this) {
                mClients.remove(socket);
                mCalls.remove(call);
            }
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String extractPathToken(String path) {
        if (TextUtils.isEmpty(path) || !path.startsWith("/")) return "";
        int secondSlash = path.indexOf('/', 1);
        if (secondSlash <= 1) return "";
        String suffix = path.substring(secondSlash);
        if (!"/stream".equals(suffix) && !"/stream.m3u8".equals(suffix)) {
            return "";
        }
        return path.substring(1, secondSlash);
    }

    private static boolean constantTimeTokenEquals(String expected, String actual) {
        if (expected == null || actual == null) return false;
        try {
            return MessageDigest.isEqual(expected.getBytes("UTF-8"), actual.getBytes("UTF-8"));
        } catch (Throwable t) {
            return false;
        }
    }

    private static String readLineBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (baos.size() >= maxBytes) {
                throw new IOException("HTTP header line exceeds " + maxBytes + " bytes");
            }
            baos.write(b);
        }
        if (b == -1 && baos.size() == 0) {
            return null;
        }
        byte[] raw = baos.toByteArray();
        int len = raw.length;
        if (len > 0 && raw[len - 1] == '\r') {
            len--;
        }
        return new String(raw, 0, len, "US-ASCII");
    }

    private String readBoundedUtf8(InputStream in, byte[] prefix, int prefixLen, int maxBytes)
            throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
        if (prefix != null && prefixLen > 0) {
            if (prefixLen > maxBytes) {
                throw new IOException("playlist exceeds " + maxBytes + " bytes");
            }
            baos.write(prefix, 0, prefixLen);
        }
        byte[] tmp = new byte[8192];
        int r;
        while (mRunning && (r = in.read(tmp)) >= 0) {
            if (r == 0) continue;
            if (baos.size() + r > maxBytes) {
                throw new IOException("playlist exceeds " + maxBytes + " bytes");
            }
            baos.write(tmp, 0, r);
        }
        return new String(baos.toByteArray(), "UTF-8");
    }

    private void writeRewrittenPlaylist(OutputStream out, String text, String finalUrl,
                                        String ua, String rf) throws IOException {
        // API < 24 (the shipping head unit) gets the lowest rendition only; see
        // rewriteM3u8Manifest(...) for the 64 KB access-unit limit this works around.
        boolean lowestVariantOnly = com.android.systemui.PlatformSdk.get() < 24;
        String rewritten = rewriteM3u8Manifest(
                text, finalUrl, mPort, ua, rf, lowestVariantOnly, mToken);
        byte[] bytes = rewritten.getBytes("UTF-8");
        String header = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/vnd.apple.mpegurl\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes("US-ASCII"));
        out.write(bytes);
        out.flush();
    }

    public static boolean looksLikeM3u8Prefix(byte[] buf, int len) {
        if (buf == null || len < 7) return false;
        int i = 0;
        // Skip optional UTF-8 BOM (EF BB BF) and leading whitespace
        if (len >= 3 && (buf[0] & 0xFF) == 0xEF && (buf[1] & 0xFF) == 0xBB && (buf[2] & 0xFF) == 0xBF) {
            i = 3;
        }
        while (i < len && (buf[i] == ' ' || buf[i] == '\t' || buf[i] == '\r' || buf[i] == '\n')) {
            i++;
        }
        if (i + 7 > len) return false;
        return buf[i] == '#' && buf[i + 1] == 'E' && buf[i + 2] == 'X' && buf[i + 3] == 'T'
                && buf[i + 4] == 'M' && buf[i + 5] == '3' && buf[i + 6] == 'U';
    }

    private static boolean isPlaylistResponse(String contentType, String url) {
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.US);
        if (ct.contains("mpegurl") || ct.contains("m3u")) return true;
        String u = url == null ? "" : url.toLowerCase(Locale.US);
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        return u.endsWith(".m3u8") || u.endsWith(".m3u");
    }

    private static void sendError(OutputStream out, int code, String msg) {
        try {
            String safeMsg = sanitizeHeaderValue(msg, "Error");
            String resp = "HTTP/1.1 " + code + " " + safeMsg
                    + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
            out.write(resp.getBytes("US-ASCII"));
            out.flush();
        } catch (Throwable ignored) {
        }
    }

    private OkHttpClient getClient() throws Exception {
        // TLS setup can touch disk. Do not hold the lifecycle lock while building the client.
        synchronized (mTlsLock) {
            synchronized (this) {
                if (mClosed) throw new IOException("Proxy closed");
                if (mClient != null) return mClient;
            }
            OkHttpClient built = buildClient();
            synchronized (this) {
                if (mClosed) throw new IOException("Proxy closed");
                mClient = built;
                return built;
            }
        }
    }

    private static boolean sameOrigin(HttpUrl a, HttpUrl b) {
        return a != null && b != null && a.scheme().equals(b.scheme())
                && a.host().equals(b.host()) && a.port() == b.port();
    }

    /** Application interceptor so each destination is checked before any connection to it. */
    static final class StreamRedirects implements Interceptor {
        @Override public Response intercept(Chain chain) throws IOException {
            Request request = chain.request();
            for (int hops = 0; ; hops++) {
                Response response = chain.proceed(request);
                String location = response.header("Location");
                if (!response.isRedirect() || location == null) return response;
                response.close();
                if (hops >= 20) throw new IOException("Too many stream redirects");
                HttpUrl previous = request.url();
                HttpUrl next = previous.resolve(location);
                if (next == null || !isAllowedUpstreamUrl(next.toString())
                        || (previous.isHttps() && !next.isHttps())) {
                    throw new IOException("Blocked stream redirect");
                }
                Request.Builder follow = request.newBuilder().url(next);
                if (!sameOrigin(previous, next)) {
                    follow.removeHeader("Referer").removeHeader("Authorization")
                            .removeHeader("Cookie").header("User-Agent", DEFAULT_UA);
                }
                request = follow.build();
            }
        }
    }

    private OkHttpClient buildClient() throws Exception {
        System.setProperty("java.net.preferIPv4Stack", "true");
        System.setProperty("java.net.preferIPv6Addresses", "false");
        LegacyTls tls = LegacyTls.get(mContext);
        mTlsProvider = tls.provider;
        mBundledRoots = tls.bundledRoots;
        ConnectionSpec modernTls = new ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
                .build();
        OkHttpClient built = new OkHttpClient.Builder()
                .connectionSpecs(Arrays.asList(modernTls, ConnectionSpec.CLEARTEXT))
                .protocols(Arrays.asList(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .connectionPool(new ConnectionPool(6, 2, TimeUnit.MINUTES))
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(new StreamRedirects())
                .retryOnConnectionFailure(true)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .sslSocketFactory(tls.factory, tls.trust)
                .dns(new Dns() {
                    @Override
                    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
                        if (isLoopbackHost(hostname)) {
                            throw new UnknownHostException("loopback target blocked: " + hostname);
                        }
                        List<InetAddress> resolved = Dns.SYSTEM.lookup(hostname);
                        List<InetAddress> addrs = new ArrayList<InetAddress>(resolved.size());
                        for (int i = 0; i < resolved.size(); i++) {
                            InetAddress a = resolved.get(i);
                            if (a.isLoopbackAddress() || a.isAnyLocalAddress()) {
                                continue;
                            }
                            addrs.add(a);
                        }
                        if (addrs.isEmpty()) {
                            throw new UnknownHostException("loopback target blocked: " + hostname);
                        }
                        Collections.sort(addrs, new Comparator<InetAddress>() {
                            @Override
                            public int compare(InetAddress a, InetAddress b) {
                                int ra = a instanceof Inet4Address ? 0 : 1;
                                int rb = b instanceof Inet4Address ? 0 : 1;
                                return ra - rb;
                            }
                        });
                        return addrs;
                    }
                })
                .build();
        Log.i(TAG, "TvStreamProxy TLS client ready: provider=" + tls.provider
                + " bundledRoots=" + tls.bundledRoots);
        return built;
    }
}
