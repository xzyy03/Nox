package com.nox.feature.agent.domain.tool.browser

import android.content.Context
import com.nox.R
import com.nox.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import com.nox.feature.agent.domain.tool.AgentTool
import com.nox.feature.agent.domain.tool.ParameterType
import com.nox.feature.agent.domain.tool.ToolCapability
import com.nox.feature.agent.domain.tool.ToolParameter
import com.nox.feature.agent.domain.tool.ToolResult
import com.nox.feature.workspace.domain.FileAccessProvider
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

class BrowserTool @Inject constructor(
    private val browserManager: BrowserManager,
    private val fileAccess: FileAccessProvider,
    @param:ApplicationContext private val appContext: Context
) : AgentTool() {

    private companion object {
        const val TAG = "BrowserTool"
        const val DEFAULT_WAIT_TIMEOUT_MS = 10_000L
        const val DEFAULT_BACKBONE_DEPTH = 15
        const val DEFAULT_SCREENSHOT_DIR = "~/workspace/.nox/browser-screenshots"
        val READ_ONLY_ACTIONS = setOf("getText", "getHtml", "getBackbone", "screenshot", "console", "wait", "listTabs", "capture_status", "capture_list", "capture_detail", "script_list")
    }

    override val name = "browser"
    override val description = "控制内置浏览器执行自动化操作、网络抓包与 JS 脚本注入。" +
        "需查看页面视觉内容时显式调用 action=\"screenshot\"。"
    override val capabilities = setOf(ToolCapability.NETWORK_READ, ToolCapability.NETWORK_WRITE)

    private val actionEnum = listOf(
        "navigate", "evaluate", "click", "fill", "select", "hover", "press",
        "getText", "getHtml", "getBackbone", "screenshot", "console",
        "wait", "scroll", "dialog", "back", "forward", "reload",
        "newTab", "closeTab", "selectTab", "listTabs",
        "capture_start", "capture_stop", "capture_status", "capture_list", "capture_detail", "capture_clear",
        "script_list", "script_add", "script_set_enabled", "script_remove"
    )

    private val actionSchema: Map<String, Any> = mapOf(
        "type" to "string",
        "enum" to actionEnum,
        "description" to "操作类型。网络抓包：capture_start(开抓包,clear可选清空)/capture_stop(关抓包)/capture_status/capture_list(urlContains/limit/onlyXhr过滤)/capture_detail(按captureId看完整报文)/capture_clear；自动脚本：script_list/script_add(name,matchPattern,script)/script_set_enabled(scriptId,enabled)/script_remove(scriptId)；其余：navigate=导航 URL; evaluate=执行 JS; click/fill/hover/press=交互(兼容 React); select=下拉选择; getText/getHtml=提取内容; getBackbone=无障碍树(role/name/ref); screenshot=截图; console=控制台日志; wait=等待条件; scroll=滚动; dialog=处理网页 confirm/prompt（仅面板不可见时使用，面板可见时由用户处理）; back/forward/reload=导航控制; newTab/closeTab/selectTab/listTabs=标签页管理"
    )

    override val parameters = mapOf(
        "action" to ToolParameter("action", ParameterType.STRING, "操作类型，见枚举列表", true),
        "tabId" to ToolParameter("tabId", ParameterType.STRING, "目标标签页 ID（如 tab-1），缺省时作用于当前激活的标签页", false),
        "path" to ToolParameter("path", ParameterType.STRING, "screenshot: 截图保存路径（可选，缺省默认保存在 ~/workspace/.nox/browser-screenshots/）", false),
        "url" to ToolParameter("url", ParameterType.STRING, "navigate/newTab: URL。支持 http(s)；本地文件支持 file:// 或容器路径（~/workspace/…、/etc/…）；无协议头时优先 https，失败回退 http；不像网址的输入则用内置搜索引擎（Bing）搜索", false),
        "script" to ToolParameter("script", ParameterType.STRING, "evaluate: JS 代码（支持 Promise/async）", false),
        "selector" to ToolParameter("selector", ParameterType.STRING,
            "click/fill/hover/getText/getHtml/scroll/wait: 选择器。支持 ref=e22（getBackbone 返回的引用）/ text=登录 / text*=登录 / role=button[name=\"登录\"] / xpath=//a / CSS", false),
        "value" to ToolParameter("value", ParameterType.STRING, "fill/select: 要填入的值或要选中的 option（value 或可见文本）", false),
        "accept" to ToolParameter("accept", ParameterType.BOOLEAN, "dialog: 是否接受对话框（true=确定，false=取消），默认 true", false),
        "text" to ToolParameter("text", ParameterType.STRING, "dialog: prompt 输入内容（accept=true 时生效）", false),
        "level" to ToolParameter("level", ParameterType.STRING, "console: 日志级别过滤（log/warning/error/debug）", false),
        "clear" to ToolParameter("clear", ParameterType.BOOLEAN, "console: 取完后是否清空日志，默认 false", false),
        "key" to ToolParameter("key", ParameterType.STRING,
            "press: 键名（Enter/Escape/Tab/ArrowUp/ArrowDown/ArrowLeft/ArrowRight/Backspace/Delete/空格/普通字符）", false),
        "condition" to ToolParameter("condition", ParameterType.STRING,
            "wait: 等待条件。text=登录(精确匹配) / text*=登录(包含匹配) / selector=#result(CSS存在) / domStable(DOM稳定)", false),
        "timeout" to ToolParameter("timeout", ParameterType.INTEGER, "wait: 超时毫秒，默认 10000", false),
        "maxDepth" to ToolParameter("maxDepth", ParameterType.INTEGER, "getBackbone: 无障碍树最大深度，默认 15", false),
        "urlContains" to ToolParameter("urlContains", ParameterType.STRING, "capture_list: 按 URL 子串过滤抓包记录", false),
        "limit" to ToolParameter("limit", ParameterType.INTEGER, "capture_list: 最多返回条数，默认 50", false),
        "onlyXhr" to ToolParameter("onlyXhr", ParameterType.BOOLEAN, "capture_list: 只列 fetch/XHR 接口请求，默认 false", false),
        "captureId" to ToolParameter("captureId", ParameterType.INTEGER, "capture_detail: 要查看详情的抓包记录 id（capture_list 返回的 id）", false),
        "name" to ToolParameter("name", ParameterType.STRING, "script_add: 自动脚本名称", false),
        "matchPattern" to ToolParameter("matchPattern", ParameterType.STRING, "script_add: URL 匹配子串（如 example.com），* 表示所有页面", false),
        "scriptId" to ToolParameter("scriptId", ParameterType.STRING, "script_set_enabled/script_remove: 自动脚本 id（script_list 返回的 id）", false),
        "enabled" to ToolParameter("enabled", ParameterType.BOOLEAN, "script_set_enabled: 是否启用该脚本（true 开启 / false 关闭）", false)
    )

    override fun toJsonSchema(): Map<String, Any> {
        val intKeys = setOf("timeout", "maxDepth", "limit", "captureId")
        val boolKeys = setOf("accept", "clear", "onlyXhr", "enabled")
        val properties = LinkedHashMap<String, Any>()
        properties["action"] = actionSchema
        for ((key, param) in parameters) {
            if (key == "action") continue
            properties[key] = mapOf(
                "type" to when {
                    key in intKeys -> "integer"
                    key in boolKeys -> "boolean"
                    else -> "string"
                },
                "description" to param.description
            )
        }
        return mapOf("type" to "object", "properties" to properties, "required" to listOf("action"))
    }

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()
        return if (action in READ_ONLY_ACTIONS) setOf(ToolCapability.NETWORK_READ)
        else setOf(ToolCapability.NETWORK_READ, ToolCapability.NETWORK_WRITE)
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return ToolResult.Error("缺少必需参数：action", "MISSING_ACTION")
        val tabId = args["tabId"]?.jsonPrimitive?.contentOrNull?.trim()

        return try {
            executeAction(action, tabId, args)
        } catch (e: TimeoutCancellationException) {
            ToolResult.Error("操作超时：$action", "TIMEOUT")
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            FileLogger.e(TAG, "浏览器操作失败: $action", e)
            ToolResult.Error(e.message ?: "浏览器未初始化", "BROWSER_NOT_READY")
        } catch (e: IllegalArgumentException) {
            ToolResult.Error(e.message ?: "参数错误", "INVALID_ARGUMENT")
        } catch (e: Exception) {
            FileLogger.e(TAG, "浏览器操作异常: $action", e)
            ToolResult.Error("操作失败：${e.message}", "BROWSER_ERROR")
        }
    }

    private suspend fun executeAction(action: String, tabId: String?, args: Map<String, JsonElement>): ToolResult {
        return when (action) {
            "newTab" -> {
                val url = args["url"]?.jsonPrimitive?.contentOrNull
                FileLogger.i(TAG, "newTab: url=$url")
                val newId = browserManager.newTab(url)
                buildOk(action, mapOf(
                    "tabId" to JsonPrimitive(newId),
                    "url" to JsonPrimitive(browserManager.getUrl(newId)),
                    "title" to JsonPrimitive(browserManager.getTitle(newId))
                ), tabId = newId)
            }

            "closeTab" -> {
                val targetTabId = tabId ?: browserManager.getActiveTabId()
                FileLogger.i(TAG, "closeTab: targetTabId=$targetTabId")
                val closed = browserManager.closeTab(targetTabId)
                val remainingTabs = browserManager.listTabs().map { JsonPrimitive(it.id) }
                buildOk(action, mapOf(
                    "closedTabId" to JsonPrimitive(targetTabId),
                    "success" to JsonPrimitive(closed),
                    "activeTabId" to JsonPrimitive(browserManager.getActiveTabId()),
                    "tabs" to JsonArray(remainingTabs)
                ))
            }

            "selectTab" -> {
                val targetTabId = tabId
                    ?: return ToolResult.Error("selectTab 缺少必需参数：tabId", "MISSING_TAB_ID")
                FileLogger.i(TAG, "selectTab: targetTabId=$targetTabId")
                val selected = browserManager.selectTab(targetTabId)
                buildOk(action, mapOf(
                    "activeTabId" to JsonPrimitive(targetTabId),
                    "success" to JsonPrimitive(selected),
                    "url" to JsonPrimitive(browserManager.getUrl(targetTabId)),
                    "title" to JsonPrimitive(browserManager.getTitle(targetTabId))
                ), tabId = targetTabId)
            }

            "listTabs" -> {
                FileLogger.i(TAG, "listTabs")
                val tabs = browserManager.listTabs().map { tab ->
                    JsonObject(mapOf(
                        "id" to JsonPrimitive(tab.id),
                        "url" to JsonPrimitive(tab.url),
                        "title" to JsonPrimitive(tab.title),
                        "loading" to JsonPrimitive(tab.loading),
                        "active" to JsonPrimitive(tab.id == browserManager.getActiveTabId())
                    ))
                }
                buildOk(action, mapOf(
                    "tabs" to JsonArray(tabs),
                    "activeTabId" to JsonPrimitive(browserManager.getActiveTabId())
                ))
            }

            "navigate" -> {
                val url = args["url"]?.jsonPrimitive?.contentOrNull
                    ?: return ToolResult.Error("navigate 缺少必需参数：url", "MISSING_URL")
                FileLogger.i(TAG, "navigate: $url (tabId=$tabId)")
                val finalUrl = browserManager.navigate(url, tabId)
                val targetTabId = tabId ?: browserManager.getActiveTabId()
                buildOk(action, mapOf(
                    "requestedUrl" to JsonPrimitive(url),
                    "finalUrl" to JsonPrimitive(finalUrl),
                    "title" to JsonPrimitive(browserManager.getTitle(targetTabId))
                ), tabId = targetTabId)
            }

            "evaluate" -> {
                val script = args["script"]?.jsonPrimitive?.contentOrNull
                    ?: return ToolResult.Error("evaluate 缺少必需参数：script", "MISSING_SCRIPT")
                FileLogger.i(TAG, "evaluate: ${script.take(100)} (tabId=$tabId)")
                val result = browserManager.evaluateJavaScript(script, tabId)
                val value = browserManager.parseEvalResult(result)
                buildOk(action, mapOf("value" to value), tabId = tabId)
            }

            "click" -> {
                val selector = args["selector"]?.jsonPrimitive?.contentOrNull
                    ?: return ToolResult.Error("click 缺少必需参数：selector", "MISSING_SELECTOR")
                FileLogger.i(TAG, "click: $selector (tabId=$tabId)")
                val json = browserManager.clickElement(selector, tabId)
                buildFromJson(action, json, tabId)
            }

            "fill" -> {
                val selector = args["selector"]?.jsonPrimitive?.contentOrNull
                    ?: return ToolResult.Error("fill 缺少必需参数：selector", "MISSING_SELECTOR")
                val value = args["value"]?.jsonPrimitive?.contentOrNull
                    ?: return ToolResult.Error("fill 缺少必需参数：value", "MISSING_VALUE")
                FileLogger.i(TAG, "fill: $selector (tabId=$tabId)")
                val json = browserManager.fillElement(selector, value, tabId)
                buildFromJson(action, json, tabId)
            }

            "hover" -> {
                val selector = args["selector"]?.jsonPrimitive?.contentOrNull
                    ?: return ToolResult.Error("hover 缺少必需参数：selector", "MISSING_SELECTOR")
                FileLogger.i(TAG, "hover: $selector (tabId=$tabId)")
                val json = browserManager.hoverElement(selector, tabId)
                buildFromJson(action, json, tabId)
            }

            "press" -> {
                val key = args["key"]?.jsonPrimitive?.contentOrNull
                    ?: return ToolResult.Error("press 缺少必需参数：key", "MISSING_KEY")
                FileLogger.i(TAG, "press: $key (tabId=$tabId)")
                browserManager.pressKey(key, tabId)
                buildOk(action, mapOf("key" to JsonPrimitive(key)), tabId = tabId)
            }

            "getText" -> {
                val selector = args["selector"]?.jsonPrimitive?.contentOrNull
                val text = browserManager.getText(selector, tabId)
                val truncated = text.take(50_000)
                val resultText = if (text.length > 50_000) "$truncated\n\n[内容超长，已截断]" else truncated
                buildOk(action, mapOf(
                    "text" to JsonPrimitive(resultText),
                    "selector" to JsonPrimitive(selector ?: "body")
                ), tabId = tabId)
            }

            "getHtml" -> {
                val selector = args["selector"]?.jsonPrimitive?.contentOrNull
                val html = browserManager.getHtml(selector, tabId)
                buildOk(action, mapOf(
                    "html" to JsonPrimitive(html),
                    "selector" to JsonPrimitive(selector ?: "document")
                ), tabId = tabId)
            }

            "getBackbone" -> {
                val maxDepth = args["maxDepth"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: DEFAULT_BACKBONE_DEPTH
                FileLogger.i(TAG, "getBackbone: depth=$maxDepth (tabId=$tabId)")
                val tree = browserManager.getBackbone(maxDepth, tabId)
                buildOk(action, mapOf(
                    "tree" to browserManager.parseEvalResult(tree),
                    "maxDepth" to JsonPrimitive(maxDepth)
                ), tabId = tabId)
            }

            "screenshot" -> {
                FileLogger.i(TAG, "screenshot (tabId=$tabId)")
                val image = browserManager.screenshot(tabId)
                if (image != null) {
                    val resolvedTabId = tabId ?: browserManager.getActiveTabId()
                    val timestamp = System.currentTimeMillis()
                    val customPath = args["path"]?.jsonPrimitive?.contentOrNull?.trim()
                    val savePath = if (!customPath.isNullOrEmpty()) customPath else "$DEFAULT_SCREENSHOT_DIR/screenshot_${timestamp}_$resolvedTabId.jpg"

                    try {
                        val bytes = Base64.decode(image.base64Data, Base64.DEFAULT)
                        fileAccess.writeBytes(savePath, bytes, overwrite = true)
                    } catch (e: Exception) {
                        FileLogger.e(TAG, "保存截图到文件失败: $savePath", e)
                    }

                    val viewport = browserManager.getViewportInfo(tabId)
                    val data = buildData(action, mapOf(
                        "status" to JsonPrimitive("captured"),
                        "filePath" to JsonPrimitive(savePath),
                        "viewport" to (browserManager.parseEvalResult(viewport))
                    ), tabId = tabId)
                    ToolResult.Success(data, images = listOf(image.copy(path = savePath)))
                } else {
                    buildError(action, appContext.getString(R.string.tool_browser_screenshot_failed), "SCREENSHOT_FAILED", tabId = tabId)
                }
            }

            "wait" -> {
                val condition = args["condition"]?.jsonPrimitive?.contentOrNull
                    ?: return ToolResult.Error("wait 缺少必需参数：condition", "MISSING_CONDITION")
                val timeout = args["timeout"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: DEFAULT_WAIT_TIMEOUT_MS
                FileLogger.i(TAG, "wait: $condition, timeout=$timeout (tabId=$tabId)")
                val met = try {
                    browserManager.wait(condition, timeout, tabId)
                } catch (e: TimeoutCancellationException) { false }
                buildOk(action, mapOf(
                    "condition" to JsonPrimitive(condition),
                    "met" to JsonPrimitive(met),
                    "message" to JsonPrimitive(appContext.getString(if (met) R.string.tool_browser_condition_met else R.string.tool_browser_wait_timeout))
                ), tabId = tabId)
            }

            "select" -> {
                val selector = args["selector"]?.jsonPrimitive?.contentOrNull
                    ?: return ToolResult.Error("select 缺少必需参数：selector", "MISSING_SELECTOR")
                val value = args["value"]?.jsonPrimitive?.contentOrNull
                    ?: return ToolResult.Error("select 缺少必需参数：value", "MISSING_VALUE")
                FileLogger.i(TAG, "select: $selector -> $value (tabId=$tabId)")
                val json = browserManager.selectOption(selector, value, tabId)
                buildFromJson(action, json, tabId)
            }

            "dialog" -> {
                val accept = args["accept"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
                val text = args["text"]?.jsonPrimitive?.contentOrNull
                FileLogger.i(TAG, "dialog: accept=$accept (tabId=$tabId)")
                val detail = browserManager.parseEvalResult(browserManager.resolveDialog(accept, text, tabId))
                buildOk(action, mapOf("result" to detail), tabId = tabId)
            }

            "console" -> {
                val level = args["level"]?.jsonPrimitive?.contentOrNull
                val clear = args["clear"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
                FileLogger.i(TAG, "console: level=$level, clear=$clear (tabId=$tabId)")
                val json = browserManager.getConsoleLogs(level, clear, tabId)
                buildOk(action, mapOf("logs" to browserManager.parseEvalResult(json)), tabId = tabId)
            }

            "scroll" -> {
                val selector = args["selector"]?.jsonPrimitive?.contentOrNull
                val x = args["x"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                val y = args["y"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                FileLogger.i(TAG, "scroll: selector=$selector, x=$x, y=$y (tabId=$tabId)")
                val json = browserManager.scroll(selector, x, y, tabId)
                buildFromJson(action, json, tabId)
            }

            "back" -> {
                val success = browserManager.goBack(tabId)
                buildResult(success, action, mapOf(
                    "success" to JsonPrimitive(success),
                    "message" to JsonPrimitive(if (success) "已后退" else "无法后退：无历史记录或导航未生效")
                ), tabId = tabId)
            }

            "forward" -> {
                val success = browserManager.goForward(tabId)
                buildResult(success, action, mapOf(
                    "success" to JsonPrimitive(success),
                    "message" to JsonPrimitive(if (success) "已前进" else "无法前进：无历史记录或导航未生效")
                ), tabId = tabId)
            }

            "reload" -> {
                val url = browserManager.reload(tabId)
                val targetTabId = tabId ?: browserManager.getActiveTabId()
                buildOk(action, mapOf(
                    "url" to JsonPrimitive(url),
                    "title" to JsonPrimitive(browserManager.getTitle(targetTabId))
                ), tabId = targetTabId)
            }

            "capture_start" -> {
                val clear = args["clear"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
                if (clear) browserManager.devTools.clearCaptures()
                browserManager.setCaptureEnabled(true)
                buildOk(action, mapOf(
                    "captureEnabled" to JsonPrimitive(true),
                    "hint" to JsonPrimitive("抓包已开启。可调用 browser(navigate=...) 打开目标网站或触发页面操作，再用 capture_list 读取抓到的接口请求。")
                ))
            }

            "capture_stop" -> {
                browserManager.setCaptureEnabled(false)
                buildOk(action, mapOf(
                    "captureEnabled" to JsonPrimitive(false),
                    "savedCount" to JsonPrimitive(browserManager.devTools.captures.value.size)
                ))
            }

            "capture_status" -> {
                val enabled = browserManager.devTools.captureEnabled.value
                buildOk(action, mapOf(
                    "captureEnabled" to JsonPrimitive(enabled),
                    "totalCaptures" to JsonPrimitive(browserManager.devTools.captures.value.size)
                ))
            }

            "capture_list" -> {
                val urlFilter = args["urlContains"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val limit = (args["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 50).coerceIn(1, 200)
                val onlyXhr = args["onlyXhr"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
                val list = browserManager.devTools.captures.value.asReversed().filter { e ->
                    (!onlyXhr || e.kind == "xhr" || e.kind == "fetch") &&
                        (urlFilter.isEmpty() || e.url.contains(urlFilter, ignoreCase = true))
                }.take(limit)
                buildOk(action, mapOf(
                    "total" to JsonPrimitive(list.size),
                    "captureEnabled" to JsonPrimitive(browserManager.devTools.captureEnabled.value),
                    "items" to JsonArray(list.map { e ->
                        JsonObject(mapOf(
                            "id" to JsonPrimitive(e.id),
                            "method" to JsonPrimitive(e.method),
                            "status" to JsonPrimitive(e.statusCode),
                            "kind" to JsonPrimitive(e.kind),
                            "durationMs" to JsonPrimitive(e.durationMs),
                            "url" to JsonPrimitive(e.url),
                            "hasResponseBody" to JsonPrimitive(e.responseBody.isNotBlank())
                        ))
                    })
                ))
            }

            "capture_detail" -> {
                val cid = args["captureId"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    ?: return@executeAction ToolResult.Error("capture_detail 需要提供 captureId", "MISSING_CAPTURE_ID")
                val e = browserManager.devTools.captures.value.firstOrNull { it.id == cid }
                    ?: return@executeAction ToolResult.Error("找不到 id=$cid 的抓包记录，请先用 capture_list 查询", "CAPTURE_NOT_FOUND")
                buildOk(action, mapOf(
                    "id" to JsonPrimitive(e.id),
                    "method" to JsonPrimitive(e.method),
                    "status" to JsonPrimitive(e.statusCode),
                    "url" to JsonPrimitive(e.url),
                    "durationMs" to JsonPrimitive(e.durationMs),
                    "requestHeaders" to JsonPrimitive(e.requestHeaders.take(4000)),
                    "requestBody" to JsonPrimitive(e.requestBody.take(20000)),
                    "responseHeaders" to JsonPrimitive(e.responseHeaders.take(6000)),
                    "responseBody" to JsonPrimitive(e.responseBody.take(30000))
                ))
            }

            "capture_clear" -> {
                browserManager.devTools.clearCaptures()
                buildOk(action, mapOf("cleared" to JsonPrimitive(true)))

            }

            "script_list" -> {
                val list = browserManager.devTools.scripts.value
                buildOk(action, mapOf(
                    "count" to JsonPrimitive(list.size),
                    "scripts" to JsonArray(list.map { sc ->
                        JsonObject(mapOf(
                            "id" to JsonPrimitive(sc.id),
                            "name" to JsonPrimitive(sc.name),
                            "matchPattern" to JsonPrimitive(sc.matchPattern),
                            "enabled" to JsonPrimitive(sc.enabled),
                            "code" to JsonPrimitive(sc.code)
                        ))
                    })
                ))
            }

            "script_add" -> {
                val code = args["script"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (code.isBlank()) return@executeAction ToolResult.Error("script_add 需要提供 script（JS 代码）", "MISSING_SCRIPT")
                val item = com.nox.feature.browser.presentation.BrowserScriptItem(
                    id = "s${System.currentTimeMillis()}",
                    name = args["name"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null } ?: "AI 脚本",
                    matchPattern = args["matchPattern"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { "*" } ?: "*",
                    code = code,
                    enabled = true
                )
                browserManager.devTools.upsertScript(item)
                browserManager.refreshScriptsToTabs()
                // 同时立即在当前页面执行一次（先打防重标记，避免 onPageFinished 兜底再跑一遍）
                browserManager.evaluateJavaScript(browserManager.devTools.autoScriptDedupMarkerScript())
                val execResult = browserManager.executeUserScript(code)
                buildOk(action, mapOf(
                    "scriptId" to JsonPrimitive(item.id),
                    "enabled" to JsonPrimitive(true),
                    "ranOnCurrentPage" to JsonPrimitive(true),
                    "result" to JsonPrimitive(execResult.take(4000)),
                    "hint" to JsonPrimitive("脚本已保存并开启自动注入（下次打开匹配页面自动执行），并已在本页执行了一次。关闭用 script_set_enabled(scriptId, enabled=false)。")
                ))
            }

            "script_set_enabled" -> {
                val sid = args["scriptId"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: return@executeAction ToolResult.Error("script_set_enabled 需要提供 scriptId", "MISSING_SCRIPT_ID")
                val target = browserManager.devTools.scripts.value.firstOrNull { it.id == sid }
                    ?: return@executeAction ToolResult.Error("找不到 id=$sid 的脚本，请先用 script_list 查询", "SCRIPT_NOT_FOUND")
                val enabled = args["enabled"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: !target.enabled
                if (enabled != target.enabled) browserManager.devTools.toggleScript(sid)
                browserManager.refreshScriptsToTabs()
                buildOk(action, mapOf(
                    "scriptId" to JsonPrimitive(sid),
                    "enabled" to JsonPrimitive(enabled),
                    "note" to JsonPrimitive(if (!enabled) "已停止后续自动注入（已注入到当前 DOM 的改动可能需要刷新页面才能完全还原）" else "已开启自动注入")
                ))
            }

            "script_remove" -> {
                val sid = args["scriptId"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: return@executeAction ToolResult.Error("script_remove 需要提供 scriptId", "MISSING_SCRIPT_ID")
                browserManager.devTools.deleteScript(sid)
                browserManager.refreshScriptsToTabs()
                buildOk(action, mapOf("scriptId" to JsonPrimitive(sid), "removed" to JsonPrimitive(true)))
            }

            else -> ToolResult.Error("未知的 action：$action", "UNKNOWN_ACTION")
        }
    }

    /** 统一响应封装；存在挂起的 confirm/prompt 时附加 pendingDialog 提示 AI 处理。 */
    private suspend fun envelope(ok: Boolean, action: String, detail: JsonElement, tabId: String? = null): JsonObject {
        val resolvedTabId = tabId ?: browserManager.getActiveTabId()
        val fields = LinkedHashMap<String, JsonElement>()
        fields["ok"] = JsonPrimitive(ok)
        fields["action"] = JsonPrimitive(action)
        fields["tabId"] = JsonPrimitive(resolvedTabId)
        fields["url"] = JsonPrimitive(browserManager.getUrl(resolvedTabId))
        fields["title"] = JsonPrimitive(browserManager.getTitle(resolvedTabId))
        fields["detail"] = detail
        fields["error"] = JsonNull
        browserManager.pendingDialogInfo(resolvedTabId)?.let { d ->
            fields["pendingDialog"] = JsonObject(mapOf(
                "type" to JsonPrimitive(d.type),
                "message" to JsonPrimitive(d.message)
            ))
        }
        return JsonObject(fields)
    }

    private suspend fun buildResult(ok: Boolean, action: String, detail: Map<String, JsonElement>, tabId: String? = null): ToolResult {
        return ToolResult.Success(envelope(ok, action, JsonObject(detail), tabId))
    }

    private suspend fun buildData(action: String, detail: Map<String, JsonElement>, tabId: String? = null): JsonObject {
        return envelope(true, action, JsonObject(detail), tabId)
    }

    private suspend fun buildOk(action: String, detail: Map<String, JsonElement>, tabId: String? = null): ToolResult {
        return ToolResult.Success(buildData(action, detail, tabId))
    }

    private suspend fun buildFromJson(action: String, jsonStr: String, tabId: String? = null): ToolResult {
        val detail = browserManager.parseEvalResult(jsonStr)
        val ok = (detail as? JsonObject)?.get("matched")?.jsonPrimitive?.contentOrNull != "false"
        return ToolResult.Success(envelope(ok, action, detail, tabId))
    }

    private suspend fun buildError(action: String, message: String, code: String, tabId: String? = null): ToolResult {
        val resolvedTabId = tabId ?: browserManager.getActiveTabId()
        return ToolResult.Success(JsonObject(mapOf(
            "ok" to JsonPrimitive(false),
            "action" to JsonPrimitive(action),
            "tabId" to JsonPrimitive(resolvedTabId),
            "url" to JsonPrimitive(browserManager.getUrl(resolvedTabId)),
            "title" to JsonPrimitive(browserManager.getTitle(resolvedTabId)),
            "detail" to JsonObject(emptyMap()),
            "error" to JsonObject(mapOf(
                "code" to JsonPrimitive(code),
                "message" to JsonPrimitive(message)
            ))
        )))
    }
}
