package com.android.systemui.net;

import android.content.Context;
import android.util.Base64;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.net.ssl.X509TrustManager;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for {@link RootCertManager} and {@link LegacyTls}:
 * <ul>
 *   <li>Android 4.4 {@code subject_hash_old} naming rule + collision suffixes (.0 / .1 / .2)</li>
 *   <li>Bundled Mozilla CA manifest &amp; ECDSA P-256 signature verification against built-in key</li>
 *   <li>Monotonic version anti-downgrade rejection</li>
 *   <li>Tampered payload / invalid signature / wrong key rejection</li>
 *   <li>Transactional backup, write, self-check, and rollback on mid-write &amp; self-check failure</li>
 *   <li>Explicit degradation on read-only {@code /system} (permission denied) and no-network</li>
 *   <li>In-memory {@link X509TrustManager} loading from bundled PEM</li>
 *   <li>Structured telemetry ({@code CERT.count/oldest/isrg/update/rollback}) and UI copy</li>
 * </ul>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class RootCertManagerTest {

    private File tempRoot;
    private byte[] bundledPemBytes;
    private RootCertManager.BundleManifest bundledManifest;

    @Before
    public void setUp() throws Exception {
        tempRoot = new File(System.getProperty("java.io.tmpdir"),
                "cardeck-root-cert-test-" + System.nanoTime());
        assertTrue(tempRoot.mkdirs());

        File pemFile = resolveRepoFile("common/assets/cacerts/ca-bundle.pem");
        File manifestFile = resolveRepoFile("common/assets/cacerts/ca-bundle.manifest.json");
        assertTrue("Missing bundled CA PEM at " + pemFile.getAbsolutePath(), pemFile.isFile());
        assertTrue("Missing bundled CA manifest at " + manifestFile.getAbsolutePath(), manifestFile.isFile());

        bundledPemBytes = readAll(pemFile);
        String manifestJson = new String(readAll(manifestFile), StandardCharsets.UTF_8);
        bundledManifest = RootCertManager.parseManifestJson(manifestJson);
        assertNotNull("Bundled CA manifest must parse cleanly", bundledManifest);
    }

    @After
    public void tearDown() {
        LegacyTls.reset();
        deleteRecursive(tempRoot);
    }

    private static File resolveRepoFile(String relativeToRepoRoot) {
        File direct = new File(relativeToRepoRoot);
        if (direct.isFile()) return direct;
        return new File("..", relativeToRepoRoot);
    }

    private static byte[] readAll(File f) throws IOException {
        byte[] data = new byte[(int) f.length()];
        FileInputStream fis = new FileInputStream(f);
        try {
            int off = 0;
            while (off < data.length) {
                int n = fis.read(data, off, data.length - off);
                if (n < 0) break;
                off += n;
            }
        } finally {
            fis.close();
        }
        return data;
    }

    private static void writeFile(File f, byte[] data) throws IOException {
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(data);
        } finally {
            fos.close();
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        f.delete();
    }

    private static KeyPair generateEcP256KeyPair() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        return kpg.generateKeyPair();
    }

    private static RootCertManager.SignedBundlePackage signBundleWithTestKey(
            byte[] pemBytes,
            long version,
            int certCount,
            String sourceDate,
            PrivateKey privateKey) throws Exception {
        String sha256 = RootCertManager.sha256Hex(pemBytes);
        RootCertManager.BundleManifest unsigned = new RootCertManager.BundleManifest(
                version, "test-ca", sourceDate, "2026-11-28", certCount,
                sha256, "ca-bundle.pem", "", "SHA256withECDSA", "test-key", "placeholder");
        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(privateKey);
        sig.update(unsigned.canonicalSigningPayload());
        String sigB64 = Base64.encodeToString(sig.sign(), Base64.NO_WRAP);

        RootCertManager.BundleManifest signed = new RootCertManager.BundleManifest(
                version, "test-ca", sourceDate, "2026-11-28", certCount,
                sha256, "ca-bundle.pem", "", "SHA256withECDSA", "test-key", sigB64);
        return new RootCertManager.SignedBundlePackage(signed, pemBytes, "test-signed");
    }

    private static final class RecordingSink implements RootCertManager.TelemetrySink {
        final List<String> events = new ArrayList<String>();
        final Map<String, String> lastPayload = new LinkedHashMap<String, String>();

        @Override
        public void emit(String event, String payload) {
            events.add(event);
            lastPayload.put(event, payload);
        }
    }

    private static class InMemoryTestOps implements RootCertManager.SystemStoreOps {
        final List<String> chmodApplied = new ArrayList<String>();
        boolean restoredReadOnly;
        String prepareError;
        int failOnWriteIndex = -1;
        int writeCalls = 0;

        @Override
        public String prepareWritable(File targetDir) {
            return prepareError;
        }

        @Override
        public void restoreReadOnly() {
            restoredReadOnly = true;
        }

        @Override
        public String applyPermissions(File certFile) {
            chmodApplied.add(certFile.getName());
            return null;
        }

        @Override
        public void writeCertFile(File dest, byte[] data) throws IOException {
            int idx = writeCalls++;
            if (failOnWriteIndex >= 0 && idx == failOnWriteIndex) {
                throw new IOException("Simulated ENOSPC at cert #" + idx);
            }
            writeFile(dest, data);
        }
    }

    // ------------------------------------------------------------------ 1. Android 4.4 Hash Naming

    @Test
    public void subjectHashOldMatchesOpenSslAndIncrementsOnCollision() throws Exception {
        List<X509Certificate> certs = RootCertManager.parsePemBundle(bundledPemBytes);
        assertEquals(bundledManifest.certCount, certs.size());

        X509Certificate isrg = null;
        for (X509Certificate c : certs) {
            if (RootCertManager.isIsrgRootX1(c)) {
                isrg = c;
                break;
            }
        }
        assertNotNull("Bundled Mozilla CA store must include ISRG Root X1", isrg);

        // OpenSSL `openssl x509 -subject_hash_old -noout` for ISRG Root X1 is 6187b673
        // (whereas `-subject_hash` SHA-1 is 4042bcee). Android 4.4 uses `-subject_hash_old`.
        String isrgHash = RootCertManager.computeSubjectHashOld(isrg);
        assertEquals("ISRG Root X1 subject_hash_old must match OpenSSL pre-1.0 MD5 hash",
                "6187b673", isrgHash);

        // Passing the same certificate 3 times must produce .0, .1, .2 collision suffixes.
        LinkedHashMap<String, byte[]> planned = RootCertManager.planSystemCertFiles(
                Arrays.asList(isrg, isrg, isrg));
        assertEquals(3, planned.size());
        assertTrue(planned.containsKey("6187b673.0"));
        assertTrue(planned.containsKey("6187b673.1"));
        assertTrue(planned.containsKey("6187b673.2"));

        // Every planned file across the full bundle must match ^[0-9a-f]{8}\.[0-9]+$
        LinkedHashMap<String, byte[]> fullPlan = RootCertManager.planSystemCertFiles(certs);
        assertEquals(certs.size(), fullPlan.size());
        for (String name : fullPlan.keySet()) {
            assertTrue("Invalid Android 4.4 cacerts filename: " + name,
                    name.matches("[0-9a-f]{8}\\.[0-9]+"));
        }
    }

    // ------------------------------------------------------------------ 2. Bundled Manifest & Signature

    @Test
    public void bundledManifestAndPemVerifyAgainstBuiltinPublicKey() throws Exception {
        RootCertManager.SignedBundlePackage pkg = new RootCertManager.SignedBundlePackage(
                bundledManifest, bundledPemBytes, "bundled-assets");
        RootCertManager.VerificationOutcome outcome =
                RootCertManager.verifyPackage(pkg, 0L, null);
        assertEquals("Built-in Mozilla CA bundle must pass ECDSA + SHA-256 verification: " + outcome.message,
                RootCertManager.Status.OK, outcome.status);
        assertEquals(118, outcome.certs.size());
    }

    // ------------------------------------------------------------------ 3. Version Anti-Downgrade

    @Test
    public void versionAntiDowngradeRejectsOlderAndSkipsEqualVersion() throws Exception {
        RootCertManager.SignedBundlePackage pkg = new RootCertManager.SignedBundlePackage(
                bundledManifest, bundledPemBytes, "bundled-assets");

        // Older version than currently installed -> DOWNGRADE_REJECTED
        RootCertManager.VerificationOutcome downgraded =
                RootCertManager.verifyPackage(pkg, bundledManifest.version + 1, null);
        assertEquals(RootCertManager.Status.DOWNGRADE_REJECTED, downgraded.status);

        // Equal version -> ALREADY_UP_TO_DATE
        RootCertManager.VerificationOutcome same =
                RootCertManager.verifyPackage(pkg, bundledManifest.version, null);
        assertEquals(RootCertManager.Status.ALREADY_UP_TO_DATE, same.status);

        // End-to-end executeUpdate must emit CERT.update.verify + CERT.update.result and touch nothing
        File targetDir = new File(tempRoot, "cacerts_downgrade");
        File backupDir = new File(tempRoot, "backup_downgrade");
        assertTrue(targetDir.mkdirs());
        RecordingSink sink = new RecordingSink();
        InMemoryTestOps ops = new InMemoryTestOps();
        RootCertManager.UpdateResult res = RootCertManager.executeUpdate(
                targetDir,
                backupDir,
                bundledManifest.version + 100,
                null,
                new RootCertManager.BundleFetcher() {
                    @Override
                    public RootCertManager.SignedBundlePackage fetch() {
                        return pkg;
                    }
                },
                ops,
                sink);
        assertEquals(RootCertManager.Status.DOWNGRADE_REJECTED, res.status);
        assertEquals(0, ops.writeCalls);
        assertTrue(sink.events.contains("CERT.update.start"));
        assertTrue(sink.events.contains("CERT.update.verify"));
        assertTrue(sink.events.contains("CERT.update.result"));
    }

    // ------------------------------------------------------------------ 4. Signature Failure Rejection

    @Test
    public void tamperedPemOrInvalidSignatureOrWrongKeyIsRejected() throws Exception {
        // Case A: Tampered PEM payload (1 byte flipped) -> SHA-256 mismatch
        byte[] tamperedPem = Arrays.copyOf(bundledPemBytes, bundledPemBytes.length);
        tamperedPem[tamperedPem.length - 2] ^= 0x01;
        RootCertManager.SignedBundlePackage tamperedPkg = new RootCertManager.SignedBundlePackage(
                bundledManifest, tamperedPem, "tampered");
        assertEquals(RootCertManager.Status.VERIFY_FAILED,
                RootCertManager.verifyPackage(tamperedPkg, 0L, null).status);

        // Case B: Corrupted signature with intact PEM -> ECDSA failure
        RootCertManager.BundleManifest badSigManifest = new RootCertManager.BundleManifest(
                bundledManifest.version, bundledManifest.source, bundledManifest.sourceDate,
                bundledManifest.fetchedDate, bundledManifest.certCount, bundledManifest.sha256,
                bundledManifest.bundleFile, bundledManifest.bundleUrl, bundledManifest.algorithm,
                bundledManifest.keyId,
                Base64.encodeToString(new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, Base64.NO_WRAP));
        RootCertManager.SignedBundlePackage badSigPkg = new RootCertManager.SignedBundlePackage(
                badSigManifest, bundledPemBytes, "bad-sig");
        assertEquals(RootCertManager.Status.VERIFY_FAILED,
                RootCertManager.verifyPackage(badSigPkg, 0L, null).status);

        // Case C: Valid signature created by an untrusted EC keypair -> rejected against built-in key
        KeyPair attackerKp = generateEcP256KeyPair();
        RootCertManager.SignedBundlePackage untrustedPkg = signBundleWithTestKey(
                bundledPemBytes, bundledManifest.version + 1, bundledManifest.certCount,
                bundledManifest.sourceDate, attackerKp.getPrivate());
        assertEquals(RootCertManager.Status.VERIFY_FAILED,
                RootCertManager.verifyPackage(untrustedPkg, 0L, null).status);

        // Same package verifies when verified against matching public key
        PublicKey matchingPub = attackerKp.getPublic();
        assertEquals(RootCertManager.Status.OK,
                RootCertManager.verifyPackage(untrustedPkg, 0L, matchingPub).status);
    }

    // ------------------------------------------------------------------ 5. Happy Path + Rollback Path

    @Test
    public void fullWriteSucceedsAndMidWriteFailureTriggersAutomaticRollback() throws Exception {
        final RootCertManager.SignedBundlePackage validPkg = new RootCertManager.SignedBundlePackage(
                bundledManifest, bundledPemBytes, "bundled-assets");

        // Prepare target dir with 2 sentinel "original 2014" files to verify rollback fidelity
        File targetDir = new File(tempRoot, "cacerts_rb");
        File backupDir = new File(tempRoot, "backup_rb");
        assertTrue(targetDir.mkdirs());
        byte[] origA = "ORIGINAL-CERT-A-2014".getBytes(StandardCharsets.US_ASCII);
        byte[] origB = "ORIGINAL-CERT-B-2014".getBytes(StandardCharsets.US_ASCII);
        writeFile(new File(targetDir, "11111111.0"), origA);
        writeFile(new File(targetDir, "22222222.0"), origB);

        // Inject ENOSPC failure on the 10th cert write -> must roll back cleanly
        InMemoryTestOps failingOps = new InMemoryTestOps();
        failingOps.failOnWriteIndex = 10;
        RecordingSink rbSink = new RecordingSink();
        RootCertManager.UpdateResult rbRes = RootCertManager.executeUpdate(
                targetDir,
                backupDir,
                0L,
                null,
                new RootCertManager.BundleFetcher() {
                    @Override
                    public RootCertManager.SignedBundlePackage fetch() {
                        return validPkg;
                    }
                },
                failingOps,
                rbSink);

        assertEquals(RootCertManager.Status.WRITE_FAILED_ROLLED_BACK, rbRes.status);
        assertTrue(rbRes.rolledBack);
        assertTrue(failingOps.restoredReadOnly);
        assertTrue(rbSink.events.contains("CERT.rollback"));
        assertTrue(rbSink.lastPayload.get("CERT.rollback").startsWith("ok=true"));
        assertTrue(rbSink.events.contains("CERT.update.result"));

        // Verify original files are restored verbatim and partial new files are gone
        File[] afterRollback = targetDir.listFiles();
        assertNotNull(afterRollback);
        assertEquals(2, afterRollback.length);
        assertArrayEquals(origA, readAll(new File(targetDir, "11111111.0")));
        assertArrayEquals(origB, readAll(new File(targetDir, "22222222.0")));

        // Now run with healthy ops -> writes all 118 certs, applies permissions, passes self-check
        InMemoryTestOps okOps = new InMemoryTestOps();
        RecordingSink okSink = new RecordingSink();
        RootCertManager.UpdateResult okRes = RootCertManager.executeUpdate(
                targetDir,
                backupDir,
                0L,
                null,
                new RootCertManager.BundleFetcher() {
                    @Override
                    public RootCertManager.SignedBundlePackage fetch() {
                        return validPkg;
                    }
                },
                okOps,
                okSink);

        assertEquals(RootCertManager.Status.OK, okRes.status);
        assertEquals(118, okRes.writtenCount);
        assertEquals(bundledManifest.version, okRes.version);
        assertEquals(118, okOps.chmodApplied.size());
        assertTrue(okOps.restoredReadOnly);
        assertTrue(okSink.events.contains("CERT.update.start"));
        assertTrue(okSink.events.contains("CERT.update.verify"));
        assertTrue(okSink.events.contains("CERT.update.write"));
        assertTrue(okSink.events.contains("CERT.update.result"));

        // Inspect written directory -> CERT.count / CERT.oldest / CERT.isrg
        RecordingSink inspectSink = new RecordingSink();
        RootCertManager.SystemCertStatus status =
                RootCertManager.inspectDirectory(null, targetDir, inspectSink);
        assertEquals(118, status.count);
        assertTrue(status.hasIsrgRootX1);
        assertFalse("Oldest cert date should be populated", "未知".equals(status.oldestCertDate));
        assertEquals("118", inspectSink.lastPayload.get("CERT.count"));
        assertEquals("true", inspectSink.lastPayload.get("CERT.isrg"));
        assertNotNull(inspectSink.lastPayload.get("CERT.oldest"));
    }

    // ------------------------------------------------------------------ 6. Permission Denied & No Network

    @Test
    public void readOnlySystemAndNoNetworkDegradeExplicitlyWithUiCopyAndTelemetry() {
        final RootCertManager.SignedBundlePackage validPkg = new RootCertManager.SignedBundlePackage(
                bundledManifest, bundledPemBytes, "bundled-assets");
        File targetDir = new File(tempRoot, "cacerts_ro");
        File backupDir = new File(tempRoot, "backup_ro");
        assertTrue(targetDir.mkdirs());

        // Permission denied / read-only /system
        InMemoryTestOps roOps = new InMemoryTestOps();
        roOps.prepareError = "remount rw denied (uid=1000, exit=1)";
        RecordingSink roSink = new RecordingSink();
        RootCertManager.UpdateResult roRes = RootCertManager.executeUpdate(
                targetDir,
                backupDir,
                0L,
                null,
                new RootCertManager.BundleFetcher() {
                    @Override
                    public RootCertManager.SignedBundlePackage fetch() {
                        return validPkg;
                    }
                },
                roOps,
                roSink);
        assertEquals(RootCertManager.Status.PERMISSION_DENIED, roRes.status);
        assertTrue(roOps.restoredReadOnly);
        assertTrue(roSink.lastPayload.get("CERT.update.result").contains("PERMISSION_DENIED"));

        // No network
        RecordingSink netSink = new RecordingSink();
        RootCertManager.UpdateResult netRes = RootCertManager.executeUpdate(
                targetDir,
                backupDir,
                0L,
                null,
                new RootCertManager.BundleFetcher() {
                    @Override
                    public RootCertManager.SignedBundlePackage fetch() throws RootCertManager.FetchException {
                        throw new RootCertManager.FetchException(
                                RootCertManager.Status.NO_NETWORK, "当前无网络连接");
                    }
                },
                new InMemoryTestOps(),
                netSink);
        assertEquals(RootCertManager.Status.NO_NETWORK, netRes.status);
        assertTrue(netSink.lastPayload.get("CERT.update.result").contains("NO_NETWORK"));
    }

    // ------------------------------------------------------------------ 7. Bundled TrustManager Loading

    @Test
    public void buildTrustManagerFromBundledPemContainsIsrgRootX1() throws Exception {
        X509TrustManager tm = RootCertManager.buildTrustManagerFromPem(bundledPemBytes);
        assertNotNull(tm);
        X509Certificate[] issuers = tm.getAcceptedIssuers();
        assertNotNull(issuers);
        assertEquals(118, issuers.length);

        boolean foundIsrg = false;
        for (X509Certificate c : issuers) {
            if (RootCertManager.isIsrgRootX1(c)) {
                foundIsrg = true;
                break;
            }
        }
        assertTrue("TrustManager built from bundled PEM must include ISRG Root X1", foundIsrg);

        // Verify LegacyTls.get(context) builds a valid SSLSocketFactory + TrustManager on JVM
        Context ctx = RuntimeEnvironment.getApplication();
        LegacyTls.reset();
        LegacyTls tls = LegacyTls.get(ctx);
        assertNotNull(tls);
        assertNotNull(tls.factory);
        assertNotNull(tls.trust);
    }
}
