package app.zmby.playback

import app.zmby.data.StreamDelivery
import okhttp3.HttpUrl
import okhttp3.Response

/** Classify the path, not the provider. CF-Ray can also appear in front of a storage gateway. */
internal object VideoDelivery {
    fun sameSite(origin: HttpUrl, destination: HttpUrl): Boolean {
        if (origin.isHttps && !destination.isHttps) return false
        if (origin.host == destination.host) return true
        // Includes private suffixes (e.g. separate CDN tenants). Never equate two null domains.
        val site = origin.topPrivateDomain() ?: return false
        return site == destination.topPrivateDomain()
    }

    fun classify(origin: HttpUrl, response: Response, verified: Boolean): StreamDelivery {
        var hop = response
        while (true) {
            if (!sameSite(origin, hop.request.url)) return StreamDelivery.External
            hop = hop.priorResponse ?: break
        }
        return if (verified) StreamDelivery.Adaptive else StreamDelivery.Single
    }
}

/**
 * One controller per sequential read. Measure completed ranges, ready bytes and the time the
 * player actually takes to drain a slice over loopback. This is the relay buffer, not decoder RAM.
 */
internal class RangeDemand(private val bitrate: Long?, private val maximum: Int) {
    var parallelism = minOf(2, maximum)
        private set
    var bitsPerSecond = 0L
        private set
    private var comfortable = 0
    private var starved = 0

    fun sample(bytes: Int, fetchNanos: Long, waitNanos: Long, writeNanos: Long, readyBytes: Long): Int {
        val rate = (bytes * 8_000_000_000L) / fetchNanos.coerceAtLeast(1)
        bitsPerSecond = if (bitsPerSecond == 0L) rate else (bitsPerSecond * 3 + rate) / 4
        val needed = (bitrate ?: 0L).coerceIn(0L, 10_000_000_000L)
        val drained = readyBytes < bytes / 2
        val waiting = waitNanos > 20_000_000L && waitNanos > writeNanos
        val short = needed > 0 && bitsPerSecond * parallelism < needed + needed / 4
        val blocked = writeNanos > fetchNanos && writeNanos > 50_000_000L
        // A player can greedily fill its own read-ahead cache even when a single connection
        // already exceeds the encoded bitrate. Don't treat that burst as playback starvation.
        val surplus = needed > 0 && bitsPerSecond / 2 >= needed
        // Backpressure or sustained surplus: reduce speculation. Require repeated low-water
        // samples to grow, so one slow response at startup never launches the maximum fan-out.
        if (surplus || blocked || (!drained && !waiting && !short)) {
            starved = 0
            if (++comfortable >= 3) {
                parallelism = maxOf(1, parallelism - 1)
                comfortable = 0
            }
        } else if (drained && (waiting || short)) {
            comfortable = 0
            if (++starved >= 2) {
                parallelism = minOf(maximum, parallelism + 1)
                starved = 0
            }
        } else {
            comfortable = 0
            starved = 0
        }
        return parallelism
    }
}
