package com.android.systemui.core.util;

import android.graphics.Color;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Pure stateless utilities (color alpha/blend, math clamps, formatting, string/CSV helpers).
 * Strictly API 19 / Dalvik compatible with zero Android Context or IO dependencies.
 */
public final class CarDeckUtils {

    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    private CarDeckUtils() {
    }

    /** Clamps {@code value} into {@code [0f, 1f]}. */
    public static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    /** Returns {@code color} with its alpha channel replaced by {@code alpha} clamped to 0..255. */
    public static int withAlpha(int color, int alpha) {
        int clamped = Math.max(0, Math.min(255, alpha));
        return Color.argb(clamped, Color.red(color), Color.green(color), Color.blue(color));
    }

    /** Mixes two opaque colors; {@code ratio} is the weight of {@code b} in {@code [0, 1]}. */
    public static int mixColor(int a, int b, float ratio) {
        float r = clamp01(ratio);
        return Color.argb(255,
                (int) (Color.red(a) * (1f - r) + Color.red(b) * r),
                (int) (Color.green(a) * (1f - r) + Color.green(b) * r),
                (int) (Color.blue(a) * (1f - r) + Color.blue(b) * r));
    }

    /** Trims {@code s}, returning {@code ""} when null. */
    public static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    /** Splits a comma-separated string into non-empty trimmed tokens. */
    public static List<String> splitCsv(String raw) {
        ArrayList<String> out = new ArrayList<String>();
        if (raw == null) {
            return out;
        }
        for (String piece : raw.split(",")) {
            String trimmed = piece.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    /** Joins {@code items} with {@code sep}. */
    public static String join(List<String> items, String sep) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                out.append(sep);
            }
            out.append(items.get(i));
        }
        return out.toString();
    }

    /** Encodes raw bytes to lowercase hexadecimal without String.format allocations. */
    public static String toHexLower(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        return toHexLower(bytes, bytes.length);
    }

    /** Encodes the first {@code count} bytes to lowercase hexadecimal. */
    public static String toHexLower(byte[] bytes, int count) {
        if (bytes == null || count <= 0) {
            return "";
        }
        int n = Math.min(count, bytes.length);
        char[] out = new char[n * 2];
        for (int i = 0; i < n; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX_CHARS[v >>> 4];
            out[i * 2 + 1] = HEX_CHARS[v & 0x0F];
        }
        return new String(out);
    }

    /** Formats a byte count into B / KB / MB / GB (matching AboutTabController & DiagnosticReportBuilder). */
    public static String formatBytes(long bytes) {
        if (bytes < 0L) {
            return "0 B";
        }
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        if (bytes >= 1024L) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        }
        return bytes + " B";
    }

    /** Formats epoch milliseconds as {@code yyyy-MM-dd HH:mm:ss} in local time (or {@code "n/a"}). */
    public static String formatDateTime(long millis) {
        if (millis <= 0L) {
            return "n/a";
        }
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(millis));
    }

    /** Formats a millisecond duration as {@code Xd XXh XXm XXs} / {@code Xh XXm XXs} / {@code Xm XXs} / {@code Xs}. */
    public static String formatDurationMs(long ms) {
        if (ms < 0L) {
            return "n/a";
        }
        long sec = ms / 1000L;
        long d = sec / 86400L;
        long h = (sec % 86400L) / 3600L;
        long m = (sec % 3600L) / 60L;
        long s = sec % 60L;
        if (d > 0) {
            return String.format(Locale.US, "%dd %02dh %02dm %02ds", d, h, m, s);
        }
        if (h > 0) {
            return String.format(Locale.US, "%dh %02dm %02ds", h, m, s);
        }
        if (m > 0) {
            return String.format(Locale.US, "%dm %02ds", m, s);
        }
        return s + "s";
    }
}
