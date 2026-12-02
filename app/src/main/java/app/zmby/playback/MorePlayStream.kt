package app.zmby.playback

import app.zmby.emby.EmbyException
import app.zmby.emby.PlaybackHeaders
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.Locale
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString

/** Validated headers belong to this playback URL only. Instances are never serialized. */
internal class MorePlayStream(val url: HttpUrl, private val headers: Map<String, String>, private val agent: String) {
    val requiresHeaders get() = headers.isNotEmpty()

    fun request(range: String?, method: String = "GET"): Request = Request.Builder().url(url)
        .method(method, null).header("User-Agent", agent).header("Accept-Encoding", "identity")
        .apply {
            headers.forEach { (key, value) -> header(key, value) }
            if (range != null) header("Range", range)
        }.build()

    /** The text pointer has the same credential boundary as an HTTP redirect. */
    fun pointerTarget(request: Request, target: HttpUrl): MorePlayStream {
        val keep = if (sameOrigin(request.url, target)) headers.keys else setOf("user-agent").intersect(headers.keys)
        val forwarded = keep.mapNotNull { key -> request.header(key)?.let { key to it } }.toMap()
        return MorePlayStream(target, forwarded, agent)
    }

    fun sameRequest(other: MorePlayStream) = url == other.url && headers == other.headers && agent == other.agent

    /** Compare playback requests without retaining their URL, token or header values in the format cache. */
    fun formatCacheKey(): ByteString {
        val fields = Buffer().writeUtf8(url.toString()).writeByte(0).writeUtf8(agent).writeByte(0)
        for ((name, value) in headers.toSortedMap()) {
            fields.writeUtf8(name).writeByte(0).writeUtf8(value).writeByte(0)
        }
        return fields.hmacSha256(cacheSalt)
    }

    companion object {
        const val REFUSED = "上游返回 HTTP 412，已停止本次取流，请稍后再试"
        private val cacheSalt = ByteArray(32).also(java.security.SecureRandom()::nextBytes).toByteString()
        fun create(url: String, base: String, required: PlaybackHeaders?, agent: String): MorePlayStream {
            val target = url.toHttpUrl()
            val headers = mutableMapOf<String, String>()
            required?.values()?.forEach { (rawName, value) ->
                val name = rawName.lowercase(Locale.ROOT)
                if (name !in allowed) throw EmbyException("片源要求不支持的请求头：" +
                    (rawName.takeIf { it.matches(Regex("[A-Za-z0-9-]{1,64}")) } ?: "名称无效"))
                if (name in headers || value.isBlank() || value.any { it.code !in 32..126 })
                    throw EmbyException("片源请求头无效：$name")
                if (name in setOf("cookie", "authorization") && !target.isHttps && !sameOrigin(target, base.toHttpUrl()))
                    throw EmbyException("片源认证信息需要 HTTPS 取流地址")
                headers[name] = value
            }
            return MorePlayStream(target, headers, agent)
        }

        private val allowed = setOf("user-agent", "referer", "origin", "cookie", "authorization")
        fun sameOrigin(a: HttpUrl, b: HttpUrl) = a.scheme == b.scheme && a.host == b.host && a.port == b.port

        fun client(http: OkHttpClient): OkHttpClient = http.newBuilder().followRedirects(false).followSslRedirects(false)
            .cookieJar(okhttp3.CookieJar.NO_COOKIES).cache(null).addInterceptor(Interceptor { chain -> follow(chain) }).build()

        private fun follow(chain: Interceptor.Chain): Response {
            var request = chain.request()
            repeat(6) { hop ->
                val response = chain.proceed(request)
                val next = response.header("Location")?.let { request.url.resolve(it) }
                if (!response.isRedirect || next == null) return response
                response.close()
                if (hop == 5) throw IOException("片源重定向次数过多")
                request = if (sameOrigin(request.url, next)) request.newBuilder().url(next).build()
                else Request.Builder().url(next).method(request.method, null).apply {
                    for (key in listOf("Range", "Accept-Encoding", "User-Agent"))
                        request.header(key)?.let { header(key, it) }
                }.build()
            }
            error("unreachable")
        }
    }
}
