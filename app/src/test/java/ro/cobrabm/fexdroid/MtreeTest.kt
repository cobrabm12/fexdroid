package ro.cobrabm.fexdroid

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class MtreeTest {
    @Test fun whitespaceAndEscapedPaths() {
        val file = Mtree.parse("  ./bin/my\\040tool\ttype=file  mode=0755 optional\tsize=123 contents=./a\\040b=c")!!
        assertEquals("bin/my tool", file.path)
        assertEquals("file", file.type)
        assertEquals(493, file.mode)
        assertEquals(123L, file.size)
        assertEquals("a b=c", file.contents)
    }

    @Test fun linkAndUtf8Octets() {
        val raw = String("caf\u00e9".toByteArray(), Charsets.ISO_8859_1)
        val link = Mtree.parse("./$raw type=link link=../caf\\303\\251")!!
        assertEquals("caf\u00e9", link.path)
        assertEquals("../caf\u00e9", link.link)
    }

    @Test fun missingSizeIsDistinctFromEmpty() {
        assertNull(Mtree.parse("./a type=file")!!.size)
        assertEquals(0L, Mtree.parse("./a size=0 type=file")!!.size)
        for (line in listOf("", " # type=file", ". type=dir")) assertNull(Mtree.parse(line))
    }

    @Test fun invalidSizesAndMissingTargetsFail() {
        for (attr in listOf("type=file size=-1", "type=file size=bad", "type=file size=9223372036854775808",
                            "type=link", "type=link link=")) {
            try {
                Mtree.parse("./a $attr")
                fail(attr)
            } catch (_: IOException) {}
        }
    }
}
