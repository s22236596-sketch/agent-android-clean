package com.agent.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.util.UUID

/** GGUF models run in a bundled llama.cpp server, localhost only. */
class Gguf(private val libDir: String, private val log: File) {
    private var proc: Process? = null
    private var base = ""
    private val key = UUID.randomUUID().toString()
    @Volatile private var conn: HttpURLConnection? = null
    @Volatile private var stopped = false
    val alive get() = proc?.isAlive == true

    private fun open(path: String) = (URL(base + path).openConnection() as HttpURLConnection).apply { setRequestProperty("Authorization", "Bearer $key") }

    fun start(model: File, gpu: Boolean, ctx: Int, check: () -> Unit): String {
        val bin = File(libDir, "libllamaserver.so")
        check(bin.exists()) { "GGUF engine is APK mein nahi hai" }
        for (useGpu in if (gpu) listOf(true, false) else listOf(false)) {
            stop()
            val port = ServerSocket(0).use { it.localPort }
            base = "http://127.0.0.1:$port"
            val p = ProcessBuilder(bin.path, "-m", model.path, "-c", "$ctx", "--jinja", "--host", "127.0.0.1", "--port", "$port",
                "--api-key", key, "-ngl", if (useGpu) "99" else "0").redirectErrorStream(true).redirectOutput(log).start()
            proc = p
            var tries = 0
            while (p.isAlive && tries++ < 360) {
                check()
                if (runCatching { open("/health").responseCode == 200 }.getOrDefault(false))
                    return if (useGpu && "Vulkan" in log.readText()) "GPU" else "CPU"
                Thread.sleep(500)
            }
        }
        stop()
        error("GGUF load nahi hua: " + log.readText().takeLast(300))
    }

    fun stop() { proc?.destroy(); proc = null }
    fun cancel() { stopped = true; runCatching { conn?.disconnect() } }

    private fun msg(role: String, text: String) = JSONObject().put("role", role).put("content", text)
    private fun str(o: JSONObject, k: String) = if (o.isNull(k)) "" else o.optString(k)

    fun generate(r: Llm.Request, run: ToolRun, onThought: (String) -> Unit, onText: (String) -> Unit) {
        stopped = false
        val messages = JSONArray().put(msg("system", r.system))
        r.history.forEach { messages.put(msg(if (it.role == "user") "user" else "assistant", it.text)) }
        messages.put(msg("user", r.text))
        val tools = JSONArray()
        r.tools.forEach { tools.put(JSONObject().put("type", "function").put("function", JSONObject(it.description()))) }
        repeat(8) {
            if (stopped) return
            val body = JSONObject().put("messages", messages).put("stream", true).put("max_tokens", r.effort.maxOutput)
                .put("repeat_penalty", 1.1).put("chat_template_kwargs", JSONObject().put("enable_thinking", r.thinking))
            if (tools.length() > 0) body.put("tools", tools)
            val text = StringBuilder()
            val calls = sortedMapOf<Int, Array<String>>()
            try {
                val c = open("/v1/chat/completions")
                conn = c
                c.requestMethod = "POST"; c.doOutput = true; c.readTimeout = 900_000
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                check(c.responseCode == 200) { "GGUF error: " + c.errorStream?.bufferedReader()?.readText()?.take(300) }
                c.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (stopped) break
                        if (!line.startsWith("data: {")) continue
                        val d = JSONObject(line.substring(6)).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta") ?: continue
                        str(d, "reasoning_content").let { if (it.isNotEmpty()) onThought(it) }
                        val piece = str(d, "content")
                        if (piece.isNotEmpty()) { text.append(piece); onText(piece) }
                        val a = d.optJSONArray("tool_calls") ?: continue
                        for (i in 0 until a.length()) {
                            val t = a.getJSONObject(i)
                            val s = calls.getOrPut(t.optInt("index")) { arrayOf("", "", "") }
                            if (str(t, "id").isNotEmpty()) s[0] = str(t, "id")
                            t.optJSONObject("function")?.let { f -> s[1] += str(f, "name"); s[2] += str(f, "arguments") }
                        }
                    }
                }
            } catch (e: IOException) { if (!stopped) throw e }
            if (calls.isEmpty() || stopped) return
            val list = JSONArray()
            calls.values.forEach { list.put(JSONObject().put("id", it[0]).put("type", "function").put("function", JSONObject().put("name", it[1]).put("arguments", it[2]))) }
            messages.put(msg("assistant", text.toString()).put("tool_calls", list))
            calls.values.forEach { s ->
                val out = r.tools.firstOrNull { it.name == s[1] }?.execute(s[2], run) ?: "Unknown tool ${s[1]}"
                messages.put(msg("tool", out.take(3000)).put("tool_call_id", s[0]))
            }
        }
    }
}
