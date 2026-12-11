package com.android.systemui.media;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class MusicAppsTest {

    @Test
    public void knownCarPlayerPackagesScorePositive() {
        assertEquals(MusicApps.SCORE_MEDIUM, MusicApps.nameScore("com.kugou.android", "酷狗音乐"));
        assertEquals(MusicApps.SCORE_MEDIUM, MusicApps.nameScore("cn.kuwo.kwmusiccar", "酷我"));
        assertEquals(MusicApps.SCORE_MEDIUM, MusicApps.nameScore("com.tencent.qqmusic", "QQ音乐"));
        assertEquals(MusicApps.SCORE_MEDIUM, MusicApps.nameScore("com.netease.cloudmusic", "网易云音乐"));
    }

    @Test
    public void labelTokenAloneIsOnlyWeakEvidence() {
        assertEquals(MusicApps.SCORE_WEAK, MusicApps.nameScore("com.example.app", "音乐"));
        assertEquals(MusicApps.SCORE_WEAK, MusicApps.nameScore("com.example.x", "Music Box"));
        // A "player" package name is medium evidence on its own, still below the threshold.
        assertEquals(MusicApps.SCORE_MEDIUM, MusicApps.nameScore("com.example.player2", "随便"));
    }

    @Test
    public void unrelatedAppsScoreZero() {
        assertEquals(0, MusicApps.nameScore("com.android.settings", "设置"));
        assertEquals(0, MusicApps.nameScore("com.android.gallery3d", "图库"));
        assertEquals(0, MusicApps.nameScore("com.tencent.mm", "微信"));
        assertEquals(0, MusicApps.nameScore(null, null));
    }

    @Test
    public void audioEffectsAndVideoPlayersAreExcluded() {
        assertEquals(0, MusicApps.nameScore("com.android.musicfx", "音乐均衡"));
        assertEquals(0, MusicApps.nameScore("com.example.videoplayer", "视频播放器"));
    }

    @Test
    public void weakAudioViewAloneIsNotEnoughButWeakPlusNameIs() {
        assertFalse(MusicApps.accepted(MusicApps.SCORE_WEAK));
        assertTrue(MusicApps.accepted(MusicApps.SCORE_WEAK + MusicApps.SCORE_MEDIUM));
        assertTrue(MusicApps.accepted(MusicApps.SCORE_STRONG));
        assertFalse(MusicApps.accepted(0));
    }
}
