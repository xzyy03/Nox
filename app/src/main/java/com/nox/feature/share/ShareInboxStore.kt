package com.nox.feature.share

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.nox.core.util.FileLogger
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 外部分享进来的文件的暂存区。
 *
 * 分享 Activity 收到 `ACTION_SEND` 后把文件复制到 `filesDir/share_inbox/`，并追加一条
 * 记录到清单；聊天页挂载时读取清单、消费并删除记录，把附件预填进输入框。
 *
 * 走暂存而不是直接改 ViewModel：分享进来时聊天页可能还没组合（冷启动）或正在
 * 重建，直接往 ViewModel 塞会因为时序不同步丢数据。
 */
object ShareInboxStore {

    private const val TAG = "ShareInboxStore"
    private const val DIR_NAME = "share_inbox"
    private const val MANIFEST = "pending.json"

    /** 一条待预填的分享附件。 */
    data class Item(
        val fileName: String,
        val localPath: String,
        val mimeType: String,
        val sizeBytes: Long
    )

    private val manifestLock = Any()

    private fun dir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { mkdirs() }

    private fun manifestFile(context: Context): File = File(dir(context), MANIFEST)

    /**
     * 复制一个分享进来的 [uri] 到暂存区并登记。
     *
     * 复制而不是直接保存 uri：分享方（微信等）给的临时 uri 权限只在当前进程内有效，
     * 等用户回到聊天页、点发送时往往已经失效。
     */
    fun enqueue(context: Context, uri: Uri, displayName: String?, mimeType: String?): Boolean {
        return runCatching {
            val target = uniqueFile(dir(context), sanitizeName(displayName, mimeType))
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "无法打开分享文件" }
                target.outputStream().use { output -> input.copyTo(output) }
            }
            if (target.length() <= 0L) {
                target.delete()
                return@runCatching false
            }
            val item = Item(
                fileName = target.name,
                localPath = target.absolutePath,
                mimeType = mimeType.orEmpty().ifBlank { "application/octet-stream" },
                sizeBytes = target.length()
            )
            appendManifest(context, item)
            FileLogger.i(TAG, "已接收分享文件: ${target.name} (${target.length()} 字节)")
            true
        }.getOrElse {
            FileLogger.e(TAG, "接收分享文件失败", it)
            false
        }
    }

    /** 取出并清空清单：调用方拿到后负责把它们变成输入框附件。 */
    fun drain(context: Context): List<Item> {
        val file = manifestFile(context)
        if (!file.exists()) return emptyList()
        val items = synchronized(manifestLock) {
            val parsed = runCatching { parseManifest(file.readText()) }.getOrElse {
                FileLogger.e(TAG, "解析分享清单失败", it)
                emptyList()
            }
            file.delete()
            parsed
        }
        // 文件已被清理的条目直接丢弃，避免输入框里挂一个打不开的附件。
        val alive = items.filter { File(it.localPath).isFile }
        items.filterNot { it in alive }.forEach { runCatching { File(it.localPath).delete() } }
        return alive
    }
    private fun parseManifest(raw: String): List<Item> {
        if (raw.isBlank()) return emptyList()
        val array = JSONArray(raw)
        return buildList {
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                add(
                    Item(
                        fileName = obj.optString("fileName"),
                        localPath = obj.optString("localPath"),
                        mimeType = obj.optString("mimeType"),
                        sizeBytes = obj.optLong("sizeBytes")
                    )
                )
            }
        }
    }

    private fun appendManifest(context: Context, item: Item) {
        val file = manifestFile(context)
        synchronized(manifestLock) {
            val array = runCatching {
                if (file.exists()) JSONArray(file.readText().ifBlank { "[]" }) else JSONArray()
            }.getOrElse { JSONArray() }
            array.put(
                JSONObject().apply {
                    put("fileName", item.fileName)
                    put("localPath", item.localPath)
                    put("mimeType", item.mimeType)
                    put("sizeBytes", item.sizeBytes)
                }
            )
            file.writeText(array.toString())
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        val base = File(dir, name)
        if (!base.exists()) return base
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var index = 1
        while (true) {
            val candidate = File(dir, "$stem-$index$ext")
            if (!candidate.exists()) return candidate
            index++
        }
    }

    private fun sanitizeName(displayName: String?, mimeType: String?): String {
        val raw = displayName?.trim().orEmpty()
        val fallbackExt = mimeType?.substringAfterLast('/')?.substringBefore(';')?.trim().orEmpty()
        val name = raw.ifBlank {
            if (fallbackExt.isNotBlank()) "shared.$fallbackExt" else "shared"
        }
        // 去掉路径分隔符与可能的上溯片段，避免写到暂存目录之外。
        return name.replace('/', '_').replace('\\', '_').replace("..", "_").take(120)
    }

    /** 从分享 Intent 里取出所有可接收的 uri（支持 ACTION_SEND / SEND_MULTIPLE / VIEW 三条入口）。 */
    fun extractUris(intent: Intent): List<Uri> {
        val out = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { out.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { out.addAll(it) }
            }
            Intent.ACTION_VIEW -> {
                // 微信 / QQ 的「用其他应用打开」走这条，文件 uri 只在 data 里。
                intent.data?.let { out.add(it) }
            }
        }
        // 部分应用（含文件管理器）只填 ClipData 不带 EXTRA_STREAM。
        if (out.isEmpty()) {
            val clip = intent.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { out.add(it) }
                }
            }
        }
        return out.filter { it.scheme != null }
    }
}
