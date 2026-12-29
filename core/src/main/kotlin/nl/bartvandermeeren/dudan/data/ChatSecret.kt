package nl.bartvandermeeren.dudan.data

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

/** Only the label is public. This type has no serializer and never belongs to a message or saved draft. */
class ChatSecret(val name: String, private val value: String) {
    init {
        require(validName(name) && validValue(value)) { "Invalid secret attachment" }
    }

    override fun toString() = "ChatSecret([redacted])"

    internal fun wire() = buildJsonObject {
        put("name", name)
        put("value", value)
    }

    internal fun visibleIn(text: String): Boolean = text.contains(value)

    // Match the relay. A short PIN can occur by chance inside an opaque run ID.
    internal fun reflectedIn(text: String): Boolean = text == value || (value.length >= 8 && visibleIn(text))

    internal fun reflectedIn(fields: JsonElement): Boolean = when (fields) {
        is JsonObject -> fields.values.any { reflectedIn(it) }
        is JsonArray -> fields.any { reflectedIn(it) }
        is JsonPrimitive -> fields.isString && reflectedIn(fields.content)
    }

    companion object {
        private val label = Regex("[A-Z][A-Z0-9_]{0,47}")
        fun validName(name: String): Boolean = label.matches(name)

        fun validValue(value: String): Boolean {
            if (value.length > 4096 || value.isBlank() || value.any { it == '\r' || it == '\n' || it == '\u0000' }) return false
            return try {
                value.encodeToByteArray(throwOnInvalidSequence = true).size <= 4096
            } catch (_: java.nio.charset.CharacterCodingException) {
                false
            }
        }

        internal fun validBatch(values: List<ChatSecret>) =
            values.size in 1..4 && values.map { it.name }.toSet().size == values.size
    }
}
