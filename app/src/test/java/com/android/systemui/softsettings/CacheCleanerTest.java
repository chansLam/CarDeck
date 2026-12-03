package com.android.systemui.softsettings;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Cache cleaner accounting: byte counts and deletion results must match what is on disk,
 * because the About page reports the freed figure to the user.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class CacheCleanerTest {

    private static File writeFile(File parent, String name, int bytes) throws Exception {
        parent.mkdirs();
        File f = new File(parent, name);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(new byte[bytes]);
        }
        return f;
    }

    @Test
    public void dirBytesCountsNestedFiles() throws Exception {
        File root = new File(System.getProperty("java.io.tmpdir"), "cardeck-cache-size-" + System.nanoTime());
        writeFile(root, "a.bin", 100);
        writeFile(new File(root, "sub"), "b.bin", 250);
        try {
            assertEquals(350L, CacheCleaner.dirBytes(root));
        } finally {
            CacheCleaner.deleteContents(root);
        }
    }

    @Test
    public void deleteContentsRemovesChildrenButKeepsDirectory() throws Exception {
        File root = new File(System.getProperty("java.io.tmpdir"), "cardeck-cache-del-" + System.nanoTime());
        writeFile(root, "top.bin", 64);
        writeFile(new File(root, "nested/deep"), "deep.bin", 128);

        long removed = CacheCleaner.deleteContents(root);
        assertEquals(192L, removed);
        assertTrue(root.isDirectory());
        File[] left = root.listFiles();
        assertTrue("cache dir emptied", left == null || left.length == 0);
    }

    @Test
    public void missingOrNullDirIsHarmless() {
        assertEquals(0L, CacheCleaner.dirBytes(null));
        assertEquals(0L, CacheCleaner.dirBytes(new File("/nonexistent/cardeck/cache")));
        assertEquals(0L, CacheCleaner.deleteContents(null));
        assertEquals(0L, CacheCleaner.deleteContents(new File("/nonexistent/cardeck/cache")));
    }

    @Test
    public void freedBytesNeverReportedBelowOwnCleared() {
        CacheCleaner.Result r = new CacheCleaner.Result(4096L, 100L, 90L, true, null);
        assertEquals(4096L, r.freedBytes());

        CacheCleaner.Result grown = new CacheCleaner.Result(1024L, 100L, 900L, true, null);
        assertEquals(1024L, grown.freedBytes());
    }

    @Test
    public void ownCacheBytesReflectsFilesUnderCacheDir() throws Exception {
        org.robolectric.RuntimeEnvironment.getApplication();
        File cache = org.robolectric.RuntimeEnvironment.getApplication().getCacheDir();
        assertFalse(cache == null);
        writeFile(cache, "probe.bin", 777);
        long own = CacheCleaner.ownCacheBytes(org.robolectric.RuntimeEnvironment.getApplication());
        assertTrue("own cache must include the probe file", own >= 777L);
    }
}
