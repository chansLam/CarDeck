package com.android.systemui.softsettings;

import android.os.IBinder;
import android.os.Parcel;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;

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
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void systemClearRequiresPositiveCallback() throws Exception {
        for (int result : new int[]{0, 1}) {
            CacheCleaner.CacheObserverBinder callback = new CacheCleaner.CacheObserverBinder();
            assertFalse(callback.awaitSuccess(0));
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken("android.content.pm.IPackageDataObserver");
                data.writeString(null);
                data.writeInt(result);
                data.setDataPosition(0);
                assertTrue(callback.onTransact(IBinder.FIRST_CALL_TRANSACTION, data, null, 0));
                assertEquals(result != 0, callback.awaitSuccess(0));
            } finally {
                data.recycle();
            }
        }
    }

    @Test
    public void countsDeletedFilesEvenWhenParentCannotBeRemoved() throws Exception {
        File root = temp.newFolder("root");
        File nested = new File(root, "nested") {
            @Override public boolean delete() { return false; }
        };
        File file = writeFile(nested, "cache.bin", 123);
        File view = new File(root.getPath()) {
            @Override public File[] listFiles() { return new File[]{nested}; }
        };
        assertEquals(123L, CacheCleaner.deleteContents(view));
        assertFalse(file.exists());
        assertTrue(nested.isDirectory());
    }

    @Test
    public void neverTraversesLinksOutsideCache() throws Exception {
        File root = temp.newFolder("cache");
        File external = temp.newFolder("external");
        File keep = writeFile(external, "keep.bin", 99);
        File link = new File(root, "shortcut");
        try {
            Files.createSymbolicLink(link.toPath(), external.toPath());
        } catch (IOException | UnsupportedOperationException e) {
            org.junit.Assume.assumeNoException(e);
        }
        try {
            assertEquals(0L, CacheCleaner.dirBytes(root));
            assertEquals(0L, CacheCleaner.deleteContents(root));
            assertTrue(keep.exists());
        } finally {
            Files.deleteIfExists(link.toPath());
        }
    }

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
        File root = temp.newFolder("size");
        writeFile(root, "a.bin", 100);
        writeFile(new File(root, "sub"), "b.bin", 250);
        assertEquals(350L, CacheCleaner.dirBytes(root));
    }

    @Test
    public void deleteContentsRemovesChildrenButKeepsDirectory() throws Exception {
        File root = temp.newFolder("delete");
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
