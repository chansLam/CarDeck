package com.android.systemui.carplay

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class AsyncDiagnosticLogTest {
    @Test fun closeDrainsDiagnosticEntriesAndRejectedHeadersStayPrivate() {
        val dir = Files.createTempDirectory("log-close").toFile()
        try {
            val file = dir.resolve("session.log")
            SessionLogFile(file).use { log ->
                log.reset("token=never-persist-this")
                repeat(100) { AsyncDiagnosticLog.append(log, "diagnostic $it") }
            }
            val saved = file.readText()
            assertFalse(saved.contains("never-persist-this"))
            assertTrue(saved.contains("diagnostic 99"))
            assertEquals(101, saved.lines().count { it.isNotBlank() })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun writerBacklogIsBoundedAndControlTasksStillDrain() {
        val dir = Files.createTempDirectory("log-backlog").toFile()
        val log = SessionLogFile(dir.resolve("session.log"))
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            log.reset("start")
            log.flushAsync { release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            repeat(2200) { log.append("line $it") }
            release.countDown()
            assertTrue(log.flush())
            val text = log.file.readText()
            assertTrue(text.contains("skipped 152 lines"))
            assertTrue(text.contains("line 2047"))
            assertFalse(text.contains("line 2048"))
        } finally {
            release.countDown()
            log.close()
            dir.deleteRecursively()
        }
    }

    @Test fun asyncFlushSignalsAfterQueuedWritesAndAfterClose() {
        val dir = Files.createTempDirectory("async-flush").toFile()
        val log = SessionLogFile(dir.resolve("session.log"))
        try {
            val flushed = java.util.concurrent.CountDownLatch(1)
            log.reset("start")
            log.append("last diagnostic")
            log.flushAsync { flushed.countDown() }
            assertTrue(flushed.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(log.file.readText().contains("last diagnostic"))
            log.close()
            assertTrue(log.flush(100))
        } finally {
            log.close()
            dir.deleteRecursively()
        }
    }

    @Test fun queuedEvidenceIsRedactedAndTimestampedBeforeUsingItsCapturedFileTarget() {
        val folder = Files.createTempDirectory("diplay-async-log").toFile()
        val old = SessionLogFile(folder.resolve("old.log"))
        val current = SessionLogFile(folder.resolve("current.log"))
        try {
            old.reset("old session"); current.reset("current session")
            AsyncDiagnosticLog.append(old, "CONNECTION_DIAGNOSTIC attempt=1 teardown end elapsedMs=117", 0)
            AsyncDiagnosticLog.append(old, "Microphone: start type=telephony codec=OPUS peer=192.168.49.1", 0)
            AsyncDiagnosticLog.append(old, "CONNECTION_DIAGNOSTIC token=private-token", 0)
            AsyncDiagnosticLog.append(old, "Microphone: payload=private-audio", 0)
            assertTrue(current.flush())
            assertTrue(old.flush())
            val evidence = old.file.readText()
            assertTrue(evidence.contains("teardown end elapsedMs=117"))
            assertTrue(evidence.contains("Microphone: start type=telephony codec=OPUS peer=[ip]"))
            assertFalse(evidence.contains("192.168.49.1"))
            assertFalse(evidence.contains("private-token")); assertFalse(evidence.contains("private-audio"))
            assertFalse(current.file.readText().contains("teardown end"))
            assertEquals(4, evidence.lineSequence().count())
        } finally {
            old.close(); current.close(); folder.deleteRecursively()
        }
    }
}
