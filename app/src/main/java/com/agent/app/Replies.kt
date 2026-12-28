package com.agent.app

import org.json.JSONObject

/* Pure helpers for showing an agent's reply: channel markup, tool/text order, command output. */

private const val CHANNEL_CLOSE = "<channel|>"
private const val THINK_OPEN = "<think>"
private const val THINK_CLOSE = "</think>"
private val OPENERS = listOf("<|channel>thought", "<|channel>analysis")
private val STRAY = listOf(CHANNEL_CLOSE, "<|channel>", "<turn|>", "<|turn>model", "<|turn>", "<end_of_turn>", "<|think|>")
private val MARKERS = OPENERS + THINK_OPEN + STRAY

/** Length of the longest tail of [s] that could still grow into one of [markers]. */
private fun partialTail(s: CharSequence, markers: List<String>): Int {
    val max = minOf(s.length, markers.maxOf { it.length } - 1)
    for (n in max downTo 1) {
        val tail = s.substring(s.length - n)
        if (markers.any { it.length > n && it.startsWith(tail) }) return n
    }
    return 0
}

/** Removes model-internal thought blocks from streamed text, even when a marker is split across pieces. */
class ThoughtFilter(private val onThought: () -> Unit = {}, private val onText: (String) -> Unit) {
    private val buffer = StringBuilder()
    private var closer: String? = null // non-null while inside a thought block
    private var wrote = false // visible text in the current model turn

    val inThought get() = closer != null

    @Synchronized
    fun feed(piece: String) {
        buffer.append(piece)
        drain()
    }

    /** One model turn ended (a tool is about to run, or the answer is complete). */
    @Synchronized
    fun endTurn() {
        if (closer == null && buffer.isNotEmpty()) onText(buffer.toString())
        buffer.setLength(0)
        closer = null
        wrote = false
    }

    private fun emit(end: Int) {
        if (end <= 0) return
        val text = buffer.substring(0, end)
        buffer.delete(0, end)
        if (text.isNotBlank()) wrote = true
        onText(text)
    }

    private fun drain() {
        while (buffer.isNotEmpty()) {
            val close = closer
            if (close != null) {
                onThought()
                val end = buffer.indexOf(close)
                if (end < 0) {
                    buffer.delete(0, buffer.length - partialTail(buffer, listOf(close)))
                    return
                }
                buffer.delete(0, end + close.length)
                closer = null
                continue
            }
            val safe = buffer.length - partialTail(buffer, MARKERS)
            var at = -1
            var marker = ""
            for (m in MARKERS) {
                val i = buffer.indexOf(m)
                if (i < 0 || i >= safe) continue
                // "<think>" is only a thought block at the very start; later it is ordinary text.
                if (m == THINK_OPEN && (wrote || buffer.substring(0, i).isNotBlank())) continue
                if (at < 0 || i < at || (i == at && m.length > marker.length)) {
                    at = i
                    marker = m
                }
            }
            if (at < 0) {
                emit(safe)
                return
            }
            emit(at)
            buffer.delete(0, marker.length)
            closer = when {
                marker in OPENERS -> CHANNEL_CLOSE
                marker == THINK_OPEN -> THINK_CLOSE
                else -> null
            }
        }
    }
}

/** Cleans a whole saved reply (chats written before the live filter existed). */
fun cleanModelText(text: String): String {
    if ('<' !in text) return text
    val out = StringBuilder()
    val filter = ThoughtFilter { out.append(it) }
    filter.feed(text)
    // An unclosed marker must not hide the rest of a saved answer.
    if (filter.inThought) return (OPENERS + STRAY).fold(text) { t, m -> t.replace(m, "") }
    filter.endTurn()
    return out.toString()
}

fun isCommandTool(name: String) = name == "termux_shell" || name == "run_shell" ||
    (name.startsWith("mcp_") && (name.endsWith("shell_exec") || name.endsWith("_shell") || name.endsWith("start_background_job")))

class ShellOutput(val output: String, val exitCode: Int)

private val EXIT_LINE = Regex("^exit (-?\\d+)")

/** Reads what a command tool returned: app shell JSON, MCP JSON, or Termux "exit N" text. */
fun parseShellResult(raw: String): ShellOutput {
    val json = runCatching { JSONObject(raw) }.getOrNull()
    if (json != null) {
        val codeKey = listOf("exitCode", "exit_code").firstOrNull { json.has(it) }
        val code = when {
            codeKey == null -> 0
            json.isNull(codeKey) -> -1
            else -> json.optInt(codeKey, -1)
        }
        val parts = listOf("output", "stdout", "stderr", "error")
            .filter { json.has(it) && !json.isNull(it) }
            .map { json.optString(it).trimEnd() }
            .filter { it.isNotBlank() }
        val known = codeKey != null || parts.isNotEmpty()
        return ShellOutput(if (known) parts.joinToString("\n") else raw, if (json.has("error") && codeKey == null) 1 else code)
    }
    EXIT_LINE.find(raw)?.let { return ShellOutput(raw.substring(it.range.last + 1).trim(), it.groupValues[1].toInt()) }
    if (raw.startsWith("User denied")) return ShellOutput(raw, 1)
    return ShellOutput(raw, 0)
}

/** One piece of a reply, in the order it happened: either text or tool activity. */
class Segment(val text: String? = null, val tools: List<JSONObject> = emptyList())

/** Puts each tool card where it ran inside the answer. Every command gets a card of its own. */
fun timeline(text: String, tools: List<JSONObject>): List<Segment> {
    // Replies saved by older versions have no position: keep their original layout.
    if (tools.isEmpty() || tools.none { it.has("at") }) {
        val clean = cleanModelText(text)
        return listOfNotNull(
            tools.takeIf { it.isNotEmpty() }?.let { Segment(tools = it) },
            clean.takeIf { it.isNotBlank() }?.let { Segment(it) },
        )
    }
    val out = mutableListOf<Segment>()
    var group = mutableListOf<JSONObject>()
    var cursor = 0
    fun flush() {
        if (group.isNotEmpty()) out += Segment(tools = group)
        group = mutableListOf()
    }
    fun addText(end: Int) {
        val part = text.substring(cursor, end)
        if (part.isNotBlank()) {
            flush()
            out += Segment(part.trim('\n'))
        }
        cursor = end
    }
    for (tool in tools) {
        addText(tool.optInt("at").coerceIn(cursor, text.length))
        if (isCommandTool(tool.optString("name"))) {
            flush()
            out += Segment(tools = listOf(tool))
        } else group += tool
    }
    flush()
    addText(text.length)
    return out
}

private val PROMISE = Regex(
    "\\b(kar|bana|likh|chala|dekh) ?rah[ai] (hoon|hun|hu)\\b" +
        "|\\b(shuru|start) (kar|ho) ?rah[aei]\\b|\\bshuru karte hain\\b" +
        "|\\bi(['’]?m| am| will|['’]ll) (now )?(going to )?(creat|writ|build|check|run|start|install|generat|mak)" +
        "|\\blet['’]?s go\\b|\\blet me (now )?(check|create|write|run|read|start)\\b" +
        "|\\bintezaa?r\\b|\\bwait kijiye\\b|\\bstand by\\b|\\bplease hold\\b|\\bin progress\\b" +
        "|(^|\\n)action:",
    RegexOption.IGNORE_CASE,
)

/** True when a reply ends by saying work is happening, although no tool was called. */
fun promisesAction(text: String): Boolean {
    val tail = cleanModelText(text).replace("*", "").takeLast(400)
    // Asking the user something is a valid way to stop.
    if (tail.takeLast(200).contains('?')) return false
    return PROMISE.containsMatchIn(tail)
}

/** What really ran in earlier turns, so the model neither repeats it nor believes its own promises. */
fun actionLog(metas: List<String?>, limit: Int = 20): String = metas.flatMap { meta ->
    val tools = runCatching { JSONObject(meta ?: "{}").optJSONArray("tools") }.getOrNull()
    (0 until (tools?.length() ?: 0)).mapNotNull { tools?.optJSONObject(it) }
}.takeLast(limit).joinToString("\n") { t ->
    val what = listOf("shellCommand", "filePath", "args").map { t.optString(it) }.firstOrNull { it.isNotBlank() }.orEmpty()
    "- ${t.optString("name")} ${what.replace('\n', ' ').take(100)} (${t.optString("state")})"
}

/** Keeps the start and end of a long earlier message, so one long answer cannot push out all history. */
fun clipHistory(text: String, max: Int = 6000): String =
    if (text.length <= max) text else text.take(max * 2 / 3) + "\n…\n" + text.takeLast(max / 4)
