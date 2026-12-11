package com.android.systemui.factory;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FactoryBackupTest {

    @Test
    public void onlyOlderFactoryBuildsAreRollbackTargets() {
        assertTrue(FactoryBackup.isOlderBuild(10001140, 10001157));
        assertFalse(FactoryBackup.isOlderBuild(10001157, 10001157));
        assertFalse(FactoryBackup.isOlderBuild(10001160, 10001157));
        assertFalse(FactoryBackup.isOlderBuild(10001140, -1));
        assertFalse(FactoryBackup.isOlderBuild(0, 10001157));
    }

    @Test
    public void sharedUserIdMustMatchTheReplacedPackage() {
        assertTrue(FactoryBackup.sharedUserMatches("android.uid.systemui", "android.uid.systemui"));
        assertTrue(FactoryBackup.sharedUserMatches(null, null));
        assertTrue(FactoryBackup.sharedUserMatches(null, "android.uid.system"));
        assertFalse(FactoryBackup.sharedUserMatches("android.uid.systemui", "android.uid.system"));
        assertFalse(FactoryBackup.sharedUserMatches("android.uid.system", null));
    }

    @Test
    public void candidateScanOnlyParsesPromisingFileNames() {
        assertTrue(FactoryBackup.looksLikeFactoryApkName("S311WT_SystemUI.apk"));
        assertTrue(FactoryBackup.looksLikeFactoryApkName("WT_Launcher.apk"));
        assertTrue(FactoryBackup.looksLikeFactoryApkName("LauncherWT.apk"));
        assertFalse(FactoryBackup.looksLikeFactoryApkName("Settings.apk"));
        assertFalse(FactoryBackup.looksLikeFactoryApkName("systemui.odex"));
    }

    @Test
    public void indexNumbersFallBackInsteadOfThrowing() {
        org.junit.Assert.assertEquals(10001140, FactoryBackup.parseInt("10001140", -1));
        org.junit.Assert.assertEquals(-1, FactoryBackup.parseInt("", -1));
        org.junit.Assert.assertEquals(-1, FactoryBackup.parseInt("oops", -1));
        org.junit.Assert.assertEquals(42L, FactoryBackup.parseLong("42", 0L));
        org.junit.Assert.assertEquals(0L, FactoryBackup.parseLong(null, 0L));
    }

    @Test
    public void allowlistAndTokenValidationRejectUntrustedOrTraversalValues() {
        assertTrue(FactoryBackup.isAllowedPackage("com.android.systemui"));
        assertTrue(FactoryBackup.isAllowedPackage("com.android.launcherWT"));
        assertFalse(FactoryBackup.isAllowedPackage("com.evil.pkg"));
        assertFalse(FactoryBackup.isAllowedPackage("../com.android.systemui"));
        assertFalse(FactoryBackup.isAllowedPackage(null));

        assertTrue(FactoryBackup.isSafeToken("com.android.systemui"));
        assertTrue(FactoryBackup.isSafeToken("10001140"));
        assertFalse(FactoryBackup.isSafeToken("../evil"));
        assertFalse(FactoryBackup.isSafeToken("a/b"));
        assertFalse(FactoryBackup.isSafeToken("a\\b"));
        assertFalse(FactoryBackup.isSafeToken("bad\nline"));

        String validSha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        assertTrue(FactoryBackup.isValidSha256(validSha));
        assertFalse(FactoryBackup.isValidSha256("not-a-sha"));
        assertFalse(FactoryBackup.isValidSha256(validSha.substring(0, 63)));
    }

    @Test
    public void entriesRejectNonFleetTraversalAndTamperedSha256() throws Exception {
        java.io.File store = new java.io.File(System.getProperty("java.io.tmpdir"),
                "cardeck-fb-sec-" + System.nanoTime());
        assertTrue(store.mkdirs());
        try {
            java.io.File apk = new java.io.File(store, "com.android.systemui-100.apk");
            byte[] data = "fake-apk-bytes".getBytes("UTF-8");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(apk);
            try {
                fos.write(data);
            } finally {
                fos.close();
            }
            String sha = FactoryBackup.sha256File(apk);
            assertTrue(FactoryBackup.isValidSha256(sha));

            java.io.File index = new java.io.File(store, "index.txt");
            String lines = ""
                    + "com.android.systemui\t100\t1.0\t" + data.length + "\t" + sha + "\t/system/priv-app/a.apk\t1\n"
                    + "com.evil.app\t100\t1.0\t" + data.length + "\t" + sha + "\t/sdcard/e.apk\t1\n"
                    + "../escape\t100\t1.0\t" + data.length + "\t" + sha + "\t/sdcard/e.apk\t1\n"
                    + "com.android.launcherWT\t../1\t1.0\t" + data.length + "\t" + sha + "\t/sdcard/e.apk\t1\n"
                    + "com.android.systemui\t100\t1.0\t" + data.length + "\tbadsha\t/system/priv-app/a.apk\t1\n";
            java.io.FileOutputStream idxOut = new java.io.FileOutputStream(index);
            try {
                idxOut.write(lines.getBytes("UTF-8"));
            } finally {
                idxOut.close();
            }

            java.util.List<FactoryBackup.Entry> parsed = FactoryBackup.entries(null, store);
            org.junit.Assert.assertEquals(1, parsed.size());
            FactoryBackup.Entry entry = parsed.get(0);
            org.junit.Assert.assertEquals("com.android.systemui", entry.packageName);
            assertTrue(FactoryBackup.verifyEntryIntegrity(entry));

            // Tampering the APK must fail SHA-256 integrity verification
            java.io.FileOutputStream tamper = new java.io.FileOutputStream(apk);
            try {
                tamper.write("TAMPERED-BYTES".getBytes("UTF-8"));
            } finally {
                tamper.close();
            }
            assertFalse(FactoryBackup.verifyEntryIntegrity(entry));
        } finally {
            for (java.io.File f : store.listFiles()) {
                f.delete();
            }
            store.delete();
        }
    }
}
