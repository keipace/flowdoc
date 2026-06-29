package flowdoc.llm.openai

import flowdoc.core.log.FlowDocLog
import flowdoc.core.model.CodeUnit
import flowdoc.core.model.FlowAnnotation
import flowdoc.core.model.FlowStep
import flowdoc.core.model.LlmDriftAssessment
import flowdoc.llm.LlmConfig
import flowdoc.llm.LlmProvider
import flowdoc.llm.PromptBuilder
import flowdoc.llm.ResponseParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * OpenAI LLM 提供者：通过 OpenAI Chat Completions API 实现 [LlmProvider] SPI。
 *
 * Prompt 构建和响应解析委托给 [PromptBuilder] / [ResponseParser]（均在 llm/api 层，与 Claude 共用）。
 * 本类只负责 OpenAI 特定的 HTTP 调用格式（Bearer 认证、/v1/chat/completions 端点）。
 *
 * @param config LLM 服务配置（apiKey、modelId、baseUrl 等）
 */
class OpenAiLlmProvider(private val config: LlmConfig) : LlmProvider {

    companion object {
        private val BASE_CLIENT = OkHttpClient.Builder().build()
        private const val HEALTH_CHECK_TIMEOUT_SEC = 10L

        fun networkErrorException(e: Exception): Exception = when {
            e.message?.contains("timeout", ignoreCase = true) == true ->
                Exception("连接超时（${HEALTH_CHECK_TIMEOUT_SEC}s），请检查网络或 Base URL")
            e.message?.contains("Unable to resolve host", ignoreCase = true) == true ->
                Exception("域名解析失败，请检查 Base URL 是否正确")
            e.message?.contains("Connection refused", ignoreCase = true) == true ->
                Exception("连接被拒绝，请确认服务地址和端口")
            else -> Exception(e.message ?: e.javaClass.simpleName)
        }
    }

    init {
        val isLocal = config.baseUrl?.let { it.contains("localhost") || it.contains("127.0.0.1") } ?: false
        require(isLocal || !config.apiKey.isNullOrBlank()) {
            "缺少 API Key，非本地 OpenAI provider 必须提供有效 apiKey"
        }
    }

    override val providerId: String = "openai"

    private val log = FlowDocLog.getLogger("llm-openai/OpenAiLlmProvider")

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val client: OkHttpClient = BASE_CLIENT.newBuilder()
        .connectTimeout(config.timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(config.timeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(config.timeoutMs * 2, TimeUnit.MILLISECONDS)
        .build()

    // 健康检查用短超时：callTimeout 覆盖 DNS + 连接 + 读写全阶段，防止网络不可达时永久挂起
    private val healthCheckClient: OkHttpClient = BASE_CLIENT.newBuilder()
        .callTimeout(HEALTH_CHECK_TIMEOUT_SEC, TimeUnit.SECONDS)
        .build()

    // 统一去掉尾部 "/v1"：DashScope 等提供者的 Base URL 已含 /v1，
    // 避免与后续拼接的 /v1/models 或 /v1/chat/completions 形成双重 /v1/v1/... 路径
    private val baseUrl = run {
        val url = (config.baseUrl ?: "https://api.openai.com").trimEnd('/')
        if (url.endsWith("/v1")) url.dropLast(3) else url
    }
    private val mediaType = "application/json; charset=utf-8".toMediaType()

    override suspend fun draftAnnotation(
        unit: CodeUnit, source: String, context: List<String>
    ): Result<FlowAnnotation> = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        log.info("draftAnnotation: unit=${unit.id}, source=${source.length} chars, model=${config.modelId}")
        val prompt = PromptBuilder.buildDraftPrompt(unit, source, context)
        val response = runCatching { callChatApi(prompt) }.getOrElse { e ->
            log.warn("draftAnnotation: LLM call failed for unit=${unit.id}: ${e.message}")
            return@withContext Result.failure(IllegalStateException(e.message ?: "LLM 调用失败", e))
        }
        val annotation = ResponseParser.parseAnnotation(response)
            ?: return@withContext Result.failure(IllegalStateException("LLM 响应无法解析为 FlowAnnotation"))
        log.info("draftAnnotation: success unit=${unit.id} → flowId=${annotation.flowId}, ${System.currentTimeMillis() - start}ms")
        Result.success(annotation)
    }

    override suspend fun assessDrift(
        unit: CodeUnit, source: String, existing: FlowAnnotation
    ): Result<LlmDriftAssessment> = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        log.info("assessDrift: unit=${unit.id}, flowId=${existing.flowId}, model=${config.modelId}")
        val prompt = PromptBuilder.buildDriftPrompt(unit, source, existing)
        val response = runCatching { callChatApi(prompt) }.getOrElse { e ->
            log.warn("assessDrift: LLM call failed for unit=${unit.id}: ${e.message}")
            return@withContext Result.failure(IllegalStateException(e.message ?: "LLM 调用失败", e))
        }
        val assessment = ResponseParser.parseDriftAssessment(response)
            ?: return@withContext Result.failure(IllegalStateException("LLM 响应无法解析为 LlmDriftAssessment"))
        log.info("assessDrift: success unit=${unit.id}, ${System.currentTimeMillis() - start}ms")
        Result.success(assessment)
    }

    override fun healthCheck(): Result<Boolean> {
        log.info("healthCheck: url=$baseUrl/v1/models (timeout=${HEALTH_CHECK_TIMEOUT_SEC}s)")
        return try {
            val request = Request.Builder()
                .url("$baseUrl/v1/models")
                .header("Authorization", "Bearer ${config.apiKey ?: ""}")
                .get()
                .build()
            healthCheckClient.newCall(request).execute().use { response ->
                log.info("healthCheck: code=${response.code}")
                if (response.isSuccessful) {
                    Result.success(true)
                } else {
                    val body = response.body?.string()?.take(300)?.trim() ?: ""
                    val hint = httpErrorHint(response.code, body)
                    Result.failure(Exception("HTTP ${response.code} — $hint"))
                }
            }
        } catch (e: Exception) {
            log.warn("healthCheck: failed — ${e.javaClass.simpleName}: ${e.message}")
            Result.failure(networkErrorException(e))
        }
    }

    private fun httpErrorHint(code: Int, body: String): String = when (code) {
        401  -> "API Key 无效或已过期，请检查 Key 是否正确"
        403  -> "API Key 权限不足（Forbidden）"
        404  -> "接口路径不存在，请检查 Base URL 配置"
        429  -> "请求频率超限（Rate Limit），请稍后再试"
        else -> body.ifBlank { "服务器返回错误 $code" }
    }

    /**
     * 将 [LlmPrompt] 转换为 OpenAI Chat Completions 请求格式并调用 API。
     * 遇到错误时抛出携带具体原因的 [IllegalStateException]，由调用方通过 runCatching 处理。
     */
    private fun callChatApi(prompt: flowdoc.llm.LlmPrompt): String {
        val messages = listOf(
            ChatMessage(role = "system", content = prompt.systemPrompt),
            ChatMessage(role = "user",   content = prompt.userMessage)
        )
        val start = System.currentTimeMillis()
        val body = json.encodeToString(ChatRequest(
            model       = config.modelId,
            messages    = messages,
            maxTokens   = config.maxTokens,
            temperature = config.temperature
        ))
        val request = Request.Builder()
            .url("$baseUrl/v1/chat/completions")
            .header("Authorization", "Bearer ${config.apiKey ?: ""}")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(mediaType))
            .build()

        try {
            return client.newCall(request).execute().use { response ->
                val elapsed = System.currentTimeMillis() - start
                if (!response.isSuccessful) {
                    val errBody = response.body?.string()?.take(300)?.trim() ?: ""
                    val hint = httpErrorHint(response.code, errBody)
                    log.warn("callChatApi: HTTP ${response.code} in ${elapsed}ms: $errBody")
                    throw IllegalStateException("HTTP ${response.code} — $hint")
                }
                val bodyStr = response.body?.string()
                    ?: throw IllegalStateException("响应体为空")
                val chat   = json.decodeFromString<ChatResponse>(bodyStr)
                val choice = chat.choices.firstOrNull()
                    ?: throw IllegalStateException("响应中无有效选项（choices 为空）")
                if (choice.finishReason == "length") {
                    log.warn("callChatApi: response truncated (length) after ${elapsed}ms")
                    throw IllegalStateException("LLM 响应被截断（已达 token 上限），请缩短代码或调大 maxTokens")
                }
                log.info("callChatApi: ${elapsed}ms, ${choice.message.content.length} chars")
                choice.message.content
            }
        } catch (e: java.net.SocketTimeoutException) {
            val elapsed = System.currentTimeMillis() - start
            val timeoutSec = config.timeoutMs / 1000
            log.warn("callChatApi: timeout after ${elapsed}ms (limit=${timeoutSec}s)")
            throw IllegalStateException("LLM 响应超时（已等待 ${elapsed / 1000}s，上限 ${timeoutSec}s），请稍后重试或检查网络", e)
        } catch (e: java.io.IOException) {
            val elapsed = System.currentTimeMillis() - start
            log.warn("callChatApi: IO error after ${elapsed}ms: ${e.message}")
            throw IllegalStateException(networkErrorException(e).message ?: "网络错误", e)
        }
    }

    @Suppress("unused")
    private fun fallbackAnnotation(unit: CodeUnit): FlowAnnotation = FlowAnnotation(
        flowId = UUID.randomUUID().toString(),
        summary = "自动生成（LLM 不可用）: ${unit.name}",
        actors = emptyList(),
        steps = listOf(FlowStep(1, "执行 ${unit.name}")),
        calls = emptyList(), inputs = emptyList(), outputs = emptyList(),
        errors = emptyList(), notes = listOf("此注解由 fallback 生成，请人工核对")
    )
}
