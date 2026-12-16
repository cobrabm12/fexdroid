package ro.cobrabm.fexdroid

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SessionWorkerTest {
    @Test fun stopInterruptsSleepingSamplerAndIsIdempotent() {
        val worker = SessionWorker("sleeping-monitor")
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        worker.start {
            try {
                entered.countDown()
                Thread.sleep(60_000)
            } finally {
                finished.countDown()
            }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            worker.stop()
            worker.stop()
            assertTrue(finished.await(2, TimeUnit.SECONDS))
        } finally { worker.stop() }
    }

    @Test fun replacementWaitsForCleanupAndRejectsLateSamples() {
        val worker = SessionWorker("replaced-monitor")
        val entered = CountDownLatch(1)
        val cleaning = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val stale = AtomicBoolean()
        val cleaned = AtomicBoolean()
        val ordered = AtomicBoolean()
        try {
            worker.start {
                entered.countDown()
                try {
                    Thread.sleep(60_000)
                } catch (_: InterruptedException) {
                    cleaning.countDown()
                    release.await(3, TimeUnit.SECONDS)
                    worker.publish { stale.set(true) }
                    cleaned.set(true)
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            worker.start {
                worker.publish { ordered.set(cleaned.get()) }
                done.countDown()
            }
            assertTrue(cleaning.await(2, TimeUnit.SECONDS))
            release.countDown()
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertTrue(ordered.get())
            assertFalse(stale.get())
        } finally {
            release.countDown()
            worker.stop()
        }
    }
}
