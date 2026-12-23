package dev.logtide.sdk.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

// Read decoded JSON without caring whether a field is there

internal fun parseJson(text: String): JsonElement? = attempt { Json.parseToJsonElement(text) }

internal val JsonElement?.obj: JsonObject? get() = this as? JsonObject

internal fun JsonObject?.obj(key: String): JsonObject? = this?.get(key) as? JsonObject

internal fun JsonObject?.list(key: String): List<JsonElement> = (this?.get(key) as? JsonArray) ?: emptyList()

internal fun JsonObject?.objects(key: String): List<JsonObject> = list(key).filterIsInstance<JsonObject>()

internal val JsonElement?.text: String? get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject?.text(key: String): String? = this?.get(key).text

internal fun JsonObject?.long(key: String): Long? =
    (this?.get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

internal fun jsonObject(vararg pairs: Pair<String, JsonElement?>): JsonObject =
    JsonObject(buildMap { pairs.forEach { (k, v) -> if (v != null) put(k, v) } })
