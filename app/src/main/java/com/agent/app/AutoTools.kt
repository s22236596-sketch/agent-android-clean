package com.agent.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.util.Base64
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import kotlin.concurrent.thread
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

fun termuxTool(app: AgentApp, ws: ProjectWorkspace) = AgentTool(
    "termux_shell",
    "Run any bash command in the user's Termux and get its output. Use it whenever something must be run, checked, installed or served. " +
        "Workspace files are copied into the current folder first. To serve a website run: nohup python -m http.server 8000 >/dev/null 2>&1 & and give http://127.0.0.1:8000",
    listOf(Param("command", "bash command")),
) { a, _ ->
    val command = a.getString("command")
    if (!allowCommand(app, "Termux command", command, "Termux")) return@AgentTool "User denied the command"
    var size = 0L
    // A file is copied again only after the app changed it, so edits made inside Termux survive.
    val sync = ws.root.walkTopDown().filter { it.isFile && '\'' !in it.path }.takeWhile { size += it.length(); size < 150_000 }.joinToString("") {
        val rel = it.relativeTo(ws.root).path
        val stamp = "${it.lastModified()}-${it.length()}"
        "s='./.agent-sync/$rel'; if [ ! -f './$rel' ] || [ \"\$(cat \"\$s\" 2>/dev/null)\" != '$stamp' ]; then " +
            "mkdir -p \"\$(dirname './$rel')\" \"\$(dirname \"\$s\")\"; " +
            "echo ${Base64.encodeToString(it.readBytes(), Base64.NO_WRAP)} | base64 -d > './$rel'; echo '$stamp' > \"\$s\"; fi\n"
    }
    val script = "mkdir -p ~/agent-ws/${ws.root.name} && cd ~/agent-ws/${ws.root.name} || exit 1\n$sync" + termuxJob(UUID.randomUUID().toString().take(8), command)
    val action = "com.agent.app.TERMUX." + UUID.randomUUID()
    val queue = ArrayBlockingQueue<Bundle>(1)
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { queue.offer(i.getBundleExtra("result") ?: Bundle()) }
    }
    ContextCompat.registerReceiver(app, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
    try {
        val flags = PendingIntent.FLAG_ONE_SHOT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val reply = PendingIntent.getBroadcast(app, action.hashCode(), Intent(action).setPackage(app.packageName), flags)
        app.startService(
            Intent("com.termux.RUN_COMMAND").setClassName("com.termux", "com.termux.app.RunCommandService")
                .putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
                .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-l"))
                .putExtra("com.termux.RUN_COMMAND_STDIN", script)
                .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", reply)
        ) ?: error("Termux nahi mila")
        val b = queue.poll(120, TimeUnit.SECONDS) ?: error("Timeout: lambe kaam ko nohup se background mein chalao")
        "exit ${b.getInt("exitCode", -1)}\n${b.getString("stdout").orEmpty().let { clipOutput(it) }}\n${clipOutput(b.getString("stderr").orEmpty(), 300, 800)}\n${b.getString("errmsg").orEmpty()}"
    } finally {
        app.unregisterReceiver(receiver)
    }
}

/** Runs the command as a job; after [wait] seconds it keeps running and the log path is returned. */
fun termuxJob(id: String, command: String, wait: Int = 100): String = listOf(
    "mkdir -p ~/.agent-jobs",
    "log=~/.agent-jobs/$id.log; job=~/.agent-jobs/$id.sh",
    "cat > \"\$job\" <<'AGENT_$id'",
    command,
    "AGENT_$id",
    "nohup bash \"\$job\" > \"\$log\" 2>&1 < /dev/null &",
    "pid=\$!",
    "timeout $wait tail --pid=\$pid -f /dev/null",
    "if kill -0 \$pid 2>/dev/null; then",
    "  echo \"STILL RUNNING (pid \$pid). Do not start it again. Check later: kill -0 \$pid; tail -n 40 \$log\"",
    "  tail -n 40 \"\$log\"",
    "else",
    "  wait \$pid; code=\$?",
    "  if [ \$(wc -c < \"\$log\") -gt 60000 ]; then head -c 4000 \"\$log\"; echo; echo ...; tail -c 8000 \"\$log\"; else cat \"\$log\"; fi",
    "  rm -f \"\$log\" \"\$job\"; exit \$code",
    "fi",
).joinToString("\n", postfix = "\n")

/** Asks before a command unless the user chose "always allow"; destructive commands always ask. */
fun allowCommand(app: AgentApp, title: String, command: String, source: String): Boolean {
    val risky = isDestructive(command)
    if (!risky && app.generator.prefs.getBoolean("allowCommands", false)) return true
    return app.approvals.ask(
        title, command, "Shell", source,
        onAlways = if (risky) null else ({ app.setBoolPref("allowCommands", true) }),
        rememberAs = if (risky) null else "cmd\n$source\n$command",
    )
}

private val callBlock = Regex("(?s)(?:```(?:json|tool_call)?|<tool_call>)\\s*(\\{.*?\\})\\s*(?:```|</tool_call>)")
private val callName = Regex("\"(?:tool_name|name)\"\\s*:\\s*\"(\\w+)\"")

/** Models without native tool calling print the call as text. Approvals still apply. */
fun runTextToolCalls(text: String, tools: List<AgentTool>, run: ToolRun): String? =
    callBlock.findAll(text).mapNotNull { m ->
        val raw = m.groupValues[1]
        val tool = tools.firstOrNull { it.name == callName.find(raw)?.groupValues?.get(1) } ?: return@mapNotNull null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return@mapNotNull "${tool.name}: invalid JSON, send one valid object"
        val args = json.optJSONObject("parameters") ?: json.optJSONObject("arguments") ?: json
        "${tool.name}: " + tool.execute(args.toString(), run).take(1500)
    }.take(5).toList().takeIf { it.isNotEmpty() }?.joinToString("\n")

fun isLooping(s: CharSequence): Boolean {
    if (s.length < 300) return false
    val tail = s.takeLast(800).toString()
    val words = tail.replace("*", "").split(Regex("\\s+")).filter { it.isNotEmpty() }.takeLast(40)
    if (words.size == 40 && words.toSet().size <= 3 && words.any { w -> w.any(Char::isLetter) }) return true
    val unit = tail.takeLast(80)
    return unit.any(Char::isLetter) && tail.split(unit).size > 3
}

/** Serves one chat workspace on localhost only. */
object Preview {
    private var server: ServerSocket? = null
    @Volatile private var root: File? = null

    @Synchronized
    fun start(dir: File): String {
        root = dir.canonicalFile
        val s = server ?: ServerSocket(0, 20, InetAddress.getByName("127.0.0.1")).also { s ->
            server = s
            thread(isDaemon = true) { while (true) { val c = s.accept(); thread { runCatching { handle(c) } } } }
        }
        return "http://127.0.0.1:${s.localPort}/"
    }

    private fun handle(c: Socket) = c.use {
        c.soTimeout = 3000
        val line = c.getInputStream().bufferedReader().readLine() ?: return@use
        val path = URLDecoder.decode(line.split(" ").getOrElse(1) { "/" }.substringBefore('?'), "UTF-8").trimStart('/')
        val base = root ?: return@use
        val f = File(base, path.ifEmpty { "index.html" }).canonicalFile
        val ok = f.path.startsWith(base.path + File.separator) && f.isFile
        val body = if (ok) f.readBytes() else "Not found".toByteArray()
        val type = mapOf("html" to "text/html", "css" to "text/css", "js" to "application/javascript",
            "svg" to "image/svg+xml", "png" to "image/png", "jpg" to "image/jpeg")[f.extension.lowercase()] ?: "text/plain"
        val head = "HTTP/1.1 ${if (ok) "200 OK" else "404 Not Found"}\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        c.getOutputStream().apply { write(head.toByteArray()); write(body); flush() }
    }
}

fun previewTool(workspace: ProjectWorkspace) =
    AgentTool("serve_website", "Start the workspace website (index.html) and return a link for the user.", listOf<Param>()) { _, _ ->
        check(File(workspace.root, "index.html").isFile) { "index.html is missing in the workspace" }
        "Link: " + Preview.start(workspace.root)
    }
