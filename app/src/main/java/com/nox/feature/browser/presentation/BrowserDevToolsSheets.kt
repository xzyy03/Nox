package com.nox.feature.browser.presentation

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nox.R
import com.nox.core.theme.Radius
import com.nox.core.theme.Spacing
import com.nox.core.theme.semanticColors
import com.nox.core.ui.AppTextField
import com.nox.core.ui.dialogTextFieldColors
import com.nox.feature.agent.domain.tool.browser.BrowserManager
import compose.icons.FeatherIcons
import compose.icons.feathericons.CheckCircle
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Code
import compose.icons.feathericons.Trash2
import compose.icons.feathericons.XCircle
import kotlinx.coroutines.launch
import java.io.File

/** 网络抓包面板：开关、过滤、搜索、详情查看、导出分享。 */
@androidx.compose.material3.ExperimentalMaterial3Api
@Composable
fun BrowserNetworkCaptureSheet(
    browserManager: BrowserManager,
    sheetState: SheetState,
    onDismiss: () -> Unit
) {
    val devTools = browserManager.devTools
    val enabled by devTools.captureEnabled.collectAsStateWithLifecycle()
    val allCaptures by devTools.captures.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var filter by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<NetworkCaptureEntry?>(null) }

    val filtered = remember(allCaptures, filter, query) {
        allCaptures.asReversed().filter { e ->
            val kindMatch = when (filter) {
                "xhr" -> e.kind == "xhr" || e.kind == "fetch"
                "doc" -> e.kind == "document"
                "static" -> e.kind in listOf("script", "stylesheet", "image", "font")
                else -> true
            }
            kindMatch && (query.isBlank() || e.url.contains(query, ignoreCase = true))
        }
    }

    com.nox.core.ui.AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.semanticColors.pageBackground
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg).padding(bottom = Spacing.xl)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "网络抓包（${allCaptures.size}）",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Text(text = if (enabled) "抓包中" else "已暂停", color = if (enabled) MaterialTheme.semanticColors.success else MaterialTheme.semanticColors.subtleText)
                Spacer(modifier = Modifier.width(Spacing.sm))
                androidx.compose.material3.Switch(
                    checked = enabled,
                    onCheckedChange = { on -> scope.launch { browserManager.setCaptureEnabled(on) } }
                )
            }

            // 过滤标签 + 操作按钮
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("all" to "全部", "xhr" to "接口(XHR)", "doc" to "网页", "static" to "静态资源").forEach { (key, label) ->
                    val active = filter == key
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.semanticColors.capsuleSurface,
                        modifier = Modifier.clickable { filter = key }
                    ) {
                        Text(
                            text = label,
                            color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(Spacing.sm))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                AppTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "按 URL 关键字过滤",
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { devTools.clearCaptures() }) { Text("清空") }
                TextButton(
                    onClick = {
                        val json = devTools.exportCapturesJson()
                        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
                        val file = File(dir, "capture-${System.currentTimeMillis()}.json")
                        file.writeText(json)
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                        val send = android.content.Intent(android.content.Intent.ACTION_SEND)
                            .setType("application/json")
                            .putExtra(android.content.Intent.EXTRA_STREAM, uri)
                            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        runCatching {
                            context.startActivity(android.content.Intent.createChooser(send, "导出抓包记录"))
                        }.onFailure {
                            Toast.makeText(context, "导出失败：${it.message}", Toast.LENGTH_SHORT).show()
                        }
                    },
                    enabled = allCaptures.isNotEmpty()
                ) { Text("导出") }
            }

            if (!enabled && allCaptures.isEmpty()) {
                Text(
                    text = "开启右上角「抓包中」开关后开始记录请求（含 fetch / XHR 请求体与响应体）。开关打开时已在运行的页面会自动生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.semanticColors.subtleText,
                    modifier = Modifier.padding(vertical = Spacing.md)
                )
            }

            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp).padding(top = Spacing.sm)
            ) {
                items(filtered, key = { it.id }) { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Radius.sm))
                            .clickable { selected = item }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = item.method,
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.width(48.dp)
                        )
                        Text(
                            text = when (item.statusCode) {
                                -1 -> "…"
                                0 -> "ERR"
                                else -> item.statusCode.toString()
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = when {
                                item.statusCode in 200..299 -> MaterialTheme.semanticColors.success
                                item.statusCode >= 400 || item.statusCode == 0 -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.semanticColors.subtleText
                            },
                            modifier = Modifier.width(42.dp)
                        )
                        Text(
                            text = item.url.substringAfter("://").let { if (it.isBlank()) item.url else it },
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "${item.durationMs}ms",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.semanticColors.subtleText
                        )
                        androidx.compose.material3.Icon(
                            FeatherIcons.ChevronRight,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.semanticColors.subtleText
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.semanticColors.capsuleSurface)
                }
            }
        }
    }

    selected?.let { item ->
        CaptureDetailDialog(entry = item, onDismiss = { selected = null })
    }
}

@Composable
private fun CaptureDetailDialog(entry: NetworkCaptureEntry, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    fun copy(label: String, text: String) {
        clipboard.setText(AnnotatedString(text))
        Toast.makeText(context, "$label 已复制", Toast.LENGTH_SHORT).show()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text("${entry.method} · ${if (entry.statusCode >= 0) entry.statusCode else "进行中"}", fontWeight = FontWeight.SemiBold)
                Text(entry.url, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Text("耗时 ${entry.durationMs} ms · 类型 ${entry.kind}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.semanticColors.subtleText)

                DetailBlock("请求头", entry.requestHeaders.ifBlank { "(未捕获)" }) { copy("请求头", entry.requestHeaders) }
                DetailBlock("请求体", entry.requestBody.ifBlank { "(无)" }) { copy("请求体", entry.requestBody) }
                DetailBlock("响应头", entry.responseHeaders.ifBlank { "(原生拦截记录不含响应头，开启抓包后的 fetch/XHR 请求会自动补全)" }) { copy("响应头", entry.responseHeaders) }
                DetailBlock("响应体", entry.responseBody.ifBlank { "(无 / 图片等非文本资源 / 尚未完成)" }) { copy("响应体", entry.responseBody) }
            }
        },
        confirmButton = {
            TextButton(onClick = { copy("完整 URL", entry.url) }) { Text("复制 URL") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}

@Composable
private fun DetailBlock(title: String, content: String, onCopy: () -> Unit) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            TextButton(onClick = onCopy) { Text("复制", style = MaterialTheme.typography.labelSmall) }
        }
        Surface(
            shape = RoundedCornerShape(Radius.sm),
            color = MaterialTheme.semanticColors.capsuleSurface,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = content,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                maxLines = 20,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(Spacing.sm)
            )
        }
    }
}

/** JS 脚本管理面板：立即运行一段代码 + 按 URL 自动注入脚本列表。 */
@androidx.compose.material3.ExperimentalMaterial3Api
@Composable
fun BrowserScriptsSheet(
    browserManager: BrowserManager,
    sheetState: SheetState,
    onDismiss: () -> Unit
) {
    val devTools = browserManager.devTools
    val scripts by devTools.scripts.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var editing by remember { mutableStateOf<BrowserScriptItem?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var showRunNow by remember { mutableStateOf(false) }
    var runResult by remember { mutableStateOf<String?>(null) }

    com.nox.core.ui.AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.semanticColors.pageBackground
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg).padding(bottom = Spacing.xl)) {
            Text("JS 脚本注入", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(modifier = Modifier.height(Spacing.sm))
            Text(
                text = "可在当前页面立即执行一段 JS，或保存「自动脚本」：匹配 URL 的页面每次加载时自动在页面脚本前注入执行（适合去广告、改样式、hook 页面接口）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.semanticColors.subtleText
            )
            Spacer(modifier = Modifier.height(Spacing.md))

            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                OutlinedButton(onClick = { showRunNow = true }, modifier = Modifier.weight(1f)) {
                    Text("立即执行 JS")
                }
                Button(onClick = { editing = null; showAddDialog = true }, modifier = Modifier.weight(1f)) {
                    Text("新建自动脚本")
                }
            }

            Spacer(modifier = Modifier.height(Spacing.md))

            if (scripts.isEmpty()) {
                Text("暂无自动脚本", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.semanticColors.subtleText, modifier = Modifier.padding(vertical = Spacing.md))
            } else {
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp)) {
                    items(scripts, key = { it.id }) { item ->
                        Surface(
                            shape = RoundedCornerShape(Radius.md),
                            color = MaterialTheme.semanticColors.cardSurface,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        ) {
                            Row(
                                modifier = Modifier.clickable { editing = item; showAddDialog = true }.padding(Spacing.md),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.name.ifBlank { "未命名脚本" }, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("匹配：${item.matchPattern}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.semanticColors.subtleText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                androidx.compose.material3.Switch(
                                    checked = item.enabled,
                                    onCheckedChange = {
                                        devTools.toggleScript(item.id)
                                        scope.launch { browserManager.refreshScriptsToTabs() }
                                    }
                                )
                                TextButton(onClick = {
                                    devTools.deleteScript(item.id)
                                    scope.launch { browserManager.refreshScriptsToTabs() }
                                }) { Text("删", color = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showRunNow) {
        RunJsDialog(
            initialCode = "",
            resultText = runResult,
            onDismiss = { showRunNow = false; runResult = null },
            onRun = { code ->
                runResult = "执行中…"
                scope.launch {
                    runResult = browserManager.executeUserScript(code)
                }
            }
        )
    }

    if (showAddDialog) {
        ScriptEditDialog(
            initial = editing,
            onDismiss = { showAddDialog = false; editing = null },
            onSave = { item ->
                devTools.upsertScript(item)
                scope.launch { browserManager.refreshScriptsToTabs() }
                showAddDialog = false
                editing = null
            }
        )
    }
}


@Composable
private fun RunJsDialog(
    initialCode: String,
    resultText: String?,
    onDismiss: () -> Unit,
    onRun: (String) -> Unit
) {
    var code by remember { mutableStateOf(initialCode) }
    var running by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("在当前页面执行 JS") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                AppTextField(
                    value = code,
                    onValueChange = { code = it },
                    placeholder = "示例：\ndocument.title\n或\nreturn document.querySelectorAll('img').length",
                    singleLine = false,
                    minLines = 5,
                    maxLines = 12,
                    modifier = Modifier.fillMaxWidth()
                )
                if (resultText != null) {
                    Surface(
                        shape = RoundedCornerShape(Radius.sm),
                        color = MaterialTheme.semanticColors.capsuleSurface,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "结果：$resultText",
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(Spacing.sm).verticalScroll(rememberScrollState()).heightIn(max = 160.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onRun(code); running = false }) { Text("运行") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}

@Composable
private fun ScriptEditDialog(
    initial: BrowserScriptItem?,
    onDismiss: () -> Unit,
    onSave: (BrowserScriptItem) -> Unit
) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var pattern by remember { mutableStateOf(initial?.matchPattern ?: "*") }
    var code by remember { mutableStateOf(initial?.code.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新建自动脚本" else "编辑自动脚本") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                AppTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = "脚本名称",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                AppTextField(
                    value = pattern,
                    onValueChange = { pattern = it },
                    label = "匹配规则（URL 包含子串，* 为全部）",
                    placeholder = "* 或 example.com",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                AppTextField(
                    value = code,
                    onValueChange = { code = it },
                    label = "JS 代码",
                    placeholder = "alert('hello')",
                    singleLine = false,
                    minLines = 6,
                    maxLines = 14,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("提示：自动脚本会在页面脚本前注入，并拦截跨刷新重复执行（每个页面地址执行一次）。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.semanticColors.subtleText)
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (code.isNotBlank()) {
                        onSave(
                            BrowserScriptItem(
                                id = initial?.id ?: "s${System.currentTimeMillis()}",
                                name = name.ifBlank { "未命名脚本" },
                                matchPattern = pattern.ifBlank { "*" },
                                code = code,
                                enabled = initial?.enabled ?: true
                            )
                        )
                    }
                },
                enabled = code.isNotBlank()
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
