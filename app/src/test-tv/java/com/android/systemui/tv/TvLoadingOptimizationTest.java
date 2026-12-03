package com.android.systemui.tv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TvLoadingOptimizationTest {

    @Test
    public void channelCachePersistsToDiskJsonWithVersionAndMtime() throws Exception {
        Context ctx = RuntimeEnvironment.getApplication();
        TvSourceRepository repo = new TvSourceRepository(ctx);
        File cacheFile = repo.getCacheFile();
        if (cacheFile.exists()) {
            cacheFile.delete();
        }

        List<TvM3uParser.Channel> sample = new ArrayList<TvM3uParser.Channel>();
        for (int i = 0; i < 45; i++) {
            TvM3uParser.Channel ch = new TvM3uParser.Channel(
                    "CCTV-" + (i + 1), TvM3uParser.CAT_CCTV, "央视", "");
            ch.addSource("http://10.0.0.1/ch" + i + ".m3u8", "", "");
            sample.add(ch);
        }

        repo.saveCacheSync(TvSourceRepository.SOURCE_RECOMMENDED, sample);
        assertTrue("Cache file must live under getCacheDir()/tv_channels.json",
                cacheFile.isFile() && cacheFile.getName().equals("tv_channels.json"));

        byte[] raw = new byte[(int) cacheFile.length()];
        FileInputStream fis = new FileInputStream(cacheFile);
        try {
            int n = fis.read(raw);
            assertTrue(n > 0);
        } finally {
            fis.close();
        }
        JSONObject root = new JSONObject(new String(raw, "UTF-8"));
        assertEquals(TvSourceRepository.CACHE_SCHEMA_VERSION, root.getInt("version"));
        assertTrue(root.getLong("mtime") > 0L);

        List<TvM3uParser.Channel> loaded = repo.loadCachedChannels(TvSourceRepository.SOURCE_RECOMMENDED);
        assertEquals(45, loaded.size());
        assertEquals("CCTV-1", loaded.get(0).name);
    }

    @Test
    public void paginationStartsAt20AndSurfaceMediaPlayerAreLazyOnLaunch() {
        assertEquals(0, TvActivity.computePaginatedCount(0, 20));
        assertEquals(12, TvActivity.computePaginatedCount(12, 20));
        assertEquals(20, TvActivity.computePaginatedCount(800, 20));
        assertEquals(40, TvActivity.computePaginatedCount(800, 40));

        ActivityController<TvActivity> controller = Robolectric.buildActivity(TvActivity.class).create();
        TvActivity activity = controller.get();
        try {
            assertFalse("SurfaceView must NOT be created before user clicks a channel",
                    activity.isSurfaceInitializedForTest());
            assertFalse("MediaPlayer must NOT be created before user clicks a channel",
                    activity.isPlayerInitializedForTest());

            List<TvM3uParser.Channel> list = new ArrayList<TvM3uParser.Channel>();
            for (int i = 0; i < 55; i++) {
                TvM3uParser.Channel ch = new TvM3uParser.Channel(
                        "Channel " + i, TvM3uParser.CAT_SATELLITE, "卫视", "");
                ch.addSource("http://10.0.0.2/s" + i + ".m3u8", "", "");
                list.add(ch);
            }
            activity.setChannelsForTest(list);
            assertEquals("First page should render only 20 items", 20, activity.getAdapterCountForTest());
            activity.loadMoreChannelsForTest();
            assertEquals("Incremental scroll should load +20 items", 40, activity.getAdapterCountForTest());
            activity.loadMoreChannelsForTest();
            assertEquals(55, activity.getAdapterCountForTest());
        } finally {
            controller.destroy();
        }
    }
}
