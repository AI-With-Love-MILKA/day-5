package ru.milka.ai.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.concurrent.thread
import kotlin.math.max

private data class ModelProfile(
    val tier: String,
    val model: String,
    val inputUsdPer1M: Double,
    val outputUsdPer1M: Double,
    val link: String
)

private data class UsageStats(
    val inputTokens: Int,
    val outputTokens: Int,
    val totalTokens: Int
)

private data class ApiResponseData(
    val outputText: String,
    val errorMessage: String?,
    val usage: UsageStats
)

private data class ModelRunResult(
    val profile: ModelProfile,
    val latencyMs: Long,
    val usage: UsageStats,
    val costUsd: Double,
    val answer: String,
    val errorMessage: String?
)

private val json = Json { ignoreUnknownKeys = true }

private val modelProfiles = listOf(
    ModelProfile(
        tier = "weak",
        model = System.getenv("OPENAI_MODEL_WEAK") ?: "gpt-4.1-nano",
        inputUsdPer1M = envDouble("OPENAI_COST_WEAK_INPUT_PER_1M", 0.0),
        outputUsdPer1M = envDouble("OPENAI_COST_WEAK_OUTPUT_PER_1M", 0.0),
        link = "https://platform.openai.com/docs/models/gpt-4.1-nano"
    ),
    ModelProfile(
        tier = "medium",
        model = System.getenv("OPENAI_MODEL_MEDIUM") ?: "gpt-4.1-mini",
        inputUsdPer1M = envDouble("OPENAI_COST_MEDIUM_INPUT_PER_1M", 0.0),
        outputUsdPer1M = envDouble("OPENAI_COST_MEDIUM_OUTPUT_PER_1M", 0.0),
        link = "https://platform.openai.com/docs/models/gpt-4.1-mini"
    ),
    ModelProfile(
        tier = "strong",
        model = System.getenv("OPENAI_MODEL_STRONG") ?: "gpt-4.1",
        inputUsdPer1M = envDouble("OPENAI_COST_STRONG_INPUT_PER_1M", 0.0),
        outputUsdPer1M = envDouble("OPENAI_COST_STRONG_OUTPUT_PER_1M", 0.0),
        link = "https://platform.openai.com/docs/models/gpt-4.1"
    )
)

suspend fun main() {
    val apiKey = System.getenv("OPENAI_API_KEY")
        ?: error("Set OPENAI_API_KEY environment variable")

    val client = HttpClient(CIO)
    try {
        println("День 5: версии моделей")
        println("Один и тот же запрос будет выполнен на weak / medium / strong модели.")
        println("Для выхода введи 'exit'.")
        println()
        printProfiles()

        while (true) {
            print("Запрос > ")
            val userPrompt = readlnOrNull()?.trim().orEmpty()
            if (userPrompt.equals("exit", ignoreCase = true)) break
            if (userPrompt.isBlank()) continue

            println()
            println("=== Исходный запрос ===")
            println(userPrompt)
            println()

            val results = modelProfiles.map { profile ->
                runModel(
                    client = client,
                    apiKey = apiKey,
                    prompt = userPrompt,
                    profile = profile,
                    maxOutputTokens = 600
                )
            }

            printAnswers(results)
            printMetrics(results)

            val summary = buildShortConclusion(results)
            println("=== Короткий вывод ===")
            println(summary)
            println()

            printLinks()
            val reportPath = writeMarkdownReport(userPrompt, results, summary)
            println("Markdown-отчёт: $reportPath")
            println()
        }
    } finally {
        client.close()
    }
}

private suspend fun runModel(
    client: HttpClient,
    apiKey: String,
    prompt: String,
    profile: ModelProfile,
    maxOutputTokens: Int
): ModelRunResult {
    val requestJson = buildJsonObject {
        put("model", profile.model)
        put("input", prompt)
        put("max_output_tokens", maxOutputTokens)
    }

    val spinner = startLoader("Запрос к ${profile.tier} (${profile.model})")
    val startedAtNs = System.nanoTime()
    val responseText = try {
        client.post("https://api.openai.com/v1/responses") {
            header(HttpHeaders.Authorization, "Bearer $apiKey")
            contentType(ContentType.Application.Json)
            setBody(requestJson.toString())
        }.bodyAsText()
    } finally {
        spinner.stop()
    }
    val latencyMs = (System.nanoTime() - startedAtNs) / 1_000_000L

    val parsed = parseApiResponse(responseText)
    val cost = calculateCost(parsed.usage, profile)

    return ModelRunResult(
        profile = profile,
        latencyMs = latencyMs,
        usage = parsed.usage,
        costUsd = cost,
        answer = parsed.outputText,
        errorMessage = parsed.errorMessage
    )
}

private fun parseApiResponse(responseText: String): ApiResponseData {
    val root = runCatching { json.parseToJsonElement(responseText).jsonObject }
        .getOrElse {
            return ApiResponseData(
                outputText = "Ошибка: не удалось распарсить JSON ответа API.",
                errorMessage = it.message,
                usage = UsageStats(0, 0, 0)
            )
        }

    val errorMessage = extractTextValue((root["error"] as? JsonObject)?.get("message"))

    val outputText = parseOutputText(root).ifBlank {
        if (!errorMessage.isNullOrBlank()) {
            "Ошибка API: $errorMessage"
        } else {
            "Ошибка: API не вернул текстовый ответ."
        }
    }

    val usageObj = root["usage"] as? JsonObject
    val inputTokens = numberField(usageObj, "input_tokens") ?: numberField(usageObj, "prompt_tokens") ?: 0
    val outputTokens = numberField(usageObj, "output_tokens") ?: numberField(usageObj, "completion_tokens") ?: 0
    val totalTokens = numberField(usageObj, "total_tokens") ?: (inputTokens + outputTokens)

    return ApiResponseData(
        outputText = outputText,
        errorMessage = errorMessage,
        usage = UsageStats(
            inputTokens = max(inputTokens, 0),
            outputTokens = max(outputTokens, 0),
            totalTokens = max(totalTokens, 0)
        )
    )
}

private fun parseOutputText(root: JsonObject): String {
    val topLevelOutputText = extractTextValue(root["output_text"])
    if (!topLevelOutputText.isNullOrBlank()) return topLevelOutputText

    val answer = buildString {
        val output = root["output"]?.jsonArray ?: return@buildString
        for (item in output) {
            val obj = item as? JsonObject ?: continue
            val itemType = extractTextValue(obj["type"])
            if (itemType == "output_text") {
                append(extractTextValue(obj["text"]).orEmpty())
                continue
            }

            if (itemType != "message") continue
            val contentArr = obj["content"]?.jsonArray ?: continue
            for (contentItem in contentArr) {
                val contentObj = contentItem as? JsonObject ?: continue
                val contentType = extractTextValue(contentObj["type"])
                if (contentType == "output_text" || contentType == "text") {
                    val text = extractTextValue(contentObj["text"])
                        ?: extractTextValue(contentObj["value"])
                    append(text.orEmpty())
                }
            }
        }
    }
    return answer
}

private fun calculateCost(usage: UsageStats, profile: ModelProfile): Double {
    if (profile.inputUsdPer1M <= 0.0 && profile.outputUsdPer1M <= 0.0) return 0.0
    val inputCost = usage.inputTokens / 1_000_000.0 * profile.inputUsdPer1M
    val outputCost = usage.outputTokens / 1_000_000.0 * profile.outputUsdPer1M
    return inputCost + outputCost
}

private fun printProfiles() {
    println("Используемые модели:")
    modelProfiles.forEach { profile ->
        println("- ${profile.tier}: ${profile.model}")
    }
    println()
}

private fun printAnswers(results: List<ModelRunResult>) {
    results.forEach { result ->
        println("=== ${result.profile.tier.uppercase()} | ${result.profile.model} ===")
        if (!result.errorMessage.isNullOrBlank()) {
            println("Ошибка API: ${result.errorMessage}")
        }
        println(result.answer)
        println()
    }
}

private fun printMetrics(results: List<ModelRunResult>) {
    println("=== Метрики ===")
    println("tier | model | latency_ms | input_tokens | output_tokens | total_tokens | cost_usd")
    results.forEach { result ->
        val cost = if (result.costUsd > 0.0) "${"%.6f".format(result.costUsd)}" else "n/a"
        println(
            "${result.profile.tier} | ${result.profile.model} | ${result.latencyMs} | " +
                "${result.usage.inputTokens} | ${result.usage.outputTokens} | ${result.usage.totalTokens} | $cost"
        )
    }
    println()
}

private fun buildShortConclusion(results: List<ModelRunResult>): String {
    if (results.isEmpty()) return "Нет данных для сравнения."

    val fastest = results.minByOrNull { it.latencyMs }
    val cheapest = results
        .filter { it.costUsd > 0.0 }
        .minByOrNull { it.costUsd }

    val complexityHint = results
        .maxByOrNull { it.answer.length }

    return buildString {
        if (fastest != null) {
            appendLine("- Скорость: быстрее всех сработала ${fastest.profile.tier} (${fastest.profile.model}) за ${fastest.latencyMs} мс.")
        }
        if (cheapest != null) {
            appendLine("- Стоимость: дешевле по текущим тарифам вышла ${cheapest.profile.tier} (${"%.6f".format(cheapest.costUsd)} USD за запрос).")
        } else {
            appendLine("- Стоимость: не рассчитана (задай OPENAI_COST_*_PER_1M переменные для всех уровней).")
        }
        if (complexityHint != null) {
            appendLine("- Качество (практический индикатор): самый развёрнутый ответ дала ${complexityHint.profile.tier} (${complexityHint.profile.model}).")
        }
        append("- Общий вывод: слабая модель обычно быстрее/дешевле, сильная чаще даёт более полный ответ, средняя служит компромиссом.")
    }.trim()
}

private fun printLinks() {
    println("=== Ссылки ===")
    modelProfiles.forEach { profile ->
        println("- ${profile.tier}: ${profile.link}")
    }
    println("- Responses API: https://platform.openai.com/docs/api-reference/responses")
    println()
}

private fun writeMarkdownReport(
    prompt: String,
    results: List<ModelRunResult>,
    summary: String
): String {
    val reportsDir = File("reports")
    if (!reportsDir.exists()) reportsDir.mkdirs()

    val fileName = "day5-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.md"
    val reportFile = File(reportsDir, fileName)

    val lines = buildString {
        appendLine("# День 5. Версии моделей")
        appendLine()
        appendLine("## Запрос")
        appendLine()
        appendLine("```")
        appendLine(prompt)
        appendLine("```")
        appendLine()
        appendLine("## Метрики")
        appendLine()
        appendLine("| tier | model | latency_ms | input_tokens | output_tokens | total_tokens | cost_usd |")
        appendLine("| --- | --- | ---: | ---: | ---: | ---: | ---: |")
        results.forEach { result ->
            val cost = if (result.costUsd > 0.0) "${"%.6f".format(result.costUsd)}" else "n/a"
            appendLine(
                "| ${result.profile.tier} | ${result.profile.model} | ${result.latencyMs} | " +
                    "${result.usage.inputTokens} | ${result.usage.outputTokens} | ${result.usage.totalTokens} | $cost |"
            )
        }
        appendLine()
        appendLine("## Ответы")
        appendLine()
        results.forEach { result ->
            appendLine("### ${result.profile.tier} (${result.profile.model})")
            appendLine()
            appendLine("```")
            appendLine(result.answer)
            appendLine("```")
            appendLine()
        }
        appendLine("## Короткий вывод")
        appendLine()
        appendLine(summary)
        appendLine()
        appendLine("## Ссылки")
        appendLine()
        modelProfiles.forEach { profile ->
            appendLine("- ${profile.tier}: ${profile.link}")
        }
        appendLine("- Responses API: https://platform.openai.com/docs/api-reference/responses")
    }

    reportFile.writeText(lines)
    return reportFile.absolutePath
}

private class Loader(private val label: String) {
    @Volatile
    private var active = true

    private val frames = listOf(".", "..", "...")
    private val thread = thread(start = true, isDaemon = true, name = "console-loader") {
        var i = 0
        while (active) {
            val frame = frames[i % frames.size]
            print("\r$label$frame")
            Thread.sleep(120)
            i++
        }
    }

    fun stop() {
        active = false
        thread.join()
        print("\r$label [ok]\n")
    }
}

private fun startLoader(label: String): Loader = Loader(label)

private fun numberField(obj: JsonObject?, key: String): Int? {
    return obj?.get(key)?.jsonPrimitive?.intOrNull
}

private fun extractTextValue(element: JsonElement?): String? {
    if (element == null) return null
    return when (element) {
        is JsonObject -> extractTextValue(element["value"])
        else -> runCatching { element.jsonPrimitive.contentOrNull }.getOrNull()
    }
}

private fun envDouble(name: String, fallback: Double): Double {
    return System.getenv(name)?.toDoubleOrNull() ?: fallback
}
