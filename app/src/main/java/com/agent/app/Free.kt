package com.agent.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Effort(val label: String, val thinkingBudget: Int, val maxOutput: Int, val results: Int, val history: Int) {
    LOW("Low", 256, 768, 3, 4000),
    MEDIUM("Medium", 1024, 1536, 5, 6000),
    MAX("Max", 2048, 3072, 8, 8000),
}

/** Workers AI models with tool calling that the free plan can use (checked Dec 2026). */
class FreeModel(
    val id: String,
    val label: String,
    val note: String,
    val vision: Boolean,
    /** Neurons per million tokens. */
    val inputNeurons: Int,
    val outputNeurons: Int,
    /** gpt-oss takes reasoning_effort; the others take enable_thinking. */
    val effortStyle: Boolean = false,
)

val FREE_MODELS = listOf(
    FreeModel(FREE_MODEL, "Gemma 4 26B", "Default • photo samajhta hai • quota kam lagta hai", true, 9_091, 27_273),
    FreeModel("@cf/openai/gpt-oss-120b", "GPT-OSS 120B", "Bada model • photo nahi • quota lagbhag 3x", false, 31_818, 68_182, effortStyle = true),
    FreeModel("@cf/nvidia/nemotron-3-120b-a12b", "Nemotron 3 120B", "Bada agent model • photo nahi • quota lagbhag 5x", false, 45_455, 136_364),
    FreeModel("@cf/zai-org/glm-4.7-flash", "GLM 4.7 Flash", "Halka aur tez • photo nahi", false, 5_500, 36_364),
)

fun freeModel(id: String?): FreeModel = FREE_MODELS.firstOrNull { it.id == id } ?: FREE_MODELS.first()

/** When the chosen model has no capacity: cheap ones first, never one that cannot see attached photos. */
fun fallbackModel(tried: Set<String>, needsVision: Boolean): FreeModel? =
    listOf(FREE_MODELS[0], FREE_MODELS[3], FREE_MODELS[1]).firstOrNull { it.id !in tried && (!needsVision || it.vision) }

fun neurons(model: FreeModel, input: Int, output: Int): Int =
    ((input.toLong() * model.inputNeurons + output.toLong() * model.outputNeurons) / 1_000_000L).toInt()

private const val DAY = 86_400_000L

/** The free allocation is counted per UTC day. */
fun quotaDay(now: Long = System.currentTimeMillis()): Long = now / DAY

fun resetTimeText(now: Long = System.currentTimeMillis()): String =
    SimpleDateFormat("d MMM, h:mm a", Locale.US).format(Date((quotaDay(now) + 1) * DAY))
