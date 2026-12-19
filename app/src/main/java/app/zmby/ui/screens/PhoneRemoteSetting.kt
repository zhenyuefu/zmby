package app.zmby.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import app.zmby.remote.RemoteAccess
import app.zmby.remote.PhonePage
import app.zmby.ui.components.*
import app.zmby.ui.theme.Z
import app.zmby.zmby
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@Composable
internal fun PhoneRemoteSetting(row: FocusRequester) {
    val remote = LocalContext.current.zmby.remote
    val phone by remote.phone.collectAsStateWithLifecycle()
    var pairing by remember { mutableStateOf(false) }
    var restore by remember { mutableStateOf(false) }
    SettingsGroup("手机连接") {
        ValueSetting(if (phone == null) "扫码设置与遥控" else "打开手机设置", phone?.let { "${it.label} · 已连接" },
            onClick = { if (phone == null) pairing = true else remote.show(PhonePage("settings")) },
            sub = if (phone == null) "仅在可信局域网使用" else "无需先断开即可再次扫码 · 仅在可信局域网使用",
            focusRequester = row)
        phone?.let {
            ValueSetting("重新扫码", null, onClick = { pairing = true }, sub = "新手机连接后替换当前设备")
            ValueSetting("断开手机", null, onClick = { row.requestFocus(); remote.disconnect() },
                sub = "断开当前已配对设备「${it.label}」")
        }
    }
    LaunchedEffect(pairing) {
        if (!pairing && restore) { row.requestWhenReady(); restore = false }
    }
    if (pairing) PhonePairDialog(onDismiss = { restore = true; pairing = false })
}

/** All QR entry points are invitations to the same controller. A paired phone receives a page request. */
@Composable
internal fun PhonePairDialog(
    page: PhonePage? = null, title: String = "设置与遥控", onRemote: (() -> Unit)? = null,
    onConnected: (() -> Unit)? = null, onDismiss: () -> Unit,
) {
    val remote = LocalContext.current.zmby.remote
    val phone by remote.phone.collectAsStateWithLifecycle()
    val original = remember { phone }
    val reuse = page != null && original != null
    LaunchedEffect(phone) {
        if (phone != null && (reuse || phone !== original)) {
            if (page != null) remote.show(page)
            (onConnected ?: onDismiss)()
        }
    }
    if (reuse) return
    val density = LocalDensity.current
    val cancel = remember { FocusRequester() }
    var url by remember { mutableStateOf<String?>(null) }
    var state by remember { mutableStateOf("正在启动…") }
    DisposableEffect(remote) { onDispose { remote.cancelPairing() } }
    LaunchedEffect(remote) {
        try {
            url = remote.open()
            delay(RemoteAccess.INVITE_MS)
            url = null
            state = "二维码已过期，请重新打开"
            remote.cancelPairing()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { state = "请检查电视的局域网连接" }
    }
    val close = onDismiss
    RemoteDialog(close, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        CompositionLocalProvider(LocalBackdrop provides null, LocalDensity provides density) {
            LaunchedEffect(Unit) { cancel.requestWhenReady() }
            Box(Modifier.fillMaxSize().background(Color(0xB3050608)), contentAlignment = Alignment.Center) {
                Row(Modifier.size(1200.dp, 620.dp).panelSurface(RoundedCornerShape(40.dp)).padding(60.dp),
                    horizontalArrangement = Arrangement.spacedBy(64.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(400.dp).background(Color.White, RoundedCornerShape(32.dp)).padding(36.dp),
                        contentAlignment = Alignment.Center) {
                        url?.let { QrCode(it, Modifier.fillMaxSize()) } ?: Text(state, color = Z.onFocus, fontSize = 22.sp)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                        Text("手机连接  ·  ${remote.tv}", fontSize = 22.sp, color = Z.textSecondary)
                        if (original != null) Text("当前连接保持可用 · ${original.label}", fontSize = 20.sp)
                        Text(if (original == null) "扫码$title" else "重新扫码连接",
                            fontSize = 40.sp, fontWeight = FontWeight.ExtraBold)
                        Text("一次连接，手机设置、选片和遥控随时切换", fontSize = 21.sp)
                        Text("5 分钟内单次有效 · 仅在可信局域网使用", fontSize = 22.sp)
                        if (original != null) Text("取消或过期不影响当前遥控。新页面连接成功后才会替换原连接。",
                            fontSize = 20.sp, lineHeight = 30.sp, color = Z.textSecondary)
                        if (url != null) Text("●  等待扫码 · 连接成功自动关闭", color = Color(0xFFFBBF24), fontSize = 19.sp)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            GlassButton("取消", close, Modifier.focusRequester(cancel), label = "手机遥控 取消")
                            if (onRemote != null) GlassButton("遥控器输入", onRemote)
                            else Text("按遥控器返回键也可取消", fontSize = 18.sp, color = Z.textSecondary)
                        }
                    }
                }
            }
        }
    }
}
