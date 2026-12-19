package app.zmby.ui.screens

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import app.zmby.data.*
import app.zmby.ui.*
import app.zmby.ui.components.*
import app.zmby.ui.theme.Z
import app.zmby.zmby
import com.google.zxing.*
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.*

@Composable
fun ImportScreen(onDone: () -> Unit, onBackup: () -> Unit = {}, backupTab: Boolean = false) {
    val remote = LocalContext.current.zmby.remote
    val transfer by remote.transfers.collectAsStateWithLifecycle()
    var opening by remember { mutableStateOf(true) }
    if (opening || transfer == null) {
        PhonePairDialog(app.zmby.remote.PhonePage(if (backupTab) "backup" else "import"),
            if (backupTab) "备份与恢复" else "添加服务器", onConnected = { opening = false }, onDismiss = onDone)
        return
    }
    val session = transfer ?: return
    val results by session.results.collectAsStateWithLifecycle()
    val progress by session.progress.collectAsStateWithLifecycle()
    val activity by session.activity.collectAsStateWithLifecycle()
    val done = rememberInitialFocus(session)
    Column(Modifier.fillMaxSize().padding(horizontal = 80.dp, vertical = 56.dp), verticalArrangement = Arrangement.spacedBy(32.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Text(if (backupTab) "备份与恢复" else "添加服务器", fontSize = 44.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            GlassButton("在手机上打开", { remote.show(app.zmby.remote.PhonePage(if (backupTab) "backup" else "import")) })
            if (!backupTab) GlassButton("备份与恢复", onBackup)
            GlassButton("完成", onDone, Modifier.focusRequester(done))
        }
        Text("手机已连接 · 在手机上继续操作", fontSize = 26.sp)
        Text(progress.ifBlank { "返回电视后，仍可在手机上设置和遥控" }, fontSize = 22.sp, color = Z.textSecondary)
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            activity.asReversed().take(4).forEach { Text(it, fontSize = 20.sp) }
            results.asReversed().take(30).forEach { result ->
                Text(listOf(result.label, result.lineName, result.message.substringAfterLast(" · ")).filter(String::isNotBlank).joinToString(" · "),
                    fontSize = 21.sp, color = if (result.ok) Z.textSecondary else Z.warn)
            }
        }
    }
}

/** A browser cannot confirm its own export or restore, even if it left the transfer screen. */
@Composable
internal fun PhoneApproval() {
    val remote = LocalContext.current.zmby.remote
    val session = remote.transfers.collectAsStateWithLifecycle().value ?: return
    val request = session.pending.collectAsStateWithLifecycle().value ?: return
    var now by remember(request) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(request) { while (true) { delay(1000); now = System.currentTimeMillis() } }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val refuse = { session.answer(request.id, false) }
    RemoteDialog(refuse, androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides density, LocalBackdrop provides null) {
            ApprovalPanel(request, now) { session.answer(request.id, it) }
        }
    }
}

/**
 * A backup or restore asked for from another device: the page waits for the remote. Refuse has the
 * focus first and back refuses too; the countdown ends in a refusal on the session's side.
 */
@Composable
private fun ApprovalPanel(request: Approval, now: Long, onAnswer: (Boolean) -> Unit) {
    val refuse = remember { FocusRequester() }
    LaunchedEffect(request.id) { withFrameNanos { }; runCatching { refuse.requestFocus() } }
    BackHandler { onAnswer(false) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(Modifier.width(1000.dp).groupCard(RoundedCornerShape(36.dp)).padding(56.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
            Text(request.title, fontSize = 40.sp, fontWeight = FontWeight.ExtraBold)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                HealthDot(Health.Warn)
                Text("请求来自 ${request.device}", fontSize = 24.sp)
            }
            request.lines.forEach { Text(it, fontSize = 22.sp, color = Z.textSecondary) }
            Text("如果不是你本人在手机或电脑上操作，请拒绝。${((request.expiresAt - now) / 1000).coerceAtLeast(0)} 秒后自动拒绝。", fontSize = 20.sp, color = Z.warn)
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp), modifier = Modifier.padding(top = 18.dp)) {
                GlassButton("拒绝", { onAnswer(false) }, Modifier.focusRequester(refuse))
                GlassButton("允许", { onAnswer(true) })
            }
        }
    }
}

@Composable
internal fun QrCode(text: String, modifier: Modifier) {
    val matrix: BitMatrix = remember(text) {
        QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0))
    }
    Canvas(modifier) {
        val cell = size.minDimension / matrix.width
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
            if (matrix[x, y]) drawRect(Z.onFocus, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
        }
    }
}
