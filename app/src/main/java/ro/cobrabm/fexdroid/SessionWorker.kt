package ro.cobrabm.fexdroid

import kotlin.concurrent.thread

/** One background monitor per session. Stop wakes a sleeping monitor without
 * blocking the UI. A replacement waits for the previous cleanup on its own thread. */
internal class SessionWorker(private val name: String) {
    private val runLock = Any()
    @Volatile private var owner: Thread? = null

    @Synchronized fun start(work: () -> Unit) {
        stop()
        val next = thread(name = name, isDaemon = true, start = false) {
            try {
                synchronized(runLock) {
                    if (current()) work()
                }
            } catch (_: InterruptedException) {
                // stop() cancels the sampling delay.
            } finally {
                synchronized(this) { if (current()) owner = null }
            }
        }
        owner = next
        next.start()
    }

    fun current(): Boolean = owner === Thread.currentThread()

    @Synchronized fun publish(update: () -> Unit) {
        if (current()) update()
    }

    @Synchronized fun stop() {
        val old = owner
        owner = null
        old?.interrupt()
    }
}
