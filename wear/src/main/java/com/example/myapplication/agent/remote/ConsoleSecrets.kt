package com.example.myapplication.agent.remote

/**
 * 控制台里的真实凭据：只在写入路径上落库，任何响应都只能给掩码。
 *
 * 掩码必须能被服务端自己认出来。网页把 /api/state 里的掩码塞进 input，用户改了别的字段后
 * 一次保存就会把掩码当新密钥写回，真钥当场被毁（ISSUES C2）——识别"这是我自己发的掩码"
 * 是服务端的职责，不能指望前端记得。
 */
object ConsoleSecrets {

    /** 响应里必须遮挡的键，与 ConsoleFields 的规范键同名。 */
    val KEYS: List<String> = listOf("apiKey", "baiduApiKey", "baiduSecretKey")

    const val ELLIPSIS: Char = '\u2026'

    fun isSecret(key: String): Boolean = KEYS.any { it == key }

    /**
     * 展示用掩码：任何非空值都不回明文。
     *
     * 不能复用 [ConsoleToken.mask]——那个是给 4 位访问码写的，短值直接回原样，
     * 拿去遮 4 位的密钥等于不遮。
     */
    fun mask(value: String?): String {
        val text = value.orEmpty()
        return when {
            text.isEmpty() -> ""
            text.length >= 12 -> text.take(4) + ELLIPSIS + text.takeLast(4)
            else -> ELLIPSIS.toString()
        }
    }

    /** 回传值是不是服务端自己发出的掩码（省略号风格，或前端惯用的 sk-****abcd 风格）。 */
    fun isMaskEcho(candidate: String, live: String?): Boolean {
        if (candidate.isEmpty()) return false
        if (candidate == mask(live)) return true
        if (candidate.indexOf(ELLIPSIS) >= 0) return true
        return candidate.contains("**")
    }

    fun isSensitiveHeaderName(name: String): Boolean {
        val lower = name.trim().lowercase()
        if (lower.isEmpty()) return false
        return lower in setOf(
            "authorization",
            "proxy-authorization",
            "x-api-key",
            "api-key",
            "x-auth-token",
            "x-access-token",
            "cookie",
            "set-cookie",
        ) || lower.contains("secret") ||
            lower.contains("token") ||
            lower.contains("password") ||
            lower.contains("apikey") ||
            lower.contains("api-key") ||
            lower.contains("api_key")
    }

    fun maskHeadersJson(rawJson: String): String {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return rawJson
        val map = ConsoleJson.parseObject(trimmed) ?: return rawJson
        var changed = false
        val masked = LinkedHashMap<String, Any?>(map.size)
        for ((k, v) in map) {
            if (v is String && v.isNotEmpty() && isSensitiveHeaderName(k)) {
                masked[k] = mask(v)
                changed = true
            } else {
                masked[k] = v
            }
        }
        return if (changed) ConsoleJson.write(masked) else rawJson
    }

    fun restoreHeadersJson(incoming: Any, liveRaw: String?): Any {
        val liveMap = liveRaw?.trim()?.takeIf { it.isNotEmpty() }?.let { ConsoleJson.parseObject(it) }.orEmpty()
        val incomingMap = when (incoming) {
            is Map<*, *> -> incoming
            is String -> ConsoleJson.parseObject(incoming.trim()) ?: return incoming
            else -> return incoming
        }
        if (liveMap.isEmpty() || incomingMap.isEmpty()) return incoming
        val merged = LinkedHashMap<String, Any?>(incomingMap.size)
        for ((kRaw, vRaw) in incomingMap) {
            val k = kRaw?.toString() ?: continue
            val liveVal = liveMap[k] as? String
            val restored = if (vRaw is String && liveVal != null && isSensitiveHeaderName(k) && isMaskEcho(vRaw, liveVal)) {
                liveVal
            } else {
                vRaw
            }
            merged[k] = restored
        }
        return if (incoming is String) ConsoleJson.write(merged) else merged
    }

    fun maskProviderProfiles(raw: Any?): Any? {
        val list = raw as? List<*> ?: return raw
        return list.map { entry ->
            val map = entry as? Map<*, *> ?: return@map entry
            val out = LinkedHashMap<String, Any?>(map.size)
            for ((kRaw, v) in map) {
                val key = kRaw?.toString() ?: continue
                out[key] = when (key) {
                    "apiKey" -> if (v is String) mask(v) else v
                    "apiKeys" -> if (v is List<*>) {
                        v.map { item -> if (item is String && item.isNotEmpty()) mask(item) else item }
                    } else v
                    "customHeadersJson" -> when (v) {
                        is String -> maskHeadersJson(v)
                        is Map<*, *> -> ConsoleJson.parseObject(maskHeadersJson(ConsoleJson.write(v))) ?: v
                        else -> v
                    }
                    else -> v
                }
            }
            out
        }
    }

    fun restoreProviderProfiles(incoming: List<*>, liveRaw: Any?): List<Any?> {
        val liveByName = (liveRaw as? List<*>)
            .orEmpty()
            .mapNotNull { it as? Map<*, *> }
            .associateBy { (it["name"] as? String)?.trim().orEmpty() }
        return incoming.map { item ->
            val row = item as? Map<*, *> ?: return@map item
            val name = (row["name"] as? String)?.trim().orEmpty()
            val live = liveByName[name]
            val out = LinkedHashMap<String, Any?>(row.size)
            for ((kRaw, v) in row) {
                val k = kRaw?.toString() ?: continue
                out[k] = when {
                    k == "apiKeys" && v is List<*> -> {
                        val liveKeys = (live?.get("apiKeys") as? List<*>)
                            .orEmpty()
                            .mapNotNull { it as? String }
                        v.mapIndexed { idx, rawKey ->
                            val candidate = rawKey as? String ?: return@mapIndexed rawKey
                            val direct = liveKeys.getOrNull(idx)
                            when {
                                direct != null && mask(direct) == candidate -> direct
                                isMaskEcho(candidate, direct) && direct != null -> direct
                                else -> liveKeys.firstOrNull { mask(it) == candidate } ?: candidate
                            }
                        }
                    }
                    k == "customHeadersJson" && v != null -> {
                        val liveHdr = when (val lh = live?.get("customHeadersJson")) {
                            is String -> lh
                            is Map<*, *> -> ConsoleJson.write(lh)
                            else -> null
                        }
                        restoreHeadersJson(v, liveHdr)
                    }
                    else -> v
                }
            }
            out
        }
    }
}
