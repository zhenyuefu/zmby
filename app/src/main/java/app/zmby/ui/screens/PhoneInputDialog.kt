package app.zmby.ui.screens

import androidx.compose.runtime.Composable
import app.zmby.ZmbyApp
import app.zmby.data.InputField
import app.zmby.data.InputSession
import app.zmby.emby.UaMode
import app.zmby.log.ZLog

/** How a field is checked and where a good value goes (ui-spec §2.13). [server] is for the User-Agent. */
internal fun ZmbyApp.inputTarget(field: InputField, server: String? = null): Pair<suspend (String) -> String?, (String) -> Unit> = when (field) {
    InputField.UpdateMirror -> Pair(
        { app.zmby.update.DownloadMirror.error(it) },
        { settings.updateMirror.set(it) },
    )
    InputField.TmdbApiBase -> Pair(
        { v -> app.zmby.catalog.TmdbEndpoint.check(v) },
        { v -> settings.tmdbApiBase.set(v) },
    )
    InputField.TmdbToken -> Pair(
        { v -> catalog.verifyToken(v) },
        { v -> ZLog.secret(v); settings.tmdbToken.set(v) },
    )
    InputField.DanmuApiBase -> Pair(
        { v -> app.zmby.danmu.DanmuEndpoint.checkBase(v) },
        { v -> app.zmby.danmu.DandanplayApi.url(v, "/api/v2/match", emptyList()); settings.danmuApiBase.set(v) },
    )
    InputField.DanmuAppId -> Pair(
        { v -> app.zmby.danmu.DanmuEndpoint.checkCredential(v) },
        { v -> settings.danmuAppId.set(v) },
    )
    InputField.DanmuAppSecret -> Pair(
        { v -> app.zmby.danmu.DanmuEndpoint.checkCredential(v) },
        { v -> ZLog.secret(v); settings.danmuAppSecret.set(v) },
    )
    InputField.PublicMetaDbKey -> Pair(
        { v -> if (v.length < 8 || v.length > 512) "密钥长度不对，请检查是否复制完整" else null },
        { v -> ZLog.secret(v); settings.publicMetaDbKey.set(v) },
    )
    InputField.VersionPattern -> Pair(
        { v -> versionPatternError(v) },
        { v -> settings.versionPattern.set(v) },
    )
    // Check and append under one registry lock so racing submissions get the actual save result.
    InputField.ServerLine -> Pair(
        { value -> registry.addLine(requireNotNull(server), value) },
        {},
    )
    InputField.UserAgent -> Pair(
        { v -> InputSession.checkUserAgent(v) },
        { v -> server?.let { library.setUa(it, UaMode.Custom, v) } },
    )
}

/** Why a typed 版本偏好正则 cannot be used; blank (off) is fine. */
internal fun versionPatternError(raw: String): String? =
    if (raw.isNotBlank() && app.zmby.aggregate.VersionPrefs.pattern(raw) == null) "这个正则无效，请检查括号与转义" else null

@Composable
fun PhoneInputDialog(field: InputField, server: String? = null, onDismiss: () -> Unit, onRemote: (() -> Unit)? = null) {
    PhonePairDialog(app.zmby.remote.PhonePage("field", server, field.name), "填写${field.title}", onRemote, onDismiss = onDismiss)
}
