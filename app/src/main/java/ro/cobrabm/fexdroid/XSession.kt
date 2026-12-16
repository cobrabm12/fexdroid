package ro.cobrabm.fexdroid

import java.io.File
import kotlin.concurrent.thread

/**
 * Phase 3: X server (Xvfb in the rootfs) shown in a SurfaceView, plus vkcube
 * natively (arm64 + Turnip) and through FEX (x86_64 + Vulkan thunk).
 */
class XSession(
    private val env: LinuxEnv,
    val width: Int = Resolution.DEFAULT.width,
    val height: Int = Resolution.DEFAULT.height,
    private val log: (String) -> Unit,
) {
    @Volatile private var xvfb: Process? = null
    private val clients = mutableListOf<Process>()
    /** Guards [clients]; not the instance monitor, which startX() holds while it waits for Xvfb. */
    private val procLock = Any()
    @Volatile var shmid: Int = -1; private set

    val fxshmSocket get() = "${env.root}/tmp/.fxshm/sock"
    /** Where games send their frames straight to the app (tools/fxpresent), or "": not at all. */
    val presentSocket get() = if (AppSettings.directFrames) "${env.root}/tmp/fxpresent.sock" else ""
    private val preload get() = "${env.root}/usr/lib/fexdroid/libfxpath.so"

    val pulseSocket get() = "${env.root}/tmp/pulse/native"
    private val audioFifo get() = "${env.root}/tmp/pa.fifo"
    @Volatile private var pulse: Process? = null

    fun clientEnv(): Map<String, String> = env.environment() + mapOf(
        "DISPLAY" to ":0",
        "PULSE_SERVER" to "unix:$pulseSocket",
        // Turnip on KGSL has no DRI3 path to Xvfb: present through the CPU (MIT-SHM).
        "MESA_VK_WSI_DEBUG" to "sw",
        // Games ask for FIFO (vsync). Xvfb's clock ticks at 60 Hz, so a frame that takes 35 ms
        // waits for the third tick: 20 frames/s instead of 28. Relaxed FIFO shows a late frame
        // at once and still stops at 60.
        "MESA_VK_WSI_PRESENT_MODE" to "relaxed",
        // Programs ask PulseAudio for buffers of a few milliseconds; under the emulator their
        // sound threads are late more often than that. libpulse takes this over their request.
        "PULSE_LATENCY_MSEC" to "60",
        // The C library picks AVX2 versions of memcpy, strlen and the like when the processor
        // has AVX2. FEX makes two 128-bit operations of every 256-bit one (no 256-bit SVE on
        // phones), so they cost more than the SSE2 versions: 16% of a test program's cycles
        // (NOTES N-047). Programs keep AVX; only glibc is told not to choose by it. Both
        // spellings, for the old glibc of Steam's runtimes and for new ones.
        "GLIBC_TUNABLES" to "glibc.cpu.hwcaps=-AVX2,-AVX,-AVX_Fast_Unaligned_Load,-AVX2_Usable,-AVX_Usable",
    ) + (if (AppSettings.gpuMaxFrequency) mapOf("TU_KGSL_PWR_CONSTRAINT" to "max") else emptyMap()) +
        (if (AppSettings.directFrames) mapOf("FEXDROID_PRESENT" to presentSocket) else emptyMap()) +
        // Mesa reads its options from the environment too.
        (if (AppSettings.limitVideoMemory) MemoryWatch.videoMemoryShare()?.let { mapOf("heap_memory_percent" to it) }.orEmpty()
            else emptyMap()) + extraEnv()

    /** Optional KEY=VALUE lines in files/session-env.txt, for experiments (TU_DEBUG, ...). */
    private fun extraEnv(): Map<String, String> {
        val f = java.io.File(env.files, "session-env.txt")
        if (!f.isFile) return emptyMap()
        return f.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") && '=' in it }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
    }

    /** Starts Xvfb and blocks until it reports its framebuffer shmid (or fails). */
    @Synchronized
    fun startX(): Boolean {
        if (xvfb?.isAlive == true && shmid >= 0) return true
        shmid = -1
        File(env.root, "tmp/.X0-lock").delete()
        val pb = ProcessBuilder(
            "${env.root}/usr/bin/Xvfb", ":0", "-screen", "0", "${width}x${height}x24",
            "-shmem", "-ac", "-nolisten", "tcp", "-pn",
        ).redirectErrorStream(true)
        pb.environment().apply {
            clear(); putAll(env.environment()); put("LD_PRELOAD", preload)
            // GLX: Xvfb dlopen()s swrast from its built-in /usr path, which ld.so opens
            // directly (no fxpath). Only for Xvfb: x86 clients must keep their own Mesa.
            put("LIBGL_DRIVERS_PATH", "${env.root}/usr/lib/aarch64-linux-gnu/dri")
        }
        val p = pb.start()
        xvfb = p
        val ready = Object()
        thread(name = "xvfb-log", isDaemon = true) {
            p.forEachOutputLine { line ->
                log("[Xvfb] $line")
                Regex("screen 0 shmid (\\d+)").find(line)?.let {
                    shmid = it.groupValues[1].toInt()
                    synchronized(ready) { ready.notifyAll() }
                }
            }
            synchronized(ready) { ready.notifyAll() }
        }
        synchronized(ready) { if (shmid < 0 && p.isAlive) ready.wait(20_000) }
        return shmid >= 0
    }

    /** Xvfb can report a shmid before the X socket is ready. Run off the UI thread. */
    fun connectInput(): Boolean {
        repeat(3) { attempt ->
            if (attempt > 0) Thread.sleep(100L * attempt)
            if (!running) return false
            log(XInput.connect(0))
            if (XInput.connected()) return true
        }
        return false
    }

    /**
     * Phase 4 audio: PulseAudio (rootfs) -> module-pipe-sink FIFO -> AudioBridge -> AAudio.
     * Modules are dlopen()ed from a compiled-in /usr path, hence --dl-search-path.
     */
    @Synchronized
    fun startAudio(): Boolean {
        if (pulse?.isAlive == true) return true
        val fifo = File(audioFifo)
        if (!fifo.exists()) android.system.Os.mkfifo(fifo.path, 384 /* 0600 */)
        val modules = File(env.root, "usr/lib").listFiles { f -> f.name.startsWith("pulse-") }
            ?.firstOrNull()?.let { File(it, "modules") }
            ?: run { log("PulseAudio modules not found in rootfs"); return false }
        File(env.root, "tmp/pulse").mkdirs()
        val pb = ProcessBuilder(
            "${env.root}/usr/bin/pulseaudio", "-n", "--daemonize=no", "--exit-idle-time=-1",
            "--use-pid-file=no", "--disable-shm=yes", "--dl-search-path=${modules.path}", "--log-target=stderr",
            "-L", "module-pipe-sink file=$audioFifo sink_name=android format=s16le rate=48000 channels=2",
            "-L", "module-native-protocol-unix auth-anonymous=1 socket=$pulseSocket",
        ).redirectErrorStream(true)
        pb.environment().apply {
            clear(); putAll(env.environment()); put("LD_PRELOAD", preload)
            // GLX: Xvfb dlopen()s swrast from its built-in /usr path, which ld.so opens
            // directly (no fxpath). Only for Xvfb: x86 clients must keep their own Mesa.
            put("LIBGL_DRIVERS_PATH", "${env.root}/usr/lib/aarch64-linux-gnu/dri")
        }
        val p = synchronized(procLock) {
            val process = pb.start()
            if (!AudioBridge.start(process, fifo.path)) {
                process.destroy()
                log("Cannot start the audio worker")
                return false
            }
            pulse = process
            process
        }
        thread(name = "pulse-log", isDaemon = true) {
            p.forEachOutputLine { log("[pulse] $it") }
            val code = p.waitFor()
            AudioBridge.stop(p)
            log("[pulse] exit $code")
        }
        val socket = File(pulseSocket)
        for (i in 0 until 50) {
            if (pulse !== p || !p.isAlive) return false
            if (socket.exists()) return true
            Thread.sleep(100)
        }
        return pulse === p && p.isAlive && socket.exists()
    }

    /** Starts a client on this display; its output goes to the log. Returns the process. */
    fun launch(title: String, argv: List<String>): Process {
        val pb = ProcessBuilder(argv).redirectErrorStream(true)
        pb.environment().apply { clear(); putAll(clientEnv()) }
        val p = pb.start()
        synchronized(procLock) { clients += p }
        thread(name = title, isDaemon = true) {
            p.forEachOutputLine { log("[$title] $it") }
            log("[$title] exit ${p.waitFor()}")
        }
        return p
    }

    val running get() = xvfb?.isAlive == true

    /**
     * Stops the clients with everything they spawned (FEX, Steam, the game...), then
     * PulseAudio and Xvfb. Blocks up to ~2 s: call off the UI thread. fxshmd stays up
     * (it is shared with other sessions and restarts on demand anyway).
     */
    fun stopAll() {
        val procs = synchronized(procLock) {
            val all = clients.toList() + listOfNotNull(pulse, xvfb)
            pulse?.let(AudioBridge::stop)
            clients.clear()
            xvfb = null
            pulse = null
            shmid = -1
            all
        }
        ProcessTree.killTrees(procs, orphanDir = env.files.path, keep = listOf("fxshmd"), log = log)
    }
}

/**
 * Calls [onLine] for every line the process prints, until it closes its output. Stopping the
 * process closes the stream under the reader (InterruptedIOException "read interrupted"): that
 * is the end of the output, not an error, and must not take the app down with it.
 */
fun Process.forEachOutputLine(onLine: (String) -> Unit) {
    try {
        inputStream.bufferedReader().forEachLine(onLine)
    } catch (_: java.io.IOException) {
    }
}
