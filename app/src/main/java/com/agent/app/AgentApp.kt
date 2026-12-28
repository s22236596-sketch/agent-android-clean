package com.agent.app

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import kotlinx.coroutines.flow.MutableStateFlow

enum class NoticeKind { INFO, SUCCESS, WARNING, ERROR }
data class AppNotice(val id: Long, val text: String, val kind: NoticeKind = NoticeKind.INFO)

class AgentApp : Application() {
    lateinit var db: Db
    lateinit var llm: Llm
    lateinit var cloud: CloudAi
    lateinit var models: Models
    lateinit var secrets: Secrets
    lateinit var approvals: Approvals
    lateinit var mcp: McpManager
    lateinit var generator: Generator

    /** Unsent composer text and files per chat ("" is the new chat). */
    val drafts = mutableStateMapOf<String, String>()
    private val files = HashMap<String, SnapshotStateList<Att>>()
    fun attachments(chatId: String) = files.getOrPut(chatId) { mutableStateListOf() }

    /** Reactive app-wide preferences so Chat, Settings, and Plugins never show stale values. */
    var webEnabled by mutableStateOf(false)
    var thinkingEnabled by mutableStateOf(false)
    var effortLevel by mutableStateOf(Effort.MEDIUM)
    var contextTokens by mutableIntStateOf(4096)
    var animationsEnabled by mutableStateOf(true)
    var showTokens by mutableStateOf(true)
    var gpuEnabled by mutableStateOf(true)
    var bgNotifications by mutableStateOf(true)
    var githubToolsEnabled by mutableStateOf(true)
    var selectedModel by mutableStateOf<String?>(null)
    var provider by mutableStateOf(PROVIDER_LOCAL)
    /** True when an account id and token are both saved for Free AI. */
    var freeReady by mutableStateOf(false)
    var freeModelId by mutableStateOf(FREE_MODEL)
    /** Commands run without asking (destructive ones still ask). */
    var allowCommands by mutableStateOf(false)
    /** Estimated Cloudflare neurons this app used today. */
    var neuronsUsed by mutableIntStateOf(0)
    var fontScale by mutableFloatStateOf(1f)
    var lineSpacing by mutableFloatStateOf(1.35f)

    /** Global animated toast/banner notices. */
    val notice = MutableStateFlow<AppNotice?>(null)
    /** Deep link URI from browser OAuth callback (agent://oauth/callback). */
    val oauthCallback = MutableStateFlow<Uri?>(null)
    /** Chat ID requested by tapping a background notification. */
    val pendingOpenChat = MutableStateFlow<String?>(null)

    @Volatile private var startedActivities = 0
    val isForeground get() = startedActivities > 0

    fun postNotice(text: String, kind: NoticeKind = NoticeKind.INFO) {
        notice.value = AppNotice(System.nanoTime(), text, kind)
    }

    fun clearNotice() {
        notice.value = null
    }

    fun syncPrefs() {
        val prefs = generator.prefs
        webEnabled = prefs.getBoolean("web", false)
        thinkingEnabled = prefs.getBoolean("thinking", false)
        effortLevel = Effort.entries.firstOrNull { it.name == prefs.getString("effort", null) } ?: Effort.MEDIUM
        contextTokens = prefs.getInt("contextTokens", 4096).coerceIn(4096, 32768)
        animationsEnabled = prefs.getBoolean("animations", true)
        showTokens = prefs.getBoolean("showTokens", true)
        gpuEnabled = prefs.getBoolean("gpu", true)
        bgNotifications = prefs.getBoolean("bgNotifications", true)
        githubToolsEnabled = prefs.getBoolean("githubTools", true)
        selectedModel = prefs.getString("model", null)
        provider = prefs.getString("provider", null) ?: PROVIDER_LOCAL
        freeReady = cloud.configured()
        freeModelId = freeModel(prefs.getString("freeModel", null)).id
        allowCommands = prefs.getBoolean("allowCommands", false)
        neuronsUsed = if (prefs.getLong("neuronDay", 0L) == quotaDay()) prefs.getInt("neurons", 0) else 0
        fontScale = prefs.getFloat("fontScale", 1f)
        lineSpacing = prefs.getFloat("lineSpacing", 1.35f)
        Appearance.scale = fontScale
        Appearance.spacing = lineSpacing
    }

    fun setBoolPref(key: String, value: Boolean) {
        generator.prefs.edit().putBoolean(key, value).apply()
        syncPrefs()
    }

    fun setIntPref(key: String, value: Int) {
        generator.prefs.edit().putInt(key, value).apply()
        syncPrefs()
    }

    fun setEffortPref(effort: Effort) {
        generator.prefs.edit().putString("effort", effort.name).apply()
        syncPrefs()
    }

    fun setModelPref(name: String?) {
        generator.prefs.edit().apply {
            if (name == null) remove("model") else putString("model", name)
        }.apply()
        syncPrefs()
    }

    fun setFreeModel(id: String) {
        generator.prefs.edit().putString("freeModel", id).apply()
        syncPrefs()
    }

    @Synchronized
    fun addNeurons(count: Int) {
        val prefs = generator.prefs
        val before = if (prefs.getLong("neuronDay", 0L) == quotaDay()) prefs.getInt("neurons", 0) else 0
        prefs.edit().putLong("neuronDay", quotaDay()).putInt("neurons", before + count).apply()
        neuronsUsed = before + count
    }

    val useFree get() = provider == PROVIDER_FREE
    val cloudAccountId get() = generator.prefs.getString("cfAccount", "").orEmpty()

    /** Switching to Free AI also frees the RAM held by the local model. */
    fun setProviderPref(value: String) {
        generator.prefs.edit().putString("provider", value).apply()
        syncPrefs()
        if (value == PROVIDER_FREE && !generator.busy) llm.unloadAsync()
    }

    /** A blank token keeps the one already saved. The token is stored encrypted, never in the code. */
    fun saveCloudKey(accountId: String, token: String) {
        generator.prefs.edit().putString("cfAccount", accountId.trim()).apply()
        if (token.isNotBlank()) secrets.put("cloudflare", token.trim())
        syncPrefs()
    }

    fun clearCloudKey() {
        generator.prefs.edit().remove("cfAccount").apply()
        secrets.put("cloudflare", null)
        syncPrefs()
    }

    override fun onCreate() {
        super.onCreate()
        Diag.init(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            Diag.log("crash", error)
            previous?.uncaughtException(thread, error)
        }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { startedActivities++ }
            override fun onActivityStopped(activity: Activity) { startedActivities = (startedActivities - 1).coerceAtLeast(0) }
            override fun onActivityCreated(a: Activity, s: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        db = Db(this).also { it.recover() }
        llm = Llm(this)
        models = Models(this)
        secrets = Secrets(this)
        val allowedStore = getSharedPreferences("approvals", MODE_PRIVATE)
        approvals = Approvals(
            remembered = { allowedStore.getStringSet("ok", null).orEmpty() },
            remember = { allowedStore.edit().putStringSet("ok", allowedStore.getStringSet("ok", null).orEmpty() + it).apply() },
            forget = { allowedStore.edit().clear().apply() },
        )
        cloud = CloudAi(
            accountId = { getSharedPreferences("settings", MODE_PRIVATE).getString("cfAccount", null) },
            token = { secrets.get("cloudflare") },
            model = { freeModel(getSharedPreferences("settings", MODE_PRIVATE).getString("freeModel", null)) },
            onUsage = { model, input, output -> addNeurons(neurons(model, input, output)) },
        )
        mcp = McpManager(this, secrets, approvals)
        generator = Generator(this)
        approvals.onRequest = { req ->
            if (!isForeground && bgNotifications) generator.notifyApproval(req)
        }
        approvals.onCleared = { generator.clearApprovalNotification() }
        syncPrefs()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Free the model only when the app is far in the background; active generation holds a foreground service.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND && !generator.busy) llm.unloadAsync()
    }
}
