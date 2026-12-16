package com.android.systemui.softsettings;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Looper;

import com.android.systemui.perf.DiskCacheStore;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class OnlineGalleryOptimizationTest {

    private DiskCacheStore diskStore;

    @Before
    public void setUp() {
        Context ctx = RuntimeEnvironment.getApplication();
        File dir = new File(ctx.getCacheDir(), "test_online_gallery_" + System.nanoTime());
        diskStore = new DiskCacheStore(dir, DiskCacheStore.MAX_FILE_BYTES, DiskCacheStore.MAX_TOTAL_BYTES);
    }

    @After
    public void tearDown() {
        OnlineGallery.resetForTest(null, null);
    }

    @Test
    public void failedThumbTaskReleasesWaitersAndAllowsRetry() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        byte[] png = createSamplePngBytes(100, 80);
        OnlineGallery.resetForTest(diskStore, (url, maxBytes) -> {
            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("test failure");
            return new OnlineGallery.HttpResult(true, png, null);
        });
        for (int i = 0; i < 2; i++) {
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Bitmap> result = new AtomicReference<>();
            OnlineGallery.loadThumb("https://example.invalid/retry.jpg", bmp -> {
                result.set(bmp);
                done.countDown();
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (done.getCount() > 0 && System.nanoTime() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                Thread.sleep(10);
            }
            assertEquals(0, done.getCount());
            assertEquals(i == 1, result.get() != null);
        }
        assertEquals(2, attempts.get());
    }

    @Test
    public void concurrentThumbRequestsDeduplicateAndHitMemoryLru() throws Exception {
        final byte[] pngBytes = createSamplePngBytes(640, 240);
        final AtomicInteger networkCalls = new AtomicInteger(0);
        final CountDownLatch fetchEntered = new CountDownLatch(1);
        final CountDownLatch releaseFetch = new CountDownLatch(1);

        OnlineGallery.resetForTest(diskStore, new OnlineGallery.ByteFetcher() {
            @Override
            public OnlineGallery.HttpResult fetch(String url, int maxBytes) {
                networkCalls.incrementAndGet();
                fetchEntered.countDown();
                try {
                    releaseFetch.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                return new OnlineGallery.HttpResult(true, pngBytes, null);
            }
        });

        final CountDownLatch callbacks = new CountDownLatch(3);
        final AtomicInteger nonNullBitmaps = new AtomicInteger(0);
        OnlineGallery.ThumbCallback cb = new OnlineGallery.ThumbCallback() {
            @Override
            public void onBitmap(Bitmap bitmap) {
                if (bitmap != null) {
                    nonNullBitmaps.incrementAndGet();
                }
                callbacks.countDown();
            }
        };

        String url = "https://example.invalid/wall-1.jpg";
        OnlineGallery.loadThumb(url, cb);
        assertTrue(fetchEntered.await(2, TimeUnit.SECONDS));
        // Issue two more concurrent requests for the exact same URL while first is in-flight
        OnlineGallery.loadThumb(url, cb);
        OnlineGallery.loadThumb(url, cb);
        releaseFetch.countDown();

        long deadline = System.currentTimeMillis() + 3000L;
        while (callbacks.getCount() > 0 && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(20L);
        }
        assertEquals("Three concurrent requests for same URL must trigger only 1 fetch",
                1, networkCalls.get());
        assertEquals(3, nonNullBitmaps.get());
        assertNotNull("Decoded thumbnail must be cached in 8 MB memory LRU",
                OnlineGallery.getCachedThumbForTest(url));

        // Subsequent request hits memory LRU directly with zero additional network fetch
        final AtomicInteger cacheHitCount = new AtomicInteger(0);
        OnlineGallery.loadThumb(url, new OnlineGallery.ThumbCallback() {
            @Override
            public void onBitmap(Bitmap bitmap) {
                if (bitmap != null) cacheHitCount.incrementAndGet();
            }
        });
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, cacheHitCount.get());
        assertEquals(1, networkCalls.get());
    }

    @Test
    public void listFailureAlwaysCompletesLoadingState() throws Exception {
        OnlineGallery.resetForTest(diskStore, (url, maxBytes) -> {
            throw new IllegalStateException("test failure");
        });
        AtomicReference<List<OnlineGallery.GalleryItem>> result = new AtomicReference<>();
        OnlineGallery.fetchList("https://example.invalid", "recommend", "",
                (items, status) -> result.set(items));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (result.get() == null && System.nanoTime() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(10);
        }
        assertNotNull(result.get());
        assertTrue(result.get().isEmpty());
    }

    @Test
    public void listResponseUses5MinuteMemoryCache() throws Exception {
        final AtomicInteger fetchCount = new AtomicInteger(0);
        final byte[] json = ("{\"items\":[{\"id\":\"w1\",\"thumb\":\"https://x/t.jpg\","
                + "\"url\":\"https://x/f.jpg\",\"title\":\"Test\"}]}").getBytes("UTF-8");

        OnlineGallery.resetForTest(diskStore, new OnlineGallery.ByteFetcher() {
            @Override
            public OnlineGallery.HttpResult fetch(String url, int maxBytes) {
                fetchCount.incrementAndGet();
                return new OnlineGallery.HttpResult(true, json, null);
            }
        });

        final AtomicReference<List<OnlineGallery.GalleryItem>> first =
                new AtomicReference<List<OnlineGallery.GalleryItem>>();
        OnlineGallery.fetchList("https://gallery.invalid", "recommend", "",
                new OnlineGallery.ListCallback() {
                    @Override
                    public void onResult(List<OnlineGallery.GalleryItem> items, String statusMessage) {
                        first.set(items);
                    }
                });
        long deadline = System.currentTimeMillis() + 3000L;
        while (first.get() == null && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(20L);
        }
        assertNotNull(first.get());
        assertEquals(1, first.get().size());
        assertEquals(1, fetchCount.get());

        // Second call within 5 minutes serves from memory cache without network call
        final AtomicReference<List<OnlineGallery.GalleryItem>> second =
                new AtomicReference<List<OnlineGallery.GalleryItem>>();
        OnlineGallery.fetchList("https://gallery.invalid", "recommend", "",
                new OnlineGallery.ListCallback() {
                    @Override
                    public void onResult(List<OnlineGallery.GalleryItem> items, String statusMessage) {
                        second.set(items);
                    }
                });
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNotNull(second.get());
        assertEquals(1, second.get().size());
        assertEquals(1, fetchCount.get());
    }

    @Test
    public void thumbDecoderConfigConstantsMatch320x120AndConcurrency2() {
        assertEquals(320, OnlineGallery.THUMB_TARGET_W);
        assertEquals(120, OnlineGallery.THUMB_TARGET_H);
        assertEquals(2, OnlineGallery.MAX_CONCURRENCY);
        assertEquals(5_000, OnlineGallery.HTTP_CONNECT_TIMEOUT_MS);
        assertEquals(8_000, OnlineGallery.HTTP_READ_TIMEOUT_MS);
        assertEquals(1, OnlineGallery.MAX_HTTP_RETRIES);
        assertEquals(8 * 1024 * 1024, OnlineGallery.MEM_LRU_BYTES);
    }

    @Test
    public void updateManifestEnforcesHttpsAndParsesOptionalSha256() {
        String sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        // Reject cleartext http:// update URLs
        org.junit.Assert.assertNull(OnlineGallery.parseUpdateJson(
                "{\"version\":\"1.0.0\",\"url\":\"http://evil.example/app.apk\",\"size\":100}"));
        // Reject malformed sha256
        org.junit.Assert.assertNull(OnlineGallery.parseUpdateJson(
                "{\"version\":\"1.0.0\",\"url\":\"https://ok.example/app.apk\",\"sha256\":\"short\"}"));
        // Accept https:// with valid sha256
        OnlineGallery.UpdateInfo ok = OnlineGallery.parseUpdateJson(
                "{\"version\":\"1.0.0\",\"url\":\"https://ok.example/app.apk\",\"size\":100,\"sha256\":\""
                        + sha.toUpperCase() + "\"}");
        assertNotNull(ok);
        assertEquals(sha, ok.sha256);

        // GitHub release rejects http:// asset URL and parses digest:"sha256:..."
        String httpRelease = "{\"tag_name\":\"v2.0.0\",\"assets\":[{\"name\":\"CarDeck-v2.0.0-full-release.apk\","
                + "\"browser_download_url\":\"http://example.com/a.apk\",\"size\":10}]}";
        org.junit.Assert.assertNull(OnlineGallery.parseGithubRelease(httpRelease, "1.0.0", "full"));

        String httpsRelease = "{\"tag_name\":\"v2.0.0\",\"body\":\"notes\",\"assets\":[{"
                + "\"name\":\"CarDeck-v2.0.0-full-release.apk\","
                + "\"browser_download_url\":\"https://example.com/a.apk\","
                + "\"digest\":\"sha256:" + sha + "\",\"size\":10}]}";
        OnlineGallery.UpdateInfo gh = OnlineGallery.parseGithubRelease(httpsRelease, "1.0.0", "full");
        assertNotNull(gh);
        assertEquals(sha, gh.sha256);
    }

    private static byte[] createSamplePngBytes(int w, int h) {
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
        bmp.recycle();
        return out.toByteArray();
    }
}
