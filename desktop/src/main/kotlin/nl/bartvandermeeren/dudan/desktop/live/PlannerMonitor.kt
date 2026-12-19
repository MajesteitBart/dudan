package nl.bartvandermeeren.dudan.desktop.live

/** The desktop chosen for this task survives planner retries, questions and checkpoints.
 * A cursor/foreground fallback is only a starting point for the planner's search. */
internal data class PlannerMonitor(
    val index: Int,
    val basis: Basis,
    val hwnd: Long = 0L,
    val moved: Boolean = false,
) {
    enum class Basis { Fallback, Target, User, Planner }

    val resolved get() = basis != Basis.Fallback

    // A previous instruction's choice is still the target, but isn't a new user request.
    fun resumed() = if (basis == Basis.User) copy(basis = Basis.Target) else this

    fun commit() = if (resolved) this else copy(basis = Basis.Target)

    // Following an intentional focus or launch is separate from chasing a
    // foreground change. A repeated focus on the same window cannot move it.
    fun focused(window: HelperWindow): PlannerMonitor {
        if (window.monitorIndex == index) return commit().copy(hwnd = window.hwnd)
        if (basis == Basis.User || basis == Basis.Planner || window.hwnd == hwnd) return this
        return PlannerMonitor(window.monitorIndex, Basis.Target, window.hwnd)
    }

    /** Only the guarded inventory can prove that the same target moved.
     * A new foreground HWND or a change in cursor position cannot. */
    fun observe(frame: HelperFrame, guarded: Boolean, excluded: Set<Int>): PlannerMonitor {
        val window = frame.focusedWindowOnDesktop() ?: return this
        if (window.monitorIndex == index) {
            return if (hwnd == 0L) copy(hwnd = window.hwnd) else this
        }
        if (basis == Basis.Planner || !guarded || moved || hwnd != window.hwnd || window.monitorIndex in excluded) return this
        val monitors = frame.monitors ?: return this
        val destination = monitors.singleOrNull { it.index == window.monitorIndex } ?: return this
        // A maximized window's invisible border can overlap the old display.
        if (window.width <= 0 || window.height <= 0 ||
            window.x.toLong() + window.width / 2 !in destination.x.toLong() until destination.x.toLong() + destination.width ||
            window.y.toLong() + window.height / 2 !in destination.y.toLong() until destination.y.toLong() + destination.height
        ) return this
        return copy(index = destination.index, basis = Basis.Target, moved = true)
    }
}

internal fun HelperFrame.focusedWindowOnDesktop() = windows?.singleOrNull {
    it.focused && !it.minimized && it.hwnd != 0L && it.hwnd == foregroundHwnd
}
