package com.android.systemui.launcher.home;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;

import com.android.systemui.media.MediaNoticeHub;
import com.android.systemui.ui.CarDeckSettings;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowAudioManager;
import org.robolectric.shadows.ShadowPackageManager;

import java.time.Duration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Regression tests for the two reported media-card bugs:
 * 1. Playing 酷我音乐 showed QQ音乐's album cover / metadata (both in "跟随系统" and pinned modes).
 * 2. Tapping the Play button did not display playing state (overwritten by OEM poll or lost on
 *    Binder-thread notification callbacks).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class MediaCardArbitrationTest {

    private static final String KUWO_PKG = "cn.kuwo.kwmusiccar";
    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        MediaNoticeHub.resetForTest();
        Settings.System.putString(context.getContentResolver(), CarDeckSettings.KEY_MEDIA_APP, "");
        registerApp(KUWO_PKG, "酷我音乐");
    }

    private void registerApp(String pkg, String label) {
        ShadowPackageManager spm = Shadows.shadowOf(context.getPackageManager());
        PackageInfo pi = new PackageInfo();
        pi.packageName = pkg;
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = pkg;
        ai.nonLocalizedLabel = label;
        pi.applicationInfo = ai;
        spm.installPackage(pi);
    }

    private static MediaSource.Snapshot qqSnapshot(String title, String artist, boolean playing, Bitmap art) {
        MediaSource.Snapshot s = new MediaSource.Snapshot();
        s.origin = MediaSource.ORIGIN_WT_MUSIC;
        s.title = title;
        s.artist = artist;
        s.playing = playing;
        s.art = art;
        s.durationMs = 240000L;
        s.positionMs = 30000L;
        s.sampledAt = SystemClock.elapsedRealtime();
        return s;
    }

    @Test
    public void followSystemShowsPlayingKuwoInsteadOfPausedQqMusicAlbum() {
        Bitmap qqArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);
        Bitmap kuwoArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);

        MediaNoticeHub.onRemoteMetadata(KUWO_PKG, "青花瓷", "周杰伦", 239000L, kuwoArt);
        MediaNoticeHub.onRemotePlaybackState(KUWO_PKG, true, 12000L);

        WidgetsPage page = new WidgetsPage(context, true);
        page.applyMediaForTest(qqSnapshot("QQ旧专辑歌曲", "QQ歌手", false, qqArt));

        assertEquals("酷我音乐", page.getMediaAppNameForTest());
        assertEquals("青花瓷", page.getMediaTitleForTest());
        assertEquals("周杰伦", page.getMediaArtistForTest());
        assertSame("Cover art must be Kuwo's album, not QQ Music's",
                kuwoArt, page.getMediaCoverArtForTest());
        assertTrue("Play button must show playing (PAUSE glyph)",
                page.isMediaShowingPlayingForTest());
    }

    @Test
    public void pinnedKuwoWithoutNoticeNeverLeaksQqMusicAlbumOrTrack() {
        Settings.System.putString(context.getContentResolver(),
                CarDeckSettings.KEY_MEDIA_APP, KUWO_PKG);
        Bitmap qqArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);

        WidgetsPage page = new WidgetsPage(context, true);
        page.applyMediaForTest(qqSnapshot("QQ音乐歌曲", "QQ歌手", false, qqArt));

        assertEquals("酷我音乐", page.getMediaAppNameForTest());
        assertEquals("暂无播放", page.getMediaTitleForTest());
        assertNull("Pinned Kuwo card must never leak QQ Music album cover",
                page.getMediaCoverArtForTest());
        assertFalse(page.isMediaShowingPlayingForTest());
    }

    @Test
    public void pausedKuwoHoldingRemoteControlDoesNotSnapBackToQqMusicAlbum() {
        Bitmap qqArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);
        Bitmap kuwoArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);

        MediaNoticeHub.onRemoteMetadata(KUWO_PKG, "稻香", "周杰伦", 223000L, kuwoArt);
        MediaNoticeHub.onRemotePlaybackState(KUWO_PKG, false, 45000L);

        WidgetsPage page = new WidgetsPage(context, true);
        page.applyMediaForTest(qqSnapshot("QQ旧歌", "QQ歌手", false, qqArt));

        assertEquals("酷我音乐", page.getMediaAppNameForTest());
        assertEquals("稻香", page.getMediaTitleForTest());
        assertSame(kuwoArt, page.getMediaCoverArtForTest());
        assertFalse(page.isMediaShowingPlayingForTest());
    }

    @Test
    public void followSystemShowsQqMusicWhenQqMusicIsActivelyPlaying() {
        Bitmap qqArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);
        Bitmap kuwoArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);

        MediaNoticeHub.onRemoteMetadata(KUWO_PKG, "酷我暂停歌", "歌手", 200000L, kuwoArt);
        MediaNoticeHub.onRemotePlaybackState(KUWO_PKG, false, 0L);

        WidgetsPage page = new WidgetsPage(context, true);
        page.applyMediaForTest(qqSnapshot("QQ正在播", "周杰伦", true, qqArt));

        assertEquals("QQ音乐", page.getMediaAppNameForTest());
        assertEquals("QQ正在播", page.getMediaTitleForTest());
        assertSame(qqArt, page.getMediaCoverArtForTest());
        assertTrue(page.isMediaShowingPlayingForTest());
    }

    @Test
    public void tappingPlayShowsPlayingImmediatelyAndSurvivesStaleOemPoll() {
        Settings.System.putString(context.getContentResolver(),
                CarDeckSettings.KEY_MEDIA_APP, KUWO_PKG);
        Bitmap qqArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);
        MediaSource.Snapshot pausedQq = qqSnapshot("QQ旧歌", "QQ歌手", false, qqArt);

        WidgetsPage page = new WidgetsPage(context, true);
        page.applyMediaForTest(pausedQq);
        assertFalse(page.isMediaShowingPlayingForTest());

        // Tap Play button on the media card.
        page.getMediaPlayButtonForTest().performClick();
        assertTrue("Play button must flip to playing state immediately on tap",
                page.isMediaShowingPlayingForTest());

        // Simulate MediaSource 1-second poll arriving with paused QQ Music before Kuwo responds.
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(800));
        page.applyMediaForTest(pausedQq);
        assertTrue("Stale paused OEM poll must not overwrite optimistic playing state",
                page.isMediaShowingPlayingForTest());

        // Now Kuwo starts producing audio (detected via AudioManager.isMusicActive fallback).
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        ShadowAudioManager sam = Shadows.shadowOf(am);
        sam.setIsMusicActive(true);

        // Even after the optimistic hold window expires, card remains in playing state.
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2500));
        page.applyMediaForTest(pausedQq);
        assertTrue("Active third-party audio must keep card play button in playing state",
                page.isMediaShowingPlayingForTest());
    }

    @Test
    public void tappingPlayOnOemTrackUpdatesPlayButtonImmediately() {
        Bitmap qqArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);
        MediaSource.Snapshot pausedQq = qqSnapshot("晴天", "周杰伦", false, qqArt);

        WidgetsPage page = new WidgetsPage(context, true);
        page.applyMediaForTest(pausedQq);
        assertFalse(page.isMediaShowingPlayingForTest());

        page.getMediaPlayButtonForTest().performClick();
        assertTrue("OEM play tap must show playing state immediately without waiting for Binder poll",
                page.isMediaShowingPlayingForTest());

        // Reconciles cleanly when real playback starts.
        page.applyMediaForTest(qqSnapshot("晴天", "周杰伦", true, qqArt));
        assertTrue(page.isMediaShowingPlayingForTest());
    }

    @Test
    public void defaultKuwoSwitchesDisplayAndControlsToQqMusicWhenQqPlays() {
        Settings.System.putString(context.getContentResolver(),
                CarDeckSettings.KEY_MEDIA_APP, KUWO_PKG);
        Bitmap qqArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);
        Bitmap kuwoArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);

        WidgetsPage page = new WidgetsPage(context, true);

        // Cold idle: QQ Music is paused from yesterday, nothing played yet -> default Kuwo wins.
        page.applyMediaForTest(qqSnapshot("QQ旧歌", "QQ歌手", false, qqArt));
        assertEquals("酷我音乐", page.getMediaAppNameForTest());
        assertTrue(page.isActiveThirdPartyShowingForTest());
        assertEquals(KUWO_PKG, page.getActiveThirdPartyPkgForTest());
        assertNull(page.getMediaCoverArtForTest());

        // Now QQ Music starts playing -> card immediately switches display AND controls to QQ Music.
        page.applyMediaForTest(qqSnapshot("告白气球", "周杰伦", true, qqArt));
        assertEquals("QQ音乐", page.getMediaAppNameForTest());
        assertEquals("告白气球", page.getMediaTitleForTest());
        assertSame(qqArt, page.getMediaCoverArtForTest());
        assertTrue(page.isMediaShowingPlayingForTest());
        assertFalse("Controls must route to OEM QQ Music, not Kuwo",
                page.isActiveThirdPartyShowingForTest());

        // Pausing QQ Music keeps the card on QQ Music so Play/Prev/Next continue controlling it.
        page.applyMediaForTest(qqSnapshot("告白气球", "周杰伦", false, qqArt));
        assertEquals("QQ音乐", page.getMediaAppNameForTest());
        assertEquals("告白气球", page.getMediaTitleForTest());
        assertFalse(page.isMediaShowingPlayingForTest());
        assertFalse(page.isActiveThirdPartyShowingForTest());

        // Now Kuwo starts playing -> card immediately switches display AND controls back to Kuwo.
        MediaNoticeHub.onRemoteMetadata(KUWO_PKG, "兰亭序", "周杰伦", 253000L, kuwoArt);
        MediaNoticeHub.onRemotePlaybackState(KUWO_PKG, true, 5000L);
        page.applyMediaForTest(qqSnapshot("告白气球", "周杰伦", false, qqArt));
        assertEquals("酷我音乐", page.getMediaAppNameForTest());
        assertEquals("兰亭序", page.getMediaTitleForTest());
        assertSame(kuwoArt, page.getMediaCoverArtForTest());
        assertTrue(page.isMediaShowingPlayingForTest());
        assertTrue(page.isActiveThirdPartyShowingForTest());
        assertEquals(KUWO_PKG, page.getActiveThirdPartyPkgForTest());
    }

    @Test
    public void defaultKuwoSwitchesDisplayAndControlsToAnotherPlayingThirdPartyApp() {
        String kugouPkg = "com.kugou.android";
        registerApp(kugouPkg, "酷狗音乐");
        Settings.System.putString(context.getContentResolver(),
                CarDeckSettings.KEY_MEDIA_APP, KUWO_PKG);
        Bitmap kugouArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);

        MediaNoticeHub.onRemoteMetadata(kugouPkg, "平凡之路", "朴树", 301000L, kugouArt);
        MediaNoticeHub.onRemotePlaybackState(kugouPkg, true, 10000L);

        WidgetsPage page = new WidgetsPage(context, true);
        page.applyMediaForTest(null);

        assertEquals("酷狗音乐", page.getMediaAppNameForTest());
        assertEquals("平凡之路", page.getMediaTitleForTest());
        assertSame(kugouArt, page.getMediaCoverArtForTest());
        assertTrue(page.isMediaShowingPlayingForTest());
        assertTrue(page.isActiveThirdPartyShowingForTest());
        assertEquals(kugouPkg, page.getActiveThirdPartyPkgForTest());
    }

    @Test
    public void shadeRequestsFreshSampleEvenWhenLastStateWasAlreadySent() {
        WidgetsPage page = new WidgetsPage(context, false);
        MediaNoticeHub.onRemoteMetadata(KUWO_PKG, "Song", "Artist", 60000L, null);
        MediaNoticeHub.onRemotePlaybackState(KUWO_PKG, true, 15000L);
        org.robolectric.util.ReflectionHelpers.callInstanceMethod(page, "startNoticeChannel");
        try {
            android.content.BroadcastReceiver control = org.robolectric.util.ReflectionHelpers
                    .getField(page, "mMediaControlReceiver");
            org.robolectric.shadows.ShadowApplication app =
                    Shadows.shadowOf((android.app.Application) context);
            int before = app.getBroadcastIntents().size();
            android.content.Intent request = new android.content.Intent(
                    com.android.systemui.CarDeckActions.ACTION_MEDIA_STATE_REQUEST);
            control.onReceive(context, request);
            assertEquals(before + 1, app.getBroadcastIntents().size());
            SystemClock.sleep(3000L);
            control.onReceive(context, request);
            android.content.Intent latest = app.getBroadcastIntents().get(before + 1);
            assertEquals(com.android.systemui.CarDeckActions.ACTION_MEDIA_STATE_SYNC, latest.getAction());
            assertEquals(context.getPackageName(), latest.getPackage());
            assertEquals(18000L, latest.getLongExtra(
                    com.android.systemui.CarDeckActions.EXTRA_MEDIA_POS, -1L));
        } finally {
            page.onDetachedFromWindow();
        }
    }

    @Test
    public void progressFreezesOnPauseAndStopsAtTrackEnd() {
        com.android.systemui.media.MediaStateHub.update("track", "", 5000, 7000, true, null);
        com.android.systemui.media.MediaStateHub.State playing =
                com.android.systemui.media.MediaStateHub.current();
        long now = SystemClock.elapsedRealtime();
        assertEquals(6000L, playing.positionAt(now + 1000));
        assertEquals(7000L, playing.positionAt(now + 5000));
        com.android.systemui.media.MediaStateHub.update("track", "", 2000, 7000, false, null);
        assertEquals(2000L, com.android.systemui.media.MediaStateHub.current().positionAt(now + 5000));
    }

    @Test
    public void widgetsPageBroadcastsCrossProcessMediaStateAndDeduplicates() {
        // Non-preview WidgetsPage publishes cross-process sync broadcasts for SystemUI shade.
        WidgetsPage page = new WidgetsPage(context, false);
        org.robolectric.shadows.ShadowApplication app =
                Shadows.shadowOf((android.app.Application) context);
        int beforeCount = app.getBroadcastIntents().size();

        Bitmap kuwoArt = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);
        MediaNoticeHub.onRemoteMetadata(KUWO_PKG, "七里香", "周杰伦", 299000L, kuwoArt);
        MediaNoticeHub.onRemotePlaybackState(KUWO_PKG, true, 15000L);

        page.applyMediaForTest(null);
        int afterFirst = app.getBroadcastIntents().size();
        assertTrue("Expected ACTION_MEDIA_STATE_SYNC broadcast", afterFirst > beforeCount);
        android.content.Intent sync = app.getBroadcastIntents().get(afterFirst - 1);
        assertEquals(com.android.systemui.CarDeckActions.ACTION_MEDIA_STATE_SYNC, sync.getAction());
        assertEquals("七里香", sync.getStringExtra(com.android.systemui.CarDeckActions.EXTRA_MEDIA_TITLE));
        assertEquals("周杰伦", sync.getStringExtra(com.android.systemui.CarDeckActions.EXTRA_MEDIA_ARTIST));
        assertEquals(299000L, sync.getLongExtra(com.android.systemui.CarDeckActions.EXTRA_MEDIA_DURATION, 0L));
        assertTrue(sync.getBooleanExtra(com.android.systemui.CarDeckActions.EXTRA_MEDIA_PLAYING, false));

        // Identical second apply must NOT spam duplicate broadcasts.
        page.applyMediaForTest(null);
        assertEquals("Unchanged media state should be deduplicated",
                afterFirst, app.getBroadcastIntents().size());
    }
}
