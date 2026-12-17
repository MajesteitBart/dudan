package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.sun.jna.CallbackReference
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinDef.LPARAM
import com.sun.jna.platform.win32.WinDef.LRESULT
import com.sun.jna.platform.win32.WinDef.POINT
import com.sun.jna.platform.win32.WinDef.RECT
import com.sun.jna.platform.win32.WinDef.WPARAM
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.awt.Frame
import java.awt.Window
import java.util.concurrent.ConcurrentHashMap
import javax.swing.SwingUtilities

/** Logical dp rectangle inside a window's client area. */
data class ChromeRectDp(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun contains(x: Float, y: Float): Boolean = x >= left && x < right && y >= top && y < bottom
}

/**
 * Integrates the Windows 11 title bar into the app chrome while preserving native window features:
 * rounded corners, DWM shadow, edge resizing, native caption drag, Aero Snap, double-click maximize,
 * native system menu on right-click, and Win+Arrow tiling.
 */
object WindowChrome {
    private interface Dwm : StdCallLibrary {
        fun DwmSetWindowAttribute(hwnd: HWND, attribute: Int, value: IntByReference, size: Int): Int
    }

    private interface User32Ex : StdCallLibrary {
        fun SetWindowLongPtrW(hwnd: HWND, index: Int, newLong: Pointer): Pointer?
        fun CallWindowProcW(prevWndFunc: Pointer, hwnd: HWND, msg: Int, wParam: WPARAM, lParam: LPARAM): LRESULT
        fun SystemParametersInfoW(action: Int, param: Int, result: IntByReference, flags: Int): Boolean
        fun IsZoomed(hwnd: HWND): Boolean
        fun IsIconic(hwnd: HWND): Boolean
        fun ScreenToClient(hwnd: HWND, pt: POINT): Boolean
        fun GetDpiForWindow(hwnd: HWND): Int
        fun GetSystemMetricsForDpi(index: Int, dpi: Int): Int
    }

    private interface WndProc : StdCallLibrary.StdCallCallback {
        fun callback(hwnd: HWND, msg: Int, wParam: WPARAM, lParam: LPARAM): LRESULT
    }

    private class HookedProc(
        val hwnd: HWND,
        val proc: WndProc,
        @Volatile var prevProc: Pointer? = null,
    )

    private class Installed(
        val parent: HookedProc,
        val children: MutableMap<Long, HookedProc> = ConcurrentHashMap(),
        val dragRects: MutableMap<Any, ChromeRectDp> = ConcurrentHashMap(),
        val excludeRects: MutableMap<Any, ChromeRectDp> = ConcurrentHashMap(),
        @Volatile var dragEnabled: Boolean = true,
    )

    private val dwm: Dwm? by lazy { runCatching { Native.load("dwmapi", Dwm::class.java) }.getOrNull() }
    private val user32Ex: User32Ex? by lazy {
        runCatching { Native.load("user32", User32Ex::class.java, W32APIOptions.DEFAULT_OPTIONS) }.getOrNull()
    }

    fun reduceMotion(): Boolean {
        val enabled = IntByReference()
        return user32Ex?.SystemParametersInfoW(0x1042 /* SPI_GETCLIENTAREAANIMATION */, 0, enabled, 0) == true &&
            enabled.value == 0
    }

    private val installed = ConcurrentHashMap<Long, Installed>()

    private const val GWLP_WNDPROC = -4

    private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
    private const val DWMWA_WINDOW_CORNER_PREFERENCE = 33
    private const val DWMWA_BORDER_COLOR = 34
    private const val DWMWA_CAPTION_COLOR = 35
    private const val DWMWA_TEXT_COLOR = 36
    private const val DWMWCP_ROUND = 2

    private const val WM_NCDESTROY = 0x0082
    private const val WM_NCCALCSIZE = 0x0083
    private const val WM_NCHITTEST = 0x0084
    private const val WM_NCACTIVATE = 0x0086
    private const val WM_SYSCOMMAND = 0x0112
    private const val WM_PARENTNOTIFY = 0x0210
    private const val WM_CREATE = 0x0001

    internal const val HTTRANSPARENT = -1
    internal const val HTCLIENT = 1
    internal const val HTCAPTION = 2
    internal const val HTTOP = 12
    internal const val HTTOPLEFT = 13
    internal const val HTTOPRIGHT = 14

    private const val SC_MINIMIZE = 0xF020
    private const val SC_MAXIMIZE = 0xF030
    private const val SC_RESTORE = 0xF120

    private const val SM_CXSIZEFRAME = 32
    private const val SM_CYSIZEFRAME = 33
    private const val SM_CXPADDEDBORDER = 92

    private const val SWP_NOSIZE = 0x0001
    private const val SWP_NOMOVE = 0x0002
    private const val SWP_NOZORDER = 0x0004
    private const val SWP_NOACTIVATE = 0x0010
    private const val SWP_FRAMECHANGED = 0x0020

    /** Applies dark/light DWM chrome and Windows 11 rounded corners. */
    fun apply(window: Window, caption: Color, text: Color, dark: Boolean = true) {
        val api = dwm ?: return
        val hwnd = hwndOf(window) ?: return
        api.DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, IntByReference(if (dark) 1 else 0), 4)
        api.DwmSetWindowAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, IntByReference(DWMWCP_ROUND), 4)
        api.DwmSetWindowAttribute(hwnd, DWMWA_CAPTION_COLOR, IntByReference(colorRef(caption)), 4)
        api.DwmSetWindowAttribute(hwnd, DWMWA_TEXT_COLOR, IntByReference(colorRef(text)), 4)
        val border = if (dark) Color(0xFF282D3A) else Color(0xFFD0D5DF)
        api.DwmSetWindowAttribute(hwnd, DWMWA_BORDER_COLOR, IntByReference(colorRef(border)), 4)
    }

    /**
     * Removes the native Windows top caption strip while keeping the native resize borders,
     * Windows 11 rounded corners, shadow, native caption drag, and Aero Snap.
     */
    fun installFrameless(window: Window): Boolean {
        val u32 = user32Ex ?: return false
        val hwnd = hwndOf(window) ?: return false
        val key = Pointer.nativeValue(hwnd.pointer)

        val entry = installed[key] ?: run {
            lateinit var hooked: HookedProc
            lateinit var holder: Installed
            val proc = object : WndProc {
                override fun callback(hwnd: HWND, msg: Int, wParam: WPARAM, lParam: LPARAM): LRESULT {
                    val prev = hooked.prevProc ?: return LRESULT(0)
                    return when (msg) {
                        WM_NCCALCSIZE -> handleNcCalcSize(u32, prev, hwnd, msg, wParam, lParam)
                        WM_NCHITTEST -> handleParentHitTest(u32, prev, hwnd, holder, msg, wParam, lParam)
                        WM_NCACTIVATE -> {
                            // Prevent Windows from painting a classic non-client caption bar on focus changes.
                            if (u32.IsIconic(hwnd)) u32.CallWindowProcW(prev, hwnd, msg, wParam, lParam)
                            else u32.CallWindowProcW(prev, hwnd, msg, wParam, LPARAM(-1L))
                        }
                        WM_PARENTNOTIFY -> {
                            val result = u32.CallWindowProcW(prev, hwnd, msg, wParam, lParam)
                            if ((wParam.toInt() and 0xFFFF) == WM_CREATE) attachChildHooks(u32, hwnd, holder)
                            result
                        }
                        WM_NCDESTROY -> {
                            uninstallByKey(key)
                            u32.CallWindowProcW(prev, hwnd, msg, wParam, lParam)
                        }
                        else -> u32.CallWindowProcW(prev, hwnd, msg, wParam, lParam)
                    }
                }
            }
            hooked = HookedProc(hwnd, proc)
            holder = Installed(hooked)
            val fnPtr = CallbackReference.getFunctionPointer(proc)
            val prev = u32.SetWindowLongPtrW(hwnd, GWLP_WNDPROC, fnPtr) ?: return false
            hooked.prevProc = prev
            holder.also { installed[key] = it }
        }

        // Hook child HWNDs (such as Skiko's HardwareLayer Canvas) so top resize + HTCAPTION reach the parent.
        attachChildHooks(u32, hwnd, entry)

        dwm?.DwmSetWindowAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, IntByReference(DWMWCP_ROUND), 4)
        User32.INSTANCE.SetWindowPos(
            hwnd,
            null,
            0,
            0,
            0,
            0,
            SWP_FRAMECHANGED or SWP_NOMOVE or SWP_NOSIZE or SWP_NOZORDER or SWP_NOACTIVATE,
        )
        SwingUtilities.invokeLater {
            window.revalidate()
            window.repaint()
        }
        return true
    }

    fun uninstall(window: Window) {
        val hwnd = hwndOf(window) ?: return
        uninstallByKey(Pointer.nativeValue(hwnd.pointer))
    }

    fun setDragRect(window: Window, token: Any, rect: ChromeRectDp) {
        val entry = entryFor(window) ?: return
        val isNew = entry.dragRects.put(token, rect) == null
        if (isNew || entry.children.isEmpty()) user32Ex?.let { attachChildHooks(it, entry.parent.hwnd, entry) }
    }

    fun removeDragRect(window: Window, token: Any) {
        entryFor(window)?.dragRects?.remove(token)
    }

    fun setExcludeRect(window: Window, token: Any, rect: ChromeRectDp) {
        entryFor(window)?.excludeRects?.put(token, rect)
    }

    fun removeExcludeRect(window: Window, token: Any) {
        entryFor(window)?.excludeRects?.remove(token)
    }

    fun setDragEnabled(window: Window, enabled: Boolean) {
        entryFor(window)?.dragEnabled = enabled
    }

    fun minimize(window: Window) {
        val hwnd = hwndOf(window)
        if (hwnd != null) {
            User32.INSTANCE.PostMessage(hwnd, WM_SYSCOMMAND, WPARAM(SC_MINIMIZE.toLong()), LPARAM(0))
        } else if (window is Frame) {
            window.extendedState = window.extendedState or Frame.ICONIFIED
        }
    }

    fun toggleMaximize(window: Window) {
        val hwnd = hwndOf(window)
        val u32 = user32Ex
        if (hwnd != null && u32 != null) {
            val cmd = if (u32.IsZoomed(hwnd)) SC_RESTORE else SC_MAXIMIZE
            User32.INSTANCE.PostMessage(hwnd, WM_SYSCOMMAND, WPARAM(cmd.toLong()), LPARAM(0))
        } else if (window is Frame) {
            window.extendedState = if (window.extendedState and Frame.MAXIMIZED_BOTH != 0) Frame.NORMAL else Frame.MAXIMIZED_BOTH
        }
    }

    fun isMaximized(window: Window): Boolean {
        val hwnd = hwndOf(window)
        val u32 = user32Ex
        if (hwnd != null && u32 != null) return u32.IsZoomed(hwnd)
        return (window as? Frame)?.let { it.extendedState and Frame.MAXIMIZED_BOTH != 0 } ?: false
    }

    private fun entryFor(window: Window): Installed? {
        val hwnd = hwndOf(window) ?: return null
        return installed[Pointer.nativeValue(hwnd.pointer)]
    }

    private fun handleNcCalcSize(
        u32: User32Ex,
        prev: Pointer,
        hwnd: HWND,
        msg: Int,
        wParam: WPARAM,
        lParam: LPARAM,
    ): LRESULT {
        if (wParam.toInt() == 0) return u32.CallWindowProcW(prev, hwnd, msg, wParam, lParam)
        val rectPtr = Pointer(lParam.toLong())
        val origLeft = rectPtr.getInt(0)
        val origTop = rectPtr.getInt(4)
        val origRight = rectPtr.getInt(8)
        val origBottom = rectPtr.getInt(12)

        val dpi = dpiFor(u32, hwnd)
        val padded = runCatching { u32.GetSystemMetricsForDpi(SM_CXPADDEDBORDER, dpi) }.getOrDefault(4)
        val frameX = runCatching { u32.GetSystemMetricsForDpi(SM_CXSIZEFRAME, dpi) }.getOrDefault(4) + padded
        val frameY = runCatching { u32.GetSystemMetricsForDpi(SM_CYSIZEFRAME, dpi) }.getOrDefault(4) + padded

        val zoomed = u32.IsZoomed(hwnd)
        if (zoomed) {
            rectPtr.setInt(0, origLeft + frameX)
            rectPtr.setInt(4, origTop + frameY)
            rectPtr.setInt(8, origRight - frameX)
            rectPtr.setInt(12, origBottom - frameY)
        } else {
            rectPtr.setInt(0, origLeft + frameX)
            rectPtr.setInt(4, origTop)
            rectPtr.setInt(8, origRight - frameX)
            rectPtr.setInt(12, origBottom - frameY)
        }
        return LRESULT(0)
    }

    /** Returns HTTOPLEFT/HTTOP/HTTOPRIGHT/HTCAPTION if the screen point hits custom non-client chrome, else null. */
    private fun nonClientHit(u32: User32Ex, parentHwnd: HWND, entry: Installed, screenX: Int, screenY: Int): Int? {
        val dpi = dpiFor(u32, parentHwnd)
        if (!u32.IsZoomed(parentHwnd)) {
            val rect = RECT()
            if (User32.INSTANCE.GetWindowRect(parentHwnd, rect)) {
                val topBand = ((6 * dpi) / 96).coerceAtLeast(5)
                val cornerBand = ((14 * dpi) / 96).coerceAtLeast(10)
                if (screenY in rect.top until (rect.top + topBand)) {
                    return when {
                        screenX < rect.left + cornerBand -> HTTOPLEFT
                        screenX >= rect.right - cornerBand -> HTTOPRIGHT
                        else -> HTTOP
                    }
                }
            }
        }
        if (entry.dragEnabled && entry.dragRects.isNotEmpty()) {
            val pt = POINT(screenX, screenY)
            if (u32.ScreenToClient(parentHwnd, pt)) {
                val scale = dpi / 96f
                val xDp = pt.x / scale
                val yDp = pt.y / scale
                val excluded = entry.excludeRects.values.any { it.contains(xDp, yDp) }
                if (!excluded && entry.dragRects.values.any { it.contains(xDp, yDp) }) {
                    return HTCAPTION
                }
            }
        }
        return null
    }

    private fun handleParentHitTest(
        u32: User32Ex,
        prev: Pointer,
        hwnd: HWND,
        entry: Installed,
        msg: Int,
        wParam: WPARAM,
        lParam: LPARAM,
    ): LRESULT {
        val hit = u32.CallWindowProcW(prev, hwnd, msg, wParam, lParam)
        if (hit.toInt() != HTCLIENT) return hit
        val x = lowSignedShort(lParam.toLong())
        val y = highSignedShort(lParam.toLong())
        val custom = nonClientHit(u32, hwnd, entry, x, y)
        return if (custom != null) LRESULT(custom.toLong()) else hit
    }

    private fun attachChildHooks(u32: User32Ex, parentHwnd: HWND, entry: Installed) {
        User32.INSTANCE.EnumChildWindows(parentHwnd, { childHwnd, _ ->
            val childKey = Pointer.nativeValue(childHwnd.pointer)
            if (childKey !in entry.children) {
                lateinit var hooked: HookedProc
                val childProc = object : WndProc {
                    override fun callback(hwnd: HWND, msg: Int, wParam: WPARAM, lParam: LPARAM): LRESULT {
                        val prev = hooked.prevProc ?: return LRESULT(0)
                        if (msg == WM_NCHITTEST) {
                            val x = lowSignedShort(lParam.toLong())
                            val y = highSignedShort(lParam.toLong())
                            if (nonClientHit(u32, parentHwnd, entry, x, y) != null) {
                                return LRESULT(HTTRANSPARENT.toLong())
                            }
                        } else if (msg == WM_NCDESTROY) {
                            entry.children.remove(childKey)?.let { restoreProc(u32, it) }
                        }
                        return u32.CallWindowProcW(prev, hwnd, msg, wParam, lParam)
                    }
                }
                hooked = HookedProc(childHwnd, childProc)
                val fnPtr = CallbackReference.getFunctionPointer(childProc)
                val prev = u32.SetWindowLongPtrW(childHwnd, GWLP_WNDPROC, fnPtr)
                if (prev != null) {
                    hooked.prevProc = prev
                    entry.children[childKey] = hooked
                }
            }
            true
        }, null)
    }

    private fun restoreProc(u32: User32Ex, hooked: HookedProc) {
        val prev = hooked.prevProc ?: return
        hooked.prevProc = null
        runCatching { u32.SetWindowLongPtrW(hooked.hwnd, GWLP_WNDPROC, prev) }
    }

    private fun uninstallByKey(key: Long) {
        val u32 = user32Ex ?: return
        val entry = installed.remove(key) ?: return
        entry.dragRects.clear()
        entry.excludeRects.clear()
        entry.children.values.forEach { restoreProc(u32, it) }
        entry.children.clear()
        restoreProc(u32, entry.parent)
    }

    private fun dpiFor(u32: User32Ex, hwnd: HWND): Int =
        runCatching { u32.GetDpiForWindow(hwnd) }.getOrDefault(96).coerceAtLeast(96)

    private fun hwndOf(window: Window): HWND? =
        runCatching { Native.getComponentPointer(window)?.let { HWND(it) } }.getOrNull()

    internal fun lowSignedShort(value: Long): Int = (value and 0xFFFFL).toShort().toInt()
    internal fun highSignedShort(value: Long): Int = ((value shr 16) and 0xFFFFL).toShort().toInt()

    /** Win32's COLORREF is 0x00BBGGRR. */
    internal fun colorRef(color: Color): Int {
        val argb = color.toArgb()
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (b shl 16) or (g shl 8) or r
    }
}
