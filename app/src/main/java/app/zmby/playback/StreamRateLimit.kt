package app.zmby.playback

import okhttp3.Response
import java.util.concurrent.atomic.AtomicLong

/** One server’s video probes and relayed traffic only. Never sleep the UI or replay rejected requests. */
internal class StreamRateLimit(private val now: () -> Long) {
    private val until = AtomicLong()

    fun seconds(): Long = ((until.get() - now()).coerceAtLeast(0) + 999) / 1000

    /** After a rejection, recover sequentially before allowing speculative reads again. */
    fun cautious(): Boolean {
        val deadline = until.get()
        return deadline > 0 && now() < deadline + 120_000L
    }

    fun observe(response: Response) {
        if (response.code != 429) return
        val start = now()
        val delay = response.header("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(1, 86400)?.times(1000)
            ?: response.headers.getDate("Retry-After")?.let { (it.time - start).coerceIn(1000, 86_400_000) }
            ?: 30_000L
        until.updateAndGet { maxOf(it, start + delay) }
    }
}
