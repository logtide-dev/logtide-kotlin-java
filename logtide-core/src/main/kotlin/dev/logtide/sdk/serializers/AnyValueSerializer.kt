package dev.logtide.sdk.serializers

import java.math.BigDecimal
import java.math.BigInteger
import java.util.IdentityHashMap

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*

/**
 * Custom serializer for Any type in metadata maps
 * Handles primitive types, lists, and nested maps
 */
internal object AnyValueSerializer : KSerializer<Any> {
    private const val MAX_DEPTH = 32

    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("AnyValue", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: Any) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw IllegalStateException("This serializer can only be used with Json")
        val element = serializeValue(value)

        jsonEncoder.encodeJsonElement(element)
    }

    override fun deserialize(decoder: Decoder): Any {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw IllegalStateException("This serializer can only be used with Json")

        return deserializeJsonElement(jsonDecoder.decodeJsonElement())
    }

    /**
     * Every value on its own: a cycle, a number JSON cannot hold or a value that
     * fails to read costs only itself, never the entry or the batch.
     */
    private fun serializeValue(value: Any, open: IdentityHashMap<Any, Unit> = IdentityHashMap()): JsonElement =
        try {
            when (value) {
                is BigInteger, is BigDecimal -> JsonPrimitive(value.toString())
                is Double -> if (value.isFinite()) JsonPrimitive(value) else JsonPrimitive(value.toString())
                is Float -> if (value.isFinite()) JsonPrimitive(value) else JsonPrimitive(value.toString())
                is Number -> JsonPrimitive(value)
                is String -> JsonPrimitive(value)
                is Boolean -> JsonPrimitive(value)
                is Map<*, *> -> nested(value, open) {
                    buildJsonObject {
                        value.forEach { (k, v) ->
                            if (k is String && v != null) put(k, serializeValue(v, open))
                        }
                    }
                }
                is Collection<*> -> nested(value, open) {
                    buildJsonArray {
                        value.forEach { item -> if (item != null) add(serializeValue(item, open)) }
                    }
                }
                else -> JsonPrimitive(value.toString())
            }
        } catch (e: Exception) {
            JsonPrimitive("[unreadable]")
        } catch (e: StackOverflowError) {
            JsonPrimitive("[unreadable]")
        }

    private fun nested(value: Any, open: IdentityHashMap<Any, Unit>, build: () -> JsonElement): JsonElement {
        if (open.size >= MAX_DEPTH) return JsonPrimitive("[too deep]")
        if (open.put(value, Unit) != null) return JsonPrimitive("[circular]")
        try {
            return build()
        } finally {
            open.remove(value)
        }
    }

    private fun deserializeJsonElement(element: JsonElement): Any = when (element) {
        is JsonPrimitive -> {
            when {
                element.isString -> element.content
                element.booleanOrNull != null -> element.boolean
                element.longOrNull != null -> element.long
                element.doubleOrNull != null -> element.double
                else -> element.content
            }
        }

        is JsonObject -> element.mapValues { deserializeJsonElement(it.value) }
        is JsonArray -> element.map { deserializeJsonElement(it) }
    }
}
