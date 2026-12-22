package dev.logtide.sdk.serializers

import java.math.BigDecimal
import java.io.InputStream
import java.math.BigInteger
import java.nio.ByteBuffer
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
    /** Above this a JSON number is no longer read back exactly. */
    private const val MAX_EXACT = 9_007_199_254_740_991L

    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("AnyValue", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: Any) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw IllegalStateException("This serializer can only be used with Json")
        val element = serializeValue(value)

        jsonEncoder.encodeJsonElement(element)
    }

    /** A metadata object; Java callers, and casts, can put null where the type says there is none. */
    fun metadata(value: Map<String, Any?>): JsonElement = serializeValue(value)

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
                is Long -> if (value in -MAX_EXACT..MAX_EXACT) JsonPrimitive(value) else JsonPrimitive(value.toString())
                is Number -> JsonPrimitive(value)
                is String -> JsonPrimitive(value)
                is Boolean -> JsonPrimitive(value)
                is Map<*, *> -> nested(value, open) {
                    buildJsonObject {
                        value.forEach { (k, v) ->
                            // a null the caller put there is part of what they logged
                            put(k.toString(), v?.let { serializeValue(it, open) } ?: JsonNull)
                        }
                    }
                }
                is Collection<*> -> nested(value, open) {
                    buildJsonArray {
                        value.forEach { item -> add(item?.let { serializeValue(it, open) } ?: JsonNull) }
                    }
                }
                // bytes are described, not sent; a stream is not read
                is ByteArray -> JsonPrimitive("[binary, ${value.size} bytes]")
                is ByteBuffer -> JsonPrimitive("[binary, ${value.remaining()} bytes]")
                is InputStream -> JsonPrimitive("[binary stream]")
                is Array<*> -> serializeValue(value.asList(), open)
                is IntArray -> serializeValue(value.asList(), open)
                is LongArray -> serializeValue(value.asList(), open)
                is ShortArray -> serializeValue(value.asList(), open)
                is FloatArray -> serializeValue(value.asList(), open)
                is DoubleArray -> serializeValue(value.asList(), open)
                is BooleanArray -> serializeValue(value.asList(), open)
                is CharArray -> JsonPrimitive(String(value))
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
