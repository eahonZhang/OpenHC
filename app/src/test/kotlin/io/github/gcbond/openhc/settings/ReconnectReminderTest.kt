package io.github.gcbond.openhc.settings

import io.github.gcbond.openhc.wireless.WirelessPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReconnectReminderTest {
    private val base = mapOf(
        PendingSetting.CLARITY to "standard",
        PendingSetting.UI_SCALE to "100",
        PendingSetting.WIRELESS_MODE to "direct",
        PendingSetting.SCAN_PAUSE to "false",
    )

    private fun after(vararg changes: Pair<PendingSetting, String>) = base + changes

    @Test
    fun nothingToSayWhenNoConnectionIsRunning() {
        val changed = ReconnectReminder.changed(base, after(PendingSetting.CLARITY to "high"), wirelessActive = false)
        assertTrue(changed.isEmpty())
    }

    @Test
    fun listsChangedItemsInPageOrder() {
        val changed = ReconnectReminder.changed(
            base,
            after(PendingSetting.UI_SCALE to "85", PendingSetting.CLARITY to "high"),
            wirelessActive = true,
        )
        assertEquals(listOf(PendingSetting.UI_SCALE, PendingSetting.CLARITY), changed)
    }

    @Test
    fun changedBackToTheSameValueIsNotAChange() {
        assertTrue(ReconnectReminder.changed(base, after(), wirelessActive = true).isEmpty())
    }

    @Test
    fun turningScanPauseOffIsImmediateButTurningItOnWaits() {
        val on = after(PendingSetting.SCAN_PAUSE to "true")
        assertEquals(listOf(PendingSetting.SCAN_PAUSE), ReconnectReminder.changed(base, on, wirelessActive = true))
        assertTrue(ReconnectReminder.changed(on, base, wirelessActive = true).isEmpty())
    }

    @Test
    fun whichPhasesHaveAlreadyReadTheSettings() {
        assertTrue(ReconnectReminder.wirelessUsesOldSettings(WirelessPhase.WAITING_FOR_SCAN))
        assertTrue(ReconnectReminder.wirelessUsesOldSettings(WirelessPhase.PROJECTING))
        assertFalse(ReconnectReminder.wirelessUsesOldSettings(WirelessPhase.IDLE))
        assertFalse(ReconnectReminder.wirelessUsesOldSettings(WirelessPhase.STOPPING))
    }
}
