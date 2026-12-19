package com.thomaswcode.dictationapp.core.cleanup

import com.thomaswcode.dictationapp.core.settings.AppSettings
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class ChatResult(
    val content: String,
    val inputTokens: Int?,
    val outputTokens: Int?,
    val stopReason: String?,
    val cacheRead: Int = 0,
    val cacheWrite: Int = 0,
)

internal class LunaHttpError(val code: Int) : IOException()

/** OpenAI Responses always uses its own origin, regardless of the Anthropic endpoint in Settings. */
internal class LunaClient(private val calls: Call.Factory, private val stream: Boolean = true) {
    private fun request(key: String, path: String) = Request.Builder()
        .url("https://api.openai.com/v1/$path")
        .header("Authorization", "Bearer $key")

    suspend fun warmUp(key: String) {
        send(request(key, "models/${AppSettings.DEFAULT_LLM_MODEL}").build()) { it.string() }
    }

    suspend fun complete(key: String, instructions: String, input: String, limit: Int): ChatResult {
        val body = buildJsonObject {
            put("model", AppSettings.DEFAULT_LLM_MODEL)
            put("service_tier", "fast")
            putJsonObject("reasoning") { put("effort", "none") }
            put("store", false)
            put("stream", stream)
            put("instructions", instructions)
            put("input", input)
            put("max_output_tokens", limit)
        }
        val post = request(key, "responses").post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val root = send(post) {
            if (stream) readCompleted(it.source()) else Json.parseToJsonElement(it.string()).jsonObject
        }
        require(root.field("status") == "completed")
        val text = buildString {
            for (item in root.getValue("output").jsonArray) {
                val message = item.jsonObject
                if (message.field("type") != "message") continue
                require(message.field("role") == "assistant" && message.field("status") == "completed")
                for (part in message.getValue("content").jsonArray) {
                    require(part.jsonObject.field("type") == "output_text")
                    append(part.jsonObject.field("text"))
                }
            }
        }
        require(text.isNotBlank())
        val usage = root.getValue("usage").jsonObject
        // Responses includes cached tokens in input_tokens. History counts these separately.
        val cached = usage["input_tokens_details"]?.jsonObject?.get("cached_tokens")?.jsonPrimitive?.int ?: 0
        return ChatResult(text, usage.getValue("input_tokens").jsonPrimitive.int - cached,
            usage.getValue("output_tokens").jsonPrimitive.int, "end_turn", cached)
    }

    private fun JsonObject.field(name: String): String = getValue(name).jsonPrimitive.also { require(it.isString) }.content

    // Buffer one SSE event at a time. Only the final response has the full output and usage.
    private fun readCompleted(source: BufferedSource): JsonObject {
        val data = StringBuilder()
        while (true) {
            data.clear()
            var event: String? = null
            while (true) {
                val line = source.readUtf8Line() ?: throw IOException()
                when {
                    line.isEmpty() -> break
                    line.startsWith("event:") -> event = line.substringAfter(':').trimStart()
                    line.startsWith("data:") -> data.appendLine(line.substringAfter(':').removePrefix(" "))
                }
            }
            if (data.isEmpty() && event == null) continue
            val payload = Json.parseToJsonElement(data.toString()).jsonObject
            val type = payload.field("type")
            require(event == null || event == type)
            when (type) {
                "response.completed" -> return payload.getValue("response").jsonObject
                "error", "response.failed", "response.incomplete", "response.cancelled",
                "response.refusal.delta", "response.refusal.done" -> throw IOException()
            }
        }
    }

    // Read on OkHttp's thread. Cancellation must interrupt a stalled body as well as the headers.
    private suspend fun <T> send(request: Request, read: (ResponseBody) -> T): T = suspendCancellableCoroutine { cont ->
        val call = calls.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                try {
                    val body = response.use {
                        if (!it.isSuccessful) throw LunaHttpError(it.code)
                        read(it.body ?: throw IOException())
                    }
                    cont.resume(body)
                } catch (e: Exception) {
                    cont.resumeWithException(e)
                }
            }
        })
    }

    companion object {
        val http by lazy { OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build() }
    }
}
