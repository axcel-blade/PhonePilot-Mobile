package app.phonepilot.protocol

import io.github.optimumcode.json.schema.JsonSchema
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A failure with a code from message.schema.json, and a hint that says how to fix it. */
class PhoneException(val code: String, message: String, val hint: String? = null) : Exception(message)

sealed interface Message {
    data class Request(val id: String, val method: String, val params: JsonObject, val timeoutMs: Long) : Message
    data class Success(val id: String, val result: JsonObject) : Message
    data class Failure(val id: String, val error: PhoneException) : Message
    data class Cancel(val id: String) : Message
    data class Event(val event: String, val data: JsonObject) : Message
}

/** Reads, writes and checks messages with the same JSON Schemas as the PC. */
object Protocol {
    private const val VERSION = 1

    private val messageSchema by lazy { JsonSchema.fromJsonElement(resource("message.schema.json")) }
    private val tools by lazy { resource("tools.json").getValue("tools").jsonObject }
    private val phone by lazy { resource("phone.json") }

    /** Schemas by kind and name, for example "params:tap" and "event:hello". */
    private val schemas: Map<String, JsonSchema> by lazy {
        val methods = tools + phone.getValue("methods").jsonObject
        val events = phone.getValue("events").jsonObject
        buildMap {
            for ((name, definition) in methods) {
                put("params:$name", JsonSchema.fromJsonElement(definition.jsonObject.getValue("params")))
                put("result:$name", JsonSchema.fromJsonElement(definition.jsonObject.getValue("result")))
            }
            for ((name, schema) in events) put("event:$name", JsonSchema.fromJsonElement(schema))
        }
    }

    val toolNames: Set<String> by lazy { tools.keys }

    /** Tools that change something, unlike those that only read. */
    val actions: Set<String> by lazy { tools.filterValues { it.jsonObject.string("category") != "read" }.keys }

    private fun resource(name: String): JsonObject {
        val stream = checkNotNull(Protocol::class.java.classLoader?.getResourceAsStream(name)) { "Missing $name" }
        return Json.parseToJsonElement(stream.use { it.readBytes().decodeToString() }).jsonObject
    }

    fun isValidMessage(value: JsonElement): Boolean = messageSchema.validate(value) {}

    fun isKnownMethod(method: String): Boolean = "params:$method" in schemas

    /** The kind is "params", "result" or "event". */
    fun isValid(kind: String, name: String, value: JsonElement): Boolean =
        schemas["$kind:$name"]?.validate(value) {} ?: false

    fun parse(text: String): Message {
        val value = try {
            Json.parseToJsonElement(text)
        } catch (_: SerializationException) {
            throw PhoneException("invalid_request", "The message is not valid JSON.")
        }
        if (!isValidMessage(value)) {
            throw PhoneException(
                "invalid_request",
                "Invalid protocol message.",
                "Check that the PC and phone run compatible PhonePilot versions.",
            )
        }
        val message = value.jsonObject
        fun text(name: String) = message.getValue(name).jsonPrimitive.content
        return when (text("type")) {
            "request" -> Message.Request(
                text("id"),
                text("method"),
                message.getValue("params").jsonObject,
                text("timeoutMs").toDouble().toLong(),
            )
            "cancel" -> Message.Cancel(text("id"))
            "event" -> Message.Event(text("event"), message.getValue("data").jsonObject)
            else -> if (text("ok") == "true") {
                Message.Success(text("id"), message.getValue("result").jsonObject)
            } else {
                val error = message.getValue("error").jsonObject
                fun part(name: String) = error[name]?.jsonPrimitive?.content
                Message.Failure(
                    text("id"),
                    PhoneException(part("code").orEmpty(), part("message").orEmpty(), part("hint")),
                )
            }
        }
    }

    fun encode(message: Message): String = buildJsonObject {
        put("v", VERSION)
        when (message) {
            is Message.Request -> {
                put("type", "request")
                put("id", message.id)
                put("method", message.method)
                put("params", message.params)
                put("timeoutMs", message.timeoutMs)
            }
            is Message.Success -> {
                put("type", "response")
                put("id", message.id)
                put("ok", true)
                put("result", message.result)
            }
            is Message.Failure -> {
                put("type", "response")
                put("id", message.id)
                put("ok", false)
                put(
                    "error",
                    buildJsonObject {
                        put("code", message.error.code)
                        put("message", message.error.message.orEmpty().ifEmpty { "Unknown error." })
                        message.error.hint?.let { put("hint", it) }
                    },
                )
            }
            is Message.Cancel -> {
                put("type", "cancel")
                put("id", message.id)
            }
            is Message.Event -> {
                put("type", "event")
                put("event", message.event)
                put("data", message.data)
            }
        }
    }.toString()
}

fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Whole numbers may arrive as "5" or "5.0"; both are valid in JSON Schema. */
fun JsonObject.int(name: String): Int? = (this[name] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt()

fun JsonObject.long(name: String): Long? = (this[name] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toLong()
