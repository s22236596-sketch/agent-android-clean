package com.agent.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Base64

data class RepoSummary(
    val fullName: String,
    val description: String,
    val isPrivate: Boolean,
    val stars: Int,
    val language: String,
)

class GitHub(private val token: () -> String?, private val approve: (String, String, String, String) -> Boolean = { _, _, _, _ -> false }) {
    private fun api(path: String, method: String = "GET", body: JSONObject? = null): String {
        val headers = buildMap {
            put("Accept", "application/vnd.github+json")
            token()?.let { put("Authorization", "Bearer $it") }
            if (body != null) put("Content-Type", "application/json")
        }
        val r = Net.request("https://api.github.com$path", method, headers, body?.toString())
        when (r.code) {
            401 -> error("GitHub login expire ya galat hai. Plugins mein dobara connect karo.")
            403 -> error("GitHub ne mana kiya (permission ya rate limit)")
            404 -> error("GitHub par nahi mila ya access nahi hai")
        }
        check(r.code in 200..299) { "GitHub HTTP ${r.code}" }
        return r.text
    }

    private fun objects(a: JSONArray) = (0 until a.length()).map { a.getJSONObject(it) }
    private fun repoPath(repo: String): String {
        require(Regex("[\\w.-]+/[\\w.-]+").matches(repo) && ".." !in repo) { "repo 'owner/name' format mein do" }
        return "/repos/$repo"
    }

    fun user(): String = JSONObject(api("/user")).getString("login")
    fun repos(): List<String> = objects(JSONArray(api("/user/repos?per_page=100&sort=pushed"))).map { it.getString("full_name") }

    fun repoItems(): List<RepoSummary> = objects(JSONArray(api("/user/repos?per_page=100&sort=pushed"))).map {
        RepoSummary(
            fullName = it.getString("full_name"),
            description = it.optString("description").takeIf { d -> d != "null" }.orEmpty(),
            isPrivate = it.optBoolean("private", false),
            stars = it.optInt("stargazers_count", 0),
            language = it.optString("language").takeIf { l -> l != "null" }.orEmpty(),
        )
    }

    /** Directory listing, or file text. */
    fun browse(repo: String, path: String): Pair<List<Pair<String, Boolean>>?, String?> {
        require(".." !in path.split('/')) { "Invalid path" }
        val encoded = path.split('/').filter { it.isNotEmpty() }.joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val raw = api("${repoPath(repo)}/contents/$encoded")
        if (raw.trimStart().startsWith("[")) {
            return objects(JSONArray(raw))
                .sortedWith(compareByDescending<JSONObject> { it.getString("type") == "dir" }.thenBy { it.getString("path") })
                .map { it.getString("path") to (it.getString("type") == "dir") } to null
        }
        val obj = JSONObject(raw)
        val encoding = obj.optString("encoding")
        val content = obj.optString("content").replace("\n", "")
        if (encoding != "base64" || content.isEmpty()) {
            val size = obj.optLong("size", 0)
            return null to "[File preview unavailable (${size} bytes, encoding=$encoding)]"
        }
        val decoded = runCatching { Base64.getDecoder().decode(content) }.getOrElse { return null to "[Binary or invalid content]" }
        if (decoded.take(512).any { it == 0.toByte() }) return null to "[Binary file (${decoded.size} bytes)]"
        return null to String(decoded, Charsets.UTF_8)
    }

    fun tools(): List<AgentTool> {
        val repo = Param("repo", "owner/name")
        return listOf(
            AgentTool("github_my_repos", "List the user's GitHub repositories.", emptyList<Param>()) { _, _ ->
                repos().joinToString("\n").ifEmpty { "No repositories" }
            },
            AgentTool("github_search_repos", "Search public GitHub repositories.", listOf(Param("query", "search text"))) { a, _ ->
                val r = JSONObject(api("/search/repositories?per_page=8&q=" + URLEncoder.encode(a.getString("query"), "UTF-8")))
                objects(r.getJSONArray("items")).joinToString("\n") {
                    "${it.getString("full_name")} (${it.optInt("stargazers_count")}★): ${it.optString("description")}"
                }
            },
            AgentTool("github_search_code", "Search code across GitHub repositories.", listOf(Param("query", "code search query, optionally with repo:owner/name"))) { a, _ ->
                val r = JSONObject(api("/search/code?per_page=8&q=" + URLEncoder.encode(a.getString("query"), "UTF-8")))
                objects(r.optJSONArray("items") ?: JSONArray()).joinToString("\n") {
                    "${it.getJSONObject("repository").getString("full_name")} • ${it.getString("path")}"
                }.ifEmpty { "No code matches" }
            },
            AgentTool("github_repo", "Details of one repository.", listOf(repo)) { a, _ ->
                val r = JSONObject(api(repoPath(a.getString("repo"))))
                listOf("full_name", "description", "language", "default_branch", "private", "open_issues_count", "stargazers_count", "pushed_at", "html_url")
                    .joinToString("\n") { "$it: ${r.opt(it)}" }
            },
            AgentTool("github_branches", "List branches of a repository.", listOf(repo)) { a, _ ->
                objects(JSONArray(api(repoPath(a.getString("repo")) + "/branches?per_page=30")))
                    .joinToString("\n") { it.getString("name") }.ifEmpty { "No branches" }
            },
            AgentTool("github_read", "List a folder or read a file in a repository.", listOf(repo, Param("path", "file or folder path, empty for root", false))) { a, _ ->
                val (dir, file) = browse(a.getString("repo"), a.optString("path"))
                file ?: dir!!.joinToString("\n") { if (it.second) it.first + "/" else it.first }
            },
            AgentTool("github_issues", "Open issues and pull requests of a repository.", listOf(repo)) { a, _ ->
                objects(JSONArray(api(repoPath(a.getString("repo")) + "/issues?per_page=15"))).joinToString("\n") {
                    "#${it.getInt("number")} ${if (it.has("pull_request")) "[PR]" else "[issue]"} ${it.getString("title")} ${it.getString("html_url")}"
                }.ifEmpty { "No open issues or pull requests" }
            },
            AgentTool("github_issue_comments", "Read comments on an issue or pull request.", listOf(repo, Param("number", "issue or PR number"))) { a, _ ->
                val num = a.getString("number").trim().removePrefix("#").toInt()
                objects(JSONArray(api(repoPath(a.getString("repo")) + "/issues/$num/comments?per_page=20"))).joinToString("\n\n") {
                    "@${it.getJSONObject("user").getString("login")}: ${it.optString("body").take(600)}"
                }.ifEmpty { "No comments" }
            },
            AgentTool("github_commits", "Recent commits of a repository.", listOf(repo)) { a, _ ->
                objects(JSONArray(api(repoPath(a.getString("repo")) + "/commits?per_page=10"))).joinToString("\n") {
                    "${it.getString("sha").take(7)} ${it.getJSONObject("commit").getString("message").lineSequence().first()}"
                }
            },
            AgentTool("github_workflow_runs", "Recent GitHub Actions workflow runs of a repository.", listOf(repo)) { a, _ ->
                workflowRunsSummary(a.getString("repo"))
            },
            AgentTool(
                "github_trigger_workflow",
                "Trigger a GitHub Actions workflow dispatch (e.g. build.yml for remote APK build). Requires user approval.",
                listOf(repo, Param("workflow", "workflow filename like build.yml"), Param("ref", "branch name (default main)", false)),
            ) { a, _ ->
                val r = a.getString("repo")
                val wf = a.getString("workflow").trim()
                val ref = a.optString("ref").ifBlank { "main" }
                val path = repoPath(r)
                check(approve("GitHub Actions chalayein?", "$r\nWorkflow: $wf\nBranch: $ref", "GitHub Actions", r)) { "User ne mana kar diya" }
                api("$path/actions/workflows/${URLEncoder.encode(wf, "UTF-8")}/dispatches", "POST", JSONObject().put("ref", ref))
                "Triggered workflow '$wf' on $r ($ref). Check status with github_workflow_runs."
            },
            AgentTool(
                "github_artifacts",
                "List build artifacts (e.g. APK) and run URLs for a GitHub Actions run or latest runs.",
                listOf(repo, Param("run_id", "optional workflow run id", false)),
            ) { a, run ->
                val r = a.getString("repo")
                val path = repoPath(r)
                val runId = a.optString("run_id").trim().ifBlank {
                    val runs = JSONObject(api("$path/actions/runs?per_page=5")).optJSONArray("workflow_runs") ?: JSONArray()
                    if (runs.length() == 0) return@AgentTool "No workflow runs found for $r"
                    runs.getJSONObject(0).getLong("id").toString()
                }
                val res = JSONObject(api("$path/actions/runs/$runId/artifacts"))
                val arts = objects(res.optJSONArray("artifacts") ?: JSONArray())
                if (arts.isEmpty()) return@AgentTool "No artifacts found for run #$runId (check https://github.com/$r/actions/runs/$runId)"
                arts.forEach { art ->
                    val name = art.optString("name", "artifact")
                    val size = art.optLong("size_in_bytes", 0L)
                    run.addDeliverable("url", name, "https://github.com/$r/actions/runs/$runId", size)
                }
                arts.joinToString("\n") {
                    "${it.getString("name")} (${it.optLong("size_in_bytes") / 1024} KB) • https://github.com/$r/actions/runs/$runId"
                }
            },
            AgentTool(
                "github_upsert_file",
                "Create or update a file in a GitHub repository. Requires user approval.",
                listOf(
                    repo,
                    Param("path", "file path in repo"),
                    Param("content", "full file content"),
                    Param("message", "commit message", false),
                    Param("branch", "branch name (default main)", false),
                ),
            ) { a, _ ->
                val r = a.getString("repo")
                val filePath = a.getString("path").trimStart('/')
                require(".." !in filePath.split('/')) { "Invalid path" }
                val content = a.getString("content")
                val msg = a.optString("message").ifBlank { "Update $filePath via AGENT" }
                val branch = a.optString("branch").ifBlank { "main" }
                check(approve("GitHub file push karein?", "$r ($branch)\n$filePath\n\n$msg", "GitHub Write", r)) { "User ne mana kar diya" }
                val encodedPath = filePath.split('/').filter { it.isNotEmpty() }.joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
                val existingSha = runCatching {
                    JSONObject(api("${repoPath(r)}/contents/$encodedPath?ref=${URLEncoder.encode(branch, "UTF-8")}")).optString("sha").ifBlank { null }
                }.getOrNull()
                val body = JSONObject()
                    .put("message", msg)
                    .put("content", Base64.getEncoder().encodeToString(content.toByteArray(Charsets.UTF_8)))
                    .put("branch", branch)
                    .apply { if (existingSha != null) put("sha", existingSha) }
                val res = JSONObject(api("${repoPath(r)}/contents/$encodedPath", "PUT", body))
                res.optJSONObject("content")?.optString("html_url").orEmpty().ifBlank { "Updated $filePath on $r ($branch)" }
            },
            AgentTool("github_create_issue", "Create an issue. The user must approve it first.", listOf(repo, Param("title", "issue title"), Param("body", "issue text", false))) { a, _ ->
                val path = repoPath(a.getString("repo"))
                check(approve("GitHub issue banayein?", "${a.getString("repo")}\n\n${a.getString("title")}\n${a.optString("body")}", "GitHub Write", a.getString("repo"))) { "User ne mana kar diya" }
                JSONObject(api("$path/issues", "POST", JSONObject().put("title", a.getString("title")).put("body", a.optString("body")))).getString("html_url")
            },
            AgentTool("github_comment_issue", "Post a comment on an issue or PR. The user must approve it first.", listOf(repo, Param("number", "issue/PR number"), Param("body", "comment text"))) { a, _ ->
                val path = repoPath(a.getString("repo"))
                val num = a.getString("number").trim().removePrefix("#").toInt()
                check(approve("GitHub comment post karein?", "${a.getString("repo")} #$num\n\n${a.getString("body")}", "GitHub Write", a.getString("repo"))) { "User ne mana kar diya" }
                JSONObject(api("$path/issues/$num/comments", "POST", JSONObject().put("body", a.getString("body")))).getString("html_url")
            },
        )
    }

    fun workflowRunsSummary(repo: String): String {
        val r = JSONObject(api(repoPath(repo) + "/actions/runs?per_page=8"))
        return objects(r.optJSONArray("workflow_runs") ?: JSONArray()).joinToString("\n") {
            "#${it.optLong("id")} ${it.optString("name")} (${it.optString("head_branch")}) • ${it.optString("status")}/${it.optString("conclusion", "-")} • ${it.optString("html_url")}"
        }.ifEmpty { "No workflow runs" }
    }

    companion object {
        private fun form(url: String, fields: Map<String, String>): JSONObject {
            val body = fields.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
            return JSONObject(Net.request(url, "POST", mapOf("Accept" to "application/json", "Content-Type" to "application/x-www-form-urlencoded"), body).text)
        }

        fun deviceStart(clientId: String, scope: String) = form("https://github.com/login/device/code", mapOf("client_id" to clientId, "scope" to scope))

        fun devicePoll(clientId: String, deviceCode: String) = form(
            "https://github.com/login/oauth/access_token",
            mapOf("client_id" to clientId, "device_code" to deviceCode, "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"),
        )
    }
}
