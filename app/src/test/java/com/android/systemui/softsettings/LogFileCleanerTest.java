package com.android.systemui.softsettings;

import android.content.Context;
import android.os.Environment;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Post-export log cleanup: running logs are emptied, crash evidence survives,
 * and a save failure never triggers deletion (cleanup is only wired after success).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class LogFileCleanerTest {

    private Context context;
    private File cardeckDir;
    private File logsDir;

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        cardeckDir = new File(Environment.getExternalStorageDirectory(), "CarDeck");
        logsDir = new File(context.getFilesDir(), "logs");
        cardeckDir.mkdirs();
        logsDir.mkdirs();
    }

    private static void write(File f, String body) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(body.getBytes("UTF-8"));
        }
    }

    @Test
    public void bootAndDiagAreEmptiedAndAppLogsDeletedButCrashRecordKept() throws Exception {
        write(new File(cardeckDir, "boot.log"), "boot line\n");
        write(new File(cardeckDir, "diag.log"), "diag line\n");
        write(new File(logsDir, "connect.log"), "connect body\n");
        write(new File(logsDir, "diplay.log"), "diplay body\n");
        write(new File(logsDir, "connect-prev.log"), "archive body\n");
        write(new File(logsDir, LogFileCleaner.KEEP_FILE_NAME), "java.lang.RuntimeException\n");

        LogFileCleaner.Result result = LogFileCleaner.clearAfterExport(context);

        assertEquals("no cleanup error", null, result.error);
        assertEquals("boot.log emptied", 0L, new File(cardeckDir, "boot.log").length());
        assertEquals("diag.log emptied", 0L, new File(cardeckDir, "diag.log").length());
        assertFalse(new File(logsDir, "connect.log").exists());
        assertFalse(new File(logsDir, "diplay.log").exists());
        assertFalse(new File(logsDir, "connect-prev.log").exists());
        assertTrue("last crash record must survive cleanup",
                new File(logsDir, LogFileCleaner.KEEP_FILE_NAME).isFile());
        assertTrue("cleared bytes accounted", result.bytesCleared > 0L);
        assertEquals("three live logs + two truncated files", 5, result.filesCleared);
    }

    @Test
    public void emptyOrMissingDirsAreHarmless() {
        LogFileCleaner.Result result = LogFileCleaner.clearAfterExport(context);
        assertEquals(null, result.error);
        assertEquals(0, result.filesCleared);
        assertEquals(0L, result.bytesCleared);
    }
}
