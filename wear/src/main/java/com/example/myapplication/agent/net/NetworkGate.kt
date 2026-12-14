package com.example.myapplication.agent.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.myapplication.agent.remote.ConsoleJson
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL

internal object NetworkGate {

    const val WIFI_ONLY_ERROR = "已开启「仅 WiFi 请求」：当前没有可用的 WiFi 网络"

    fun hasWifiNetwork(context: Context?): Boolean {
        if (context == null) return true
        return try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val capabilities = manager?.getNetworkCapabilities(manager.activeNetwork)
            capabilities == null || (
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                )
        } catch (_: Exception) {
            true
        }
    }

    fun parseProxy(proxyUrl: String?): Proxy? {
        val raw = proxyUrl?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val host = uri.host?.trim().orEmpty()
        if (host.isEmpty()) return null
        val scheme = uri.scheme?.lowercase().orEmpty()
        val type = when {
            scheme.startsWith("socks") -> Proxy.Type.SOCKS
            scheme == "http" || scheme == "https" -> Proxy.Type.HTTP
            else -> return null
        }
        val port = when {
            uri.port in 1..65535 -> uri.port
            type == Proxy.Type.SOCKS -> 1080
            scheme == "https" -> 443
            else -> 80
        }
        return Proxy(type, InetSocketAddress(host, port))
    }

    fun openConnection(url: URL, proxyUrl: String? = null): HttpURLConnection {
        val host = url.host?.lowercase().orEmpty()
        val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "::1"
        val proxy = if (isLoopback) null else parseProxy(proxyUrl)
        return (if (proxy != null) url.openConnection(proxy) else url.openConnection()) as HttpURLConnection
    }

    fun parseHeadersJson(rawJson: String?): Map<String, String> {
        val trimmed = rawJson?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "{}") return emptyMap()
        val obj = ConsoleJson.parseObject(trimmed) ?: return emptyMap()
        val out = LinkedHashMap<String, String>(obj.size)
        for ((k, v) in obj) {
            val key = k.trim()
            val value = v?.toString()?.trim().orEmpty()
            if (key.isNotEmpty() && value.isNotEmpty() && !key.contains('\r') && !key.contains('\n') &&
                !value.contains('\r') && !value.contains('\n')
            ) {
                out[key] = value
            }
        }
        return out
    }
}
