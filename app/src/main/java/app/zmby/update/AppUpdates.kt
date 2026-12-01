package app.zmby.update

import android.content.Context
import android.content.pm.PackageManager
import app.zmby.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object Current : UpdateState
    data class Available(val release: GithubRelease, val error: String? = null) : UpdateState
    data class Downloading(val release: GithubRelease, val percent: Int) : UpdateState
    data class Ready(val release: GithubRelease, val apk: File) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/** One foreground-initiated transfer per process, shared across settings screens. */
internal class AppUpdates(private val context: Context, client: OkHttpClient, private val scope: CoroutineScope) {
    private val http = client.newBuilder().followSslRedirects(false).callTimeout(10, TimeUnit.MINUTES).build()
    private val directory = context.cacheDir.resolve("updates")
    private val mutable = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state = mutable.asStateFlow()

    private fun request(url: String, accept: String) = Request.Builder().url(url)
        .header("User-Agent", "zmby/${BuildConfig.VERSION_NAME}").header("Accept", accept).build()

    // Called by the TV on the main thread. Set busy before launching, including for repeated OK presses.
    fun check() {
        if (mutable.value is UpdateState.Checking || mutable.value is UpdateState.Downloading) return
        mutable.value = UpdateState.Checking
        scope.launch(Dispatchers.IO) {
            try {
                http.newCall(request(GithubRelease.LATEST, "application/vnd.github+json")).execute().use { response ->
                    if (!response.isSuccessful) throw UpdateFailure(when (response.code) {
                        403, 429 -> "GitHub 暂时限制了查询，请稍后重试"
                        else -> "查询失败（HTTP ${response.code}）"
                    })
                    val release = GithubRelease.latest(response.body?.string().orEmpty(), BuildConfig.VERSION_NAME)
                    mutable.value = release?.let { UpdateState.Available(it) } ?: UpdateState.Current
                }
            } catch (e: Exception) {
                mutable.value = UpdateState.Failed((e as? UpdateFailure)?.message ?: if (e is IOException) "无法连接 GitHub，请检查网络或代理" else "无法读取 GitHub 版本信息")
            }
        }
    }

    fun download(mirror: String) {
        val release = (mutable.value as? UpdateState.Available)?.release ?: return
        mutable.value = UpdateState.Downloading(release, 0)
        scope.launch(Dispatchers.IO) {
            try {
                // Only this component writes this directory. Clear earlier downloads and interrupted transfers.
                directory.listFiles()?.forEach { it.delete() }
                val url = release.downloadUrl(DownloadMirror.normalize(mirror) ?: throw UpdateFailure("加速域名无效"))
                val apk = http.newCall(request(url, "application/octet-stream")).execute().use { response ->
                    if (!response.isSuccessful) throw UpdateFailure("下载失败（HTTP ${response.code}），请检查下载线路")
                    val body = response.body ?: throw UpdateFailure("安装包为空")
                    release.receive(body.byteStream(), directory) { mutable.value = UpdateState.Downloading(release, it) }
                }
                try {
                    verifyPackage(apk, release)
                } catch (e: Exception) {
                    apk.delete()
                    throw e
                }
                mutable.value = UpdateState.Ready(release, apk)
            } catch (e: Exception) {
                mutable.value = UpdateState.Available(release, (e as? UpdateFailure)?.message ?: "下载失败，请检查网络与可用空间后重试")
            }
        }
    }

    fun missing(ready: UpdateState.Ready) {
        mutable.compareAndSet(ready, UpdateState.Available(ready.release, "缓存的安装包已清除，请重新下载"))
    }

    private fun verifyPackage(file: File, release: GithubRelease) {
        val pm = context.packageManager
        val info = pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)
        if (info?.packageName != context.packageName || info.versionName != release.version || info.longVersionCode <= BuildConfig.VERSION_CODE)
            throw UpdateFailure("安装包与当前应用或版本不匹配")
        val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val signers = info.signingInfo?.apkContentsSigners.orEmpty().toSet()
        if (signers.isEmpty() || signers != installed.signingInfo?.apkContentsSigners.orEmpty().toSet())
            throw UpdateFailure("安装包与当前应用签名不同，无法覆盖安装")
    }
}
