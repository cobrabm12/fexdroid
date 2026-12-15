package ro.cobrabm.fexdroid

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CpuTicksTest {
    private val prefix = "109 (FEX ) worker (0)) S 1 2 3 4 5 6 7 8 9 10 "
    private fun parse(s: String) = s.toByteArray().let { CpuTicks.parse(it, it.size) }

    @Test fun readsOnlyUserAndKernelTime() {
        assertEquals(4294967300L, parse(prefix + "4294967297  3 999999 12\n"))
        assertEquals(0L, parse(prefix + "0 0\n"))
    }

    @Test fun rejectsShortOrInvalidRecords() {
        for (line in listOf("", "no record", prefix, prefix + "1 2", prefix + "-1 2 ",
            prefix + "1 invalid ", prefix + "9223372036854775807 1 ", prefix + "1 9223372036854775808 ")) {
            assertNull(parse(line))
        }
    }

    @Test fun respectsRecordLengthWhenReusingBuffer() {
        val record = (prefix + "5 10 0 0 ").toByteArray()
        val buffer = record + "stale ) trailing bytes".toByteArray()
        assertEquals(15L, CpuTicks.parse(buffer, record.size))
        assertNull(CpuTicks.parse(buffer, -1))
        assertNull(CpuTicks().read(File("/proc/no-such-task/stat")))
    }
}
