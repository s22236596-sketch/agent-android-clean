package com.agent.app

import org.json.JSONArray
import org.json.JSONObject

/** Live record of what tools & skills did during one answer; persisted as the message's meta. */
class ToolRun(
    private val workspace: ProjectWorkspace? = null,
    private val onChange: () -> Unit = {},
) {
    private val events = mutableListOf<JSONObject>()
    private val sources = LinkedHashMap<String, JSONObject>()
    private val images = mutableListOf<JSONObject>()
    private val deliverables = LinkedHashMap<String, JSONObject>()
    private var thinking = false
    private var phase: String? = null
    var tokens: JSONObject? = null
    /** Length of the answer text right now, so each tool card is shown where it happened. */
    var textOffset: (() -> Int)? = null
    /** Same length, without ending the model turn (used while the model is still thinking). */
    var position: (() -> Int)? = null
    private var thought: JSONObject? = null
    private var thoughtShown = 0L
    val hasEvents: Boolean get() = synchronized(this) { events.any { it.optString("name") != THOUGHT } }

    /** Adds reasoning text to the current thought, or opens a new one where the answer stands now. */
    fun addThought(text: String) {
        if (text.isEmpty()) return
        val at = position?.invoke()
        var notify = false
        synchronized(this) {
            val t: JSONObject = thought ?: run {
                if (text.isBlank()) return
                val fresh = JSONObject()
                fresh.put("name", THOUGHT).put("kind", "thought").put("state", "running")
                    .put("startedAt", System.currentTimeMillis()).put("text", "")
                if (at != null) fresh.put("at", at)
                events.add(fresh)
                thought = fresh
                notify = true
                fresh
            }
            t.put("text", (t.optString("text") + text).takeLast(6000))
            phase = "Thinking…"
            val now = System.currentTimeMillis()
            if (now - thoughtShown > 150) {
                thoughtShown = now
                notify = true
            }
        }
        if (notify) onChange()
    }

    /** An answer or a tool follows, so the current thought is complete. */
    fun endThought() {
        synchronized(this) {
            val t = thought ?: return
            thought = null
            t.put("state", "done").put("ms", (System.currentTimeMillis() - t.optLong("startedAt")).coerceAtLeast(0L))
        }
    }

    fun setThinking(active: Boolean, notify: Boolean = true) {
        val changed = synchronized(this) {
            if (thinking == active) false else {
                thinking = active
                true
            }
        }
        if (changed && notify) onChange()
    }

    fun setPhase(text: String?, notify: Boolean = true) {
        val changed = synchronized(this) {
            if (phase == text) false else {
                phase = text
                true
            }
        }
        if (changed && notify) onChange()
    }

    fun start(name: String, args: String, extra: Map<String, Any?> = emptyMap()): JSONObject {
        endThought()
        val at = textOffset?.invoke()
        val e = JSONObject()
            .put("name", name)
            .put("kind", classifyKind(name))
            .put("args", args.take(240))
            .put("state", "running")
            .put("startedAt", System.currentTimeMillis())
        extra.forEach { (k, v) -> if (v != null) e.put(k, v) }
        if (at != null) e.put("at", at)
        if (name == "create_file" || name == "write_file" || name == "edit_file" || name == "read_workspace_file") {
            val path = runCatching { JSONObject(args).optString("path") }.getOrNull()
            if (!path.isNullOrBlank()) e.put("filePath", path)
        }
        if (isCommandTool(name)) {
            val command = runCatching { JSONObject(args).optString("command") }.getOrNull()
            if (!command.isNullOrBlank()) e.put("shellCommand", Diag.redact(command).take(4000))
        }
        synchronized(this) {
            events.add(e)
            phase = toolStatus(name)
        }
        onChange()
        return e
    }

    fun updateEvent(e: JSONObject, patch: JSONObject.() -> Unit) {
        synchronized(this) { e.patch() }
        onChange()
    }

    fun finish(e: JSONObject, ok: Boolean, detail: String, extra: Map<String, Any?> = emptyMap()) {
        synchronized(this) {
            val start = e.optLong("startedAt", 0L)
            if (start > 0L) e.put("ms", (System.currentTimeMillis() - start).coerceAtLeast(0L))
            e.put("state", if (ok) "done" else "failed")
                .put("detail", Diag.redact(detail).take(1400))
            extra.forEach { (k, v) -> if (v != null) e.put(k, v) }
            phase = "Thinking…"
        }
        onChange()
    }

    fun spillIfLarge(toolName: String, result: String, limit: Int = 5500): String {
        if (result.length <= limit) return result
        val ws = workspace ?: return result.take(limit)
        return runCatching { ws.spillLargeOutput(toolName, result, limit).preview }.getOrElse { result.take(limit) }
    }

    @Synchronized
    fun addDeliverable(kind: String, name: String, target: String, sizeBytes: Long = 0L) {
        deliverables[target] = JSONObject()
            .put("kind", kind)
            .put("name", name)
            .put("target", target)
            .put("size", sizeBytes)
    }

    /** Returns the citation number for a URL. Stores optional snippet for rich source previews. */
    @Synchronized
    fun cite(url: String, title: String, snippet: String = ""): Int {
        val existing = sources[url]
        if (existing == null) {
            sources[url] = JSONObject()
                .put("url", url)
                .put("title", title.ifBlank { url })
                .put("snippet", snippet.take(240))
        } else {
            if (existing.optString("title").isBlank() && title.isNotBlank()) existing.put("title", title)
            if (existing.optString("snippet").isBlank() && snippet.isNotBlank()) existing.put("snippet", snippet.take(240))
        }
        return sources.keys.indexOf(url) + 1
    }

    @Synchronized
    fun addImages(query: String, items: JSONArray) {
        images.add(JSONObject().put("query", query).put("items", items))
    }

    @Synchronized
    fun json(): String = JSONObject()
        .put("tools", JSONArray(events))
        .put("sources", JSONArray(sources.values.toList()))
        .put("images", JSONArray(images))
        .put("deliverables", JSONArray(deliverables.values.toList()))
        .put("thinking", thinking)
        .put("phase", phase)
        .put("tokens", tokens)
        .toString()

    companion object {
        fun classifyKind(name: String): String = when {
            isCommandTool(name) -> "shell"
            name == "create_file" || name == "write_file" -> "file_create"
            name == "edit_file" -> "file_edit"
            name == "read_file" || name == "read_workspace_file" || name == "zip_read" -> "file_read"
            name == "use_skill" -> "skill"
            name.startsWith("mcp_") -> "mcp"
            name == "web_search" || name == "fetch_page" || name == "image_search" || name == "check_download" -> "web"
            name == "build_project" || name == "github_trigger_workflow" || name == "package_zip" -> "build"
            name == "run_tests" -> "test"
            name == "check_environment" -> "env"
            name == "save_memory" || name == "recall_memory" -> "memory"
            name.startsWith("github_") -> "github"
            name.startsWith("zip_") || name.endsWith("_workspace_files") || name == "delete_workspace_file" -> "file"
            else -> "tool"
        }
    }
}

class Param(val name: String, val description: String, val required: Boolean = true, val type: String = "string")

class AgentTool(
    val name: String,
    val description: String,
    val schema: JSONObject,
    private val body: (JSONObject, ToolRun) -> String,
) {
    constructor(name: String, description: String, params: List<Param>, body: (JSONObject, ToolRun) -> String) :
        this(name, description, schemaOf(params), body)

    fun description(): String = JSONObject().put("name", name).put("description", description).put("parameters", schema).toString()

    /** Validates arguments, runs, records status. Failures are reported to the model as errors, never invented results. */
    fun execute(raw: String, run: ToolRun): String {
        val event = run.start(name, raw)
        return try {
            val args = JSONObject(raw.ifBlank { "{}" })
            val required = schema.optJSONArray("required") ?: JSONArray()
            for (i in 0 until required.length()) require(args.has(required.getString(i))) { "Missing argument: ${required.getString(i)}" }
            val rawResult = body(args, run)
            val result = run.spillIfLarge(name, rawResult)
            val shell = if (isCommandTool(name)) parseShellResult(rawResult) else null
            val extra = if (shell == null) extractEventMetadata(name, args, rawResult) else mapOf(
                "shellOutput" to Diag.redact(shell.output).takeLast(8000),
                "exitCode" to shell.exitCode,
                "shellCwd" to runCatching { JSONObject(rawResult).optString("cwd") }.getOrNull()?.ifBlank { null },
            )
            run.finish(event, shell == null || shell.exitCode == 0, result, extra)
            result
        } catch (t: Exception) {
            val message = Diag.redact(t.message ?: t.javaClass.simpleName)
            Diag.log("tool $name: $message")
            run.finish(event, false, message)
            JSONObject().put("error", message).toString()
        }
    }

    private fun extractEventMetadata(name: String, args: JSONObject, rawResult: String): Map<String, Any?> {
        return when (name) {
            "create_file", "write_file", "edit_file" -> {
                val path = args.optString("path")
                val content = args.optString("content").ifBlank { args.optString("replace") }
                mapOf(
                    "filePath" to path.ifBlank { null },
                    "fileContent" to content.take(16_000).ifBlank { null },
                )
            }
            "use_skill" -> mapOf("skillName" to args.optString("skill").ifBlank { null })
            else -> emptyMap()
        }
    }

    companion object {
        fun schemaOf(params: List<Param>): JSONObject {
            val props = JSONObject()
            params.forEach { props.put(it.name, JSONObject().put("type", it.type).put("description", it.description)) }
            return JSONObject().put("type", "object").put("properties", props)
                .put("required", JSONArray(params.filter { it.required }.map { it.name }))
        }
    }
}
