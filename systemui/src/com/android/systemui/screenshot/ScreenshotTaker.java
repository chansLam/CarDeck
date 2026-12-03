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
    private static volatile boolean sBusy;
    private static volatile Method sScreenshot2Arg;
    private static volatile Method sScreenshot3Arg;
    private static volatile boolean sScreenshotResolved;
    private static volatile Method sGetRealSizeMethod;

    private ScreenshotTaker() {}

    /** Captures on a worker thread; the notification reports success or failure. */
    public static void capture(final Context context) {
        if (sBusy) {
            Log.d(TAG, "capture skipped: previous one still running");
            return;
        }
        sBusy = true;
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    doCapture(context.getApplicationContext());
                } catch (Throwable t) {
                    Log.e(TAG, "capture failed", t);
                    notifyResult(context, false, null);
                } finally {
                    sBusy = false;
                }
            }
        });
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
        File saved = null;
        BufferedOutputStream out = null;
        try {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES), FOLDER);
            if (!dir.exists() && !dir.mkdirs()) {
                Log.w(TAG, "cannot create " + dir);
            }
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            saved = new File(dir, "Screenshot_" + stamp + ".png");
            out = new BufferedOutputStream(new FileOutputStream(saved), 32 * 1024);
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                Log.w(TAG, "PNG encode failed");
                saved = null;
            } else {
                out.flush();
            }
        } catch (Throwable t) {
            Log.w(TAG, "save failed: " + t);
            saved = null;
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                    // best effort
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

    /** Hidden API: {@code SurfaceControl.screenshot(int width, int height)} and older 3-arg form. */
    private static Bitmap grabScreen(int width, int height) {
        try {
            if (!sScreenshotResolved) {
                sScreenshotResolved = true;
                Class<?> cls = Class.forName("android.view.SurfaceControl");
                try {
                    sScreenshot2Arg = cls.getMethod("screenshot", int.class, int.class);
                } catch (NoSuchMethodException e) {
                    Log.d(TAG, "SurfaceControl.screenshot(w,h) absent");
                }
                if (sScreenshot2Arg == null) {
                    try {
                        sScreenshot3Arg = cls.getMethod("screenshot", int.class, int.class, int.class);
                    } catch (NoSuchMethodException e) {
                        Log.d(TAG, "SurfaceControl.screenshot(w,h,rotation) absent");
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
            Log.w(TAG, "no usable SurfaceControl.screenshot signature");
        } catch (Throwable t) {
            Log.w(TAG, "screenshot reflection failed: " + t);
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
