package nl.bartvandermeeren.dudan.desktop

import com.sun.jna.platform.win32.User32
import java.awt.GraphicsEnvironment
import java.awt.SystemTray
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import kotlin.math.roundToInt

/**
 * Loads Windows taskbar, Alt-Tab and system tray icons synchronously from pre-rendered vector PNGs.
 * Compose's painterResource loads asynchronously (returning an empty painter on the first frame),
 * which previously left the Windows tray icon blank and downscaled a single bitmap on the taskbar.
 */
object DesktopIcons {
    private const val SM_CXSMICON = 49
    private val appSizes = listOf(16, 20, 24, 32, 40, 48, 64, 128, 256)
    private val traySizes = listOf(16, 20, 24, 32, 40, 48, 64)

    /** Multi-resolution icons for [java.awt.Window.setIconImages], crisp across 100%–300% Windows DPI. */
    val windowImages: List<BufferedImage> by lazy {
        appSizes.mapNotNull { load("icons/app-$it.png") }
    }

    /** Concrete bitmap sized for the Windows notification tray on the active display DPI. */
    fun trayImage(targetPx: Int = preferredTrayPx()): BufferedImage {
        val chosen = traySizes.firstOrNull { it >= targetPx } ?: traySizes.last()
        return load("icons/tray-$chosen.png")
            ?: windowImages.firstOrNull { it.width >= targetPx }
            ?: windowImages.last()
    }

    /** Physical pixel size of a Windows small/tray icon (e.g. 16 at 100%, 24 at 150%, 32 at 200%). */
    internal fun preferredTrayPx(): Int {
        val winMetric = runCatching { User32.INSTANCE.GetSystemMetrics(SM_CXSMICON) }.getOrDefault(0)
        val awtMetric = runCatching {
            if (!SystemTray.isSupported()) 0
            else {
                val base = SystemTray.getSystemTray().trayIconSize.width
                val scale = GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .defaultScreenDevice.defaultConfiguration.defaultTransform.scaleX
                (base * scale).roundToInt()
            }
        }.getOrDefault(0)
        return maxOf(winMetric, awtMetric, 24)
    }

    private fun load(resource: String): BufferedImage? =
        DesktopIcons::class.java.classLoader.getResourceAsStream(resource)?.use { ImageIO.read(it) }
}
