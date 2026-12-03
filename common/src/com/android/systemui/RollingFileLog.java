package com.android.systemui;

import java.io.File;
import java.io.FileWriter;

/**
 * Appends short log lines to one file while keeping the writer open.
 *
 * <p>Boot and diag journaling used to open, stat, write, and close the SD-card file on every
 * line. On the head unit that path is FUSE, and startup emits dozens of lines. The descriptor
 * stays open across lines. A later truncate (diagnostic export) or external delete shows up as a
 * shorter length and the next line reopens the file, so a cleanup cannot leave a stale offset.
 */
final class RollingFileLog {
    private final File file;
    private final long maxBytes;
    private final Object lock = new Object();
    private FileWriter writer;
    private long lastLength;

    RollingFileLog(File file, long maxBytes) {
        this.file = file;
        this.maxBytes = maxBytes;
    }

    void append(String line) {
        if (line == null || line.length() == 0) {
            return;
        }
        synchronized (lock) {
            FileWriter current = writer;
            try {
                long length = file.isFile() ? file.length() : 0L;
                boolean rotated = false;
                if (length > maxBytes && file.isFile() && file.delete()) {
                    length = 0L;
                    rotated = true;
                }
                if (current == null || rotated || length < lastLength) {
                    closeLocked();
                    File parent = file.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                        return;
                    }
                    current = new FileWriter(file, true);
                    writer = current;
                    length = file.isFile() ? file.length() : 0L;
                }
                current.write(line);
                current.flush();
                int asciiBytes = asciiByteLength(line);
                lastLength = asciiBytes >= 0 ? length + asciiBytes : file.length();
            } catch (Throwable ignored) {
                closeLocked();
            }
        }
    }

    private void closeLocked() {
        FileWriter current = writer;
        writer = null;
        lastLength = 0L;
        if (current != null) {
            try {
                current.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** ASCII lines are one byte per char in UTF-8. Non-ASCII returns -1 so the caller stats. */
    private static int asciiByteLength(String line) {
        int n = line.length();
        for (int i = 0; i < n; i++) {
            if (line.charAt(i) > 127) {
                return -1;
            }
        }
        return n;
    }
}
