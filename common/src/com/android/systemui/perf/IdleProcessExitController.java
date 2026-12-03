package com.android.systemui.perf;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

/**
 * Unified 30-second background self-exit controller for on-demand CarDeck module processes
 * ({@code :tv}, {@code :softsettings}, {@code :carplay} when idle) (2.7).
 *
 * <p>Call {@link #onResume()} in {@code Activity.onResume()}, {@link #onPause()} in
 * {@code Activity.onPause()}, and {@link #cancel()} in {@code Activity.onDestroy()}.
 * After {@link #DEFAULT_IDLE_EXIT_MS} (30 s) in background without returning to foreground,
 * invokes the optional cleanup callback, finishes the activity, and terminates the isolated child
 * process so steady-state memory stays within the 2–3 process / 120 MB PSS budget.
 */
public final class IdleProcessExitController {

    private static final String TAG = "CarDeck.IdleExit";
    public static final long DEFAULT_IDLE_EXIT_MS = 30_000L;

    public interface ExitGuard {
        /** Return false to skip process exit (e.g. CarPlay actively projecting in background). */
        boolean canExitNow();
    }

    public interface ProcessTerminator {
        void terminate(Activity activity, String tag);
    }

    private static final ProcessTerminator DEFAULT_TERMINATOR = new ProcessTerminator() {
        @Override
        public void terminate(Activity activity, String tag) {
            if (activity != null && !activity.isFinishing()) {
                activity.finish();
            }
            Log.i(TAG, "PROC.idleExit module=" + tag + " pid=" + Process.myPid());
            Process.killProcess(Process.myPid());
        }
    };

    private final Activity mActivity;
    private final String mModuleTag;
    private final Handler mHandler;
    private final long mIdleTimeoutMs;
    private final Runnable mBeforeExit;
    private final ExitGuard mGuard;
    private final ProcessTerminator mTerminator;
    private boolean mScheduled;

    private final Runnable mExitTask = new Runnable() {
        @Override
        public void run() {
            mScheduled = false;
            if (mGuard != null && !mGuard.canExitNow()) {
                Log.i(TAG, "PROC.idleExit skipped module=" + mModuleTag + " reason=active_session");
                return;
            }
            if (mBeforeExit != null) {
                try {
                    mBeforeExit.run();
                } catch (Throwable t) {
                    Log.w(TAG, "beforeExit cleanup failed for " + mModuleTag, t);
                }
            }
            mTerminator.terminate(mActivity, mModuleTag);
        }
    };

    public IdleProcessExitController(Activity activity, String moduleTag, Runnable beforeExit) {
        this(activity, moduleTag, new Handler(Looper.getMainLooper()),
                DEFAULT_IDLE_EXIT_MS, beforeExit, null, DEFAULT_TERMINATOR);
    }

    public IdleProcessExitController(Activity activity, String moduleTag,
                                     Runnable beforeExit, ExitGuard guard) {
        this(activity, moduleTag, new Handler(Looper.getMainLooper()),
                DEFAULT_IDLE_EXIT_MS, beforeExit, guard, DEFAULT_TERMINATOR);
    }

    public IdleProcessExitController(Activity activity, String moduleTag, Handler handler,
                                     long idleTimeoutMs, Runnable beforeExit, ExitGuard guard,
                                     ProcessTerminator terminator) {
        mActivity = activity;
        mModuleTag = moduleTag == null ? "module" : moduleTag;
        mHandler = handler != null ? handler : new Handler(Looper.getMainLooper());
        mIdleTimeoutMs = Math.max(0L, idleTimeoutMs);
        mBeforeExit = beforeExit;
        mGuard = guard;
        mTerminator = terminator != null ? terminator : DEFAULT_TERMINATOR;
    }

    public void onResume() {
        cancel();
    }

    public void onPause() {
        if (mActivity != null && mActivity.isChangingConfigurations()) {
            return;
        }
        mHandler.removeCallbacks(mExitTask);
        mScheduled = true;
        mHandler.postDelayed(mExitTask, mIdleTimeoutMs);
    }

    public void cancel() {
        mScheduled = false;
        mHandler.removeCallbacks(mExitTask);
    }

    public boolean isScheduled() {
        return mScheduled;
    }

    public long getIdleTimeoutMs() {
        return mIdleTimeoutMs;
    }
}
