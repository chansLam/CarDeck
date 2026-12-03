package com.android.systemui.core.ui;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;

/**
 * Shared bitmap decoding helpers (API 19 compatible).
 *
 * <p>Unifies power-of-2 {@code inSampleSize} computation and sampled RGB_565 file/byte decoding
 * across wallpaper, blur, album art, and gallery loaders.
 */
public final class CarDeckBitmapUtils {

    private CarDeckBitmapUtils() {
    }

    /**
     * Pure power-of-2 sample-size helper with a single-axis 2x KitKat OOM guard.
     * Identical behavior to {@code WallpaperView.computeInSampleSize}.
     */
    public static int computeInSampleSize(int rawW, int rawH, int reqW, int reqH) {
        int sample = 1;
        if (rawW <= 0 || rawH <= 0 || reqW <= 0 || reqH <= 0) {
            return 1;
        }
        while ((rawW / (sample * 2)) >= reqW && (rawH / (sample * 2)) >= reqH) {
            sample *= 2;
        }
        // Guard extremely large single-axis images against KitKat OOM.
        while ((rawW / sample) > reqW * 2 || (rawH / sample) > reqH * 2) {
            sample *= 2;
        }
        return Math.max(1, sample);
    }

    /**
     * Power-of-2 sample-size helper without the 2x single-axis cap (used where aspect ratio is
     * wide or small blur/cover decodes only need both dimensions >= target).
     */
    public static int computeInSampleSizeFloor(int rawW, int rawH, int reqW, int reqH) {
        int sample = 1;
        if (rawW <= 0 || rawH <= 0 || reqW <= 0 || reqH <= 0) {
            return 1;
        }
        while ((rawW / (sample * 2)) >= reqW && (rawH / (sample * 2)) >= reqH) {
            sample *= 2;
        }
        return Math.max(1, sample);
    }

    /** Decodes a local image file sampled to {@code (reqW, reqH)} using {@code config}. */
    public static Bitmap decodeSampledFile(String path, int reqW, int reqH,
                                           Bitmap.Config config, boolean guardSingleAxis) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        try {
            File file = new File(path);
            if (!file.isFile() || !file.canRead()) {
                return null;
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = guardSingleAxis
                    ? computeInSampleSize(bounds.outWidth, bounds.outHeight, reqW, reqH)
                    : computeInSampleSizeFloor(bounds.outWidth, bounds.outHeight, reqW, reqH);
            if (config != null) {
                opts.inPreferredConfig = config;
            }
            return BitmapFactory.decodeFile(path, opts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Decodes an encoded byte array sampled to {@code (reqW, reqH)} using {@code config}. */
    public static Bitmap decodeSampledBytes(byte[] bytes, int reqW, int reqH,
                                            Bitmap.Config config, boolean guardSingleAxis) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = guardSingleAxis
                    ? computeInSampleSize(bounds.outWidth, bounds.outHeight, reqW, reqH)
                    : computeInSampleSizeFloor(bounds.outWidth, bounds.outHeight, reqW, reqH);
            if (config != null) {
                opts.inPreferredConfig = config;
            }
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
