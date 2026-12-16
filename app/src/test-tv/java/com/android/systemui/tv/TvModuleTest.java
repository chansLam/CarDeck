package com.android.systemui.tv;

import android.content.Context;

import com.android.systemui.car.CarApp;
import com.android.systemui.car.DesktopApps;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TvModuleTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
    }

    @Test
    public void stoppedProxyCannotBeRevivedByLatePlaybackWork() throws Exception {
        TvStreamProxy proxy = new TvStreamProxy(context);
        String url = "https://example.org/a.m3u8";
        String wrapped = proxy.wrapUrl(url, "", "");
        assertTrue(wrapped.startsWith("http://127.0.0.1:"));
        java.net.Socket peer = new java.net.Socket("127.0.0.1", new java.net.URL(wrapped).getPort());
        try {
            peer.setSoTimeout(2000);
            proxy.stop();
            proxy.stop();
            assertEquals(url, proxy.wrapUrl(url, "", ""));
            try {
                assertEquals(-1, peer.getInputStream().read());
            } catch (java.net.SocketException reset) {
                // An unaccepted connection may be reset when the listener closes.
            }
        } finally {
            peer.close();
            proxy.stop();
        }
    }

    @Test
    public void tvM3uParserProxyAndDesktopTileWork() {
        // 1. M3U parsing, deduplication into multi-line failover, IPv6 filtering & HK/MO/TW classification
        String sampleM3u = "#EXTM3U\n"
                + "#EXTINF:-1 group-title=\"更新时间\",2026-08-27 14:06:22\n"
                + "http://1.2.3.4/dummy.m3u8\n"
                + "#EXTINF:-1 tvg-name=\"CCTV-1\" group-title=\"央视频道\",CCTV-1\n"
                + "http://63.141.230.178:82/gslb/zbdq5.m3u8?id=cctv1hd\n"
                + "#EXTINF:-1 tvg-name=\"CCTV1\" group-title=\"央视频道\",CCTV1 高清\n"
                + "http://38.75.136.137:98/gslb/dsdqbv/cctv1hd.m3u8\n"
                + "#EXTINF:-1 group-title=\"央视频道\",CCTV1 IPv6\n"
                + "http://[2409:8087::1]/cctv1.m3u8\n"
                + "#EXTINF:-1 group-title=\"卫视频道\" http-user-agent=\"aliplayer\",浙江卫视\n"
                + "https://ali-m-l.cztv.com/channels/lantian/channel001/1080p.m3u8\n"
                + "#EXTINF:-1 group-title=\"港澳台频道\",TVB翡翠台\n"
                + "http://r.jdshipin.com/62WM7$主线\n"
                + "#EXTINF:-1 group-title=\"台湾\",中天新闻\n"
                + "https://live.example.tw/cti/index.m3u8\n";
        List<TvM3uParser.Channel> channels = TvM3uParser.parse(sampleM3u, null);
        // Metadata timestamp & IPv6-only entry skipped; CCTV-1 + CCTV1 高清 merged into 1 channel with 2 sources
        assertEquals(4, channels.size());
        assertEquals(TvM3uParser.CAT_CCTV, channels.get(0).category);
        assertEquals(2, channels.get(0).sources.size());
        assertEquals(TvM3uParser.CAT_SATELLITE, channels.get(1).category);
        assertEquals("aliplayer", channels.get(1).sources.get(0).userAgent);
        assertEquals(TvM3uParser.CAT_HKMOTW, channels.get(2).category);
        assertEquals("http://r.jdshipin.com/62WM7", channels.get(2).primaryUrl());
        assertEquals(TvM3uParser.CAT_HKMOTW, channels.get(3).category);

        // 2. TXT format parsing
        String sampleTxt = "港澳台,#genre#\n凤凰中文,http://a.example.com/1.m3u8#http://b.example.com/2.m3u8\n";
        List<TvM3uParser.Channel> txtCh = TvM3uParser.parse(sampleTxt, null);
        assertEquals(1, txtCh.size());
        assertEquals(TvM3uParser.CAT_HKMOTW, txtCh.get(0).category);
        assertEquals(2, txtCh.get(0).sources.size());

        // 3. TvStreamProxy API 19 HTTP/HTTPS TLS routing, .m3u8 hint, BOM sniffing & manifest rewriting
        assertTrue(TvStreamProxy.needsProxy("https://a.com/live.m3u8", "", "", 19));
        // On API 19, plain http:// is ALSO proxied to safely catch 302 HTTP->HTTPS redirects & HTTPS segments
        assertTrue(TvStreamProxy.needsProxy("http://a.com/live.m3u8", "", "", 19));
        // On API >= 24, https:// still proxies (modern bundled CA roots), while plain http:// without custom headers stays direct
        assertTrue(TvStreamProxy.needsProxy("https://a.com/live.m3u8", "", "", 30));
        assertFalse(TvStreamProxy.needsProxy("http://a.com/live.m3u8", "", "", 30));
        assertTrue(TvStreamProxy.needsProxy("http://a.com/live.m3u8", "aliplayer", "", 30));
        // Never double-wrap an already proxied loopback URL
        assertFalse(TvStreamProxy.needsProxy("http://127.0.0.1:18080/stream.m3u8?u=x", "", "", 19));

        String hls = "#EXTM3U\n"
                + "#EXT-X-MAP:URI=\"init.mp4\"\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n"
                + "sub/variant.m3u8\n"
                + "http://edge.example.com/seg001.ts\n";
        String rewritten = TvStreamProxy.rewriteM3u8Manifest(
                hls, "https://cdn.example.com/live/playlist.m3u8", 18080, "aliplayer", "");
        assertTrue(rewritten.contains("http://127.0.0.1:18080/stream.m3u8?u=https%3A%2F%2Fcdn.example.com%2Flive%2Fsub%2Fvariant.m3u8"));
        assertTrue(rewritten.contains("http://127.0.0.1:18080/stream?u=http%3A%2F%2Fedge.example.com%2Fseg001.ts"));
        assertTrue(rewritten.contains("URI=\"http://127.0.0.1:18080/stream?u=https%3A%2F%2Fcdn.example.com%2Flive%2Fkey.bin"));
        assertTrue(rewritten.contains("URI=\"http://127.0.0.1:18080/stream?u=https%3A%2F%2Fcdn.example.com%2Flive%2Finit.mp4"));
        assertTrue(TvStreamProxy.looksLikeM3u8Prefix(
                new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '#', 'E', 'X', 'T', 'M', '3', 'U'}, 10));
        assertFalse(TvStreamProxy.looksLikeM3u8Prefix(
                new byte[]{0x47, 0x40, 0x00, 0x10, 0x00, 0x00, 0x00, 0x00}, 8));
        // API 19 handoff must stay on the .m3u8 HLS path: NuPlayer's LiveSession cannot play a
        // stitched raw MPEG-TS (it never leaves UNPREPARED), so the removed /live.ts route must
        // not come back.
        assertTrue(TvStreamProxy.buildProxyUrl(9, "http://a.example/x.m3u8", "", "")
                .startsWith("http://127.0.0.1:9/stream.m3u8?u="));
        assertEquals("http://h/live/gdzj/segment_1.ts",
                TvStreamProxy.mediaSegmentUrls(
                        "#EXTM3U\n#EXTINF:10,\ngdzj/segment_1.ts\n",
                        "http://h/live/gdzj.m3u8").get(0));
        assertEquals("http://h/low.m3u8", TvStreamProxy.pickLowestVariant(
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000\nhigh.m3u8\n"
                        + "#EXT-X-STREAM-INF:BANDWIDTH=400000\nlow.m3u8\n",
                "http://h/master.m3u8"));
        // API 19 master playlists collapse to the lowest rendition so the device never picks a
        // bitrate whose IDR/P frames exceed KitKat's 64 KB codec input buffer.
        String master = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=6000000\nhigh.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=300000\nlow.m3u8\n";
        String lowestOnly = TvStreamProxy.rewriteM3u8Manifest(
                master, "http://h/master.m3u8", 18080, "", "", true);
        // The kept variant must stay paired with its #EXT-X-STREAM-INF: a bare URI is parsed by
        // KitKat's M3UParser as a media item without #EXTINF (ERROR_MALFORMED).
        assertEquals(1, lowestOnly.split("#EXT-X-STREAM-INF", -1).length - 1);
        assertTrue(lowestOnly.contains("#EXT-X-STREAM-INF:BANDWIDTH=300000\nhttp://127.0.0.1:18080/stream.m3u8?u=http%3A%2F%2Fh%2Flow.m3u8\n"));
        assertFalse(lowestOnly.contains("high.m3u8"));
        assertTrue(lowestOnly.startsWith("#EXTM3U\n"));
        // Alternate-rendition groups referenced by the kept variant survive (URIs proxied).
        String grouped = TvStreamProxy.rewriteM3u8Manifest(
                "#EXTM3U\n"
                        + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"a\",URI=\"audio.m3u8\"\n"
                        + "#EXT-X-STREAM-INF:BANDWIDTH=900000,AUDIO=\"aud\"\nmid.m3u8\n"
                        + "#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=10000,URI=\"iframe.m3u8\"\n"
                        + "#EXT-X-STREAM-INF:BANDWIDTH=200000,AUDIO=\"aud\"\nlow.m3u8\n",
                "http://h/master.m3u8", 18080, "", "", true);
        assertTrue(grouped.contains("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"a\",URI=\"http://127.0.0.1:18080/stream.m3u8?u=http%3A%2F%2Fh%2Faudio.m3u8\""));
        assertTrue(grouped.contains("#EXT-X-STREAM-INF:BANDWIDTH=200000,AUDIO=\"aud\"\nhttp://127.0.0.1:18080/stream.m3u8?u=http%3A%2F%2Fh%2Flow.m3u8\n"));
        assertFalse(grouped.contains("mid.m3u8"));
        assertFalse(grouped.contains("iframe"));
        assertTrue(TvStreamProxy.rewriteM3u8Manifest(
                master, "http://h/master.m3u8", 18080, "", "", false).contains("#EXT-X-STREAM-INF"));

        // 4. Repository favorites & desktop tile exposure
        TvSourceRepository repo = new TvSourceRepository(context);
        assertTrue(repo.toggleFavorite("TVB翡翠台"));
        assertTrue(repo.isFavorite("tvb 翡翠台"));
        assertFalse(repo.toggleFavorite("TVB翡翠台"));
        assertTrue(TvSourceRepository.PRESETS.size() >= 5);

        List<CarApp> desktopTiles = DesktopApps.load(context);
        boolean foundTv = false;
        for (CarApp app : desktopTiles) {
            if ("act:cardeck_tv".equals(app.id) && "电视直播".equals(app.label)) {
                foundTv = true;
                break;
            }
        }
        assertTrue("DesktopApps must expose 电视直播 tile", foundTv);
    }
}
