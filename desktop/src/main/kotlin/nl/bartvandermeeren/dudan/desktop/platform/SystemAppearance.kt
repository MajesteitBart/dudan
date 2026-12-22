package nl.bartvandermeeren.dudan.desktop.platform

import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.awt.Toolkit
import nl.bartvandermeeren.dudan.desktop.WindowChrome
import nl.bartvandermeeren.dudan.desktop.res.Res
import nl.bartvandermeeren.dudan.desktop.res.desktop_reduce_transparency_detail
import nl.bartvandermeeren.dudan.desktop.res.desktop_reduce_transparency_detail_mac
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.skiko.SystemTheme
import org.jetbrains.skiko.currentSystemTheme

/**
 * What dudan follows of the system's own look. The UI thread asks again every few seconds, so an answer has to be
 * quick. The answers here are for a system dudan can't ask; a read may throw, and then they count as well.
 */
interface SystemAppearance {
    /** Apps should be dark. */
    fun dark(): Boolean = true

    /** Panels should be solid instead of see-through. */
    fun reduceTransparency(): Boolean = false

    /** What Settings says under Reduce transparency, with the system's own name for [reduceTransparency]. */
    val reduceTransparencyDetail: StringResource get() = Res.string.desktop_reduce_transparency_detail

    /** Movement that is only for show should stay away. */
    fun reduceMotion(): Boolean = false

    companion object {
        val current: SystemAppearance by lazy { of(HostOs.current) }

        fun of(os: HostOs): SystemAppearance = when (os) {
            HostOs.Windows -> WindowsAppearance
            HostOs.MacOS -> MacAppearance()
            HostOs.Other -> UnknownAppearance
        }
    }
}

internal object UnknownAppearance : SystemAppearance

internal object WindowsAppearance : SystemAppearance {
    override fun dark(): Boolean = runCatching {
        val key = "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize"
        if (Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, key, "AppsUseLightTheme")) {
            Advapi32Util.registryGetIntValue(WinReg.HKEY_CURRENT_USER, key, "AppsUseLightTheme") == 0
        } else true
    }.getOrDefault(true)

    /** Windows' contrast themes (Settings > Accessibility > Contrast themes). AWT reports the setting but not its changes. */
    override fun reduceTransparency(): Boolean =
        Toolkit.getDefaultToolkit().getDesktopProperty("win.highContrast.on") as? Boolean ?: false

    override fun reduceMotion(): Boolean = WindowChrome.reduceMotion()
}

/** Both reads stay inside this process and take microseconds: no `defaults` command every few seconds. */
internal class MacAppearance(
    private val theme: () -> SystemTheme = { currentSystemTheme },
    private val displayOption: (String) -> Boolean = { AppKit.displayOption(it) },
) : SystemAppearance {
    /**
     * Skiko looks up AppleInterfaceStyle, which macOS only sets while the look is dark, with Auto too. It does so at
     * every call, unlike Compose's isSystemInDarkTheme(), which keeps the first answer until dudan quits.
     */
    override fun dark(): Boolean = theme() != SystemTheme.LIGHT

    /** Accessibility > Display. Increase contrast is the nearest thing to a Windows contrast theme. */
    override fun reduceTransparency(): Boolean =
        displayOption("accessibilityDisplayShouldReduceTransparency") || displayOption("accessibilityDisplayShouldIncreaseContrast")

    override val reduceTransparencyDetail get() = Res.string.desktop_reduce_transparency_detail_mac

    override fun reduceMotion(): Boolean = displayOption("accessibilityDisplayShouldReduceMotion")
}

/** NSWorkspace's accessibility settings, through the Objective-C runtime. AppKit keeps them current once AWT has started. */
internal object AppKit {
    private val objc = NativeLibrary.getInstance("objc")
    private val send = objc.getFunction("objc_msgSend")
    private val workspace: Pointer by lazy {
        NativeLibrary.getInstance("AppKit") // Loads the framework, so that the class exists.
        send.invokePointer(arrayOf(objc.getFunction("objc_getClass").invokePointer(arrayOf("NSWorkspace")), selector("sharedWorkspace")))
    }

    /** The BOOL property [getter] of NSWorkspace. An unknown name would end the process, so pass only what AppKit documents. */
    fun displayOption(getter: String): Boolean =
        send.invoke(Byte::class.javaObjectType, arrayOf(workspace, selector(getter))) != 0.toByte()

    private fun selector(name: String): Pointer = objc.getFunction("sel_registerName").invokePointer(arrayOf(name))
}
