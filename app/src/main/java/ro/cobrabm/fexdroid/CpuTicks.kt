package ro.cobrabm.fexdroid

import java.io.File
import java.io.IOException

/** One scratch buffer per sampling thread. Linux proc stat is a single short record. */
internal class CpuTicks {
    private val buf = ByteArray(4096)

    fun read(file: File): Long? = try {
        file.inputStream().use { parse(buf, it.read(buf)) }
    } catch (_: IOException) {
        null // Task exited or Android restricted access.
    } catch (_: SecurityException) {
        null
    }

    companion object {
        /** Fields 14 and 15, after pid and (comm). A name can contain spaces and ')'. */
        internal fun parse(data: ByteArray, length: Int): Long? {
            if (length <= 0 || length > data.size) return null
            var i = length - 1
            while (i >= 0 && data[i] != ')'.code.toByte()) i--
            if (i < 0) return null
            i++
            var sum = 0L
            for (field in 3..15) {
                if (i == length || data[i].toInt() != 32) return null
                while (i < length && data[i].toInt() == 32) i++
                val start = i
                var value = 0L
                while (i < length && data[i].toInt() > 32) {
                    if (field >= 14) {
                        val digit = data[i].toInt() - 48
                        if (digit !in 0..9 || value > (Long.MAX_VALUE - digit) / 10) return null
                        value = value * 10 + digit
                    }
                    i++
                }
                if (start == i || i == length || value > Long.MAX_VALUE - sum) return null
                sum += value
            }
            return sum
        }
    }
}
