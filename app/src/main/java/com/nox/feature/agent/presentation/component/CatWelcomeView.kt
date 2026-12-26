package com.nox.feature.agent.presentation.component

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.nox.R
import com.nox.core.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

private const val HITOKOTO_URL = "https://v1.hitokoto.cn/?c=k&encode=text"

/**
 * 空会话欢迎页：小猫插画 + 分割线 + 一言（古典诗词）。
 *
 * 三点布局都在这一块里，整体相对输入框上方的可视区居中，略向下偏一点（避开顶栏视觉重量），
 * 点开 App 就是截图里那种「小猫居中趴在桌面、下方一句诗」的状态：
 * - 小猫宽 156dp（原稿约 190dp，缩小一圈）；
 * - 分割线保留，画在猫与文字中间；
 * - 一言从 hitokoto 拉取纯文本，点文字立即换下一条；请求中文字变淡，失败保留旧句并可重试。
 */
@Composable
internal fun CatWelcomeContent(
    modifier: Modifier = Modifier,
    bottomReserve: androidx.compose.ui.unit.Dp = 0.dp
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // OkHttpClient 只建一次，连接池复用；5 秒超时不阻塞页面
    val client = remember {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    var quote by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var reloadTick by remember { mutableIntStateOf(0) }

    // 首次进入自动拉一条；reloadTick 递增即手动刷新
    androidx.compose.runtime.LaunchedEffect(reloadTick) {
        loading = true
        val fetched = withContext(Dispatchers.IO) {
            runCatching {
                client.newCall(
                    Request.Builder()
                        .url(HITOKOTO_URL)
                        .header("Accept", "text/plain")
                        .build()
                ).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching null
                    resp.body?.string()?.trim()?.takeIf { it.isNotBlank() && it.length <= 140 }
                }
            }.getOrNull()
        }
        if (fetched != null) quote = fetched
        loading = false
    }

    val isDark = androidx.compose.foundation.isSystemInDarkTheme()

    Box(
        modifier = modifier
            .fillMaxSize()
            // 给底部悬浮输入框让位：不让出的部分里做居中，整体就在「顶栏与输入框之间」正中
            .padding(bottom = bottomReserve),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                // 向上微调一点视觉重心，避免顶栏重底部轻导致看着偏低
                .offset(y = (-28).dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Image(
                painter = painterResource(id = R.drawable.cat_desk_mascot),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                // 深色模式下 RGB 反相（alpha 不变）：深灰描边变浅灰，白底仍是透明
                colorFilter = if (isDark) ColorFilter.colorMatrix(InvertColorMatrix) else null,
                modifier = Modifier.width(156.dp)
            )

            Spacer(Modifier.height(Spacing.lg))

            // 保留的分割线：居中、宽 210dp、1dp 浅灰圆角
            Box(
                modifier = Modifier
                    .width(210.dp)
                    .height(1.dp)
                    .clip(RoundedCornerShape(1.dp))
                    .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.22f))
            )

            Spacer(Modifier.height(Spacing.lg))

            Box(
                modifier = Modifier
                    .widthIn(max = 300.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        if (!loading) reloadTick++
                    }
                    .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = when {
                        quote != null -> quote!!
                        loading -> stringResource(R.string.welcome_quote_loading)
                        else -> stringResource(R.string.welcome_quote_tap_hint)
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (quote != null) {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (loading) 0.45f else 0.92f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                    },
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/** RGB 反相、Alpha 保留：猫抠图是深线稿+透明白底，反相后线稿变浅，深底下清晰可见。 */
private val InvertColorMatrix = ColorMatrix(
    floatArrayOf(
        -1f, 0f, 0f, 0f, 255f,
        0f, -1f, 0f, 0f, 255f,
        0f, 0f, -1f, 0f, 255f,
        0f, 0f, 0f, 1f, 0f
    )
)
