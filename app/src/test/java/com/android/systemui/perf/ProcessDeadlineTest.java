package com.android.systemui.perf;

import static org.junit.Assert.*;

import java.io.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import org.junit.Test;

public class ProcessDeadlineTest {
    private static final class SilentChild extends Process {
        final CountDownLatch destroyed = new CountDownLatch(1);
        final InputStream pipe = new InputStream() {
            @Override public int read() {
                try { destroyed.await(); } catch (InterruptedException ignored) {}
                return -1;
            }
        };
        @Override public InputStream getInputStream() { return pipe; }
        @Override public InputStream getErrorStream() { return pipe; }
        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        @Override public int waitFor() throws InterruptedException { destroyed.await(); return 0; }
        @Override public int exitValue() { return 0; }
        @Override public void destroy() { destroyed.countDown(); }
    }

    @Test(timeout = 3000)
    public void silentChildIsDestroyedWithoutWaitingForFirstLine() throws Exception {
        SilentChild child = new SilentChild();
        try {
            ProcessDeadline.run(child, 100, () -> child.getInputStream().read());
            fail("expected timeout");
        } catch (TimeoutException expected) {
            assertEquals(0, child.destroyed.getCount());
        }
    }

    @Test
    public void completedReaderReturnsValueAndCleansUp() throws Exception {
        SilentChild child = new SilentChild();
        assertEquals("ok", ProcessDeadline.run(child, 1000, () -> "ok"));
        assertEquals(0, child.destroyed.getCount());
    }
}
