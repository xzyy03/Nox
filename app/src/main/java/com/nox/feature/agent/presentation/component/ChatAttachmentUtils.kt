package com.nox.feature.agent.presentation.component

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.nox.R
import com.nox.core.util.ImageDownscaler
import com.nox.feature.agent.domain.model.AgentImage
import com.nox.feature.agent.presentation.AgentAttachment
import com.nox.feature.workspace.domain.FileAccessProvider
import com.nox.feature.workspace.domain.WorkspacePathMapper
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class UploadedWorkspaceFile(
    val fileName: String,
    val containerPath: String,
    val localPath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val image: AgentImage? = null
)

internal data class PendingUploadAttachment(
    val fileName: String,
    val containerPath: String,
    val localPath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val image: AgentImage? = null,
)

internal val PendingUploadAttachment.isImage: Boolean
    get() = image != null

private fun List<PendingUploadAttachment>.toAttachmentText(context: Context): String {
    if (isEmpty()) return ""
    return buildString {
        append(context.getString(R.string.chat_attachment_prefix))
        this@toAttachmentText.forEach { attachment ->
            append('\n')
            append("- ")
            append(attachment.fileName)
            append("：")
            append(attachment.containerPath)
        }
    }
}

internal fun appendAttachmentsToRequest(
    context: Context,
    request: String,
    attachments: List<PendingUploadAttachment>
): String {
    val attachmentText = attachments.toAttachmentText(context)
    if (attachmentText.isBlank()) return request
    if (request.isBlank()) return attachmentText
    return request.trimEnd() + "\n\n" + attachmentText
}

internal fun UploadedWorkspaceFile.toPendingAttachment(): PendingUploadAttachment =
    PendingUploadAttachment(
        fileName = fileName,
        containerPath = containerPath,
        localPath = localPath,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        image = image
    )

internal fun AgentAttachment.toPendingAttachment(): PendingUploadAttachment {
    val image = if (isImage && localPath.isNotBlank()) {
        val file = File(localPath)
        if (file.exists() && file.isFile && file.length() > 0) {
            try {
                val (mime, base64) = ImageDownscaler.downscaleToBase64(
                    file.readBytes(), mimeType.ifBlank { "image/jpeg" }
                )
                AgentImage(
                    mimeType = mime,
                    base64Data = base64,
                    path = containerPath
                )
            } catch (e: Exception) {
                null
            }
        } else null
    } else null

    return PendingUploadAttachment(
        fileName = fileName,
        containerPath = containerPath,
        localPath = localPath,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        image = image
    )
}

private fun PendingUploadAttachment.toAgentAttachment(): AgentAttachment =
    AgentAttachment(
        fileName = fileName,
        containerPath = containerPath,
        localPath = localPath,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        isImage = isImage
    )

internal fun List<PendingUploadAttachment>.toAgentAttachments(): List<AgentAttachment> =
    map { it.toAgentAttachment() }

private fun PendingUploadAttachment.toAgentImage(): AgentImage? = image

internal fun List<PendingUploadAttachment>.toAgentImages(): List<AgentImage> =
    mapNotNull { it.toAgentImage() }

internal fun maxAttachmentMessage(context: Context, max: Int): String =
    context.getString(R.string.chat_attachment_max, max)

internal fun uploadSuccessMessage(context: Context, count: Int): String =
    context.getString(R.string.chat_attachment_uploaded, count)

internal fun partialUploadMessage(context: Context, count: Int): String =
    context.getString(R.string.chat_attachment_uploaded_partial, count)

internal fun selectedAttachments(
    uris: List<Uri>,
    currentCount: Int
): List<Uri> = uris.take((MAX_PENDING_ATTACHMENTS - currentCount).coerceAtLeast(0))

internal fun hasAttachmentSlots(currentCount: Int): Boolean =
    currentCount < MAX_PENDING_ATTACHMENTS

private fun imageLimitError(context: Context, limit: Long): String =
    context.getString(R.string.chat_image_too_large, formatBytes(limit))

private fun pickedFileToastPath(context: Context, path: String): String =
    context.getString(R.string.chat_uploaded_to, path)

internal fun emptyWorkspaceMessage(context: Context): String =
    context.getString(R.string.chat_select_workspace_first)

internal fun unreadableFileMessage(context: Context): String =
    context.getString(R.string.chat_read_file_failed)

internal fun uploadFallbackError(context: Context): String =
    context.getString(R.string.chat_upload_failed)

private fun unsupportedImageTypeError(context: Context): String =
    context.getString(R.string.chat_unsupported_image_type)

private fun uploadFileName(context: Context, uri: Uri): String =
    context.displayName(uri).ifBlank { "upload" }

private fun safeUploadFileName(context: Context, uri: Uri): String =
    sanitizeUploadFileName(uploadFileName(context, uri))

private fun imageMimeType(context: Context, uri: Uri, fileName: String): String =
    resolveImageMimeType(context, uri, fileName)

private fun fileMimeType(context: Context, uri: Uri, fileName: String): String =
    context.contentResolver.getType(uri)?.lowercase()
        ?: when (fileName.substringAfterLast('.', "").lowercase()) {
            "txt", "md", "kt", "java", "js", "ts", "json", "xml", "html", "css", "py", "sh", "gradle", "kts" -> "text/plain"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }

internal suspend fun copyUriToWorkspace(
    context: Context,
    uri: Uri,
    fileAccess: FileAccessProvider,
    includeImageData: Boolean = false
): UploadedWorkspaceFile = withContext(Dispatchers.IO) {
    val attachmentsDir = "${WorkspacePathMapper.CONTAINER_ROOT}/.nox/attachments"
    val fileName = uniqueUploadName(fileAccess, attachmentsDir, safeUploadFileName(context, uri))
    val containerPath = "$attachmentsDir/$fileName"

    val mimeType = if (includeImageData) {
        imageMimeType(context, uri, fileName)
    } else {
        fileMimeType(context, uri, fileName)
    }

    // 原图要整份读进内存再缩小，这里只拦会顶爆堆的超大文件；发给模型的副本在缩小后再按上限校验。
    if (includeImageData) {
        val declared = context.contentSize(uri)
        if (declared != null && declared > MAX_IMAGE_SOURCE_BYTES) error(imageLimitError(context, MAX_IMAGE_SOURCE_BYTES))
    }

    val sizeBytes: Long
    val image: AgentImage?
    if (includeImageData) {
        // 部分 OEM（ColorOS/OxygenOS 等）的 Photo Picker 会在 uri 授权失效后才被读取，
        // openInputStream 直接抛 FileNotFoundException("open failed: ENOENT")，
        // 而旧写法只判 null，异常会冒到上层变成看不懂的系统文案。这里统一转成可读提示。
        val bytes = runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrElse { throw IOException(unreadableFileMessage(context), it) }
            ?: error(unreadableFileMessage(context))
        if (bytes.size > MAX_IMAGE_SOURCE_BYTES) error(imageLimitError(context, MAX_IMAGE_SOURCE_BYTES))
        val scaled = ImageDownscaler.downscale(bytes, mimeType)
        if (scaled.bytes.size > MAX_IMAGE_UPLOAD_BYTES) error(imageLimitError(context, MAX_IMAGE_UPLOAD_BYTES))
        fileAccess.writeBytes(containerPath, bytes, overwrite = true)
        sizeBytes = bytes.size.toLong()
        image = AgentImage(
            mimeType = scaled.mimeType,
            base64Data = Base64.getEncoder().encodeToString(scaled.bytes),
            path = containerPath
        )
    } else {
        // 普通附件流式落盘：不再整份读进内存，于是文件多大都不会顶爆堆
        sizeBytes = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                fileAccess.writeStream(containerPath, input, overwrite = true)
            }
        }.getOrElse { throw IOException(unreadableFileMessage(context), it) }
            ?: error(unreadableFileMessage(context))
        image = null
    }

    // 缩略图与图片数据需要本地文件：本地模式直接给宿主文件，远程模式下载到临时文件
    val localFile = fileAccess.copyToLocal(containerPath)

    UploadedWorkspaceFile(
        fileName = fileName,
        containerPath = containerPath,
        localPath = localFile.absolutePath,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        image = image
    )
}

private fun Context.displayName(uri: Uri): String {
    return runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index).orEmpty() else ""
        }.orEmpty()
    }.getOrDefault("")
}

private fun Context.contentSize(uri: Uri): Long? {
    // query 在某些 provider 上会抛（授权失效、cursor 列缺失等），
    // 这里只是「能拿到就拦超大图」的优化，拿不到就当未知，不该阻断上传。
    return runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) cursor.getLong(index) else null
        }
    }.getOrNull()
}

private fun sanitizeUploadFileName(name: String): String {
    val cleaned = name
        .map { ch -> if (ch.code < 32 || ch in "\\/:*?\"<>|") '_' else ch }
        .joinToString("")
        .trim()
        .trim('.')
    return cleaned.ifBlank { "upload" }.take(160)
}

private fun uniqueUploadName(fileAccess: FileAccessProvider, dir: String, fileName: String): String {
    if (!fileAccess.exists("$dir/$fileName")) return fileName

    val dotIndex = fileName.lastIndexOf('.')
    val stem = if (dotIndex > 0) fileName.substring(0, dotIndex) else fileName
    val extension = if (dotIndex > 0) fileName.substring(dotIndex) else ""
    var index = 1
    while (fileAccess.exists("$dir/$stem-$index$extension")) {
        index += 1
    }
    return "$stem-$index$extension"
}

/**
 * 把已落盘到 App 私有目录的分享文件搬进容器可见的工作区。
 *
 * 分享接收只能先存进 `filesDir/share_inbox/`（外部 uri 授权很快就失效），
 * 但那是宿主 App 的私有目录——容器里根本没有 `/data/user/0/...` 这个前缀，
 * 直接把宿主路径当 containerPath 写进消息文本，模型会报「文件不存在」。
 *
 * 和图片/附件上传走同一套落盘逻辑（写 [WorkspacePathMapper.CONTAINER_ROOT] 下的
 * `.nox/attachments`，该目录被 bind 进容器），模型才能真正读到。
 * 搬完删除暂存区的原文件，避免占双份空间。
 */
internal fun importSharedFileToWorkspace(
    source: File,
    fileName: String,
    fileAccess: FileAccessProvider,
    fallbackMimeType: String
): UploadedWorkspaceFile? {
    if (!source.exists() || source.length() <= 0L) return null
    val attachmentsDir = "${WorkspacePathMapper.CONTAINER_ROOT}/.nox/attachments"
    val safeName = sanitizeUploadFileName(fileName)
    val finalName = uniqueUploadName(fileAccess, attachmentsDir, safeName)
    val containerPath = "$attachmentsDir/$finalName"
    val mimeType = fallbackMimeType.ifBlank { "application/octet-stream" }

    return runCatching {
        source.inputStream().use { input ->
            fileAccess.writeStream(containerPath, input, overwrite = true)
        }
        val localFile = fileAccess.copyToLocal(containerPath)
        val size = localFile.length().takeIf { it > 0L } ?: source.length()
        source.delete()
        UploadedWorkspaceFile(
            fileName = finalName,
            containerPath = containerPath,
            localPath = localFile.absolutePath,
            mimeType = mimeType,
            sizeBytes = size,
            image = null
        )
    }.getOrNull()
}

private fun resolveImageMimeType(context: Context, uri: Uri, fileName: String): String {
    val mime = context.contentResolver.getType(uri)?.lowercase()
    if (mime != null && mime in SUPPORTED_IMAGE_MIME_TYPES) return mime

    val byExtension = when (fileName.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        else -> null
    }
    if (byExtension != null) return byExtension
    error(unsupportedImageTypeError(context))
}

private val SUPPORTED_IMAGE_MIME_TYPES = setOf(
    "image/jpeg",
    "image/png",
    "image/gif",
    "image/webp"
)

private const val MAX_IMAGE_UPLOAD_BYTES = 5L * 1024 * 1024
private const val MAX_IMAGE_SOURCE_BYTES = 40L * 1024 * 1024
internal const val MAX_PENDING_ATTACHMENTS = 8

internal fun formatBytes(bytes: Long): String {
    val kb = 1024.0
    val mb = kb * 1024.0
    return when {
        bytes >= mb -> String.format(java.util.Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(java.util.Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}

/**
 * 把已装应用的 APK 复制进工作区附件目录。
 *
 * 不走 copyUriToWorkspace：APK 在 /data/app 下，FileProvider 的 paths 不覆盖那里，
 * 生成 content:// 会直接抛 IllegalArgumentException。这里直接按文件流写入，
 * 也省掉一份大文件的重复拷贝。
 */
internal suspend fun uploadApkFile(
    apkPath: String,
    displayName: String,
    fileAccess: FileAccessProvider
): UploadedWorkspaceFile = withContext(Dispatchers.IO) {
    val source = File(apkPath)
    require(source.isFile && source.length() > 0L) { "应用安装包不可读" }

    val attachmentsDir = "${WorkspacePathMapper.CONTAINER_ROOT}/.nox/attachments"
    val safeName = sanitizeUploadFileName(displayName).let {
        if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk"
    }
    val fileName = uniqueUploadName(fileAccess, attachmentsDir, safeName)
    val containerPath = "$attachmentsDir/$fileName"

    val sizeBytes = source.inputStream().use { input ->
        fileAccess.writeStream(containerPath, input, overwrite = true)
    }
    val localFile = fileAccess.copyToLocal(containerPath)

    UploadedWorkspaceFile(
        fileName = fileName,
        containerPath = containerPath,
        localPath = localFile.absolutePath,
        mimeType = "application/vnd.android.package-archive",
        sizeBytes = sizeBytes,
        image = null
    )
}
