package com.nox.feature.agent.domain.mcp

import java.io.BufferedReader
import java.io.StringReader
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * SSE 事件提取的边界条件。
 *
 * 重点覆盖**空 data 心跳帧**：SSE 规范允许服务端发 `data:` 后什么都没有来保活，
 * 早先的实现对任何 `data:` 行都 append('\n')，空心跳让缓冲区变成 "\n"（不再为空），
 * 紧跟的空行被误判成「事件结束」，返回空串给 JSON 解析器报 EOF。
 * 真实 MCP 服务（尤其经过反向代理的）常带这种心跳，问题只在特定服务上偶发。
 */
class ExtractSseJsonTest {

    private fun extract(raw: String): String? =
        StreamableHttpTransport(endpoint = "https://example.invalid/mcp", client = OkHttpClient())
            .extractSseJson(BufferedReader(StringReader(raw)))

    @Test
    fun heartbeatBeforeResponse_isSkipped() {
        val raw = buildString {
            appendLine("data:")
            appendLine()
            appendLine("event: message")
            appendLine("""data: {"jsonrpc":"2.0","id":1,"result":{"ok":true}}""")
            appendLine()
        }
        // 修复前这里会返回 ""，导致 "响应 JSON 解析失败: EOF"
        assertEquals("""{"jsonrpc":"2.0","id":1,"result":{"ok":true}}""", extract(raw))
    }

    @Test
    fun multipleHeartbeats_areSkipped() {
        val raw = buildString {
            appendLine("data:")
            appendLine()
            appendLine("data:")
            appendLine()
            appendLine(": comment only")
            appendLine()
            appendLine("""data: {"id":2}""")
            appendLine()
        }
        assertEquals("""{"id":2}""", extract(raw))
    }

    @Test
    fun onlyHeartbeats_returnsNull() {
        val raw = buildString {
            appendLine("data:")
            appendLine()
            appendLine("data:")
            appendLine()
        }
        // 没有任何真实负载时返回 null，让调用方继续等待而不是去解析空串
        assertNull(extract(raw))
    }

    @Test
    fun plainEvent_stillParsed() {
        val raw = buildString {
            appendLine("""data: {"id":3}""")
            appendLine()
        }
        assertNotNull(extract(raw))
        assertEquals("""{"id":3}""", extract(raw))
    }

    @Test
    fun multilineData_isJoinedWithNewline() {
        val raw = buildString {
            appendLine("""data: {"id":4,""")
            appendLine("""data: "result":{}}""")
            appendLine()
        }
        // JSON 允许空白，换行拼接后仍可解析
        assertEquals("{\"id\":4,\n\"result\":{}}", extract(raw))
    }

    @Test
    fun dataWithoutTrailingBlankLine_isReturned() {
        val raw = """data: {"id":5}"""
        assertEquals("""{"id":5}""", extract(raw))
    }

    @Test
    fun emptyReader_returnsNull() {
        assertNull(extract(""))
    }
}
