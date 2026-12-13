package com.rokid.context.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentHashMap

/**
 * Some Azure deployments (the gpt-5 reasoning family) take only their default temperature and answer HTTP 400 `unsupported_value`, `param: temperature`, for anything else.
 * The provider records the first such answer per deployment (this process only); later requests leave the field out, and the ROUTER sends the rejected call once more
 * through its own gate (a new permit, a Forget check and a fresh data-saver reservation), so the second request is admitted and counted like any other.
 */
object TemperatureSupport {
    private val rejected: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun key(style: String, endpoint: String, deployment: String): String = "$style|${endpoint.trimEnd('/')}|$deployment"
    fun isRejected(key: String): Boolean = key in rejected
    fun note(key: String) { rejected.add(key) }

    /** Structured, never prose: HTTP 400 whose JSON error names the `temperature` parameter with an unsupported-value or unsupported-parameter code. Anything else is a real rejection. */
    fun isRejection(code: Int, body: String): Boolean {
        if (code != 400) return false
        return try {
            val error = Json.parseToJsonElement(body).jsonObject["error"]?.jsonObject ?: return false
            val param = error["param"]?.jsonPrimitive?.contentOrNull
            val errorCode = error["code"]?.jsonPrimitive?.contentOrNull
            param == "temperature" && (errorCode == "unsupported_value" || errorCode == "unsupported_parameter")
        } catch (_: Exception) {
            false
        }
    }

    internal fun clearForTest() { rejected.clear() }
}
