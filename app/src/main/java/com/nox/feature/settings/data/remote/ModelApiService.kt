package com.nox.feature.settings.data.remote

import android.content.Context
import com.nox.R
import com.nox.core.util.toUserMessage
import com.nox.feature.agent.domain.provider.joinUrl
import com.nox.feature.settings.domain.model.ProviderType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

/** 网络类失败重试前的退避时长：跨过 libcore 解析失败缓存的有效期，否则重试必然复现同一失败。 */
private const val NETWORK_RETRY_BACKOFF_MS = 3_000L

/** 拉取模型列表的结果，包含解析出的模型列表及完整的调试信息。 */
data class FetchModelsResult(
    val models: List<String>,
    val debugInfo: ModelTestResult
)

/** 拉取模型异常，附带调试信息。 */
class FetchModelsException(
    override val message: String,
    val debugInfo: ModelTestResult?
) : RuntimeException(message)

/** 测试模型连通性的结果，包含完整的请求/响应调试信息。 */
data class ModelTestResult(
    val success: Boolean,
    val latencyMs: Long,
    val message: String,
    val requestUrl: String = "",
    val requestHeaders: Map<String, String> = emptyMap(),
    val requestBody: String = "",
    val responseCode: Int = 0,
    val responseHeaders: Map<String, String> = emptyMap(),
    val responseBody: String = "",
    val errorDetail: String = ""
)

/**
 * 直接通过 OkHttp 调用提供商的 REST 接口来拉取模型列表与测试连通性，
 * 复用全局 OkHttpClient，独立于聊天用的 Retrofit 适配器。
 */
@Singleton
class ModelApiService @Inject constructor(
    private val client: OkHttpClient,
    @param:ApplicationContext private val context: Context
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** 拉取提供商可用模型列表（OpenAI 兼容 / Anthropic 均为 GET /v1/models，Gemini 为 GET /v1beta/models）。 */
    suspend fun fetchModels(
        baseUrl: String,
        apiKey: String,
        type: ProviderType,
        useFullUrl: Boolean = false,
        customHeaders: Map<String, String> = emptyMap()
    ): Result<FetchModelsResult> = withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        var capturedUrl = ""
        var capturedHeaders: Map<String, String> = emptyMap()
        runCatching {
            if (apiKey.isBlank() && !isKeyOptionalUrl(type, baseUrl)) {
                error(context.getString(R.string.provider_api_key_required))
            }

            val modelsPath = if (type == ProviderType.GEMINI) "v1beta/models" else "v1/models"
            val url = if (useFullUrl) baseUrl else joinUrl(baseUrl, modelsPath)
            capturedUrl = url
            val request = Request.Builder()
                .url(url)
                .applyAuth(apiKey, type)
                .applyCustomHeaders(customHeaders)
                .get()
                .build()

            val reqHeadersMap = request.headers.names().associateWith { name ->
                val raw = request.header(name).orEmpty()
                if (name.equals("Authorization", ignoreCase = true) || name.equals("x-api-key", ignoreCase = true)) {
                    if (raw.length > 12) raw.take(7) + "..." + raw.takeLast(4) else "***"
                } else {
                    raw
                }
            }
            capturedHeaders = reqHeadersMap

            client.newCall(request).execute().use { response ->
                val latency = (System.nanoTime() - start) / 1_000_000
                val body = response.body?.string().orEmpty()
                val respHeadersMap = response.headers.names().associateWith { response.header(it).orEmpty() }

                if (!response.isSuccessful) {
                    val debug = ModelTestResult(
                        success = false,
                        latencyMs = latency,
                        message = "HTTP ${response.code}: ${body.take(160)}",
                        requestUrl = url,
                        requestHeaders = reqHeadersMap,
                        requestBody = "",
                        responseCode = response.code,
                        responseHeaders = respHeadersMap,
                        responseBody = body,
                        errorDetail = body
                    )
                    throw FetchModelsException("HTTP ${response.code}: ${body.take(200)}", debug)
                }

                val jsonObj = json.parseToJsonElement(body).jsonObject
                val data = if (type == ProviderType.GEMINI) {
                    jsonObj["models"]?.jsonArray
                } else {
                    jsonObj["data"]?.jsonArray
                } ?: run {
                    val debug = ModelTestResult(
                        success = false,
                        latencyMs = latency,
                        message = context.getString(R.string.provider_fetch_missing_fields),
                        requestUrl = url,
                        requestHeaders = reqHeadersMap,
                        requestBody = "",
                        responseCode = response.code,
                        responseHeaders = respHeadersMap,
                        responseBody = body,
                        errorDetail = context.getString(R.string.provider_fetch_missing_fields_detail, body)
                    )
                    throw FetchModelsException(context.getString(R.string.provider_fetch_missing_fields), debug)
                }

                val modelList = data.mapNotNull { 
                        it.jsonObject[if (type == ProviderType.GEMINI) "name" else "id"]?.jsonPrimitive?.contentOrNull 
                    }
                    .map { if (type == ProviderType.GEMINI) it.removePrefix("models/") else it }
                    .filter { it.isNotBlank() }
                    .sorted()

                val debug = ModelTestResult(
                    success = true,
                    latencyMs = latency,
                    message = context.getString(R.string.provider_fetch_success, modelList.size, latency),
                    requestUrl = url,
                    requestHeaders = reqHeadersMap,
                    requestBody = "",
                    responseCode = response.code,
                    responseHeaders = respHeadersMap,
                    responseBody = body
                )
                FetchModelsResult(modelList, debug)
            }
        }.recoverCatching { e ->
            if (e is FetchModelsException) {
                throw e
            }
            val latency = (System.nanoTime() - start) / 1_000_000
            val fallback = context.getString(R.string.settings_models_fetch_failed)
            val debug = ModelTestResult(
                success = false,
                latencyMs = latency,
                message = e.message ?: fallback,
                requestUrl = capturedUrl,
                requestHeaders = capturedHeaders,
                errorDetail = e.stackTraceToString()
            )
            throw FetchModelsException(e.message ?: fallback, debug)
        }
    }

    /** 发送一条极短请求验证 Key + 模型 + 端点是否可用，返回耗时。 */
    suspend fun testModel(
        baseUrl: String,
        apiKey: String,
        type: ProviderType,
        useFullUrl: Boolean,
        useResponseApi: Boolean,
        model: String,
        customHeaders: Map<String, String> = emptyMap()
    ): ModelTestResult {
        // 先按流式测：不少中转站（如星驰）只接受 stream=true，非流式直接 400。
        val first = testModelAttempt(
            baseUrl, apiKey, type, useFullUrl, useResponseApi, model, customHeaders, stream = true
        )
        // 网络抖动先退避重试一次（libcore 会缓存解析失败约 2 秒，立即重试只会原样失败）。
        // 重试后拿到的是「真正」的响应，后面照常走流式降级判断，不再提前 return。
        val attempt = if (first.failure.isRetryableNetworkFailure()) {
            delay(NETWORK_RETRY_BACKOFF_MS)
            testModelAttempt(
                baseUrl, apiKey, type, useFullUrl, useResponseApi, model, customHeaders, stream = true
            )
        } else {
            first
        }
        // 反过来也有：部分模型/网关明确不支持流式。识别到这类报错就退回非流式重测，
        // 而不是让用户以为 Key 挂了。两次都失败时返回首次的结果——那通常是真正的病因。
        if (attempt.result.isStreamUnsupported()) {
            val fallback = testModelAttempt(
                baseUrl, apiKey, type, useFullUrl, useResponseApi, model, customHeaders, stream = false
            )
            return if (fallback.result.success) fallback.result else attempt.result
        }
        return attempt.result
    }

    /**
     * 服务端是否在抱怨"我要的是非流式"。
     *
     * 各家措辞不一，这里只认几种实测见过的：明确要求关闭 stream、或声称不支持流式。
     * 误判的代价只是多跑一次请求，不会改变最终结论，所以宁可放宽。
     */
    private fun ModelTestResult.isStreamUnsupported(): Boolean {
        if (success) return false
        val raw = message + " " + errorDetail.orEmpty()
        // 响应体里的中文常被转成 \uXXXX 转义，直接匹配中文关键字会漏。
        val text = (raw + " " + unescapeUnicode(raw)).lowercase()
        // 只认「服务端要求非流式 / 不支持流式」这一类。
        // 明确排除反向措辞（only support stream / 只支持流式）——那意味着它要的是流式，
        // 而首发请求本来就是流式，降级重试只会再失败一次。
        val wantsStream = listOf(
            "only support stream", "only streaming", "stream must be true",
            "只支持流式", "stream 必须为 true"
        ).any { it in text }
        if (wantsStream) return false
        return listOf(
            "stream is not supported",
            "streaming is not supported",
            "does not support stream",
            "stream not supported",
            "不支持流式",
            "不支持 stream",
            "stream must be false",
            "stream 必须为 false",
            "non-stream",
            "stream=false"
        ).any { it in text }
    }

    /** 把 JSON 里常见的反斜杠-u 转义还原成字符，只用于错误文案匹配。 */
    private fun unescapeUnicode(raw: String): String {
        // 注意：不要在这里写 Regex("\\u...")——Android ICU 正则会把 \u 当 Unicode 转义前缀解析，
        // 后面紧跟 ( 时直接抛 PatternSyntaxException（1.0.60 线上崩溃）。
        // 用纯字符扫描实现，任何畸形输入都不会抛异常。
        val marker = "\u005cu"
        if (!raw.contains(marker)) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            if (i + 5 < raw.length && raw[i] == '\u005c' && raw[i + 1] == 'u') {
                val hex = raw.substring(i + 2, i + 6)
                val code = hex.toIntOrNull(16)
                if (code != null) {
                    sb.append(code.toChar())
                    i += 6
                    continue
                }
            }
            sb.append(raw[i])
            i++
        }
        return sb.toString()
    }

    private suspend fun testModelAttempt(
        baseUrl: String,
        apiKey: String,
        type: ProviderType,
        useFullUrl: Boolean,
        useResponseApi: Boolean,
        model: String,
        customHeaders: Map<String, String>,
        /** 是否带 stream:true。调用方在识别到"不支持流式"后会置 false 重测。 */
        stream: Boolean = true
    ): TestAttempt = withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        var capturedUrl = ""
        var capturedHeaders: Map<String, String> = emptyMap()
        var capturedBody = ""
        try {
            if (apiKey.isBlank() && !isKeyOptionalUrl(type, baseUrl)) {
                error(context.getString(R.string.provider_api_key_required))
            }

            val (url, payload) = when (type) {
                ProviderType.ANTHROPIC -> {
                    val u = if (useFullUrl) baseUrl else joinUrl(baseUrl, "v1/messages")
                    val streamFlag = if (stream) ""","stream":true""" else ""
                    u to """{"model":${model.jsonStr()},"max_tokens":1$streamFlag,"messages":[{"role":"user","content":"hi"}]}"""
                }
                ProviderType.GEMINI -> {
                    // Interactions 的请求体是 `input`（step 序列或纯字符串），必须同时切到
                    // v1beta/interactions 端点；仍打到 generateContent 会被以缺 `contents` 拒绝。
                    // 图像模型（Nano Banana 系）只支持 Interactions，无论开关是否开启都强制切。
                    if (useResponseApi || model.endsWith("-image", ignoreCase = true)) {
                        val u = if (useFullUrl) baseUrl else joinUrl(baseUrl, "v1beta/interactions")
                        u to """{"model":${model.jsonStr()},"input":"hi","store":false}"""
                    } else {
                        val u = if (useFullUrl) {
                            baseUrl
                        } else {
                            val path = if (baseUrl.trimEnd('/').endsWith(model)) {
                                baseUrl.trimEnd('/') + ":generateContent"
                            } else {
                                joinUrl(baseUrl, "v1beta/models/$model:generateContent")
                            }
                            path
                        }
                        u to """{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}"""
                    }
                }
                else -> {
                    // Responses API 的请求体是 `input` 格式，必须同时切到 v1/responses 端点；
                    // 仍打到 chat/completions 会被服务端以「missing field `messages`」拒绝。
                    val path = if (useResponseApi) "v1/responses" else "v1/chat/completions"
                    val u = if (useFullUrl) baseUrl else joinUrl(baseUrl, path)
                    // stream 默认 true：部分中转站（星驰等）只接受流式，非流式直接 400。
                    // 但另一些模型/网关明确不支持流式，所以由调用方在识别到这类报错后
                    // 用 stream=false 再测一次。响应形态不影响判定——这里只读 body 不解析。
                    val streamFlag = if (stream) ""","stream":true""" else ""
                    if (useResponseApi) {
                        // content 必须是 input_text 对象数组：写纯字符串会被严格的网关
                        // 转成 upstream_error（星驰实测：字符串 400，对象数组 200）。
                        u to """{"model":${model.jsonStr()}$streamFlag,"input":[{"role":"user","content":[{"type":"input_text","text":"hi"}]}]}"""
                    } else {
                        u to """{"model":${model.jsonStr()},"max_completion_tokens":1$streamFlag,"messages":[{"role":"user","content":"hi"}]}"""
                    }
                }
            }

            val request = Request.Builder()
                .url(url)
                .applyAuth(apiKey, type)
                .applyCustomHeaders(customHeaders)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            capturedUrl = url
            capturedBody = payload

            val reqHeadersMap = request.headers.names().associateWith { name ->
                val raw = request.header(name).orEmpty()
                if (name.equals("Authorization", ignoreCase = true) || name.equals("x-api-key", ignoreCase = true)) {
                    if (raw.length > 12) raw.take(7) + "..." + raw.takeLast(4) else "***"
                } else {
                    raw
                }
            }
            capturedHeaders = reqHeadersMap

            client.newCall(request).execute().use { response ->
                val latency = (System.nanoTime() - start) / 1_000_000
                val body = response.body?.string().orEmpty()
                val respHeadersMap = response.headers.names().associateWith { response.header(it).orEmpty() }

                if (response.isSuccessful) {
                    TestAttempt(ModelTestResult(
                        success = true,
                        latencyMs = latency,
                        message = context.getString(R.string.provider_test_success, latency),
                        requestUrl = url,
                        requestHeaders = reqHeadersMap,
                        requestBody = payload,
                        responseCode = response.code,
                        responseHeaders = respHeadersMap,
                        responseBody = body
                    ))
                } else {
                    TestAttempt(ModelTestResult(
                        success = false,
                        latencyMs = latency,
                        message = "HTTP ${response.code}: ${body.take(160)}",
                        requestUrl = url,
                        requestHeaders = reqHeadersMap,
                        requestBody = payload,
                        responseCode = response.code,
                        responseHeaders = respHeadersMap,
                        responseBody = body,
                        errorDetail = body
                    ))
                }
            }
        } catch (e: Exception) {
            val latency = (System.nanoTime() - start) / 1_000_000
            TestAttempt(
                result = ModelTestResult(
                    success = false,
                    latencyMs = latency,
                    message = e.toUserMessage(context),
                    requestUrl = capturedUrl,
                    requestHeaders = capturedHeaders,
                    requestBody = capturedBody,
                    errorDetail = e.stackTraceToString()
                ),
                failure = e
            )
        }
    }

    private fun Throwable?.isRetryableNetworkFailure(): Boolean =
        this is java.net.UnknownHostException ||
            this is java.net.ConnectException ||
            this is java.net.SocketTimeoutException

    private data class TestAttempt(val result: ModelTestResult, val failure: Throwable? = null)

    private fun Request.Builder.applyAuth(apiKey: String, type: ProviderType): Request.Builder =
        when (type) {
            ProviderType.ANTHROPIC -> this
                .apply {
                    if (apiKey.isNotBlank()) header("x-api-key", apiKey)
                    header("anthropic-version", "2023-06-01")
                }
            ProviderType.GEMINI -> this
                .apply { if (apiKey.isNotBlank()) header("x-goog-api-key", apiKey) }
            else -> this
                .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey") }
        }

    /**
     * 追加自定义请求头。
     *
     * 鉴权头一律跳过：它们由 [applyAuth] 按当前 apiKey 生成，这里再覆盖一次会让
     * 多 Key 模式下所有请求都带着同一个 Key 发出去——测 A 和测 B 打的是同一个身份，
     * 表现就是「换 Key 也一样限流」。
     */
    private fun Request.Builder.applyCustomHeaders(customHeaders: Map<String, String>): Request.Builder =
        this.apply {
            customHeaders.forEach { (name, value) ->
                if (name.isBlank()) return@forEach
                val lower = name.lowercase()
                if (lower == "authorization" || lower == "x-api-key" || lower == "x-goog-api-key") {
                    return@forEach
                }
                header(name, value)
            }
        }

    /** 自定义接口地址允许无 Key；官方默认地址必须带 Key。 */
    private fun isKeyOptionalUrl(type: ProviderType, baseUrl: String): Boolean {
        val clean = baseUrl.trim().trimEnd('/').lowercase()
        if (clean.isEmpty()) return false
        val official = when (type) {
            ProviderType.ANTHROPIC -> "https://api.anthropic.com"
            ProviderType.GEMINI -> "https://generativelanguage.googleapis.com"
            ProviderType.OPENAI -> "https://api.openai.com"
        }
        return clean != official
    }

    /** 转成安全的 JSON 字符串字面量（含引号、正确转义）。 */
    private fun String.jsonStr(): String = JsonPrimitive(this).toString()
}
