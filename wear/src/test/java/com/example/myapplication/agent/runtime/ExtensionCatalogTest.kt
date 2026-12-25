package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.extensions.ExtensionCatalog
import com.example.myapplication.agent.extensions.MaxArchive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionCatalogTest {
    @Test fun rejectsMalformedHeadersAndPinnedArtifactFields() {
        val valid = row()
        val malformedCatalogs = listOf(
            "KRONO-EXTENSION-CATALOG-3\n$valid\n",
            "KRONO-EXTENSION-CATALOG-1\n${valid.substringBeforeLast('\t')}\n",
            "KRONO-EXTENSION-CATALOG-1\n$valid\textra\n",
            "KRONO-EXTENSION-CATALOG-1\n${valid.replaceFirst("PYTHON", "UNKNOWN")}\n",
            "KRONO-EXTENSION-CATALOG-1\n${valid.replaceFirst("1.2.3", "01.2.3")}\n",
            "KRONO-EXTENSION-CATALOG-1\n${valid.replaceFirst("arm64-v8a", "x86_64")}\n",
            "KRONO-EXTENSION-CATALOG-1\n${valid.replaceFirst("\t1024\t", "\t0\t")}\n",
            "KRONO-EXTENSION-CATALOG-1\n${valid.replaceFirst(digest(10), "z".repeat(64))}\n",
            "KRONO-EXTENSION-CATALOG-1\n${row(entryPoint = "../python")}\n",
        )

        malformedCatalogs.forEachIndexed { index, catalog ->
            assertRejected("malformed catalog case $index", catalog)
        }
    }

    @Test fun rejectsDuplicateVersionOrDigestPins() {
        val sameVersion = catalog(
            row(version = "1.2.3", hash = digest(1)),
            row(version = "1.2.3", hash = digest(2)),
        )
        val sameDigest = catalog(
            row(version = "1.2.3", hash = digest(3)),
            row(version = "1.2.4", hash = digest(3)),
        )

        assertRejected("duplicate kind/ABI/version", sameVersion)
        assertRejected("duplicate kind/ABI/digest", sameDigest)
    }

    @Test fun acceptsPinnedHttpsLocationsAndRejectsUnsafeOrNoncanonicalBoundaries() {
        val accepted = listOf(
            "https://releases.example.invalid/krono/python.zip",
            "https://releases.example.invalid:443/krono/python.zip",
            // The source is an HTTPS endpoint, never a local filesystem path. The archive digest
            // remains the integrity authority, so encoded dot segments are opaque URL path data.
            "https://releases.example.invalid/krono/%2e%2e/python.zip",
        )
        accepted.forEach { source ->
            val parsed = parse(catalogV2(row(source = source)))
            assertEquals(source, parsed.single().source.toString())
        }

        val rejected = listOf(
            "http://releases.example.invalid/krono/python.zip",
            "https://user@releases.example.invalid/krono/python.zip",
            "https://releases.example.invalid/krono/python.zip?token=secret",
            "https://releases.example.invalid/krono/python.zip#payload",
            "https://releases.example.invalid:444/krono/python.zip",
            "https://releases.example.invalid/",
            "https://releases.example.invalid/krono/../python.zip",
        )
        rejected.forEach { source ->
            assertRejected("unsafe or noncanonical source $source", catalogV2(row(source = source)))
        }
    }

    @Test fun catalogV2AllowsAnExplicitLocalOnlyPinWithoutDownloadSource() {
        val parsed = parse(catalogV2(row(source = "")))
        assertNull(parsed.single().source)
    }

    @Test fun enforcesCatalogByteAndArtifactCountLimits() {
        val maximumRows = (1..24).map { row(version = "1.0.$it", hash = digest(it)) }
        assertEquals(24, parse(catalog(*maximumRows.toTypedArray())).size)

        val tooManyRows = maximumRows + row(version = "1.0.25", hash = digest(25))
        assertRejected("more than 24 artifacts", catalog(*tooManyRows.toTypedArray()))

        val oversized = "KRONO-EXTENSION-CATALOG-1\n" + "x".repeat(16_384)
        assertRejected("catalog above 16 KiB", oversized)

        val exactLimit = catalog(row()).padEnd(16_384, '\n')
        assertEquals(16_384, exactLimit.toByteArray(Charsets.US_ASCII).size)
        assertEquals(1, parse(exactLimit).size)
    }

    @Test fun acceptsMaximumArchiveSizeAndRejectsTheNextByte() {
        assertEquals(MaxArchive, parse(catalog(row(archiveBytes = MaxArchive))).single().archiveBytes)
        assertRejected("archive one byte above the maximum",
            catalog(row(archiveBytes = MaxArchive + 1)))
    }

    @Test fun acceptsArmV7PinsAndEnforcesRawHttpsPathLength() {
        assertEquals("armeabi-v7a", parse(catalog(row(abi = "armeabi-v7a"))).single().abi)

        val atLimit = "https://releases.example.invalid/" + "a".repeat(480 - 1)
        val aboveLimit = "https://releases.example.invalid/" + "a".repeat(481 - 1)
        assertEquals(atLimit, parse(catalogV2(row(source = atLimit))).single().source.toString())
        assertRejected("HTTPS raw path above 480 characters", catalogV2(row(source = aboveLimit)))
    }

    private fun assertRejected(label: String, text: String) {
        assertTrue("Expected rejection for $label", runCatching { parse(text) }.isFailure)
    }

    private fun parse(text: String) = ExtensionCatalog.parse(text.byteInputStream(Charsets.US_ASCII))

    private fun catalog(vararg rows: String) =
        (listOf("KRONO-EXTENSION-CATALOG-1") + rows).joinToString("\n", postfix = "\n")

    private fun catalogV2(vararg rows: String) =
        (listOf("KRONO-EXTENSION-CATALOG-2") + rows).joinToString("\n", postfix = "\n")

    private fun row(
        version: String = "1.2.3",
        hash: String = digest(10),
        source: String? = null,
        entryPoint: String = "bin/python",
        abi: String = "arm64-v8a",
        archiveBytes: Long = 1024L,
    ): String = listOf("PYTHON", version, abi, archiveBytes.toString(), hash, entryPoint)
        .let { fields -> if (source == null) fields else fields + source }
        .joinToString("\t")

    private fun digest(value: Int) = "%064x".format(value)
}
