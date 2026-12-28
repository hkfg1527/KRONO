package com.example.myapplication.agent.toolbox

import android.content.Context
import android.text.Html
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.mcp.McpEndpointPolicy
import com.example.myapplication.agent.mcp.McpEndpointVerdict
import com.example.myapplication.agent.mcp.McpHttpTransport
import com.example.myapplication.agent.net.NetworkGate
import org.json.JSONObject
import java.net.URI

internal object PageReader {
    fun fetch(context: Context, prefs: AgentPreferences?, args: JSONObject): JSONObject {
        val url = args.optString("url").trim()
        val uri = runCatching { URI(url) }.getOrNull()
        val endpoint = (McpEndpointPolicy.parse(url) as? McpEndpointVerdict.Accept)?.endpoint
        if (url.length > 2048 || uri == null || uri.rawUserInfo != null || uri.port == 0 ||
            endpoint == null || endpoint.scheme != "https" || endpoint.port != 443 || endpoint.isLoopback) {
            return JSONObject().put("status", "error").put("error_type", "unsafe_url")
                .put("message", "仅支持公开的 HTTPS 网页，端口 443，不接受凭据或内网地址")
        }
        check(prefs?.wifiOnlyRequests != true || NetworkGate.hasWifiNetwork(context)) { NetworkGate.WIFI_ONLY_ERROR }
        val proxy = prefs?.providerProfiles()?.active()?.proxyUrl.orEmpty().ifBlank { prefs?.proxyUrl.orEmpty() }
        check(proxy.isBlank()) { "网页阅读暂不支持代理，已阻止绕过代理直连" }
        val offset = args.optInt("offset", 0)
        require(offset in 0..65536)
        val encoded = URI(uri.toASCIIString())
        val page = McpHttpTransport().readPublicPage(endpoint.copy(path = encoded.rawPath.ifEmpty { "/" },
            query = encoded.rawQuery))
        check(page.status in 200..299) { "HTTP ${page.status}，不自动跟随跳转" }
        val type = page.contentType?.substringBefore(';')?.trim()?.lowercase()
        val text = when (type) {
            "text/html" -> {
                val visible = page.body.replace(Regex("(?is)<(script|style)\\b[^>]*>.*?</\\1\\s*>"), " ")
                Html.fromHtml(visible, Html.FROM_HTML_MODE_COMPACT).toString()
                    .replace(Regex("\\s+"), " ").trim()
            }
            "text/plain", "text/markdown", "application/json" -> page.body
            else -> error("不支持的网页格式")
        }
        require(text.isNotBlank() && offset <= text.length) { "页面没有可读内容或偏移量超出范围" }
        val end = minOf(offset + 3000, text.length)
        return JSONObject().put("status", "success").put("url", endpoint.url)
            .put("untrusted_text", text.substring(offset, end)).put("source_truncated", page.body.endsWith("…[truncated]"))
            .put("next_offset", if (end < text.length) end else JSONObject.NULL)
            .put("summary", "已读取网页 ${end - offset} 字符")
    }
}
