package app.zmby.data

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/** One literal directory translation, scoped to a registry entry, never included in server exports. */
@Serializable
class WebDavMapping(
    val prefix: String,
    val directory: String,
    val username: String,
    private val password: String,
    val enabled: Boolean,
) {
    fun request(path: String?): Request? {
        if (!enabled || path == null || !path.startsWith(prefix)) return null
        val parts = path.removePrefix(prefix).split('/')
        require(parts.all { validPart(it) }) { "WebDAV 文件路径无效" }
        val url = requireNotNull(directory.toHttpUrlOrNull()).newBuilder()
        parts.forEach(url::addPathSegment)
        return Request.Builder().url(url.build()).apply {
            if (username.isNotEmpty()) header("Authorization", Credentials.basic(username, password, Charsets.UTF_8))
        }.build()
    }

    companion object {
        private fun validPart(part: String) = part.isNotEmpty() && part != "." && part != ".." &&
            '\\' !in part && part.none(Char::isISOControl)

        fun create(prefix: String, directory: String, user: String, password: String, enabled: Boolean, old: WebDavMapping? = null): WebDavMapping {
            val root = prefix.trim().trimEnd('/')
            require(root.startsWith('/') && root.drop(1).split('/').all(::validPart)) { "Emby 路径请填写绝对目录，如 /media/tv" }
            val raw = directory.trim()
            val base = raw.toHttpUrlOrNull()
            require(base != null && base.username.isEmpty() && base.password.isEmpty() && base.query == null &&
                base.fragment == null && '\\' !in raw && raw.none(Char::isISOControl)) { "请输入 HTTP 或 HTTPS 目录地址，账号和密码请分开填写" }
            val dir = base.toString().trimEnd('/') + "/"
            val login = user.trim()
            require(':' !in login && login.none(Char::isISOControl)) { "用户名无效" }
            require(login.isNotEmpty() || password.isEmpty()) { "请填写用户名" }
            val secret = when {
                password.isNotEmpty() || login.isEmpty() -> password
                old?.username == login && old.directory == dir -> old.password
                else -> throw IllegalArgumentException("请填写此地址的密码")
            }
            return WebDavMapping("$root/", dir, login, secret, enabled)
        }
    }
}

/** Accessed only on Dispatchers.IO. Like the Emby login, private to this app (allowBackup=false). */
class WebDavStore(context: Context) {
    private val updates = kotlinx.coroutines.flow.MutableStateFlow(0L)
    internal val changes = updates.asStateFlow()
    private val prefs by lazy { context.getSharedPreferences("webdav", Context.MODE_PRIVATE) }

    fun read(id: String): WebDavMapping? = prefs.getString(id, null)?.let {
        Json.decodeFromString(WebDavMapping.serializer(), it)
    }

    @android.annotation.SuppressLint("UseKtx") // KTX discards the commit result; callers need to know about I/O errors.
    fun save(id: String, mapping: WebDavMapping?) {
        val value = mapping?.let { Json.encodeToString(WebDavMapping.serializer(), it) }
        check(prefs.edit().putString(id, value).commit()) { "无法保存 WebDAV 映射" }
        updates.update { it + 1 }
    }

    fun retain(ids: Set<String>) {
        val removed = prefs.all.keys - ids
        if (removed.isNotEmpty()) prefs.edit { removed.forEach(::remove) }
    }
}
