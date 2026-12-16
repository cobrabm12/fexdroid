package ro.cobrabm.fexdroid

import java.io.IOException
import java.util.StringTokenizer

/** Fields needed to deploy a Steam Linux Runtime mtree. The manifest is read as Latin-1
 * so escaped octets and literal UTF-8 bytes can be decoded together. */
internal object Mtree {
    class Entry(val path: String, val type: String, val size: Long?, val mode: Int,
                val contents: String?, val link: String?)

    fun parse(line: String): Entry? {
        val tokens = StringTokenizer(line)
        if (!tokens.hasMoreTokens()) return null
        val path = tokens.nextToken()
        if (path == "." || path.startsWith('#')) return null
        var type: String? = null
        var size: Long? = null
        var mode = 0
        var contents: String? = null
        var link: String? = null
        while (tokens.hasMoreTokens()) {
            val token = tokens.nextToken()
            when {
                token.startsWith("type=") -> type = token.substring(5)
                token.startsWith("size=") -> size = token.substring(5).toLongOrNull()?.takeIf { it >= 0 }
                    ?: throw IOException("invalid size for $path")
                token.startsWith("mode=") -> mode = token.substring(5).toIntOrNull(8) ?: 0
                token.startsWith("contents=") -> contents = unescape(token.substring(9)).removePrefix("./")
                token.startsWith("link=") -> link = unescape(token.substring(5))
            }
        }
        if (type == "link" && link.isNullOrEmpty()) throw IOException("missing link target for $path")
        return Entry(unescape(path).removePrefix("./"), type ?: return null, size, mode, contents, link)
    }

    /** mtree writes bytes outside printable ASCII (and spaces) as \ooo; names are UTF-8. */
    private fun unescape(s: String): String {
        if ('\\' !in s) {
            if (s.all { it.code < 128 }) return s
            return String(s.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        }
        val out = java.io.ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 3 < s.length && s.substring(i + 1, i + 4).all { it in '0'..'7' }) {
                out.write(s.substring(i + 1, i + 4).toInt(8)); i += 4
            } else {
                out.write(c.code); i++
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}
