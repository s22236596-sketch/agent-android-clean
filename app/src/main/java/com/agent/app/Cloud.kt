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
const val FREE_STT_MODEL = "@cf/openai/whisper-large-v3-turbo"

private const val MAX_TOOL_ROUNDS = 40
/** Replies in a row that only promise work. Any real tool call starts the count again. */
private const val MAX_EMPTY_PROMISES = 3
private val ACCOUNT_ID = Regex("[0-9a-fA-F]{32}")

private const val APP_NOTE = "(Automatic app check, not written by the user) "
private const val CONTINUE_NOTE = APP_NOTE + "Your reply was cut off. Continue exactly where you stopped, without repeating."
private const val ACT_NOTE = APP_NOTE + "You said you are doing it but called no tool, so nothing happened. Call the needed tool now, or say clearly that it is not done and why. Do not repeat your last message."
private const val BAD_ARGS = "Tool arguments were not valid JSON (usually cut off because they were too long). Nothing was done. Call again with shorter content, splitting big files into several calls."

class CloudHttpException(val code: Int, message: String, val quotaOver: Boolean = false) : IOException(message) {
    /** Cloudflare has no capacity right now; waiting or another model can still answer. */
    val busy get() = !quotaOver && (code == 429 || code >= 500)
}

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
    /** Same value for one chat, so Cloudflare can reuse its cache of the prompt. */
    val session: String = "",
    val reasoning: String = "medium",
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
    private val model: () -> FreeModel = { FREE_MODELS.first() },
    private val onUsage: (FreeModel, Int, Int) -> Unit = { _, _, _ -> },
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

    /** Returns the label of the model that answered. */
    fun generate(
        request: CloudRequest,
        run: ToolRun,
        isCancelled: () -> Boolean,
        onThought: (String) -> Unit,
        onTurnEnd: () -> Unit = {},
        onText: (String) -> Unit,
    ): String {
        val messages = JSONArray().put(message("system", request.system))
        request.history.forEach { (role, text) -> messages.put(message(if (role == "user") "user" else "assistant", text)) }
        messages.put(JSONObject().put("role", "user").put("content", userContent(request)))
        val tools = JSONArray(request.tools.take(128).map { t ->
            JSONObject().put("type", "function").put(
                "function",
                JSONObject().put("name", t.name).put("description", t.description).put("parameters", t.schema),
            )
        })

        val needsVision = request.images.isNotEmpty()
        var current = model()
        if (needsVision && !current.vision) current = FREE_MODELS.first { it.vision }
        val tried = mutableSetOf(current.id)
        var input = 0
        var output = 0
        var streamMs = 0L
        var wroteText = false
        var continued = 0
        var promises = 0
        var empty = 0
        var glue = false // the next turn continues the same sentence
        for (round in 1..MAX_TOOL_ROUNDS) {
            if (isCancelled()) return current.label
            compact(messages)
            val body = JSONObject()
                .put("model", current.id)
                .put("messages", messages)
                .put("stream", true)
                .put("stream_options", JSONObject().put("include_usage", true))
                .put("max_completion_tokens", request.maxOutput)
            thinkingParams(body, current, request.thinking, request.reasoning)
            if (tools.length() > 0) {
                body.put("tools", tools)
                // The last round must answer in words instead of asking for another tool.
                body.put("tool_choice", if (round == MAX_TOOL_ROUNDS) "none" else "auto")
            }

            run.setPhase("${current.label} se connect ho raha hai…")
            var startOfTurn = true
            var arrived = false
            val started = System.currentTimeMillis()
            val turn = try {
                streamWithRetry(body, request.session, run, isCancelled, onThought) { piece ->
                    arrived = true
                    if (startOfTurn && wroteText && !glue) onText("\n\n")
                    startOfTurn = false
                    wroteText = true
                    onText(piece)
                }
            } catch (e: CloudHttpException) {
                val next = if (e.busy && !arrived && round < MAX_TOOL_ROUNDS) fallbackModel(tried, needsVision) else null
                if (next == null) throw e
                run.setPhase("${current.label} busy hai, ${next.label} se try…")
                current = next
                tried += next.id
                continue
            }
            streamMs += System.currentTimeMillis() - started
            input += turn.input
            output += turn.output
            onUsage(current, turn.input, turn.output)
            onTurnEnd()
            glue = false
            if (isCancelled()) break
            if (turn.calls.isEmpty()) {
                if (round >= MAX_TOOL_ROUNDS - 1) break
                if (turn.text.isBlank()) {
                    if (!wroteText && empty++ < 2) continue
                    break
                }
                val note = when {
                    turn.finish == "length" && continued++ < 3 -> CONTINUE_NOTE.also {
                        glue = true
                        run.setPhase("Adhoora jawab aage likh raha hai…")
                    }
                    tools.length() > 0 && promises < MAX_EMPTY_PROMISES && promisesAction(turn.text) -> ACT_NOTE.also { promises++ }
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
                if (isCancelled()) return current.label
                val tool = request.tools.firstOrNull { it.name == call.name }
                var result = tool?.execute(call.arguments, run)
                    ?: JSONObject().put("error", "Unknown tool: ${call.name}").toString()
                if (tool != null && arguments[i] == null) result = JSONObject().put("error", BAD_ARGS).toString()
                messages.put(JSONObject().put("role", "tool").put("tool_call_id", call.id).put("content", result))
            }
            promises = 0
        }
        if (output > 0) {
            run.tokens = JSONObject().put("input", input).put("output", output)
                .put("tps", output * 1000.0 / maxOf(1L, streamMs))
        }
        return current.label
    }

    /** Old, long tool results are resent every round and eat the daily quota; keep the newest ones whole. */
    private fun compact(messages: JSONArray) {
        val results = (0 until messages.length()).map { messages.getJSONObject(it) }.filter { it.optString("role") == "tool" }
        if (results.sumOf { it.optString("content").length } <= 40_000) return
        results.dropLast(4).forEach {
            val content = it.optString("content")
            if (content.length > 700) it.put("content", content.take(500) + "\n… [old result shortened]")
        }
    }

    private fun thinkingParams(body: JSONObject, model: FreeModel, thinking: Boolean, reasoning: String) {
        if (model.effortStyle) body.put("reasoning_effort", if (thinking) reasoning else "low")
        else body.put("chat_template_kwargs", JSONObject().put("enable_thinking", thinking))
    }

    /** Speech to text for voice notes (16 kHz WAV). */
    fun transcribe(audio: File): String {
        val body = JSONObject().put("audio", Base64.getEncoder().encodeToString(audio.readBytes()))
        val response = post("ai/run/$FREE_STT_MODEL", body) { it.inputStream.bufferedReader().readText() }
        return JSONObject(response).optJSONObject("result")?.optString("text").orEmpty().trim()
    }

    /** One tiny real request, so a wrong token, account id or model is reported before chatting. */
    fun test(): String {
        val chosen = model()
        val body = JSONObject()
            .put("model", chosen.id)
            .put("messages", JSONArray().put(message("user", "Reply with exactly: OK")))
            .put("max_completion_tokens", 64)
        thinkingParams(body, chosen, false, "low")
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

    private fun <T> post(path: String, body: JSONObject, session: String = "", read: (HttpURLConnection) -> T): T {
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
            if (session.isNotEmpty()) c.setRequestProperty("x-session-affinity", session)
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            if (code !in 200..299) {
                val error = runCatching { c.errorStream?.bufferedReader()?.readText() }.getOrNull().orEmpty()
                throw failure(code, error)
            }
            return read(c)
        } finally {
            connection = null
            c.disconnect()
        }
    }

    private fun failure(code: Int, body: String): CloudHttpException {
        val json = runCatching { JSONObject(body) }.getOrNull()
        val detail = json?.optJSONArray("errors")?.optJSONObject(0)?.string("message")?.ifBlank { null }
            ?: json?.optJSONObject("error")?.string("message")?.ifBlank { null }
            ?: body.take(200)
        val quotaOver = code == 429 && body.contains("daily free allocation", ignoreCase = true)
        val hint = when {
            quotaOver -> "Aaj ka free quota (10,000 neurons) khatam ho gaya, ${resetTimeText()} par dobara milega. Tab tak Local model chuno ya Cloudflare Workers Paid plan lo"
            code == 429 -> "Cloudflare server abhi busy hai, thodi der baad Retry karo"
            code == 403 && body.contains("paid", ignoreCase = true) -> "Ye model free plan me nahi hai, Settings me dusra model chuno"
            code == 401 || code == 403 -> "API token ya Account ID galat hai, ya token ko Workers AI permission nahi hai"
            code == 404 -> "Account ID ya model nahi mila"
            else -> "Free AI error"
        }
        return CloudHttpException(code, "$hint (HTTP $code) ${Diag.redact(detail)}".trim(), quotaOver)
    }

    /** Retries a busy or dropped request only while nothing of that turn has arrived, so nothing repeats. */
    private fun streamWithRetry(
        body: JSONObject,
        session: String,
        run: ToolRun,
        isCancelled: () -> Boolean,
        onThought: (String) -> Unit,
        onText: (String) -> Unit,
    ): Turn {
        var attempt = 0
        while (true) {
            var received = false
            try {
                return stream(body, session, run, isCancelled, onThought) { received = true; onText(it) }
            } catch (e: IOException) {
                val limit = when {
                    e is java.net.UnknownHostException -> 3 // network switching needs a little longer
                    e !is CloudHttpException -> 1
                    e.busy -> 2
                    else -> 0 // a used-up daily quota or a wrong key will not fix itself
                }
                if (received || isCancelled() || attempt++ >= limit) throw e
                Diag.log("Free AI retry", e)
                run.setPhase((if (e is CloudHttpException) "Server busy" else "Network dikkat") + ", dobara try ($attempt/$limit)…")
                Thread.sleep(retryDelayMs * attempt * attempt)
            }
        }
    }

    private fun stream(
        body: JSONObject,
        session: String,
        run: ToolRun,
        isCancelled: () -> Boolean,
        onThought: (String) -> Unit,
        onText: (String) -> Unit,
    ): Turn = post("ai/v1/chat/completions", body, session) { c ->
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
                val thought = delta.string("reasoning_content").ifEmpty { delta.string("reasoning") }
                if (thought.isNotEmpty()) onThought(thought)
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
                    if (slot[1].isEmpty()) {
                        slot[1].append(function.string("name"))
                        // Writing the arguments (a whole file, say) takes a while: show what is coming.
                        if (slot[1].isNotEmpty()) run.setPhase(preparingStatus(slot[1].toString()))
                    }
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
