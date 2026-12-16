package com.android.systemui.media;

import android.app.Notification;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/** The 4.4 media card reads third-party players from their notifications & RemoteController; this pins that parsing. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class MediaNoticeHubTest {

    @Before
    public void setUp() {
        MediaNoticeHub.resetForTest();
    }

    private static Notification media(String title, String text, boolean ongoing, boolean session) {
        Notification n = new Notification();
        Bundle extras = new Bundle();
        extras.putCharSequence("android.title", title);
        extras.putCharSequence("android.text", text);
        if (session) {
            extras.putCharSequence("android.mediaSession", "token");
        }
        n.extras = extras;
        if (ongoing) {
            n.flags |= Notification.FLAG_ONGOING_EVENT;
        }
        return n;
    }

    @Test
    public void titleChangeResetsTrackFieldsAndPlaybackClockOnBothPaths() {
        String pkg = "test.player";
        MediaNoticeHub.onRemoteMetadata(pkg, "first", "artist", 90000L,
                Bitmap.createBitmap(2, 2, Bitmap.Config.RGB_565));
        MediaNoticeHub.onRemotePlaybackState(pkg, true, 55000L);
        android.os.SystemClock.sleep(3000);
        MediaNoticeHub.onRemoteMetadata(pkg, "second", null, 0, null);
        assertFreshTrack(pkg);
        pkg = "test.broadcast.player";
        MediaNoticeHub.onMusicBroadcast(pkg, "second", "someone", true, 80000L, 40000L);
        android.os.SystemClock.sleep(3000);
        MediaNoticeHub.onMusicBroadcast(pkg, "third", "", null, 0, -1);
        assertFreshTrack(pkg);
    }

    private static void assertFreshTrack(String pkg) {
        MediaNoticeHub.State state = MediaNoticeHub.stateFor(pkg);
        assertTrue(state.playing);
        assertEquals("", state.artist);
        assertNull(state.art);
        assertEquals(0L, state.durationMs);
        assertEquals(0L, state.positionMs);
        assertEquals(android.os.SystemClock.elapsedRealtime(), state.sampledAt);
    }

    @Test
    public void seeksNotifyWhilePlayingAndPausedButDuplicatesDoNot() {
        String pkg = "test.player";
        MediaNoticeHub.onMusicBroadcast(pkg, "song", "artist", true, 80000, 1000);
        java.util.List<Long> positions = new java.util.ArrayList<>();
        Runnable listener = () -> positions.add(MediaNoticeHub.stateFor(pkg).positionMs);
        MediaNoticeHub.addListener(listener);
        try {
            MediaNoticeHub.onMusicBroadcast(pkg, "", "", null, 0, 20000);
            MediaNoticeHub.onMusicBroadcast(pkg, "", "", null, 0, 20000);
            MediaNoticeHub.onRemotePlaybackState(pkg, false, 21000);
            MediaNoticeHub.onRemotePlaybackState(pkg, false, 35000);
            MediaNoticeHub.onRemotePlaybackState(pkg, false, 35000);
            assertEquals(java.util.Arrays.asList(20000L, 21000L, 35000L), positions);
        } finally {
            MediaNoticeHub.removeListener(listener);
        }
    }

    @Test
    public void sameTrackMetadataDoesNotRestartPlaybackClock() {
        String pkg = "test.player";
        MediaNoticeHub.onMusicBroadcast(pkg, "song", "artist", true, 80000, 1000);
        android.os.SystemClock.sleep(3000);
        MediaNoticeHub.onMusicBroadcast(pkg, "song", "", null, 0, -1);
        MediaNoticeHub.onRemotePlaybackState(pkg, false, -1);
        MediaNoticeHub.State state = MediaNoticeHub.stateFor(pkg);
        assertEquals(4000L, state.positionMs);
        assertEquals("artist", state.artist);
        assertEquals(80000L, state.durationMs);
    }

    @Test
    public void playingMediaNotificationYieldsTrack() {
        MediaNoticeHub.State s = MediaNoticeHub.parse("com.kugou.android",
                media("晴天", "周杰伦", true, true));
        assertNotNull(s);
        assertEquals("com.kugou.android", s.pkg);
        assertEquals("晴天", s.title);
        assertEquals("周杰伦", s.artist);
        assertEquals(true, s.playing);
        assertEquals(true, s.hasTrack());
    }

    @Test
    public void sessionTokenAloneIsEnoughEvenWithoutOngoingFlag() {
        MediaNoticeHub.State s = MediaNoticeHub.parse("com.kuwo.kwmusiccar",
                media("夜曲", "周杰伦", false, true));
        assertNotNull(s);
        assertEquals(true, s.playing);
        assertTrue(s.playingAuthoritative);
    }

    @Test
    public void ongoingNavigationDoesNotClaimPlayback() {
        assertNull(MediaNoticeHub.parse("com.autonavi.amapauto", media("导航中", "", true, false)));
        assertNull(MediaNoticeHub.parse("com.android.providers.downloads", media("下载中", "", true, false)));
        assertNotNull(MediaNoticeHub.parse("com.kugou.android", media("track", "", true, false)));
    }

    @Test
    public void notificationCanResumeAfterClearOrPlayerSwitch() {
        String pkg = "test.player";
        for (boolean switchPlayer : new boolean[] {false, true}) {
            MediaNoticeHub.resetForTest();
            MediaNoticeHub.onRemoteMetadata(pkg, "old", "", 0, null);
            MediaNoticeHub.onRemotePlaybackState(pkg, true, 0);
            if (switchPlayer) MediaNoticeHub.onRemotePlaybackState("another.player", true, 0);
            else MediaNoticeHub.onRemoteClientCleared();
            assertFalse(MediaNoticeHub.stateFor(pkg).playingAuthoritative);
            MediaNoticeHub.onPosted(new android.service.notification.StatusBarNotification(
                    pkg, pkg, 1, null, 10001, 1, 0, media("new", "", true, false),
                    android.os.Process.myUserHandle(), 123L));
            assertTrue(MediaNoticeHub.stateFor(pkg).playing);
        }
    }

    @Test
    public void plainChatNotificationIsIgnored() {
        assertNull(MediaNoticeHub.parse("com.tencent.mm", media("张三", "在吗", false, false)));
    }

    @Test
    public void notificationWithoutTitleIsIgnored() {
        assertNull(MediaNoticeHub.parse("com.kugou.android", media("", "", true, true)));
        assertNull(MediaNoticeHub.parse("com.kugou.android", null));
        assertNull(MediaNoticeHub.parse("", media("晴天", "周杰伦", true, true)));
    }

    @Test
    public void remoteControllerTracksKuwoAndExcludesOemQqMusic() {
        Bitmap kuwoArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);
        Bitmap qqArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);

        MediaNoticeHub.onRemoteMetadata("com.wt.music", "QQ旧歌", "歌手A", 200000L, qqArt);
        MediaNoticeHub.onRemotePlaybackState("com.wt.music", true, 10000L);

        MediaNoticeHub.onRemoteMetadata("cn.kuwo.kwmusiccar", "酷我新歌", "歌手B", 240000L, kuwoArt);
        MediaNoticeHub.onRemotePlaybackState("cn.kuwo.kwmusiccar", true, 5000L);

        MediaNoticeHub.State playing = MediaNoticeHub.latestPlayingThirdParty("com.wt.music");
        assertNotNull(playing);
        assertEquals("cn.kuwo.kwmusiccar", playing.pkg);
        assertEquals("酷我新歌", playing.title);
        assertEquals("歌手B", playing.artist);
        assertSame(kuwoArt, playing.art);
        assertTrue(playing.playing);
        assertTrue(playing.playingAuthoritative);
        assertTrue(playing.fromRemoteControl);

        // Stale pause from com.wt.music must NOT clear Kuwo's active RemoteControl session.
        MediaNoticeHub.onRemotePlaybackState("com.wt.music", false, 10000L);
        MediaNoticeHub.State stillKuwo = MediaNoticeHub.latestPlayingThirdParty("com.wt.music");
        assertNotNull(stillKuwo);
        assertEquals("cn.kuwo.kwmusiccar", stillKuwo.pkg);
        assertTrue(stillKuwo.playing);

        // Clearing RemoteController marks Kuwo paused.
        MediaNoticeHub.onRemoteClientCleared();
        MediaNoticeHub.State afterClear = MediaNoticeHub.stateFor("cn.kuwo.kwmusiccar");
        assertNotNull(afterClear);
        assertFalse(afterClear.playing);
    }

    @Test
    public void unidentifiedBroadcastCannotSelectPlayerOrChangePlayback() {
        String pkg = "test.player";
        Intent meta = new Intent("com.android.music.metachanged").setPackage("recipient")
                .putExtra("track", "track").putExtra("playing", true);
        KitKatRemoteMediaBridge.handleMusicBroadcast(meta, null);
        assertNull(MediaNoticeHub.stateFor("recipient"));
        assertNull(MediaNoticeHub.anonymousRemoteState());
        meta.putExtra("pkg", pkg);
        KitKatRemoteMediaBridge.handleMusicBroadcast(meta, null);
        assertNull(MediaNoticeHub.stateFor(pkg));

        MediaNoticeHub.onRemoteMetadata(pkg, "real", "artist", 30000, null);
        MediaNoticeHub.onRemotePlaybackState(pkg, true, 4000);
        KitKatRemoteMediaBridge.handleMusicBroadcast(meta, null);
        KitKatRemoteMediaBridge.handleMusicBroadcast(meta, pkg);
        KitKatRemoteMediaBridge.handleMusicBroadcast(new Intent("com.android.music.playbackcomplete")
                .putExtra("package", pkg), null);
        MediaNoticeHub.State state = MediaNoticeHub.stateFor(pkg);
        assertEquals("real", state.title);
        assertTrue(state.playing);
        assertEquals(4000L, state.positionMs);
    }

    @Test
    public void legacyHintsOnlyFillGapsForMatchingNotification() {
        String pkg = "test.player";
        MediaNoticeHub.onPosted(new android.service.notification.StatusBarNotification(
                pkg, pkg, 1, null, 10001, 1, 0, media("track", "", true, false),
                android.os.Process.myUserHandle(), 123L));
        long postedAt = MediaNoticeHub.stateFor(pkg).postedAt;
        Intent meta = new Intent("com.android.music.metachanged")
                .putExtra("package", pkg).putExtra("track", "other")
                .putExtra("artist", "artist").putExtra("duration", 90000L)
                .putExtra("playing", false).putExtra("position", 7000L);
        KitKatRemoteMediaBridge.handleMusicBroadcast(meta, null);
        assertEquals("", MediaNoticeHub.stateFor(pkg).artist);
        meta.putExtra("track", "track");
        KitKatRemoteMediaBridge.handleMusicBroadcast(meta, null);
        MediaNoticeHub.State state = MediaNoticeHub.stateFor(pkg);
        assertEquals("artist", state.artist);
        assertEquals(90000L, state.durationMs);
        assertEquals(0L, state.positionMs);
        assertEquals(postedAt, state.postedAt);
        assertTrue(state.playing);
        assertFalse(state.playingAuthoritative);
    }

    @Test
    public void identifiedMusicBroadcastUsesFrameworkSender() {
        Intent meta = new Intent("com.android.music.metachanged");
        meta.putExtra("package", "different.player");
        meta.putExtra("track", "海阔天空");
        meta.putExtra("artist", "Beyond");
        meta.putExtra("playing", true);
        meta.putExtra("duration", 326000L);
        KitKatRemoteMediaBridge.handleMusicBroadcast(meta, "cn.kuwo.kwmusiccar");
        assertNull(MediaNoticeHub.stateFor("different.player"));

        MediaNoticeHub.State st = MediaNoticeHub.stateFor("cn.kuwo.kwmusiccar");
        assertNotNull(st);
        assertEquals("海阔天空", st.title);
        assertEquals("Beyond", st.artist);
        assertEquals(326000L, st.durationMs);
        assertTrue(st.playing);
        assertTrue(st.playingAuthoritative);

        Intent paused = new Intent("com.android.music.playstatechanged");
        paused.putExtra("package", "cn.kuwo.kwmusiccar");
        paused.putExtra("playing", false);
        KitKatRemoteMediaBridge.handleMusicBroadcast(paused, "cn.kuwo.kwmusiccar");

        MediaNoticeHub.State after = MediaNoticeHub.stateFor("cn.kuwo.kwmusiccar");
        assertNotNull(after);
        assertFalse(after.playing);
    }
}
