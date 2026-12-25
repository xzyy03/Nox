package com.nox.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nox.feature.settings.domain.model.CleanupKind
import com.nox.feature.settings.domain.model.DeviceSpace
import com.nox.feature.settings.domain.model.StorageCategory
import com.nox.feature.settings.domain.model.StorageDetailKey
import com.nox.feature.settings.domain.model.StorageEntry
import com.nox.feature.settings.domain.service.StorageUsageScanner
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class StorageUiState(
    /** 已算出的分类；扫描中时逐项填充，缺项界面显示「统计中…」。 */
    val entries: Map<StorageCategory, StorageEntry> = emptyMap(),
    val scanning: Boolean = false,
    val deviceSpace: DeviceSpace = DeviceSpace(0, 0),
    val expanded: Set<StorageCategory> = emptySet(),
    val cleaning: Boolean = false,
    val selectedCleanup: Set<CleanupKind> = emptySet(),
    /** 上一次清理释放的字节数，非空时界面给出提示。 */
    val freedBytes: Long? = null
) {
    val totalBytes: Long get() = entries.values.sumOf { it.bytes }

    /** 已统计完成的分类数量，用于顶部「已统计 x/10」提示。 */
    val scannedCount: Int get() = entries.size

    /**
     * 各可清理项当前实际能清掉的大小。
     * 按明细里标注的 cleanupKind 汇总，未引用镜像只占「未被引用那部分」，不会把被引用的镜像算进可释放空间。
     */
    val cleanableSizes: Map<CleanupKind, Long>
        get() {
            val result = mutableMapOf<CleanupKind, Long>()
            entries.values.forEach { entry ->
                entry.categoryCleanup?.let { kind ->
                    result[kind] = (result[kind] ?: 0L) + entry.categoryCleanableBytes
                }
                entry.details.forEach { detail ->
                    detail.cleanupKind?.let { kind ->
                        result[kind] = (result[kind] ?: 0L) + detail.bytes
                    }
                }
            }
            return CleanupKind.entries.associateWith { result[it] ?: 0L }
        }

    val selectedBytes: Long
        get() = cleanableSizes.filterKeys { it in selectedCleanup }.values.sum()

    /** 零风险的「安全清理」集合：只有缓存和日志。 */
    val safeCleanupKinds: List<CleanupKind>
        get() = listOf(CleanupKind.Caches, CleanupKind.Logs).filter { (cleanableSizes[it] ?: 0L) > 0L }
}

@HiltViewModel
class StorageViewModel @Inject constructor(
    private val scanner: StorageUsageScanner
) : ViewModel() {

    private val _state = MutableStateFlow(StorageUiState())
    val state: StateFlow<StorageUiState> = _state.asStateFlow()

    /** 单独持有扫描协程：清理完成后触发的重扫不能把清理自身也取消掉。 */
    private var scanJob: Job? = null

    init {
        refresh()
    }

    fun refresh(clearMessage: Boolean = true) {
        scanJob?.cancel()
        _state.update {
            it.copy(
                entries = emptyMap(),
                scanning = true,
                deviceSpace = scanner.deviceSpace(),
                freedBytes = if (clearMessage) null else it.freedBytes
            )
        }
        scanJob = viewModelScope.launch {
            scanner.scan().collect { entry ->
                _state.update { s -> s.copy(entries = s.entries + (entry.category to entry)) }
            }
            _state.update { it.copy(scanning = false) }
        }
    }

    fun toggleExpanded(category: StorageCategory) {
        _state.update {
            val expanded = if (category in it.expanded) it.expanded - category else it.expanded + category
            it.copy(expanded = expanded)
        }
    }

    fun toggleCleanup(kind: CleanupKind) {
        _state.update {
            if (it.cleaning) return@update it
            val selected = if (kind in it.selectedCleanup) it.selectedCleanup - kind else it.selectedCleanup + kind
            it.copy(selectedCleanup = selected)
        }
    }

    /** 选中/取消全部安全项（缓存 + 日志）。 */
    fun toggleSafeCleanup() {
        _state.update { s ->
            if (s.cleaning) return@update s
            val safe = s.safeCleanupKinds.toSet()
            val allSelected = safe.isNotEmpty() && s.selectedCleanup.containsAll(safe)
            s.copy(selectedCleanup = if (allSelected) s.selectedCleanup - safe else s.selectedCleanup + safe)
        }
    }

    fun clean(kinds: List<CleanupKind>) {
        if (_state.value.cleaning || kinds.isEmpty()) return
        val targets = kinds.distinct()
        viewModelScope.launch {
            _state.update { it.copy(cleaning = true) }
            val freed = targets.sumOf { scanner.clean(it) }
            _state.update { it.copy(cleaning = false, freedBytes = freed, selectedCleanup = emptySet()) }
            refresh(clearMessage = false)
        }
    }
}
