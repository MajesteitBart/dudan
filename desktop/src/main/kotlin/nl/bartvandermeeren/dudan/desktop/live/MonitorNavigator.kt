package nl.bartvandermeeren.dudan.desktop.live

/**
 * Pure multi-monitor reasoning for Dudan Live:
 * - Describes connected monitors with relative position, orientation, resolution, and DPI scale
 * - Detects wrong-screen corrections and monitor selection replies in Dutch and English
 * - Picks the right starting monitor from open windows or asks the user when a target spans multiple screens
 */
object MonitorNavigator {

    sealed interface MonitorCorrection {
        data object None : MonitorCorrection
        data class SwitchMonitor(
            val monitorIndex: Int,
            val rejectPrevious: Boolean,
            val carryOverGoal: Boolean,
            val note: String,
        ) : MonitorCorrection

        data class AskWhichMonitor(
            val candidates: List<HelperMonitor>,
            val rejectPrevious: Boolean,
            val carryOverGoal: Boolean,
            val question: String,
        ) : MonitorCorrection

        data class NoOtherMonitor(val message: String) : MonitorCorrection
    }

    sealed interface InitialMonitorResolution {
        data class Selected(val monitorIndex: Int, val reason: String) : InitialMonitorResolution
        data class Ambiguous(val candidates: List<HelperMonitor>, val question: String) : InitialMonitorResolution
    }

    /** Spatial tag relative to the other connected monitors (e.g. "left", "right", "center", "above", "below"). */
    fun spatialPosition(mon: HelperMonitor, all: List<HelperMonitor>): String {
        if (all.size <= 1) return "only"
        val minX = all.minOf { it.x }
        val maxRight = all.maxOf { it.x + it.width }
        val minY = all.minOf { it.y }
        val maxBottom = all.maxOf { it.y + it.height }

        val distinctHorizontal = all.map { it.centerX }.distinct().size > 1 &&
            (all.maxOf { it.centerX } - all.minOf { it.centerX }) >= 300
        val distinctVertical = all.map { it.centerY }.distinct().size > 1 &&
            (all.maxOf { it.centerY } - all.minOf { it.centerY }) >= 300

        val parts = mutableListOf<String>()
        if (distinctHorizontal) {
            when {
                mon.x == minX && all.count { it.x == minX } == 1 -> parts += "left"
                mon.x + mon.width == maxRight && all.count { it.x + it.width == maxRight } == 1 -> parts += "right"
                else -> parts += "center"
            }
        }
        if (distinctVertical && !distinctHorizontal) {
            when {
                mon.y == minY && all.count { it.y == minY } == 1 -> parts += "top"
                mon.y + mon.height == maxBottom && all.count { it.y + it.height == maxBottom } == 1 -> parts += "bottom"
                else -> parts += "middle"
            }
        } else if (distinctVertical) {
            val primary = all.firstOrNull { it.primary }
            if (primary != null && mon.index != primary.index) {
                if (mon.y + mon.height <= primary.y + 40) parts += "above"
                else if (mon.y >= primary.y + primary.height - 40) parts += "below"
            }
        }
        return parts.joinToString("-").ifEmpty { "secondary" }
    }

    /** Full technical monitor line for the planner prompt (0-based index matches `monitor <index>`). */
    fun describeForPlanner(mon: HelperMonitor, all: List<HelperMonitor>): String {
        val role = if (mon.primary) "primary" else "secondary"
        val pos = spatialPosition(mon, all)
        val orient = if (mon.isPortrait) "portrait" else "landscape"
        val posPart = if (pos == "only") "" else ", $pos"
        return "Monitor ${mon.index} (Windows display #${mon.index + 1}, $role$posPart, $orient, " +
            "${mon.width}x${mon.height} at (${mon.x},${mon.y}), ${mon.scalePercent}% DPI)"
    }

    /** Short natural label for user-facing clarification prompts. */
    fun shortUserLabel(mon: HelperMonitor, all: List<HelperMonitor>, dutch: Boolean): String {
        val displayNum = mon.index + 1
        val pos = spatialPosition(mon, all)
        val attrs = mutableListOf<String>()
        if (mon.primary) {
            attrs += if (dutch) "hoofdscherm" else "primary"
        }
        when (pos) {
            "left" -> attrs += if (dutch) "links" else "left"
            "right" -> attrs += if (dutch) "rechts" else "right"
            "center" -> attrs += if (dutch) "midden" else "center"
            "top", "above" -> attrs += if (dutch) "boven" else "top"
            "bottom", "below" -> attrs += if (dutch) "onder" else "bottom"
        }
        if (mon.isPortrait) {
            attrs += if (dutch) "staand" else "portrait"
        }
        val prefix = if (dutch) "scherm $displayNum" else "screen $displayNum"
        return if (attrs.isEmpty()) prefix else "$prefix (${attrs.joinToString(", ")})"
    }

    fun formatWhichScreenQuestion(
        candidates: List<HelperMonitor>,
        all: List<HelperMonitor>,
        dutch: Boolean,
        subject: String? = null,
    ): String {
        val labels = candidates.map { shortUserLabel(it, all, dutch) }
        val joined = when (labels.size) {
            0 -> ""
            1 -> labels[0]
            2 -> if (dutch) "${labels[0]} of ${labels[1]}" else "${labels[0]} or ${labels[1]}"
            else -> {
                val sep = if (dutch) " of " else ", or "
                labels.dropLast(1).joinToString(", ") + sep + labels.last()
            }
        }
        return if (dutch) {
            if (!subject.isNullOrBlank()) {
                "$subject staat op meerdere schermen. Welk scherm bedoel je: $joined?"
            } else {
                "Welk scherm bedoel je: $joined?"
            }
        } else {
            if (!subject.isNullOrBlank()) {
                "$subject is open on multiple screens. Which screen do you mean: $joined?"
            } else {
                "Which screen do you mean: $joined?"
            }
        }
    }

    fun looksLikeMonitorUtterance(utterance: String): Boolean {
        val norm = normalize(utterance)
        if (norm.isEmpty()) return false
        return WRONG_SCREEN_PHRASES.any { norm.contains(it) } ||
            OTHER_SCREEN_PHRASES.any { norm.contains(it) } ||
            MONITOR_NOUN_REGEX.containsMatchIn(norm) ||
            PRIMARY_SCREEN_WORDS.any { containsWholePhrase(norm, it) }
    }

    fun detectDutch(text: String): Boolean {
        val norm = normalize(text)
        return DUTCH_CUES.any { containsWholePhrase(norm, it) }
    }

    /**
     * Analyzes whether [utterance] corrects Dudan about being on the wrong screen, explicitly picks a
     * monitor, or answers a pending "which screen?" question.
     */
    fun analyzeCorrection(
        utterance: String,
        monitors: List<HelperMonitor>,
        lastMonitor: Int?,
        rejectedMonitors: Set<Int> = emptySet(),
        awaitingScreenClarification: Boolean = false,
    ): MonitorCorrection {
        val norm = normalize(utterance)
        if (norm.isEmpty()) return MonitorCorrection.None

        val dutch = detectDutch(utterance)
        val hasWrongCue = WRONG_SCREEN_PHRASES.any { norm.contains(it) }
        val hasOtherCue = OTHER_SCREEN_PHRASES.any { norm.contains(it) }
        val hasMonitorNoun = MONITOR_NOUN_REGEX.containsMatchIn(norm) ||
            PRIMARY_SCREEN_WORDS.any { containsWholePhrase(norm, it) }

        val allowBareDirection = awaitingScreenClarification || hasWrongCue || hasOtherCue
        val explicitTarget = resolveExplicitMonitor(
            norm = norm,
            monitors = monitors,
            allowBareDirection = allowBareDirection,
            rejectPrevious = hasWrongCue,
            lastMonitor = lastMonitor,
        )

        if (explicitTarget != null) {
            val pure = isPureCorrectionOrChoice(norm)
            val note = buildString {
                if (hasWrongCue && lastMonitor != null && lastMonitor != explicitTarget.index) {
                    append("User corrected that Monitor $lastMonitor was the wrong screen and selected Monitor ${explicitTarget.index}. ")
                } else {
                    append("User selected Monitor ${explicitTarget.index}. ")
                }
                append("Verify the target window on Monitor ${explicitTarget.index} before clicking.")
            }
            return MonitorCorrection.SwitchMonitor(
                monitorIndex = explicitTarget.index,
                rejectPrevious = hasWrongCue && lastMonitor != null && lastMonitor != explicitTarget.index,
                carryOverGoal = pure || awaitingScreenClarification,
                note = note,
            )
        }

        if (!hasWrongCue && !hasOtherCue) {
            return MonitorCorrection.None
        }

        val pure = isPureCorrectionOrChoice(norm)
        if (monitors.size <= 1) {
            val msg = if (dutch) {
                "Ik zie maar een scherm op deze pc."
            } else {
                "I only see one monitor connected to this PC."
            }
            return MonitorCorrection.NoOtherMonitor(msg)
        }

        val effectiveRejected = buildSet {
            addAll(rejectedMonitors)
            if (lastMonitor != null) add(lastMonitor)
        }
        val remaining = monitors.filter { it.index !in effectiveRejected }

        return when {
            remaining.size == 1 -> {
                val next = remaining[0]
                val prevPart = if (lastMonitor != null) "Monitor $lastMonitor was the wrong screen. " else ""
                MonitorCorrection.SwitchMonitor(
                    monitorIndex = next.index,
                    rejectPrevious = lastMonitor != null,
                    carryOverGoal = pure,
                    note = "User correction: ${prevPart}Stop clicking on excluded monitor(s) $effectiveRejected. " +
                        "Inspect Monitor ${next.index} and verify the target window is visible before clicking.",
                )
            }
            remaining.size > 1 -> {
                MonitorCorrection.AskWhichMonitor(
                    candidates = remaining,
                    rejectPrevious = lastMonitor != null,
                    carryOverGoal = pure,
                    question = formatWhichScreenQuestion(remaining, monitors, dutch),
                )
            }
            else -> {
                val fallbackCandidates = monitors.filter { it.index != lastMonitor }.ifEmpty { monitors }
                MonitorCorrection.AskWhichMonitor(
                    candidates = fallbackCandidates,
                    rejectPrevious = false,
                    carryOverGoal = pure,
                    question = formatWhichScreenQuestion(fallbackCandidates, monitors, dutch),
                )
            }
        }
    }

    /**
     * Picks the best initial monitor for a fresh command:
     * 1. Explicit monitor hint in the utterance ("op het linker scherm")
     * 2. Visible window matching the app/title mentioned in the utterance
     *    - Unambiguous single monitor -> capture that monitor right away
     *    - Ambiguous tie across 2+ monitors -> ask the user which screen they mean
     * 3. Active foreground window's monitor, then cursor monitor.
     */
    fun resolveInitialMonitor(
        utterance: String,
        monitors: List<HelperMonitor>,
        windows: List<HelperWindow>,
        cursorMonitor: Int,
        activeWindowMonitor: Int,
        rejectedMonitors: Set<Int> = emptySet(),
        preferredMonitor: Int? = null,
    ): InitialMonitorResolution {
        if (monitors.isEmpty()) {
            return InitialMonitorResolution.Selected(preferredMonitor ?: cursorMonitor, "no_monitor_list")
        }
        val validIndices = monitors.map { it.index }.toSet()

        if (preferredMonitor != null && preferredMonitor in validIndices) {
            return InitialMonitorResolution.Selected(preferredMonitor, "preferred")
        }

        val norm = normalize(utterance)
        val explicit = resolveExplicitMonitor(
            norm = norm,
            monitors = monitors,
            allowBareDirection = false,
            rejectPrevious = false,
            lastMonitor = null,
        )
        if (explicit != null && explicit.index !in rejectedMonitors) {
            return InitialMonitorResolution.Selected(explicit.index, "utterance_monitor_hint")
        }

        // Match visible non-minimized windows to the app/target mentioned in the utterance.
        val visibleWindows = windows.filter {
            !it.minimized && it.width > 40 && it.height > 40 &&
                it.monitorIndex in validIndices && it.monitorIndex !in rejectedMonitors
        }
        val scored = visibleWindows.mapNotNull { win ->
            val match = scoreWindowMatch(norm, win)
            if (match.score >= 10) Triple(win, match.score, match.displayName) else null
        }

        if (scored.isNotEmpty()) {
            val bestPerMonitor = scored.groupBy { it.first.monitorIndex }
                .mapValues { (_, list) -> list.maxBy { it.second } }
            val topScore = bestPerMonitor.values.maxOf { it.second }
            val topMonitors = bestPerMonitor.filterValues { it.second == topScore }.keys.sorted()

            if (topMonitors.size == 1) {
                val monIdx = topMonitors[0]
                val win = bestPerMonitor[monIdx]!!.first
                return InitialMonitorResolution.Selected(
                    monitorIndex = monIdx,
                    reason = "window '${win.process.ifBlank { win.title }}' is on Monitor $monIdx",
                )
            }
            if (topMonitors.size > 1) {
                val candidates = topMonitors.mapNotNull { idx -> monitors.firstOrNull { it.index == idx } }
                val subject = bestPerMonitor.values.firstOrNull()?.third
                val question = formatWhichScreenQuestion(
                    candidates = candidates,
                    all = monitors,
                    dutch = detectDutch(utterance),
                    subject = subject,
                )
                return InitialMonitorResolution.Ambiguous(candidates, question)
            }
        }

        val fallback = listOf(activeWindowMonitor, cursorMonitor)
            .firstOrNull { it in validIndices && it !in rejectedMonitors }
            ?: monitors.firstOrNull { it.index !in rejectedMonitors }?.index
            ?: monitors.first().index
        return InitialMonitorResolution.Selected(fallback, "active_or_cursor_fallback")
    }

    private data class WindowMatch(val score: Int, val displayName: String)

    private fun scoreWindowMatch(normUtterance: String, win: HelperWindow): WindowMatch {
        val procStem = win.process.substringBeforeLast('.').lowercase().trim()
        val normTitle = normalize(win.title)
        var score = 0
        var displayName = win.process.substringBeforeLast('.').ifBlank { win.title.take(30) }

        // Check known app alias table first for crisp, false-positive-free matching.
        for (alias in APP_ALIASES) {
            val winMatchesApp = alias.processMarkers.any { procStem.contains(it) || normTitle.contains(it) }
            if (!winMatchesApp) continue
            if (alias.utteranceKeywords.any { containsWholePhrase(normUtterance, it) }) {
                score = maxOf(score, 12)
                displayName = alias.label
            }
        }

        // Generic process stem matching (e.g. "spotify", "figma", "notepad", "linear").
        if (score == 0 && procStem.length >= 4 && procStem !in GENERIC_PROCESS_WORDS) {
            val procTokens = procStem.split(Regex("""[^a-z0-9]+""")).filter { it.length >= 4 && it !in GENERIC_PROCESS_WORDS }
            if (containsWholePhrase(normUtterance, procStem)) {
                score = 10
            } else if (procTokens.any { containsWholePhrase(normUtterance, it) }) {
                score = 10
            }
        }

        // Title-specific bonus disambiguates two windows of the same app (e.g. "T3 Code - Dudan" vs "T3 Code - Booper").
        if (score >= 10 && normTitle.isNotEmpty()) {
            val utteranceTokens = normUtterance.split(' ')
                .filter { it.length >= 4 && it !in GENERIC_UTTERANCE_STOPWORDS }
            val titleTokens = normTitle.split(' ')
                .filter { it.length >= 4 && it !in GENERIC_UTTERANCE_STOPWORDS }
                .toSet()
            val extraMatches = utteranceTokens.count { tok ->
                tok in titleTokens && !procStem.contains(tok)
            }
            score += extraMatches * 4
        }

        return WindowMatch(score, displayName)
    }

    private fun resolveExplicitMonitor(
        norm: String,
        monitors: List<HelperMonitor>,
        allowBareDirection: Boolean,
        rejectPrevious: Boolean,
        lastMonitor: Int?,
    ): HelperMonitor? {
        if (monitors.isEmpty()) return null

        // 1. Explicit numbered monitor ("monitor 0", "scherm 2", "screen 1", "display 2").
        NUMBERED_MONITOR_REGEX.find(norm)?.let { m ->
            val num = m.groupValues[2].toIntOrNull()
            if (num != null) {
                return resolveMonitorNumber(num, monitors, rejectPrevious, lastMonitor)
            }
        }
        // Bare single digit reply when waiting for clarification ("1", "2", "0").
        if (allowBareDirection && Regex("""^\d$""").matches(norm)) {
            val num = norm.toIntOrNull()
            if (num != null) {
                return resolveMonitorNumber(num, monitors, rejectPrevious, lastMonitor)
            }
        }

        // 2. Ordinals ("eerste scherm", "tweede scherm", "derde scherm", "first/second/third screen").
        val hasFirst = FIRST_MONITOR_PHRASES.any { containsWholePhrase(norm, it) } ||
            (allowBareDirection && FIRST_WORDS.any { containsWholePhrase(norm, it) })
        val hasSecond = SECOND_MONITOR_PHRASES.any { containsWholePhrase(norm, it) } ||
            (allowBareDirection && SECOND_WORDS.any { containsWholePhrase(norm, it) })
        val hasThird = THIRD_MONITOR_PHRASES.any { containsWholePhrase(norm, it) } ||
            (allowBareDirection && THIRD_WORDS.any { containsWholePhrase(norm, it) })
        when {
            hasFirst -> return monitors.firstOrNull { it.primary } ?: monitors.firstOrNull()
            hasSecond -> return monitors.firstOrNull { !it.primary } ?: monitors.getOrNull(1)
            hasThird -> return monitors.getOrNull(2)
        }

        // 3. Primary / main screen ("hoofdscherm", "primary screen", "main monitor").
        val hasPrimary = PRIMARY_SCREEN_WORDS.any { containsWholePhrase(norm, it) } ||
            (allowBareDirection && PRIMARY_BARE_WORDS.any { containsWholePhrase(norm, it) })
        if (hasPrimary) {
            return monitors.firstOrNull { it.primary }
        }

        // 4. Portrait / vertical screen ("staand scherm", "portrait monitor", "verticale monitor").
        val hasPortrait = PORTRAIT_MONITOR_PHRASES.any { containsWholePhrase(norm, it) } ||
            (allowBareDirection && PORTRAIT_WORDS.any { containsWholePhrase(norm, it) })
        if (hasPortrait) {
            val portrait = monitors.filter { it.isPortrait }
            if (portrait.size == 1) return portrait[0]
        }

        // 5. Directional screen ("linker scherm", "left monitor", "rechter scherm", "right screen", "bovenste", "onderste").
        if (monitors.size >= 2) {
            val hasLeft = LEFT_MONITOR_PHRASES.any { containsWholePhrase(norm, it) } ||
                (allowBareDirection && LEFT_WORDS.any { containsWholePhrase(norm, it) })
            val hasRight = RIGHT_MONITOR_PHRASES.any { containsWholePhrase(norm, it) } ||
                (allowBareDirection && RIGHT_WORDS.any { containsWholePhrase(norm, it) })
            val hasTop = TOP_MONITOR_PHRASES.any { containsWholePhrase(norm, it) } ||
                (allowBareDirection && TOP_WORDS.any { containsWholePhrase(norm, it) })
            val hasBottom = BOTTOM_MONITOR_PHRASES.any { containsWholePhrase(norm, it) } ||
                (allowBareDirection && BOTTOM_WORDS.any { containsWholePhrase(norm, it) })
            val hasCenter = CENTER_MONITOR_PHRASES.any { containsWholePhrase(norm, it) } ||
                (allowBareDirection && CENTER_WORDS.any { containsWholePhrase(norm, it) })

            if (hasLeft && !hasRight) {
                val leftmost = monitors.minByOrNull { it.x }
                val rightmost = monitors.maxByOrNull { it.x }
                if (leftmost != null && rightmost != null && leftmost.x < rightmost.x) return leftmost
            }
            if (hasRight && !hasLeft) {
                val leftmost = monitors.minByOrNull { it.x }
                val rightmost = monitors.maxByOrNull { it.x + it.width }
                if (leftmost != null && rightmost != null && rightmost.x > leftmost.x) return rightmost
            }
            if (hasCenter && monitors.size >= 3) {
                val sorted = monitors.sortedBy { it.centerX }
                return sorted[sorted.size / 2]
            }
            if (hasTop && !hasBottom) {
                val topmost = monitors.minByOrNull { it.y }
                val bottommost = monitors.maxByOrNull { it.y }
                if (topmost != null && bottommost != null && topmost.y < bottommost.y - 100) return topmost
            }
            if (hasBottom && !hasTop) {
                val topmost = monitors.minByOrNull { it.y }
                val bottommost = monitors.maxByOrNull { it.y + it.height }
                if (topmost != null && bottommost != null && bottommost.y > topmost.y + 100) return bottommost
            }
        }

        return null
    }

    private fun resolveMonitorNumber(
        num: Int,
        monitors: List<HelperMonitor>,
        rejectPrevious: Boolean,
        lastMonitor: Int?,
    ): HelperMonitor? {
        if (num == 0) {
            return monitors.firstOrNull { it.index == 0 }
        }
        // Standard 1-based Windows display numbering ("scherm 1" -> index 0, "scherm 2" -> index 1).
        val oneBased = monitors.firstOrNull { it.index == num - 1 }
        val zeroBased = monitors.firstOrNull { it.index == num }
        if (rejectPrevious && lastMonitor != null) {
            if (oneBased != null && oneBased.index != lastMonitor) return oneBased
            if (zeroBased != null && zeroBased.index != lastMonitor) return zeroBased
        }
        return oneBased ?: zeroBased
    }

    private fun isPureCorrectionOrChoice(norm: String): Boolean {
        val tokens = norm.split(' ').filter { it.isNotBlank() }
        if (tokens.isEmpty()) return true
        val content = tokens.filter { tok ->
            tok !in CORRECTION_FILLER_WORDS && !tok.all(Char::isDigit)
        }
        return content.isEmpty()
    }

    internal fun normalize(text: String): String = text
        .lowercase()
        .replace('\'', ' ')
        .replace('\u2019', ' ')
        .replace(Regex("""[^a-z0-9\s]+"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()

    private fun containsWholePhrase(haystack: String, phrase: String): Boolean {
        if (haystack.isEmpty() || phrase.isEmpty()) return false
        return Regex("""(?:^|\s)${Regex.escape(phrase)}(?:$|\s)""").containsMatchIn(haystack)
    }

    private data class AppAlias(
        val label: String,
        val processMarkers: List<String>,
        val utteranceKeywords: List<String>,
    )

    private val APP_ALIASES = listOf(
        AppAlias("T3 Code", listOf("t3 code", "t3code"), listOf("t3 code", "t3code", "t3")),
        AppAlias("Obsidian", listOf("obsidian"), listOf("obsidian")),
        AppAlias("Zen", listOf("zen"), listOf("zen", "zen browser")),
        AppAlias("Outlook", listOf("olk", "outlook"), listOf("outlook", "mail")),
        AppAlias("Chrome", listOf("chrome"), listOf("chrome", "google chrome")),
        AppAlias("Edge", listOf("msedge", "microsoft edge"), listOf("edge", "microsoft edge")),
        AppAlias("Firefox", listOf("firefox"), listOf("firefox")),
        AppAlias("VS Code", listOf("visual studio code"), listOf("vs code", "vscode", "visual studio code")),
        AppAlias("Word", listOf("winword", "microsoft word"), listOf("word", "microsoft word")),
        AppAlias("Excel", listOf("excel"), listOf("excel")),
        AppAlias("PowerPoint", listOf("powerpnt", "powerpoint"), listOf("powerpoint")),
        AppAlias("Slack", listOf("slack"), listOf("slack")),
        AppAlias("Mattermost", listOf("mattermost"), listOf("mattermost")),
        AppAlias("Teams", listOf("ms-teams", "teams"), listOf("teams", "microsoft teams")),
        AppAlias("WhatsApp", listOf("whatsapp"), listOf("whatsapp")),
        AppAlias("Telegram", listOf("telegram"), listOf("telegram")),
        AppAlias("Spotify", listOf("spotify"), listOf("spotify")),
        AppAlias("Terminal", listOf("windowsterminal", "powershell", "cmd"), listOf("terminal", "powershell")),
        AppAlias("Notepad", listOf("notepad"), listOf("notepad", "kladblok")),
        AppAlias("Dudan", listOf("dudan"), listOf("dudan app")),
    )

    private val NUMBERED_MONITOR_REGEX = Regex("""\b(monitor|scherm|beeldscherm|screen|display)\s*(?:nummer|number|nr|no)?\s*(\d+)\b""")
    private val MONITOR_NOUN_REGEX = Regex("""\b(monitor|monitoren|monitors|scherm|schermen|beeldscherm|beeldschermen|hoofdscherm|screen|screens|display|displays)\b""")

    private val WRONG_SCREEN_PHRASES = listOf(
        "verkeerde scherm", "verkeerd scherm", "foute scherm", "fout scherm",
        "verkeerde monitor", "verkeerde beeldscherm", "niet dit scherm", "niet op dit scherm",
        "niet deze monitor", "zit op het verkeerde", "zitten op het verkeerde",
        "wrong screen", "wrong monitor", "wrong display", "not this screen",
        "not on this screen", "not this monitor", "you re on the wrong", "you are on the wrong",
        "re on the wrong screen", "on the wrong monitor",
    )

    private val OTHER_SCREEN_PHRASES = listOf(
        "ander scherm", "andere scherm", "andere monitor", "ander beeldscherm",
        "nog een scherm", "nog een monitor", "tweede scherm", "tweede monitor",
        "derde scherm", "derde monitor", "meerdere schermen", "meerdere monitoren",
        "twee schermen", "twee monitoren",
        "other screen", "other monitor", "other display", "another screen",
        "another monitor", "different screen", "different monitor", "second screen",
        "second monitor", "third screen", "third monitor", "multiple screens",
        "multiple monitors", "two screens", "two monitors",
    )

    private val PRIMARY_SCREEN_WORDS = listOf(
        "hoofdscherm", "hoofdmonitor", "primary screen", "primary monitor",
        "main screen", "main monitor",
    )
    private val PRIMARY_BARE_WORDS = listOf("primary", "main", "hoofd")
    private val FIRST_WORDS = listOf("eerste", "first", "1e", "1st")
    private val SECOND_WORDS = listOf("tweede", "second", "2e", "2nd")
    private val THIRD_WORDS = listOf("derde", "third", "3e", "3rd")
    private val FIRST_MONITOR_PHRASES = listOf(
        "eerste scherm", "eerste monitor", "eerste beeldscherm", "1e scherm", "1e monitor",
        "first screen", "first monitor", "first display", "1st screen", "1st monitor",
    )
    private val SECOND_MONITOR_PHRASES = listOf(
        "tweede scherm", "tweede monitor", "tweede beeldscherm", "2e scherm", "2e monitor",
        "second screen", "second monitor", "second display", "2nd screen", "2nd monitor",
    )
    private val THIRD_MONITOR_PHRASES = listOf(
        "derde scherm", "derde monitor", "derde beeldscherm", "3e scherm", "3e monitor",
        "third screen", "third monitor", "third display", "3rd screen", "3rd monitor",
    )
    private val LEFT_WORDS = listOf("links", "linker", "linkerscherm", "linkse", "left", "leftmost")
    private val RIGHT_WORDS = listOf("rechts", "rechter", "rechterscherm", "rechtse", "right", "rightmost")
    private val CENTER_WORDS = listOf("midden", "middelste", "center", "centre", "middle")
    private val TOP_WORDS = listOf("boven", "bovenste", "top", "upper", "above")
    private val BOTTOM_WORDS = listOf("onder", "onderste", "bottom", "lower", "below")
    private val PORTRAIT_WORDS = listOf("staand", "staande", "verticaal", "verticale", "portrait", "vertical")
    private val LEFT_MONITOR_PHRASES = listOf(
        "linker scherm", "linkerscherm", "linker monitor", "linkermonitor", "linker beeldscherm",
        "scherm links", "monitor links",
        "left screen", "left monitor", "left display", "leftmost screen", "leftmost monitor",
        "screen on the left", "monitor on the left",
    )
    private val RIGHT_MONITOR_PHRASES = listOf(
        "rechter scherm", "rechterscherm", "rechter monitor", "rechtermonitor", "rechter beeldscherm",
        "scherm rechts", "monitor rechts",
        "right screen", "right monitor", "right display", "rightmost screen", "rightmost monitor",
        "screen on the right", "monitor on the right",
    )
    private val CENTER_MONITOR_PHRASES = listOf(
        "middelste scherm", "middelste monitor", "midden scherm", "center screen", "center monitor",
        "centre screen", "centre monitor", "middle screen", "middle monitor",
    )
    private val TOP_MONITOR_PHRASES = listOf(
        "bovenste scherm", "bovenste monitor", "scherm boven", "monitor boven",
        "top screen", "top monitor", "upper screen", "upper monitor",
    )
    private val BOTTOM_MONITOR_PHRASES = listOf(
        "onderste scherm", "onderste monitor", "scherm onder", "monitor onder",
        "bottom screen", "bottom monitor", "lower screen", "lower monitor",
    )
    private val PORTRAIT_MONITOR_PHRASES = listOf(
        "staand scherm", "staande monitor", "staand beeldscherm", "verticale monitor", "verticaal scherm",
        "portrait screen", "portrait monitor", "vertical screen", "vertical monitor",
    )

    private val DUTCH_CUES = listOf(
        "scherm", "schermen", "hoofdscherm", "verkeerde", "verkeerd", "ander", "andere",
        "linker", "links", "rechter", "rechts", "bovenste", "onderste", "tweede", "eerste",
        "derde", "staand", "staande", "je", "jij", "zit", "niet", "nog", "welk", "welke",
        "de", "het", "een", "mijn", "jouw", "naar", "voor", "van", "met", "op", "staat",
        "venster", "notitie", "bericht", "bestand", "zoek", "sluit", "klik", "typ",
        "open de", "ga naar", "kijk", "pak", "bedoel", "monitoren", "beeldscherm", "even", "alsjeblieft",
    )

    private val GENERIC_PROCESS_WORDS = setOf(
        "code", "application", "frame", "host", "window", "windows", "system", "explorer", "shell",
    )

    private val GENERIC_UTTERANCE_STOPWORDS = setOf(
        "open", "close", "sluit", "click", "klik", "switch", "wissel", "focus", "show", "toon",
        "find", "zoek", "search", "naar", "voor", "deze", "this", "that", "with", "from",
        "screen", "scherm", "monitor", "window", "venster", "thread", "page", "pagina", "file",
        "please", "even", "mijn", "your", "into", "over", "hier", "daar", "there", "here",
    )

    private val CORRECTION_FILLER_WORDS = setOf(
        // Dutch fillers, pronouns, correction & monitor words
        "je", "jij", "u", "ik", "we", "hij", "ze", "zit", "zitten", "bent", "ben", "is", "zijn",
        "heb", "hebt", "heeft", "er", "op", "in", "bij", "aan", "van", "met", "voor", "naar", "tot",
        "het", "de", "een", "dit", "dat", "deze", "die", "maar", "ook", "nog", "wel", "niet", "geen",
        "nee", "neen", "stop", "wacht", "ho", "hey", "hee", "he", "nou", "eh", "uh", "al", "toch",
        "verkeerde", "verkeerd", "foute", "fout", "ander", "andere", "scherm", "schermen",
        "beeldscherm", "beeldschermen", "hoofdscherm", "hoofdmonitor", "hoofd", "monitor", "monitoren",
        "kijk", "kijken", "ga", "gaan", "pak", "gebruik", "probeer", "wissel", "switch", "bedoel",
        "bedoelde", "links", "linker", "linkerscherm", "linkse", "rechts", "rechter", "rechterscherm",
        "rechtse", "midden", "middelste", "boven", "bovenste", "onder", "onderste", "staand", "staande",
        "verticaal", "verticale", "liggend", "liggende", "eerste", "tweede", "derde", "twee", "drie",
        "meerdere", "nummer", "nr", "alsjeblieft", "even", "eens", "daar", "hier", "zeer",
        // English fillers, pronouns, correction & monitor words
        "you", "your", "re", "are", "were", "im", "i", "we", "it", "its", "is", "there", "theres",
        "have", "got", "on", "in", "at", "to", "for", "of", "the", "a", "an", "this", "that", "one",
        "not", "no", "nope", "wait", "stop", "hey", "wrong", "other", "another", "different",
        "screen", "screens", "monitor", "monitors", "display", "displays", "primary", "main",
        "left", "leftmost", "right", "rightmost", "center", "centre", "middle", "top", "upper",
        "above", "bottom", "lower", "below", "portrait", "vertical", "landscape", "first", "second",
        "third", "two", "three", "multiple", "number", "no", "look", "check", "try", "use", "go",
        "mean", "meant", "please", "just", "instead", "over", "here", "there", "still", "more",
    )
}
