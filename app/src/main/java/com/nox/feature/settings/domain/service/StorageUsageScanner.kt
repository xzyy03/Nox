package com.nox.feature.settings.domain.service

import android.content.Context
import android.net.Uri
import com.nox.R
import com.nox.core.util.AILogger
import com.nox.core.util.FileLogger
import com.nox.feature.agent.data.local.dao.AgentMessageDao
import com.nox.feature.agent.data.local.dao.ChatSessionDao
import com.nox.feature.agent.data.local.dao.CheckpointDao
import com.nox.feature.agent.data.local.database.AgentDatabase
import com.nox.feature.agent.domain.container.ContainerInstaller
import com.nox.feature.agent.domain.container.ContainerProfile
import com.nox.feature.agent.domain.container.RootfsSource
import com.nox.feature.agent.domain.tool.ToolOutputStore
import com.nox.feature.agent.domain.tool.file.VisionSessionStore
import com.nox.feature.settings.data.repository.ContainerSettingsRepository
import com.nox.feature.settings.domain.model.CleanupKind
import com.nox.feature.settings.domain.model.DeviceSpace
import com.nox.feature.settings.domain.model.StorageCategory
import com.nox.feature.settings.domain.model.StorageDetail
import com.nox.feature.settings.domain.model.StorageDetailKey
import com.nox.feature.settings.domain.model.StorageEntry
import com.nox.feature.settings.domain.model.formatStorageSize
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 统计 App 各部分磁盘占用，并清理可安全重建或仅影响历史回看的数据。
 *
 * 分类之间互斥（见 [StorageCategory]），加总即总占用。**外部目录工作区不计入**：它物理上在设备共享
 * 存储里，可能是用户挑的任意大目录，扫进来既不属于 App 占用也会拖垮统计。
 */
@Singleton
class StorageUsageScanner @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val containerInstaller: ContainerInstaller,
    private val containerSettingsRepository: ContainerSettingsRepository,
    private val toolOutputStore: ToolOutputStore,
    private val visionSessionStore: VisionSessionStore,
    private val agentMessageDao: AgentMessageDao,
    private val chatSessionDao: ChatSessionDao,
    private val checkpointDao: CheckpointDao
) {

    /**
     * 逐分类发射统计结果：数据库、缓存这类秒出的先算，rootfs 与工作区最后，界面可以边算边填。
     * 容器排在镜像包之后、工作区之前，避免用户盯着「—」等最久的那一项。
     */
    fun scan(): Flow<StorageEntry> = flow {
        val job = currentCoroutineContext()[Job]
        val cancelled: () -> Boolean = { job?.isActive == false }

        emit(chatEntry())
        emit(cacheEntry(cancelled))
        emit(logsEntry())
        emit(apkEntry())
        emit(imagesEntry())
        emit(checkpointsEntry(cancelled))
        emit(otherDataEntry(cancelled))
        emit(aiConfigEntry(cancelled))
        emit(workspacesEntry(cancelled))
        emit(containerEntry(cancelled))
    }.flowOn(Dispatchers.IO)

    /** App 私有目录所在存储卷的容量。 */
    fun deviceSpace(): DeviceSpace = runCatching {
        DeviceSpace(
            totalBytes = context.filesDir.totalSpace,
            availableBytes = context.filesDir.usableSpace
        )
    }.getOrDefault(DeviceSpace(0, 0))

    /** 执行一项清理，返回释放的字节数。 */
    suspend fun clean(kind: CleanupKind): Long = withContext(Dispatchers.IO) {
        when (kind) {
            CleanupKind.Caches -> clearDirContents(context.cacheDir) +
                clearDirContents(context.codeCacheDir) +
                (context.externalCacheDir?.let { clearDirContents(it) } ?: 0L)
            CleanupKind.Logs -> {
                val appFreed = FileLogger.clearLogs() + FileLogger.clearCrashTraces()
                val aiFreed = AILogger.clearLogs()
                appFreed + aiFreed
            }
            CleanupKind.ToolOutput -> clearDirContents(toolOutputStore.outputDir)
            CleanupKind.VisionSessions -> clearDirContents(visionSessionStore.sessionDir)
            CleanupKind.UnusedImages -> clearUnusedImages()
            CleanupKind.Checkpoints -> clearAllCheckpoints()
        }
    }

    // ── 各分类 ──────────────────────────────────────────────────────────────

    /** 聊天记录：整个 databases 目录（本项目只有一个 Room 库，WAL 的 -wal/-shm 也在其中）。 */
    private suspend fun chatEntry(): StorageEntry {
        val dbDir = context.getDatabasePath(AgentDatabase.DATABASE_NAME).parentFile
        val total = dbDir?.let { dirSize(it) } ?: 0L
        val mainDb = context.getDatabasePath(AgentDatabase.DATABASE_NAME)
        val mainDbBytes = runCatching { mainDb.length() }.getOrDefault(0L)
        val walBytes = (dbDir?.listFiles { f -> f.name.startsWith(mainDb.name) && f != mainDb }
            ?.sumOf { it.length() } ?: 0L)
        val sessions = runCatching { agentMessageDao.sessionStorageUsage(TOP_SESSIONS) }
            .getOrDefault(emptyList())
            .filter { it.bytes > 0 }
        val details = buildList {
            add(
                StorageDetail(
                    label = context.getString(R.string.storage_chat_db_main),
                    bytes = mainDbBytes,
                    note = context.getString(R.string.storage_chat_db_note)
                )
            )
            if (walBytes > 0L) {
                add(
                    StorageDetail(
                        label = context.getString(R.string.storage_chat_db_wal),
                        bytes = walBytes,
                        note = context.getString(R.string.storage_chat_db_wal_note)
                    )
                )
            }
            if (sessions.isNotEmpty()) {
                add(
                    StorageDetail(
                        label = context.getString(R.string.storage_chat_top_sessions, sessions.size),
                        bytes = sessions.sumOf { it.bytes },
                        note = context.getString(R.string.storage_chat_top_sessions_note)
                    )
                )
            }
            sessions.forEach { usage ->
                add(
                    StorageDetail(
                        label = usage.title?.takeIf { t -> t.isNotBlank() }
                            ?: context.getString(R.string.storage_untitled_session),
                        bytes = usage.bytes,
                        note = context.getString(R.string.storage_chat_messages, usage.messageCount),
                        indent = true
                    )
                )
            }
        }
        return StorageEntry(StorageCategory.Chat, total, details)
    }

    /**
     * 容器：`filesDir/rootfs`（内置）与 `filesDir/rootfs_<profileId>`（自定义本地镜像）。
     * 只列目录自身大小与下一级子目录大小，把运行时核心目录标出来，方便用户理解哪些删了容器就废。
     */
    private suspend fun containerEntry(cancelled: () -> Boolean): StorageEntry {
        val nameById = runCatching { containerSettingsRepository.customProfilesFlow.first() }
            .getOrDefault(emptyList())
            .associate { it.id to it.name }
        val dirs = context.filesDir.listFiles { f: File ->
            f.isDirectory && (f.name == ROOTFS_DIR || f.name.startsWith("${ROOTFS_DIR}_")) && f.name != IMAGES_DIR
        }?.sortedBy { it.name } ?: emptyList()

        val details = mutableListOf<StorageDetail>()
        var total = 0L
        dirs.forEach { dir ->
            val id = if (dir.name == ROOTFS_DIR) ContainerProfile.BUILTIN_ID else dir.name.removePrefix("${ROOTFS_DIR}_")
            val size = dirSize(dir, cancelled)
            total += size
            val label = nameById[id]
                ?: if (id == ContainerProfile.BUILTIN_ID) ContainerProfile.BUILTIN_ALPINE.name else dir.name
            details += StorageDetail(
                label = label,
                bytes = size,
                note = context.getString(R.string.storage_container_reset_hint, dir.name)
            )
            // 每个容器列出最大的 6 个一级目录：/usr、/root、/var 这些，一眼看出是哪一块占空间
            dir.listFiles { f -> f.isDirectory }
                ?.map { it.name to dirSize(it, cancelled) }
                ?.filter { it.second > 0L }
                ?.sortedByDescending { it.second }
                ?.take(CONTAINER_SUBDIRS)
                ?.forEach { (name, subSize) ->
                    val isCore = name in CONTAINER_CORE_DIRS
                    details += StorageDetail(
                        label = "/$name",
                        bytes = subSize,
                        note = context.getString(
                            if (isCore) R.string.storage_container_core_dir_note
                            else R.string.storage_container_user_dir_note
                        ),
                        indent = true
                    )
                }
        }
        return StorageEntry(StorageCategory.Container, total, details)
    }

    /**
     * 容器镜像包：已下载或导入的 rootfs 压缩包。
     * 只有同时不被「任何容器 profile」和「下载镜像记录」引用的文件才允许勾选清理。
     */
    private suspend fun imagesEntry(): StorageEntry {
        val dir = File(context.filesDir, IMAGES_DIR)
        val files = dir.listFiles { f -> f.isFile }?.sortedByDescending { it.length() } ?: emptyList()
        val referenced = referencedImagePaths()
        val now = System.currentTimeMillis()
        val details = files.map { file ->
            val isReferenced = canonicalOf(file) in referenced
            // 正在下载的镜像边下边写目标文件名、写完才登记引用，这时候它不在 referenced 里但绝不能删。
            val recentlyTouched = now - file.lastModified() < DOWNLOADING_GRACE_MS
            val cleanable = !isReferenced && !recentlyTouched
            StorageDetail(
                label = file.name,
                bytes = file.length(),
                note = context.getString(
                    when {
                        isReferenced -> R.string.storage_image_in_use_note
                        recentlyTouched -> R.string.storage_image_recent_note
                        else -> R.string.storage_image_unused_note
                    }
                ),
                key = if (cleanable) UNUSED_IMAGE_KEY_PREFIX + file.name else null
            )
        }
        val unusedBytes = details.filter { it.key?.startsWith(UNUSED_IMAGE_KEY_PREFIX) == true }.sumOf { it.bytes }
        return StorageEntry(
            category = StorageCategory.ContainerImages,
            bytes = files.sumOf { it.length() },
            details = details,
            categoryCleanup = CleanupKind.UnusedImages.takeIf { unusedBytes > 0L },
            categoryCleanableBytes = unusedBytes
        )
    }

    /**
     * 工作区：按项目列出总大小和附件大小，并对最大的项目下钻一级目录，把 .git / node_modules / 构建产物拆出来。
     */
    private fun workspacesEntry(cancelled: () -> Boolean): StorageEntry {
        val root = File(context.filesDir, PROJECTS_DIR)
        val projects = root.listFiles { f -> f.isDirectory }
            ?.map { it to dirSize(it, cancelled) }
            ?.sortedByDescending { it.second }
            ?: emptyList()
        val looseFiles = root.listFiles { f -> f.isFile }?.sumOf { it.length() } ?: 0L
        val details = mutableListOf<StorageDetail>()
        projects.take(TOP_PROJECTS).forEach { (project, size) ->
            val attachments = dirSize(File(project, ATTACHMENTS_RELATIVE), cancelled)
            details += StorageDetail(
                label = project.name,
                bytes = size,
                note = attachments.takeIf { it > 0L }
                    ?.let { context.getString(R.string.storage_workspace_attachments, formatStorageSize(it)) }
                    ?: context.getString(R.string.storage_workspace_manage_hint)
            )
            // 一级子目录拆大小：只拆 20MB 以上的目录，避免几百个小目录刷屏
            val subdirs = project.listFiles { f -> f.isDirectory }
                ?.map { it.name to dirSize(it, cancelled) }
                ?.filter { it.second >= SUBDIR_DETAIL_THRESHOLD }
                ?.sortedByDescending { it.second }
                ?.take(PROJECT_SUBDIRS)
                .orEmpty()
            subdirs.forEach { (name, subSize) ->
                details += StorageDetail(
                    label = name,
                    bytes = subSize,
                    note = context.getString(R.string.storage_workspace_subdir_of, project.name),
                    indent = true
                )
            }
        }
        if (projects.size > TOP_PROJECTS) {
            val rest = projects.drop(TOP_PROJECTS).sumOf { it.second }
            details += StorageDetail(
                label = context.getString(R.string.storage_other_projects, projects.size - TOP_PROJECTS),
                bytes = rest
            )
        }
        if (looseFiles > 0L) {
            details += StorageDetail(context.getString(R.string.storage_workspace_loose_files), looseFiles)
        }
        return StorageEntry(
            category = StorageCategory.Workspaces,
            bytes = projects.sumOf { it.second } + looseFiles,
            details = details
        )
    }

    /** AI 配置与产物：`filesDir/nox`，全部子目录都列出来，可清理的标 key，不可清的说明用途。 */
    private fun aiConfigEntry(cancelled: () -> Boolean): StorageEntry {
        val root = containerInstaller.noxDir
        val entries = root.listFiles()?.orEmpty().orEmpty().map { file ->
            val size = dirSize(file, cancelled)
            val kind = when {
                file.isDirectory && file.name == toolOutputStore.outputDir.name -> CleanupKind.ToolOutput
                file.isDirectory && file.name == visionSessionStore.sessionDir.name -> CleanupKind.VisionSessions
                else -> null
            }
            StorageDetail(
                label = if (kind != null) context.getString(kind.labelRes) else file.name,
                bytes = size,
                note = context.getString(aiConfigNoteRes(file.name, kind != null)),
                key = when (kind) {
                    CleanupKind.ToolOutput -> StorageDetailKey.TOOL_OUTPUT
                    CleanupKind.VisionSessions -> StorageDetailKey.VISION_SESSIONS
                    else -> null
                },
                cleanupKind = kind
            )
        }.filter { it.bytes > 0L }.sortedByDescending { it.bytes }
        return StorageEntry(StorageCategory.AiConfig, dirSize(root, cancelled), entries)
    }

    private fun aiConfigNoteRes(name: String, cleanable: Boolean): Int = when {
        cleanable -> R.string.storage_ai_sub_cleanable_note
        name == "skills" || name == "agents" || name == "prompts" || name == "docs" -> R.string.storage_ai_builtin_note
        name == "plugins" -> R.string.storage_ai_plugins_note
        else -> R.string.storage_ai_config_dir_note
    }

    /**
     * 检查点：按会话目录列出大小，关联会话标题；只给整体清理开关（逐个会话清也要同步清数据库记录）。
     */
    private suspend fun checkpointsEntry(cancelled: () -> Boolean): StorageEntry {
        val root = File(context.filesDir, CHECKPOINTS_DIR)
        val allSessions = runCatching { chatSessionDao.getAllOnce() }.getOrDefault(emptyList())
        val sessionIds = allSessions.mapTo(mutableSetOf()) { it.id }
        val titles = allSessions.associate { it.id to it.title }
        val dirs = root.listFiles { f -> f.isDirectory }
            ?.map { it to dirSize(it, cancelled) }
            ?.sortedByDescending { it.second }
            ?: emptyList()
        val details = dirs.take(TOP_CHECKPOINT_SESSIONS).map { (dir, size) ->
            val alive = dir.name in sessionIds
            StorageDetail(
                label = titles[dir.name]?.takeIf { it.isNotBlank() } ?: dir.name.take(8),
                bytes = size,
                note = context.getString(
                    if (alive) R.string.storage_checkpoint_session_note
                    else R.string.storage_checkpoint_orphan_note
                )
            )
        }
        val total = dirs.sumOf { it.second }
        return StorageEntry(
            category = StorageCategory.Checkpoints,
            bytes = total,
            details = details,
            categoryCleanup = CleanupKind.Checkpoints.takeIf { total > 0L },
            categoryCleanableBytes = total
        )
    }

    /**
     * 日志：同时统计外部私有目录（logger 首选）和内部回退目录（filesDir/logs、filesDir/ai-logs），
     * 避免外部目录为空时内部日志被漏算。
     */
    private fun logsEntry(): StorageEntry {
        val appDir = FileLogger.logDirectory() ?: context.getExternalFilesDir(null)?.let { File(it, "logs") } ?: File(context.filesDir, "logs")
        val aiDir = AILogger.logDirectory() ?: context.getExternalFilesDir(null)?.let { File(it, "ai-logs") } ?: File(context.filesDir, "ai-logs")
        // 按目录全量扫（含 crash-traces/），清理时用 clearLogs + clearCrashTraces，口径完全一致。
        val appLogs = dirSize(appDir)
        val aiLogs = dirSize(aiDir)
        val details = buildList {
            if (appLogs > 0L) {
                add(
                    StorageDetail(
                        context.getString(R.string.storage_logs_app),
                        appLogs,
                        note = context.getString(R.string.storage_logs_dir_note, appDir.absolutePath)
                    )
                )
            }
            if (aiLogs > 0L) {
                add(
                    StorageDetail(
                        context.getString(R.string.storage_logs_ai),
                        aiLogs,
                        note = context.getString(R.string.storage_logs_dir_note, aiDir.absolutePath)
                    )
                )
            }
        }
        return StorageEntry(
            category = StorageCategory.Logs,
            bytes = appLogs + aiLogs,
            details = details,
            categoryCleanup = CleanupKind.Logs,
            categoryCleanableBytes = appLogs + aiLogs
        )
    }

    private fun cacheEntry(cancelled: () -> Boolean): StorageEntry {
        val internal = dirSize(context.cacheDir, cancelled)
        val code = dirSize(context.codeCacheDir, cancelled)
        val external = context.externalCacheDir?.let { dirSize(it, cancelled) } ?: 0L
        val details = buildList {
            add(StorageDetail(context.getString(R.string.storage_cache_internal), internal))
            if (external > 0L) add(StorageDetail(context.getString(R.string.storage_cache_external), external))
            if (code > 0L) add(StorageDetail(context.getString(R.string.storage_cache_code), code))
        }
        return StorageEntry(
            category = StorageCategory.Caches,
            bytes = internal + code + external,
            details = details,
            categoryCleanup = CleanupKind.Caches,
            categoryCleanableBytes = internal + code + external
        )
    }

    /** 其他数据：拆出 shared_prefs、filesDir 内未归类的大文件（背景图、字体、数据库外的杂项）。 */
    private fun otherDataEntry(cancelled: () -> Boolean): StorageEntry {
        val restFiles = context.filesDir.listFiles()?.filterNot { file ->
            file.name in CLASSIFIED_DIRS || file.name == ROOTFS_DIR || file.name.startsWith("${ROOTFS_DIR}_")
        }?.map { it to dirSize(it, cancelled) }?.sortedByDescending { it.second } ?: emptyList()
        val prefs = context.filesDir.parentFile?.let { dirSize(File(it, PREFS_DIR), cancelled) } ?: 0L
        val details = buildList {
            if (prefs > 0L) {
                add(
                    StorageDetail(
                        label = context.getString(R.string.storage_other_prefs),
                        bytes = prefs,
                        note = context.getString(R.string.storage_other_prefs_note)
                    )
                )
            }
            restFiles.filter { it.second > 0L }.take(TOP_OTHER_FILES).forEach { (file, size) ->
                add(
                    StorageDetail(
                        label = file.name,
                        bytes = size,
                        note = context.getString(R.string.storage_other_file_note)
                    )
                )
            }
        }
        return StorageEntry(StorageCategory.OtherData, restFiles.sumOf { it.second } + prefs, details)
    }

    /** 应用安装包本体（base APK 与各 split），不可清。 */
    private fun apkEntry(): StorageEntry {
        val info = context.applicationInfo
        val paths = (listOf(info.sourceDir) + (info.splitSourceDirs?.toList() ?: emptyList()))
            .filterNotNull()
            .distinct()
        val files = paths.map { File(it) }
        val details = files.map {
            StorageDetail(
                label = if (it.name == "base.apk") context.getString(R.string.storage_apk_base) else it.name,
                bytes = runCatching { it.length() }.getOrDefault(0L),
                note = context.getString(R.string.storage_apk_note)
            )
        }
        return StorageEntry(StorageCategory.Apk, files.sumOf { it.length() }, details)
    }

    // ── 清理实现 ────────────────────────────────────────────────────────────

    /** 已被容器 profile 或下载镜像记录引用的 rootfs_images 绝对路径集合。 */
    private suspend fun referencedImagePaths(): Set<String> {
        val paths = mutableSetOf<String>()
        val profiles = runCatching { containerSettingsRepository.customProfilesFlow.first() }.getOrDefault(emptyList())
        profiles.forEach { p ->
            val local = p.rootfsSource as? RootfsSource.LocalFile ?: return@forEach
            if (local.uri.startsWith("file://")) {
                Uri.parse(local.uri).path?.let { raw -> paths.add(canonicalOf(File(raw))) }
            }
        }
        val downloaded = runCatching { containerSettingsRepository.downloadedImagesFlow.first() }.getOrDefault(emptyList())
        downloaded.forEach { record ->
            if (record.fileUri.startsWith("file://")) {
                Uri.parse(record.fileUri).path?.let { raw -> paths.add(canonicalOf(File(raw))) }
            }
        }
        return paths
    }

    private fun canonicalOf(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    /** 清理未被引用的镜像压缩包；清理前重新读一次引用列表，避免扫描后新绑定的容器被误删。 */
    private suspend fun clearUnusedImages(): Long {
        val dir = File(context.filesDir, IMAGES_DIR)
        val referenced = referencedImagePaths()
        var freed = 0L
        val now = System.currentTimeMillis()
        dir.listFiles { f -> f.isFile }?.forEach { file ->
            if (canonicalOf(file) in referenced) return@forEach
            if (now - file.lastModified() < DOWNLOADING_GRACE_MS) return@forEach
            val size = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) freed += size
        }
        return freed
    }

    /**
     * 清理全部检查点：先删数据库里的 checkpoint 与 file_snapshot 记录，再删磁盘目录。
     * 必须先删记录：否则回滚逻辑遇到记录还在但快照文件没了的条目，MODIFY 会静默跳过、
     * CREATE 仍会删当前文件，导致回滚结果不一致。
     */
    private suspend fun clearAllCheckpoints(): Long {
        val root = File(context.filesDir, CHECKPOINTS_DIR)
        val before = dirSize(root)
        runCatching {
            val ids = checkpointDao.getAllCheckpointIds()
            ids.chunked(500).forEach { chunk ->
                checkpointDao.deleteFileSnapshotsByCheckpointIds(chunk)
                checkpointDao.deleteCheckpointsByIds(chunk)
            }
        }.onFailure { FileLogger.w(TAG, "清理检查点数据库记录失败", it) }
        clearDirContents(root)
        runCatching { root.listFiles { f -> f.isDirectory && (f.listFiles()?.isEmpty() == true) }?.forEach { it.delete() } }
        return before
    }

    /** 删除目录下所有内容但保留目录本身，返回释放字节数。 */
    private fun clearDirContents(dir: File): Long {
        if (!dir.isDirectory) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { child ->
            val size = dirSize(child)
            if (runCatching { child.deleteRecursively() }.getOrDefault(false)) freed += size
        }
        return freed
    }

    companion object {
        private const val TAG = "StorageUsageScanner"

        private const val ROOTFS_DIR = "rootfs"
        private const val IMAGES_DIR = "rootfs_images"
        private const val PROJECTS_DIR = "projects"
        private const val CHECKPOINTS_DIR = "checkpoints"
        private const val NOX_DIR = "nox"
        private const val PREFS_DIR = "shared_prefs"
        private const val ATTACHMENTS_RELATIVE = ".nox/attachments"

        /** 明细 key 前缀：标记这条明细对应一个未引用的镜像文件。 */
        const val UNUSED_IMAGE_KEY_PREFIX = "unusedImage:"

        private val CONTAINER_CORE_DIRS = setOf("usr", "bin", "sbin", "lib", "lib64", "etc", "var", "system")

        /** 已被其它分类覆盖的 filesDir 子项，不再计入「其他数据」。 */
        private val CLASSIFIED_DIRS = setOf(
            PROJECTS_DIR, NOX_DIR, IMAGES_DIR, CHECKPOINTS_DIR, "logs", "ai-logs"
        )

        private const val TOP_SESSIONS = 10
        private const val TOP_PROJECTS = 12
        private const val PROJECT_SUBDIRS = 5
        private const val SUBDIR_DETAIL_THRESHOLD = 20L * 1024 * 1024
        private const val CONTAINER_SUBDIRS = 6
        private const val TOP_CHECKPOINT_SESSIONS = 8
        private const val TOP_OTHER_FILES = 8

        /** 镜像文件最近 5 分钟内被写过视为可能仍在下载，不列入「未引用可清理」。 */
        private const val DOWNLOADING_GRACE_MS = 5 * 60 * 1000L

        /**
         * 目录占用求和。
         *
         * 走 [Files.walkFileTree]（默认不跟随符号链接）：rootfs 与 node_modules 里到处是 symlink，
         * 跟随会重复计数甚至陷入环。单个条目读失败一律跳过，不让整次统计失败。
         */
        internal fun dirSize(target: File, cancelled: () -> Boolean = { false }): Long {
            if (!target.exists()) return 0L
            val path = target.toPath()
            if (runCatching { Files.isSymbolicLink(path) }.getOrDefault(false)) return 0L
            if (target.isFile) return target.length()
            var total = 0L
            runCatching {
                Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isRegularFile) total += attrs.size()
                        return if (cancelled()) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult =
                        if (cancelled()) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                })
            }.onFailure { FileLogger.w(TAG, "统计目录占用失败: ${target.absolutePath}", it) }
            return total
        }
    }
}
