package com.agent.app

import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class ShellResult(
    val command: String,
    val output: String,
    val exitCode: Int,
    val durationMs: Long,
    val cwd: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("command", command)
        .put("output", output)
        .put("exitCode", exitCode)
        .put("durationMs", durationMs)
        .put("cwd", cwd)
}

/**
 * Bounded, secret-redacted shell executor scoped to a chat's workspace directory.
 */
object ShellExecutor {
    private val DANGEROUS_PATTERNS = listOf(
        Regex("rm\\s+-rf\\s+/($|\\s)"),
        Regex("rm\\s+-rf\\s+~"),
        Regex("\\bmkfs\\b"),
        Regex("\\bdd\\s+if="),
        Regex(":\\(\\)\\s*\\{"),
        Regex("\\b(shutdown|reboot|poweroff)\\b"),
        Regex("(^|\\s)(su|sudo)\\s"),
    )

    private val READ_ONLY_PREFIXES = setOf(
        "ls", "pwd", "cat", "head", "tail", "wc", "grep", "find", "echo", "date", "uname", "which", "env", "df", "free", "id",
    )

    fun validateCommand(command: String) {
        val trimmed = command.trim()
        require(trimmed.isNotEmpty()) { "Shell command cannot be empty" }
        require(trimmed.length <= 2000) { "Shell command too long (max 2000 chars)" }
        for (pattern in DANGEROUS_PATTERNS) {
            require(!pattern.containsMatchIn(trimmed)) {
                "Blocked unsafe shell command pattern"
            }
        }
    }

    fun isReadOnly(command: String): Boolean {
        val trimmed = command.trim()
        if (trimmed.contains('>') || trimmed.contains(';') || trimmed.contains("&&") || trimmed.contains("||") || trimmed.contains('`') || trimmed.contains("$(")) {
            return false
        }
        val firstWord = trimmed.split(Regex("\\s+")).firstOrNull()?.lowercase().orEmpty()
        return firstWord in READ_ONLY_PREFIXES
    }

    fun execute(command: String, cwd: File, timeoutSec: Int = 15): ShellResult {
        validateCommand(command)
        cwd.mkdirs()
        val safeTimeout = timeoutSec.coerceIn(2, 45).toLong()
        val shPath = listOf("/system/bin/sh", "/bin/sh", "sh").firstOrNull { p ->
            p == "sh" || File(p).exists()
        } ?: "sh"

        val start = System.currentTimeMillis()
        val process = ProcessBuilder(shPath, "-c", command)
            .directory(cwd)
            .redirectErrorStream(true)
            .start()

        val outputBuilder = StringBuilder()
        val readerThread = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { reader ->
                    val buf = CharArray(2048)
                    while (outputBuilder.length < 16_000) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        outputBuilder.append(buf, 0, minOf(n, 16_000 - outputBuilder.length))
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val finished = process.waitFor(safeTimeout, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            readerThread.join(500)
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            val partial = Diag.redact(outputBuilder.toString().trim())
            return ShellResult(
                command = command,
                output = (if (partial.isNotEmpty()) "$partial\n" else "") + "[Timed out after ${safeTimeout}s]",
                exitCode = 124,
                durationMs = elapsed,
                cwd = cwd.absolutePath,
            )
        }
        readerThread.join(1000)
        val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
        val cleanOutput = Diag.redact(outputBuilder.toString().trimEnd())
        return ShellResult(
            command = command,
            output = cleanOutput.ifBlank { "(no output)" },
            exitCode = process.exitValue(),
            durationMs = elapsed,
            cwd = cwd.absolutePath,
        )
    }
}

data class AgentSkill(
    val id: String,
    val name: String,
    val description: String,
    val keywords: Set<String>,
    val instructions: String,
)

/** Built-in autonomous worker skills that AGENT discovers and invokes on demand. */
object SkillRegistry {
    val skills = listOf(
        AgentSkill(
            id = "android_apk_builder",
            name = "Android APK Builder",
            description = "Scaffold Kotlin/Jetpack Compose Android apps, configure Gradle & GitHub Actions CI, trigger remote APK builds, and return APK artifacts.",
            keywords = setOf("android", "apk", "kotlin", "compose", "gradle", "manifest", "build"),
            instructions = """
                1. Inspect workspace with list_workspace_files and check_environment.
                2. Create/edit Kotlin source files, build.gradle.kts, AndroidManifest.xml, and .github/workflows/build.yml.
                3. If local Android SDK/Gradle is unavailable on-device, push/trigger via GitHub Actions (github_trigger_workflow + github_workflow_runs + github_artifacts) and return the APK download/run link.
                4. Always package a source ZIP deliverable with package_zip when requested.
            """.trimIndent(),
        ),
        AgentSkill(
            id = "web_app_builder",
            name = "Web App & Site Builder",
            description = "Build responsive HTML/CSS/JS or React web apps, test locally, and package deployable ZIP bundles.",
            keywords = setOf("web", "website", "html", "css", "javascript", "react", "landing", "dashboard", "ui"),
            instructions = """
                1. Create clean, responsive, self-contained HTML/CSS/JS files in the workspace (index.html, styles.css, app.js).
                2. Verify syntax and links via run_shell or read_workspace_file.
                3. Package with package_zip so the user gets an immediately downloadable deliverable.
            """.trimIndent(),
        ),
        AgentSkill(
            id = "code_auditor",
            name = "Codebase Auditor & Debugger",
            description = "Audit existing codebases/ZIPs, identify bugs, security issues, missing features, and implement verified fixes.",
            keywords = setOf("audit", "bug", "fix", "debug", "error", "crash", "review", "refactor", "security"),
            instructions = """
                1. Use zip_list / zip_search / zip_read or list_workspace_files / read_workspace_file to inspect actual code before making claims.
                2. Identify root causes, edit files cleanly with edit_file, and run tests via run_tests or run_shell.
                3. Report exact file paths, fixes, and test results.
            """.trimIndent(),
        ),
        AgentSkill(
            id = "research_analyst",
            name = "Deep Web Research Analyst",
            description = "Search multiple web sources, read full pages, verify download links, and synthesize cited answers.",
            keywords = setOf("search", "research", "latest", "news", "compare", "docs", "documentation", "find"),
            instructions = """
                1. Run web_search with focused queries.
                2. Use fetch_page on top authoritative results and cite every claim as [n].
                3. Verify any downloadable file links with check_download before calling them downloads.
            """.trimIndent(),
        ),
        AgentSkill(
            id = "self_repair_debugger",
            name = "Self-Repair & Alternative Route",
            description = "Recover from tool/build failures by diagnosing logs, checking environment blockers, and switching to alternative routes.",
            keywords = setOf("fail", "failed", "retry", "alternative", "permission", "blocker", "broken"),
            instructions = """
                1. Call check_environment to detect RAM, storage, network, or permission blockers.
                2. Inspect error details or GitHub Actions logs (github_workflow_logs).
                3. If a permission or token is missing, clearly explain the blocker and recommended solution to the user and ask for approval.
                4. Otherwise switch to an alternative route (e.g., remote GitHub Actions build instead of local build) and retry.
            """.trimIndent(),
        ),
    )

    fun get(idOrName: String): AgentSkill? {
        val needle = idOrName.trim().lowercase()
        return skills.firstOrNull { it.id.equals(needle, true) || it.name.equals(needle, true) }
            ?: skills.firstOrNull { needle in it.id || needle in it.name.lowercase() }
    }

    fun discoverForQuery(query: String): List<AgentSkill> {
        val words = query.lowercase().split(Regex("[^a-z0-9_]+")).filter { it.length >= 3 }.toSet()
        if (words.isEmpty()) return emptyList()
        return skills.filter { s -> s.keywords.any { it in words } }.take(3)
    }

    fun summaryForPrompt(): String = skills.joinToString("\n") { "- ${it.id}: ${it.description}" }
}

object WorkerTools {
    fun build(
        app: AgentApp,
        chatId: String,
        workspace: ProjectWorkspace,
        approvals: Approvals,
        gitHub: GitHub?,
    ): List<AgentTool> {
        return listOf(
            AgentTool(
                "create_file",
                "Create or overwrite a file in the project workspace. Returns file stats and registers it as a viewable deliverable.",
                listOf(Param("path", "relative file path, e.g. src/MainActivity.kt"), Param("content", "full file content")),
            ) { a, run ->
                val res = workspace.writeFile(a.getString("path"), a.getString("content"))
                val abs = workspace.resolveSafe(res.path).absolutePath
                run.addDeliverable("file", res.path.substringAfterLast('/'), abs, res.bytes.toLong())
                JSONObject()
                    .put("status", if (res.created) "created" else "updated")
                    .put("path", res.path)
                    .put("bytes", res.bytes)
                    .put("lines", res.lines)
                    .toString()
            },
            AgentTool(
                "edit_file",
                "Edit an existing file in the project workspace by replacing a target text block.",
                listOf(
                    Param("path", "relative file path"),
                    Param("find", "exact text to replace"),
                    Param("replace", "new replacement text"),
                    Param("replace_all", "true to replace all occurrences (default false)", required = false),
                ),
            ) { a, run ->
                val replaceAll = a.optString("replace_all").equals("true", true)
                val res = workspace.editFile(a.getString("path"), a.getString("find"), a.getString("replace"), replaceAll)
                val abs = workspace.resolveSafe(res.path).absolutePath
                run.addDeliverable("file", res.path.substringAfterLast('/'), abs, res.bytes.toLong())
                JSONObject()
                    .put("status", "edited")
                    .put("path", res.path)
                    .put("replacements", res.replacements)
                    .put("lines", res.lines)
                    .toString()
            },
            AgentTool(
                "read_workspace_file",
                "Read a file from the project workspace (or spilled large tool output) with pagination.",
                listOf(Param("path", "relative file path"), Param("offset", "char offset (default 0)", required = false)),
            ) { a, _ ->
                val offset = a.optString("offset").toIntOrNull() ?: 0
                workspace.readFile(a.getString("path"), offset)
            },
            AgentTool(
                "list_workspace_files",
                "List all files created or stored in this chat's persistent workspace.",
                listOf(Param("filter", "optional substring filter", required = false)),
            ) { a, _ ->
                val files = workspace.listFiles(a.optString("filter"))
                if (files.isEmpty()) "Workspace is empty (no files created yet)."
                else files.joinToString("\n") { "- ${it.path} (${it.size}B)" }
            },
            AgentTool(
                "delete_workspace_file",
                "Delete a file from the project workspace.",
                listOf(Param("path", "relative file path")),
            ) { a, _ ->
                val path = a.getString("path")
                val ok = workspace.deleteFile(path)
                if (ok) "Deleted $path" else "File not found: $path"
            },
            AgentTool(
                "package_zip",
                "Package workspace files into a downloadable ZIP archive deliverable.",
                listOf(
                    Param("name", "zip filename, e.g. my-app-source.zip", required = false),
                    Param("filter", "optional path substring filter", required = false),
                ),
            ) { a, run ->
                val name = a.optString("name").ifBlank { "project-source.zip" }
                val zip = workspace.packageZip(name, a.optString("filter"))
                run.addDeliverable("zip", zip.name, zip.absolutePath, zip.length())
                JSONObject()
                    .put("status", "packaged")
                    .put("name", zip.name)
                    .put("path", zip.absolutePath)
                    .put("sizeBytes", zip.length())
                    .toString()
            },
            AgentTool(
                "run_shell",
                "Execute a command with the app's basic Android sh in the chat's workspace directory (no python, node, git or pkg: use termux_shell for those). Captures stdout/stderr, exit code, and timing. Mutating commands require user approval.",
                listOf(
                    Param("command", "shell command to execute"),
                    Param("timeout_sec", "timeout in seconds (2-45, default 15)", required = false),
                ),
            ) { a, _ ->
                val cmd = a.getString("command")
                ShellExecutor.validateCommand(cmd)
                if (!ShellExecutor.isReadOnly(cmd)) {
                    check(
                        approvals.ask(
                            "Shell command chalayein?",
                            "Directory: ${workspace.root.name}\n\n$ $cmd",
                            category = "Shell Execution",
                            source = "Terminal",
                        )
                    ) { "User ne shell command mana kar diya" }
                }
                val timeout = a.optString("timeout_sec").toIntOrNull() ?: 15
                ShellExecutor.execute(cmd, workspace.root, timeout).toJson().toString()
            },
            AgentTool(
                "use_skill",
                "Activate a specialized AGENT skill and load its execution workflow.",
                listOf(Param("skill", "skill id: android_apk_builder, web_app_builder, code_auditor, research_analyst, or self_repair_debugger")),
            ) { a, _ ->
                val name = a.getString("skill")
                val skill = SkillRegistry.get(name)
                    ?: error("Unknown skill '$name'. Available: ${SkillRegistry.skills.joinToString { it.id }}")
                "Skill: ${skill.name}\n${skill.instructions}"
            },
            AgentTool(
                "check_environment",
                "Inspect device RAM, storage, network, shell/Termux, permissions, GitHub, MCP status, and any blockers.",
                emptyList(),
            ) { _, _ ->
                EnvironmentInspector.inspect(app).toReadableSummary()
            },
            AgentTool(
                "save_memory",
                "Save a persistent project fact, decision, or preference for this chat workspace.",
                listOf(Param("key", "short memory key"), Param("value", "memory value")),
            ) { a, _ ->
                app.db.saveMemory(chatId, a.getString("key"), a.getString("value"))
                "Saved memory '${a.getString("key")}'"
            },
            AgentTool(
                "recall_memory",
                "Recall all saved project memory entries for this chat workspace.",
                emptyList(),
            ) { _, _ ->
                val items = app.db.memories(chatId)
                if (items.isEmpty()) "No project memory saved yet."
                else items.entries.joinToString("\n") { "${it.key}: ${it.value}" }
            },
            AgentTool(
                "run_tests",
                "Run a test command in the workspace or verify workspace files.",
                listOf(Param("command", "optional shell test command (e.g. 'sh test.sh' or 'python3 -m unittest')", required = false)),
            ) { a, _ ->
                val cmd = a.optString("command").trim()
                if (cmd.isNotEmpty()) {
                    ShellExecutor.validateCommand(cmd)
                    check(
                        approvals.ask(
                            "Test command chalayein?",
                            "$ $cmd",
                            category = "Testing",
                            source = "Test Runner",
                        )
                    ) { "User ne test run mana kar diya" }
                    ShellExecutor.execute(cmd, workspace.root, 30).toJson().toString()
                } else {
                    val files = workspace.listFiles()
                    "Verified ${files.size} workspace file(s): " + files.take(15).joinToString(", ") { it.path }
                }
            },
            AgentTool(
                "build_project",
                "Build project locally if supported, or check/trigger remote GitHub Actions build for APK deliverables.",
                listOf(
                    Param("repo", "optional GitHub owner/name for remote Actions build", required = false),
                    Param("workflow", "workflow filename or id (e.g. build.yml)", required = false),
                ),
            ) { a, _ ->
                val repo = a.optString("repo").trim()
                val workflow = a.optString("workflow").trim().ifBlank { "build.yml" }
                val env = EnvironmentInspector.inspect(app)
                if (repo.isNotEmpty() && gitHub != null) {
                    val runs = gitHub.workflowRunsSummary(repo)
                    "Local Android SDK is not on-device; checked GitHub Actions for $repo ($workflow):\n$runs\nUse github_trigger_workflow to start a fresh build or github_artifacts to get APK links."
                } else {
                    buildString {
                        append("On-device Android APK compilation requires Gradle + Android SDK (not bundled in mobile sandbox).\n")
                        append("Alternative routes:\n")
                        append("1. Package source ZIP with package_zip.\n")
                        append("2. Push/trigger build on GitHub Actions (connect GitHub in Plugins if not connected).\n")
                        if (env.blockers.isNotEmpty()) {
                            append("\nEnvironment notes:\n")
                            env.blockers.forEach { append("- ${it.area}: ${it.issue} (${it.solution})\n") }
                        }
                    }
                }
            },
        )
    }
}
