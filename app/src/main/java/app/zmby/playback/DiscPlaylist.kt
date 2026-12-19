package app.zmby.playback

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class FileRegion(val offset: Long, val length: Long)
internal data class DiscClip(val playlist: Int, val stream: String, val region: FileRegion, val durationMs: Long)

/**
 * Narrow, read-only UDF reader. A run of 00800-based episode playlists is useful only when
 * each is a different, complete, contiguous M2TS. Never sort by duration or by player title ID.
 * Unsupported layouts fail closed. All offsets and allocation lengths come from untrusted media.
 */
internal class DiscPlaylist(private val size: Long, private val fetch: (Long, Int) -> ByteArray) {
    private val pages = mutableMapOf<Long, ByteArray>()
    private val partitions = mutableListOf<Long>()
    private data class Address(val partition: Int, val block: Long)

    private fun read(offset: Long, count: Int): ByteArray {
        require(count in 1..262144 && offset in 0..size - count)
        val bytes = ByteArray(count)
        var cursor = 0
        while (cursor < count) {
            val start = (offset + cursor) / PAGE * PAGE
            val page = pages.getOrPut(start) {
                require(pages.size < 64)
                val n = minOf(PAGE.toLong(), size - start).toInt()
                fetch(start, n).also { require(it.size == n) }
            }
            val index = (offset + cursor - start).toInt()
            val n = minOf(count - cursor, page.size - index)
            page.copyInto(bytes, cursor, index, index + n)
            cursor += n
        }
        return bytes
    }

    private fun block(number: Long) = ByteBuffer.wrap(read(number * BLOCK, BLOCK)).order(ByteOrder.LITTLE_ENDIAN)
    private fun ByteBuffer.u16(i: Int) = getShort(i).toInt() and 0xffff
    private fun ByteBuffer.u32(i: Int) = getInt(i).toLong() and 0xffffffffL
    private fun ByteBuffer.ad(i: Int) = Address(u16(i + 8), u32(i + 4))
    private fun Address.absolute() = partitions[partition] + block

    /** UDF short and long recorded allocation descriptors. Reject sparse, continuation and split data. */
    private fun region(address: Address): FileRegion {
        val e = block(address.absolute())
        val base = when (e.u16(0)) {
            261 -> 176
            266 -> 216
            else -> error("Unsupported file entry")
        }
        val length = e.getLong(56)
        require(length in 1..size)
        val stride = when (e.u16(34) and 7) {
            0 -> 8
            1 -> 16
            else -> error("Unsupported allocation")
        }
        val first = base + e.getInt(base - 8)
        val count = e.getInt(base - 4)
        require(first in base..BLOCK && count in stride..BLOCK - first && count % stride == 0)
        var start = -1L
        var used = 0L
        for (i in first until first + count step stride) {
            val bytes = e.u32(i)
            require(bytes in 1..0x3fffffffL)
            val loc = if (stride == 8) Address(address.partition, e.u32(i + 4)) else e.ad(i)
            val at = loc.absolute() * BLOCK
            if (start < 0) start = at
            require(at == start + used && at <= size - bytes)
            used += bytes
        }
        require(used == length)
        return FileRegion(start, length)
    }

    private fun contents(address: Address): ByteArray {
        val r = region(address)
        require(r.length <= 262144)
        return read(r.offset, r.length.toInt())
    }

    private fun directory(address: Address): Map<String, Address> {
        val data = contents(address)
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val names = mutableMapOf<String, Address>()
        var i = 0
        while (i < data.size) {
            require(b.u16(i) == 257)
            val length = b.get(i + 19).toInt() and 255
            val start = i + 38 + b.u16(i + 36)
            require(start + length <= data.size)
            if (length > 1 && b.get(i + 18).toInt() and 12 == 0) {
                val charset = when (data[start].toInt()) {
                    8 -> Charsets.ISO_8859_1
                    16 -> Charsets.UTF_16BE
                    else -> error("Unsupported name")
                }
                val name = String(data, start + 1, length - 1, charset)
                require(names.put(name, b.ad(i + 20)) == null)
            }
            i = (start + length + 3) and -4
        }
        return names
    }

    private fun root(): Address {
        val anchor = block(256)
        require(anchor.u16(0) == 2)
        val first = anchor.u32(20)
        val descriptors = (0 until minOf(32L, anchor.u32(16) / BLOCK).toInt())
            .map { block(first + it) }.associateBy { it.u16(0) }
        val volume = descriptors.getValue(6)
        require(volume.u32(212) == BLOCK.toLong())
        partitions.add(descriptors.getValue(5).u32(188))
        val maps = volume.getInt(268)
        require(maps in 1..2 && volume.get(440).toInt() == 1)
        if (maps == 2) {
            val p = 440 + (volume.get(441).toInt() and 255)
            require(volume.get(p).toInt() == 2 && String(volume.array(), p, 40, Charsets.ISO_8859_1).contains("Metadata Partition"))
            val meta = region(Address(0, volume.u32(p + 40)))
            partitions.add(meta.offset / BLOCK)
        }
        val fs = block(volume.ad(248).absolute())
        require(fs.u16(0) == 256)
        return fs.ad(400)
    }

    fun select(count: Int, index: Int): DiscClip {
        require(count in 2..32 && index in 0 until count)
        val root = directory(root())
        require(root.keys.none { it.startsWith("AACS", true) })
        val bdmv = directory(root.getValue("BDMV"))
        val lists = directory(bdmv.getValue("PLAYLIST"))
        val streams = directory(bdmv.getValue("STREAM"))
        val info = directory(bdmv.getValue("CLIPINF"))
        val expected = (800 until 800 + count).map { it.toString().padStart(5, '0') + ".mpls" }
        require(lists.keys.filter { it.startsWith("008") && it.endsWith(".mpls") }.sorted() == expected)
        val clips = expected.mapIndexed { n, name ->
            val bytes = contents(lists.getValue(name))
            val b = ByteBuffer.wrap(bytes)
            require(String(bytes, 0, 4, Charsets.US_ASCII) == "MPLS")
            val start = b.getInt(8)
            require(start in 20..bytes.size - 32 && b.u16(start + 6) == 1 && b.u16(start + 8) == 0)
            val i = start + 10
            require(b.u16(i) in 20..bytes.size - i - 2 && b.get(i + 11).toInt() and 16 == 0)
            val clip = String(bytes, i + 2, 5, Charsets.US_ASCII)
            require(clip.all { it in '0'..'9' } && String(bytes, i + 7, 4, Charsets.US_ASCII) == "M2TS")
            val ms = (b.u32(i + 18) - b.u32(i + 14)) / 45
            require(ms in 300_000L..7_200_000L)
            val file = region(streams.getValue("$clip.m2ts"))
            // Serving the whole file for a trimmed playlist would start on the wrong scene.
            val metadata = contents(info.getValue("$clip.clpi"))
            val clpi = ByteBuffer.wrap(metadata)
            require(String(metadata, 0, 4, Charsets.US_ASCII) == "HDMV" && clpi.u32(56) * 192 == file.length)
            val seq = clpi.getInt(8)
            require(seq in 40..metadata.size - 26 && clpi.get(seq + 5).toInt() == 1 && clpi.get(seq + 10).toInt() == 1)
            require(clpi.u32(seq + 18) == b.u32(i + 14) && clpi.u32(seq + 22) == b.u32(i + 18))
            DiscClip(800 + n, clip, file, ms)
        }
        require(clips.distinctBy { it.region.offset }.size == count)
        return clips[index].also {
            val packets = read(it.region.offset, 384)
            require(packets[4] == 0x47.toByte() && packets[196] == 0x47.toByte())
        }
    }

    private companion object {
        const val BLOCK = 2048
        const val PAGE = 65536
    }
}
