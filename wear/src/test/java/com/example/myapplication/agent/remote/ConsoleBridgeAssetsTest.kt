package com.example.myapplication.agent.remote

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class ConsoleBridgeAssetsTest {

    private fun apiWithAssets(assets: (String) -> ByteArray?): ConsoleApi = ConsoleApi(
        settings = object : ConsoleSettingsPort {
            override fun snapshot(): Map<String, Any?> = emptyMap()
            override fun write(key: String, value: Any): ConsoleWriteResult = ConsoleWriteResult.READ_ONLY
        },
        capabilities = { emptyMap() },
        actions = { "" },
        assets = assets,
        token = { "4821" },
        serverPort = { 8080 },
        uptime = { 0L },
    )

    private fun realAssetLoader(): (String) -> ByteArray? = { name ->
        runCatching {
            readProjectFile("src/main/assets/console/$name").toByteArray(StandardCharsets.UTF_8)
        }.getOrNull()
    }

    @Test
    fun bridgeAndManifestRoutesServe200WithExpectedContentTypesWithoutToken() {
        val api = apiWithAssets(realAssetLoader())

        val manifest = api.handle(ConsoleRequest("GET", "/manifest.webmanifest"))
        assertEquals(200, manifest.status)
        assertEquals("application/manifest+json; charset=utf-8", manifest.contentType)
        assertTrue(manifest.text().contains("KRONO 控制台"))

        val py = api.handle(ConsoleRequest("GET", "/bridge.py"))
        assertEquals(200, py.status)
        assertEquals("text/x-python; charset=utf-8", py.contentType)
        assertTrue(py.text().contains("127.0.0.1"))

        val ps = api.handle(ConsoleRequest("GET", "/bridge.ps1"))
        assertEquals(200, ps.status)
        assertEquals("text/plain; charset=utf-8", ps.contentType)
        assertTrue(ps.text().contains("127.0.0.1"))

        val pcHtml = api.handle(ConsoleRequest("GET", "/pc-files.html"))
        assertEquals(200, pcHtml.status)
        assertEquals("text/html; charset=utf-8", pcHtml.contentType)
        assertTrue(pcHtml.text().contains("pc-files.js"))

        val pcJs = api.handle(ConsoleRequest("GET", "/pc-files.js"))
        assertEquals(200, pcJs.status)
        assertEquals("text/javascript; charset=utf-8", pcJs.contentType)
        assertTrue(pcJs.text().contains("normalizeSafeRelPath"))
    }

    @Test
    fun indexHtmlLinksManifestAndThemeColor() {
        val html = readProjectFile("src/main/assets/console/index.html")
        assertTrue(
            "index.html must link /manifest.webmanifest",
            html.contains("""<link rel="manifest" href="/manifest.webmanifest">"""),
        )
        assertTrue(
            "index.html must declare theme-color meta",
            html.contains("""name="theme-color""""),
        )
    }

    @Test
    fun manifestIsOfflineStandaloneDarkWithInlineIcon() {
        val raw = readProjectFile("src/main/assets/console/manifest.webmanifest")
        val parsed = ConsoleJson.parseObject(raw)
        assertNotNull("manifest.webmanifest must be valid JSON", parsed)
        assertEquals("KRONO 控制台", parsed!!["name"])
        assertEquals("KRONO", parsed["short_name"])
        assertEquals("standalone", parsed["display"])
        assertEquals("/", parsed["start_url"])
        assertEquals("#111318", parsed["background_color"])
        assertEquals("#111318", parsed["theme_color"])
        val withoutSvgNs = raw.replace("http://www.w3.org/2000/svg", "")
        assertFalse(
            "manifest must not reference external CDN",
            withoutSvgNs.contains("https://") || withoutSvgNs.contains("http://"),
        )
        assertTrue("manifest must use inline SVG data URI icon", raw.contains("data:image/svg+xml"))
    }

    @Test
    fun staticBridgeAssetsContainNoHardcodedSecretsOrWildcardCors() {
        val secretPatterns = listOf(
            Regex("""sk-[A-Za-z0-9]{16,}"""),
            Regex("""AIza[0-9A-Za-z_\-]{20,}"""),
            Regex("""\b[0-9a-fA-F]{32,}\b"""),
        )
        val files = listOf("manifest.webmanifest", "pc-files.html", "pc-files.js", "bridge.py", "bridge.ps1")
        for (file in files) {
            val content = readProjectFile("src/main/assets/console/$file")
            assertFalse("$file must not reference X-Console-Token", content.contains("X-Console-Token"))
            assertFalse("$file must not contain watch token placeholder 4821", content.contains("4821"))
            for (pattern in secretPatterns) {
                assertFalse(
                    "$file must not contain hardcoded secret matching ${pattern.pattern}",
                    pattern.containsMatchIn(content),
                )
            }
        }
        val py = readProjectFile("src/main/assets/console/bridge.py")
        val ps = readProjectFile("src/main/assets/console/bridge.ps1")
        assertTrue("bridge.py must use compare_digest", py.contains("compare_digest"))
        assertFalse(
            "bridge.py must not set wildcard Access-Control-Allow-Origin",
            Regex("""Access-Control-Allow-Origin["']\s*,\s*["']\*["']""").containsMatchIn(py),
        )
        assertFalse(
            "bridge.ps1 must not set wildcard Access-Control-Allow-Origin",
            Regex("""Access-Control-Allow-Origin:\s*\*""").containsMatchIn(ps),
        )
    }
}
