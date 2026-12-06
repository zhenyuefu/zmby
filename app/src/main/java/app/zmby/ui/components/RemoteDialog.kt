package app.zmby.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.zmby.ui.filterRemoteKeys

@Composable
internal fun RemoteDialog(onDismissRequest: () -> Unit, properties: DialogProperties, content: @Composable () -> Unit) {
    Dialog(onDismissRequest, properties) {
        val window = (LocalView.current.parent as DialogWindowProvider).window
        DisposableEffect(window) { onDispose(window.filterRemoteKeys()) }
        content()
    }
}
