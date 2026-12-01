package app.zmby.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

internal object DownloadMirror {
    val presets = listOf("gh-proxy.com", "gh-proxy.org", "hk.gh-proxy.com")

    /** Empty means GitHub. A mirror accepts the complete GitHub download URL after its origin. */
    fun normalize(input: String): String? {
        val value = input.trim()
        if (value.isEmpty()) return ""
        val authority = value.removePrefix("https://").removeSuffix("/")
        if (authority.isEmpty() || authority.any { it.isWhitespace() || it in "/@?#\\%" }) return null
        val url = "https://$authority".toHttpUrlOrNull() ?: return null
        return url.toString().removeSuffix("/")
    }

    fun error(input: String) = if (normalize(input) == null) "请填写 HTTPS 域名，可带端口，或留空使用 GitHub" else null
}

internal class UpdateFailure(message: String) : IOException(message)

internal data class GithubRelease(
    val version: String, val notes: String, val url: String, val size: Long, val sha256: String,
) {
    companion object {
        const val REPO = "zhenyuefu/zmby"
        const val LATEST = "https://api.github.com/repos/$REPO/releases/latest"
        private val versionPattern = Regex("""v?(\d+)\.(\d+)\.(\d+)""")
        private val digestPattern = Regex("sha256:([0-9a-fA-F]{64})")

        private fun numbers(version: String): List<Int> {
            val parts = versionPattern.matchEntire(version)?.groupValues?.drop(1)
                ?: throw UpdateFailure("无法识别版本号")
            return parts.map { it.toIntOrNull() ?: throw UpdateFailure("无法识别版本号") }
        }

        /** A current or newer installation needs no asset, even if an old release lacked a digest. */
        fun latest(body: String, installed: String): GithubRelease? {
            val release = Json.parseToJsonElement(body).jsonObject
            if (listOf("draft", "prerelease").any { release[it]?.jsonPrimitive?.content == "true" })
                throw UpdateFailure("GitHub 返回的版本不是正式版")
            val tag = release.getValue("tag_name").jsonPrimitive.content
            val newer = numbers(tag).zip(numbers(installed)).firstOrNull { it.first != it.second }
            if (newer == null || newer.first < newer.second) return null
            val version = tag.removePrefix("v")
            val name = "zmby-$version.apk"
            val asset = release["assets"]?.jsonArray?.map { it.jsonObject }?.singleOrNull {
                it["name"]?.jsonPrimitive?.content == name
            } ?: throw UpdateFailure("此版本尚未提供正式 APK")
            val url = "https://github.com/$REPO/releases/download/$tag/$name"
            val size = asset["size"]?.jsonPrimitive?.content?.toLongOrNull()
            val digest = digestPattern.matchEntire(asset["digest"]?.jsonPrimitive?.content.orEmpty())
            if (size == null || size !in 1L..256L * 1024 * 1024 || digest == null ||
                asset["browser_download_url"]?.jsonPrimitive?.content != url)
                throw UpdateFailure("GitHub 发布附件信息不完整，请稍后重试")
            return GithubRelease(version, release["body"]?.jsonPrimitive?.content.orEmpty(), url, size, digest.groupValues[1].lowercase())
        }
    }

    fun downloadUrl(mirror: String) = if (mirror.isEmpty()) url else "$mirror/$url"

    /** Publish a file only after every byte matches the asset described by GitHub. */
    fun receive(input: InputStream, directory: File, progress: (Int) -> Unit): File {
        directory.mkdirs()
        val part = File.createTempFile("download-", ".part", directory)
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var lastPercent = -1
            part.outputStream().buffered().use { out ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > size) throw UpdateFailure("安装包大小不符，请检查下载线路")
                    hash.update(buffer, 0, n)
                    out.write(buffer, 0, n)
                    val percent = (total * 100 / size).toInt()
                    if (lastPercent != percent) { progress(percent); lastPercent = percent }
                }
            }
            val actual = hash.digest().joinToString("") { "%02x".format(it) }
            if (total != size || actual != sha256) throw UpdateFailure("安装包校验失败，请更换下载线路后重试")
            val apk = directory.resolve("$sha256.apk")
            if (!part.renameTo(apk)) throw UpdateFailure("无法保存安装包，请检查存储空间")
            return apk
        } finally {
            part.delete()
        }
    }
}
