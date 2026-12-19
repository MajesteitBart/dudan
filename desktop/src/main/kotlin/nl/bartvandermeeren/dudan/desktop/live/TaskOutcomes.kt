package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.*

/** A split is advisory. It can introduce boundaries, never omit or rewrite the user's words. */
internal data class RequestedParts(val text: List<String>) : LiveCommand {
    companion object {
        fun parse(json: String) = runCatching {
            RequestedParts(Json.parseToJsonElement(json).jsonArray.map {
                require(it.jsonPrimitive.isString)
                it.jsonPrimitive.content.trim().also { value -> require(value.isNotEmpty()) }
            }.also { require(it.isNotEmpty()) })
        }.getOrNull()
    }
}

/** Only accepted from a separate, read-only verification request. */
internal data class OutcomeReview(val rows: List<Row>) : LiveCommand {
    data class Row(val status: String, val reason: String)
    companion object {
        fun parse(json: String) = runCatching {
            OutcomeReview(Json.parseToJsonElement(json).jsonArray.map {
                val pair = it.jsonArray
                require(pair.size == 2 && pair.all { value -> value.jsonPrimitive.isString })
                val status = pair[0].jsonPrimitive.content
                require(status in setOf("verified", "pending", "blocked"))
                val reason = pair[1].jsonPrimitive.content.trim()
                require(reason.isNotBlank())
                Row(status, reason.take(240))
            }.also { require(it.isNotEmpty()) })
        }.getOrNull()
    }
}

internal class TaskOutcomes {
    private var parts = emptyList<String>()
    private var review = emptyList<OutcomeReview.Row>()
    @Volatile var newEvidence: String? = null
        private set

    @Synchronized fun begin(goal: String) {
        if (parts.isEmpty()) parts = listOf(goal)
    }

    @Synchronized fun refine(instruction: String) {
        if (parts.isNotEmpty()) parts = parts + instruction
    }

    @Synchronized fun split(proposal: RequestedParts): Boolean {
        fun List<String>.text() = joinToString("").filterNot(Char::isWhitespace)
        fun List<String>.boundaries() = runningFold(0) { n, part -> n + part.count { !it.isWhitespace() } }
        if (parts.text() != proposal.text.text() || !proposal.text.boundaries().containsAll(parts.boundaries())) return false
        if (parts.size != proposal.text.size) review = emptyList()
        parts = proposal.text
        return true
    }

    @Synchronized fun snapshot(): JsonArray = buildJsonArray {
        parts.forEachIndexed { index, text ->
            add(buildJsonObject {
                put("part", text)
                val previous = review.getOrNull(index)
                put("status", previous?.status ?: "pending")
                previous?.let { put("reason", it.reason) }
            })
        }
    }

    /** Reject missing rows as a unit. Never shift later evidence onto an earlier request. */
    @Synchronized fun accept(result: OutcomeReview): Boolean {
        if (result.rows.size != parts.size) return false
        newEvidence = result.rows.mapIndexedNotNull { index, row ->
            row.reason.takeIf { row.status == "verified" && review.getOrNull(index)?.status != "verified" }
        }.lastOrNull()
        review = result.rows
        LiveTrace.current()?.event("executor.outcomes", "parts" to parts.size,
            "verified" to review.count { it.status == "verified" },
            "blocked" to review.count { it.status == "blocked" })
        return true
    }

    @Synchronized fun hasReview() = review.isNotEmpty()

    @Synchronized fun missing(): String = parts.mapIndexedNotNull { index, part ->
        val row = review.getOrNull(index)
        if (row?.status == "verified") null else listOfNotNull(part, row?.reason).joinToString(". ")
    }.joinToString("\n")
}
