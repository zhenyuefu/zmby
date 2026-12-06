package app.zmby.ui

import android.view.KeyEvent
import android.view.Window

/** Used on the UI thread. All app windows share the history, including newly opened dialogs. */
internal val remoteKeyFilter = RemoteKeyFilter()

internal class RemoteKeyFilter {
    private class Device {
        var lastKey = KeyEvent.KEYCODE_UNKNOWN
        var lastDown = 0L
        var lastPressOpen = false
        val suppressedDowns = mutableMapOf<Int, Long>()
    }

    private val devices = mutableMapOf<Int, Device>()

    fun consumes(event: KeyEvent): Boolean {
        val key = event.keyCode
        val newPress = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        if (!isRemoteControl(key)) {
            if (newPress) devices[event.deviceId]?.lastKey = KeyEvent.KEYCODE_UNKNOWN
            return false
        }

        if (newPress) {
            val device = devices.getOrPut(event.deviceId) { Device() }
            if (key == device.lastKey && event.eventTime - device.lastDown in 0L until DEBOUNCE_MS) {
                // A duplicate copy of the original DOWN still has just one matching UP.
                if (!device.lastPressOpen || event.downTime != device.lastDown) {
                    device.suppressedDowns[key] = event.downTime
                }
                return true
            }
            device.lastKey = key
            device.lastDown = event.eventTime
            device.lastPressOpen = true
            device.suppressedDowns.remove(key)
            return false
        }

        // Match the entire rejected press, even if focus changed or its release arrives much later.
        val device = devices[event.deviceId] ?: return false
        if (device.suppressedDowns[key] != event.downTime) {
            if (key == device.lastKey && event.action == KeyEvent.ACTION_UP) device.lastPressOpen = false
            // Some remotes report the bounce as a repeat before a hold has even started.
            return event.action == KeyEvent.ACTION_DOWN && !event.isLongPress &&
                event.eventTime - event.downTime in 0L until DEBOUNCE_MS
        }
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> {
                device.suppressedDowns.remove(key)
                true
            }
            else -> false
        }
    }

    private companion object {
        const val DEBOUNCE_MS = 80L

        fun isRemoteControl(key: Int) = when (key) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> true
            else -> false
        }
    }
}

internal fun Window.filterRemoteKeys(onAccepted: (KeyEvent) -> Unit = {}): () -> Unit {
    val original = callback
    val filtered = object : Window.Callback by original {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (remoteKeyFilter.consumes(event)) return true
            onAccepted(event)
            return original.dispatchKeyEvent(event)
        }
    }
    callback = filtered
    return { if (callback === filtered) callback = original }
}
