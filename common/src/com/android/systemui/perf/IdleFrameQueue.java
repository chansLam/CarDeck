package com.android.systemui.perf;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Choreographer;

import java.util.ArrayDeque;

/**
 * Post-first-frame incremental task queue with a per-frame CPU time slice budget (default 4 ms).
 *
 * <p>Designed for Launcher cold startup (2.3) and CPU hygiene (2.1):
 * <ul>
 *   <li>Uses a single pre-allocated {@link Choreographer.FrameCallback} (zero allocation per frame).</li>
 *   <li>Runs queued UI tasks in FIFO order until elapsed time in the current frame reaches
 *       {@link #DEFAULT_BUDGET_NS} (4 ms), yielding remaining tasks to the next VSYNC.</li>
 *   <li>Falls back cleanly to {@link Handler#post(Runnable)} when {@link Choreographer} is
 *       unavailable (e.g. non-UI Robolectric threads).</li>
 * </ul>
 */
public final class IdleFrameQueue {

    private static final String TAG = "CarDeck.IdleQueue";
    public static final long DEFAULT_BUDGET_NS = 4_000_000L; // 4 ms per frame

    public interface NanoClock {
        long nanoTime();
    }

    private static final NanoClock SYSTEM_CLOCK = new NanoClock() {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }
    };

    private final ArrayDeque<Runnable> mTasks = new ArrayDeque<Runnable>();
    private final Handler mHandler;
    private final long mFrameBudgetNs;
    private final NanoClock mClock;
    private boolean mScheduled;
    private boolean mCleared;

    // Pre-allocated callbacks — zero per-frame allocations in Choreographer/Handler path.
    private final Runnable mHandlerRunner = new Runnable() {
        @Override
        public void run() {
            mScheduled = false;
            drainFrameBudget();
        }
    };

    private Choreographer.FrameCallback mFrameCallback;

    public IdleFrameQueue() {
        this(new Handler(Looper.getMainLooper()), DEFAULT_BUDGET_NS, SYSTEM_CLOCK);
    }

    public IdleFrameQueue(Handler handler, long frameBudgetNs, NanoClock clock) {
        mHandler = handler;
        mFrameBudgetNs = Math.max(500_000L, frameBudgetNs);
        mClock = clock != null ? clock : SYSTEM_CLOCK;
    }

    /** Enqueues a UI task to execute within future 4 ms frame slices. */
    public void enqueue(Runnable task) {
        if (task == null) {
            return;
        }
        mCleared = false;
        mTasks.addLast(task);
        scheduleNextSlice();
    }

    /** Returns the number of queued tasks not yet executed. */
    public int pendingCount() {
        return mTasks.size();
    }

    /** Drops all pending tasks and cancels any scheduled VSYNC callback. */
    public void clear() {
        mCleared = true;
        mTasks.clear();
        mScheduled = false;
        if (mHandler != null) {
            mHandler.removeCallbacks(mHandlerRunner);
        }
        if (mFrameCallback != null) {
            try {
                Choreographer.getInstance().removeFrameCallback(mFrameCallback);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Drains tasks within a single frame budget slice (package/public for deterministic unit tests).
     * Always executes at least one queued task per slice so a single >4 ms task still makes progress.
     */
    public int drainFrameBudget() {
        if (mCleared || mTasks.isEmpty()) {
            return 0;
        }
        long startNs = mClock.nanoTime();
        int executed = 0;
        while (!mTasks.isEmpty()) {
            Runnable next = mTasks.pollFirst();
            if (next != null) {
                try {
                    next.run();
                } catch (Throwable t) {
                    Log.w(TAG, "idle frame task failed", t);
                }
                executed++;
            }
            if (mCleared) {
                break;
            }
            long elapsedNs = mClock.nanoTime() - startNs;
            if (elapsedNs >= mFrameBudgetNs) {
                break;
            }
        }
        if (!mCleared && !mTasks.isEmpty()) {
            scheduleNextSlice();
        }
        return executed;
    }

    private void scheduleNextSlice() {
        if (mScheduled || mTasks.isEmpty() || mCleared) {
            return;
        }
        mScheduled = true;
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (mFrameCallback == null) {
                    mFrameCallback = new Choreographer.FrameCallback() {
                        @Override
                        public void doFrame(long frameTimeNanos) {
                            mScheduled = false;
                            drainFrameBudget();
                        }
                    };
                }
                Choreographer.getInstance().postFrameCallback(mFrameCallback);
                return;
            }
        } catch (Throwable ignored) {
            // Fall back to Handler below
        }
        if (mHandler != null) {
            mHandler.post(mHandlerRunner);
        } else {
            mScheduled = false;
        }
    }
}
