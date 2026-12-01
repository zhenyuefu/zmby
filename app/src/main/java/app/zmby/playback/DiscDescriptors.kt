package app.zmby.playback

import app.zmby.media.DiscFormat
import app.zmby.media.discPathFormat
import java.net.URLDecoder

/** A single bounded window, sectors 16 through 31 of a 2048-byte optical image. */
internal object DiscDescriptors {
    const val start = 32768
    const val size = 32768
    const val end = start + size - 1

    fun matches(bytes: ByteArray): Boolean {
        var udfStage = 0
        for (p in 0..bytes.size - 2048 step 2048) {
            val type = bytes[p].toInt() and 255
            if (bytes[p + 6].toInt() != 1) continue
            val id = String(bytes, p + 1, 5, Charsets.US_ASCII)
            if (type == 1 && id == "CD001" && bytes[p + 128] == 0.toByte() &&
                bytes[p + 129] == 8.toByte() && bytes[p + 130] == 8.toByte() && bytes[p + 131] == 0.toByte() &&
                (0..3).all { bytes[p + 80 + it] == bytes[p + 87 - it] } &&
                (0..3).any { bytes[p + 80 + it] != 0.toByte() }) return true
            if (type == 0) when (id) {
                "BEA01" -> udfStage = 1
                "NSR02", "NSR03" -> if (udfStage == 1) udfStage = 2
                "TEA01" -> if (udfStage == 2) return true else udfStage = 0
            }
        }
        return false
    }

    private val param = Regex(""";\s*(filename\*?)\s*=\s*(?:"((?:\\.|[^"\\])*)"|([^;\s]+))""", RegexOption.IGNORE_CASE)
    fun disposition(value: String?): DiscFormat? {
        val names = param.findAll(value.orEmpty()).associate {
            it.groupValues[1].lowercase() to it.groupValues[2].ifEmpty { it.groupValues[3] }
        }
        val encoded = names["filename*"]?.split('\'', limit = 3)
        val decoded = encoded?.takeIf { it.size == 3 && it[0].lowercase() in setOf("utf-8", "iso-8859-1") }
            ?.let { runCatching { URLDecoder.decode(it[2].replace("+", "%2B"), it[0]) }.getOrNull() }
        return discPathFormat((decoded ?: names["filename"])?.substringAfterLast('/')?.substringAfterLast('\\'))
    }
}
