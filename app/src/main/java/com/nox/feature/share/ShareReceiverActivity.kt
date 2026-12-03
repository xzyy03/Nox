package com.nox.feature.share

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.nox.MainActivity
import com.nox.R
import com.nox.core.util.FileLogger

/**
 * 接收系统分享（`ACTION_SEND` / `ACTION_SEND_MULTIPLE`）的文件。
 *
 * 不直接把 intent-filter 挂在 MainActivity 上：启动图标是三个 activity-alias 共用
 * MainActivity，挂上去会让系统分享面板里出现三条同名条目。这里用一个不渲染 UI 的
 * 转交 Activity：收下文件 → 落到暂存区 → 拉起 MainActivity，由聊天页消费。
 */
class ShareReceiverActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = ShareInboxStore.extractUris(intent)
        if (uris.isEmpty()) {
            FileLogger.w(TAG, "分享 Intent 没有可用的 uri: ${intent?.action}")
            finish()
            return
        }

        var accepted = 0
        uris.forEach { uri ->
            val meta = readMeta(uri)
            if (ShareInboxStore.enqueue(this, uri, meta.first, meta.second)) accepted++
        }

        if (accepted > 0) {
            Toast.makeText(this, R.string.share_received, Toast.LENGTH_SHORT).show()
            // 用 NEW_TASK + CLEAR_TOP：App 在后台时直接切回来，已在聊天页则复用现有任务，
            // 不叠出第二个 MainActivity 实例。
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
            )
        } else {
            Toast.makeText(this, R.string.share_receive_failed, Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    /** 读取显示名与 MIME：分享方给的 uri 通常需要查询 ContentResolver 才能拿到文件名。 */
    private fun readMeta(uri: Uri): Pair<String?, String?> {
        val mime = contentResolver.getType(uri)
        val name = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index >= 0) cursor.getString(index) else null
                    } else null
                }
        }.getOrNull()
        return name to mime
    }

    private companion object {
        const val TAG = "ShareReceiver"
    }
}
