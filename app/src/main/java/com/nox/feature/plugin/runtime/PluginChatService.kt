package com.nox.feature.plugin.runtime

import android.content.Context
import com.nox.R
import com.nox.feature.agent.data.local.dao.AgentMessageDao
import com.nox.feature.agent.data.local.dao.ChatSessionDao
import com.nox.feature.agent.data.local.entity.AgentMessageEntity
import com.nox.feature.agent.data.local.entity.ChatSessionEntity
import com.nox.feature.agent.domain.model.AgentMode
import com.nox.feature.agent.domain.model.ReasoningEffort
import com.nox.feature.agent.domain.permission.PermissionChoice
import com.nox.feature.agent.domain.session.AgentChatRequest
import com.nox.feature.agent.domain.session.AgentChatRequestBus
import com.nox.feature.agent.domain.session.AgentRunSnapshot
import com.nox.feature.agent.domain.session.AgentRunStateStore
import com.nox.feature.agent.domain.session.SessionUseCase
import com.nox.feature.agent.domain.tool.PendingToolPermission
import com.nox.feature.agent.domain.tool.ToolCall
import com.nox.feature.agent.domain.tool.ToolPermissionManager
import com.nox.feature.agent.domain.tool.mode.PlanApprovalChoice
import com.nox.feature.agent.domain.tool.mode.PlanApprovalManager
import com.nox.feature.agent.domain.tool.mode.PlanApprovalRequest
import com.nox.feature.agent.domain.tool.question.AskUserQuestionManager
import com.nox.feature.agent.domain.tool.question.PendingUserQuestion
import com.nox.feature.agent.domain.tool.question.SingleAnswer
import com.nox.feature.agent.domain.tool.question.UserQuestionAnswer
import com.nox.feature.agent.presentation.AgentAttachment
import com.nox.feature.plugin.domain.PluginHostException
import com.nox.feature.plugin.domain.PluginHostPaths
import com.nox.feature.plugin.domain.PluginManager
import com.nox.feature.settings.data.repository.DefaultModelSettingsRepository
import com.nox.feature.settings.data.repository.ModelReasoningEffortRepository
import com.nox.feature.settings.domain.repository.AIProviderRepository
import com.nox.feature.workspace.data.repository.WorkspaceRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 插件会话与消息能力。读取范围限定当前工作区；发送消息仍由聊天页 ViewModel 执行，
 * 因此与手动输入共享工具授权、PLAN/AUTO 模式、hooks、通知与队列语义，不会绕过宿主审批。
 *
 * `send` / `stop` / `open` 需要聊天页 ViewModel 存活（App 主界面存在时即满足）；
 * 只创建会话或读取列表、消息不依赖 UI。
 */
@Singleton
class PluginChatService @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pluginManager: PluginManager,
    private val workspaceRepository: WorkspaceRepository,
    private val sessionUseCase: SessionUseCase,
    private val chatSessionDao: ChatSessionDao,
    private val agentMessageDao: AgentMessageDao,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val modelReasoningEffortRepository: ModelReasoningEffortRepository,
    private val providerRepository: AIProviderRepository,
    private val requestBus: AgentChatRequestBus,
    private val runStateStore: AgentRunStateStore,
    private val toolPermissionManager: ToolPermissionManager,
    private val askUserQuestionManager: AskUserQuestionManager,
    private val planApprovalManager: PlanApprovalManager,
    /** 用于插件触发上下文压缩：生成摘要并标记旧消息，历史本身不删。 */
    private val agentWorkflow: com.nox.feature.agent.domain.workflow.AgentWorkflow
) {

    suspend fun listSessions(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val includeSubagents = optionalBoolean(params, "includeSubagents") ?: false
        val limit = optionalInt(params, "limit", DEFAULT_LIST_LIMIT, 1, MAX_LIST_LIMIT)
        val sessions = if (includeSubagents) {
            chatSessionDao.getAllSessionsByWorkspaceOnce(workspace)
        } else {
            chatSessionDao.getRootSessionsByWorkspaceOnce(workspace)
        }.take(limit)
        return buildJsonObject {
            put("sessions", JsonArray(sessions.map { sessionJson(it) }))
        }
    }

    suspend fun createSession(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val title = optionalString(params, "title")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.also { if (it.length > MAX_TITLE_CHARS) throw paramInvalid("title too long") }
            ?: context.getString(R.string.chat_new_session_btn)
        val mode = parseMode(params["mode"])
        val requestedProviderId = optionalNonBlankString(params, "providerId")
        val requestedModel = optionalNonBlankString(params, "model")
        if ((requestedProviderId == null) != (requestedModel == null)) {
            throw paramInvalid("providerId and model must be provided together")
        }
        val requestedEffort = optionalNonBlankString(params, "reasoningEffort")?.let { raw ->
            ReasoningEffort.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }?.name
                ?: throw paramInvalid("unknown reasoningEffort")
        }
        if (requestedProviderId != null && requestedModel != null) {
            val config = providerRepository.getProviderById(requestedProviderId)
                ?: throw PluginHostException("PROVIDER_NOT_FOUND", "provider not found: $requestedProviderId")
            if (!config.isEnabled) {
                throw PluginHostException("PROVIDER_DISABLED", "provider is disabled: ${config.id}")
            }
            if (!config.hasUsableApiKey) {
                throw PluginHostException("PROVIDER_NO_KEY", "provider has no usable key: ${config.id}")
            }
            val available = (config.models + listOf(config.defaultModel, config.selectedModel))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            if (requestedModel !in available) {
                throw PluginHostException(
                    "MODEL_NOT_AVAILABLE",
                    "model $requestedModel is not in provider ${config.id}"
                )
            }
        }
        val providerId = requestedProviderId
            ?: defaultModelSettingsRepository.getDefaultProviderId().takeIf { it.isNotBlank() }
        val model = requestedModel
            ?: defaultModelSettingsRepository.getDefaultModel().takeIf { it.isNotBlank() }
        val effort = requestedEffort ?: if (providerId != null && model != null) {
            modelReasoningEffortRepository.get(providerId, model) ?: ReasoningEffort.MEDIUM.name
        } else {
            ReasoningEffort.MEDIUM.name
        }
        val session = sessionUseCase.newSessionEntity(
            workspacePath = workspace,
            providerId = providerId,
            model = model,
            reasoningEffort = effort
        ).copy(title = title, mode = mode.name)
        sessionUseCase.upsertSession(session)
        return buildJsonObject {
            put("session", sessionJson(session))
        }
    }

    suspend fun listMessages(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        val limit = optionalInt(params, "limit", DEFAULT_MESSAGE_LIMIT, 1, MAX_MESSAGE_LIMIT)
        val before = optionalLong(params, "before")
        val after = optionalLong(params, "after")
        if (before != null && after != null) throw paramInvalid("before and after are mutually exclusive")

        // 多取一条用于判断是否还有更早/更多消息；返回前按时间正序。
        val rows = agentMessageDao.getMessagesPageDescending(
            sessionId = session.id,
            before = before,
            after = after,
            limit = limit + 1
        )
        val hasMoreRows = rows.size > limit
        var usedChars = 0
        var truncatedByBudget = false
        val kept = mutableListOf<AgentMessageEntity>()
        for (message in rows.take(limit)) {
            val cost = message.content.length + (message.toolName?.length ?: 0) +
                (message.reasoning?.length ?: 0) + (message.toolCallsJson?.length ?: 0) +
                (message.attachmentsJson?.length ?: 0)
            if (kept.isNotEmpty() && usedChars + cost > MAX_LISTED_MESSAGE_CHARS) {
                truncatedByBudget = true
                break
            }
            kept.add(message)
            usedChars += cost
        }
        return buildJsonObject {
            put("sessionId", session.id)
            put("messages", JsonArray(kept.asReversed().map { messageJson(it) }))
            put("hasMore", hasMoreRows || truncatedByBudget)
        }
    }

    suspend fun sendMessage(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        val text = PluginHostPaths.requireString(params, "text")
        if (text.isBlank()) throw paramInvalid("text is blank")
        if (text.length > MAX_MESSAGE_CHARS) throw paramInvalid("text too long")
        submit(AgentChatRequest.Send(session.id, text, session.workspacePath))
        return buildJsonObject {
            put("sessionId", session.id)
            put("accepted", true)
        }
    }

    suspend fun setDraft(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = optionalString(params, "sessionId")?.trim()?.takeIf { it.isNotEmpty() }
        if (sessionId != null) requireSession(sessionId, workspace)
        val text = optionalString(params, "text") ?: throw paramInvalid("text required")
        if (text.length > MAX_MESSAGE_CHARS) throw paramInvalid("text too long")
        val append = optionalBoolean(params, "append") ?: false
        submit(AgentChatRequest.SetDraft(sessionId, text, append))
        return buildJsonObject {
            sessionId?.let { put("sessionId", it) }
            put("accepted", true)
        }
    }

    suspend fun stop(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        submit(AgentChatRequest.Stop(session.id))
        return buildJsonObject {
            put("sessionId", session.id)
            put("accepted", true)
        }
    }

    suspend fun openSession(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        submit(AgentChatRequest.Select(session.id))
        return buildJsonObject {
            put("sessionId", session.id)
            put("accepted", true)
        }
    }

    suspend fun getSession(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        return buildJsonObject { put("session", sessionJson(session)) }
    }

    /**
     * 压缩会话上下文：让模型把旧消息总结成一段摘要，旧消息标记为已压缩。
     *
     * 与 resetSessionContext 的区别：重置是直接截断（模型失忆），
     * 压缩会保留一段摘要作为新上下文的开头，模型能记住人物、目标与结论，
     * 只是丢掉细节。界面上旧消息仍然可见，只是不再重复发给模型。
     */
    suspend fun compactSessionContext(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        // 运行中压缩会与正在进行的请求抢状态，直接拒绝并让调用方稍后重试
        val run = runStateStore.snapshot(session.id)
        if (run != null && run.running) {
            throw PluginHostException("SESSION_BUSY", "session is running; retry after it finishes")
        }
        val changed = agentWorkflow.compactSession(session.id)
        return buildJsonObject {
            put("ok", changed)
            put("sessionId", session.id)
            put("compacted", changed)
        }
    }

    /**
     * 重置会话上下文：保留全部历史记录与界面，只把「发给模型的历史」从此刻重新计数。
     *
     * 用途是绕过上游对单会话轮数的限制：旧消消息仍在列表里可查，但不再进入请求，
     * 上游看到的是一次从零开始的新对话。
     */
    suspend fun resetSessionContext(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        // 起点取当前时间 + 1：同毫秒内刚发出的消息不会被旧历史截断遗漏
        val startAt = System.currentTimeMillis() + 1
        sessionUseCase.updateContextStartAt(session.id, startAt)
        return buildJsonObject {
            put("ok", true)
            put("sessionId", session.id)
            put("contextStartAt", startAt)
        }
    }

    suspend fun renameSession(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        val title = PluginHostPaths.requireString(params, "title").trim()
        if (title.isEmpty()) throw paramInvalid("title is blank")
        if (title.length > MAX_TITLE_CHARS) throw paramInvalid("title too long")
        sessionUseCase.updateTitle(session.id, title)
        return buildJsonObject {
            put("ok", true)
            put("session", sessionJson(session.copy(title = title)))
        }
    }

    suspend fun pinSession(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        val pinned = (params["pinned"] as? JsonPrimitive)?.booleanOrNull
            ?: throw paramInvalid("pinned must be a boolean")
        sessionUseCase.updatePinned(session.id, pinned)
        return buildJsonObject {
            put("ok", true)
            put("session", sessionJson(session.copy(isPinned = pinned)))
        }
    }

    suspend fun deleteSession(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        submit(AgentChatRequest.Delete(session.id))
        return buildJsonObject {
            put("sessionId", session.id)
            put("accepted", true)
        }
    }

    suspend fun getRunState(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        return buildJsonObject {
            put("sessionId", session.id)
            put("run", runJson(runStateStore.snapshot(session.id)))
        }
    }

    suspend fun waitForRun(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        val timeoutMs = (optionalLong(params, "timeoutMs") ?: DEFAULT_WAIT_TIMEOUT_MS)
            .coerceIn(MIN_WAIT_TIMEOUT_MS, MAX_WAIT_TIMEOUT_MS)
        val snapshot = runStateStore.awaitIdle(session.id, timeoutMs)
        return buildJsonObject {
            put("sessionId", session.id)
            put("timedOut", snapshot?.running == true)
            put("run", runJson(snapshot))
        }
    }

    suspend fun listApprovals(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        val tool = toolPermissionManager.pendingForSession(session.id)
        val question = askUserQuestionManager.pendingQuestion.value
            ?.takeIf { it.sessionId == session.id }
        val plan = planApprovalManager.pendingForSession(session.id)
        return buildJsonObject {
            put("sessionId", session.id)
            put("tool", tool?.let(::toolApprovalJson) ?: JsonNull)
            put("question", question?.let(::questionJson) ?: JsonNull)
            put("plan", plan?.let(::planApprovalJson) ?: JsonNull)
        }
    }

    suspend fun resolveToolApproval(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        val requestId = PluginHostPaths.requireString(params, "requestId").trim()
        val pending = toolPermissionManager.pendingForSession(session.id)
            ?.takeIf { it.id == requestId }
            ?: throw PluginHostException("APPROVAL_NOT_FOUND", "tool approval not found: $requestId")
        val choice = when (PluginHostPaths.requireString(params, "choice").trim().lowercase()) {
            "once", "allow" -> PermissionChoice.ONCE
            "always" -> {
                if (pending.rememberablePatterns.isEmpty()) {
                    throw PluginHostException("NOT_REMEMBERABLE", "this approval cannot be remembered")
                }
                PermissionChoice.ALWAYS
            }
            "reject", "deny" -> PermissionChoice.REJECT
            else -> throw paramInvalid("unknown approval choice")
        }
        toolPermissionManager.resolve(requestId, choice)
        return buildJsonObject { put("ok", true) }
    }

    suspend fun resolveQuestion(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        val requestId = PluginHostPaths.requireString(params, "requestId").trim()
        askUserQuestionManager.pendingQuestion.value
            ?.takeIf { it.id == requestId && it.sessionId == session.id }
            ?: throw PluginHostException("APPROVAL_NOT_FOUND", "question not found: $requestId")
        val rawAnswers = params["answers"] as? JsonArray
            ?: throw paramInvalid("answers must be an array")
        val answers = rawAnswers.map { element ->
            val item = element as? JsonObject ?: throw paramInvalid("answer must be an object")
            val question = PluginHostPaths.requireString(item, "question").trim()
            val selected = (item["selected"] as? JsonArray)?.map { value ->
                (value as? JsonPrimitive)?.contentOrNull
                    ?: throw paramInvalid("selected must contain strings")
            } ?: emptyList()
            val customText = (item["customText"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?.also { if (it.length > MAX_CUSTOM_ANSWER_CHARS) throw paramInvalid("customText too long") }
            SingleAnswer(question = question, selected = selected, customText = customText)
        }
        askUserQuestionManager.resolve(requestId, UserQuestionAnswer(answers))
        return buildJsonObject { put("ok", true) }
    }

    suspend fun resolvePlanApproval(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val workspace = requireWorkspace()
        val sessionId = PluginHostPaths.requireString(params, "sessionId").trim()
        val session = requireSession(sessionId, workspace)
        val requestId = PluginHostPaths.requireString(params, "requestId").trim()
        planApprovalManager.pendingForSession(session.id)?.takeIf { it.id == requestId }
            ?: throw PluginHostException("APPROVAL_NOT_FOUND", "plan approval not found: $requestId")
        val choice = when (PluginHostPaths.requireString(params, "choice").trim().lowercase()) {
            "approve" -> PlanApprovalChoice.APPROVE
            "refine", "reject" -> PlanApprovalChoice.REFINE
            else -> throw paramInvalid("unknown plan approval choice")
        }
        planApprovalManager.resolve(requestId, choice)
        return buildJsonObject { put("ok", true) }
    }

    private fun toolApprovalJson(pending: PendingToolPermission): JsonObject = buildJsonObject {
        put("id", pending.id)
        put("toolName", pending.toolName)
        put("title", pending.title)
        put("summary", pending.summary)
        put("details", capText(pending.details, MAX_APPROVAL_DETAIL_CHARS))
        put("argsPreview", capText(pending.argsPreview, MAX_APPROVAL_DETAIL_CHARS))
        put("sessionId", pending.sessionId)
        put("rememberablePatterns", JsonArray(pending.rememberablePatterns.map { JsonPrimitive(it) }))
        pending.rememberDisabledReason?.let { put("rememberDisabledReason", it) }
    }

    private fun questionJson(pending: PendingUserQuestion): JsonObject = buildJsonObject {
        put("id", pending.id)
        put("sessionId", pending.sessionId)
        put("questions", JsonArray(pending.questions.map { item ->
            buildJsonObject {
                put("question", item.question)
                put("header", item.header)
                put("multiSelect", item.multiSelect)
                put("options", JsonArray(item.options.map { option ->
                    buildJsonObject {
                        put("label", option.label)
                        put("description", option.description)
                    }
                }))
            }
        }))
    }

    private fun planApprovalJson(pending: PlanApprovalRequest): JsonObject = buildJsonObject {
        put("id", pending.id)
        pending.sessionId?.let { put("sessionId", it) }
        put("reason", capText(pending.reason, MAX_APPROVAL_DETAIL_CHARS))
    }

    private fun runJson(snapshot: AgentRunSnapshot?): JsonObject = buildJsonObject {
        if (snapshot == null) {
            put("running", false)
            put("status", "idle")
            return@buildJsonObject
        }
        put("running", snapshot.running)
        put("status", snapshot.status)
        snapshot.error?.let { put("errorCode", it) }
        snapshot.startedAt?.let { put("startedAt", it) }
        snapshot.finishedAt?.let { put("finishedAt", it) }
    }

    private fun submit(request: AgentChatRequest) {
        if (!requestBus.isAttached) {
            throw PluginHostException("CHAT_UI_UNAVAILABLE", "chat UI is not available")
        }
        if (!requestBus.submit(request)) {
            throw PluginHostException("CHAT_BUSY", "chat request queue is full")
        }
    }

    private fun ensureActive(pluginId: String) {
        pluginManager.ensureLoaded()
        pluginManager.plugins.value.firstOrNull { it.id == pluginId && it.isActive }
            ?: throw PluginHostException("PLUGIN_INACTIVE", "plugin is not active: $pluginId")
    }

    private fun requireWorkspace(): String {
        val current = workspaceRepository.current.value
        if (current == null || current.path.isBlank()) {
            throw PluginHostException("WORKSPACE_UNAVAILABLE", "no active workspace")
        }
        return current.path
    }

    private suspend fun requireSession(sessionId: String, workspace: String): ChatSessionEntity {
        if (sessionId.isBlank()) throw paramInvalid("missing sessionId")
        val session = sessionUseCase.getSessionById(sessionId)
            ?: throw PluginHostException("SESSION_NOT_FOUND", "session not found: $sessionId")
        if (!sameWorkspace(session.workspacePath, workspace)) {
            throw PluginHostException("SESSION_FORBIDDEN", "session is outside the current workspace")
        }
        return session
    }

    private fun sameWorkspace(left: String, right: String): Boolean =
        left.trimEnd('/') == right.trimEnd('/')

    private fun parseMode(value: JsonElement?): AgentMode {
        val raw = (value as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() ?: return AgentMode.BUILD
        return when (raw) {
            "build" -> AgentMode.BUILD
            "plan" -> AgentMode.PLAN
            "auto" -> throw PluginHostException("MODE_UNSUPPORTED", "auto mode is user-only")
            else -> throw paramInvalid("unknown mode: $raw")
        }
    }

    private fun optionalString(params: JsonObject, key: String): String? {
        val raw = params[key] ?: return null
        return (raw as? JsonPrimitive)?.contentOrNull
            ?: throw paramInvalid("$key must be a string")
    }

    private fun optionalNonBlankString(params: JsonObject, key: String): String? {
        val raw = params[key] ?: return null
        val value = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?: throw paramInvalid("$key must be a string")
        if (value.isEmpty()) throw paramInvalid("$key is blank")
        return value
    }

    private fun optionalBoolean(params: JsonObject, key: String): Boolean? {
        val raw = params[key] ?: return null
        return (raw as? JsonPrimitive)?.booleanOrNull
            ?: throw paramInvalid("$key must be a boolean")
    }

    private fun optionalLong(params: JsonObject, key: String): Long? {
        val raw = params[key] ?: return null
        return (raw as? JsonPrimitive)?.longOrNull
            ?: throw paramInvalid("$key must be a number")
    }

    private fun optionalInt(params: JsonObject, key: String, default: Int, min: Int, max: Int): Int {
        val value = optionalLong(params, key) ?: return default
        return value.coerceIn(min.toLong(), max.toLong()).toInt()
    }

    private fun paramInvalid(message: String): PluginHostException =
        PluginHostException("PARAM_INVALID", message)

    private fun sessionJson(session: ChatSessionEntity): JsonObject = buildJsonObject {
        put("id", session.id)
        put("title", session.title)
        put("createdAt", session.createdAt)
        put("updatedAt", session.updatedAt)
        put("mode", session.mode.lowercase())
        put("isPinned", session.isPinned)
        session.parentId?.let { put("parentId", it) }
        session.subagentType?.let { put("subagentType", it) }
        session.providerId?.let { put("providerId", it) }
        session.model?.let { put("model", it) }
        // 插件需要知道当前上下文起点，才能判断「这个会话是否被重置过」
        put("contextStartAt", session.contextStartAt)
        session.goal?.let { put("goal", it) }
        session.goalStatus?.let { put("goalStatus", it.lowercase()) }
        put("reasoningEffort", session.reasoningEffort.lowercase())
        put("totalInputTokens", session.totalInputTokens)
        put("totalOutputTokens", session.totalOutputTokens)
        put("lastInputTokens", session.lastInputTokens)
    }

    private fun messageJson(message: AgentMessageEntity): JsonObject = buildJsonObject {
        put("id", message.id)
        put("role", message.role.lowercase())
        put("content", message.content)
        put("timestamp", message.timestamp)
        message.toolName?.let { put("toolName", it) }
        put("isError", message.isError)
        put("isCompacted", message.isCompacted)
        put("isContextSummary", message.isContextSummary)
        put("isCompactionMarker", message.isCompactionMarker)
        put("inputTokens", message.inputTokens)
        put("outputTokens", message.outputTokens)
        put("cachedInputTokens", message.cachedInputTokens)
        message.reasoning?.takeIf { it.isNotBlank() }?.let { reasoning ->
            val capped = capText(reasoning, MAX_REASONING_CHARS)
            put("reasoning", capped)
            if (capped.length < reasoning.length) put("reasoningTruncated", true)
        }
        parseToolCalls(message.toolCallsJson)?.let { put("toolCalls", it) }
        parseAttachments(message.attachmentsJson)?.let { put("attachments", it) }
    }

    private fun parseToolCalls(raw: String?): JsonArray? {
        if (raw.isNullOrBlank()) return null
        val calls = runCatching { JSON.decodeFromString<List<ToolCall>>(raw) }.getOrNull() ?: return null
        return JsonArray(calls.take(MAX_TOOL_CALLS).map { call ->
            buildJsonObject {
                put("id", call.id)
                put("name", call.name)
                val arguments = JsonObject(call.arguments)
                val encoded = arguments.toString()
                if (encoded.length <= MAX_TOOL_ARGS_CHARS) {
                    put("arguments", arguments)
                } else {
                    put("arguments", encoded.take(MAX_TOOL_ARGS_CHARS))
                    put("argumentsTruncated", true)
                }
            }
        })
    }

    private fun parseAttachments(raw: String?): JsonArray? {
        if (raw.isNullOrBlank()) return null
        val attachments = runCatching { JSON.decodeFromString<List<AgentAttachment>>(raw) }.getOrNull()
            ?: return null
        return JsonArray(attachments.take(MAX_ATTACHMENTS).map { attachment ->
            buildJsonObject {
                put("fileName", attachment.fileName)
                put("containerPath", attachment.containerPath)
                put("mimeType", attachment.mimeType)
                put("sizeBytes", attachment.sizeBytes)
                put("isImage", attachment.isImage)
            }
        })
    }

    private fun capText(value: String, max: Int): String =
        if (value.length <= max) value else value.take(max)

    private companion object {
        const val DEFAULT_LIST_LIMIT = 50
        const val MAX_LIST_LIMIT = 200
        const val DEFAULT_MESSAGE_LIMIT = 50
        const val MAX_MESSAGE_LIMIT = 200
        const val MAX_TITLE_CHARS = 100
        const val MAX_MESSAGE_CHARS = 32_000
        const val MAX_LISTED_MESSAGE_CHARS = 1_000_000
        const val MAX_REASONING_CHARS = 8_000
        const val MAX_TOOL_CALLS = 50
        const val MAX_TOOL_ARGS_CHARS = 4_000
        const val MAX_ATTACHMENTS = 20
        const val MAX_APPROVAL_DETAIL_CHARS = 4_000
        const val MAX_CUSTOM_ANSWER_CHARS = 2_000
        const val DEFAULT_WAIT_TIMEOUT_MS = 120_000L
        const val MIN_WAIT_TIMEOUT_MS = 1_000L
        const val MAX_WAIT_TIMEOUT_MS = 600_000L
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
