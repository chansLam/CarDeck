package com.android.systemui.perf;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Bounds the entire output read and exit wait, including a child that never writes a line. */
public final class ProcessDeadline {
    private ProcessDeadline() {}

    public static <T> T run(Process process, long timeoutMs, Callable<T> read) throws Exception {
        FutureTask<T> result = new FutureTask<>(read);
        Thread reader = new Thread(result, "cardeck-process-reader");
        reader.setDaemon(true);
        try {
            reader.start();
            return result.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            result.cancel(true);
            // Destroy before closing pipes. A blocked BufferedReader may hold its own lock.
            try { process.destroy(); } catch (RuntimeException ignored) {}
            try { process.getInputStream().close(); } catch (Exception ignored) {}
            try { process.getOutputStream().close(); } catch (Exception ignored) {}
            try { process.getErrorStream().close(); } catch (Exception ignored) {}
        }
    }
}
