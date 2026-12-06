package app.zmby.ui

import android.app.Activity
import android.app.Dialog
import android.view.KeyEvent
import android.view.KeyEvent.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class)
class RemoteKeyFilterTest {
    private val filter = RemoteKeyFilter()

    private fun event(
        action: Int, down: Long, at: Long = down, key: Int = KEYCODE_DPAD_CENTER,
        device: Int = 1, repeat: Int = 0,
    ) = KeyEvent(down, at, action, key, repeat, 0, device, 0)

    @Test fun bounceIsConsumedThroughReleaseEvenAfterTheWindowExpires() {
        assertFalse(filter.consumes(event(ACTION_DOWN, 100)))
        assertFalse(filter.consumes(event(ACTION_UP, 100, 115)))
        assertTrue(filter.consumes(event(ACTION_DOWN, 140)))
        assertTrue(filter.consumes(event(ACTION_DOWN, 140, 640, repeat = 1)))
        assertTrue(filter.consumes(event(ACTION_UP, 140, 650)))
        assertFalse(filter.consumes(event(ACTION_DOWN, 700)))
    }

    @Test fun acceptedDownStartsTheWindowAndBouncesDoNotExtendIt() {
        assertFalse(filter.consumes(event(ACTION_DOWN, 100)))
        assertFalse(filter.consumes(event(ACTION_UP, 100, 110)))
        assertTrue(filter.consumes(event(ACTION_DOWN, 179)))
        assertTrue(filter.consumes(event(ACTION_UP, 179)))
        assertFalse(filter.consumes(event(ACTION_DOWN, 180)))
        assertFalse(filter.consumes(event(ACTION_UP, 180, 190)))
    }

    @Test fun duplicateDownOfAnOpenPressKeepsItsSingleRelease() {
        assertFalse(filter.consumes(event(ACTION_DOWN, 100)))
        assertTrue(filter.consumes(event(ACTION_DOWN, 100, 105)))
        assertFalse(filter.consumes(event(ACTION_UP, 100, 110)))
    }

    @Test fun earlyRepeatIsFilteredAndHeldKeyStillScrollsAndReleases() {
        val key = KEYCODE_DPAD_RIGHT
        assertFalse(filter.consumes(event(ACTION_DOWN, 100, key = key)))
        assertTrue(filter.consumes(event(ACTION_DOWN, 100, 120, key, repeat = 1)))
        assertFalse(filter.consumes(event(ACTION_DOWN, 100, 550, key, repeat = 2)))
        assertFalse(filter.consumes(event(ACTION_DOWN, 100, 575, key, repeat = 3)))
        assertFalse(filter.consumes(event(ACTION_UP, 100, 590, key)))
        assertFalse(filter.consumes(event(ACTION_DOWN, 600, key = key)))
    }

    @Test fun alternatingKeysSeparateDevicesAndTextEntryAreIndependent() {
        for ((time, key) in listOf(100L to KEYCODE_BACK, 105L to KEYCODE_MENU, 110L to KEYCODE_BACK)) {
            assertFalse(filter.consumes(event(ACTION_DOWN, time, key = key)))
            assertFalse(filter.consumes(event(ACTION_UP, time, key = key)))
        }
        assertFalse(filter.consumes(event(ACTION_DOWN, 115, key = KEYCODE_BACK, device = 2)))
        repeat(2) {
            assertFalse(filter.consumes(event(ACTION_DOWN, 120L + it, key = KEYCODE_A)))
            assertFalse(filter.consumes(event(ACTION_UP, 120L + it, key = KEYCODE_A)))
        }
    }

    @Test fun aConfirmThatOpensADialogDoesNotAlsoActivateItsSelection() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val accepted = mutableListOf<Int>()
        activity.window.filterRemoteKeys { accepted.add(it.action) }
        activity.window.callback.dispatchKeyEvent(event(ACTION_DOWN, 100))
        activity.window.callback.dispatchKeyEvent(event(ACTION_UP, 100, 115))
        val dialog = Dialog(activity)
        dialog.setOnKeyListener { _, _, event ->
            accepted.add(event.action)
            true
        }
        dialog.show()
        val dialogWindow = requireNotNull(dialog.window)
        dialogWindow.filterRemoteKeys()
        assertTrue(dialogWindow.callback.dispatchKeyEvent(event(ACTION_DOWN, 140)))
        assertTrue(dialogWindow.callback.dispatchKeyEvent(event(ACTION_UP, 140, 145)))
        dialogWindow.callback.dispatchKeyEvent(event(ACTION_DOWN, 300))
        dialogWindow.callback.dispatchKeyEvent(event(ACTION_UP, 300, 315))
        assertEquals(listOf(ACTION_DOWN, ACTION_UP, ACTION_DOWN, ACTION_UP), accepted)
        dialog.dismiss()
    }
}
