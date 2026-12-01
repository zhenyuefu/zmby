package app.zmby.ui.screens

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.core.net.toUri
import android.provider.Settings
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import app.zmby.ui.components.SettingsGroup
import app.zmby.ui.components.ValueSetting
import app.zmby.ui.theme.Z
import app.zmby.update.UpdateState
import app.zmby.zmby
import java.util.Locale

@Composable
internal fun UpdateSettings() {
    val context = LocalContext.current
    val app = context.zmby
    val scope = rememberCoroutineScope()
    val updates = app.updates
    val state by updates.state.collectAsStateWithLifecycle()
    val current = state
    var installHint by remember(current) { mutableStateOf<String?>(null) }
    val release = when (current) {
        is UpdateState.Available -> current.release
        is UpdateState.Downloading -> current.release
        is UpdateState.Ready -> current.release
        else -> null
    }
    val action = when (current) {
        UpdateState.Idle -> "检查更新"
        UpdateState.Checking -> "正在检查…"
        UpdateState.Current -> "再次检查"
        is UpdateState.Failed -> "重新检查"
        is UpdateState.Available -> if (current.error == null) "下载更新" else "重试下载"
        is UpdateState.Downloading -> "下载中 ${current.percent}%"
        is UpdateState.Ready -> "安装更新"
    }
    val status = when (current) {
        UpdateState.Current -> "已是最新版本"
        is UpdateState.Failed -> current.message
        is UpdateState.Available -> current.error
        is UpdateState.Ready -> installHint ?: "校验通过，按确认打开系统安装器"
        else -> null
    }
    SettingsGroup("在线更新") {
        ValueSetting(release?.let { "zmby ${it.version}" } ?: "GitHub 正式版", action, sub = status,
            warn = current is UpdateState.Failed || (current is UpdateState.Available && current.error != null),
            onClick = {
                when (current) {
                    is UpdateState.Available -> updates.download(app.settings.updateMirror.value)
                    is UpdateState.Downloading, UpdateState.Checking -> Unit
                    is UpdateState.Ready -> scope.launch {
                        try {
                            if (!context.packageManager.canRequestPackageInstalls()) {
                                installHint = "允许 zmby 安装应用后，返回此处再按安装"
                                context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()))
                            } else if (!withContext(Dispatchers.IO) { current.apk.isFile }) {
                                updates.missing(current)
                            } else {
                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", current.apk)
                                context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                            }
                        } catch (_: ActivityNotFoundException) {
                            installHint = "设备未提供安装入口，请在系统设置中检查安装权限"
                        } catch (_: SecurityException) {
                            installHint = "系统拒绝安装，请检查安装权限"
                        }
                    }
                    else -> updates.check()
                }
            })
        if (current is UpdateState.Available || current is UpdateState.Ready) {
            ValueSetting("重新检查版本", null, onClick = updates::check)
        }
        if (release != null) {
            val size = String.format(Locale.ROOT, "%.1f MiB", release.size / 1048576.0)
            Text("安装包 $size" + release.notes.trim().take(1200).takeIf { it.isNotEmpty() }?.let { "\n$it" }.orEmpty(),
                fontSize = 18.sp, lineHeight = 25.sp, color = Z.textSecondary, maxLines = 8,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp))
        }
    }
}
