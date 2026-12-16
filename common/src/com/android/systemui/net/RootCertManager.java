package com.android.systemui.net;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;

import com.android.systemui.Diag;
import com.android.systemui.ui.CarDeckSettings;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.X509EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Android 4.4 (API 19) system root CA certificate inspector &amp; transactional updater.
 *
 * <p>Solves the real KitKat HTTPS failure problem: Android 4.4 ships a 2013/2014 CA store in
 * {@code /system/etc/security/cacerts/} that lacks modern roots such as Let's Encrypt
 * {@code ISRG Root X1}, DigiCert Global Root G2, and Google Trust Services.
 *
 * <p>Architecture &amp; guarantees:
 * <ul>
 *   <li><b>Bundled signed CA collection in APK assets</b>: {@code assets/cacerts/ca-bundle.pem}
 *       + {@code assets/cacerts/ca-bundle.manifest.json}, derived from curl/Mozilla NSS
 *       ({@code https://curl.se/ca/cacert.pem}, Mozilla certdata 2026-11-05, fetched 2026-11-28,
 *       118 roots). Never downloads plaintext CA bundles over plain HTTP.</li>
 *   <li><b>Signature + monotonic version check</b>: verifies ECDSA P-256 ({@code SHA256withECDSA})
 *       signature against the built-in public key and enforces {@code version > installedVersion}
 *       (anti-downgrade).</li>
 *   <li><b>Android 4.4 system store layout</b>: writes PEM certificates to
 *       {@code /system/etc/security/cacerts/<subject_hash_old>.<idx>} (where
 *       {@code subject_hash_old} is the OpenSSL pre-1.0 MD5 subject-name hash used by Android
 *       BoringSSL/OpenSSL {@code X509_subject_name_hash_old}, with collision index {@code .0/.1/.2}),
 *       mode {@code 0644}, owner {@code root:root}.</li>
 *   <li><b>Explicit writability probe &amp; graceful degradation</b>: before modifying anything,
 *       probes whether {@code /system} is writable or can be remounted {@code rw}. If read-only or
 *       permission denied (e.g. {@code android.uid.system} UID 1000 without root/remount rights),
 *       fails explicitly with {@link Status#PERMISSION_DENIED} — never silently.</li>
 *   <li><b>Backup + self-check + rollback</b>: backs up the existing cacerts directory before
 *       writing, self-checks written certs (count, parseability, ISRG Root X1 presence), and
 *       automatically restores backup on any write or verification error.</li>
 *   <li><b>Runtime HTTP fallback (honest boundary)</b>: {@link LegacyTls} / {@link Net} loads the
 *       bundled {@code assets/cacerts/ca-bundle.pem} into a custom {@link X509TrustManager} so
 *       CarDeck's own HTTP stack works even if {@code /system} is read-only. Android 4.4's system
 *       {@code WebView} CANNOT have a custom {@link X509TrustManager} injected; system WebView
 *       apps on the device rely on {@code /system/etc/security/cacerts/} being updated.</li>
 * </ul>
 */
public final class RootCertManager {

    private static final String TAG = "CarDeck.Cert";

    public static final String SYSTEM_CACERTS_PATH = "/system/etc/security/cacerts";
    public static final String ASSET_CA_BUNDLE = "cacerts/ca-bundle.pem";
    public static final String ASSET_CA_MANIFEST = "cacerts/ca-bundle.manifest.json";

    /** Built-in ECDSA P-256 (prime256v1) SubjectPublicKeyInfo (DER Base64) for verifying CA bundles. */
    public static final String BUILTIN_PUBLIC_KEY_B64 =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAECkbxjSDjAfrTT9lHz9yLxX/Een+fhvBRL2VIPrYegIjbr4IZrFrrU5b8F80H6ldQU7VOzeAbF81oO6U2698//A==";

    public static final String BUNDLED_SOURCE_DESC =
            "curl/Mozilla CA bundle (curl.se/ca/cacert.pem, Mozilla certdata 2026-11-05, 抓取 2026-11-28)";

    private static final String PEM_BEGIN = "-----BEGIN CERTIFICATE-----";
    private static final String PEM_END = "-----END CERTIFICATE-----";
    private static final int MAX_REMOTE_BUNDLE_BYTES = 1024 * 1024;
    private static final int MAX_REMOTE_MANIFEST_BYTES = 32 * 1024;
    private static final int MIN_VALID_CERT_COUNT = 50;

    private RootCertManager() {
    }

    // ------------------------------------------------------------------ Data models

    public enum Status {
        OK,
        ALREADY_UP_TO_DATE,
        NO_NETWORK,
        VERIFY_FAILED,
        DOWNGRADE_REJECTED,
        PERMISSION_DENIED,
        WRITE_FAILED_ROLLED_BACK,
        ROLLBACK_FAILED
    }

    /** Snapshot of the current system root CA store (e.g. /system/etc/security/cacerts). */
    public static final class SystemCertStatus {
        public final String storePath;
        public final int count;
        public final String oldestCertDate;
        public final long oldestCertEpochMs;
        public final boolean hasIsrgRootX1;
        public final boolean directoryExists;
        public final boolean directoryWritable;
        public final long installedVersion;
        public final String lastUpdateTime;
        public final String lastUpdateResult;

        public SystemCertStatus(
                String storePath,
                int count,
                String oldestCertDate,
                long oldestCertEpochMs,
                boolean hasIsrgRootX1,
                boolean directoryExists,
                boolean directoryWritable,
                long installedVersion,
                String lastUpdateTime,
                String lastUpdateResult) {
            this.storePath = storePath;
            this.count = count;
            this.oldestCertDate = oldestCertDate;
            this.oldestCertEpochMs = oldestCertEpochMs;
            this.hasIsrgRootX1 = hasIsrgRootX1;
            this.directoryExists = directoryExists;
            this.directoryWritable = directoryWritable;
            this.installedVersion = installedVersion;
            this.lastUpdateTime = lastUpdateTime;
            this.lastUpdateResult = lastUpdateResult;
        }
    }

    /** Signed CA bundle manifest parsed from JSON. */
    public static final class BundleManifest {
        public final long version;
        public final String source;
        public final String sourceDate;
        public final String fetchedDate;
        public final int certCount;
        public final String sha256;
        public final String bundleFile;
        public final String bundleUrl;
        public final String algorithm;
        public final String keyId;
        public final String signatureBase64;

        public BundleManifest(
                long version,
                String source,
                String sourceDate,
                String fetchedDate,
                int certCount,
                String sha256,
                String bundleFile,
                String bundleUrl,
                String algorithm,
                String keyId,
                String signatureBase64) {
            this.version = version;
            this.source = source;
            this.sourceDate = sourceDate;
            this.fetchedDate = fetchedDate;
            this.certCount = certCount;
            this.sha256 = sha256;
            this.bundleFile = bundleFile;
            this.bundleUrl = bundleUrl;
            this.algorithm = algorithm;
            this.keyId = keyId;
            this.signatureBase64 = signatureBase64;
        }

        /** Canonical bytes covered by the ECDSA signature. */
        public byte[] canonicalSigningPayload() {
            String s = version + "\n" + sha256.toLowerCase(Locale.US) + "\n"
                    + certCount + "\n" + sourceDate + "\n";
            return s.getBytes(StandardCharsets.UTF_8);
        }
    }

    /** Pair of manifest JSON + PEM payload fetched from remote HTTPS or local APK assets. */
    public static final class SignedBundlePackage {
        public final BundleManifest manifest;
        public final byte[] pemBytes;
        public final String originLabel;

        public SignedBundlePackage(BundleManifest manifest, byte[] pemBytes, String originLabel) {
            this.manifest = manifest;
            this.pemBytes = pemBytes;
            this.originLabel = originLabel;
        }
    }

    /** Outcome of a root CA update attempt. */
    public static final class UpdateResult {
        public final Status status;
        public final String message;
        public final String detail;
        public final long version;
        public final int writtenCount;
        public final boolean rolledBack;

        public UpdateResult(Status status, String message, String detail,
                            long version, int writtenCount, boolean rolledBack) {
            this.status = status;
            this.message = message;
            this.detail = detail;
            this.version = version;
            this.writtenCount = writtenCount;
            this.rolledBack = rolledBack;
        }

        public boolean isSuccess() {
            return status == Status.OK || status == Status.ALREADY_UP_TO_DATE;
        }
    }

    /** Strategy interface for system partition operations (real Android shell or test double). */
    public interface SystemStoreOps {
        /**
         * Ensures the target cacerts directory is writable (may attempt remount rw on /system).
         *
         * @return null on success, or a human-readable failure reason on permission/ro failure.
         */
        String prepareWritable(File targetDir);

        /** Restores read-only mount state if remounted earlier (best-effort). */
        void restoreReadOnly();

        /** Applies chmod 644 &amp; chown root:root on each written cert file; returns null on ok. */
        String applyPermissions(File certFile);

        /**
         * Writes raw bytes to {@code dest} (optional hook so tests can inject a mid-write fault
         * to exercise rollback).
         */
        void writeCertFile(File dest, byte[] data) throws IOException;
    }

    /** Strategy interface for fetching a signed bundle (remote HTTPS or bundled asset). */
    public interface BundleFetcher {
        /**
         * Fetches the signed CA package.
         *
         * @return signed package, or throws {@link FetchException} with a classified {@link Status}.
         */
        SignedBundlePackage fetch() throws FetchException;
    }

    public static final class FetchException extends Exception {
        public final Status status;

        public FetchException(Status status, String message) {
            super(message);
            this.status = status;
        }

        public FetchException(Status status, String message, Throwable cause) {
            super(message, cause);
            this.status = status;
        }
    }

    /** Sink for structured telemetry events ({@code CERT.*}). */
    public interface TelemetrySink {
        void emit(String event, String payload);
    }

    // ------------------------------------------------------------------ Inspection

    /** Inspects {@code /system/etc/security/cacerts} and logs {@code CERT.count/oldest/isrg}. */
    public static SystemCertStatus inspectSystemStore(Context ctx) {
        return inspectDirectory(ctx, new File(SYSTEM_CACERTS_PATH), defaultSink(ctx));
    }

    /** Inspects an arbitrary cacerts directory (used both in production and unit tests). */
    public static SystemCertStatus inspectDirectory(Context ctx, File dir, TelemetrySink sink) {
        TelemetrySink log = sink != null ? sink : defaultSink(ctx);
        boolean exists = dir != null && dir.isDirectory();
        boolean writable = exists && canDirectWrite(dir);
        int count = 0;
        long oldestMs = Long.MAX_VALUE;
        boolean hasIsrg = false;

        if (exists) {
            File[] files = dir.listFiles();
            if (files != null) {
                CertificateFactory cf = createX509Factory();
                for (File f : files) {
                    if (f == null || !f.isFile()) continue;
                    X509Certificate cert = readSingleCertFile(f, cf);
                    if (cert == null) continue;
                    count++;
                    Date notBefore = cert.getNotBefore();
                    if (notBefore != null && notBefore.getTime() < oldestMs) {
                        oldestMs = notBefore.getTime();
                    }
                    if (!hasIsrg && isIsrgRootX1(cert)) {
                        hasIsrg = true;
                    }
                }
            }
        }

        String oldestStr = oldestMs == Long.MAX_VALUE ? "未知" : formatDateUtc(oldestMs);
        long installedVer = readInstalledVersion(ctx);
        String lastTime = ctx != null
                ? trimToEmpty(CarDeckSettings.getString(ctx, CarDeckSettings.KEY_CERT_LAST_UPDATE_TIME))
                : "";
        String lastResult = ctx != null
                ? trimToEmpty(CarDeckSettings.getString(ctx, CarDeckSettings.KEY_CERT_LAST_UPDATE_RESULT))
                : "";

        log.emit("CERT.count", String.valueOf(count));
        log.emit("CERT.oldest", oldestStr);
        log.emit("CERT.isrg", String.valueOf(hasIsrg));

        return new SystemCertStatus(
                dir != null ? dir.getAbsolutePath() : SYSTEM_CACERTS_PATH,
                count,
                oldestStr,
                oldestMs == Long.MAX_VALUE ? 0L : oldestMs,
                hasIsrg,
                exists,
                writable,
                installedVer,
                lastTime.isEmpty() ? "从未更新" : lastTime,
                lastResult.isEmpty() ? "尚无记录" : lastResult);
    }

    public static boolean isIsrgRootX1(X509Certificate cert) {
        if (cert == null) return false;
        String subject = cert.getSubjectX500Principal() != null
                ? cert.getSubjectX500Principal().getName() : "";
        return subject.contains("ISRG Root X1");
    }

    // ------------------------------------------------------------------ Android 4.4 Hash Naming

    /**
     * Computes Android 4.4 / OpenSSL {@code -subject_hash_old} (8 lowercase hex chars) from the
     * certificate's DER-encoded Subject DN.
     *
     * <p>OpenSSL's {@code X509_NAME_hash_old()} takes the MD5 digest of the exact DER-encoded
     * {@code Subject} ({@code X500Principal.getEncoded()}), then packs the first 4 bytes in
     * little-endian unsigned 32-bit order:
     * {@code (md5[0] & 0xff) | ((md5[1] & 0xff) << 8) | ((md5[2] & 0xff) << 16) | ((md5[3] & 0xff) << 24)}.
     */
    public static String computeSubjectHashOld(X509Certificate cert) throws Exception {
        if (cert == null || cert.getSubjectX500Principal() == null) {
            throw new IllegalArgumentException("certificate or subject is null");
        }
        return computeSubjectHashOld(cert.getSubjectX500Principal().getEncoded());
    }

    public static String computeSubjectHashOld(byte[] subjectDer) throws Exception {
        if (subjectDer == null || subjectDer.length == 0) {
            throw new IllegalArgumentException("subject DER is empty");
        }
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        byte[] digest = md5.digest(subjectDer);
        long hash = (digest[0] & 0xFFL)
                | ((digest[1] & 0xFFL) << 8)
                | ((digest[2] & 0xFFL) << 16)
                | ((digest[3] & 0xFFL) << 24);
        return String.format(Locale.US, "%08x", hash);
    }

    /**
     * Plans Android 4.4 {@code /system/etc/security/cacerts/} filenames ({@code <hash>.0},
     * incrementing {@code .1}, {@code .2}, ... on hash collision) for a list of certificates.
     *
     * <p>Each output value is the canonical PEM block for that certificate.
     */
    public static LinkedHashMap<String, byte[]> planSystemCertFiles(List<X509Certificate> certs)
            throws Exception {
        LinkedHashMap<String, byte[]> planned = new LinkedHashMap<String, byte[]>();
        Map<String, Integer> collisionCount = new HashMap<String, Integer>();
        for (X509Certificate cert : certs) {
            if (cert == null) continue;
            String hash = computeSubjectHashOld(cert);
            Integer idxObj = collisionCount.get(hash);
            int idx = idxObj == null ? 0 : idxObj.intValue();
            collisionCount.put(hash, Integer.valueOf(idx + 1));
            String fileName = hash + "." + idx;
            planned.put(fileName, encodeAsPem(cert));
        }
        return planned;
    }

    public static byte[] encodeAsPem(X509Certificate cert) throws Exception {
        String b64 = Base64.encodeToString(cert.getEncoded(), Base64.NO_WRAP);
        StringBuilder sb = new StringBuilder(b64.length() + 96);
        sb.append(PEM_BEGIN).append('\n');
        for (int i = 0; i < b64.length(); i += 64) {
            int end = Math.min(i + 64, b64.length());
            sb.append(b64, i, end).append('\n');
        }
        sb.append(PEM_END).append('\n');
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    // ------------------------------------------------------------------ Bundle Parsing & TrustManager

    private static final byte[] PEM_BEGIN_BYTES =
            PEM_BEGIN.getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PEM_END_BYTES =
            PEM_END.getBytes(StandardCharsets.US_ASCII);

    /** Finds {@code needle} inside {@code haystack} starting at {@code from}, or -1. */
    public static int indexOfAsciiBytes(byte[] haystack, byte[] needle, int from) {
        int hLen = haystack.length;
        int nLen = needle.length;
        if (nLen == 0 || from < 0 || from > hLen - nLen) {
            return -1;
        }
        byte first = needle[0];
        int limit = hLen - nLen;
        for (int i = from; i <= limit; i++) {
            if (haystack[i] != first) {
                continue;
            }
            int j = 1;
            while (j < nLen && haystack[i + j] == needle[j]) {
                j++;
            }
            if (j == nLen) {
                return i;
            }
        }
        return -1;
    }

    /** Parses all valid X.509 PEM blocks from raw bundle bytes (zero full-bundle String copy). */
    public static List<X509Certificate> parsePemBundle(byte[] pemBytes) {
        List<X509Certificate> out = new ArrayList<X509Certificate>();
        if (pemBytes == null || pemBytes.length == 0) {
            return out;
        }
        long startMs = android.os.SystemClock.uptimeMillis();
        CertificateFactory cf = createX509Factory();
        if (cf == null) {
            return out;
        }
        int from = 0;
        while (true) {
            int begin = indexOfAsciiBytes(pemBytes, PEM_BEGIN_BYTES, from);
            if (begin < 0) break;
            int end = indexOfAsciiBytes(pemBytes, PEM_END_BYTES, begin + PEM_BEGIN_BYTES.length);
            if (end < 0) break;
            int blockEnd = end + PEM_END_BYTES.length;
            while (blockEnd < pemBytes.length
                    && (pemBytes[blockEnd] == '\r' || pemBytes[blockEnd] == '\n')) {
                blockEnd++;
            }
            from = blockEnd;
            try {
                X509Certificate cert = (X509Certificate) cf.generateCertificate(
                        new ByteArrayInputStream(pemBytes, begin, blockEnd - begin));
                if (cert != null) {
                    out.add(cert);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Skipped unparseable PEM block at offset " + begin + ": " + t.getMessage());
            }
        }
        long elapsedMs = Math.max(0L, android.os.SystemClock.uptimeMillis() - startMs);
        Log.i(TAG, "PERF.cert.parse=" + elapsedMs + "ms count=" + out.size()
                + " bytes=" + pemBytes.length);
        return out;
    }

    /**
     * Loads the APK-bundled CA collection ({@code assets/cacerts/ca-bundle.pem}) into an in-memory
     * {@link X509TrustManager} for CarDeck's own HTTP stack ({@link LegacyTls} / {@link Net}).
     */
    public static X509TrustManager buildTrustManagerFromPem(byte[] pemBytes) throws Exception {
        List<X509Certificate> certs = parsePemBundle(pemBytes);
        if (certs.isEmpty()) {
            throw new IllegalArgumentException("No valid X.509 certificates in CA bundle");
        }
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        int idx = 0;
        for (X509Certificate cert : certs) {
            ks.setCertificateEntry("cardeck-ca-" + (idx++), cert);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager) {
                return (X509TrustManager) tm;
            }
        }
        throw new IllegalStateException("No X509TrustManager produced from CA bundle");
    }

    /** Reads the bundled CA PEM bytes from APK assets ({@code assets/cacerts/ca-bundle.pem}). */
    public static byte[] loadBundledPemFromAssets(Context ctx) throws IOException {
        if (ctx == null) {
            throw new IOException("Context is null");
        }
        InputStream in = ctx.getAssets().open(ASSET_CA_BUNDLE);
        try {
            return readAllBytes(in, MAX_REMOTE_BUNDLE_BYTES);
        } finally {
            safeClose(in);
        }
    }

    /** Reads the bundled signed CA package from APK assets. */
    public static SignedBundlePackage loadBundledPackageFromAssets(Context ctx) throws IOException {
        if (ctx == null) {
            throw new IOException("Context is null");
        }
        byte[] manifestBytes;
        InputStream min = ctx.getAssets().open(ASSET_CA_MANIFEST);
        try {
            manifestBytes = readAllBytes(min, MAX_REMOTE_MANIFEST_BYTES);
        } finally {
            safeClose(min);
        }
        BundleManifest manifest = parseManifestJson(new String(manifestBytes, StandardCharsets.UTF_8));
        if (manifest == null) {
            throw new IOException("Invalid bundled CA manifest JSON");
        }
        byte[] pemBytes = loadBundledPemFromAssets(ctx);
        return new SignedBundlePackage(manifest, pemBytes, "bundled-assets");
    }

    // ------------------------------------------------------------------ Manifest & Signature Verification

    public static BundleManifest parseManifestJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(json);
            long version = obj.optLong("version", -1L);
            String source = obj.optString("source", "").trim();
            String sourceDate = obj.optString("sourceDate", "").trim();
            String fetchedDate = obj.optString("fetchedDate", "").trim();
            int certCount = obj.optInt("certCount", 0);
            String sha256 = obj.optString("sha256", "").trim().toLowerCase(Locale.US);
            String bundleFile = obj.optString("bundleFile", "ca-bundle.pem").trim();
            String bundleUrl = obj.optString("bundleUrl", "").trim();
            String algorithm = obj.optString("algorithm", "SHA256withECDSA").trim();
            String keyId = obj.optString("keyId", "").trim();
            String sig = obj.optString("signature", "").trim();
            if (version <= 0L || sha256.length() != 64 || certCount <= 0 || sig.isEmpty()
                    || sourceDate.isEmpty()) {
                return null;
            }
            return new BundleManifest(version, source, sourceDate, fetchedDate, certCount,
                    sha256, bundleFile, bundleUrl, algorithm, keyId, sig);
        } catch (Throwable t) {
            Log.w(TAG, "parseManifestJson failed: " + t.getMessage());
            return null;
        }
    }

    public static PublicKey decodeEcPublicKey(String base64Der) throws Exception {
        byte[] der = Base64.decode(base64Der, Base64.DEFAULT);
        KeyFactory kf = KeyFactory.getInstance("EC");
        return kf.generatePublic(new X509EncodedKeySpec(der));
    }

    /**
     * Verifies a signed CA package against the built-in ECDSA public key, SHA-256 digest, cert
     * count, and strict monotonic version guard ({@code manifest.version > currentInstalledVersion}).
     */
    public static VerificationOutcome verifyPackage(
            SignedBundlePackage pkg,
            long currentInstalledVersion,
            PublicKey verifyKey) {
        if (pkg == null || pkg.manifest == null || pkg.pemBytes == null || pkg.pemBytes.length == 0) {
            return VerificationOutcome.fail(Status.VERIFY_FAILED, "证书包为空或清单格式无效");
        }
        BundleManifest m = pkg.manifest;
        // 1. Monotonic version anti-downgrade guard
        if (m.version < currentInstalledVersion) {
            return VerificationOutcome.fail(Status.DOWNGRADE_REJECTED,
                    "拒绝降级：包版本 " + m.version + " 低于已安装版本 " + currentInstalledVersion);
        }
        if (m.version == currentInstalledVersion && currentInstalledVersion > 0L) {
            return VerificationOutcome.alreadyUpToDate(m.version);
        }
        // 2. SHA-256 integrity check of PEM payload
        String actualSha256 = sha256Hex(pkg.pemBytes);
        if (!actualSha256.equalsIgnoreCase(m.sha256)) {
            return VerificationOutcome.fail(Status.VERIFY_FAILED,
                    "证书包 SHA-256 校验失败（内容可能已被篡改或损坏）");
        }
        // 3. ECDSA signature check using built-in public key
        try {
            PublicKey key = verifyKey != null ? verifyKey : decodeEcPublicKey(BUILTIN_PUBLIC_KEY_B64);
            byte[] sigBytes = Base64.decode(m.signatureBase64, Base64.DEFAULT);
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initVerify(key);
            sig.update(m.canonicalSigningPayload());
            if (!sig.verify(sigBytes)) {
                return VerificationOutcome.fail(Status.VERIFY_FAILED, "内置公钥签名校验未通过，已拒绝安装");
            }
        } catch (Throwable t) {
            return VerificationOutcome.fail(Status.VERIFY_FAILED,
                    "签名校验异常：" + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        // 4. Parse PEM blocks & validate count + ISRG Root X1 presence
        List<X509Certificate> certs = parsePemBundle(pkg.pemBytes);
        if (certs.size() != m.certCount) {
            return VerificationOutcome.fail(Status.VERIFY_FAILED,
                    "证书数量与清单不符：解析 " + certs.size() + " 条，清单声明 " + m.certCount + " 条");
        }
        if (certs.size() < MIN_VALID_CERT_COUNT) {
            return VerificationOutcome.fail(Status.VERIFY_FAILED,
                    "证书数量过少（" + certs.size() + " 条），拒绝替换系统根证书");
        }
        boolean hasIsrg = false;
        for (X509Certificate cert : certs) {
            if (isIsrgRootX1(cert)) {
                hasIsrg = true;
                break;
            }
        }
        if (!hasIsrg) {
            return VerificationOutcome.fail(Status.VERIFY_FAILED,
                    "证书包缺少 ISRG Root X1 现代根证书，拒绝安装");
        }
        return VerificationOutcome.ok(certs);
    }

    public static final class VerificationOutcome {
        public final Status status;
        public final String message;
        public final List<X509Certificate> certs;

        private VerificationOutcome(Status status, String message, List<X509Certificate> certs) {
            this.status = status;
            this.message = message;
            this.certs = certs;
        }

        static VerificationOutcome ok(List<X509Certificate> certs) {
            return new VerificationOutcome(Status.OK, "校验通过", certs);
        }

        static VerificationOutcome alreadyUpToDate(long version) {
            return new VerificationOutcome(Status.ALREADY_UP_TO_DATE,
                    "已是最新根证书版本 (" + version + ")", Collections.<X509Certificate>emptyList());
        }

        static VerificationOutcome fail(Status status, String message) {
            return new VerificationOutcome(status, message, Collections.<X509Certificate>emptyList());
        }
    }

    // ------------------------------------------------------------------ Transactional Update Pipeline

    /**
     * Runs the full production root CA update pipeline:
     * <ol>
     *   <li>Fetch signed CA package (from configured HTTPS {@code cardeck_cert_update_url} if set;
     *       otherwise uses the APK-bundled signed Mozilla CA package, rejecting plain HTTP).</li>
     *   <li>Verify built-in ECDSA public key signature + SHA-256 + monotonic version guard.</li>
     *   <li>Probe / remount {@code /system} writable; fail explicitly with
     *       {@link Status#PERMISSION_DENIED} if read-only.</li>
     *   <li>Back up {@code /system/etc/security/cacerts/} to app private backup directory.</li>
     *   <li>Write all certificates with Android 4.4 {@code <subject_hash_old>.<idx>} naming and
     *       {@code 0644 / root:root} permissions.</li>
     *   <li>Self-check written directory (file count, parseability, ISRG Root X1).</li>
     *   <li>Rollback from backup automatically on any write or self-check failure.</li>
     * </ol>
     */
    private static volatile SystemCertStatus sLastStatus;

    /** Returns the most recent {@link SystemCertStatus} computed by {@link #performUpdate}, if any. */
    public static SystemCertStatus getLastInspectedStatus() {
        return sLastStatus;
    }

    public static UpdateResult performUpdate(Context ctx) {
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        final String remoteManifestUrl = trimToEmpty(
                CarDeckSettings.getString(appCtx, CarDeckSettings.KEY_CERT_UPDATE_URL));
        File backupDir = new File(appCtx.getFilesDir(), "cacerts_backup");
        BundleFetcher fetcher = buildDefaultFetcher(appCtx, remoteManifestUrl);
        SystemStoreOps ops = new AndroidSystemStoreOps();
        TelemetrySink sink = defaultSink(appCtx);
        long installedVersion = readInstalledVersion(appCtx);

        UpdateResult res = executeUpdate(
                new File(SYSTEM_CACERTS_PATH),
                backupDir,
                installedVersion,
                null,
                fetcher,
                ops,
                sink);

        // Persist last update timestamp, result summary, and monotonic version on success
        persistUpdateOutcome(appCtx, res);
        if (res.status == Status.OK) {
            LegacyTls.reset();
        }
        // Refresh inspection telemetry once and cache for UI callers
        sLastStatus = inspectSystemStore(appCtx);
        return res;
    }

    /**
     * Core deterministic update engine (unit-testable with temp directories, custom keys, fault
     * injection, and telemetry capture).
     */
    public static UpdateResult executeUpdate(
            File targetDir,
            File backupDir,
            long currentInstalledVersion,
            PublicKey verifyKey,
            BundleFetcher fetcher,
            SystemStoreOps ops,
            TelemetrySink sink) {
        TelemetrySink log = sink != null ? sink : new LogcatOnlySink();
        log.emit("CERT.update.start", "target=" + targetDir.getAbsolutePath()
                + " installedVersion=" + currentInstalledVersion);

        // Step 1: Fetch signed bundle package
        SignedBundlePackage pkg;
        try {
            pkg = fetcher.fetch();
        } catch (FetchException fe) {
            Status st = fe.status != null ? fe.status : Status.NO_NETWORK;
            String msg = fe.getMessage() != null ? fe.getMessage() : "拉取证书包失败";
            log.emit("CERT.update.verify", "ok=false status=" + st + " reason=" + msg);
            log.emit("CERT.update.result", "ok=false status=" + st + " detail=" + msg);
            return new UpdateResult(st, msg, msg, currentInstalledVersion, 0, false);
        } catch (Throwable t) {
            String msg = "拉取证书包异常：" + t.getMessage();
            log.emit("CERT.update.verify", "ok=false status=NO_NETWORK reason=" + msg);
            log.emit("CERT.update.result", "ok=false status=NO_NETWORK detail=" + msg);
            return new UpdateResult(Status.NO_NETWORK, "无法获取证书包（请检查网络）", msg,
                    currentInstalledVersion, 0, false);
        }

        // Step 2: Verify built-in public key signature + SHA-256 + anti-downgrade version
        VerificationOutcome verify = verifyPackage(pkg, currentInstalledVersion, verifyKey);
        if (verify.status == Status.ALREADY_UP_TO_DATE) {
            log.emit("CERT.update.verify", "ok=true status=ALREADY_UP_TO_DATE version=" + pkg.manifest.version);
            log.emit("CERT.update.result", "ok=true status=ALREADY_UP_TO_DATE version=" + pkg.manifest.version);
            return new UpdateResult(Status.ALREADY_UP_TO_DATE, verify.message,
                    "origin=" + pkg.originLabel, pkg.manifest.version, 0, false);
        }
        if (verify.status != Status.OK) {
            log.emit("CERT.update.verify", "ok=false status=" + verify.status + " reason=" + verify.message);
            log.emit("CERT.update.result", "ok=false status=" + verify.status + " detail=" + verify.message);
            return new UpdateResult(verify.status, verify.message,
                    "origin=" + pkg.originLabel + " reason=" + verify.message,
                    currentInstalledVersion, 0, false);
        }
        log.emit("CERT.update.verify", "ok=true version=" + pkg.manifest.version
                + " certs=" + verify.certs.size() + " origin=" + pkg.originLabel);

        // Plan Android 4.4 <subject_hash_old>.<idx> filenames
        LinkedHashMap<String, byte[]> plannedFiles;
        try {
            plannedFiles = planSystemCertFiles(verify.certs);
        } catch (Throwable t) {
            String msg = "生成证书哈希文件名失败：" + t.getMessage();
            log.emit("CERT.update.write", "ok=false reason=" + msg);
            log.emit("CERT.update.result", "ok=false status=VERIFY_FAILED detail=" + msg);
            return new UpdateResult(Status.VERIFY_FAILED, msg, msg, currentInstalledVersion, 0, false);
        }

        // Step 3: Probe & remount /system rw (fail explicitly on read-only / permission denied)
        String permErr = ops.prepareWritable(targetDir);
        if (permErr != null) {
            ops.restoreReadOnly();
            String uiMsg = "系统分区 /system 不可写（权限不足），已降级保留应用内置根证书兜底";
            log.emit("CERT.update.write", "ok=false status=PERMISSION_DENIED reason=" + permErr);
            log.emit("CERT.update.result", "ok=false status=PERMISSION_DENIED detail=" + permErr);
            return new UpdateResult(Status.PERMISSION_DENIED, uiMsg, permErr,
                    currentInstalledVersion, 0, false);
        }

        // Step 4: Backup original cacerts directory
        try {
            backupDirectory(targetDir, backupDir);
        } catch (Throwable t) {
            ops.restoreReadOnly();
            String detail = "备份原系统证书目录失败：" + t.getMessage();
            log.emit("CERT.update.write", "ok=false reason=" + detail);
            log.emit("CERT.update.result", "ok=false status=PERMISSION_DENIED detail=" + detail);
            return new UpdateResult(Status.PERMISSION_DENIED,
                    "无法备份原系统证书目录，已取消写入", detail, currentInstalledVersion, 0, false);
        }

        // Step 5 & 6: Write new certs + chmod 644 / chown root:root + self-check; rollback on error
        int written = 0;
        try {
            if (!targetDir.isDirectory() && !targetDir.mkdirs()) {
                throw new IOException("Unable to create target directory: " + targetDir);
            }
            // Clear previous cert files inside targetDir (backup holds the full original snapshot)
            File[] existing = targetDir.listFiles();
            if (existing != null) {
                for (File old : existing) {
                    if (old != null && old.isFile() && !old.delete()) {
                        throw new IOException("Failed to remove old cert: " + old.getName());
                    }
                }
            }
            for (Map.Entry<String, byte[]> entry : plannedFiles.entrySet()) {
                File dest = new File(targetDir, entry.getKey());
                ops.writeCertFile(dest, entry.getValue());
                String chmodErr = ops.applyPermissions(dest);
                if (chmodErr != null) {
                    throw new IOException("Permission setup failed for " + entry.getKey() + ": " + chmodErr);
                }
                written++;
            }

            // Step 6: Self-check written directory
            String selfCheckError = selfCheckDirectory(targetDir, plannedFiles.size());
            if (selfCheckError != null) {
                throw new IOException("Self-check failed: " + selfCheckError);
            }

            log.emit("CERT.update.write", "ok=true written=" + written
                    + " version=" + pkg.manifest.version);
            log.emit("CERT.update.result", "ok=true status=OK written=" + written
                    + " version=" + pkg.manifest.version);
            return new UpdateResult(Status.OK,
                    "系统根证书已更新（写入 " + written + " 条，版本 " + pkg.manifest.version + "）",
                    "origin=" + pkg.originLabel + " written=" + written,
                    pkg.manifest.version, written, false);
        } catch (Throwable writeErr) {
            String reason = writeErr.getMessage() != null ? writeErr.getMessage() : writeErr.toString();
            log.emit("CERT.update.write", "ok=false written=" + written + " reason=" + reason);
            // Step 7: Rollback from backup
            boolean restored = false;
            String rollbackDetail = "";
            try {
                restoreDirectory(backupDir, targetDir, ops);
                restored = true;
                rollbackDetail = "restored from backup after: " + reason;
                log.emit("CERT.rollback", "ok=true " + rollbackDetail);
            } catch (Throwable rbErr) {
                rollbackDetail = "rollback error: " + rbErr.getMessage() + " (cause: " + reason + ")";
                log.emit("CERT.rollback", "ok=false " + rollbackDetail);
            }
            Status st = restored ? Status.WRITE_FAILED_ROLLED_BACK : Status.ROLLBACK_FAILED;
            String uiMsg = restored
                    ? "写入或自检失败，已自动回滚至原系统证书（" + reason + "）"
                    : "写入失败且回滚异常：" + rollbackDetail;
            log.emit("CERT.update.result", "ok=false status=" + st + " detail=" + rollbackDetail);
            return new UpdateResult(st, uiMsg, rollbackDetail, currentInstalledVersion, 0, restored);
        } finally {
            ops.restoreReadOnly();
        }
    }

    // ------------------------------------------------------------------ Default Fetcher

    private static BundleFetcher buildDefaultFetcher(final Context ctx, final String remoteManifestUrl) {
        return new BundleFetcher() {
            @Override
            public SignedBundlePackage fetch() throws FetchException {
                // If user configured a remote HTTPS CA manifest URL, fetch it via Net (TLS 1.2 + bundled CA).
                // Plaintext HTTP downloads are strictly forbidden.
                if (!TextUtils.isEmpty(remoteManifestUrl)) {
                    if (!remoteManifestUrl.toLowerCase(Locale.US).startsWith("https://")) {
                        throw new FetchException(Status.VERIFY_FAILED,
                                "禁止明文 HTTP 拉取根证书包，更新地址必须使用 https://");
                    }
                    if (!isNetworkConnected(ctx)) {
                        throw new FetchException(Status.NO_NETWORK,
                                "当前无网络连接，无法拉取远程根证书包（请连接 Wi-Fi 或清空 cardeck_cert_update_url 使用内置签名证书包）");
                    }
                    Net.init(ctx);
                    Net.Result mRes = Net.get(remoteManifestUrl, null, "UTF-8", MAX_REMOTE_MANIFEST_BYTES);
                    if (!mRes.ok()) {
                        throw new FetchException(Status.NO_NETWORK,
                                "拉取证书清单失败（网络不可达或 HTTP " + mRes.status + "）");
                    }
                    BundleManifest manifest = parseManifestJson(mRes.text);
                    if (manifest == null) {
                        throw new FetchException(Status.VERIFY_FAILED, "远程证书清单 JSON 格式无效");
                    }
                    String bundleUrl = !TextUtils.isEmpty(manifest.bundleUrl)
                            ? manifest.bundleUrl
                            : resolveSiblingUrl(remoteManifestUrl, manifest.bundleFile);
                    if (!bundleUrl.toLowerCase(Locale.US).startsWith("https://")) {
                        throw new FetchException(Status.VERIFY_FAILED,
                                "禁止明文 HTTP 下载证书文件：" + bundleUrl);
                    }
                    Net.Result bRes = Net.get(bundleUrl, null, null, MAX_REMOTE_BUNDLE_BYTES);
                    if (!bRes.ok() || bRes.body.length == 0) {
                        throw new FetchException(Status.NO_NETWORK,
                                "下载签名证书包失败（网络中断或 HTTP " + bRes.status + "）");
                    }
                    return new SignedBundlePackage(manifest, bRes.body, "remote-https");
                }

                // Default offline-safe path: load the signed CA package bundled in APK assets.
                try {
                    return loadBundledPackageFromAssets(ctx);
                } catch (IOException e) {
                    throw new FetchException(Status.VERIFY_FAILED,
                            "读取 APK 内置签名根证书包失败：" + e.getMessage(), e);
                }
            }
        };
    }

    static String resolveSiblingUrl(String manifestUrl, String fileName) {
        int slash = manifestUrl.lastIndexOf('/');
        if (slash <= "https://".length()) {
            return manifestUrl + "/" + fileName;
        }
        return manifestUrl.substring(0, slash + 1) + fileName;
    }

    @SuppressWarnings("deprecation")
    public static boolean isNetworkConnected(Context ctx) {
        if (ctx == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            NetworkInfo info = cm.getActiveNetworkInfo();
            return info != null && info.isConnected();
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ------------------------------------------------------------------ Real Android /system Ops

    static final class AndroidSystemStoreOps implements SystemStoreOps {
        private boolean mRemountedRw;

        @Override
        public String prepareWritable(File targetDir) {
            if (targetDir == null) {
                return "目标目录为空";
            }
            if (canDirectWrite(targetDir)) {
                return null;
            }
            // Attempt to remount /system rw (succeeds only when process has CAP_SYS_ADMIN / root)
            ShellResult remount = runShell(new String[]{"mount", "-o", "rw,remount", "/system"});
            if (remount.exitCode != 0) {
                // Retry Android toolbox/toybox syntax
                remount = runShell(new String[]{"/system/bin/sh", "-c", "mount -o remount,rw /system"});
            }
            if (remount.exitCode == 0) {
                mRemountedRw = true;
                if (canDirectWrite(targetDir)) return null;
            }
            return "无法将 /system 重新挂载为可写（uid=" + android.os.Process.myUid()
                    + ", remountExit=" + remount.exitCode
                    + (remount.output.isEmpty() ? "" : ", err=" + remount.output) + "）";
        }

        @Override
        public void restoreReadOnly() {
            if (!mRemountedRw) return;
            ShellResult result = runShell(new String[]{"mount", "-o", "ro,remount", "/system"});
            mRemountedRw = result.exitCode != 0;
            if (mRemountedRw) android.util.Log.w("RootCertManager", "Cannot restore read-only mount");
        }

        @Override
        public String applyPermissions(File certFile) {
            if (certFile == null || !certFile.isFile()) {
                return "文件不存在";
            }
            // Set Java POSIX-equivalent readable/writable bits (644)
            certFile.setReadable(true, false);
            certFile.setWritable(true, true);
            certFile.setExecutable(false, false);
            String path = certFile.getAbsolutePath();
            ShellResult chmod = runShell(new String[]{"chmod", "644", path});
            if (chmod.exitCode != 0) {
                return "chmod 644 失败: " + chmod.output;
            }
            // chown root:root (or 0:0 on KitKat toolbox)
            ShellResult chown = runShell(new String[]{"chown", "0:0", path});
            if (chown.exitCode != 0) {
                ShellResult chownNamed = runShell(new String[]{"chown", "root:root", path});
                if (chownNamed.exitCode != 0) {
                    return "chown root:root 失败: " + chownNamed.output;
                }
            }
            return null;
        }

        @Override
        public void writeCertFile(File dest, byte[] data) throws IOException {
            writeBytesAtomic(dest, data);
        }
    }

    private static final class ShellResult {
        final int exitCode;
        final String output;

        ShellResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    private static ShellResult runShell(String[] cmd) {
        java.lang.Process proc = null;
        BufferedReader br = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            proc = pb.start();
            br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                if (sb.length() < 256) {
                    if (sb.length() > 0) sb.append("; ");
                    String trimmed = line.trim();
                    int remain = 256 - sb.length();
                    if (remain > 0) {
                        sb.append(trimmed.length() > remain
                                ? trimmed.substring(0, remain) : trimmed);
                    }
                }
            }
            int code = proc.waitFor();
            return new ShellResult(code, sb.toString());
        } catch (Throwable t) {
            return new ShellResult(-1, t.getMessage() != null ? t.getMessage() : t.toString());
        } finally {
            safeClose(br);
            if (proc != null) {
                safeClose(proc.getOutputStream());
                try {
                    proc.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ Backup / Self-check / Rollback

    private static void backupDirectory(File sourceDir, File backupDir) throws IOException {
        if (backupDir.exists()) {
            deleteRecursive(backupDir);
        }
        if (!backupDir.mkdirs()) {
            throw new IOException("Cannot create backup directory: " + backupDir);
        }
        if (!sourceDir.isDirectory()) {
            return;
        }
        File[] files = sourceDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            byte[] data = readFileBytes(f);
            writeBytesAtomic(new File(backupDir, f.getName()), data);
        }
    }

    private static void restoreDirectory(File backupDir, File targetDir, SystemStoreOps ops)
            throws IOException {
        if (!targetDir.isDirectory() && !targetDir.mkdirs()) {
            throw new IOException("Cannot recreate target dir during rollback: " + targetDir);
        }
        File[] current = targetDir.listFiles();
        if (current != null) {
            for (File f : current) {
                if (f != null && f.isFile()) {
                    f.delete();
                }
            }
        }
        File[] saved = backupDir.listFiles();
        if (saved != null) {
            for (File f : saved) {
                if (f == null || !f.isFile()) continue;
                File dest = new File(targetDir, f.getName());
                writeBytesAtomic(dest, readFileBytes(f));
                ops.applyPermissions(dest);
            }
        }
    }

    private static String selfCheckDirectory(File dir, int expectedCount) {
        if (dir == null || !dir.isDirectory()) {
            return "目标目录不存在";
        }
        File[] files = dir.listFiles();
        if (files == null || files.length < expectedCount) {
            int actual = files == null ? 0 : files.length;
            return "文件数量不足（实际 " + actual + "，期望 " + expectedCount + "）";
        }
        CertificateFactory cf = createX509Factory();
        int parsed = 0;
        boolean hasIsrg = false;
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            X509Certificate cert = readSingleCertFile(f, cf);
            if (cert == null) {
                return "证书文件损坏无法解析：" + f.getName();
            }
            parsed++;
            if (isIsrgRootX1(cert)) {
                hasIsrg = true;
            }
        }
        if (parsed != expectedCount) {
            return "有效证书数不匹配（解析 " + parsed + "，期望 " + expectedCount + "）";
        }
        if (!hasIsrg) {
            return "自检未发现 ISRG Root X1";
        }
        return null;
    }

    // ------------------------------------------------------------------ Helpers

    static boolean canDirectWrite(File dir) {
        if (dir == null || !dir.isDirectory()) return false;
        File probe = new File(dir, ".cardeck_write_probe_" + System.nanoTime());
        try {
            if (!probe.createNewFile()) {
                return false;
            }
            probe.delete();
            return true;
        } catch (Throwable ignored) {
            try {
                probe.delete();
            } catch (Throwable ignored2) {
            }
            return false;
        }
    }

    private static void writeBytesAtomic(File dest, byte[] data) throws IOException {
        com.android.systemui.core.storage.CarDeckIo.writeBytes(dest, data, true);
    }

    private static byte[] readFileBytes(File f) throws IOException {
        return com.android.systemui.core.storage.CarDeckIo.readFileBytes(f, MAX_REMOTE_BUNDLE_BYTES);
    }

    private static byte[] readAllBytes(InputStream in, int maxBytes) throws IOException {
        return com.android.systemui.core.storage.CarDeckIo.readAllBytes(in, maxBytes);
    }

    private static void deleteRecursive(File f) {
        com.android.systemui.core.storage.CarDeckIo.deleteRecursive(f);
    }

    private static CertificateFactory createX509Factory() {
        try {
            return CertificateFactory.getInstance("X.509");
        } catch (Throwable t) {
            Log.e(TAG, "CertificateFactory X.509 unavailable", t);
            return null;
        }
    }

    private static X509Certificate readSingleCertFile(File file, CertificateFactory cf) {
        if (file == null || !file.isFile() || cf == null) return null;
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(file);
            return (X509Certificate) cf.generateCertificate(fis);
        } catch (Throwable ignored) {
            return null;
        } finally {
            safeClose(fis);
        }
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return com.android.systemui.core.util.CarDeckUtils.toHexLower(md.digest(data));
        } catch (Throwable t) {
            throw new IllegalStateException("SHA-256 unavailable", t);
        }
    }

    private static long readInstalledVersion(Context ctx) {
        if (ctx == null) return 0L;
        String raw = CarDeckSettings.getString(ctx, CarDeckSettings.KEY_CERT_INSTALLED_VERSION);
        if (raw == null || raw.trim().isEmpty()) return 0L;
        try {
            return Long.parseLong(raw.trim());
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static void persistUpdateOutcome(Context ctx, UpdateResult res) {
        if (ctx == null || res == null) return;
        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        CarDeckSettings.putString(ctx, CarDeckSettings.KEY_CERT_LAST_UPDATE_TIME, now);
        CarDeckSettings.putString(ctx, CarDeckSettings.KEY_CERT_LAST_UPDATE_RESULT,
                res.status.name() + ": " + res.message);
        if (res.status == Status.OK && res.version > 0L) {
            CarDeckSettings.putString(ctx, CarDeckSettings.KEY_CERT_INSTALLED_VERSION,
                    String.valueOf(res.version));
        }
    }

    private static String formatDateUtc(long epochMs) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date(epochMs));
    }

    private static String trimToEmpty(String s) {
        return com.android.systemui.core.util.CarDeckUtils.trimToEmpty(s);
    }

    private static void safeClose(java.io.Closeable c) {
        com.android.systemui.core.storage.CarDeckIo.closeQuietly(c);
    }

    private static TelemetrySink defaultSink(final Context ctx) {
        return new TelemetrySink() {
            @Override
            public void emit(String event, String payload) {
                Log.i(TAG, event + " " + payload);
                if (ctx != null) {
                    Diag.data(ctx, event, payload);
                }
            }
        };
    }

    private static final class LogcatOnlySink implements TelemetrySink {
        @Override
        public void emit(String event, String payload) {
            Log.i(TAG, event + " " + payload);
        }
    }
}
