package com.example.myapplication.agent.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainPolicyTest {

    @Test
    fun allowsPublicUrlsWhenPolicyIsEmpty() {
        val policy = DomainPolicy.ALLOW_ALL

        val https = policy.evaluateUrl("HTTPS://EXAMPLE.COM.:443/docs?a=1#top")
        assertTrue(https.allowed)
        assertEquals(DomainVerdict.ALLOW, https.verdict)
        assertEquals("example.com", https.normalizedHost)
        assertNull(https.matchedRule)

        val http = policy.evaluateUrl("http://sub.example.org:8080/page")
        assertTrue(http.allowed)
        assertEquals("sub.example.org", http.normalizedHost)

        val publicIpv4 = policy.evaluateUrl("https://1.1.1.1/dns-query")
        assertTrue(publicIpv4.allowed)
        assertEquals("1.1.1.1", publicIpv4.normalizedHost)

        val publicIpv6 = policy.evaluateUrl("https://[2606:2800:0220:0001:0248:1893:25c8:1946]/index.html")
        assertTrue(publicIpv6.allowed)
        assertEquals("2606:2800:220:1:248:1893:25c8:1946", publicIpv6.normalizedHost)
    }

    @Test
    fun enforcesExactAndWildcardMatchingWithoutOvermatching() {
        val policy = DomainPolicy.of(
            allowlist = listOf("Example.COM.", "*.docs.example.org")
        )

        val exact = policy.evaluateUrl("https://example.com/guide")
        assertTrue(exact.allowed)
        assertEquals("example.com", exact.matchedRule)

        val exactSub = policy.evaluateUrl("https://sub.example.com/guide")
        assertFalse(exactSub.allowed)
        assertEquals(DomainVerdict.DENY_NOT_ALLOWLISTED, exactSub.verdict)

        val suffixConfusion = policy.evaluateUrl("https://notexample.com/guide")
        assertEquals(DomainVerdict.DENY_NOT_ALLOWLISTED, suffixConfusion.verdict)

        val wildcardApex = policy.evaluateUrl("https://docs.example.org/")
        assertEquals(DomainVerdict.DENY_NOT_ALLOWLISTED, wildcardApex.verdict)

        val wildcardOne = policy.evaluateUrl("https://api.docs.example.org/v1")
        assertTrue(wildcardOne.allowed)
        assertEquals("*.docs.example.org", wildcardOne.matchedRule)

        val wildcardDeep = policy.evaluateUrl("https://v2.api.docs.example.org/ref")
        assertTrue(wildcardDeep.allowed)
        assertEquals("*.docs.example.org", wildcardDeep.matchedRule)
    }

    @Test
    fun blocklistTakesPrecedenceOverAllowlist() {
        val policy = DomainPolicy.of(
            allowlist = listOf("example.com", "*.example.com"),
            blocklist = listOf("example.com", "admin.example.com", "*.secret.example.com")
        )

        val blockedExact = policy.evaluateUrl("https://example.com/")
        assertEquals(DomainVerdict.DENY_BLOCKLIST, blockedExact.verdict)
        assertEquals("example.com", blockedExact.matchedRule)

        val blockedSub = policy.evaluateUrl("https://admin.example.com/panel")
        assertEquals(DomainVerdict.DENY_BLOCKLIST, blockedSub.verdict)
        assertEquals("admin.example.com", blockedSub.matchedRule)

        val blockedWildcard = policy.evaluateUrl("https://a.secret.example.com/")
        assertEquals(DomainVerdict.DENY_BLOCKLIST, blockedWildcard.verdict)
        assertEquals("*.secret.example.com", blockedWildcard.matchedRule)

        val allowedOther = policy.evaluateUrl("https://public.example.com/")
        assertEquals(DomainVerdict.ALLOW, allowedOther.verdict)
        assertEquals("*.example.com", allowedOther.matchedRule)
    }

    @Test
    fun ssrfProtectionsCannotBeBypassedEvenWhenExplicitlyAllowlisted() {
        val hostileAllowlist = listOf(
            "127.0.0.1",
            "10.0.0.5",
            "172.16.0.1",
            "192.168.1.1",
            "169.254.169.254",
            "0.0.0.0",
            "[::1]",
            "fc00::1",
            "fd12:3456::1",
            "fe80::1",
            "localhost",
            "printer.local",
            "example.com"
        )
        val policy = DomainPolicy.of(allowlist = hostileAllowlist)

        val deniedUrls = listOf(
            "http://127.0.0.1/",
            "http://127.255.255.254:8080/admin",
            "https://127.0.0.1./",
            "http://10.0.0.5/",
            "http://10.255.0.1/",
            "http://172.16.0.1/",
            "http://172.31.255.255/",
            "http://192.168.1.1/",
            "http://169.254.169.254/latest/meta-data/",
            "http://0.0.0.0/",
            "http://0.1.2.3/",
            "http://100.64.0.1/",
            "http://[::1]:8080/",
            "http://[0:0:0:0:0:0:0:1]/",
            "http://[::]/",
            "http://[fc00::1]/",
            "http://[fd12:3456::1]/",
            "http://[fe80::1]/",
            "http://[febf::1]/",
            "http://[ff02::1]/",
            "http://[2001:db8::1]/",
            "http://[::ffff:127.0.0.1]/",
            "http://[::ffff:7f00:1]/",
            "http://[::ffff:169.254.169.254]/",
            "http://[::127.0.0.1]/",
            "http://localhost/",
            "http://LOCALHOST./",
            "http://api.localhost/",
            "http://printer.local/",
            "http://NAS.LOCAL./",
            "http://metadata.google.internal/",
            // Non-canonical numeric IP bypass attempts
            "http://2130706433/",
            "http://0177.0.0.1/",
            "http://0x7f000001/",
            "http://127.1/",
            "http://0x7f.0.0.1/"
        )

        for (url in deniedUrls) {
            val decision = policy.evaluateUrl(url)
            assertFalse("Expected deny for $url", decision.allowed)
            assertEquals("Wrong verdict for $url", DomainVerdict.DENY_PRIVATE_OR_INVALID, decision.verdict)
        }

        // Just outside 172.16.0.0/12 stays allowed when policy permits it
        val openPolicy = DomainPolicy.ALLOW_ALL
        assertEquals(DomainVerdict.ALLOW, openPolicy.evaluateUrl("https://172.15.255.255/").verdict)
        assertEquals(DomainVerdict.ALLOW, openPolicy.evaluateUrl("https://172.32.0.1/").verdict)
        assertEquals(DomainVerdict.ALLOW, policy.evaluateUrl("https://example.com/ok").verdict)
    }

    @Test
    fun rejectsMalformedNonHttpUserinfoAndZoneIdUrls() {
        val policy = DomainPolicy.ALLOW_ALL
        val invalid = listOf(
            "",
            "   ",
            "example.com",
            "ftp://example.com/file",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "data:text/html,hi",
            "https://user:pass@example.com/",
            "https://@example.com/",
            "https://example.com@127.0.0.1/",
            "https://example.com:0/",
            "https://example.com:65536/",
            "https://example.com:/",
            "https://example.com\\@evil.com/",
            "https://[fe80::1%25eth0]/",
            "https://127%2e0%2e0%2e1/",
            "https://example..com/",
            "https://-bad.example.com/",
            "https://[::1/",
            "https://::1]/",
            "https://1:2:3:4:5:6:7/",
            "https://1::2::3/",
            "https://example.com/" + "a".repeat(DomainPolicy.MAX_URL_LENGTH)
        )
        for (raw in invalid) {
            val decision = policy.evaluateUrl(raw)
            assertEquals("Expected DENY_PRIVATE_OR_INVALID for $raw", DomainVerdict.DENY_PRIVATE_OR_INVALID, decision.verdict)
            assertFalse(decision.allowed)
        }
    }

    @Test
    fun evaluateHostNormalizesCaseTrailingDotPortAndIpv6Brackets() {
        val policy = DomainPolicy.of(allowlist = listOf("example.com", "2606:2800:220:1::1"))
        val d1 = policy.evaluateHost("EXAMPLE.COM.:8443")
        assertEquals(DomainVerdict.ALLOW, d1.verdict)
        assertEquals("example.com", d1.normalizedHost)

        val d2 = policy.evaluateHost("[2606:2800:0220:0001::1]:443")
        assertEquals(DomainVerdict.ALLOW, d2.verdict)
        assertEquals("2606:2800:220:1::1", d2.normalizedHost)

        assertEquals(DomainVerdict.DENY_PRIVATE_OR_INVALID, policy.evaluateHost("https://example.com").verdict)
        assertEquals(DomainVerdict.DENY_PRIVATE_OR_INVALID, policy.evaluateHost("example.com/path").verdict)
        assertEquals(DomainVerdict.DENY_PRIVATE_OR_INVALID, policy.evaluateHost("user@example.com").verdict)
        assertEquals(DomainVerdict.DENY_PRIVATE_OR_INVALID, policy.evaluateHost("[::1]:8080").verdict)
    }

    @Test
    fun validatesRulesAndEnforcesMaxRulesCap() {
        assertEquals("example.com", DomainPolicy.validateRule("  EXAMPLE.COM. "))
        assertEquals("*.example.com", DomainPolicy.validateRule("*.EXAMPLE.COM."))
        assertEquals("2606:2800:220:1::1", DomainPolicy.validateRule("[2606:2800:0220:0001::1]"))

        val badRules = listOf(
            "",
            "*",
            "*.",
            "*.com",
            "*.*.example.com",
            "foo.*.example.com",
            "exa*mple.com",
            "https://example.com",
            "example.com/path",
            "example.com?a=1",
            "example.com#frag",
            "example.com:443",
            "user@example.com",
            "*.127.0.0.1",
            "bad host",
            "*.local"
        )
        for (rule in badRules) {
            assertNull("Expected invalid rule: $rule", DomainPolicy.validateRule(rule))
        }

        val allow = (0 until 60).map { "a$it.example.com" }
        val block = (0 until 40).map { "b$it.example.com" }
        val atCap = DomainPolicy.of(allowlist = allow, blocklist = block)
        assertEquals(DomainPolicy.MAX_RULES, atCap.allowlist.size + atCap.blocklist.size)

        val overCap = runCatching {
            DomainPolicy.of(allowlist = allow + "overflow.example.com", blocklist = block)
        }
        assertTrue(overCap.isFailure)
    }

    @Test
    fun serializesAndDeserializesViaJsonWithoutOrgJson() {
        val original = DomainPolicy.of(
            allowlist = listOf("example.com", "*.docs.example.org"),
            blocklist = listOf("ads.example.com", "2606:2800:220:1::2")
        )
        val json = original.toJson()
        val parsed = DomainPolicy.fromJson(json)
        assertNotNull(parsed)
        assertEquals(original, parsed)
        assertEquals(DomainVerdict.ALLOW, parsed!!.evaluateUrl("https://api.docs.example.org/").verdict)
        assertEquals(DomainVerdict.DENY_BLOCKLIST, parsed.evaluateUrl("https://ads.example.com/").verdict)

        assertNull(DomainPolicy.fromJson("not json"))
        assertNull(DomainPolicy.fromJson("""{"version":99,"allowlist":[],"blocklist":[]}"""))
        assertNull(DomainPolicy.fromJson("""{"version":1,"allowlist":["https://example.com"],"blocklist":[]}"""))
        assertNull(DomainPolicy.fromJson("""{"version":1,"allowlist":"example.com","blocklist":[]}"""))
    }
}
