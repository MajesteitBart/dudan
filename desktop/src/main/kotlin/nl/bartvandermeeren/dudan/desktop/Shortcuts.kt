package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import com.sun.jna.platform.mac.Carbon
import java.awt.event.KeyEvent as AwtKey
import nl.bartvandermeeren.dudan.desktop.platform.HostOs

/**
 * A key a shortcut can use, with its AWT code (what Compose reports while dudan has the focus), its
 * Win32 virtual-key code (what RegisterHotKey takes for the quick question) and its Mac one (what
 * RegisterEventHotKey takes). AWT and Win32 differ for punctuation. A Mac code is a place on the keyboard,
 * the one where a US layout has the key, and Insert's is Help: a PC keyboard's Insert arrives as that.
 */
enum class ShortcutKey(val label: String, val awt: Int, val win: Int, val mac: Int) {
    A("A", AwtKey.VK_A, 0x41, 0x00), B("B", AwtKey.VK_B, 0x42, 0x0B), C("C", AwtKey.VK_C, 0x43, 0x08), D("D", AwtKey.VK_D, 0x44, 0x02),
    E("E", AwtKey.VK_E, 0x45, 0x0E), F("F", AwtKey.VK_F, 0x46, 0x03), G("G", AwtKey.VK_G, 0x47, 0x05), H("H", AwtKey.VK_H, 0x48, 0x04),
    I("I", AwtKey.VK_I, 0x49, 0x22), J("J", AwtKey.VK_J, 0x4A, 0x26), K("K", AwtKey.VK_K, 0x4B, 0x28), L("L", AwtKey.VK_L, 0x4C, 0x25),
    M("M", AwtKey.VK_M, 0x4D, 0x2E), N("N", AwtKey.VK_N, 0x4E, 0x2D), O("O", AwtKey.VK_O, 0x4F, 0x1F), P("P", AwtKey.VK_P, 0x50, 0x23),
    Q("Q", AwtKey.VK_Q, 0x51, 0x0C), R("R", AwtKey.VK_R, 0x52, 0x0F), S("S", AwtKey.VK_S, 0x53, 0x01), T("T", AwtKey.VK_T, 0x54, 0x11),
    U("U", AwtKey.VK_U, 0x55, 0x20), V("V", AwtKey.VK_V, 0x56, 0x09), W("W", AwtKey.VK_W, 0x57, 0x0D), X("X", AwtKey.VK_X, 0x58, 0x07),
    Y("Y", AwtKey.VK_Y, 0x59, 0x10), Z("Z", AwtKey.VK_Z, 0x5A, 0x06),
    Digit0("0", AwtKey.VK_0, 0x30, 0x1D), Digit1("1", AwtKey.VK_1, 0x31, 0x12), Digit2("2", AwtKey.VK_2, 0x32, 0x13), Digit3("3", AwtKey.VK_3, 0x33, 0x14),
    Digit4("4", AwtKey.VK_4, 0x34, 0x15), Digit5("5", AwtKey.VK_5, 0x35, 0x17), Digit6("6", AwtKey.VK_6, 0x36, 0x16), Digit7("7", AwtKey.VK_7, 0x37, 0x1A),
    Digit8("8", AwtKey.VK_8, 0x38, 0x1C), Digit9("9", AwtKey.VK_9, 0x39, 0x19),
    F1("F1", AwtKey.VK_F1, 0x70, 0x7A), F2("F2", AwtKey.VK_F2, 0x71, 0x78), F3("F3", AwtKey.VK_F3, 0x72, 0x63), F4("F4", AwtKey.VK_F4, 0x73, 0x76),
    F5("F5", AwtKey.VK_F5, 0x74, 0x60), F6("F6", AwtKey.VK_F6, 0x75, 0x61), F7("F7", AwtKey.VK_F7, 0x76, 0x62), F8("F8", AwtKey.VK_F8, 0x77, 0x64),
    F9("F9", AwtKey.VK_F9, 0x78, 0x65), F10("F10", AwtKey.VK_F10, 0x79, 0x6D), F11("F11", AwtKey.VK_F11, 0x7A, 0x67), F12("F12", AwtKey.VK_F12, 0x7B, 0x6F),
    Space("Space", AwtKey.VK_SPACE, 0x20, 0x31), Enter("Enter", AwtKey.VK_ENTER, 0x0D, 0x24), Tab("Tab", AwtKey.VK_TAB, 0x09, 0x30),
    Backspace("Backspace", AwtKey.VK_BACK_SPACE, 0x08, 0x33), Delete("Delete", AwtKey.VK_DELETE, 0x2E, 0x75), Insert("Insert", AwtKey.VK_INSERT, 0x2D, 0x72),
    Up("Up", AwtKey.VK_UP, 0x26, 0x7E), Down("Down", AwtKey.VK_DOWN, 0x28, 0x7D), Left("Left", AwtKey.VK_LEFT, 0x25, 0x7B), Right("Right", AwtKey.VK_RIGHT, 0x27, 0x7C),
    Home("Home", AwtKey.VK_HOME, 0x24, 0x73), End("End", AwtKey.VK_END, 0x23, 0x77), PageUp("PageUp", AwtKey.VK_PAGE_UP, 0x21, 0x74), PageDown("PageDown", AwtKey.VK_PAGE_DOWN, 0x22, 0x79),
    Comma(",", AwtKey.VK_COMMA, 0xBC, 0x2B), Period(".", AwtKey.VK_PERIOD, 0xBE, 0x2F), Minus("-", AwtKey.VK_MINUS, 0xBD, 0x1B), Equals("=", AwtKey.VK_EQUALS, 0xBB, 0x18),
    Slash("/", AwtKey.VK_SLASH, 0xBF, 0x2C), Backslash("\\", AwtKey.VK_BACK_SLASH, 0xDC, 0x2A), Semicolon(";", AwtKey.VK_SEMICOLON, 0xBA, 0x29),
    Quote("'", AwtKey.VK_QUOTE, 0xDE, 0x27), OpenBracket("[", AwtKey.VK_OPEN_BRACKET, 0xDB, 0x21), CloseBracket("]", AwtKey.VK_CLOSE_BRACKET, 0xDD, 0x1E),
    BackQuote("`", AwtKey.VK_BACK_QUOTE, 0xC0, 0x32), NumPlus("Num +", AwtKey.VK_ADD, 0x6B, 0x45), NumMinus("Num -", AwtKey.VK_SUBTRACT, 0x6D, 0x4E);

    val isFunctionKey: Boolean get() = awt in AwtKey.VK_F1..AwtKey.VK_F12

    companion object {
        fun fromAwt(code: Int): ShortcutKey? = entries.firstOrNull { it.awt == code }
        fun fromLabel(label: String): ShortcutKey? = entries.firstOrNull { it.label.equals(label, ignoreCase = true) }
    }
}

/**
 * A key with its modifiers, as it's saved: "Ctrl+Alt+Space", on every system. [alt] is a Mac's Option key.
 * [meta] is its Command key and never the Windows key, which dudan ignores.
 */
data class KeyCombo(val key: ShortcutKey, val ctrl: Boolean = false, val alt: Boolean = false, val shift: Boolean = false, val meta: Boolean = false) {
    override fun toString(): String = buildString {
        if (ctrl) append("Ctrl+")
        if (alt) append("Alt+")
        if (shift) append("Shift+")
        if (meta) append("Cmd+")
        append(key.label)
    }

    fun matches(awtCode: Int, ctrl: Boolean, alt: Boolean, shift: Boolean, meta: Boolean = false): Boolean =
        key.awt == awtCode && this.ctrl == ctrl && this.alt == alt && this.shift == shift && this.meta == meta

    /** RegisterHotKey's modifier flags. */
    val winModifiers: Int
        get() = (if (alt) GlobalShortcut.MOD_ALT else 0) or (if (ctrl) GlobalShortcut.MOD_CONTROL else 0) or (if (shift) GlobalShortcut.MOD_SHIFT else 0)

    /** RegisterEventHotKey's modifier flags. */
    val macModifiers: Int
        get() = (if (alt) Carbon.optionKey else 0) or (if (ctrl) Carbon.controlKey else 0) or
            (if (shift) Carbon.shiftKey else 0) or (if (meta) Carbon.cmdKey else 0)

    companion object {
        /** The saved form back; null for an empty or unknown one. */
        fun parse(text: String): KeyCombo? {
            if (text.isBlank()) return null
            // "Num +" and "+" itself contain the separator, so the key is whatever follows the last modifier.
            var rest = text.trim()
            var ctrl = false
            var alt = false
            var shift = false
            var meta = false
            while (true) {
                when {
                    rest.startsWith("Ctrl+", ignoreCase = true) -> { ctrl = true; rest = rest.substring(5) }
                    rest.startsWith("Alt+", ignoreCase = true) -> { alt = true; rest = rest.substring(4) }
                    rest.startsWith("Shift+", ignoreCase = true) -> { shift = true; rest = rest.substring(6) }
                    rest.startsWith("Cmd+", ignoreCase = true) -> { meta = true; rest = rest.substring(4) }
                    else -> break
                }
            }
            val key = ShortcutKey.fromLabel(rest) ?: return null
            return KeyCombo(key, ctrl, alt, shift, meta)
        }
    }
}

/** Whether the key that copies and pastes in every app is down: Command on a Mac, Ctrl elsewhere. */
internal fun KeyEvent.isCommandPressed(os: HostOs): Boolean = if (os == HostOs.MacOS) isMetaPressed && !isCtrlPressed else isCtrlPressed

/**
 * What a shortcut does. The quick question and the call are [global]: the system passes them to dudan over
 * every app. A call has no keys until the user picks some, since it can start a paid call. The rest work while a dudan window has the focus. Esc always closes the top layer, and isn't one of them.
 */
enum class ShortcutAction(val id: String, private val default: KeyCombo?, val global: Boolean = false) {
    QuickAsk("quick_ask", KeyCombo(ShortcutKey.Space, ctrl = true, alt = true), global = true),
    Call("call", null, global = true),
    NewChat("new_chat", KeyCombo(ShortcutKey.N, ctrl = true)),
    SearchChats("search_chats", KeyCombo(ShortcutKey.K, ctrl = true)),
    ToggleSidebar("toggle_sidebar", KeyCombo(ShortcutKey.B, ctrl = true)),
    PreviousChat("previous_chat", KeyCombo(ShortcutKey.Up, alt = true)),
    NextChat("next_chat", KeyCombo(ShortcutKey.Down, alt = true)),
    SettleChat("settle_chat", KeyCombo(ShortcutKey.E, ctrl = true)),
    ReadAloud("read_aloud", KeyCombo(ShortcutKey.U, ctrl = true, shift = true)),
    TextBigger("text_bigger", KeyCombo(ShortcutKey.Equals, ctrl = true)),
    TextSmaller("text_smaller", KeyCombo(ShortcutKey.Minus, ctrl = true)),
    TextReset("text_reset", KeyCombo(ShortcutKey.Digit0, ctrl = true)),
    OpenSettings("settings", KeyCombo(ShortcutKey.Comma, ctrl = true));

    /**
     * Its keys until the user picks others. A Mac has Command where Windows has Ctrl. Option with an arrow
     * moves the text cursor there, so the previous and next chat take Command as well. Saving leaves the
     * default out, so reading and saving must both ask here.
     */
    fun defaultFor(os: HostOs): KeyCombo? = when {
        os != HostOs.MacOS -> default
        // Ctrl+Option+Space changes the input source there, and with Command it's VoiceOver's. Option+Cmd+Space searches in Finder.
        this == QuickAsk -> default?.copy(ctrl = false, shift = true, meta = true)
        // A call costs money, so it has no keys until the user picks some, on any system.
        this == Call -> null
        this == PreviousChat || this == NextChat -> default?.copy(meta = true)
        else -> default?.copy(ctrl = false, meta = true)
    }

    companion object {
        fun fromId(id: String): ShortcutAction? = entries.firstOrNull { it.id == id }
    }
}

/** Why a combo can't be a shortcut, for the line under the recorder. */
enum class ShortcutProblem { NeedsModifier, Reserved, InUse }

object Shortcuts {
    /**
     * The combo each action has: its own when the user set one (none counts), else the default. One with
     * Command, in a profile that came from a Mac, is none on another system: no key there can press it.
     *
     * On a Mac one action can lose its keys to another that has them too, see [rank]. It then has none, and
     * what's saved stays as it is. Everywhere else both keep them. A Mac has no calls yet, so a call has no
     * keys there, and keys saved for one on Windows are free for any other action.
     */
    fun resolve(saved: Map<String, String>, os: HostOs = HostOs.current): Map<ShortcutAction, KeyCombo?> {
        val wanted = wanted(saved, os)
        if (os != HostOs.MacOS) return wanted
        return wanted.mapValues { (action, keys) -> keys.takeIf { wanted.none { (other, its) -> its == keys && rank(other, saved) < rank(action, saved) } } }
    }

    /** The keys that actions lost to another in [resolve], so Settings can say which one has them. */
    fun lost(saved: Map<String, String>, os: HostOs = HostOs.current): Map<ShortcutAction, KeyCombo> {
        val resolved = resolve(saved, os)
        return buildMap { wanted(saved, os).forEach { (action, keys) -> if (keys != null && resolved[action] == null) put(action, keys) } }
    }

    /** What each action would have if no other had the same keys. */
    private fun wanted(saved: Map<String, String>, os: HostOs): Map<ShortcutAction, KeyCombo?> =
        ShortcutAction.entries.associateWith { action ->
            if (action == ShortcutAction.Call && os == HostOs.MacOS) null
            else if (action.id in saved) KeyCombo.parse(saved.getValue(action.id))?.takeUnless { it.meta && os != HostOs.MacOS } else action.defaultFor(os)
        }

    /**
     * Who keeps the same keys on a Mac: the lowest, or both when equal. A saved choice goes before a default.
     * The quick question and read aloud came to the Mac after the rest, in that order. Until then their keys,
     * saved in a profile from Windows, were free there, so whoever has them now was given them later.
     */
    private fun rank(action: ShortcutAction, saved: Map<String, String>): Int = when {
        action.id !in saved -> 3
        action == ShortcutAction.ReadAloud -> 2
        action == ShortcutAction.QuickAsk -> 1
        else -> 0
    }

    /**
     * Whether [combo] can do [action] next to the [current] shortcuts. Shortcuts that work while typing need
     * Ctrl or Alt, except the function keys, and leave the text field's own keys alone. A global one needs
     * Ctrl or Alt even on a function key, since it takes the key away from every other app. On a Mac that's
     * Ctrl or Command, since Option types characters there.
     */
    fun problem(action: ShortcutAction, combo: KeyCombo, current: Map<ShortcutAction, KeyCombo?>, os: HostOs = HostOs.current): ShortcutProblem? {
        val mac = os == HostOs.MacOS
        // First, so Option with an arrow is refused for what it does and not for typing something.
        if (combo in if (mac) macReserved else reserved) return ShortcutProblem.Reserved
        val modified = combo.ctrl || if (mac) combo.meta else combo.alt
        if (!modified && (action.global || !combo.key.isFunctionKey)) return ShortcutProblem.NeedsModifier
        if (current.any { (other, existing) -> other != action && existing == combo }) return ShortcutProblem.InUse
        return null
    }

    /**
     * Why a Mac doesn't take the saved keys of a [global][ShortcutAction.global] action. A profile from Windows, or a
     * file someone edited, can have keys the recorder refuses there: Alt+E types a character, and Cmd+Q quits every
     * app. They stay in the file. Windows takes whatever is saved, as it always did.
     */
    fun savedProblem(action: ShortcutAction, combo: KeyCombo, os: HostOs = HostOs.current): ShortcutProblem? =
        if (os == HostOs.MacOS && action.global) problem(action, combo, emptyMap(), os) else null

    /** The action that already has [combo], for the "in use" message. */
    fun owner(combo: KeyCombo, current: Map<ShortcutAction, KeyCombo?>): ShortcutAction? = current.entries.firstOrNull { it.value == combo }?.key

    /** Keys text fields and Windows need: copy and paste, undo, moving by word, closing the window. */
    private val reserved: Set<KeyCombo> = buildSet {
        listOf(ShortcutKey.A, ShortcutKey.C, ShortcutKey.V, ShortcutKey.X, ShortcutKey.Z, ShortcutKey.Y).forEach { add(KeyCombo(it, ctrl = true)) }
        add(KeyCombo(ShortcutKey.Z, ctrl = true, shift = true))
        add(KeyCombo(ShortcutKey.Insert, ctrl = true))
        listOf(ShortcutKey.Backspace, ShortcutKey.Delete, ShortcutKey.Left, ShortcutKey.Right, ShortcutKey.Home, ShortcutKey.End).forEach {
            add(KeyCombo(it, ctrl = true))
            add(KeyCombo(it, ctrl = true, shift = true))
        }
        add(KeyCombo(ShortcutKey.F4, alt = true))
        add(KeyCombo(ShortcutKey.Tab, alt = true))
        add(KeyCombo(ShortcutKey.Space, alt = true))
    }

    /**
     * The same for a Mac. Option and Command together with an arrow aren't in it: Compose's text field takes
     * them for Command with that arrow alone, which stays the text's own. A text field there also knows a few
     * Ctrl letters from Unix; those can be picked too, as Ctrl+H can on Windows.
     */
    private val macReserved: Set<KeyCombo> = buildSet {
        listOf(ShortcutKey.A, ShortcutKey.C, ShortcutKey.V, ShortcutKey.X, ShortcutKey.Z, ShortcutKey.Y).forEach { add(KeyCombo(it, meta = true)) }
        add(KeyCombo(ShortcutKey.Z, shift = true, meta = true))
        // By word with Option, by line or to the end with Command; Shift selects.
        listOf(ShortcutKey.Backspace, ShortcutKey.Delete, ShortcutKey.Left, ShortcutKey.Right, ShortcutKey.Up, ShortcutKey.Down).forEach {
            add(KeyCombo(it, alt = true))
            add(KeyCombo(it, alt = true, shift = true))
            add(KeyCombo(it, meta = true))
            add(KeyCombo(it, shift = true, meta = true))
        }
        // Quit, close, hide and minimize, then switching apps and Spotlight.
        listOf(ShortcutKey.Q, ShortcutKey.W, ShortcutKey.H, ShortcutKey.M, ShortcutKey.Tab, ShortcutKey.Space).forEach { add(KeyCombo(it, meta = true)) }
        // Log out, lock the screen, hide the other apps, and the app before.
        add(KeyCombo(ShortcutKey.Q, shift = true, meta = true))
        add(KeyCombo(ShortcutKey.Q, ctrl = true, meta = true))
        add(KeyCombo(ShortcutKey.H, alt = true, meta = true))
        add(KeyCombo(ShortcutKey.Tab, shift = true, meta = true))
        // The emoji picker, Finder search and another of macOS's own. It doesn't stop a global shortcut from taking them.
        add(KeyCombo(ShortcutKey.Space, ctrl = true, meta = true))
        add(KeyCombo(ShortcutKey.Space, alt = true, meta = true))
        add(KeyCombo(ShortcutKey.Space, shift = true, meta = true))
        // Back, which the main window handles itself.
        add(KeyCombo(ShortcutKey.OpenBracket, meta = true))
    }
}
