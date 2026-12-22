package nl.bartvandermeeren.dudan.desktop.platform

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.desktop.DesktopSettings
import nl.bartvandermeeren.dudan.desktop.shot
import nl.bartvandermeeren.dudan.desktop.waitForText
import nl.bartvandermeeren.dudan.ui.DudanSurface
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import nl.bartvandermeeren.dudan.ui.extras.PreferencePage
import nl.bartvandermeeren.dudan.ui.settings.SettingsScreen
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import nl.bartvandermeeren.dudan.ui.theme.LocalDark
import nl.bartvandermeeren.dudan.ui.theme.LocalReduceTransparency
import nl.bartvandermeeren.dudan.ui.theme.LocalSystemAppearance
import nl.bartvandermeeren.dudan.ui.theme.resolveDarkTheme
import org.jetbrains.skiko.SystemTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class SystemAppearanceTest {
    private class Fake(var dark: Boolean = true, var solid: Boolean = false) : SystemAppearance {
        var reads = 0
        var solidReads = 0
        override fun dark() = dark.also { reads++ }
        override fun reduceTransparency() = solid.also { solidReads++ }
    }

    /** A missing library is an Error, not an Exception. */
    private object Broken : SystemAppearance {
        override fun dark(): Boolean = throw UnsatisfiedLinkError("no library")
        override fun reduceTransparency(): Boolean = throw IllegalStateException("no answer")
    }

    @Test
    fun eachSystemHasItsOwnReader() {
        assertSame(WindowsAppearance, SystemAppearance.of(HostOs.Windows))
        assertTrue(SystemAppearance.of(HostOs.MacOS) is MacAppearance)
        val other = SystemAppearance.of(HostOs.Other)
        assertTrue(other.dark())
        assertFalse(other.reduceTransparency())
        assertFalse(other.reduceMotion())
    }

    @Test
    fun macLooksDarkUnlessItSaysLight() {
        assertTrue(MacAppearance(theme = { SystemTheme.DARK }).dark())
        // Skiko answers this for a missing AppleInterfaceStyle, which is how macOS says light, by day with Auto too.
        assertFalse(MacAppearance(theme = { SystemTheme.LIGHT }).dark())
        assertTrue(MacAppearance(theme = { SystemTheme.UNKNOWN }).dark())
    }

    @Test
    fun macAccessibilitySettingsAreReadOneByOne() {
        fun mac(vararg on: String) = MacAppearance(displayOption = { it.removePrefix("accessibilityDisplayShould") in on })
        assertFalse(mac().reduceTransparency())
        assertTrue(mac("ReduceTransparency").reduceTransparency())
        assertTrue(mac("IncreaseContrast").reduceTransparency())
        assertFalse(mac("ReduceMotion").reduceTransparency())
        assertTrue(mac("ReduceMotion").reduceMotion())
        assertFalse(mac("ReduceTransparency", "IncreaseContrast").reduceMotion())
    }

    @Test
    fun onlySystemModeAsksTheSystem() {
        val system = Fake(dark = false)
        assertFalse(resolveDarkTheme("light", system))
        assertTrue(resolveDarkTheme("dark", system))
        assertTrue(resolveDarkTheme(null, system))
        assertEquals(0, system.reads)
        assertFalse(resolveDarkTheme("system", system))
        system.dark = true
        assertTrue(resolveDarkTheme("system", system))
        assertTrue(resolveDarkTheme("system", Broken))
    }

    @Test
    fun theThemeFollowsAChangeWhileDudanRuns() = runDesktopComposeUiTest {
        val system = Fake(dark = true)
        var dark: Boolean? = null
        var solid: Boolean? = null
        mainClock.autoAdvance = false
        setContent {
            CompositionLocalProvider(LocalSystemAppearance provides system) {
                DudanTheme(themeMode = "system") {
                    dark = LocalDark.current
                    solid = LocalReduceTransparency.current
                }
            }
        }
        assertEquals(true to false, dark to solid)
        system.dark = false
        system.solid = true
        mainClock.advanceTimeBy(5_100)
        assertEquals(false to true, dark to solid)
        system.dark = true
        system.solid = false
        mainClock.advanceTimeBy(5_100)
        assertEquals(true to false, dark to solid)
    }

    /** A fixed theme looks once, when it is first drawn, and only "system" keeps looking. */
    @Test
    fun aFixedThemeDoesNotKeepAskingTheSystem() = runDesktopComposeUiTest {
        val system = Fake(dark = true)
        var mode by mutableStateOf("dark")
        var dark: Boolean? = null
        mainClock.autoAdvance = false
        setContent {
            CompositionLocalProvider(LocalSystemAppearance provides system) {
                DudanTheme(themeMode = mode) { dark = LocalDark.current }
            }
        }
        fun switchTo(next: String) {
            mode = next
            mainClock.advanceTimeByFrame()
            waitForIdle()
        }
        assertEquals(1, system.reads)
        listOf("dark", "light", "dark").forEach { fixed ->
            switchTo(fixed)
            val solidReads = system.solidReads
            mainClock.advanceTimeBy(15_300)
            assertEquals(fixed == "dark", dark)
            assertEquals("$fixed: no more than the first look", 1, system.reads)
            // The clock did run: contrast is watched in every theme.
            assertEquals(solidReads + 3, system.solidReads)
        }

        switchTo("system")
        assertEquals(2, system.reads)
        mainClock.advanceTimeBy(5_100)
        assertEquals(3, system.reads)
        switchTo("light")
        mainClock.advanceTimeBy(15_300)
        assertEquals("light again: the checks stop", 3, system.reads)
    }

    @Test
    fun aChosenThemeStaysAndABrokenReadFallsBackToDark() = runDesktopComposeUiTest {
        var chosen: Boolean? = null
        var broken: Boolean? = null
        var solid: Boolean? = null
        mainClock.autoAdvance = false
        setContent {
            CompositionLocalProvider(LocalSystemAppearance provides Fake(dark = true)) {
                DudanTheme(themeMode = "light") { chosen = LocalDark.current }
            }
            CompositionLocalProvider(LocalSystemAppearance provides Broken) {
                DudanTheme(themeMode = "system") {
                    broken = LocalDark.current
                    solid = LocalReduceTransparency.current
                }
            }
        }
        repeat(2) {
            assertEquals(false, chosen)
            assertEquals(true, broken)
            assertEquals(false, solid)
            mainClock.advanceTimeBy(5_100)
        }
    }

    /** Settings names the system's own setting, and shows the look it asks for. */
    @Test
    fun settingsSayWhatElseTurnsTransparencyOff() {
        val windows = object : SystemAppearance { override fun dark() = false }
        val mac = MacAppearance(theme = { SystemTheme.LIGHT }, displayOption = { it.endsWith("IncreaseContrast") })
        listOf(
            Triple(windows, "en-US", "Solid panels instead of frosted glass. Also on with a Windows contrast theme."),
            Triple(windows, "nl-NL", "Effen panelen in plaats van matglas. Staat ook aan met een contrastthema van Windows."),
            Triple(mac, "en-US", "Solid panels instead of frosted glass. Also on with Reduce transparency or Increase contrast in macOS."),
            Triple(mac, "nl-NL", "Effen panelen in plaats van matglas. Staat ook aan met Verminder doorzichtigheid of Verhoog contrast in macOS."),
        ).forEach { (system, language, detail) ->
            val locale = Locale.getDefault()
            val profile = Files.createTempDirectory("dudan-appearance").toFile()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            Locale.setDefault(Locale.forLanguageTag(language))
            try {
                runDesktopComposeUiTest(width = 900, height = 900) {
                    val store = DesktopSettings(profile)
                    runBlocking { store.setThemeMode("system") }
                    val vm = MainViewModel(store, scope)
                    vm.browseTargets.preference = PreferencePage.Appearance
                    setContent {
                        CompositionLocalProvider(LocalSystemAppearance provides system) {
                            DudanSurface(vm, remember { OverlayHost() }) { SettingsScreen(vm, vm.settings.collectAsState().value, onBack = {}) }
                        }
                    }
                    waitForText(detail)
                    onNodeWithText(detail).performScrollTo()
                    shot("appearance-${if (system === mac) "mac" else "windows"}-$language")
                }
            } finally {
                scope.cancel()
                profile.deleteRecursively()
                Locale.setDefault(locale)
            }
        }
    }

    /** Whatever this Mac is set to: the real reads must answer, without the guard around them in the theme. */
    @Test
    fun aRealMacAnswers() {
        assumeTrue(HostOs.current == HostOs.MacOS)
        val mac = SystemAppearance.of(HostOs.MacOS)
        mac.dark()
        mac.reduceTransparency()
        mac.reduceMotion()
        // One setting that is on hides the next from the line above, so every getter dudan uses is also asked by itself.
        val getters = mutableSetOf<String>()
        MacAppearance(displayOption = { getters += it; false }).run { reduceTransparency(); reduceMotion() }
        getters.forEach { AppKit.displayOption(it) }
    }
}
