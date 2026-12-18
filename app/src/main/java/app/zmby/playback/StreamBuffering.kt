package app.zmby.playback

import app.zmby.data.StreamBuffer
import app.zmby.net.HttpExchange
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** About one second of declared bitrate, bounded by the user's budget. No extra upstream GET. */
internal fun bufferedBytes(bitrate: Long?, budget: StreamBuffer): Int =
    ((bitrate?.takeIf { it > 0 } ?: 32_000_000L) / 8).coerceIn(1024 * 1024L, budget.mib * 1024 * 1024L).toInt()

/** Drain one connection while the player consumes data in bursts. Recycle blocks, never wait to fill a block. */
internal class StreamBuffering(bytes: Int) {
    private class Block(val data: ByteArray, var used: Int = 0)
    private val capacity = bytes / BLOCK
    private val ready = ArrayBlockingQueue<Block>(capacity)
    private val free = ArrayBlockingQueue<Block>(capacity)
    private val end = Block(ByteArray(0))
    @Volatile private var closed = false

    fun stream(input: InputStream, ex: HttpExchange, cancel: () -> Unit): Long {
        val reader = thread(isDaemon = true, name = "relay-buffer") {
            var allocated = 0
            try {
                while (!closed) {
                    val block = free.poll() ?: if (allocated < capacity) {
                        allocated++
                        Block(ByteArray(BLOCK))
                    } else free.take()
                    block.used = input.read(block.data)
                    if (block.used < 0) break
                    ready.put(block)
                }
            } catch (_: IOException) {
                // The relay checks the delivered length and resumes from the first missing byte.
            } catch (_: InterruptedException) {
                return@thread
            } finally {
                if (!closed) try { ready.put(end) } catch (_: InterruptedException) { }
            }
        }
        var sent = 0L
        try {
            while (true) {
                val block = ready.poll(250, TimeUnit.MILLISECONDS)
                if (block == null) {
                    if (ex.peerClosed()) throw IOException("player disconnected")
                    continue
                }
                if (block === end) return sent
                ex.output.write(block.data, 0, block.used)
                sent += block.used
                free.add(block)
            }
        } finally {
            closed = true
            if (reader.isAlive) {
                cancel()
                reader.interrupt()
            }
        }
    }

    private companion object { const val BLOCK = 64 * 1024 }
}
