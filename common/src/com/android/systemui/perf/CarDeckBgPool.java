package com.android.systemui.perf;

import android.os.Process;
import android.util.Log;

import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Process-wide shared background thread pool for CarDeck (hardware budget 2.1: CPU).
 *
 * <p>Replaces ad-hoc {@code new Thread(...)} and per-feature {@code Executors.newFixedThreadPool}
 * instances with a single bounded pool named {@code cardeck-bg-<n>} running at
 * {@link Process#THREAD_PRIORITY_BACKGROUND}, keeping thread stacks and context switches minimal
 * on i.MX6Quad (4x Cortex-A9, 1.66 GB RAM, no swap).
 */
public final class CarDeckBgPool {

    private static final String TAG = "CarDeck.BgPool";
    public static final String THREAD_NAME_PREFIX = "cardeck-bg-";
    private static final int CORE_POOL_SIZE = 4;
    private static final int MAX_POOL_SIZE = 4;
    private static final long KEEP_ALIVE_SECONDS = 30L;

    private static final AtomicInteger LIMITED_QUEUED = new AtomicInteger();
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(1);

    private static final ThreadFactory BG_FACTORY = new ThreadFactory() {
        @Override
        public Thread newThread(final Runnable r) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                    } catch (Throwable ignored) {
                        // Host JVM / Robolectric may not expose Linux tid priority.
                    }
                    r.run();
                }
            }, THREAD_NAME_PREFIX + THREAD_SEQ.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        }
    };

    private static final ThreadPoolExecutor SHARED_EXECUTOR;
    private static final ScheduledThreadPoolExecutor SCHEDULER;

    static {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                CORE_POOL_SIZE,
                MAX_POOL_SIZE,
                KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(),
                BG_FACTORY);
        exec.allowCoreThreadTimeOut(true);
        SHARED_EXECUTOR = exec;

        ScheduledThreadPoolExecutor sched = new ScheduledThreadPoolExecutor(1, new ThreadFactory() {
            @Override
            public Thread newThread(final Runnable r) {
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {
                        }
                        r.run();
                    }
                }, THREAD_NAME_PREFIX + "sched");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            }
        });
        sched.setKeepAliveTime(KEEP_ALIVE_SECONDS, TimeUnit.SECONDS);
        sched.allowCoreThreadTimeOut(true);
        SCHEDULER = sched;
    }

    private CarDeckBgPool() {
    }

    /** Returns the shared bounded {@code cardeck-bg} executor for the current process. */
    public static ExecutorService executor() {
        return SHARED_EXECUTOR;
    }

    /** Snapshot for diagnostics. Only the worker count is capped for general-purpose work. */
    public static String diagnostics() {
        return "active=" + SHARED_EXECUTOR.getActiveCount()
                + " max=" + MAX_POOL_SIZE
                + " queued=" + SHARED_EXECUTOR.getQueue().size()
                + " limitedQueued=" + LIMITED_QUEUED.get()
                + " scheduled=" + SCHEDULER.getQueue().size()
                + " completed=" + SHARED_EXECUTOR.getCompletedTaskCount();
    }

    /** Submits a task to the shared {@code cardeck-bg} pool. */
    public static void execute(Runnable task) {
        if (task == null) {
            return;
        }
        SHARED_EXECUTOR.execute(safeWrap(task));
    }

    /**
     * Schedules a one-shot background task after {@code delayMs} without calling
     * {@link Thread#sleep(long)}. Execution itself runs on {@link #SHARED_EXECUTOR} so slow tasks
     * never stall the timer thread.
     */
    public static ScheduledFuture<?> scheduleDelayed(final Runnable task, long delayMs) {
        long safeDelay = Math.max(0L, delayMs);
        return SCHEDULER.schedule(new Runnable() {
            @Override
            public void run() {
                execute(task);
            }
        }, safeDelay, TimeUnit.MILLISECONDS);
    }

    /** Returns the underlying lightweight scheduler (for periodic non-blocking triggers). */
    public static ScheduledExecutorService scheduler() {
        return SCHEDULER;
    }

    /**
     * Creates a logical serial executor backed by {@link #SHARED_EXECUTOR} (zero extra OS threads).
     */
    public static Executor newSerialExecutor() {
        return newLimitedExecutor(1);
    }

    /**
     * Creates a logical concurrency-limited executor backed by {@link #SHARED_EXECUTOR}
     * (e.g. max 2 concurrent thumbnail downloads without spawning a dedicated thread pool).
     */
    public static Executor newLimitedExecutor(int maxConcurrency) {
        return new LimitedExecutor(SHARED_EXECUTOR, Math.max(1, maxConcurrency));
    }

    private static Runnable safeWrap(final Runnable task) {
        return new Runnable() {
            @Override
            public void run() {
                try {
                    task.run();
                } catch (Throwable t) {
                    Log.w(TAG, "uncaught background task failure", t);
                }
            }
        };
    }

    private static final class LimitedExecutor implements Executor {
        private final Executor mBacking;
        private final int mLimit;
        private final ArrayDeque<Runnable> mQueue = new ArrayDeque<Runnable>();
        private int mActive;

        LimitedExecutor(Executor backing, int limit) {
            mBacking = backing;
            mLimit = limit;
        }

        @Override
        public void execute(final Runnable command) {
            if (command == null) {
                return;
            }
            Runnable wrapped = new Runnable() {
                @Override
                public void run() {
                    try {
                        command.run();
                    } catch (Throwable t) {
                        Log.w(TAG, "limited bg task failed", t);
                    } finally {
                        onTaskDone();
                    }
                }
            };
            Runnable toRun = null;
            synchronized (mQueue) {
                if (mActive < mLimit) {
                    mActive++;
                    toRun = wrapped;
                } else {
                    mQueue.addLast(wrapped);
                    LIMITED_QUEUED.incrementAndGet();
                }
            }
            if (toRun != null) {
                mBacking.execute(toRun);
            }
        }

        private void onTaskDone() {
            Runnable next = null;
            synchronized (mQueue) {
                next = mQueue.pollFirst();
                if (next != null) LIMITED_QUEUED.decrementAndGet();
                if (next == null) {
                    mActive = Math.max(0, mActive - 1);
                }
            }
            if (next != null) {
                mBacking.execute(next);
            }
        }
    }
}
