package com.nox.feature.agent.domain.tool.provider

import android.content.Context
import com.nox.core.util.FileLogger
import com.nox.feature.agent.domain.model.AgentContext
import com.nox.feature.agent.domain.tool.AbstractContextualTool
import com.nox.feature.agent.domain.tool.ParameterType
import com.nox.feature.agent.domain.tool.ToolCapability
import com.nox.feature.agent.domain.tool.ToolParameter
import com.nox.feature.agent.domain.tool.ToolPermissionPolicy
import com.nox.feature.agent.domain.tool.ToolResult
import com.nox.feature.settings.data.remote.ModelApiService
import com.nox.feature.settings.domain.model.AIProviderConfig
import com.nox.feature.settings.domain.model.ProviderKey
import com.nox.feature.settings.domain.model.ProviderType
import com.nox.feature.settings.domain.repository.AIProviderRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import javax.inject.Inject

/**
 * AI 供应商配置工具：让 AI 直接增删改供应商、写入密钥、拉取模型。
 *
 * 用户把 key 与 baseUrl 交给对话即可完成配置，不必自己点完整个编辑页。
 * 写入类操作（create/update/delete）需要用户确认，查询与拉取模型自动放行。
 */
class ProviderTool @Inject constructor(
    private val providerRepository: AIProviderRepository,
    private val modelApiService: ModelApiService,
    @param:ApplicationContext private val appContext: Context
) : AbstractContextualTool() {

    private companion object {
        const val TAG = "ProviderTool"
    }

    override val name = "provider"

    override val description =
        "管理 AI 供应商配置：列出/查看、新增、修改、删除、设置密钥、拉取模型列表。" +
            "用户给出 baseUrl 与密钥时，可用 create 一步建好并 probeModels 拉取模型；" +
            "拉取到模型后会自动写入 suppliers 的模型列表并选中第一个。" +
            "密钥属于敏感信息，写入后不再回显原文。"

    override val capabilities = setOf(
        ToolCapability.READ_AGENT_CONFIG,
        ToolCapability.MODIFY_AGENT_CONFIG,
        ToolCapability.NETWORK_READ
    )

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        return when (args["action"]?.jsonPrimitive?.contentOrNull) {
            "list", "get" -> setOf(ToolCapability.READ_AGENT_CONFIG)
            "probeModels" -> setOf(ToolCapability.READ_AGENT_CONFIG, ToolCapability.NETWORK_READ)
            else -> capabilities
        }
    }

    override val permissionPolicy = ToolPermissionPolicy.ASK

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "操作类型：list=列出全部供应商；get=查看单个供应商详情；" +
                "create=新增供应商；update=修改已有供应商；delete=删除供应商；" +
                "probeModels=拉取模型列表并写入该供应商",
            enum = listOf("list", "get", "create", "update", "delete", "probeModels"),
            required = true
        ),
        "providerId" to ToolParameter(
            name = "providerId",
            type = ParameterType.STRING,
            description = "供应商 id。get/update/delete/probeModels 必填；create 时可省略，自动生成。",
            required = false
        ),
        "name" to ToolParameter(
            name = "name",
            type = ParameterType.STRING,
            description = "供应商显示名称，如「小浣熊」。create 必填。",
            required = false
        ),
        "baseUrl" to ToolParameter(
            name = "baseUrl",
            type = ParameterType.STRING,
            description = "接口地址，如 https://api.example.com/v1。create 必填。",
            required = false
        ),
        "apiKey" to ToolParameter(
            name = "apiKey",
            type = ParameterType.STRING,
            description = "API 密钥。多 Key 模式下可用 apiKeys 传多个。",
            required = false
        ),
        "apiKeys" to ToolParameter(
            name = "apiKeys",
            type = ParameterType.ARRAY,
            description = "多 Key 模式下的密钥列表，覆盖 apiKey。",
            required = false,
            itemsSchema = mapOf("type" to "string")
        ),
        "type" to ToolParameter(
            name = "type",
            type = ParameterType.STRING,
            description = "上游协议类型，默认 OPENAI。",
            enum = listOf("OPENAI", "ANTHROPIC", "GEMINI"),
            required = false
        ),
        "defaultModel" to ToolParameter(
            name = "defaultModel",
            type = ParameterType.STRING,
            description = "默认模型名，如 gpt-4o。可留空，probeModels 成功后自动补第一个。",
            required = false
        ),
        "customHeaders" to ToolParameter(
            name = "customHeaders",
            type = ParameterType.OBJECT,
            description = "自定义请求头（名->值），完全覆盖同名默认头。值支持 {{API_KEY}} 与 {{SESSION_ID}} 占位符。",
            required = false
        ),
        "enabled" to ToolParameter(
            name = "enabled",
            type = ParameterType.BOOLEAN,
            description = "是否启用该供应商，默认 true。",
            required = false
        ),
        "setAsSelected" to ToolParameter(
            name = "setAsSelected",
            type = ParameterType.BOOLEAN,
            description = "probeModels 后是否把第一个模型设为当前选中模型，默认 true。",
            required = false
        )
    )

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: AgentContext
    ): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return ToolResult.Error("缺少必需参数：action", "MISSING_ACTION")
        return try {
            when (action) {
                "list" -> handleList()
                "get" -> handleGet(arg(args, "providerId"))
                "create" -> handleCreate(args)
                "update" -> handleUpdate(args)
                "delete" -> handleDelete(arg(args, "providerId"))
                "probeModels" -> handleProbeModels(args)
                else -> ToolResult.Error("不支持的操作：$action", "UNSUPPORTED_ACTION")
            }
        } catch (e: Exception) {
            FileLogger.e(TAG, "供应商工具执行失败: ${e.message}", e)
            ToolResult.Error("供应商操作失败：${e.message}")
        }
    }

    private suspend fun handleList(): ToolResult {
        val providers = providerRepository.getAllProviders().first()
        val array = JsonArray(providers.map { it.toJson(detail = false) })
        return ToolResult.Success(
            buildJsonObject {
                put("total", providers.size)
                put("providers", array)
            }
        )
    }

    private suspend fun handleGet(providerId: String?): ToolResult {
        val id = requireId(providerId) ?: return missingId()
        val provider = providerRepository.getProviderById(id)
            ?: return ToolResult.Error("供应商不存在：$id", "PROVIDER_NOT_FOUND")
        return ToolResult.Success(provider.toJson(detail = true))
    }

    private suspend fun handleCreate(args: Map<String, JsonElement>): ToolResult {
        val name = arg(args, "name")
            ?: return ToolResult.Error("create 需要 name", "MISSING_NAME")
        val baseUrl = arg(args, "baseUrl")
            ?: return ToolResult.Error("create 需要 baseUrl", "MISSING_BASE_URL")
        val keys = readKeys(args)
        if (keys.isEmpty()) {
            return ToolResult.Error("create 需要 apiKey 或 apiKeys", "MISSING_API_KEY")
        }
        val type = readType(args)
        val multi = keys.size > 1
        val provider = AIProviderConfig(
            id = arg(args, "providerId") ?: ("provider-" + UUID.randomUUID().toString().take(8)),
            name = name,
            type = type,
            apiKey = keys.first(),
            multiKeyEnabled = multi,
            apiKeys = if (multi) keys.map { ProviderKey(value = it) } else emptyList(),
            baseUrl = baseUrl,
            defaultModel = arg(args, "defaultModel").orEmpty(),
            selectedModel = arg(args, "defaultModel").orEmpty(),
            isEnabled = argBool(args, "enabled") ?: true,
            customHeaders = readHeaders(args)
        )
        providerRepository.saveProvider(provider)
        FileLogger.i(TAG, "已创建供应商 ${provider.id}（${provider.name}，${keys.size} 个 Key）")
        return ToolResult.Success(
            buildJsonObject {
                put("providerId", provider.id)
                put("created", true)
                put("hint", "下一步可用 probeModels 拉取模型列表")
            }
        )
    }

    private suspend fun handleUpdate(args: Map<String, JsonElement>): ToolResult {
        val id = requireId(arg(args, "providerId")) ?: return missingId()
        val current = providerRepository.getProviderById(id)
            ?: return ToolResult.Error("供应商不存在：$id", "PROVIDER_NOT_FOUND")

        val keys = readKeys(args)
        val updated = current.copy(
            name = arg(args, "name") ?: current.name,
            baseUrl = arg(args, "baseUrl") ?: current.baseUrl,
            type = if (args.containsKey("type")) readType(args) else current.type,
            apiKey = keys.firstOrNull() ?: current.apiKey,
            multiKeyEnabled = when {
                keys.isEmpty() -> current.multiKeyEnabled
                keys.size > 1 -> true
                else -> false
            },
            apiKeys = if (keys.size > 1) keys.map { ProviderKey(value = it) } else current.apiKeys,
            defaultModel = arg(args, "defaultModel") ?: current.defaultModel,
            isEnabled = argBool(args, "enabled") ?: current.isEnabled,
            customHeaders = if (args.containsKey("customHeaders")) readHeaders(args) else current.customHeaders
        )
        providerRepository.saveProvider(updated)
        FileLogger.i(TAG, "已更新供应商 $id")
        return ToolResult.Success(
            buildJsonObject {
                put("providerId", id)
                put("updated", true)
                put("keysChanged", keys.isNotEmpty())
            }
        )
    }

    private suspend fun handleDelete(providerId: String?): ToolResult {
        val id = requireId(providerId) ?: return missingId()
        val existing = providerRepository.getProviderById(id)
            ?: return ToolResult.Error("供应商不存在：$id", "PROVIDER_NOT_FOUND")
        providerRepository.deleteProvider(id)
        FileLogger.i(TAG, "已删除供应商 $id")
        return ToolResult.Success(
            buildJsonObject {
                put("providerId", id)
                put("name", existing.name)
                put("deleted", true)
            }
        )
    }

    /**
     * 拉取模型并写回供应商。
     *
     * 先落库再去拉：用户可能是刚 create 完就 probe，此时列表里还没有模型；
     * 拉取成功后把模型列表与默认模型一起写入，失败时保留原配置不动。
     */
    private suspend fun handleProbeModels(args: Map<String, JsonElement>): ToolResult {
        val id = requireId(arg(args, "providerId")) ?: return missingId()
        val provider = providerRepository.getProviderById(id)
            ?: return ToolResult.Error("供应商不存在：$id", "PROVIDER_NOT_FOUND")
        val key = provider.effectiveApiKeys.firstOrNull()?.value
            ?: return ToolResult.Error("该供应商没有可用密钥，先 update 写入 apiKey", "NO_API_KEY")

        val result = modelApiService.fetchModels(
            baseUrl = provider.baseUrl,
            apiKey = key,
            type = provider.type,
            useFullUrl = provider.useFullUrl,
            customHeaders = provider.customHeaders
        )
        return result.fold(
            onSuccess = { fetched ->
                val models = fetched.models
                if (models.isEmpty()) {
                    ToolResult.Error("拉取成功但返回空列表，请检查 baseUrl 是否正确", "EMPTY_MODELS")
                } else {
                    val setSelected = argBool(args, "setAsSelected") ?: true
                    val picked = provider.defaultModel.takeIf { it.isNotBlank() && it in models }
                        ?: models.first()
                    providerRepository.saveProvider(
                        provider.copy(
                            models = models,
                            defaultModel = picked,
                            selectedModel = if (setSelected) picked else provider.selectedModel
                        )
                    )
                    FileLogger.i(TAG, "供应商 $id 拉取到 ${models.size} 个模型，选中 $picked")
                    ToolResult.Success(
                        buildJsonObject {
                            put("providerId", id)
                            put("count", models.size)
                            put("models", JsonArray(models.map { JsonPrimitive(it) }))
                            put("selected", picked)
                            put("hint", "已写回供应商配置，用户可在模型弹层里切换")
                        }
                    )
                }
            },
            onFailure = { error ->
                ToolResult.Error(
                    "拉取模型失败：${error.message}。请确认 baseUrl、密钥与上游格式（OpenAI / Anthropic / Gemini）是否匹配",
                    "PROBE_FAILED"
                )
            }
        )
    }

    // ---- 参数读取 ----

    private fun arg(args: Map<String, JsonElement>, key: String): String? =
        args[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun argBool(args: Map<String, JsonElement>, key: String): Boolean? =
        args[key]?.jsonPrimitive?.booleanOrNull

    private fun requireId(value: String?): String? = value?.takeIf { it.isNotBlank() }

    private fun missingId(): ToolResult =
        ToolResult.Error("缺少必需参数：providerId", "MISSING_PROVIDER_ID")

    private fun readType(args: Map<String, JsonElement>): ProviderType {
        val raw = arg(args, "type")?.uppercase() ?: return ProviderType.OPENAI
        return runCatching { ProviderType.valueOf(raw) }.getOrDefault(ProviderType.OPENAI)
    }

    private fun readKeys(args: Map<String, JsonElement>): List<String> {
        val list = (args["apiKeys"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        if (list.isNotEmpty()) return list
        return arg(args, "apiKey")?.let { listOf(it) }.orEmpty()
    }

    private fun readHeaders(args: Map<String, JsonElement>): Map<String, String> {
        val obj = args["customHeaders"] as? JsonObject ?: return emptyMap()
        return obj.mapNotNull { (k, v) ->
            val value = v.jsonPrimitive.contentOrNull ?: return@mapNotNull null
            k.takeIf { it.isNotBlank() }?.let { it to value }
        }.toMap()
    }

    /**
     * 供应商摘要。detail 为 true 时带上密钥的存在性而不带原文 ——
     * 工具输出会进模型上下文，密钥不该以明文停留在对话历史里。
     */
    private fun AIProviderConfig.toJson(detail: Boolean): JsonObject = buildJsonObject {
        put("providerId", id)
        put("name", name)
        put("type", type.name)
        put("baseUrl", baseUrl)
        put("enabled", isEnabled)
        put("modelCount", models.size)
        put("defaultModel", defaultModel)
        put("selectedModel", effectiveModel)
        put("keyCount", effectiveApiKeys.size)
        put("hasKey", hasUsableApiKey)
        put("multiKeyEnabled", multiKeyEnabled)
        if (detail) {
            put("models", JsonArray(models.map { JsonPrimitive(it) }))
            put("useFullUrl", useFullUrl)
            put("useResponseApi", useResponseApi)
            put("customHeaderNames", JsonArray(customHeaders.keys.map { JsonPrimitive(it) }))
        }
    }
}
