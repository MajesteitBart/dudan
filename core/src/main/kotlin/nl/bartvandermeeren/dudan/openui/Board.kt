package nl.bartvandermeeren.dudan.openui

/** A shape in a frame, in the frame's own pixels. Colors are ARGB, and null isn't drawn. */
sealed interface BoardShape {
    val left: Float
    val top: Float
    val right: Float
    val bottom: Float

    data class Box(
        override val left: Float, override val top: Float, override val right: Float, override val bottom: Float,
        val fill: Long?, val radius: Float, val stroke: Long?, val oval: Boolean = false,
    ) : BoardShape

    data class Line(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val color: Long, val width: Float) : BoardShape {
        override val left get() = minOf(x1, x2)
        override val top get() = minOf(y1, y2)
        override val right get() = maxOf(x1, x2)
        override val bottom get() = maxOf(y1, y2)
    }

    data class Words(
        val text: String, override val left: Float, override val top: Float, val size: Float, val color: Long, val weight: Int,
        val width: Float?, val align: String,
    ) : BoardShape {
        // Good enough to point at. The screen measures the text itself.
        override val right get() = left + (width ?: (text.lines().maxOf { it.length } * size * .55f))
        override val bottom get() = top + size * 1.3f * text.lines().size
    }
}

/** One screen of a design and where it lies on the board. */
data class BoardFrame(val name: String, val left: Float, val top: Float, val width: Float, val height: Float, val background: Long, val shapes: List<BoardShape>)

/**
 * A design the agent drew: plain shapes from a fixed set, read from model output. It can't load, run or link
 * to anything, and sizes are bounded so a wrong number can't hang the screen.
 */
data class Board(val frames: List<BoardFrame>) {
    val width = frames.maxOfOrNull { it.left + it.width } ?: 0f
    val height = frames.maxOfOrNull { it.top + it.height } ?: 0f

    /** The frame at a place on the board, and the topmost shape there. */
    fun at(x: Float, y: Float, slack: Float = 0f): Pair<BoardFrame, BoardShape?>? {
        val frame = frames.lastOrNull { x >= it.left && x <= it.left + it.width && y >= it.top && y <= it.top + it.height } ?: return null
        val fx = x - frame.left
        val fy = y - frame.top
        return frame to frame.shapes.lastOrNull { fx >= it.left - slack && fx <= it.right + slack && fy >= it.top - slack && fy <= it.bottom + slack }
    }

    companion object {
        private const val GAP = 80f
        internal const val MAX_NAME = 120
        private const val MAX_FRAMES = 40
        private const val MAX_SHAPES = 500
        private const val MAX_SIZE = 10_000f
        private val names = mapOf("white" to 0xFFFFFFFF, "black" to 0xFF000000, "gray" to 0xFF808080, "grey" to 0xFF808080,
            "red" to 0xFFE53935, "blue" to 0xFF1E88E5, "green" to 0xFF43A047, "orange" to 0xFFFB8C00, "purple" to 0xFF8E24AA, "yellow" to 0xFFFDD835)

        fun of(node: UiNode): Board {
            val frames = node.nodes("frames").filter { it.type == "Frame" }.take(MAX_FRAMES)
            // Rows of about as many frames as there are rows, so the board fits a screen.
            val columns = kotlin.math.ceil(kotlin.math.sqrt(frames.size.toDouble())).toInt().coerceIn(1, 5)
            var top = 0f
            return Board(frames.chunked(columns).flatMap { row ->
                var left = 0f
                val placed = row.map { frame ->
                    val width = frame.size("width", 390f)
                    val height = frame.size("height", 844f)
                    BoardFrame(frame.string("name")?.take(MAX_NAME) ?: "Frame", left, top, width, height, color(frame.string("background")) ?: 0xFFFFFFFF,
                        frame.nodes("shapes").take(MAX_SHAPES).mapNotNull(::shape)).also { left += width + GAP }
                }
                top += placed.maxOf { it.height } + GAP
                placed
            })
        }

        /** The design's text, for search and for where it can't be drawn. */
        fun words(node: UiNode): String = (listOfNotNull(node.string("title")?.let { "## $it" }) + of(node).frames.map { frame ->
            (listOf("### ${frame.name}") + frame.shapes.filterIsInstance<BoardShape.Words>().map { it.text }).joinToString("\n\n")
        }).joinToString("\n\n")

        fun color(text: String?): Long? {
            val hex = text?.trim()?.lowercase() ?: return null
            names[hex]?.let { return it }
            val digits = hex.removePrefix("#")
            if (!hex.startsWith("#") || digits.any { it !in "0123456789abcdef" }) return null
            return when (digits.length) {
                3 -> 0xFF000000 or digits.map { "$it$it" }.joinToString("").toLong(16)
                6 -> 0xFF000000 or digits.toLong(16)
                // Written as in CSS, with the opacity last.
                8 -> (digits.takeLast(2) + digits.take(6)).toLong(16)
                else -> null
            }
        }

        private fun UiNode.place(name: String, default: Float = 0f) = number(name)?.toFloat()?.takeIf { it.isFinite() }?.coerceIn(-MAX_SIZE, MAX_SIZE) ?: default
        private fun UiNode.size(name: String, default: Float) = place(name, default).coerceIn(1f, MAX_SIZE)

        private fun shape(n: UiNode): BoardShape? = when (n.type) {
            "Box", "Oval" -> {
                val x = n.place("x")
                val y = n.place("y")
                val fill = color(n.string("fill"))
                val stroke = color(n.string("stroke"))
                BoardShape.Box(x, y, x + n.size("width", 100f), y + n.size("height", 40f), fill ?: if (stroke == null) 0xFFE5E7EB else null,
                    n.place("radius").coerceAtLeast(0f), stroke, oval = n.type == "Oval")
            }
            "Line" -> BoardShape.Line(n.place("x1"), n.place("y1"), n.place("x2"), n.place("y2"), color(n.string("color")) ?: 0xFFD1D5DB, n.place("width", 1f).coerceIn(.5f, 100f))
            "Words" -> n.string("text")?.take(2_000)?.let { text ->
                BoardShape.Words(text, n.place("x"), n.place("y"), n.place("size", 16f).coerceIn(4f, 400f), color(n.string("color")) ?: 0xFF111827,
                    when (n.string("weight")) { "bold" -> 700; "medium" -> 500; else -> 400 }, n.number("width")?.let { n.size("width", 100f) }, n.string("align") ?: "left")
            }
            else -> null
        }
    }
}
