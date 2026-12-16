package ro.cobrabm.fexdroid

import android.system.ErrnoException
import android.system.Os
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream

/**
 * The root filesystem games run in (FEX_ROOTFS for everything Steam starts through
 * SteamLinuxRuntime_sniper, see tools/steam/_v2-entry-point), built on the phone from the
 * runtime Steam downloads itself. Nothing from Valve ships in the APK.
 *
 * Steam's depot holds the platform as `sniper_platform_<version>/files` plus
 * `usr-mtree.txt.gz`: the depot cannot store symlinks, empty files or awkward names, so the
 * mtree lists every entry of /usr and where its content is. pressure-vessel deploys a
 * container from that; containers need user namespaces, so this does the same job into a
 * plain directory. Core libraries (glibc, libstdc++, libgcc) are then replaced with the
 * newer ones from our Debian x86 rootfs, as pressure-vessel does with the host's: FEX's
 * guest thunks need them (scripts/lib/sniper-overrides.py is the PC version of that step).
 */
object GameRootfs {
    private const val TOOL = "steamapps/common/SteamLinuxRuntime_sniper"
    private const val TOOL_APPID = 1628350
    private const val FORMAT = 2
    // Kotlin has no octal literals.
    private val MODE_755 = "755".toInt(8)
    private val MODE_644 = "644".toInt(8)
    private val MODE_1777 = "1777".toInt(8)
    private val EXEC_BITS = "111".toInt(8)

    private val ARCHES = mapOf("x86_64-linux-gnu" to "ld-linux-x86-64.so.2", "i386-linux-gnu" to "ld-linux.so.2")
    private val LIBS = listOf(
        "libc.so.6", "libm.so.6", "libmvec.so.1", "libpthread.so.0", "libdl.so.2", "librt.so.1",
        "libresolv.so.2", "libanl.so.1", "libutil.so.1", "libnss_files.so.2", "libnss_dns.so.2",
        "libc_malloc_debug.so.0", "libstdc++.so.6", "libgcc_s.so.1", "libatomic.so.1",
    )

    fun root(env: LinuxEnv) = File(env.files, "sniper-rootfs")
    /** Written by the entry point when a game starts and there is no rootfs yet. */
    fun request(env: LinuxEnv) = File(env.files, "game-rootfs.request")
    fun ready(env: LinuxEnv) = File(root(env), ".complete").exists()

    /** Newest platform Steam has fully downloaded, or null. */
    fun platform(env: LinuxEnv): File? {
        val manifest = File(env.steamLibrary, "steamapps/appmanifest_$TOOL_APPID.acf")
        // StateFlags 4 = fully installed. Without a manifest (copied by hand) trust the files.
        if (manifest.exists() && !Regex("\"StateFlags\"\\s+\"4\"").containsMatchIn(manifest.readText())) return null
        return File(env.steamLibrary, TOOL).listFiles { f ->
            f.isDirectory && f.name.startsWith("sniper_platform_") &&
                File(f, "usr-mtree.txt.gz").isFile && File(f, "files").isDirectory
        }?.maxByOrNull { it.name }
    }

    private fun stamp(env: LinuxEnv, platform: File) = "${platform.name} libs=${env.x86Root.name} format=$FORMAT"

    /** True when Steam has a platform that the current rootfs was not built from. */
    fun needsBuild(env: LinuxEnv): Boolean {
        val p = platform(env) ?: return false
        val done = File(root(env), ".complete")
        return !done.exists() || done.readText().trim() != stamp(env, p)
    }

    /** Builds (or rebuilds) the rootfs. Returns false when Steam has no platform yet. */
    @Synchronized
    fun build(env: LinuxEnv, log: (String) -> Unit): Boolean {
        val platform = platform(env) ?: return false.also { log("Game environment: Steam has not downloaded the sniper runtime yet.") }
        recoverRootTree(root(env))
        val tmp = File(env.files, "sniper-rootfs.new")
        deleteRootTree(tmp)
        try {
            return deploy(env, platform, tmp, log)
        } catch (failure: Exception) {
            try { deleteRootTree(tmp) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun deploy(env: LinuxEnv, platform: File, tmp: File, log: (String) -> Unit): Boolean {
        val depot = File(platform, "files")
        val started = System.currentTimeMillis()
        log("Game environment: building from ${platform.name} …")
        val usr = File(tmp, "usr").apply { mkdirs() }
        var files = 0; var links = 0; var bytes = 0L
        GZIPInputStream(FileInputStream(File(platform, "usr-mtree.txt.gz"))).bufferedReader(Charsets.ISO_8859_1).useLines { lines ->
            for (line in lines) {
                val entry = Mtree.parse(line) ?: continue
                // The runtime keeps /etc under its /usr (files/etc), but it is /etc in the container,
                // and its relative symlinks (os-release -> ../usr/lib/os-release) count on that.
                val rel = entry.path
                val dest = if (rel == "etc" || rel.startsWith("etc/")) inside(tmp, rel) else inside(usr, rel)
                when (entry.type) {
                    "dir" -> dest.mkdirs()
                    "link" -> {
                        dest.parentFile?.mkdirs()
                        Os.symlink(requireNotNull(entry.link), dest.path)
                        links++
                    }
                    "file" -> {
                        dest.parentFile?.mkdirs()
                        if (entry.size == 0L) {
                            if (!dest.createNewFile()) throw java.io.IOException("cannot create $dest")
                        } else {
                            val src = inside(depot, entry.contents ?: rel)
                            bytes += copy(src, dest, entry.size)
                        }
                        chmod(dest, if (entry.mode and EXEC_BITS != 0) MODE_755 else MODE_644)
                        if (++files % 2000 == 0) log("Game environment: $files files …")
                    }
                }
            }
        }
        if (files == 0) throw java.io.IOException("empty Steam runtime manifest")
        // The usual merged-/usr layout around it, plus the places programs write to.
        for (d in listOf("bin", "sbin", "lib", "lib32", "lib64", "libx32")) {
            if (File(usr, d).exists()) Os.symlink("usr/$d", File(tmp, d).path)
        }
        for (d in listOf("tmp", "var/tmp", "dev/shm")) File(tmp, d).apply { mkdirs(); chmod(this, MODE_1777) }
        for (d in listOf("etc", "run/pressure-vessel", "home", "root", "var/lib", "var/cache")) File(tmp, d).mkdirs()

        val replaced = overrideCoreLibraries(env.x86Root, usr)
        File(usr, "lib/fexdroid-overrides.txt").writeText(
            "core libraries replaced by copies from ${env.x86Root.name} (Debian 13, glibc 2.41), see GameRootfs.kt\n")
        File(tmp, ".complete").writeText(stamp(env, platform) + "\n")

        val root = root(env)
        replaceRootTree(tmp, root)
        env.writeIdentityFiles() // resolv.conf, hosts
        log("Game environment: done. $files files, $links links, ${bytes shr 20} MB, " +
            "$replaced libraries replaced, ${(System.currentTimeMillis() - started) / 1000} s.")
        return true
    }

    /** Port of scripts/lib/sniper-overrides.py for the merged-/usr tree built above. */
    private fun overrideCoreLibraries(host: File, usr: File): Int {
        var n = 0
        for ((triplet, ldso) in ARCHES) {
            for (name in LIBS + ldso) {
                val src = listOf("usr/lib/$triplet", "lib/$triplet").map { File(host, "$it/$name") }
                    .firstOrNull { it.exists() }?.canonicalFile ?: continue
                val dest = File(usr, "lib/$triplet/$name")
                dest.parentFile?.mkdirs()
                deleteRootTree(dest) // Usually a symlink to the runtime's own version.
                copy(src, dest)
                chmod(dest, MODE_755)
                n++
            }
        }
        // Program interpreters: /lib64/ld-linux-x86-64.so.2 and /lib/ld-linux.so.2.
        for ((link, target) in listOf(
            "lib64/ld-linux-x86-64.so.2" to "../lib/x86_64-linux-gnu/ld-linux-x86-64.so.2",
            "lib/ld-linux.so.2" to "i386-linux-gnu/ld-linux.so.2",
        )) {
            val f = File(usr, link)
            if (!File(f.parentFile, target).exists()) continue
            f.parentFile?.mkdirs()
            deleteRootTree(f)
            Os.symlink(target, f.path)
        }
        return n
    }

    /** [rel] below [base], refusing anything that would leave it. */
    private fun inside(base: File, rel: String): File {
        require(rel.isNotEmpty() && !rel.startsWith("/") && rel.split('/').none { it == ".." }) { "bad path in mtree: $rel" }
        return File(base, rel)
    }

    private fun copy(src: File, dest: File, expected: Long? = null): Long =
        FileInputStream(src).channel.use { i -> FileOutputStream(dest).channel.use { o ->
            var pos = 0L
            val size = i.size()
            if (expected != null && size != expected) throw java.io.IOException("size mismatch for $src: expected $expected, found $size")
            while (pos < size) {
                val n = i.transferTo(pos, size - pos, o)
                if (n <= 0) throw java.io.IOException("copy stalled at $pos of $size bytes: $src")
                pos += n
            }
            size
        } }

    private fun chmod(f: File, mode: Int) = try { Os.chmod(f.path, mode) } catch (_: ErrnoException) {}
}
