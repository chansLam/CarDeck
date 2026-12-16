package com.android.systemui.perf;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class HardwareOptPrimitivesTest {

    @Test
    public void cardeckBgPoolUsesBoundedSharedThreadsAndSerialOrdering() throws Exception {
        Executor serial = CarDeckBgPool.newSerialExecutor();
        final List<Integer> order = new ArrayList<Integer>();
        final CountDownLatch latch = new CountDownLatch(4);
        final String[] threadName = new String[1];
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            serial.execute(new Runnable() {
                @Override
                public void run() {
                    threadName[0] = Thread.currentThread().getName();
                    order.add(idx);
                    latch.countDown();
                }
            });
        }
        assertTrue(latch.await(3, TimeUnit.SECONDS));
        assertEquals(4, order.size());
        assertEquals(Integer.valueOf(0), order.get(0));
        assertEquals(Integer.valueOf(3), order.get(3));
        assertTrue("Thread should belong to cardeck-bg pool",
                threadName[0] != null && threadName[0].startsWith("cardeck-bg-"));
    }

    @Test
    public void memoryBudgetMonitorMatchesSpecBudgetsAndTriggersAlert() {
        assertEquals(30, MemoryBudgetMonitor.budgetMb(MemoryBudgetMonitor.MODULE_LAUNCHER));
        assertEquals(20, MemoryBudgetMonitor.budgetMb(MemoryBudgetMonitor.MODULE_SYSTEMUI));
        assertEquals(40, MemoryBudgetMonitor.budgetMb(MemoryBudgetMonitor.MODULE_CARPLAY));
        assertEquals(25, MemoryBudgetMonitor.budgetMb(MemoryBudgetMonitor.MODULE_TV));
        assertEquals(30, MemoryBudgetMonitor.budgetMb(MemoryBudgetMonitor.MODULE_SOFTSETTINGS));

        MemoryBudgetMonitor.Sample ok = MemoryBudgetMonitor.evaluate(
                MemoryBudgetMonitor.MODULE_TV, 20 * 1024);
        assertFalse(ok.exceeded);

        MemoryBudgetMonitor.Sample over = MemoryBudgetMonitor.evaluate(
                MemoryBudgetMonitor.MODULE_TV, 28 * 1024);
        assertTrue(over.exceeded);
        assertTrue(over.formatLogLine().contains("MEM.tv pss=28 limit=25"));
    }

    @Test
    public void wallpaperStreamRoundTripsWithoutRecyclingVisibleBitmap() throws Exception {
        Context ctx = RuntimeEnvironment.getApplication();
        CarDeckTheme.Palette palette = CarDeckTheme.palette(0, true);
        android.graphics.Bitmap image = android.graphics.Bitmap.createBitmap(
                96, 48, android.graphics.Bitmap.Config.RGB_565);
        image.eraseColor(android.graphics.Color.BLUE);
        WarmCache.persistWallpaper(ctx, image, palette, 96, 48, "default", "");
        assertFalse(image.isRecycled());
        WarmCache.loadWallpaperIntoMemory(ctx, palette, 96, 48, "default", "");
        android.graphics.Bitmap cached = WarmCache.takePreloadedWallpaper(
                palette, 96, 48, "default", "");
        org.junit.Assert.assertNotNull(cached);
        assertEquals(96, cached.getWidth());
        assertEquals(48, cached.getHeight());
        assertNull(WarmCache.takePreloadedWallpaper(palette, 96, 48, "default", ""));
    }

    @Test
    public void streamedCacheRejectsPartialAndOversizedWritesWithoutLosingLastEntry() throws Exception {
        Context ctx = RuntimeEnvironment.getApplication();
        File root = new File(ctx.getCacheDir(), "test_stream_" + System.nanoTime());
        DiskCacheStore store = new DiskCacheStore(root, 1024L, 2048L);
        assertNull(store.openEntry("image"));
        assertTrue(store.putStream("image", out -> {
            out.write(new byte[]{9, 8, 7});
            return true;
        }));
        assertFalse(store.putStream("image", out -> {
            out.write(1);
            return false;
        }));
        assertFalse(store.putStream("image", out -> {
            out.write(new byte[1025]);
            return true;
        }));
        try (java.io.InputStream in = store.openEntry("image")) {
            assertEquals(9, in.read());
            assertEquals(8, in.read());
            assertEquals(7, in.read());
            assertEquals(-1, in.read());
        }
        assertEquals(1, root.listFiles().length);
        assertTrue(store.putStream("image", out -> {
            out.write(42);
            return true;
        }));
        assertArrayEquals(new byte[]{42}, store.get("image"));
        assertEquals(1L, store.totalBytes());
    }

    @Test
    public void diskCacheStoreEnforcesMaxFileSizeAndLruTotalCap() throws Exception {
        Context ctx = RuntimeEnvironment.getApplication();
        File root = new File(ctx.getCacheDir(), "test_disk_lru_" + System.nanoTime());
        DiskCacheStore store = new DiskCacheStore(root, 1024L, 2048L);

        // Single file exceeding 1024 bytes is rejected
        byte[] oversized = new byte[1500];
        assertFalse(store.put("too_big", oversized));
        assertNull(store.get("too_big"));

        // Write 3 files of 900 bytes each; oldest must be LRU-evicted to keep total <= 2048 bytes
        byte[] a = new byte[900];
        byte[] b = new byte[900];
        byte[] c = new byte[900];
        a[0] = 1;
        b[0] = 2;
        c[0] = 3;
        assertTrue(store.put("k1", a));
        Thread.sleep(20L);
        assertTrue(store.put("k2", b));
        Thread.sleep(20L);
        assertTrue(store.put("k3", c));

        assertTrue(store.totalBytes() <= 2048L);
        assertNull("Oldest entry should be evicted by LRU", store.get("k1"));
        assertArrayEquals(b, store.get("k2"));
        assertArrayEquals(c, store.get("k3"));
    }

    @Test
    public void idleFrameQueueRunsWorkIncrementallyAndDrains() {
        IdleFrameQueue queue = new IdleFrameQueue(
                new Handler(Looper.getMainLooper()), 4_000_000L, null);
        final AtomicInteger count = new AtomicInteger(0);
        queue.enqueue(new Runnable() {
            @Override
            public void run() {
                count.incrementAndGet();
            }
        });
        queue.enqueue(new Runnable() {
            @Override
            public void run() {
                count.incrementAndGet();
            }
        });
        assertEquals(2, queue.pendingCount());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(2, count.get());
        assertEquals(0, queue.pendingCount());
    }

    @Test
    public void idleProcessExitControllerRespects30sDelayCancelAndGuard() {
        final AtomicInteger preExitRuns = new AtomicInteger(0);
        final AtomicInteger kills = new AtomicInteger(0);
        final boolean[] allowExit = {true};

        IdleProcessExitController ctrl = new IdleProcessExitController(
                null,
                "tv",
                new Handler(Looper.getMainLooper()),
                IdleProcessExitController.DEFAULT_IDLE_EXIT_MS,
                new Runnable() {
                    @Override
                    public void run() {
                        preExitRuns.incrementAndGet();
                    }
                },
                new IdleProcessExitController.ExitGuard() {
                    @Override
                    public boolean canExitNow() {
                        return allowExit[0];
                    }
                },
                new IdleProcessExitController.ProcessTerminator() {
                    @Override
                    public void terminate(Activity activity, String tag) {
                        kills.incrementAndGet();
                    }
                });

        ctrl.onPause();
        assertTrue(ctrl.isScheduled());
        ctrl.cancel();
        assertFalse(ctrl.isScheduled());
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(35, TimeUnit.SECONDS);
        assertEquals(0, kills.get());

        // Guard returns false -> does not kill
        allowExit[0] = false;
        ctrl.onPause();
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(31, TimeUnit.SECONDS);
        assertEquals(0, kills.get());

        // Guard returns true -> runs pre-exit & terminates after 30 s
        allowExit[0] = true;
        ctrl.onPause();
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(31, TimeUnit.SECONDS);
        assertEquals(1, preExitRuns.get());
        assertEquals(1, kills.get());
    }

    @Test
    public void glassSurfaceDegradesWhenVisibleCardsExceedSix() {
        try {
            GlassSurface.setVisibleGlassCardCount(4);
            assertFalse(GlassSurface.isDegradedMode());
            GlassSurface.setVisibleGlassCardCount(6);
            assertFalse(GlassSurface.isDegradedMode());
            GlassSurface.setVisibleGlassCardCount(7);
            assertTrue(GlassSurface.isDegradedMode());
            GlassSurface surface = GlassSurface.forCard(CarDeckTheme.palette(0, true), 16f);
            assertTrue(surface != null);
        } finally {
            GlassSurface.setVisibleGlassCardCount(0);
        }
    }
}
