package com.android.systemui.screenshot;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.media.MediaScannerConnection;
import android.os.Environment;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;

import com.android.systemui.R;
import com.android.systemui.perf.CarDeckBgPool;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Captures the whole display and saves it as a PNG.
 *
 * <p>Uses the framework's hidden {@code SurfaceControl.screenshot} (the same call AOSP's
 * systemui {@code GlobalScreenshot} makes), so no second process, no bound service and no
 * MediaProjection consent UI is involved. Requires the signature {@code READ_FRAME_BUFFER}
 * permission, which the platform-signed build already declares.
 *
 * <p>Saving is off the caller's thread: the gesture thread must return to reading its input
 * channel immediately, a screenshot takes tens of milliseconds.
 */
public final class ScreenshotTaker {
    private static final String TAG = "CarDeck.Screenshot";
    private static final String FOLDER = "Screenshots";

    private static final Executor EXEC = CarDeckBgPool.newSerialExecutor();
    private static final AtomicBoolean sBusy = new AtomicBoolean(false);
    private static final Object SCREENSHOT_REFLECT_LOCK = new Object();
    private static volatile Method sScreenshot2Arg;
    private static volatile Method sScreenshot3Arg;
    private static volatile boolean sScreenshotResolved;
    private static volatile Method sGetRealSizeMethod;

    private ScreenshotTaker() {}

    /** Captures on a worker thread; the notification reports success or failure. */
    public static void capture(final Context context) {
        if (context == null) {
            return;
        }
        if (!sBusy.compareAndSet(false, true)) {
            Log.d(TAG, "capture skipped: previous one still running");
            return;
        }
        final Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        try {
            EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        doCapture(appContext);
                    } catch (Throwable t) {
                        Log.e(TAG, "capture failed", t);
                        notifyResult(appContext, false, null);
                    } finally {
                        sBusy.set(false);
                    }
                }
            });
        } catch (Throwable t) {
            sBusy.set(false);
            Log.e(TAG, "capture dispatch failed", t);
        }
    }

    private static void doCapture(Context context) {
        long startMs = SystemClock.uptimeMillis();
        int[] size = realDisplaySize(context);
        int width = size[0];
        int height = size[1];
        Bitmap bitmap = grabScreen(width, height);
        if (bitmap == null) {
            Log.w(TAG, "SurfaceControl.screenshot returned null");
            notifyResult(context, false, null);
            return;
        }
        File targetFile = null;
        File saved = null;
        BufferedOutputStream out = null;
        try {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES), FOLDER);
            if (!dir.exists() && !dir.mkdirs()) {
                Log.w(TAG, "cannot create " + dir);
            }
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
                    .format(new Date());
            targetFile = new File(dir, "Screenshot_" + stamp + ".png");
            out = new BufferedOutputStream(new FileOutputStream(targetFile), 32 * 1024);
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                Log.w(TAG, "PNG encode failed");
            } else {
                out.flush();
                saved = targetFile;
            }
        } catch (Throwable t) {
            Log.w(TAG, "save failed: " + t);
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                    // best effort
                }
            }
            if (saved == null && targetFile != null && targetFile.exists()) {
                if (!targetFile.delete()) {
                    Log.w(TAG, "failed to delete partial screenshot " + targetFile);
                }
            }
            bitmap.recycle();
        }
        if (saved == null) {
            notifyResult(context, false, null);
            return;
        }
        long elapsedMs = Math.max(0L, SystemClock.uptimeMillis() - startMs);
        Log.i(TAG, "PERF.screenshot.save=" + elapsedMs + "ms saved=" + saved.getAbsolutePath()
                + " (" + width + "x" + height + ")");
        MediaScannerConnection.scanFile(context,
                new String[]{saved.getAbsolutePath()}, new String[]{"image/png"}, null);
        notifyResult(context, true, saved.getName());
    }

    /**
     * True panel size. {@code DisplayMetrics} reports the app area (672 px of the AVD's 720 px
     * panel, because the navigation strip is subtracted), and grabbing at that size squashes the
     * frame. {@code Display.getRealSize} is hidden, hence the reflection plus a fallback.
     */
    private static int[] realDisplaySize(Context context) {
        int[] out = {
                context.getResources().getDisplayMetrics().widthPixels,
                context.getResources().getDisplayMetrics().heightPixels
        };
        try {
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (display == null) {
                return out;
            }
            Point point = new Point();
            Method m = sGetRealSizeMethod;
            if (m == null) {
                m = Display.class.getMethod("getRealSize", Point.class);
                sGetRealSizeMethod = m;
            }
            m.invoke(display, point);
            if (point.x > 0 && point.y > 0) {
                out[0] = point.x;
                out[1] = point.y;
            }
        } catch (Throwable t) {
            Log.d(TAG, "getRealSize unavailable (" + t + "), using display metrics");
        }
        return out;
    }

    /** Hidden API: KitKat {@code Surface.screenshot}, then {@code SurfaceControl.screenshot}. */
    private static Bitmap grabScreen(int width, int height) {
        try {
            if (!sScreenshotResolved) {
                synchronized (SCREENSHOT_REFLECT_LOCK) {
                    if (!sScreenshotResolved) {
                        Method m2 = findScreenshot(new String[] {
                                "android.view.SurfaceControl",
                                "android.view.Surface"
                        });
                        Method m3 = null;
                        if (m2 == null) {
                            try {
                                Class<?> cls = Class.forName("android.view.SurfaceControl");
                                m3 = cls.getMethod("screenshot", int.class, int.class, int.class);
                            } catch (Throwable ignored) {
                                Log.d(TAG, "SurfaceControl.screenshot(w,h,rotation) absent");
                            }
                        }
                        sScreenshot2Arg = m2;
                        sScreenshot3Arg = m3;
                        sScreenshotResolved = true;
                    }
                }
            }
            if (sScreenshot2Arg != null) {
                Object bitmap = sScreenshot2Arg.invoke(null, width, height);
                if (bitmap instanceof Bitmap) {
                    return (Bitmap) bitmap;
                }
            }
            if (sScreenshot3Arg != null) {
                Object bitmap = sScreenshot3Arg.invoke(null, width, height, 0);
                if (bitmap instanceof Bitmap) {
                    return (Bitmap) bitmap;
                }
            }
            Log.w(TAG, "no usable screenshot signature");
        } catch (Throwable t) {
            Log.w(TAG, "screenshot reflection failed: " + t);
        }
        return null;
    }

    private static Method findScreenshot(String[] classNames) {
        for (int i = 0; i < classNames.length; i++) {
            try {
                Class<?> cls = Class.forName(classNames[i]);
                Method method = cls.getMethod("screenshot", int.class, int.class);
                Log.i(TAG, "screenshot via " + classNames[i]);
                return method;
            } catch (Throwable ignored) {
                // try the next class
            }
        }
        return null;
    }

    private static void notifyResult(Context context, boolean ok, String name) {
        try {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            Notification.Builder b = new Notification.Builder(context)
                    .setSmallIcon(ok ? R.drawable.stat_notify_image
                            : R.drawable.stat_notify_image_error)
                    .setWhen(System.currentTimeMillis())
                    .setAutoCancel(true);
            if (ok) {
                b.setTicker("截屏已保存")
                        .setContentTitle("截屏已保存")
                        .setContentText(name != null ? name : "已保存到相册");
            } else {
                b.setTicker("截屏失败")
                        .setContentTitle("截屏失败")
                        .setContentText("无法读取屏幕帧缓冲");
            }
            nm.notify(ok ? 1001 : 1002, b.build());
        } catch (Throwable t) {
            Log.w(TAG, "notification failed: " + t);
        }
    }
}
