package ro.cobrabm.fexdroid

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

class RootInstallTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun header(size: Int, type: Char = '0'): ByteArray {
        val b = ByteArray(512)
        "sample".toByteArray().copyInto(b)
        size.toString(8).toByteArray().copyInto(b, 124)
        b[156] = type.code.toByte()
        val sum = b.sumOf { it.toInt() and 255 } + 8 * 32
        sum.toString(8).toByteArray().copyInto(b, 148)
        return b
    }

    @Test fun requiresCompleteEntriesAndTerminator() {
        val extractor = TarExtractor(tmp.root)
        for (bad in listOf(ByteArray(0), ByteArray(511), ByteArray(512),
            header(5) + ByteArray(3), header(5) + ByteArray(511),
            header(8, 'x') + ByteArray(3), header(0).apply { this[0] = 9 })) {
            assertThrows(IOException::class.java) { extractor.extract(bad.inputStream()) }
        }
        extractor.extract(ByteArray(1024).inputStream())
    }

    @Test fun checksGzipTrailerAfterTarEnds() {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(ByteArray(10240)) }
        val bytes = out.toByteArray()
        TarExtractor(tmp.root).extractGzip(bytes.inputStream())
        bytes[bytes.size - 8] = (bytes[bytes.size - 8].toInt() xor 1).toByte()
        assertThrows(IOException::class.java) { TarExtractor(tmp.root).extractGzip(bytes.inputStream()) }
    }

    @Test fun invalidPaxDoesNotLoopOrAllocateUnboundedBuffers() {
        for (bad in listOf(header(4, 'x') + "0 x\n".toByteArray() + ByteArray(508), header(2000000, 'L'))) {
            assertThrows(IOException::class.java) { TarExtractor(tmp.root).extract(bad.inputStream()) }
        }
    }

    @Test fun failedReplacementRestoresOldTree() {
        val root = tmp.newFolder("root")
        File(root, "marker").writeText("previous")
        assertThrows(IOException::class.java) { replaceRootTree(File(tmp.root, "absent"), root) }
        assertEquals("previous", File(root, "marker").readText())
        val staged = tmp.newFolder("staged")
        File(staged, "marker").writeText("new")
        replaceRootTree(staged, root)
        assertEquals("new", File(root, "marker").readText())
        assertFalse(File(tmp.root, "root.previous").exists())
    }

    @Test fun interruptedSwapCanBeRecovered() {
        val old = tmp.newFolder("root.previous")
        File(old, "marker").writeText("previous")
        val root = File(tmp.root, "root")
        recoverRootTree(root)
        assertEquals("previous", File(root, "marker").readText())
    }

    @Test fun cleanupLeavesLinkedDirectoryIntact() {
        val root = tmp.newFolder("root")
        val data = tmp.newFolder("data")
        File(data, "marker").writeText("keep")
        Files.createSymbolicLink(File(root, "link").toPath(), data.toPath())
        deleteRootTree(root)
        assertFalse(root.exists())
        assertEquals("keep", File(data, "marker").readText())
    }
}
