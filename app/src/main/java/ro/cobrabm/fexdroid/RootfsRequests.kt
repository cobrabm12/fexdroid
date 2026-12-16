package ro.cobrabm.fexdroid

import android.os.FileObserver
import java.io.File
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Steam's _v2-entry-point waits for the marker to disappear before starting the game. */
internal class RootfsRequests(private val log: (String) -> Unit) {
    private val worker = SessionWorker("game-rootfs")

    fun stop() = worker.stop()

    fun start(request: File, build: ((String) -> Unit) -> Unit) = worker.start {
        val changed = Semaphore(0)
        @Suppress("DEPRECATION") // The File constructor requires API 29.
        val observer = object : FileObserver(request.parent!!, CLOSE_WRITE or MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path == request.name) changed.release()
            }
        }
        observer.startWatching()
        try {
            // Check after registration, including requests made during process launch.
            // Keep a slow fallback in case the kernel misses an event.
            while (worker.current()) {
                if (request.exists()) {
                    try {
                        build { line -> worker.publish { log(line) } }
                    } catch (e: Exception) {
                        worker.publish { log("Game environment: error: $e") }
                    } finally {
                        // A stopped builder must never acknowledge a new session's request.
                        worker.publish { request.delete() }
                    }
                }
                if (!worker.current()) break
                changed.tryAcquire(10, TimeUnit.SECONDS)
            }
        } finally {
            observer.stopWatching()
        }
    }
}
