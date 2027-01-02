// Host and Station use this subset of Android's org.json on the JVM.
package org.json

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

class JSONException(message: String) : Exception(message)

private fun value(v: Any): JsonElement =
    when (v) {
        is JSONObject -> v.data
        is JSONArray -> v.data
        is String -> com.google.gson.JsonPrimitive(v)
        is Number -> com.google.gson.JsonPrimitive(v)
        is Boolean -> com.google.gson.JsonPrimitive(v)
        else -> error("unsupported JSON value")
    }

private fun scalar(v: JsonElement?): Any {
    if (v == null || !v.isJsonPrimitive) throw JSONException("expected scalar")
    val p = v.asJsonPrimitive
    return when {
        p.isNumber -> p.asNumber
        p.isBoolean -> p.asBoolean
        else -> p.asString
    }
}

class JSONObject(val data: JsonObject = JsonObject()) {
    constructor(
        text: String
    ) : this(
        try {
            JsonParser.parseString(text).asJsonObject
        } catch (e: RuntimeException) {
            throw JSONException("invalid object: ${e.message}")
        }
    )

    fun put(key: String, v: Any) = apply { data.add(key, value(v)) }

    fun get(key: String) = scalar(data.get(key))

    fun has(key: String) = data.has(key)

    fun getJSONArray(key: String) = JSONArray(data.getAsJsonArray(key))

    fun optInt(key: String) = data.get(key)?.asInt ?: 0

    fun optString(key: String) = data.get(key)?.asString.orEmpty()

    override fun toString() = data.toString()
}

class JSONArray(val data: JsonArray = JsonArray()) {
    fun length() = data.size()

    fun get(i: Int) = scalar(data[i])

    fun getJSONObject(i: Int) = JSONObject(data[i].asJsonObject)

    fun put(v: Any) = apply { data.add(value(v)) }
}
