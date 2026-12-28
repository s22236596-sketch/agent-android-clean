@file:OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)

package com.agent.app

import android.app.ActivityManager
import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.ThinkingConfig
import com.google.ai.edge.litertlm.tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

data class LlmState(
    val loading: Boolean = false,
    val phase: String? = null,
    val model: String? = null,
    val backend: String? = null,
    val vision: Boolean = false,
    val audio: Boolean = false,
    val maxTokens: Int = 4096,
    val note: String? = null,
    val usedMb: Long = 0,
)

enum class Effort(val label: String, val thinkingBudget: Int, val maxOutput: Int, val results: Int, val history: Int) {
    LOW("Low", 256, 768, 3, 4000),
    MEDIUM("Medium", 1024, 1536, 5, 6000),
    MAX("Max", 2048, 3072, 8, 8000),
}

val CONTEXT_OPTIONS = listOf(4096, 8192, 16384, 32768)

/**
 * Owns the single LiteRT-LM engine.
 * All native engine operations (load, unload, generate) run strictly serialized on a dedicated
 * background thread with slightly reduced priority so the Android UI never freezes or ANRs.
 */
class Llm(private val context: Context) {
    private val engineDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "agent-llm").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }.asCoroutineDispatcher()
    private val engineScope = CoroutineScope(SupervisorJob() + engineDispatcher)
    private val engineLock = Mutex()

    val state = MutableStateFlow(LlmState())
    private var engine: Engine? = null
    private val gguf by lazy { Gguf(context.applicationInfo.nativeLibraryDir, File(context.cacheDir, "llama.log")) }
    @Volatile private var active: Conversation? = null
    @Volatile private var loadJob: Job? = null
    @Volatile private var unloading = false

    fun availableMb(): Long {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        return info.availMem / 1_000_000
    }

    fun totalMb(): Long {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        return info.totalMem / 1_000_000
    }

    private class Plan(val gpu: Boolean, val vision: Boolean, val audio: Boolean, val maxTokens: Int) {
        fun label(): String = buildString {
            append(if (gpu) "GPU" else "CPU")
            append(" ")
            append(maxTokens / 1024)
            append("K")
            if (vision || audio) append(" (Multimodal)")
        }
    }

    private fun validateModelFile(model: File) {
        check(model.exists() && model.isFile && model.canRead()) {
            "Model file nahi mili ya padhi nahi ja rahi: ${model.name}"
        }
        check(model.length() > 1024L) {
            "Model file adhoori ya khaali lag rahi hai (${model.length()} bytes). Dobara import karo."
        }
        val header = ByteArray(8)
        val read = model.inputStream().use { input ->
            var offset = 0
            while (offset < header.size) {
                val n = input.read(header, offset, header.size - offset)
                if (n <= 0) break
                offset += n
            }
            offset
        }
        check(read == header.size && String(header, Charsets.US_ASCII) == "LITERTLM") {
            "Valid .litertlm model file nahi hai (corrupt ya galat format). Dobara import karo."
        }
    }

    private fun cacheDirForModel(): File = File(context.cacheDir, "litertlm").apply { mkdirs() }

    private fun buildPlans(
        modelName: String,
        modelMb: Long,
        freeMb: Long,
        preferGpu: Boolean,
        targetTokens: Int,
    ): Pair<List<Plan>, String?> {
        val multimodal = modelName.startsWith("gemma-4", ignoreCase = true) ||
            modelName.startsWith("gemma-3n", ignoreCase = true)
        val ramAllowsGpu = preferGpu && freeMb >= maxOf(1400L, modelMb + 500L)
        val ramAllowsLargeCtx = targetTokens > 4096 && freeMb >= maxOf(1800L, modelMb + 800L)
        val cautionNote = when {
            preferGpu && !ramAllowsGpu -> "Low RAM ($freeMb MB free) — GPU skip karke safe CPU mode try kar raha hai"
            targetTokens > 4096 && !ramAllowsLargeCtx -> "Low RAM ($freeMb MB free) — ${targetTokens / 1024}K ki jagah safe 4K try kar raha hai"
            else -> null
        }

        val plans = buildList {
            if (ramAllowsLargeCtx) {
                if (ramAllowsGpu) {
                    if (multimodal) add(Plan(gpu = true, vision = true, audio = true, maxTokens = targetTokens))
                    else add(Plan(gpu = true, vision = false, audio = false, maxTokens = targetTokens))
                }
                add(Plan(gpu = false, vision = false, audio = false, maxTokens = targetTokens))
            }
            if (ramAllowsGpu) {
                if (multimodal && !ramAllowsLargeCtx) {
                    add(Plan(gpu = true, vision = true, audio = true, maxTokens = 4096))
                }
                add(Plan(gpu = true, vision = false, audio = false, maxTokens = 4096))
            }
            if (multimodal && freeMb >= maxOf(1200L, modelMb + 350L)) {
                add(Plan(gpu = false, vision = true, audio = true, maxTokens = 4096))
            }
            // Final guaranteed safe fallback: CPU text-only at 4K context.
            add(Plan(gpu = false, vision = false, audio = false, maxTokens = 4096))
        }.distinctBy { "${it.gpu}-${it.vision}-${it.audio}-${it.maxTokens}" }.take(4)

        return plans to cautionNote
    }

    /**
     * Starts model loading in the app-scoped background thread so leaving Settings never cancels
     * or leaks a native engine initialization.
     */
    fun loadInBackground(
        model: File,
        preferGpu: Boolean,
        requestedTokens: Int = 4096,
        onComplete: (Result<LlmState>) -> Unit = {},
    ) {
        if (loadJob?.isActive == true) {
            onComplete(Result.failure(IllegalStateException("Ek model pehle se load ho raha hai, wait karo ya cancel karo.")))
            return
        }
        val targetTokens = requestedTokens.coerceIn(4096, 32768)
        // Publish loading state immediately on caller thread so UI disables duplicate clicks.
        state.value = LlmState(loading = true, phase = "Background queue mein…", model = model.name, maxTokens = targetTokens)
        loadJob = engineScope.launch {
            val result = try {
                loadInternal(model, preferGpu, targetTokens)
                Result.success(state.value)
            } catch (_: CancellationException) {
                Result.failure(IllegalStateException("Model load cancel ho gaya"))
            } catch (t: Throwable) {
                Result.failure(t)
            }
            onComplete(result)
        }
    }

    /** Cancels any in-flight model load safely without blocking the UI thread. */
    fun cancelLoad() {
        loadJob?.cancel()
        runCatching { active?.cancelProcess() }
        if (state.value.loading) {
            state.value = state.value.copy(phase = "Cancelling…")
        }
    }

    /** Non-blocking unload for UI controls and lifecycle callbacks. */
    fun unloadAsync(onDone: (() -> Unit)? = null) {
        if (unloading) return
        unloading = true
        loadJob?.cancel()
        runCatching { active?.cancelProcess() }
        val prev = state.value
        if (prev.model != null || prev.loading) {
            state.value = prev.copy(loading = true, phase = "Unloading…")
        }
        engineScope.launch {
            try {
                engineLock.withLock {
                    unloadLocked()
                }
            } finally {
                unloading = false
                onDone?.invoke()
            }
        }
    }

    private fun unloadLocked() {
        runCatching { active?.cancelProcess() }
        active = null
        runCatching { engine?.close() }
        engine = null
        gguf.stop()
        state.value = LlmState()
    }

    /** Suspending load for Generator (always runs on dedicated background thread under lock). */
    suspend fun load(model: File, preferGpu: Boolean, requestedTokens: Int = 4096) {
        // Wait for any manual background load to finish or fail cleanly before proceeding.
        loadJob?.takeIf { it.isActive }?.join()
        withContext(engineDispatcher) {
            loadInternal(model, preferGpu, requestedTokens)
        }
    }

    private suspend fun loadInternal(model: File, preferGpu: Boolean, requestedTokens: Int) = engineLock.withLock {
        val targetTokens = requestedTokens.coerceIn(4096, 32768)
        if ((engine != null || gguf.alive) && state.value.model == model.name && state.value.maxTokens == targetTokens) {
            return@withLock
        }
        val coroutineContext = currentCoroutineContext()
        try {
            unloadLocked()
            state.value = LlmState(loading = true, phase = "Model file check kar raha hai…", model = model.name, maxTokens = targetTokens)
            if (model.name.endsWith(".gguf", true)) {
                state.value = state.value.copy(phase = "GGUF load ho raha hai…")
                val backend = gguf.start(model, preferGpu, maxOf(targetTokens, 8192)) { coroutineContext.ensureActive() }
                state.value = LlmState(model = model.name, backend = backend, maxTokens = targetTokens)
                return@withLock
            }
            validateModelFile(model)
            coroutineContext.ensureActive()

            val free = availableMb()
            val total = totalMb()
            val modelMb = (model.length() / 1_000_000L).coerceAtLeast(1L)
            state.value = state.value.copy(phase = "RAM check ($free MB free)…")

            check(free > 700L) {
                "RAM bahut kam hai ($free MB free). Dusre apps band karo aur retry karo."
            }
            check(modelMb < total) {
                "Ye model ($modelMb MB) is phone ki total RAM ($total MB) se bada hai."
            }

            val (plans, cautionNote) = buildPlans(model.name, modelMb, free, preferGpu, targetTokens)
            val cacheDir = cacheDirForModel()
            val failures = mutableListOf<String>()

            for ((index, plan) in plans.withIndex()) {
                coroutineContext.ensureActive()
                val attemptLabel = if (plans.size > 1) "${index + 1}/${plans.size} • ${plan.label()}" else plan.label()
                state.value = LlmState(
                    loading = true,
                    phase = "Load ho raha hai ($attemptLabel)…",
                    model = model.name,
                    maxTokens = plan.maxTokens,
                    note = cautionNote,
                )
                var e: Engine? = null
                try {
                    e = Engine(
                        EngineConfig(
                            modelPath = model.absolutePath,
                            backend = if (plan.gpu) Backend.GPU() else Backend.CPU(),
                            visionBackend = if (plan.vision) (if (plan.gpu) Backend.GPU() else Backend.CPU()) else null,
                            audioBackend = if (plan.audio) Backend.CPU() else null,
                            maxNumTokens = plan.maxTokens,
                            cacheDir = cacheDir.absolutePath,
                        )
                    )
                    e.initialize()
                    coroutineContext.ensureActive()
                    engine = e
                    e = null
                    val fallbackNotes = buildList {
                        cautionNote?.let { add(it) }
                        if (failures.isNotEmpty()) add("Fallback hua: ${failures.last()}")
                        if (plan.maxTokens < targetTokens) add("Context ${targetTokens / 1024}K ki jagah ${plan.maxTokens / 1024}K pe load hua")
                    }
                    state.value = LlmState(
                        loading = false,
                        phase = null,
                        model = model.name,
                        backend = if (plan.gpu) "GPU" else "CPU",
                        vision = plan.vision,
                        audio = plan.audio,
                        maxTokens = plan.maxTokens,
                        note = fallbackNotes.joinToString(" • ").ifEmpty { null },
                        usedMb = maxOf(0L, free - availableMb()),
                    )
                    return@withLock
                } catch (t: Throwable) {
                    runCatching { e?.close() }
                    if (t is CancellationException) {
                        state.value = LlmState(note = "Model load cancel ho gaya")
                        throw t
                    }
                    Diag.log("load ${plan.label()}", t)
                    if (plan.gpu) {
                        // Stale GPU cache can cause subsequent loads to fail/hang; clear isolated model cache.
                        runCatching { cacheDir.listFiles()?.forEach { it.deleteRecursively() } }
                    }
                    failures += "${plan.label()}: ${t.message?.take(140) ?: t.javaClass.simpleName}"
                }
            }
            val reason = failures.lastOrNull() ?: "Unknown error"
            state.value = LlmState(note = "Load failed: $reason")
            error("Model load nahi hua. $reason")
        } catch (e: CancellationException) {
            state.value = LlmState(note = "Model load cancel ho gaya")
            throw e
        } catch (t: Throwable) {
            if (state.value.loading) {
                state.value = LlmState(note = "Load failed: ${t.message?.take(160)}")
            }
            throw t
        }
    }

    class Request(
        val history: List<Msg>, val text: String, val images: List<String>, val audio: List<String>,
        val system: String, val tools: List<AgentTool>, val thinking: Boolean, val effort: Effort,
    )

    /** History is rebuilt from the database each turn, so chats can never leak into each other. */
    suspend fun generate(request: Request, run: ToolRun, onThought: (String) -> Unit, onText: (String) -> Unit) =
        withContext(engineDispatcher) {
            engineLock.withLock {
                if (gguf.alive) { gguf.generate(request, run, onThought, onText); return@withLock }
                val e = checkNotNull(engine) { "Model loaded nahi hai" }
                val providers = request.tools.map { t ->
                    tool(object : OpenApiTool {
                        override fun getToolDescriptionJsonString() = t.description()
                        override fun execute(paramsJsonString: String) = t.execute(paramsJsonString, run)
                    })
                }
                ExperimentalFlags.enableBenchmark = true
                val conversation = e.createConversation(
                    ConversationConfig(
                        systemInstruction = Contents.of(request.system),
                        initialMessages = request.history.map { if (it.role == "user") Message.user(it.text) else Message.model(it.text) },
                        tools = providers,
                        automaticToolCalling = true,
                        thinkingConfig = ThinkingConfig(request.thinking, request.effort.thinkingBudget),
                        maxOutputToken = request.effort.maxOutput,
                    )
                )
                active = conversation
                try {
                    val parts = buildList<Content> {
                        if (state.value.vision) request.images.forEach { add(Content.ImageFile(it)) }
                        if (state.value.audio) request.audio.forEach { add(Content.AudioFile(it)) }
                        add(Content.Text(request.text))
                    }
                    val extra: Map<String, Any> = mapOf("enable_thinking" to request.thinking)
                    conversation.sendMessageAsync(Contents.of(*parts.toTypedArray()), extraContext = extra).collect { chunk ->
                        if (chunk.channels.isNotEmpty()) onThought(chunk.channels.values.joinToString(""))
                        onText(chunk.toString())
                    }
                    runCatching {
                        val info = conversation.getBenchmarkInfo()
                        run.tokens = org.json.JSONObject()
                            .put("input", info.lastPrefillTokenCount)
                            .put("output", info.lastDecodeTokenCount)
                            .put("tps", info.lastDecodeTokensPerSecond)
                    }
                } finally {
                    active = null
                    runCatching { conversation.close() }
                }
            }
        }

    fun cancel() {
        gguf.cancel()
        loadJob?.cancel()
        runCatching { active?.cancelProcess() }
    }
}
