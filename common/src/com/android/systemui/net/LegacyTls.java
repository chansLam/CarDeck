package com.android.systemui.net;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.Provider;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * TLS 1.2 socket factory for Android 4.4 head units whose vendor ROM lacks both TLS 1.2 by default
 * and modern public CA roots. Ported from CarDeck
 * {@code common/src/main/java/com/shihab/diplay/DiPlayUpdateClient.kt} L222-274 ({@code legacyTls}).
 *
 * <ul>
 *   <li>Trust roots: prefers {@code assets/cacerts/ca-bundle.pem} (signed curl/Mozilla CA bundle)
 *       and falls back to {@code res/raw/cardeck_ca_bundle.pem}, parsed block by block — API 19's
 *       {@code generateCertificates()} returns empty / throws on multi-cert PEM files with
 *       {@code #} comment lines. Bad blocks are skipped; the bundle is only used when at least one
 *       root loaded, otherwise the system default trust store is used.</li>
 *   <li>Boundary on Android 4.4 (API 19): this custom {@link X509TrustManager} covers CarDeck's own
 *       HTTP stack ({@link Net} / OkHttp), NOT Android 4.4's system {@code WebView} (which cannot
 *       accept an injected {@code TrustManager}; CarDeck's built-in browser module has been removed,
 *       while other WebView apps on the device still depend on {@code /system/etc/security/cacerts/}).</li>
 *   <li>{@code SSLContext.getInstance("TLSv1.2", Conscrypt.newProvider())}, {@code init(null, tm, null)}.
 *       Hostname and certificate validation are never relaxed.</li>
 *   <li>CarDeck addition: if Conscrypt's JNI library cannot load (e.g. the x86 AVD running an
 *       armeabi-v7a-only APK) the platform {@code TLSv1.2} provider is used with the same trust
 *       managers, wrapped in {@link Tls12OnlySocketFactory} because API 19's platform sockets only
 *       enable SSLv3/TLSv1 by default ("Unable to find acceptable protocols ... [SSLv3, TLSv1]").</li>
 * </ul>
 */
public final class LegacyTls {

    private static final String TAG = "CarDeck.Net";
    private static final String BEGIN = "-----BEGIN CERTIFICATE-----";
    private static final String END = "-----END CERTIFICATE-----";

    public final SSLSocketFactory factory;
    public final X509TrustManager trust;
    /** "Conscrypt" or the platform provider name — for logs only. */
    public final String provider;
    /** Number of bundled roots loaded; 0 means the system trust store is in use. */
    public final int bundledRoots;

    private LegacyTls(SSLSocketFactory factory, X509TrustManager trust, String provider, int roots) {
        this.factory = factory;
        this.trust = trust;
        this.provider = provider;
        this.bundledRoots = roots;
    }

    private static LegacyTls sInstance;

    /** Lazily built, process-wide. Throws only if no TLS 1.2 context can be built at all. */
    public static synchronized LegacyTls get(Context context) throws Exception {
        if (sInstance == null) {
            sInstance = build(context);
        }
        return sInstance;
    }

    /** Clears the process-wide cached instance (intended for unit tests and post-update reload). */
    public static synchronized void reset() {
        sInstance = null;
    }

    private static LegacyTls build(Context context) throws Exception {
        KeyStore store = null;
        int loaded = 0;
        if (context != null) {
            try {
                store = KeyStore.getInstance(KeyStore.getDefaultType());
                store.load(null, null);
                loaded = loadBundle(context, store);
            } catch (Throwable t) {
                Log.w(TAG, "bundled CA load failed", t);
                loaded = 0;
            }
        }
        return buildWithStore(context, store, loaded);
    }

    /**
     * Builds a {@link LegacyTls} instance directly from raw PEM CA bundle bytes (used by unit
     * tests where Robolectric {@code Config.NONE} does not mount APK assets/resources).
     */
    static LegacyTls buildFromPemBytes(byte[] pemBytes) throws Exception {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        int loaded = (pemBytes != null && pemBytes.length > 0)
                ? loadPemBytesIntoStore(pemBytes, store)
                : 0;
        return buildWithStore(null, store, loaded);
    }

    private static LegacyTls buildWithStore(Context context, KeyStore store, int loaded) throws Exception {
        X509TrustManager systemTm = buildTrustManager(null);
        X509TrustManager bundledTm = loaded > 0 ? buildTrustManager(store) : null;
        X509TrustManager manager;
        if (systemTm != null && bundledTm != null) {
            manager = new CompositeTrustManager(systemTm, bundledTm);
        } else if (bundledTm != null) {
            manager = bundledTm;
        } else if (systemTm != null) {
            manager = systemTm;
        } else {
            throw new IllegalStateException("no X509TrustManager");
        }
        TrustManager[] managers = new TrustManager[]{manager};

        SSLContext ssl = null;
        String providerName = null;
        if (context != null) {
            try {
                // Non-:carplay processes skip synchronous .so extraction in attachBaseContext()
                // to keep cold boot fast; ensure libconscrypt_jni.so is unpacked here on the
                // background HTTP thread before touching Conscrypt.
                com.android.systemui.carplay.host.PrivilegedNativeLibraries.INSTANCE.ensure(context);
            } catch (Throwable t) {
                Log.w(TAG, "PrivilegedNativeLibraries.ensure before Conscrypt failed", t);
            }
        }
        try {
            if (org.conscrypt.Conscrypt.isAvailable()) {
                Provider conscrypt = org.conscrypt.Conscrypt.newProvider();
                // Prefer TLSv1.3 (which negotiates TLS 1.3 or TLS 1.2 with modern servers) and
                // gracefully fall back to TLSv1.2 if needed.
                try {
                    ssl = SSLContext.getInstance("TLSv1.3", conscrypt);
                } catch (Throwable ignored) {
                    ssl = SSLContext.getInstance("TLSv1.2", conscrypt);
                }
                ssl.init(null, managers, null);
                providerName = "Conscrypt";
            } else {
                Log.w(TAG, "Conscrypt native library not available for this ABI");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Conscrypt unavailable, using platform TLSv1.2", t);
            ssl = null;
        }
        if (ssl == null) {
            ssl = SSLContext.getInstance("TLSv1.2");
            ssl.init(null, managers, null);
            providerName = ssl.getProvider() != null ? ssl.getProvider().getName() : "platform";
        }
        SSLSocketFactory socketFactory = ssl.getSocketFactory();
        if (!"Conscrypt".equals(providerName)) {
            // API 19 platform OpenSSL supports TLSv1.2 but only enables SSLv3/TLSv1 on client
            // sockets, so OkHttp's TLS_1_2 spec finds no acceptable protocol. Enable TLSv1.2 only.
            socketFactory = new Tls12OnlySocketFactory(socketFactory);
        }
        Log.i(TAG, "legacy TLS ready: provider=" + providerName + " bundledRoots=" + loaded
                + " composite=" + (manager instanceof CompositeTrustManager));
        return new LegacyTls(socketFactory, manager, providerName, loaded);
    }

    private static X509TrustManager buildTrustManager(KeyStore store) {
        try {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(store);
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager) {
                    return (X509TrustManager) tm;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Tries the bundled Mozilla CA roots first (up-to-date through 2049), then falls back to the
     * system trust store so OEM/private roots still work while avoiding expired 2013 KitKat roots.
     */
    private static final class CompositeTrustManager implements X509TrustManager {
        private final X509TrustManager primary;
        private final X509TrustManager fallback;

        CompositeTrustManager(X509TrustManager primary, X509TrustManager fallback) {
            this.primary = primary;
            this.fallback = fallback;
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            try {
                fallback.checkClientTrusted(chain, authType);
            } catch (CertificateException first) {
                primary.checkClientTrusted(chain, authType);
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            try {
                fallback.checkServerTrusted(chain, authType);
            } catch (CertificateException first) {
                primary.checkServerTrusted(chain, authType);
            }
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            List<X509Certificate> out = new ArrayList<X509Certificate>();
            X509Certificate[] a = primary.getAcceptedIssuers();
            if (a != null) out.addAll(Arrays.asList(a));
            X509Certificate[] b = fallback.getAcceptedIssuers();
            if (b != null) out.addAll(Arrays.asList(b));
            return out.toArray(new X509Certificate[out.size()]);
        }
    }

    /** Wraps a platform factory so every socket has exactly {@code TLSv1.2} enabled (if supported). */
    static final class Tls12OnlySocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory mDelegate;

        Tls12OnlySocketFactory(SSLSocketFactory delegate) {
            mDelegate = delegate;
        }

        private java.net.Socket patch(java.net.Socket socket) {
            if (socket instanceof javax.net.ssl.SSLSocket) {
                javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket) socket;
                for (String p : ssl.getSupportedProtocols()) {
                    if ("TLSv1.2".equals(p)) {
                        ssl.setEnabledProtocols(new String[]{"TLSv1.2"});
                        break;
                    }
                }
                // API 19 also leaves the ECDHE/GCM suites disabled; OkHttp only offers suites that
                // are already enabled, so turn on the strong ones the socket supports.
                java.util.List<String> supported = java.util.Arrays.asList(
                        ssl.getSupportedCipherSuites());
                java.util.List<String> enabled = new java.util.ArrayList<String>();
                for (String suite : STRONG_SUITES) {
                    if (supported.contains(suite)) {
                        enabled.add(suite);
                    }
                }
                for (String suite : ssl.getEnabledCipherSuites()) {
                    if (!enabled.contains(suite)) {
                        enabled.add(suite);
                    }
                }
                ssl.setEnabledCipherSuites(enabled.toArray(new String[enabled.size()]));
                if (!sLogged) {
                    sLogged = true;
                    Log.i(TAG, "platform TLS socket: protocols="
                            + java.util.Arrays.toString(ssl.getEnabledProtocols())
                            + " supportedProtocols="
                            + java.util.Arrays.toString(ssl.getSupportedProtocols())
                            + " suites=" + java.util.Arrays.toString(ssl.getEnabledCipherSuites()));
                }
            }
            return socket;
        }

        private static boolean sLogged;

        private static final String[] STRONG_SUITES = {
                "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
                "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
                "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
                "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
                "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
                "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
                "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA",
                "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
                "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA",
                "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA",
                "TLS_RSA_WITH_AES_128_GCM_SHA256",
                "TLS_RSA_WITH_AES_256_GCM_SHA384",
        };

        @Override
        public String[] getDefaultCipherSuites() {
            return mDelegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return mDelegate.getSupportedCipherSuites();
        }

        @Override
        public java.net.Socket createSocket(java.net.Socket s, String host, int port,
                boolean autoClose) throws java.io.IOException {
            return patch(mDelegate.createSocket(s, host, port, autoClose));
        }

        @Override
        public java.net.Socket createSocket() throws java.io.IOException {
            return patch(mDelegate.createSocket());
        }

        @Override
        public java.net.Socket createSocket(String host, int port) throws java.io.IOException {
            return patch(mDelegate.createSocket(host, port));
        }

        @Override
        public java.net.Socket createSocket(String host, int port, java.net.InetAddress localHost,
                int localPort) throws java.io.IOException {
            return patch(mDelegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public java.net.Socket createSocket(java.net.InetAddress host, int port)
                throws java.io.IOException {
            return patch(mDelegate.createSocket(host, port));
        }

        @Override
        public java.net.Socket createSocket(java.net.InetAddress address, int port,
                java.net.InetAddress localAddress, int localPort) throws java.io.IOException {
            return patch(mDelegate.createSocket(address, port, localAddress, localPort));
        }
    }

    /**
     * Parses each PEM block individually; returns the number of certificates stored.
     *
     * <p>Prefers {@code assets/cacerts/ca-bundle.pem} (curl/Mozilla signed root bundle) and merges
     * with {@code res/raw/cardeck_ca_bundle.pem} if present as fallback, so our HTTP stack
     * ({@link Net}) always trusts modern roots even when {@code /system/etc/security/cacerts/} is
     * read-only on Android 4.4. Note: Android 4.4's system {@code WebView} cannot have a custom
     * {@link X509TrustManager} injected.
     */
    private static int loadBundle(Context context, KeyStore store) throws Exception {
        long startMs = android.os.SystemClock.uptimeMillis();
        byte[] rawBytes = null;
        try {
            byte[] assetBytes = RootCertManager.loadBundledPemFromAssets(context);
            if (assetBytes != null && assetBytes.length > 0) {
                rawBytes = assetBytes;
            }
        } catch (Throwable t) {
            Log.w(TAG, "assets/" + RootCertManager.ASSET_CA_BUNDLE + " unavailable, falling back to raw resource: " + t.getMessage());
        }
        if (rawBytes == null || rawBytes.length == 0) {
            InputStream in = context.getResources().openRawResource(
                    com.android.systemui.R.raw.cardeck_ca_bundle);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream(256 * 1024);
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    out.write(buffer, 0, read);
                }
                rawBytes = out.toByteArray();
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
        int loaded = loadPemBytesIntoStore(rawBytes, store);
        long elapsedMs = Math.max(0L, android.os.SystemClock.uptimeMillis() - startMs);
        Log.i(TAG, "PERF.tls.init=" + elapsedMs + "ms roots=" + loaded);
        return loaded;
    }

    private static int loadPemBytesIntoStore(byte[] pemBytes, KeyStore store) throws Exception {
        if (pemBytes == null || pemBytes.length == 0) {
            return 0;
        }
        byte[] beginBytes = BEGIN.getBytes("US-ASCII");
        byte[] endBytes = END.getBytes("US-ASCII");
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        int loaded = 0;
        int index = 0;
        int from = 0;
        while (true) {
            int begin = RootCertManager.indexOfAsciiBytes(pemBytes, beginBytes, from);
            if (begin < 0) {
                break;
            }
            int end = RootCertManager.indexOfAsciiBytes(pemBytes, endBytes, begin + beginBytes.length);
            if (end < 0) {
                break;
            }
            int blockEnd = end + endBytes.length;
            while (blockEnd < pemBytes.length
                    && (pemBytes[blockEnd] == '\r' || pemBytes[blockEnd] == '\n')) {
                blockEnd++;
            }
            from = blockEnd;
            try {
                Certificate cert = cf.generateCertificate(
                        new ByteArrayInputStream(pemBytes, begin, blockEnd - begin));
                store.setCertificateEntry("cardeck-root-" + index, cert);
                loaded++;
            } catch (Throwable t) {
                // Skip certificates old Android cannot parse; keep the rest.
                Log.w(TAG, "CA block " + index + " skipped: " + t);
            }
            index++;
        }
        return loaded;
    }
}
