package com.android.systemui.softsettings;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.Config;

import java.io.File;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for the multi-volume wallpaper/image scan roots: every known folder is offered,
 * duplicates collapse, and non-existent folders are never queued.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class LocalImagePickerScanTest {

    @Test
    public void rootsCoverMediaFoldersCardRootAndWallpaperCacheWithoutDuplicates() throws Exception {
        File appFiles = RuntimeEnvironment.getApplication().getFilesDir();
        new File(appFiles, "wallpapers").mkdirs();

        List<LocalImagePicker.ScanRoot> roots = LocalImagePicker.candidateImageRoots(appFiles);
        assertNotNull(roots);
        assertFalse("at least one existing root on any device", roots.isEmpty());

        Set<String> canonical = new HashSet<String>();
        for (LocalImagePicker.ScanRoot root : roots) {
            assertTrue("root must exist and be a directory: " + root.dir, root.dir.isDirectory());
            assertTrue("depth must stay bounded", root.maxDepth >= 1 && root.maxDepth <= 4);
            assertTrue("duplicate root " + root.dir, canonical.add(root.dir.getCanonicalPath()));
        }

        boolean hasWallpaperCache = false;
        for (LocalImagePicker.ScanRoot root : roots) {
            if (root.dir.getCanonicalPath().equals(new File(appFiles, "wallpapers").getCanonicalPath())) {
                hasWallpaperCache = true;
            }
        }
        assertTrue("online-wallpaper cache must be offered as a local source", hasWallpaperCache);
    }

    @Test
    public void imageExtensionsAcceptedForCommonFormats() {
        assertTrue(LocalImagePicker.isImageFile("a.JPG"));
        assertTrue(LocalImagePicker.isImageFile("b.jpeg"));
        assertTrue(LocalImagePicker.isImageFile("c.png"));
        assertTrue(LocalImagePicker.isImageFile("d.webp"));
        assertTrue(LocalImagePicker.isImageFile("e.bmp"));
        assertFalse(LocalImagePicker.isImageFile("f.gif"));
        assertFalse(LocalImagePicker.isImageFile("g.txt"));
        assertFalse(LocalImagePicker.isImageFile(null));
    }

    @Test
    public void missingPrimaryFoldersAreNotQueued() throws Exception {
        File appFiles = RuntimeEnvironment.getApplication().getFilesDir();
        List<LocalImagePicker.ScanRoot> roots = LocalImagePicker.candidateImageRoots(appFiles);
        for (LocalImagePicker.ScanRoot root : roots) {
            assertTrue(root.dir.getAbsolutePath(), root.dir.exists());
        }
    }
}
