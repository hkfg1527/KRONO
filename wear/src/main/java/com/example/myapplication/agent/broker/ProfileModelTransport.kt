package com.example.myapplication.agent.broker

import java.io.Closeable
import java.net.Proxy
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject

/**
 * Owner-pinned HTTPS profiles only. No redirects, custom headers, proxy transit, endpoint
 * overrides, upstream error-body forwarding, or provider-specific tool operations.
 */
internal object ProfileModelTransport {
    fun supports(profile: BrokerProfile): Boolean = runCatching {
        endpoint(profile)
        true
    }.getOrDefault(false)

    internal fun reviewRoute(profile: BrokerProfile): ReviewRoute =
        ReviewRoute(endpoint(profile).toASCIIString(), profile.model, profile.protocol)

    /** The same URL/body pair the transport sends, excluding credentials and headers. */
    fun budgetMaterial(profile: BrokerProfile, request: String): Pair<String, ByteArray> =
        endpoint(profile).toASCIIString() to payload(profile, JSONObject(request), "").first
            .toByteArray(Charsets.UTF_8)

    suspend fun send(
        profile: BrokerProfile, request: String, key: String, timeoutMs: Int, attempt: ModelAttempt
    ): UpstreamResult = runInterruptible(Dispatchers.IO) {
        val target = endpoint(profile)
        val (body, headers) = payload(profile, JSONObject(request), key)
        val bytes = body.toByteArray(Charsets.UTF_8)
        val connection = target.toURL().openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        attempt.attach(Closeable { connection.disconnect() })
        with(connection) {
            requestMethod = "POST"
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = timeoutMs.coerceIn(1, 10_000)
            readTimeout = timeoutMs.coerceIn(1, 20_000)
            doOutput = true
            setFixedLengthStreamingMode(bytes.size)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            headers.forEach(::setRequestProperty)
            // Count a real HTTP attempt, not a budget reservation or Wi-Fi/profile preflight failure.
            attempt.markDispatched()
            outputStream.use { it.write(bytes) }
            val status = responseCode
            if (status !in 200..299) return@runInterruptible UpstreamResult(status)
            val output = StringBuilder()
            inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buffer = CharArray(4096)
                while (true) {
                    attempt.check()
                    val read = reader.read(buffer)
                    if (read < 0) break
                    if (output.length + read > MAX_PROVIDER_RESPONSE) return@runInterruptible UpstreamResult(502)
                    output.append(buffer, 0, read)
                }
            }
            val answer = responseText(profile.protocol, JSONObject(output.toString()))
            if (answer.isBlank()) UpstreamResult(502) else UpstreamResult(status, answer)
        }
    }

    private fun endpoint(profile: BrokerProfile): URI {
        val base = URI(profile.baseUrl.trim().trimEnd('/'))
        require(base.scheme.equals("https", ignoreCase = true) && !base.host.isNullOrBlank() &&
            base.rawUserInfo == null && base.rawQuery == null && base.rawFragment == null &&
            !base.isOpaque && base.port in -1..65_535 && base.port != 0)
        val raw = base.toASCIIString()
        return when (profile.protocol) {
            "openai_chat" -> URI(if (raw.endsWith("/chat/completions")) raw else raw + "/chat/completions")
            "openai_responses" -> URI(if (raw.endsWith("/responses")) raw else raw + "/responses")
            "anthropic_messages" -> URI(when {
                raw.endsWith("/messages") -> raw
                raw.endsWith("/v1") -> raw + "/messages"
                else -> raw + "/v1/messages"
            })
            "gemini_native" -> {
                require(profile.model.matches(Regex("[A-Za-z0-9._-]{1,160}")))
                URI(raw + "/models/" + profile.model + ":generateContent")
            }
            else -> throw IllegalArgumentException("unsupported profile")
        }
    }

    private fun payload(profile: BrokerProfile, request: JSONObject, key: String): Pair<String, Map<String, String>> {
        val messages = request.getJSONArray("messages").objects()
        val model = profile.model
        val max = request.getInt("max_tokens")
        return when (profile.protocol) {
            "openai_chat" -> request.toString() to mapOf("Authorization" to "Bearer " + key)
            "openai_responses" -> JSONObject().put("model", model).put("max_output_tokens", max)
                .put("input", request.getJSONArray("messages")).toString() to mapOf("Authorization" to "Bearer " + key)
            "anthropic_messages" -> {
                val sys = messages.filter { it.optString("role") == "system" }
                    .joinToString("\n") { it.getString("content") }
                val body = JSONObject().put("model", model).put("max_tokens", max)
                    .put("messages", JSONArray(messages.filter { it.optString("role") != "system" }))
                if (sys.isNotBlank()) body.put("system", sys)
                body.toString() to mapOf("x-api-key" to key, "anthropic-version" to "2023-06-01")
            }
            "gemini_native" -> {
                fun parts(text: String) = JSONArray().put(JSONObject().put("text", text))
                val sys = messages.filter { it.optString("role") == "system" }
                    .joinToString("\n") { it.getString("content") }
                val turns = messages.filter { it.optString("role") != "system" }.map {
                    JSONObject().put("role", if (it.optString("role") == "assistant") "model" else "user")
                        .put("parts", parts(it.getString("content")))
                }
                val body = JSONObject().put("contents", JSONArray(turns))
                    .put("generationConfig", JSONObject().put("maxOutputTokens", max))
                if (sys.isNotBlank()) body.put("system_instruction", JSONObject().put("parts", parts(sys)))
                body.toString() to mapOf("x-goog-api-key" to key)
            }
            else -> throw IllegalArgumentException("unsupported profile")
        }
    }

    private fun responseText(protocol: String, root: JSONObject): String = when (protocol) {
        "openai_chat" -> root.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.opt("content") as? String ?: ""
        "openai_responses" -> root.optJSONArray("output").objects()
            .filter { it.optString("type") == "message" && it.optString("role") == "assistant" }
            .flatMap { it.optJSONArray("content").objects() }
            .filter { it.optString("type") == "output_text" }
            .joinToString("") { it.optString("text") }
        "anthropic_messages" -> root.optJSONArray("content").objects()
            .filter { it.optString("type") == "text" }.joinToString("") { it.optString("text") }
        "gemini_native" -> root.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
            ?.optJSONArray("parts").objects().filterNot { it.optBoolean("thought") }
            .joinToString("") { it.optString("text") }
        else -> ""
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)

    private const val MAX_PROVIDER_RESPONSE = 128 * 1024
}
