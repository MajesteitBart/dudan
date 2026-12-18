package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PerceptionTest {
    private val monitors = listOf(
        HelperMonitor(primary = true),
        HelperMonitor(index = 1, x = -2560, width = 2560, scalePercent = 150),
    )
    private val studio = HelperWindow(32, "Coral survey", "ReefAtlas.exe", -2210, 76, 860, 850, 1, minimized = true)

    private fun resolve(vararg windows: HelperWindow) =
        MonitorNavigator.resolveInitialMonitor("Bring up the coral survey", monitors, windows.toList(), 0, 0)

    @Test fun restoredWindowIsDiscoverableByTitleAcrossDisplays() {
        val inventory = List(25) { studio.copy(title = "Other $it", hwnd = it + 1L) } + studio
        assertEquals(1, (resolve(*inventory.toTypedArray()) as MonitorNavigator.InitialMonitorResolution.Selected).monitorIndex)
        assertEquals(studio, MonitorNavigator.forPlanner("Coral survey", inventory).first())
        assertTrue(resolve(studio, studio.copy(hwnd = 33, monitorIndex = 0)) is MonitorNavigator.InitialMonitorResolution.Ambiguous)
    }

    @Test fun dialogWinsATieAndOldWindowPayloadsStillDecode() {
        val dialog = Json.decodeFromString<HelperWindow>(
            """{"hwnd":9,"title":"Coral survey","layer":"dialog","owner":32,"focused":true,"z_order":2}""",
        )
        assertEquals(2, dialog.zOrder)
        assertEquals(32L, dialog.owner)
        assertEquals(0, (resolve(studio, dialog) as MonitorNavigator.InitialMonitorResolution.Selected).monitorIndex)
        assertEquals("window", Json.decodeFromString<HelperWindow>("{}").layer)
    }
}
