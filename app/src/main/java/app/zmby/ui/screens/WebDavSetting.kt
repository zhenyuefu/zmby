package app.zmby.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.background
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.zmby.remote.PhonePage
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.tv.material3.Text
import app.zmby.data.WebDavMapping
import app.zmby.ui.components.*
import app.zmby.ui.rememberInitialFocus
import app.zmby.ui.theme.Z
import app.zmby.zmby
import kotlinx.coroutines.*

@Composable
internal fun WebDavSetting(server: String) = key(server) {
    val store = LocalContext.current.zmby.webDav
    var saved by remember { mutableStateOf<WebDavMapping?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf(false) }
    val revision by store.changes.collectAsStateWithLifecycle()
    LaunchedEffect(server, revision) {
        saved = withContext(Dispatchers.IO) { store.read(server) }
        loaded = true
    }
    val status = when (saved?.enabled) { true -> "已启用"; false -> "已停用"; null -> "未配置" }
    ValueSetting("WebDAV 映射", status, onClick = { if (loaded) open = true }, sub = "命中路径时从 NAS 读取视频")
    if (open) {
        val scope = rememberCoroutineScope()
        var enabled by remember { mutableStateOf(saved?.enabled ?: true) }
        var prefix by remember { mutableStateOf(saved?.prefix.orEmpty()) }
        var directory by remember { mutableStateOf(saved?.directory.orEmpty()) }
        var user by remember { mutableStateOf(saved?.username.orEmpty()) }
        var password by remember { mutableStateOf("") }
        var error by remember { mutableStateOf<String?>(null) }
        var saving by remember { mutableStateOf(false) }
        fun close() { if (!saving) open = false }
        fun save(remove: Boolean = false) {
            if (saving) return
            saving = true
            scope.launch {
                try {
                    saved = withContext(Dispatchers.IO) {
                        val mapping = if (remove) null else WebDavMapping.create(prefix, directory, user, password, enabled, saved)
                        store.save(server, mapping)
                        mapping
                    }
                    open = false
                } catch (e: CancellationException) { throw e }
                catch (e: IllegalArgumentException) { error = e.message }
                catch (_: Exception) { error = "无法保存 WebDAV 映射" }
                finally { saving = false }
            }
        }
        var mobile by remember { mutableStateOf(false) }
        if (mobile) {
            PhonePairDialog(PhonePage("webDav", server), "设置 WebDAV",
                onConnected = { mobile = false; close() }, onDismiss = { mobile = false })
        } else {
            // Android Dialog otherwise restores the system density instead of the 1920×1080 TV canvas.
            val density = LocalDensity.current
            val name = LocalContext.current.zmby.registry.get(server)?.name.orEmpty()
            RemoteDialog(::close, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
                securePolicy = SecureFlagPolicy.SecureOn)) {
                CompositionLocalProvider(LocalDensity provides density, LocalBackdrop provides null) {
                    Box(Modifier.fillMaxSize().background(Color(0xB3050608)), contentAlignment = Alignment.Center) {
                        Column(Modifier.width(940.dp).heightIn(max = 930.dp).panelSurface(RoundedCornerShape(32.dp)).verticalScroll(rememberScrollState()).padding(36.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                                Text("WebDAV 映射", fontSize = 34.sp)
                                Text(name, Modifier.weight(1f), fontSize = 20.sp, color = Z.textSecondary, maxLines = 1)
                                GlassButton("手机设置", { mobile = true }, glyph = Glyph.Qr, height = 56.dp, fontSize = 21)
                            }
                            Text("命中 Emby 路径前缀时直接从 NAS 读取视频，读取失败不自动换源", fontSize = 20.sp, color = Z.textTertiary)
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("启用", Modifier.weight(1f), fontSize = 21.sp)
                                ToggleButton(enabled, { enabled = !enabled }, label = "启用 WebDAV 映射")
                            }
                            Field("Emby 路径前缀", prefix, { prefix = it }, KeyboardType.Text, "/media/tv", height = 58.dp, fontSize = 22, initialFocus = rememberInitialFocus(server))
                            Field("WebDAV 目录", directory, { directory = it }, KeyboardType.Uri, "https://nas.example.com:5006/video/tv/", height = 58.dp, fontSize = 22)
                            Field("用户名", user, { user = it }, KeyboardType.Text, height = 58.dp, fontSize = 22)
                            Field(if (saved?.username.isNullOrEmpty()) "密码" else "密码（留空沿用已保存密码）",
                                password, { password = it }, KeyboardType.Password, secret = true, last = true, height = 58.dp, fontSize = 22)
                            error?.let { Text(it, fontSize = 20.sp, color = Z.warn) }
                            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                                GlassButton("保存", { save() })
                                if (saved != null) GlassButton("移除", { save(true) })
                                GlassButton("取消", ::close)
                            }
                        }
                    }
                }
            }
        }
    }
}
