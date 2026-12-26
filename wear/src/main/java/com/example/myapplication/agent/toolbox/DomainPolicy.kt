package com.example.myapplication.agent.toolbox

import com.example.myapplication.agent.remote.ConsoleJson
import java.net.URI
import java.util.Locale

/** Evaluation outcome for [DomainPolicy]. */
enum class DomainVerdict {
    ALLOW,
    DENY_PRIVATE_OR_INVALID,
    DENY_BLOCKLIST,
    DENY_NOT_ALLOWLISTED
}

/** Structured decision returned by [DomainPolicy]. */
data class DomainDecision(
    val verdict: DomainVerdict,
    val normalizedHost: String?,
    val matchedRule: String? = null,
    val reason: String
) {
    val allowed: Boolean get() = verdict == DomainVerdict.ALLOW
}

/**
 * Pure host allowlist/blocklist policy with unconditional SSRF protection.
 *
 * - Rule forms: exact host (`example.com`), subdomain wildcard (`*.example.com`, matching
 *   subdomains only and not the apex), or canonical IP literal.
 * - Precedence: invalid/SSRF -> [DomainVerdict.DENY_PRIVATE_OR_INVALID],
 *   blocklist -> [DomainVerdict.DENY_BLOCKLIST],
 *   non-empty allowlist mismatch -> [DomainVerdict.DENY_NOT_ALLOWLISTED],
 *   else [DomainVerdict.ALLOW].
 * - Private/loopback/link-local/unspecified IPs, `localhost`/`*.localhost`, `local`/`*.local`,
 *   `*.internal`, and non-canonical numeric IP literals are always denied even if allowlisted.
 * - Uses [ConsoleJson] instead of `org.json` so plain JVM tests run without Android stubs.
 */
class DomainPolicy private constructor(
    val allowlist: Set<String>,
    val blocklist: Set<String>
) {
    /** Evaluates an `http://` or `https://` URL strictly. */
    fun evaluateUrl(rawUrl: String): DomainDecision {
        val host = extractHostFromUrl(rawUrl)
            ?: return DomainDecision(
                verdict = DomainVerdict.DENY_PRIVATE_OR_INVALID,
                normalizedHost = null,
                reason = "URL is malformed, missing http(s) scheme, contains userinfo, or has an invalid host"
            )
        return evaluateNormalizedHost(host)
    }

    /** Evaluates a bare host, `host:port`, `[ipv6]`, or `[ipv6]:port` string. */
    fun evaluateHost(rawHost: String): DomainDecision {
        val host = normalizeHost(rawHost)
            ?: return DomainDecision(
                verdict = DomainVerdict.DENY_PRIVATE_OR_INVALID,
                normalizedHost = null,
                reason = "Host is malformed or contains invalid characters"
            )
        return evaluateNormalizedHost(host)
    }

    /** Alias for [evaluateUrl]. */
    fun evaluate(rawUrl: String): DomainDecision = evaluateUrl(rawUrl)

    private fun evaluateNormalizedHost(host: String): DomainDecision {
        if (isPrivateOrReservedHost(host)) {
            return DomainDecision(
                verdict = DomainVerdict.DENY_PRIVATE_OR_INVALID,
                normalizedHost = host,
                reason = "Host resolves to a private, loopback, link-local, or reserved destination"
            )
        }
        val blockedRule = findMatchingRule(host, blocklist)
        if (blockedRule != null) {
            return DomainDecision(
                verdict = DomainVerdict.DENY_BLOCKLIST,
                normalizedHost = host,
                matchedRule = blockedRule,
                reason = "Host matches blocklist rule $blockedRule"
            )
        }
        if (allowlist.isNotEmpty()) {
            val allowedRule = findMatchingRule(host, allowlist)
            if (allowedRule == null) {
                return DomainDecision(
                    verdict = DomainVerdict.DENY_NOT_ALLOWLISTED,
                    normalizedHost = host,
                    reason = "Host is not permitted by allowlist"
                )
            }
            return DomainDecision(
                verdict = DomainVerdict.ALLOW,
                normalizedHost = host,
                matchedRule = allowedRule,
                reason = "Host matches allowlist rule $allowedRule"
            )
        }
        return DomainDecision(
            verdict = DomainVerdict.ALLOW,
            normalizedHost = host,
            reason = "Host is a public destination permitted by policy"
        )
    }

    fun toJson(): String = ConsoleJson.write(
        linkedMapOf(
            "version" to SCHEMA_VERSION,
            "allowlist" to allowlist.toList(),
            "blocklist" to blocklist.toList()
        )
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DomainPolicy) return false
        return allowlist == other.allowlist && blocklist == other.blocklist
    }

    override fun hashCode(): Int = 31 * allowlist.hashCode() + blocklist.hashCode()

    override fun toString(): String =
        "DomainPolicy(allowlist=$allowlist, blocklist=$blocklist)"

    companion object {
        const val MAX_RULES = 100
        const val MAX_URL_LENGTH = 2048
        const val MAX_HOST_LENGTH = 253
        private const val SCHEMA_VERSION = 1

        val ALLOW_ALL: DomainPolicy = DomainPolicy(emptySet(), emptySet())

        /**
         * Builds a validated [DomainPolicy].
         *
         * Total deduplicated rule count (`allowlist.size + blocklist.size`) is capped at [MAX_RULES].
         * Throws [IllegalArgumentException] if any rule is malformed or the cap is exceeded.
         */
        fun of(
            allowlist: Collection<String> = emptyList(),
            blocklist: Collection<String> = emptyList()
        ): DomainPolicy {
            val normalizedAllow = LinkedHashSet<String>()
            for (raw in allowlist) {
                val rule = validateRule(raw)
                    ?: throw IllegalArgumentException("Invalid allowlist rule: $raw")
                normalizedAllow.add(rule)
            }
            val normalizedBlock = LinkedHashSet<String>()
            for (raw in blocklist) {
                val rule = validateRule(raw)
                    ?: throw IllegalArgumentException("Invalid blocklist rule: $raw")
                normalizedBlock.add(rule)
            }
            require(normalizedAllow.size + normalizedBlock.size <= MAX_RULES) {
                "Total domain policy rules exceed cap ($MAX_RULES)"
            }
            return DomainPolicy(
                allowlist = normalizedAllow.toSet(),
                blocklist = normalizedBlock.toSet()
            )
        }

        /** Parses a JSON document created by [toJson]; returns `null` if invalid or over cap. */
        fun fromJson(raw: String): DomainPolicy? {
            val root = ConsoleJson.parseObject(raw) ?: return null
            val version = root["version"]
            if (version != null) {
                val intVersion = (version as? Number)?.takeIf {
                    version is Int || (version is Double && version % 1.0 == 0.0)
                }?.toInt() ?: return null
                if (intVersion != SCHEMA_VERSION) return null
            }
            val allow = parseStringList(root["allowlist"]) ?: return null
            val block = parseStringList(root["blocklist"]) ?: return null
            return runCatching { of(allowlist = allow, blocklist = block) }.getOrNull()
        }

        /**
         * Validates and normalizes a single host rule (`example.com`, `*.example.com`, or IP literal).
         * Returns `null` if invalid.
         */
        fun validateRule(rawRule: String): String? {
            val trimmed = rawRule.trim()
            if (trimmed.isEmpty() || containsUnsafeHostChars(trimmed)) return null
            if (trimmed.startsWith("*.")) {
                val base = stripSingleTrailingDot(trimmed.substring(2).lowercase(Locale.ROOT)) ?: return null
                if (base.isEmpty() || '*' in base || ':' in base || !base.contains('.')) return null
                if (base.all { it in '0'..'9' || it == '.' }) return null
                if (isNonCanonicalNumericHost(base)) return null
                if (!isValidHostnameLabels(base)) return null
                return "*.$base"
            }
            if ('*' in trimmed) return null
            if (trimmed.startsWith('[')) {
                if (!trimmed.endsWith(']')) return null
                val inner = trimmed.substring(1, trimmed.length - 1)
                val bytes = parseIpv6(inner) ?: return null
                return formatIpv6(bytes)
            }
            if (trimmed.count { it == ':' } >= 2) {
                val bytes = parseIpv6(trimmed) ?: return null
                return formatIpv6(bytes)
            }
            if (':' in trimmed) return null
            return normalizeHostnameOrIpv4(trimmed)
        }

        /**
         * Normalizes a host string (optionally carrying `:port` or `[ipv6]:port`) to lowercase
         * bare form without trailing dot, port, or IPv6 brackets. Returns `null` if malformed.
         */
        fun normalizeHost(rawHost: String): String? {
            val trimmed = rawHost.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_HOST_LENGTH + 8) return null
            if (containsUnsafeHostChars(trimmed) || '/' in trimmed || '?' in trimmed || '#' in trimmed) return null
            val hostOnly = splitAuthorityHostAndValidatePort(trimmed) ?: return null
            return normalizeBareHost(hostOnly)
        }

        /**
         * Returns `true` for private, loopback, link-local, unspecified, documentation, multicast,
         * reserved IP literals, `localhost`/`*.localhost`, `local`/`*.local`, `*.internal`, or
         * non-canonical numeric host encodings.
         */
        fun isPrivateOrReservedHost(normalizedHost: String): Boolean {
            val host = normalizedHost.trim().lowercase(Locale.ROOT).removeSuffix(".")
            if (host.isEmpty()) return true
            if (host == "localhost" || host.endsWith(".localhost")) return true
            if (host == "local" || host.endsWith(".local")) return true
            if (host == "internal" || host.endsWith(".internal")) return true
            if (':' in host) {
                val bytes = parseIpv6(host) ?: return true
                return isPrivateOrReservedIpv6(bytes)
            }
            if (host.all { it in '0'..'9' || it == '.' }) {
                val octets = parseCanonicalIpv4(host) ?: return true
                return isPrivateOrReservedIpv4(octets)
            }
            if (isNonCanonicalNumericHost(host)) return true
            return false
        }

        private fun extractHostFromUrl(rawUrl: String): String? {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
            if (trimmed.any { it.code <= 0x20 || it.code == 0x7F || it == '\\' }) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            if (scheme != "http" && scheme != "https") return null
            if (uri.rawUserInfo != null) return null
            val authority = uri.rawAuthority ?: return null
            if (authority.isEmpty() || containsUnsafeHostChars(authority)) return null
            val hostOnly = splitAuthorityHostAndValidatePort(authority) ?: return null
            return normalizeBareHost(hostOnly)
        }

        private fun splitAuthorityHostAndValidatePort(authority: String): String? {
            if (authority.startsWith('[')) {
                val close = authority.indexOf(']')
                if (close <= 1) return null
                val ipv6 = authority.substring(1, close)
                val remainder = authority.substring(close + 1)
                if (remainder.isNotEmpty()) {
                    if (!remainder.startsWith(':') || !isValidPort(remainder.substring(1))) return null
                }
                return ipv6
            }
            if (']' in authority) return null
            val colonIndex = authority.indexOf(':')
            if (colonIndex < 0) return authority
            if (authority.indexOf(':', colonIndex + 1) >= 0) return null
            val host = authority.substring(0, colonIndex)
            val port = authority.substring(colonIndex + 1)
            if (host.isEmpty() || !isValidPort(port)) return null
            return host
        }

        private fun normalizeBareHost(raw: String): String? {
            if (raw.isEmpty() || containsUnsafeHostChars(raw)) return null
            if (':' in raw) {
                val bytes = parseIpv6(raw) ?: return null
                return formatIpv6(bytes)
            }
            return normalizeHostnameOrIpv4(raw)
        }

        private fun normalizeHostnameOrIpv4(raw: String): String? {
            val lowered = stripSingleTrailingDot(raw.lowercase(Locale.ROOT)) ?: return null
            if (lowered.isEmpty() || lowered.length > MAX_HOST_LENGTH) return null
            if (lowered.all { it in '0'..'9' || it == '.' }) {
                val octets = parseCanonicalIpv4(lowered) ?: return null
                return "${octets[0] and 0xFF}.${octets[1] and 0xFF}.${octets[2] and 0xFF}.${octets[3] and 0xFF}"
            }
            if (isNonCanonicalNumericHost(lowered)) return null
            if (!isValidHostnameLabels(lowered)) return null
            return lowered
        }

        private fun stripSingleTrailingDot(value: String): String? {
            if (value.endsWith("..")) return null
            return if (value.endsWith('.')) value.substring(0, value.length - 1) else value
        }

        private fun isValidPort(portStr: String): Boolean {
            if (portStr.isEmpty() || portStr.length > 5 || portStr.any { it !in '0'..'9' }) return false
            val port = portStr.toIntOrNull() ?: return false
            return port in 1..65535
        }

        private fun containsUnsafeHostChars(value: String): Boolean =
            value.any { ch ->
                ch.code <= 0x20 || ch.code == 0x7F || ch == '@' || ch == '\\' || ch == '%'
            }

        private fun isValidHostnameLabels(host: String): Boolean {
            if (host.isEmpty() || host.length > MAX_HOST_LENGTH) return false
            val labels = host.split('.')
            for (label in labels) {
                if (label.isEmpty() || label.length > 63) return false
                if (label.startsWith('-') || label.endsWith('-')) return false
                if (label.any { ch -> !(ch in 'a'..'z' || ch in '0'..'9' || ch == '-') }) return false
            }
            return true
        }

        /** Catches single-integer, hex, or octal IPv4 obfuscations such as `0x7f000001` or `127.0x0.0.1`. */
        private fun isNonCanonicalNumericHost(host: String): Boolean {
            val lastLabel = host.substringAfterLast('.')
            if (lastLabel.isEmpty()) return false
            if (lastLabel.all { it in '0'..'9' }) return true
            if (lastLabel.startsWith("0x") && lastLabel.length > 2 && lastLabel.substring(2).all(::isHexDigit)) {
                return true
            }
            return false
        }

        private fun findMatchingRule(host: String, rules: Set<String>): String? {
            if (host in rules) return host
            for (rule in rules) {
                if (rule.startsWith("*.")) {
                    val base = rule.substring(2)
                    if (host.endsWith(".$base")) return rule
                }
            }
            return null
        }

        private fun parseCanonicalIpv4(host: String): IntArray? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val octets = IntArray(4)
            for (i in 0..3) {
                val part = parts[i]
                if (part.isEmpty() || part.length > 3) return null
                if (part.length > 1 && part[0] == '0') return null
                if (part.any { it !in '0'..'9' }) return null
                val value = part.toIntOrNull() ?: return null
                if (value !in 0..255) return null
                octets[i] = value
            }
            return octets
        }

        private fun isPrivateOrReservedIpv4(octets: IntArray): Boolean {
            val a = octets[0]
            val b = octets[1]
            val c = octets[2]
            return a == 0 ||
                a == 10 ||
                (a == 100 && b in 64..127) ||
                a == 127 ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 0 && (c == 0 || c == 2)) ||
                (a == 192 && b == 88 && c == 99) ||
                (a == 192 && b == 168) ||
                (a == 198 && (b in 18..19 || (b == 51 && c == 100))) ||
                (a == 203 && b == 0 && c == 113) ||
                a >= 224
        }

        private fun parseIpv6(raw: String): ByteArray? {
            if (':' !in raw || raw.any { !(isHexDigit(it) || it == ':' || it == '.') }) return null
            val compressionIdx = raw.indexOf("::")
            val hasCompression = compressionIdx >= 0
            if (hasCompression && raw.indexOf("::", compressionIdx + 2) >= 0) return null

            val leftPart = if (hasCompression) raw.substring(0, compressionIdx) else raw
            val rightPart = if (hasCompression) raw.substring(compressionIdx + 2) else ""

            val leftGroups = parseIpv6Side(leftPart, allowIpv4Tail = !hasCompression) ?: return null
            val rightGroups = parseIpv6Side(rightPart, allowIpv4Tail = hasCompression) ?: return null

            val totalGroups = leftGroups.size + rightGroups.size
            if (hasCompression) {
                if (totalGroups >= 8) return null
            } else {
                if (totalGroups != 8) return null
            }

            val groups = IntArray(8)
            var idx = 0
            for (g in leftGroups) groups[idx++] = g
            if (hasCompression) {
                idx += 8 - totalGroups
            }
            for (g in rightGroups) groups[idx++] = g

            val bytes = ByteArray(16)
            for (i in 0 until 8) {
                bytes[i * 2] = ((groups[i] shr 8) and 0xFF).toByte()
                bytes[i * 2 + 1] = (groups[i] and 0xFF).toByte()
            }
            return bytes
        }

        private fun parseIpv6Side(part: String, allowIpv4Tail: Boolean): IntArray? {
            if (part.isEmpty()) return IntArray(0)
            val tokens = part.split(':')
            val out = ArrayList<Int>(8)
            for (i in tokens.indices) {
                val token = tokens[i]
                if (token.isEmpty()) return null
                if ('.' in token) {
                    if (!allowIpv4Tail || i != tokens.lastIndex) return null
                    val octets = parseCanonicalIpv4(token) ?: return null
                    out.add((octets[0] shl 8) or octets[1])
                    out.add((octets[2] shl 8) or octets[3])
                } else {
                    if (token.length > 4 || token.any { !isHexDigit(it) }) return null
                    val value = token.toIntOrNull(16) ?: return null
                    out.add(value)
                }
            }
            return out.toIntArray()
        }

        private fun isPrivateOrReservedIpv6(bytes: ByteArray): Boolean {
            val isIpv4Mapped = (0..9).all { bytes[it].toInt() == 0 } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF
            if (isIpv4Mapped) {
                val v4 = intArrayOf(
                    bytes[12].toInt() and 0xFF,
                    bytes[13].toInt() and 0xFF,
                    bytes[14].toInt() and 0xFF,
                    bytes[15].toInt() and 0xFF
                )
                return isPrivateOrReservedIpv4(v4)
            }
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            val uniqueLocal = (b0 and 0xFE) == 0xFC
            val linkLocal = b0 == 0xFE && (b1 and 0xC0) == 0x80
            val documentation = b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8
            val transitionTunnel = (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) ||
                (b0 == 0x20 && b1 == 0x02)
            val globalUnicast = (b0 and 0xE0) == 0x20
            return uniqueLocal || linkLocal || documentation || transitionTunnel || !globalUnicast
        }

        /** Formats 16 IPv6 bytes per RFC 5952 canonical compression. */
        private fun formatIpv6(bytes: ByteArray): String {
            val groups = IntArray(8) { i ->
                ((bytes[i * 2].toInt() and 0xFF) shl 8) or (bytes[i * 2 + 1].toInt() and 0xFF)
            }
            var bestStart = -1
            var bestLen = 0
            var curStart = -1
            var curLen = 0
            for (i in 0 until 8) {
                if (groups[i] == 0) {
                    if (curStart < 0) curStart = i
                    curLen++
                    if (curLen > bestLen) {
                        bestStart = curStart
                        bestLen = curLen
                    }
                } else {
                    curStart = -1
                    curLen = 0
                }
            }
            if (bestLen < 2) bestStart = -1
            val sb = StringBuilder()
            var i = 0
            while (i < 8) {
                if (i == bestStart) {
                    sb.append("::")
                    i += bestLen
                    if (i >= 8) break
                } else {
                    if (sb.isNotEmpty() && sb.last() != ':') sb.append(':')
                    sb.append(groups[i].toString(16))
                    i++
                }
            }
            return sb.toString()
        }

        private fun isHexDigit(ch: Char): Boolean =
            ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

        private fun parseStringList(raw: Any?): List<String>? {
            if (raw == null) return emptyList()
            val list = raw as? List<*> ?: return null
            val out = ArrayList<String>(list.size)
            for (item in list) {
                if (item !is String) return null
                out.add(item)
            }
            return out
        }
    }
}
