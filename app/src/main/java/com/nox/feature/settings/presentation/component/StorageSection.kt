package com.nox.feature.settings.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nox.R
import com.nox.core.theme.Radius
import com.nox.core.theme.Spacing
import com.nox.core.theme.StorageUsagePalette
import com.nox.core.theme.semanticColors
import com.nox.core.ui.ChevronRotationStyle
import com.nox.core.ui.ExpandableChevronIcon
import com.nox.feature.settings.domain.model.CleanupKind
import com.nox.feature.settings.domain.model.StorageCategory
import com.nox.feature.settings.domain.model.StorageDetail
import com.nox.feature.settings.domain.model.StorageEntry
import com.nox.feature.settings.domain.model.formatStorageSize
import com.nox.feature.settings.presentation.StorageUiState
import com.nox.feature.settings.presentation.StorageViewModel

/** 分类色点缩进宽度：色点 10dp + 与标题的间距，明细行据此与标题左对齐。 */
private val DetailIndent = 10.dp + Spacing.md
private val SelectionWidth = 44.dp

/** 「前往管理」跳转目标。 */
internal enum class StorageManageTarget {
    SessionManagement,
    Container,
    ContainerDownloads
}

/** 连接 [StorageViewModel] 与 [StorageSection]：state 收集下沉到这里，统计逐项到达时只重组本页。 */
@Composable
internal fun StorageSectionHost(
    viewModel: StorageViewModel,
    onOpenManageTarget: (StorageManageTarget) -> Unit = {}
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    StorageSection(
        state = state,
        onToggleExpand = viewModel::toggleExpanded,
        onToggleCleanup = viewModel::toggleCleanup,
        onToggleSafeCleanup = viewModel::toggleSafeCleanup,
        onClean = viewModel::clean,
        onOpenManageTarget = onOpenManageTarget
    )
}

/**
 * 存储空间页：总览、分类明细与选中项清理。
 *
 * 统计逐项到达（大目录慢），未算出的分类显示「统计中…」而不是「—」，扫出来是 0 才显示 0 B。
 */
@Composable
internal fun StorageSection(
    state: StorageUiState,
    onToggleExpand: (StorageCategory) -> Unit,
    onToggleCleanup: (CleanupKind) -> Unit,
    onToggleSafeCleanup: () -> Unit,
    onClean: (List<CleanupKind>) -> Unit,
    onOpenManageTarget: (StorageManageTarget) -> Unit
) {
    var pendingCleanup by remember { mutableStateOf<List<CleanupKind>?>(null) }
    var manageDialogCategory by remember { mutableStateOf<StorageCategory?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Spacer(Modifier.height(Spacing.sm))
            OverviewCard(state)

            SettingsGroupHeader(text = stringResource(R.string.storage_section_breakdown))
            SettingsGroup {
                StorageCategory.entries.forEachIndexed { index, category ->
                    if (index > 0) SettingsDivider()
                    val entry = state.entries[category]
                    val details = entry?.details.orEmpty()
                    val categoryCleanup = entry?.categoryCleanup
                    CategoryRow(
                        category = category,
                        entry = entry,
                        expanded = category in state.expanded,
                        onToggle = {
                            if (details.isNotEmpty()) {
                                onToggleExpand(category)
                            } else {
                                manageDialogCategory = category
                            }
                        },
                        onInfo = { manageDialogCategory = category },
                        cleanupKind = categoryCleanup,
                        cleanableBytes = entry?.categoryCleanableBytes ?: 0L,
                        expandable = details.isNotEmpty(),
                        selected = categoryCleanup != null && categoryCleanup in state.selectedCleanup,
                        cleaning = state.cleaning,
                        onSelect = { categoryCleanup?.let(onToggleCleanup) }
                    )
                    if (category in state.expanded) {
                        details.forEach { detail ->
                            DetailRow(
                                detail = detail,
                                selected = detail.cleanupKind != null && detail.cleanupKind in state.selectedCleanup,
                                cleaning = state.cleaning,
                                onSelect = { detail.cleanupKind?.let(onToggleCleanup) }
                            )
                        }
                    }
                }
            }
            FootNote(stringResource(R.string.storage_breakdown_note))

            // 安全清理（缓存 + 日志）快捷全选：一键勾上最安全、会自动重建的两项
            val safeKinds = state.safeCleanupKinds
            if (safeKinds.isNotEmpty()) {
                val allSafeSelected = safeKinds.all { it in state.selectedCleanup }
                TextButton(
                    onClick = onToggleSafeCleanup,
                    enabled = !state.cleaning,
                    modifier = Modifier.padding(start = Spacing.xs)
                ) {
                    Text(
                        text = stringResource(
                            if (allSafeSelected) R.string.storage_safe_deselect else R.string.storage_safe_select
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            state.freedBytes?.let { freed ->
                FootNote(stringResource(R.string.storage_freed, formatStorageSize(freed)))
            }
        }

        Surface(color = MaterialTheme.semanticColors.pageBackground) {
            Button(
                onClick = {
                    pendingCleanup = CleanupKind.entries.filter {
                        it in state.selectedCleanup && (state.cleanableSizes[it] ?: 0L) > 0L
                    }
                },
                enabled = state.selectedBytes > 0L && !state.cleaning,
                modifier = Modifier.fillMaxWidth().padding(Spacing.lg),
                shape = RoundedCornerShape(Radius.lg)
            ) {
                if (state.cleaning) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Text(stringResource(R.string.storage_clean_selected, formatStorageSize(state.selectedBytes)))
                }
            }
        }
    }

    pendingCleanup?.let { kinds ->
        AlertDialog(
            onDismissRequest = { pendingCleanup = null },
            title = { Text(stringResource(R.string.storage_clean_confirm_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Spacing.md)
                ) {
                    Text(stringResource(
                        R.string.storage_clean_confirm_selected,
                        formatStorageSize(kinds.sumOf { state.cleanableSizes[it] ?: 0L })
                    ))
                    kinds.forEach { kind ->
                        Column {
                            Text(stringResource(kind.labelRes), fontWeight = FontWeight.Medium)
                            Text(stringResource(kind.descRes), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Text(stringResource(R.string.storage_clean_scope), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onClean(kinds)
                    pendingCleanup = null
                }) { Text(stringResource(R.string.storage_clean)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingCleanup = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    manageDialogCategory?.let { category ->
        val info = categoryManageInfo(category)
        val entry = state.entries[category]
        AlertDialog(
            onDismissRequest = { manageDialogCategory = null },
            title = { Text(stringResource(category.labelRes)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(
                        text = formatStorageSize(entry?.bytes ?: 0L) + " · " +
                            stringResource(info.statusRes),
                        fontWeight = FontWeight.Medium
                    )
                    Text(stringResource(info.whatRes), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(info.whyRes), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                if (info.target != null) {
                    TextButton(onClick = {
                        manageDialogCategory = null
                        onOpenManageTarget(info.target)
                    }) { Text(stringResource(R.string.storage_go_manage)) }
                } else {
                    TextButton(onClick = { manageDialogCategory = null }) {
                        Text(stringResource(R.string.common_confirm))
                    }
                }
            },
            dismissButton = {
                if (info.target != null) {
                    TextButton(onClick = { manageDialogCategory = null }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }
            }
        )
    }
}

private data class CategoryManageInfo(
    val statusRes: Int,
    val whatRes: Int,
    val whyRes: Int,
    val target: StorageManageTarget?
)

private fun categoryManageInfo(category: StorageCategory): CategoryManageInfo = when (category) {
    StorageCategory.Chat -> CategoryManageInfo(
        R.string.storage_status_managed,
        R.string.storage_info_chat_what,
        R.string.storage_info_chat_why,
        StorageManageTarget.SessionManagement
    )
    StorageCategory.Container -> CategoryManageInfo(
        R.string.storage_status_partial,
        R.string.storage_info_container_what,
        R.string.storage_info_container_why,
        StorageManageTarget.Container
    )
    StorageCategory.ContainerImages -> CategoryManageInfo(
        R.string.storage_status_partial,
        R.string.storage_info_images_what,
        R.string.storage_info_images_why,
        StorageManageTarget.ContainerDownloads
    )
    StorageCategory.Workspaces -> CategoryManageInfo(
        R.string.storage_status_managed,
        R.string.storage_info_ws_what,
        R.string.storage_info_ws_why,
        null
    )
    StorageCategory.AiConfig -> CategoryManageInfo(
        R.string.storage_status_partial,
        R.string.storage_info_ai_what,
        R.string.storage_info_ai_why,
        null
    )
    StorageCategory.Checkpoints -> CategoryManageInfo(
        R.string.storage_status_cleanable,
        R.string.storage_info_cp_what,
        R.string.storage_info_cp_why,
        null
    )
    StorageCategory.Logs, StorageCategory.Caches -> CategoryManageInfo(
        R.string.storage_status_cleanable,
        R.string.storage_info_cache_what,
        R.string.storage_info_cache_why,
        null
    )
    StorageCategory.OtherData -> CategoryManageInfo(
        R.string.storage_status_required,
        R.string.storage_info_other_what,
        R.string.storage_info_other_why,
        null
    )
    StorageCategory.Apk -> CategoryManageInfo(
        R.string.storage_status_required,
        R.string.storage_info_apk_what,
        R.string.storage_info_apk_why,
        null
    )
}

@Composable
private fun OverviewCard(state: StorageUiState) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.lg),
        color = MaterialTheme.semanticColors.cardSurface
    ) {
        Column(modifier = Modifier.padding(Spacing.lg)) {
            Text(
                text = stringResource(R.string.storage_total_title),
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                color = MaterialTheme.semanticColors.subtleText
            )
            Spacer(Modifier.height(Spacing.xs))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = formatStorageSize(state.totalBytes),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (state.scanning) {
                    Spacer(Modifier.width(Spacing.sm))
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(Spacing.xs))
                    Text(
                        text = stringResource(R.string.storage_scan_progress, state.scannedCount, StorageCategory.entries.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            }
            Spacer(Modifier.height(Spacing.md))
            StackedBar(state.entries)
            Spacer(Modifier.height(Spacing.sm))
            Text(
                text = stringResource(
                    R.string.storage_device_free,
                    formatStorageSize(state.deviceSpace.availableBytes),
                    formatStorageSize(state.deviceSpace.totalBytes)
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.semanticColors.subtleText
            )
        }
    }
}

/** 各分类占比条：整条宽度代表 App 总占用，按分类颜色分段。 */
@Composable
private fun StackedBar(entries: Map<StorageCategory, StorageEntry>) {
    val total = entries.values.sumOf { it.bytes }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(10.dp)
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.semanticColors.capsuleSurface)
    ) {
        if (total <= 0L) return@Box
        Row(modifier = Modifier.fillMaxSize()) {
            StorageCategory.entries.forEach { category ->
                val bytes = entries[category]?.bytes ?: 0L
                if (bytes > 0L) {
                    Box(
                        modifier = Modifier
                            .weight(bytes.toFloat() / total)
                            .fillMaxHeight()
                            .background(category.color())
                    )
                }
            }
        }
    }
}

@Composable
private fun CategoryRow(
    category: StorageCategory,
    entry: StorageEntry?,
    expanded: Boolean,
    onToggle: () -> Unit,
    onInfo: () -> Unit,
    cleanupKind: CleanupKind?,
    cleanableBytes: Long,
    expandable: Boolean,
    selected: Boolean,
    cleaning: Boolean,
    onSelect: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .heightIn(min = 60.dp)
            .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(category.color())
        )
        Spacer(Modifier.width(Spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(category.labelRes),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (expandable) {
                    Spacer(Modifier.width(Spacing.xs))
                    ExpandableChevronIcon(
                        expanded = expanded,
                        style = ChevronRotationStyle.RIGHT_DOWN,
                        size = 18.dp,
                        tint = MaterialTheme.semanticColors.subtleText
                    )
                }
            }
            Text(
                text = when {
                    entry == null -> stringResource(R.string.storage_scanning)
                    cleanupKind != null && cleanableBytes < entry.bytes ->
                        stringResource(R.string.storage_partial_cleanable, formatStorageSize(cleanableBytes))
                    cleanupKind != null -> stringResource(R.string.storage_status_cleanable)
                    category == StorageCategory.AiConfig -> stringResource(R.string.storage_ai_expand_hint)
                    category == StorageCategory.Apk || category == StorageCategory.OtherData ->
                        stringResource(R.string.storage_status_required)
                    else -> stringResource(R.string.storage_status_managed)
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (cleanupKind != null) MaterialTheme.semanticColors.success
                    else MaterialTheme.semanticColors.subtleText
            )
        }
        Spacer(Modifier.width(Spacing.sm))
        Text(
            text = if (entry == null) stringResource(R.string.storage_scanning) else formatStorageSize(entry.bytes),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.semanticColors.subtleText
        )
        if (cleanupKind != null) {
            Checkbox(
                checked = selected && cleanableBytes > 0L,
                onCheckedChange = { onSelect() },
                enabled = cleanableBytes > 0L && !cleaning
            )
        } else {
            // 不可直接勾的分类给一个「!」小按钮，点开说明为什么不能一键清、去哪里清
            TextButton(
                onClick = onInfo,
                modifier = Modifier.width(SelectionWidth),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)
            ) {
                Text(
                    text = "?",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.semanticColors.subtleText
                )
            }
        }
    }
}

@Composable
private fun DetailRow(
    detail: StorageDetail,
    selected: Boolean,
    cleaning: Boolean,
    onSelect: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = Spacing.lg + DetailIndent + if (detail.indent) Spacing.lg else 0.dp,
                end = Spacing.lg,
                top = Spacing.xs,
                bottom = Spacing.xs
            )
    ) {
        Row(
            modifier = Modifier.heightIn(min = SelectionWidth),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = detail.label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = formatStorageSize(detail.bytes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.semanticColors.subtleText
            )
            if (detail.cleanupKind != null) {
                Checkbox(
                    checked = selected && detail.bytes > 0L,
                    onCheckedChange = { onSelect() },
                    enabled = detail.bytes > 0L && !cleaning
                )
            } else {
                Spacer(Modifier.width(SelectionWidth))
            }
        }
        val note = detail.note
        note?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.semanticColors.subtleText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 分组下方的灰色小字说明。 */
@Composable
private fun FootNote(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.semanticColors.subtleText,
        modifier = Modifier.padding(start = Spacing.md, end = Spacing.md, top = Spacing.sm)
    )
}

private fun StorageCategory.color(): Color = when (this) {
    StorageCategory.Chat -> StorageUsagePalette.Chat
    StorageCategory.Container -> StorageUsagePalette.Container
    StorageCategory.ContainerImages -> StorageUsagePalette.ContainerImages
    StorageCategory.Workspaces -> StorageUsagePalette.Workspaces
    StorageCategory.AiConfig -> StorageUsagePalette.AiConfig
    StorageCategory.Checkpoints -> StorageUsagePalette.Checkpoints
    StorageCategory.Logs -> StorageUsagePalette.Logs
    StorageCategory.Caches -> StorageUsagePalette.Caches
    StorageCategory.OtherData -> StorageUsagePalette.OtherData
    StorageCategory.Apk -> StorageUsagePalette.Apk
}
