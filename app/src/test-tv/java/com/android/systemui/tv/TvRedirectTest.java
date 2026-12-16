package com.android.systemui.tv;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TvRedirectTest {
    private final List<Request> sent = new ArrayList<>();

    // A terminal interceptor records every attempted hop without opening sockets.
    private void fetch(String url, String... locations) throws IOException {
        OkHttpClient client = new OkHttpClient.Builder()
                .addInterceptor(new TvStreamProxy.StreamRedirects())
                .addInterceptor(chain -> {
                    Request request = chain.request();
                    int index = sent.size();
                    sent.add(request);
                    Response.Builder reply = new Response.Builder().request(request)
                            .protocol(Protocol.HTTP_1_1).message("test")
                            .body(ResponseBody.create(null, ""));
                    if (index < locations.length) {
                        return reply.code(302).header("Location", locations[index]).build();
                    }
                    return reply.code(200).build();
                }).build();
        Request initial = new Request.Builder().url(url).head()
                .header("User-Agent", "custom").header("Referer", "private")
                .header("Authorization", "private").header("Cookie", "private")
                .header("Range", "bytes=0-50").build();
        try (Response response = client.newCall(initial).execute()) {
            assertEquals(200, response.code());
        }
    }

    @Test public void blocksUnsafeHopsBeforeTheyAreSent() {
        for (String target : new String[]{"http://a.example/x", "https://localhost/x",
                "https://127.0.0.1/x", "file:///x"}) {
            sent.clear();
            try {
                fetch("https://a.example/start", "/first", target);
                fail("Expected blocked redirect");
            } catch (IOException expected) {
                assertEquals("Blocked stream redirect", expected.getMessage());
            }
            assertEquals(2, sent.size());
        }
    }

    @Test public void upgradesPreserveMethodAndRangeButStripPrivateHeaders() throws IOException {
        fetch("http://a.example/start", "/same", "https://a.example/live", "/last");
        assertEquals("private", sent.get(1).header("Referer"));
        for (Request request : sent.subList(2, 4)) {
            assertEquals("HEAD", request.method());
            assertEquals("bytes=0-50", request.header("Range"));
            assertNull(request.header("Referer"));
            assertNull(request.header("Authorization"));
            assertNull(request.header("Cookie"));
            assertNotEquals("custom", request.header("User-Agent"));
        }
    }

    @Test public void crossOriginPlaylistItemsDoNotInheritPrivateHeaders() {
        String manifest = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"https://b.example/key\"\n"
                + "https://a.example:8443/seg.ts\nlocal.ts\n";
        String[] lines = TvStreamProxy.rewriteM3u8Manifest(manifest, "https://a.example/list",
                18080, "custom", "private").split("\n");
        assertFalse(lines[1].contains("private"));
        assertFalse(lines[2].contains("custom"));
        assertTrue(lines[3].contains("&rf=private"));
    }
}
