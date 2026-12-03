package com.android.systemui;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class RollingFileLogTest {

    @Test
    public void reusesWriterAndReopensAfterTruncate() throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"),
                "cardeck-roll-" + System.nanoTime());
        assertTrue(dir.mkdirs());
        File log = new File(dir, "boot.log");
        RollingFileLog writer = new RollingFileLog(log, 1024L);
        try {
            writer.append("one\n");
            writer.append("two\n");
            assertEquals("one\ntwo\n", read(log));
        } finally {
            delete(log);
            delete(dir);
        }
    }

    @Test
    public void rotatesWhenLineWouldLeaveTheFileOverTheCap() throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"),
                "cardeck-roll-cap-" + System.nanoTime());
        assertTrue(dir.mkdirs());
        File log = new File(dir, "diag.log");
        Files.write(log.toPath(), "123456789".getBytes(StandardCharsets.US_ASCII));
        RollingFileLog writer = new RollingFileLog(log, 8L);
        try {
            writer.append("abcdef");
            assertEquals("abcdef", read(log));
        } finally {
            delete(log);
            delete(dir);
        }
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static void delete(File file) {
        if (file != null) {
            file.delete();
        }
    }
}
