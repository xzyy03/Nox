package com.nox.feature.agent.domain.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** MCP 命名：拼给模型的工具名必须符合 function-calling 规范（^[a-zA-Z0-9_-]{1,64}$）。 */
class McpNamingTest {

    private val functionCallingName = Regex("[a-zA-Z0-9_-]{1,64}")

    @Test
    fun nonAsciiServerName_isSanitizedToAscii() {
        val name = McpTool.buildNamespacedName("淘宝", "query")
        assertTrue(name, functionCallingName.matches(name))
    }

    @Test
    fun nonAsciiToolName_isSanitizedToAscii() {
        val name = McpTool.buildNamespacedName("github", "查询仓库")
        assertTrue(name, functionCallingName.matches(name))
    }

    @Test
    fun asciiNames_areKeptAsIs() {
        assertEquals("mcp__github__list-issues", McpTool.buildNamespacedName("github", "list-issues"))
    }

    @Test
    fun longName_staysWithinLimit() {
        val name = McpTool.buildNamespacedName("a".repeat(80), "b".repeat(80))
        assertEquals(64, name.length)
        assertTrue(name, functionCallingName.matches(name))
    }

    @Test
    fun serverNameValidation_acceptsAnyDisplayName() {
        // 展示名可以含中文和空格；只有空白名与控制字符不行。
        // 工具命名空间用的是 slug，不是这个名字。
        assertTrue(McpServerConfig.isValidName("github"))
        assertTrue(McpServerConfig.isValidName("my-server_1"))
        assertTrue(McpServerConfig.isValidName("淘宝"))
        assertTrue(McpServerConfig.isValidName("my server"))
        assertFalse(McpServerConfig.isValidName(""))
        assertFalse(McpServerConfig.isValidName("   "))
        assertFalse(McpServerConfig.isValidName("bad\nname"))
    }

    @Test
    fun slugify_makesFunctionCallingSafeNamespace() {
        // 中文没有通用音译，整段会塌成下划线，靠哈希后缀区分不同名字。
        val a = McpServerConfig.slugify("淘宝")
        val b = McpServerConfig.slugify("京东")
        assertTrue(a, functionCallingName.matches(a))
        assertTrue(b, functionCallingName.matches(b))
        assertFalse("不同中文名不应撞成同一个 slug", a == b)

        // ASCII 名字走可读的归一化。
        assertEquals("github", McpServerConfig.slugify("GitHub"))
        assertEquals("my-server", McpServerConfig.slugify("My Server"))
        assertEquals("mcp-server", McpServerConfig.slugify("mcp-server"))

        // 同一名字多次调用必须稳定，否则工具名会反复变化。
        assertEquals(a, McpServerConfig.slugify("淘宝"))
    }

    @Test
    fun effectiveSlug_prefersExplicitAndFallsBackToName() {
        val withSlug = McpServerConfig(name = "淘宝", slug = "taobao")
        assertEquals("taobao", withSlug.effectiveSlug)

        // 旧数据没有 slug 字段，读的时候现算。
        val legacy = McpServerConfig(name = "淘宝")
        assertEquals(McpServerConfig.slugify("淘宝"), legacy.effectiveSlug)
    }
}