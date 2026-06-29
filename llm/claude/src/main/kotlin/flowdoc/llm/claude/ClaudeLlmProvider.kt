package flowdoc.llm.claude

import flowdoc.core.log.FlowDocLog
import flowdoc.core.model.CodeUnit
import flowdoc.core.model.FlowAnnotation
import flowdoc.core.model.LlmDriftAssessment
import flowdoc.llm.LlmConfig
import flowdoc.llm.LlmPrompt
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
import java.util.concurrent.TimeUnit

/**
 * Anthropic Claude LLM 提供者：通过 Anthropic Messages API 实现 [LlmProvider] SPI。
 *
 * Prompt 构建和响应解析委托给共享的 [PromptBuilder] / [ResponseParser]（llm/api 层）。
 * 本类只负责 Anthropic 特定的 HTTP 调用格式：
 * - 认证头：`x-api-key`（非 Bearer）
 * - 版本头：`anthropic-version: 2023-06-01`
 * - 端点：`/v1/messages`
 * - system prompt 作为顶层字段，不进入 messages 列表
 *
 * @param config LLM 服务配置（apiKey 为 Anthropic API Key，baseUrl 可用于私有部署代理）
 */
class ClaudeLlmProvider(private val config: LlmConfig) : LlmProvider {

    companion object {
        private const val DEFAULT_BASE_URL         = "https://api.anthropic.com"
        private const val ANTHROPIC_VERSION        = "2023-06-01"
        private const val HEALTH_CHECK_TIMEOUT_SEC = 10L
        private val BASE_CLIENT = OkHttpClient.Builder().build()

        private fun httpErrorHint(code: Int, body: String): String = when (code) {
            401  -> "API Key 无效或已过期，请检查 Key 是否正确"
            403  -> "API Key 权限不足（Forbidden）"
            404  -> "接口路径不存在，请检查 Base URL 配置"
            429  -> "请求频率超限（Rate Limit），请稍后再试"
            else -> body.ifBlank { "服务器返回错误 $code" }
        }

        private fun networkErrorException(e: Exception): Exception = when {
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
        require(!config.apiKey.isNullOrBlank()) {
            "缺少 API Key，Claude provider 必须提供有效 apiKey"
        }
    }

    override val providerId: String = "claude"

    private val log = FlowDocLog.getLogger("llm-claude/ClaudeLlmProvider")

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

    private val baseUrl   = config.baseUrl?.trimEnd('/') ?: DEFAULT_BASE_URL
    private val mediaType = "application/json; charset=utf-8".toMediaType()

    override suspend fun draftAnnotation(
        unit: CodeUnit, source: String, context: List<String>
    ): Result<FlowAnnotation> = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        log.info("draftAnnotation: unit=${unit.id}, source=${source.length} chars, model=${config.modelId}")
        val prompt = PromptBuilder.buildDraftPrompt(unit, source, context)
        val response = runCatching { callMessagesApi(prompt) }.getOrElse { e ->
            log.warn("draftAnnotation: LLM call failed for unit=${unit.id}: ${e.message}")
            return@withContext Result.failure(IllegalStateException(e.message ?: "Claude API 调用失败", e))
        }
        val annotation = ResponseParser.parseAnnotation(response)
            ?: return@withContext Result.failure(IllegalStateException("Claude 响应无法解析为 FlowAnnotation"))
        log.info("draftAnnotation: success unit=${unit.id} → flowId=${annotation.flowId}, ${System.currentTimeMillis() - start}ms")
        Result.success(annotation)
    }

    override suspend fun assessDrift(
        unit: CodeUnit, source: String, existing: FlowAnnotation
    ): Result<LlmDriftAssessment> = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        log.info("assessDrift: unit=${unit.id}, flowId=${existing.flowId}, model=${config.modelId}")
        val prompt = PromptBuilder.buildDriftPrompt(unit, source, existing)
        val response = runCatching { callMessagesApi(prompt) }.getOrElse { e ->
            log.warn("assessDrift: LLM call failed for unit=${unit.id}: ${e.message}")
            return@withContext Result.failure(IllegalStateException(e.message ?: "Claude API 调用失败", e))
        }
        val assessment = ResponseParser.parseDriftAssessment(response)
            ?: return@withContext Result.failure(IllegalStateException("Claude 响应无法解析为 LlmDriftAssessment"))
        log.info("assessDrift: success unit=${unit.id}, ${System.currentTimeMillis() - start}ms")
        Result.success(assessment)
    }

    /** 健康检查：请求 /v1/models 列表，验证 API Key 与网络连通性 */
    override fun healthCheck(): Result<Boolean> {
        log.info("healthCheck: url=$baseUrl/v1/models (timeout=${HEALTH_CHECK_TIMEOUT_SEC}s)")
        return try {
            val request = Request.Builder()
                .url("$baseUrl/v1/models")
                .header("x-api-key", config.apiKey ?: "")
                .header("anthropic-version", ANTHROPIC_VERSION)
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

    /**
     * 将 [LlmPrompt] 转换为 Anthropic Messages API 请求格式并调用。
     * 遇到错误时抛出携带具体原因的 [IllegalStateException]，由调用方通过 runCatching 处理。
     */
    private fun callMessagesApi(prompt: LlmPrompt): String {
        val start = System.currentTimeMillis()
        val body = json.encodeToString(ClaudeMessageRequest(
            model       = config.modelId,
            maxTokens   = config.maxTokens,
            system      = prompt.systemPrompt,
            messages    = listOf(ClaudeMessage(role = "user", content = prompt.userMessage)),
            temperature = config.temperature
        ))
        val request = Request.Builder()
            .url("$baseUrl/v1/messages")
            .header("x-api-key", config.apiKey ?: "")
            .header("anthropic-version", ANTHROPIC_VERSION)
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(mediaType))
            .build()

        try {
            return client.newCall(request).execute().use { response ->
                val elapsed = System.currentTimeMillis() - start
                if (!response.isSuccessful) {
                    val errBody = response.body?.string()?.take(300)?.trim() ?: ""
                    val hint = httpErrorHint(response.code, errBody)
                    log.warn("callMessagesApi: HTTP ${response.code} in ${elapsed}ms: $errBody")
                    throw IllegalStateException("HTTP ${response.code} — $hint")
                }
                val bodyStr   = response.body?.string()
                    ?: throw IllegalStateException("响应体为空")
                val parsed    = json.decodeFromString<ClaudeMessageResponse>(bodyStr)
                val textBlock = parsed.content.firstOrNull { it.type == "text" }
                    ?: throw IllegalStateException("响应中无 text content block")
                if (parsed.stopReason == "max_tokens") {
                    log.warn("callMessagesApi: response truncated (max_tokens) after ${elapsed}ms")
                    throw IllegalStateException("LLM 响应被截断（已达 token 上限），请缩短代码或调大 maxTokens")
                }
                log.info("callMessagesApi: ${elapsed}ms, ${textBlock.text.length} chars, stopReason=${parsed.stopReason}")
                textBlock.text
            }
        } catch (e: java.net.SocketTimeoutException) {
            val elapsed = System.currentTimeMillis() - start
            val timeoutSec = config.timeoutMs / 1000
            log.warn("callMessagesApi: timeout after ${elapsed}ms (limit=${timeoutSec}s)")
            throw IllegalStateException("LLM 响应超时（已等待 ${elapsed / 1000}s，上限 ${timeoutSec}s），请稍后重试或检查网络", e)
        } catch (e: java.io.IOException) {
            val elapsed = System.currentTimeMillis() - start
            log.warn("callMessagesApi: IO error after ${elapsed}ms: ${e.message}")
            throw IllegalStateException(networkErrorException(e).message ?: "网络错误", e)
        }
    }
}
