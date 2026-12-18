package app.zmby.playback

import app.zmby.data.StreamBuffer
import app.zmby.data.StreamProfile
import app.zmby.data.StreamDelivery
import okhttp3.Call
import okhttp3.Response
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import app.zmby.log.ZLog

internal data class RelayPolicy(
    val server: String,
    val profile: StreamProfile,
    val bitrate: Long? = null,
    val automatic: Boolean = profile == StreamProfile.Auto,
    val origin: String? = null,
    val report: (StreamDelivery) -> Unit = {},
) {
    val optimized get() = profile != StreamProfile.Standard
}

/** Only splice exact identity-encoded ranges of a single strongly validated entity. */
internal data class ByteWindow(val first: Long, val last: Long, val size: Long, val etag: String) {
    val length get() = last - first + 1

    companion object {
        private val contentRange = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
        private val strong = Regex("\"[^\\\"\\s]*\"")

        fun initial(r: Response, range: String?): ByteWindow? {
            if (range == null && r.code == 200 && r.header("Accept-Ranges").equals("bytes", true) &&
                r.header("Content-Encoding", "identity").equals("identity", true)) {
                val size = r.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 } ?: return null
                return ByteWindow(0, size - 1, size, r.header("ETag")?.takeIf(strong::matches) ?: return null)
            }
            val spec = StreamRelay.parseRange(range) ?: return null
            return from(r)?.takeIf { it.first == spec.first && it.last == minOf(spec.second ?: Long.MAX_VALUE, it.size - 1) }
        }

        fun from(r: Response): ByteWindow? {
            if (r.code != 206 || !r.header("Content-Encoding", "identity").equals("identity", true)) return null
            val tag = r.header("ETag")?.takeIf(strong::matches) ?: return null
            val match = contentRange.matchEntire(r.header("Content-Range").orEmpty()) ?: return null
            val (first, last, size) = match.groupValues.drop(1).map { it.toLongOrNull() ?: return null }
            if (first > last || last >= size || r.header("Content-Length")?.toLongOrNull() != last - first + 1) return null
            return ByteWindow(first, last, size, tag)
        }
    }
}

/**
 * One bounded window across the relay. Start delivering the original GET immediately. While the
 * player consumes its first block, fetch the following ranges and drain them in byte order.
 * Return the exact number sent on a miss, so the caller can resume on a single connection.
 */
internal class RangePrefetch(policy: RelayPolicy, buffer: StreamBuffer) {
    private val large = (policy.profile == StreamProfile.HighBitrate && policy.bitrate == null) ||
        (policy.bitrate ?: 0L) >= 50_000_000
    private val block = (if (large) buffer.mib / 4 else minOf(2, buffer.mib / 4)) * MIB
    // Don't wait for several seconds of low-bitrate video before the first speculative handoff.
    private val lowBitrate = !large && (policy.bitrate ?: 0) in 1L..8_000_000L
    private val automatic = policy.automatic
    private val firstBlock = if (lowBitrate) MIB else block
    private val firstSlice = if (lowBitrate || automatic) MIB / 2 else block
    private val depth = minOf(4, buffer.mib * MIB / block)
    private val demand = RangeDemand(policy.bitrate, depth - 1)
    private class Slice(val data: ByteArray, val elapsedNanos: Long)
    private val active = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var stopped = false

    fun eligible(window: ByteWindow) = window.length >= firstBlock.toLong() + firstSlice

    fun stream(
        window: ByteWindow, output: OutputStream,
        initial: (Long) -> Long,
        switch: () -> Unit,
        disconnected: () -> Boolean,
        request: (ByteWindow) -> Call?,
        track: (Call) -> Unit, release: (Call) -> Unit,
        observe: (Response) -> Boolean,
        disable: () -> Unit,
    ): Long {
        val workers = Executors.newFixedThreadPool(depth - 1) { r -> Thread(r, "relay-range").apply { isDaemon = true } }
        val pending = ArrayDeque<Future<Slice?>>()
        val readyBytes = AtomicLong()
        var firstOffset = window.first + firstBlock
        var next = firstOffset
        var sent: Long
        fun fill(count: Int) {
            while (pending.size < count && next <= window.last && !stopped) {
                val bytes = if (next == firstOffset) firstSlice else block
                val part = window.copy(first = next, last = next + minOf(window.last - next, bytes - 1L))
                next = part.last + 1
                pending.addLast(workers.submit<Slice?> {
                    val call = request(part) ?: return@submit null
                    active.add(call)
                    track(call)
                    try {
                        if (stopped) return@submit null
                        val started = System.nanoTime()
                        call.execute().use { response ->
                            if (!observe(response) || ByteWindow.from(response) != part) return@submit null
                            val input = response.body?.source() ?: return@submit null
                            val data = ByteArray(part.length.toInt())
                            input.readFully(data)
                            readyBytes.addAndGet(data.size.toLong())
                            Slice(data, System.nanoTime() - started)
                        }
                    } finally {
                        active.remove(call)
                        release(call)
                    }
                })
            }
        }
        try {
            // Deliver the first bytes before any speculation. Most short-lived probes stop here.
            val lead = 64L * 1024
            sent = initial(lead)
            if (sent != lead) return sent
            if (disconnected()) throw IOException("player disconnected")
            // Leave a cold connection time to establish while still draining the live body.
            // This moves the split point, never buffers or discards the intervening bytes.
            if (automatic) {
                // The first few packets can be a server burst. Measure beyond that burst and
                // schedule far enough ahead to cover cold DNS/TLS as well as downloading the slice.
                val sample = MIB - lead
                val started = System.nanoTime()
                sent += initial(sample)
                if (sent != lead + sample) return sent
                val nanos = (System.nanoTime() - started).coerceAtLeast(1)
                val runway = (sample * 2_000_000_000L / nanos).coerceIn(2L * MIB, 11L * MIB)
                val splitAt = maxOf(firstBlock.toLong(), sent + runway)
                firstOffset = window.first + minOf(splitAt, maxOf(window.length / 2, firstBlock.toLong()))
                next = firstOffset
            }
            val split = firstOffset - window.first
            fill(1)
            sent += initial(split - sent)
            if (sent != split) return sent
            while (pending.isNotEmpty()) {
                val task = pending.removeFirst()
                val switching = sent == split
                val waitStart = System.nanoTime()
                while (!task.isDone) {
                    try { task.get(200, TimeUnit.MILLISECONDS) }
                    catch (_: TimeoutException) {
                        if (disconnected()) throw IOException("player disconnected")
                        // We still have a good, sequential body. A late speculative GET must not
                        // hold the player hostage for an entire upstream read timeout.
                        if (switching && System.nanoTime() - waitStart >= TimeUnit.MILLISECONDS.toNanos(600)) {
                            ZLog.d("Relay", "range late split=" + split)
                            stopped = true
                            task.cancel(true)
                            active.forEach { it.cancel() }
                            return sent + initial(window.length - sent)
                        }
                    }
                    catch (_: ExecutionException) { break }
                }
                val slice = try { task.get() } catch (_: ExecutionException) { null }
                if (slice == null) {
                    disable()
                    if (switching) sent += initial(window.length - sent)
                    return sent
                }
                if (switching) {
                    switch()
                    ZLog.d("Relay", "range handoff split=" + split + " fetchMs=" + slice.elapsedNanos / 1_000_000)
                }
                val waitNanos = System.nanoTime() - waitStart
                readyBytes.addAndGet(-slice.data.size.toLong())
                val previous = demand.parallelism
                fill(previous)
                val startWrite = System.nanoTime()
                output.write(slice.data)
                sent += slice.data.size
                val ahead = demand.sample(slice.data.size, slice.elapsedNanos, waitNanos,
                    System.nanoTime() - startWrite, readyBytes.get())
                if (ahead != previous) {
                    ZLog.d("Relay", "range workers=" + ahead + " kbps=" + demand.bitsPerSecond / 1000 +
                        " ready=" + readyBytes.get())
                    if (ahead > previous) fill(ahead)
                }
            }
            return sent
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("relay interrupted", e)
        } finally {
            stopped = true
            active.forEach { it.cancel() }
            workers.shutdownNow()
        }
    }

    private companion object { const val MIB = 1024 * 1024 }
}
