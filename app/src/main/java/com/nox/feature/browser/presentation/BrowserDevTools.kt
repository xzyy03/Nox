package com.nox.feature.browser.presentation

import android.content.Context
import android.util.Base64
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** 一条网络抓包记录。 */
data class NetworkCaptureEntry(
    val id: Long,
    val timestamp: Long,
    val method: String,
    val url: String,
    /** 资源类别：xhr / fetch / document / script / stylesheet / image / other */
    val kind: String,
    val statusCode: Int = -1,
    val durationMs: Long = 0L,
    val requestHeaders: String = "",
    val requestBody: String = "",
    val responseHeaders: String = "",
    val responseBody: String = "",
    val finished: Boolean = false,
    val source: String = "native"
) {
    val isXhr: Boolean get() = kind == "xhr" || kind == "fetch"
}

/** 一段自动/手动执行的 JS 脚本配置（持久化到 SharedPreferences）。 */
data class BrowserScriptItem(
    val id: String,
    val name: String,
    /** 匹配关键字：为空或 "*" 匹配所有页面；否则 URL 包含该子串才注入。 */
    val matchPattern: String = "*",
    val code: String,
    val enabled: Boolean = true
)

/**
 * 浏览器开发者增强：网络抓包 + JS 注入脚本管理。
 *
 * 抓包分两层互补：
 * 1. 原生 `shouldInterceptRequest`：记录所有资源请求的 method / url / 资源类型（含图片、CSS、302 等 fetch hook 看不到的）；
 * 2. 注入页面 JS 的 fetch / XMLHttpRequest hook：记录 XHR 的请求体、响应状态码与响应体，通过
 *    [WebViewCompat.addWebMessageListener] 回传到 [onJsCaptureEvent]。在页面脚本执行前注入（不支持时回退 onPageStarted 注入）。
 */
class BrowserDevTools(private val appContext: Context) {

    private val prefs by lazy {
        appContext.getSharedPreferences("browser_devtools", Context.MODE_PRIVATE)
    }

    private val idSeq = AtomicLong(1L)

    private val _captures = MutableStateFlow<List<NetworkCaptureEntry>>(emptyList())
    val captures: StateFlow<List<NetworkCaptureEntry>> = _captures.asStateFlow()

    private val _captureEnabled = MutableStateFlow(false)
    val captureEnabled: StateFlow<Boolean> = _captureEnabled.asStateFlow()

    private val _scripts = MutableStateFlow(loadScripts())
    val scripts: StateFlow<List<BrowserScriptItem>> = _scripts.asStateFlow()

    /** tabId → 已注入的 ScriptHandler（document-start 注入） */
    private val scriptHandlers = mutableMapOf<String, MutableList<ScriptHandler>>()

    /** tabId → 已注入 hook 的页面 URL（避免同页重复注入 document-start 与 onPageStarted） */
    private val hookVersionInjected = mutableMapOf<String, String>()

    @Volatile
    private var enabledFlag: Boolean = false

    fun setCaptureEnabled(enabled: Boolean) {
        enabledFlag = enabled
        _captureEnabled.value = enabled
        if (enabled) {
            // 开启抓包时不清空历史，方便接着抓
        }
    }

    fun clearCaptures() {
        _captures.value = emptyList()
    }

    fun addNativeRequest(method: String, url: String, isDocument: Boolean = false) {
        if (!enabledFlag) return
        if (url.startsWith("data:") || url.startsWith("blob:") || url.startsWith("javascript:")) return
        val kind = if (isDocument) "document" else guessKindFromUrl(url)
        val entry = NetworkCaptureEntry(
            id = idSeq.getAndIncrement(),
            timestamp = System.currentTimeMillis(),
            method = method,
            url = url,
            kind = kind,
            source = "native"
        )
        appendEntry(entry)
    }

    /** 处理页面 JS 通过 WebMessageListener 发回的抓包 JSON。 */
    fun onJsCaptureEvent(rawMessage: String?) {
        if (!enabledFlag || rawMessage.isNullOrBlank()) return
        runCatching {
            val obj = JSONObject(rawMessage)
            val id = idSeq.getAndIncrement()
            val headersObj = obj.optJSONObject("requestHeaders")
            val resHeadersObj = obj.optJSONObject("responseHeaders")
            val bodyText = decodeMaybeBase64(obj.optString("responseBody", ""), obj.optBoolean("base64", false))
            val reqBody = obj.optString("requestBody", "")
            val entry = NetworkCaptureEntry(
                id = id,
                timestamp = obj.optLong("ts", System.currentTimeMillis()),
                method = obj.optString("method", "GET").uppercase(),
                url = obj.optString("url", ""),
                kind = obj.optString("kind", "xhr"),
                statusCode = obj.optInt("status", -1),
                durationMs = obj.optLong("duration", 0L),
                requestHeaders = formatHeaders(headersObj),
                requestBody = reqBody.take(MAX_BODY_CHARS),
                responseHeaders = formatHeaders(resHeadersObj),
                responseBody = bodyText.take(MAX_BODY_CHARS),
                finished = true,
                source = obj.optString("kind", "fetch")
            )
            // 合并原生记录中尚未完成的同 method+url 记录（优先更新最近 15 秒内未完成的那条），减少重复列表
            val current = _captures.value
            var matchIdx = -1
            var bestDiff = Long.MAX_VALUE
            current.forEachIndexed { idx, e ->
                if (!e.finished && e.method.equals(entry.method, ignoreCase = true) && e.url == entry.url) {
                    val diff = kotlin.math.abs(entry.timestamp - e.timestamp)
                    if (diff < bestDiff && diff <= 30_000L) {
                        bestDiff = diff
                        matchIdx = idx
                    }
                }
            }
            if (matchIdx >= 0) {
                val merged = current.toMutableList()
                merged[matchIdx] = entry.copy(id = merged[matchIdx].id)
                _captures.value = merged
            } else {
                appendEntry(entry)
            }
        }
    }

    private fun appendEntry(entry: NetworkCaptureEntry) {
        val next = _captures.value + entry
        _captures.value = if (next.size > MAX_CAPTURES) next.drop(next.size - MAX_CAPTURES) else next
    }

    /** 导出当前抓包记录为 JSON 文本（方便发给 AI 分析或保存查看）。 */
    fun exportCapturesJson(): String {
        val arr = JSONArray()
        _captures.value.forEach { e ->
            arr.put(
                JSONObject()
                    .put("time", java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date(e.timestamp)))
                    .put("method", e.method)
                    .put("status", e.statusCode)
                    .put("kind", e.kind)
                    .put("durationMs", e.durationMs)
                    .put("url", e.url)
                    .put("requestHeaders", e.requestHeaders)
                    .put("requestBody", e.requestBody)
                    .put("responseHeaders", e.responseHeaders)
                    .put("responseBody", e.responseBody)
            )
        }
        return arr.toString(2)
    }

    // ── 注入脚本管理 ──────────────────────────────────────────────────────

    private fun loadScripts(): List<BrowserScriptItem> {
        val raw = prefs.getString("user_scripts", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                BrowserScriptItem(
                    id = o.optString("id").ifBlank { "s$i" },
                    name = o.optString("name"),
                    matchPattern = o.optString("match", "*").ifBlank { "*" },
                    code = o.optString("code"),
                    enabled = o.optBoolean("enabled", true)
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun persistScripts(list: List<BrowserScriptItem>) {
        val arr = JSONArray()
        list.forEach { s ->
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("name", s.name)
                    .put("match", s.matchPattern)
                    .put("code", s.code)
                    .put("enabled", s.enabled)
            )
        }
        prefs.edit().putString("user_scripts", arr.toString()).apply()
        _scripts.value = list
    }

    fun upsertScript(item: BrowserScriptItem) {
        val list = _scripts.value.toMutableList()
        val idx = list.indexOfFirst { it.id == item.id }
        if (idx >= 0) list[idx] = item else list.add(item)
        persistScripts(list)
    }

    fun deleteScript(id: String) {
        persistScripts(_scripts.value.filterNot { it.id == id })
    }

    fun toggleScript(id: String) {
        persistScripts(_scripts.value.map { if (it.id == id) it.copy(enabled = !it.enabled) else it })
    }

    /** 当前页面 URL 命中的已启用脚本。 */
    fun matchingScripts(url: String): List<BrowserScriptItem> =
        _scripts.value.filter { s ->
            s.enabled && s.code.isNotBlank() && run {
                val p = s.matchPattern.trim()
                p.isEmpty() || p == "*" || url.contains(p, ignoreCase = true)
            }
        }

    /**
     * 拼出一段适用于当前 URL 的合并注入脚本。
     * 注意：document-start 阶段 document.body 还不存在，因此用户脚本必须等 DOMContentLoaded
     * （DOM 就绪）后再执行；用 location.href + 文档级标记防重，避免 onPageFinished 兜底时重复执行。
     */
    fun buildCombinedScriptForUrl(url: String): String {
        val matched = matchingScripts(url)
        if (matched.isEmpty()) return ""
        return buildString {
            append("(function(){")
            append("if (document.documentElement.dataset.noxAutoJsRan === location.href) return; ")
            append("document.documentElement.dataset.noxAutoJsRan = location.href;")
            append("function runScripts(){")
            matched.forEach { sc ->
                // 脚本 id 只含字母数字下划线，防止引号注入
                val safeId = sc.id.replace(Regex("[^A-Za-z0-9_]"), "_")
                append("try{(async function(){\n")
                append(sc.code)
                append("\n})().catch(function(e){console.error('[NoxScript:$safeId]', e)});}catch(e){console.error('[NoxScript:$safeId]', e);}\n")
            }
            append("}")
            append("if (document.readyState === 'loading') { document.addEventListener('DOMContentLoaded', runScripts, {once:true}); } else { runScripts(); }")
            append("})();")
        }
    }

    /**
     * 标记当前文档已执行过某条自动脚本（AI script_add 立即执行后调用），
     * 防止紧接着的 onPageFinished 兜底再把自动脚本跑一遍。
     */
    fun autoScriptDedupMarkerScript(): String =
        "try { if (document.documentElement) document.documentElement.dataset.noxAutoJsRan = location.href; } catch (e) {}"


    // ── WebView 注入辅助（由 BrowserManager 在配置与页面生命周期调用） ────────

    fun attachToWebView(webView: android.webkit.WebView, tabId: String, onCaptureMessage: (String) -> Unit) {
        // 用 WebMessageListener 在页面 JS 之前建立通信通道，不暴露原生 Java 方法给网页调用
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            runCatching {
                WebViewCompat.addWebMessageListener(
                    webView,
                    CAPTURE_BRIDGE_NAME,
                    setOf("*"),
                    object : WebViewCompat.WebMessageListener {
                        override fun onPostMessage(
                            view: android.webkit.WebView,
                            message: WebMessageCompat,
                            sourceOrigin: android.net.Uri,
                            isMainFrame: Boolean,
                            replyProxy: androidx.webkit.JavaScriptReplyProxy
                        ) {
                            if (message.type == WebMessageCompat.TYPE_STRING) {
                                onCaptureMessage(message.data.orEmpty())
                            }
                        }
                    }
                )
            }
        }
    }

    /**
     * 刷新某个 WebView 的「document-start」注入内容（抓包 hook + 匹配当前 URL 的脚本）。
     * 每次导航或抓包开关变化时重新设置，旧的 ScriptHandler 先移除。
     */
    fun refreshDocumentStartScripts(webView: android.webkit.WebView, tabId: String, currentUrl: String) {
        val old = scriptHandlers.remove(tabId)
        old?.forEach { runCatching { it.remove() } }

        val supported = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (!supported) return

        val parts = mutableListOf<String>()
        if (enabledFlag) parts.add(CAPTURE_HOOK_SCRIPT)
        val auto = buildCombinedScriptForUrl(currentUrl)
        if (auto.isNotBlank()) parts.add(auto)
        if (parts.isEmpty()) {
            hookVersionInjected.remove(tabId)
            return
        }
        runCatching {
            val handler = WebViewCompat.addDocumentStartJavaScript(webView, parts.joinToString("\n"), setOf("*"))
            scriptHandlers[tabId] = mutableListOf(handler)
        }
    }

    fun releaseWebView(tabId: String) {
        scriptHandlers.remove(tabId)?.forEach { runCatching { it.remove() } }
        hookVersionInjected.remove(tabId)
    }

    fun onTabUrlChanged(webView: android.webkit.WebView, tabId: String, newUrl: String) {
        val prev = hookVersionInjected[tabId]
        if (prev != newUrl) {
            hookVersionInjected[tabId] = newUrl
            refreshDocumentStartScripts(webView, tabId, newUrl)
        }
    }

    /** onPageStarted 时兜底注入（用于不支持 DOCUMENT_START_SCRIPT 的 WebView，或同页导航）。 */
    fun buildPageStartHookScript(): String = if (enabledFlag) CAPTURE_HOOK_SCRIPT else ""

    private fun guessKindFromUrl(url: String): String {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".js") || path.endsWith(".mjs") -> "script"
            path.endsWith(".css") -> "stylesheet"
            path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
                path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".svg") ||
                path.endsWith(".ico") || path.endsWith(".avif") -> "image"
            path.endsWith(".woff") || path.endsWith(".woff2") || path.endsWith(".ttf") || path.endsWith(".otf") -> "font"
            path.endsWith(".mp4") || path.endsWith(".m3u8") || path.endsWith(".mp3") ||
                path.endsWith(".webm") || path.endsWith(".ts") || path.endsWith(".flv") -> "media"
            else -> "other"
        }
    }

    private fun decodeMaybeBase64(value: String, isBase64: Boolean): String {
        if (!isBase64 || value.isBlank()) return value
        return runCatching {
            String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrDefault(value)
    }

    private fun formatHeaders(obj: JSONObject?): String {
        if (obj == null) return ""
        val sb = StringBuilder()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            sb.append(k).append(": ").append(obj.optString(k, "")).append("\n")
        }
        return sb.toString().trim()
    }

    companion object {
        const val CAPTURE_BRIDGE_NAME = "__noxCaptureBridge"
        private const val MAX_CAPTURES = 400
        private const val MAX_BODY_CHARS = 120_000

        /**
         * 页面内 hook：包装 fetch 与 XMLHttpRequest，捕获请求/响应头与响应体，通过 WebMessageListener 回传。
         * 做了幂等保护（`__noxCaptureHooked`），不会因重复注入导致双重包装。
         */
        val CAPTURE_HOOK_SCRIPT: String = """
(function() {
  if (window.__noxCaptureHooked) return;
  window.__noxCaptureHooked = true;
  function post(payload) {
    try {
      if (window.__noxCaptureBridge && window.__noxCaptureBridge.postMessage) {
        window.__noxCaptureBridge.postMessage(JSON.stringify(payload));
      }
    } catch (e) {}
  }
  function parseHeaderLines(str) {
    var out = {};
    if (!str) return out;
    str.split('\r\n').forEach(function(line) {
      var idx = line.indexOf(':');
      if (idx > 0) out[line.slice(0, idx).trim()] = line.slice(idx + 1).trim();
    });
    return out;
  }
  function bodyToString(b) {
    if (b == null) return '';
    try {
      if (typeof b === 'string') return b;
      if (b instanceof URLSearchParams) return b.toString();
      if (b instanceof FormData) {
        var parts = [];
        b.forEach(function(v, k) { parts.push(k + '=' + (typeof v === 'string' ? v : '[File:' + (v.name || 'blob') + ']')); });
        return parts.join('&');
      }
      if (b instanceof ArrayBuffer || ArrayBuffer.isView(b)) return '[Binary ' + (b.byteLength || 0) + ' bytes]';
      return JSON.stringify(b);
    } catch (e) { return String(b); }
  }

  var origFetch = window.fetch;
  if (origFetch) {
    window.fetch = function(input, init) {
      var start = Date.now();
      var url = (typeof input === 'string') ? input : (input && input.url ? input.url : String(input));
      var method = (init && init.method) ? init.method : ((input && input.method) ? input.method : 'GET');
      var reqHeaders = {};
      try {
        var h = (init && init.headers) ? init.headers : ((input && input.headers) ? input.headers : null);
        if (h) {
          if (typeof h.forEach === 'function') h.forEach(function(v, k) { reqHeaders[k] = v; });
          else if (Array.isArray(h)) h.forEach(function(p) { reqHeaders[p[0]] = p[1]; });
          else Object.assign(reqHeaders, h);
        }
      } catch (e) {}
      var reqBody = bodyToString(init && init.body);
      return origFetch.apply(this, arguments).then(function(resp) {
        var clone = resp.clone();
        var hdrs = {};
        try { clone.headers.forEach(function(v, k) { hdrs[k] = v; }); } catch (e) {}
        var status = clone.status;
        var finalUrl = clone.url || url;
        return clone.text().then(function(text) {
          post({ method: String(method).toUpperCase(), url: finalUrl, kind: 'fetch', status: status,
                 duration: Date.now() - start, ts: start, requestHeaders: reqHeaders, requestBody: reqBody,
                 responseHeaders: hdrs, responseBody: text.slice(0, 240000) });
          return resp;
        }).catch(function() {
          post({ method: String(method).toUpperCase(), url: finalUrl, kind: 'fetch', status: status,
                 duration: Date.now() - start, ts: start, requestHeaders: reqHeaders, requestBody: reqBody, responseHeaders: hdrs });
          return resp;
        });
      }).catch(function(err) {
        post({ method: String(method).toUpperCase(), url: url, kind: 'fetch', status: 0, error: String(err),
               duration: Date.now() - start, ts: start, requestHeaders: reqHeaders, requestBody: reqBody });
        throw err;
      });
    };
  }

  var origOpen = XMLHttpRequest.prototype.open;
  var origSend = XMLHttpRequest.prototype.send;
  var origSetHeader = XMLHttpRequest.prototype.setRequestHeader;
  XMLHttpRequest.prototype.open = function(method, url) {
    this.__noxMethod = method;
    this.__noxUrl = String(url);
    this.__noxHeaders = {};
    return origOpen.apply(this, arguments);
  };
  XMLHttpRequest.prototype.setRequestHeader = function(name, value) {
    try { if (this.__noxHeaders) this.__noxHeaders[name] = value; } catch (e) {}
    return origSetHeader.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function(body) {
    var xhr = this;
    if (xhr.__noxTracked) return origSend.apply(this, arguments);
    xhr.__noxTracked = true;
    var start = Date.now();
    var reqBody = bodyToString(body);
    xhr.addEventListener('loadend', function() {
      var text = '';
      try {
        if (!xhr.responseType || xhr.responseType === 'text') text = xhr.responseText || '';
        else text = '[responseType=' + xhr.responseType + ']';
      } catch (e) {}
      post({ method: String(xhr.__noxMethod || 'GET').toUpperCase(), url: xhr.__noxUrl || xhr.responseURL || '',
             kind: 'xhr', status: xhr.status, duration: Date.now() - start, ts: start,
             requestHeaders: xhr.__noxHeaders || {}, requestBody: reqBody,
             responseHeaders: parseHeaderLines(xhr.getAllResponseHeaders()), responseBody: (text || '').slice(0, 240000) });
    });
    return origSend.apply(this, arguments);
  };
})();
""".trimIndent()
    }
}
