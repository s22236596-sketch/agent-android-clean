package com.agent.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class WorkspaceFile(val path: String, val size: Long, val modified: Long)
data class WriteResult(val path: String, val created: Boolean, val bytes: Int, val lines: Int)
data class EditResult(val path: String, val replacements: Int, val bytes: Int, val lines: Int)
data class SpillResult(val path: String, val totalChars: Int, val preview: String)
data class ZipIndexSummary(
    val name: String,
    val fileCount: Int,
    val skippedCount: Int,
    val topFiles: List<String>,
    val cached: Boolean,
)

/**
 * Isolated per-chat persistent workspace on disk.
 * Pure File-based so all file operations, ZIP packaging, and large-output spilling are unit-testable on JVM.
 */
class ProjectWorkspace(val root: File) {
    init {
        root.mkdirs()
    }

    private fun safeRelative(raw: String): String {
        val clean = raw.trim().replace('\\', '/').removePrefix("./").trimStart('/')
        require(clean.isNotBlank()) { "File path cannot be empty" }
        val parts = clean.split('/').filter { it.isNotEmpty() }
        require(parts.isNotEmpty() && parts.none { it == "." || it == ".." }) {
            "Unsafe file path: $raw"
        }
        return parts.joinToString("/")
    }

    fun resolveSafe(rawPath: String): File {
        val rel = safeRelative(rawPath)
        val target = File(root, rel).canonicalFile
        val base = root.canonicalFile
        require(target.path == base.path || target.path.startsWith(base.path + File.separator)) {
            "Path escapes workspace: $rawPath"
        }
        return target
    }

    fun writeFile(rawPath: String, content: String): WriteResult {
        val rel = safeRelative(rawPath)
        val file = resolveSafe(rel)
        val existed = file.exists()
        file.parentFile?.mkdirs()
        file.writeText(content)
        val lines = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
        return WriteResult(rel, !existed, content.toByteArray().size, lines)
    }

    fun editFile(rawPath: String, find: String, replace: String, replaceAll: Boolean = false): EditResult {
        val rel = safeRelative(rawPath)
        val file = resolveSafe(rel)
        require(file.exists() && file.isFile) { "File not found: $rel" }
        require(find.isNotEmpty()) { "'find' text cannot be empty" }
        val original = file.readText()
        require(find in original) { "Target text not found in $rel" }
        val count = if (replaceAll) {
            original.windowed(find.length, 1).count { it == find }
        } else 1
        val updated = if (replaceAll) original.replace(find, replace) else original.replaceFirst(find, replace)
        file.writeText(updated)
        val lines = if (updated.isEmpty()) 0 else updated.count { it == '\n' } + 1
        return EditResult(rel, count, updated.toByteArray().size, lines)
    }

    fun readFile(rawPath: String, offset: Int = 0, maxChars: Int = 4000): String {
        val rel = safeRelative(rawPath)
        val file = resolveSafe(rel)
        require(file.exists() && file.isFile) { "File not found: $rel" }
        val content = file.readText()
        val safeOffset = offset.coerceAtLeast(0)
        val safeMax = maxChars.coerceIn(200, 12_000)
        if (safeOffset >= content.length) return "Offset $safeOffset past end of $rel (${content.length} chars)"
        val slice = content.substring(safeOffset, minOf(content.length, safeOffset + safeMax))
        val more = if (content.length > safeOffset + safeMax) "\n...[more at offset=${safeOffset + safeMax}, total=${content.length} chars]" else ""
        return "File: $rel (offset=$safeOffset, showing ${slice.length}/${content.length} chars)\n```\n$slice\n```$more"
    }

    fun deleteFile(rawPath: String): Boolean {
        val file = resolveSafe(rawPath)
        return if (file.exists()) file.deleteRecursively() else false
    }

    fun listFiles(filter: String = "", includeInternal: Boolean = false): List<WorkspaceFile> {
        val needle = filter.trim().lowercase()
        val base = root.canonicalFile
        return base.walkTopDown()
            .filter { it.isFile }
            .mapNotNull { f ->
                val rel = f.canonicalFile.relativeTo(base).path.replace('\\', '/')
                if (!includeInternal && (rel.startsWith(".outputs/") || rel.startsWith(".deliverables/"))) return@mapNotNull null
                if (needle.isNotEmpty() && needle !in rel.lowercase()) return@mapNotNull null
                WorkspaceFile(rel, f.length(), f.lastModified())
            }
            .sortedBy { it.path }
            .toList()
    }

    /** Creates a downloadable ZIP deliverable of workspace files. */
    fun packageZip(zipName: String = "project-deliverable.zip", filter: String = ""): File {
        val cleanName = zipName.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").let {
            if (it.endsWith(".zip", true)) it else "$it.zip"
        }.ifBlank { "project-deliverable.zip" }
        val outDir = File(root, ".deliverables").apply { mkdirs() }
        val outFile = File(outDir, cleanName)
        val files = listFiles(filter, includeInternal = false)
        require(files.isNotEmpty()) { "Workspace mein pack karne ke liye koi file nahi hai" }
        ZipOutputStream(outFile.outputStream()).use { zos ->
            files.forEach { wf ->
                val f = resolveSafe(wf.path)
                zos.putNextEntry(ZipEntry(wf.path))
                f.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        return outFile
    }

    /** Stores oversized tool/MCP/shell output on disk and returns a compact head+tail summary. */
    fun spillLargeOutput(toolName: String, fullOutput: String, inlineLimit: Int = 5500): SpillResult {
        val safeName = toolName.replace(Regex("[^A-Za-z0-9_-]"), "_").take(32)
        val relPath = ".outputs/${safeName}_${UUID.randomUUID().toString().take(8)}.txt"
        val file = File(root, relPath)
        file.parentFile?.mkdirs()
        file.writeText(fullOutput)
        val headChars = (inlineLimit * 0.65).toInt()
        val tailChars = (inlineLimit * 0.25).toInt()
        val preview = buildString {
            append(fullOutput.take(headChars))
            append("\n\n...[truncated ${fullOutput.length - headChars - tailChars} chars; full output saved at $relPath — use read_workspace_file(path=\"$relPath\", offset=$headChars) to read more]...\n\n")
            append(fullOutput.takeLast(tailChars))
        }
        return SpillResult(relPath, fullOutput.length, preview)
    }

    companion object {
        fun forChat(context: Context, chatId: String): ProjectWorkspace {
            val safeId = chatId.ifBlank { "scratch" }.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64)
            return ProjectWorkspace(File(File(context.filesDir, "workspaces"), safeId))
        }
    }
}

/**
 * Caches ZIP file indexes per (path + size + mtime) so follow-up messages never re-extract
 * or re-stuff the entire ZIP into the LLM context window.
 */
object WorkspaceIndex {
    private val cache = ConcurrentHashMap<String, ZipIndexSummary>()

    fun indexZip(file: File): ZipIndexSummary {
        val key = "${file.absolutePath}:${file.length()}:${file.lastModified()}"
        cache[key]?.let { return it.copy(cached = true) }
        val summary = ZipFile(file).use { zip ->
            val all = zip.entries().asSequence().filter { !it.isDirectory }.toList()
            val clean = all.filterNot { Text.isNoisePath(it.name) }
            val top = clean
                .sortedBy { it.name }
                .take(25)
                .map { it.name }
            ZipIndexSummary(
                name = file.name,
                fileCount = clean.size,
                skippedCount = all.size - clean.size,
                topFiles = top,
                cached = false,
            )
        }
        cache[key] = summary
        return summary
    }

    fun compactReference(summary: ZipIndexSummary): String = buildString {
        append("Indexed ZIP \"${summary.name}\" (${summary.fileCount} files")
        if (summary.skippedCount > 0) append(", ${summary.skippedCount} noise skipped")
        append("). Use zip_list, zip_search, zip_read on demand — do not guess file contents.")
        if (summary.topFiles.isNotEmpty()) {
            append("\nKey files: ").append(summary.topFiles.take(12).joinToString(", "))
        }
    }

    fun clear() = cache.clear()
}

data class EnvBlocker(val area: String, val issue: String, val solution: String)

data class EnvironmentReport(
    val availRamMb: Long,
    val totalRamMb: Long,
    val freeStorageMb: Long,
    val totalStorageMb: Long,
    val online: Boolean,
    val apiLevel: Int,
    val arch: String,
    val shAvailable: Boolean,
    val termuxInstalled: Boolean,
    val githubConnected: Boolean,
    val mcpConnected: Int,
    val permissions: Map<String, Boolean>,
    val blockers: List<EnvBlocker>,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("availRamMb", availRamMb)
        .put("totalRamMb", totalRamMb)
        .put("freeStorageMb", freeStorageMb)
        .put("totalStorageMb", totalStorageMb)
        .put("online", online)
        .put("apiLevel", apiLevel)
        .put("arch", arch)
        .put("shAvailable", shAvailable)
        .put("termuxInstalled", termuxInstalled)
        .put("githubConnected", githubConnected)
        .put("mcpConnected", mcpConnected)
        .put("permissions", JSONObject(permissions))
        .put("blockers", JSONArray(blockers.map {
            JSONObject().put("area", it.area).put("issue", it.issue).put("solution", it.solution)
        }))

    fun toReadableSummary(): String = buildString {
        append("Environment Check:\n")
        append("- RAM: $availRamMb MB free / $totalRamMb MB total\n")
        append("- Storage: $freeStorageMb MB free / $totalStorageMb MB total\n")
        append("- Network: ${if (online) "Online" else "Offline"}\n")
        append("- Android API: $apiLevel ($arch)\n")
        append("- Shell: ${if (shAvailable) "sh available" else "unavailable"} | Termux: ${if (termuxInstalled) "installed" else "not installed"}\n")
        append("- GitHub: ${if (githubConnected) "connected" else "not connected"} | MCP connected: $mcpConnected\n")
        if (permissions.isNotEmpty()) {
            append("- Permissions: ").append(permissions.entries.joinToString(", ") { "${it.key}=${if (it.value) "granted" else "missing"}" }).append("\n")
        }
        if (blockers.isNotEmpty()) {
            append("\nBlockers & Recommended Solutions:\n")
            blockers.forEach { b ->
                append("- [${b.area}] ${b.issue} -> Solution: ${b.solution}\n")
            }
        }
    }.trim()
}

object EnvironmentInspector {
    fun inspect(app: AgentApp): EnvironmentReport {
        val memory = android.app.ActivityManager.MemoryInfo()
        app.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(memory)
        val availRam = memory.availMem / 1_000_000
        val totalRam = memory.totalMem / 1_000_000
        val stat = StatFs(app.filesDir.absolutePath)
        val freeStorageMb = (stat.availableBytes / 1_000_000L).coerceAtLeast(0L)
        val totalStorageMb = (stat.totalBytes / 1_000_000L).coerceAtLeast(0L)
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val online = cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val shAvailable = File("/system/bin/sh").exists() || File("/bin/sh").exists()
        val termuxInstalled = runCatching {
            app.packageManager.getPackageInfo("com.termux", 0)
            true
        }.getOrDefault(false)
        val githubConnected = app.secrets.get("github") != null
        val mcpConnected = app.mcp.connectedCount()

        val perms = buildMap {
            if (Build.VERSION.SDK_INT >= 33) {
                put("notifications", ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
            }
            put("camera", ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            put("microphone", ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            val pm = app.getSystemService(PowerManager::class.java)
            put("battery_unrestricted", pm.isIgnoringBatteryOptimizations(app.packageName))
        }

        val blockers = buildList {
            if (availRam < 900L) {
                add(EnvBlocker("RAM", "Low free RAM ($availRam MB)", "Close background apps or switch context window to 4K in Settings."))
            }
            if (freeStorageMb < 500L) {
                add(EnvBlocker("Storage", "Low free storage ($freeStorageMb MB)", "Free up space before building large archives."))
            }
            if (!online) {
                add(EnvBlocker("Network", "Device is offline", "Enable Wi-Fi/Mobile Data for web search, GitHub Actions, or remote MCP servers."))
            }
            if (!githubConnected) {
                add(EnvBlocker("GitHub", "GitHub token not connected", "Connect GitHub in Plugins -> GitHub to trigger remote APK builds via GitHub Actions."))
            }
            if (perms["notifications"] == false) {
                add(EnvBlocker("Notifications", "POST_NOTIFICATIONS missing", "Grant Notification permission in Settings for background task & approval alerts."))
            }
        }

        return EnvironmentReport(
            availRamMb = availRam,
            totalRamMb = totalRam,
            freeStorageMb = freeStorageMb,
            totalStorageMb = totalStorageMb,
            online = online,
            apiLevel = Build.VERSION.SDK_INT,
            arch = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown",
            shAvailable = shAvailable,
            termuxInstalled = termuxInstalled,
            githubConnected = githubConnected,
            mcpConnected = mcpConnected,
            permissions = perms,
            blockers = blockers,
        )
    }
}
