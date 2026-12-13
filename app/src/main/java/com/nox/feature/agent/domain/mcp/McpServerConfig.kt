package com.nox.feature.agent.domain.mcp

import java.security.MessageDigest
import kotlinx.serialization.Serializable

// 远程 HTTP（含 url）或本地 stdio（含 command）两种形态，由 isStdio 推断。
@Serializable
data class McpServerConfig(
    /** 展示名。可以含中文等任意字符；工具命名空间另用 [slug]。 */
    val name: String,
    /**
     * 拼进 `mcp__<slug>__<tool>` 的 ASCII 标识。
     *
     * 旧数据没有这个字段，读取时按 [name] 现算（见 [effectiveSlug]），
     * 因此中文名也能直接用，不必等一次迁移。
     */
    val slug: String? = null,
    val url: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val command: String? = null,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val enabled: Boolean = true,
    val disabledTools: Set<String> = emptySet(),
    val auth: McpAuthConfig? = null
) {
    val isStdio: Boolean get() = !command.isNullOrBlank()

    /** 实际用于工具命名空间的标识；旧数据回退到由 [name] 推导。 */
    val effectiveSlug: String get() = slug?.takeIf { it.isNotBlank() } ?: slugify(name)

    companion object {
        private val SLUG_REGEX = Regex("[a-z0-9_-]+")

        /** 展示名的限制：非空、不含会破坏配置的字符。中文、空格、点号都可以。 */
        private fun isValidDisplayName(name: String): Boolean =
            name.isNotBlank() && name.none { it == '\n' || it == '\r' || it == '\u0000' }

        /** 显式 slug 的限制：function-calling 只接受 ASCII 小写字母、数字、下划线与连字符。 */
        fun isValidSlug(slug: String): Boolean = SLUG_REGEX.matches(slug)

        fun isValidName(name: String): Boolean = isValidDisplayName(name)

        /**
         * 把任意展示名转成合法的工具命名空间标识。
         *
         * 中文没有通用的音译，整段会塌成 `_`；这时用名称的哈希补足后缀，
         * 保证多个中文名不会撞成同一个工具前缀（否则模型侧会看到重名工具）。
         */
        fun slugify(name: String): String {
            val ascii = buildString {
                name.trim().lowercase().forEach { ch ->
                    when {
                        ch in 'a'..'z' || ch in '0'..'9' -> append(ch)
                        ch == '_' || ch == '-' -> append(ch)
                        ch == ' ' || ch == '.' -> append('-')
                        else -> append('_')
                    }
                }
            }.trim('-', '_').replace(Regex("-{2,}"), "-")

            val meaningful = ascii.count { it != '_' }
            if (meaningful >= 2) return ascii.take(32)

            // 中文名（几乎全被替换成 _）用哈希区分，前缀保留一点可读性。
            val digest = MessageDigest.getInstance("SHA-1")
                .digest(name.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(8)
            return "srv-$digest"
        }
    }
}

/**
 * 远程 MCP server 的认证配置（仅 HTTP 形态有效）。目前只支持 OAuth；
 * 令牌与 client_secret 不入此结构，另存于 [com.nox.feature.agent.domain.mcp.auth.McpTokenStore]。
 */
@Serializable
data class McpAuthConfig(
    val type: String = TYPE_OAUTH,
    /** 预注册的 OAuth client_id；留空则尝试动态客户端注册。 */
    val clientId: String? = null,
    /** 覆盖发现到的授权服务器 issuer（例如资源元数据未声明时手动指定）。 */
    val authServer: String? = null,
    /** 显式请求的 scope；留空则按 401 挑战与元数据推导。 */
    val scopes: List<String>? = null
) {
    companion object {
        const val TYPE_OAUTH = "oauth"
    }
}
