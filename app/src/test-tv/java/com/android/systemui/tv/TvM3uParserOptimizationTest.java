package com.android.systemui.tv;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * TV-module unit test verifying precompiled regex and normalized search key parsing in
 * {@link TvM3uParser}. Kept under {@code test-tv} so non-TV builds compile cleanly.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TvM3uParserOptimizationTest {

    @Test
    public void tvM3uParser_precompiledRegexAndSearchKey() {
        String m3u = "#EXTM3U\n"
                + "#EXTINF:-1 group-title=\"央视\",CCTV-1 综合 [Not 24/7]\n"
                + "http://192.168.1.10/cctv1.m3u8\n"
                + "#EXTINF:-1 group-title=\"公告\",2026-11-28 01:00:00\n"
                + "http://192.168.1.10/meta.m3u8\n"
                + "#EXTINF:-1 group-title=\"港澳台\",翡翠台 [Geo-blocked]\n"
                + "http://192.168.1.10/tvb.m3u8\n";
        List<TvM3uParser.Channel> channels = TvM3uParser.parse(m3u, null);
        assertEquals(2, channels.size());
        assertEquals("CCTV-1 综合", channels.get(0).name);
        assertTrue(channels.get(0).searchKey.contains("cctv-1"));
        assertTrue(channels.get(0).searchKey.contains("央视"));
        assertEquals("翡翠台", channels.get(1).name);
        assertTrue(channels.get(1).searchKey.contains("翡翠台"));
    }
}
