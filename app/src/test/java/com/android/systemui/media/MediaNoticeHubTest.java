package com.android.systemui.media;

import android.app.Notification;
import android.os.Bundle;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/** The 4.4 media card reads third-party players from their notifications; this pins that parsing. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class MediaNoticeHubTest {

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
}
