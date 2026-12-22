package dev.logtide.sdk.serializers

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonEncoder

/**
 * The metadata of an entry. The stock map serializer fails on a null value,
 * which would cost the whole entry.
 */
internal object MetadataSerializer : KSerializer<Map<String, Any>> {
    private val map = MapSerializer(String.serializer(), AnyValueSerializer)

    override val descriptor: SerialDescriptor = map.descriptor

    override fun serialize(encoder: Encoder, value: Map<String, Any>) {
        val json = encoder as? JsonEncoder
            ?: throw IllegalStateException("This serializer can only be used with Json")
        json.encodeJsonElement(AnyValueSerializer.metadata(value))
    }

    override fun deserialize(decoder: Decoder): Map<String, Any> = map.deserialize(decoder)
}
