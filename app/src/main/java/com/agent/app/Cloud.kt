package com.agent.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import kotlin.concurrent.thread

const val PROVIDER_LOCAL = "local"
const val PROVIDER_FREE = "free"
const val FREE_LABEL = "Free AI"
const val FREE_MODEL = "@cf/google/gemma-4-26b-a4b-it"
const val FREE_MODEL_LABEL = "Gemma 4 26B"
const val FREE_STT_MODEL = "@cf/openai/whisper-large-v3-turbo"

private const val MAX_TOOL_ROUNDS = 25
private val ACCOUNT_ID = Regex("[0-9a-fA-F]{32}")

private const val APP_NOTE = "(Automatic app check, not written by the user) "
private const val CONTINUE_NOTE = APP_NOTE + "Your reply was cut off. Continue exactly where you stopped, without repeating."
private const val ACT_NOTE = APP_NOTE + "You said you are doing it but called no tool, so nothing happened. Call the needed tool now, or say clearly that it is not done and why. Do not repeat your last message."
private const val BAD_ARGS = "Tool arguments were not valid JSON (usually cut off because they were too long). Nothing was done. Call again with shorter content, splitting big files into several calls."

class CloudHttpException(val code: Int, message: String) : IOException(message)

fun isCloudAccountId(value: String) = ACCOUNT_ID.matches(value.trim())

class CloudRequest(
    /** Earlier turns as (role, text); role is "user" or "model". */
    val history: List<Pair<String, String>>,
    val text: String,
    val images: List<String>,
    val system: String,
    val tools: List<AgentTool>,
    val thinking: Boolean,
    val maxOutput: Int,
)

/**
 * Free AI provider: Cloudflare Workers AI (OpenAI-compatible chat completions).
 * Tools run on the phone exactly as with the local model; only the model itself is remote.
 */
class CloudAi(
    private val accountId: () -> String?,
    private val token: () -> String?,
    private val baseUrl: String = "https://api.cloudflare.com/client/v4",
    private val retryDelayMs: Long = 2000,
) {
    @Volatile private var connection: HttpURLConnection? = null

    fun configured() = !accountId().isNullOrBlank() && !token().isNullOrBlank()

    /** Safe to call from the UI thread: closing a TLS socket is network I/O. */
    fun cancel() {
        val c = connection ?: return
        thread { runCatching { c.disconnect() } }
    }

    private class Call(val id: String, val name: String, val arguments: String)
    private class Turn(val text: String, val calls: List<Call>, val input: Int, val output: Int, val finish: String)

    fun generate(
        request: CloudRequest,
        run: ToolRun,
        isCancelled: () -> Boolean,
        onThought: () -> Unit,
        onTurnEnd: () -> Unit = {},
        onText: (String) -> Unit,
    ) {
        val messages = JSONArray().put(message("system", request.system))
        request.history.forEach { (role, text) -> messages.put(message(if (role == "user") "user" else "assistant", text)) }
        messages.put(JSONObject().put("role", "user").put("content", userContent(request)))
        val tools = JSONArray(request.tools.take(128).map { t ->
            JSONObject().put("type", "function").put(
                "function",
                JSONObject().put("name", t.name).put("description", t.description).put("parameters", t.schema),
            )
        })

        var input = 0
        var output = 0
        var streamMs = 0L
        var wroteText = false
        var continued = 0
        var nudged = 0
        var glue = false // the next turn continues the same sentence
        for (round in 1..MAX_TOOL_ROUNDS) {
            if (isCancelled()) return
            val body = JSONObject()
                .put("model", FREE_MODEL)
                .put("messages", messages)
                .put("stream", true)
                .put("stream_options", JSONObject().put("include_usage", true))
                .put("max_completion_tokens", request.maxOutput)
                .put("chat_template_kwargs", JSONObject().put("enable_thinking", request.thinking))
            if (tools.length() > 0) {
                body.put("tools", tools)
                // The last round must answer in words instead of asking for another tool.
                body.put("tool_choice", if (round == MAX_TOOL_ROUNDS) "none" else "auto")
            }

            var startOfTurn = true
            val started = System.currentTimeMillis()
            val turn = streamWithRetry(body, isCancelled, onThought) { piece ->
                if (startOfTurn && wroteText && !glue) onText("\n\n")
                startOfTurn = false
                wroteText = true
                onText(piece)
            }
            streamMs += System.currentTimeMillis() - started
            input += turn.input
            output += turn.output
            onTurnEnd()
            glue = false
            if (isCancelled()) break
            if (turn.calls.isEmpty()) {
                if (round >= MAX_TOOL_ROUNDS - 1) break
                if (turn.text.isBlank()) {
                    if (!wroteText && nudged++ < 2) continue
                    break
                }
                val note = when {
                    turn.finish == "length" && continued++ < 3 -> CONTINUE_NOTE.also { glue = true }
                    tools.length() > 0 && nudged < 2 && promisesAction(turn.text) -> ACT_NOTE.also { nudged++ }
                    else -> break
                }
                messages.put(message("assistant", turn.text)).put(message("user", note))
                continue
            }
            // The server rejects the whole request (HTTP 400) if old arguments are not valid JSON.
            val arguments = turn.calls.map { runCatching { JSONObject(it.arguments).toString() }.getOrNull() }

            messages.put(
                JSONObject().put("role", "assistant").put("content", turn.text)
                    .put("tool_calls", JSONArray(turn.calls.mapIndexed { i, call ->
                        JSONObject().put("id", call.id).put("type", "function")
                            .put("function", JSONObject().put("name", call.name).put("arguments", arguments[i] ?: "{}"))
                    }))
            )
            turn.calls.forEachIndexed { i, call ->
                if (isCancelled()) return
                val tool = request.tools.firstOrNull { it.name == call.name }
                var result = tool?.execute(call.arguments, run)
                    ?: JSONObject().put("error", "Unknown tool: ${call.name}").toString()
                if (tool != null && arguments[i] == null) result = JSONObject().put("error", BAD_ARGS).toString()
                messages.put(JSONObject().put("role", "tool").put("tool_call_id", call.id).put("content", result))
            }
        }
        if (output > 0) {
            run.tokens = JSONObject().put("input", input).put("output", output)
                .put("tps", output * 1000.0 / maxOf(1L, streamMs))
        }
    }

    /** Speech to text for voice notes (16 kHz WAV). */
    fun transcribe(audio: File): String {
        val body = JSONObject().put("audio", Base64.getEncoder().encodeToString(audio.readBytes()))
        val response = post("ai/run/$FREE_STT_MODEL", body) { it.inputStream.bufferedReader().readText() }
        return JSONObject(response).optJSONObject("result")?.optString("text").orEmpty().trim()
    }

    /** One tiny real request, so a wrong token or account id is reported before chatting. */
    fun test(): String {
        val body = JSONObject()
            .put("model", FREE_MODEL)
            .put("messages", JSONArray().put(message("user", "Reply with exactly: OK")))
            .put("max_completion_tokens", 16)
            .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        val response = post("ai/v1/chat/completions", body) { it.inputStream.bufferedReader().readText() }
        val reply = JSONObject(response).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
        checkNotNull(reply) { "Free AI se ajeeb jawab mila" }
        return reply.string("content").trim()
    }

    private fun message(role: String, text: String) = JSONObject().put("role", role).put("content", text)

    private fun userContent(request: CloudRequest): Any {
        if (request.images.isEmpty()) return request.text
        val parts = JSONArray()
        request.images.forEach { path ->
            val data = Base64.getEncoder().encodeToString(File(path).readBytes())
            parts.put(
                JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$data"))
            )
        }
        return parts.put(JSONObject().put("type", "text").put("text", request.text))
    }

    private fun <T> post(path: String, body: JSONObject, read: (HttpURLConnection) -> T): T {
        val id = accountId()?.trim().orEmpty()
        val key = token()?.trim().orEmpty()
        check(isCloudAccountId(id) && key.isNotEmpty()) { "Free AI set nahi hai: Settings me Account ID aur API token daalo." }
        val c = URL("$baseUrl/accounts/$id/$path").openConnection() as HttpURLConnection
        connection = c
        try {
            c.connectTimeout = 20_000
            c.readTimeout = 120_000
            c.requestMethod = "POST"
            c.instanceFollowRedirects = false
            c.doOutput = true
            c.setRequestProperty("Authorization", "Bearer $key")
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            if (code !in 200..299) {
                val error = runCatching { c.errorStream?.bufferedReader()?.readText() }.getOrNull().orEmpty()
                throw CloudHttpException(code, explain(code, error))
            }
            return read(c)
        } finally {
            connection = null
            c.disconnect()
        }
    }

    private fun explain(code: Int, body: String): String {
        val json = runCatching { JSONObject(body) }.getOrNull()
        val detail = json?.optJSONArray("errors")?.optJSONObject(0)?.string("message")?.ifBlank { null }
            ?: json?.optJSONObject("error")?.string("message")?.ifBlank { null }
            ?: body.take(200)
        val hint = when (code) {
            401, 403 -> "API token ya Account ID galat hai, ya token ko Workers AI permission nahi hai"
            404 -> "Account ID ya model nahi mila"
            429 -> "Free limit (10,000 neurons/day) ya rate limit khatam, baad me try karo ya Local model chuno"
            else -> "Free AI error"
        }
        return "$hint (HTTP $code) ${Diag.redact(detail)}".trim()
    }

    /** Retries a busy or dropped request only while nothing of that turn has arrived, so nothing repeats. */
    private fun streamWithRetry(
        body: JSONObject,
        isCancelled: () -> Boolean,
        onThought: () -> Unit,
        onText: (String) -> Unit,
    ): Turn {
        var attempt = 0
        while (true) {
            var received = false
            try {
                return stream(body, isCancelled, onThought) { received = true; onText(it) }
            } catch (e: IOException) {
                val limit = when {
                    e !is CloudHttpException -> 1
                    e.code == 429 || e.code >= 500 -> 2
                    else -> 0
                }
                if (received || isCancelled() || attempt++ >= limit) throw e
                Diag.log("Free AI retry", e)
                Thread.sleep(retryDelayMs * attempt)
            }
        }
    }

    private fun stream(
        body: JSONObject,
        isCancelled: () -> Boolean,
        onThought: () -> Unit,
        onText: (String) -> Unit,
    ): Turn = post("ai/v1/chat/completions", body) { c ->
        val text = StringBuilder()
        val calls = sortedMapOf<Int, Array<StringBuilder>>() // index -> id, name, arguments
        var input = 0
        var output = 0
        var finished = false
        var finish = ""
        c.inputStream.bufferedReader().use { reader ->
            while (!isCancelled()) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data == "[DONE]") {
                    finished = true
                    break
                }
                val chunk = JSONObject(data)
                chunk.optJSONObject("usage")?.let {
                    input = it.optInt("prompt_tokens", input)
                    output = it.optInt("completion_tokens", output)
                }
                val choice = chunk.optJSONArray("choices")?.optJSONObject(0) ?: continue
                if (choice.string("finish_reason").isNotEmpty()) {
                    finish = choice.string("finish_reason")
                    finished = true
                }
                val delta = choice.optJSONObject("delta") ?: continue
                if (delta.string("reasoning_content").isNotEmpty() || delta.string("reasoning").isNotEmpty()) onThought()
                val piece = delta.string("content")
                if (piece.isNotEmpty()) {
                    text.append(piece)
                    onText(piece)
                }
                val toolCalls = delta.optJSONArray("tool_calls") ?: continue
                for (i in 0 until toolCalls.length()) {
                    val part = toolCalls.getJSONObject(i)
                    val slot = calls.getOrPut(part.optInt("index", i)) { Array(3) { StringBuilder() } }
                    if (slot[0].isEmpty()) slot[0].append(part.string("id"))
                    val function = part.optJSONObject("function") ?: continue
                    if (slot[1].isEmpty()) slot[1].append(function.string("name"))
                    slot[2].append(function.string("arguments"))
                }
            }
        }
        // A dropped connection must not look like a complete answer or run half-received tool calls.
        if (!finished && !isCancelled()) throw IOException("Free AI ka jawab beech me ruk gaya, Retry karo")
        val list = calls.entries.mapNotNull { (index, s) ->
            if (s[1].isEmpty()) null
            else Call(s[0].toString().ifEmpty { "call_${System.nanoTime()}_$index" }, s[1].toString(), s[2].toString().ifBlank { "{}" })
        }
        Turn(text.toString(), list, input, output, finish)
    }

    /** optString turns JSON null into the text "null"; this does not. */
    private fun JSONObject.string(key: String): String = if (isNull(key)) "" else optString(key)
}
