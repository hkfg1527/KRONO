package com.example.myapplication.agent.remote

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConsoleScriptsConsolePortSchemaBoundsTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun registerRejectsNarrowedAndNonIntegralSchemaBounds() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val isolatedContext = object : ContextWrapper(app) {
            override fun getFilesDir(): File = temp.root
            override fun getApplicationContext(): Context = this
        }
        File(temp.root, "workspace/scripts").apply { mkdirs() }
        File(temp.root, "workspace/scripts/schema.sh").writeText("#!/system/bin/sh\nexit 0\n")
        val port = WorkspaceScriptsConsolePort(isolatedContext)

        fun register(id: String, argsSchema: List<Map<String, Any?>>) = port.register(
            id = id,
            relativePath = "scripts/schema.sh",
            description = "test",
            argsSchema = argsSchema,
            timeoutMs = 5_000L,
        )

        val ordinary = register("schema_ordinary", listOf(mapOf("name" to "label", "type" to "STRING", "maxLength" to 128)))
        assertFalse(ordinary.toString(), ordinary["ok"] == false)

        val maximum = register("schema_maximum", listOf(mapOf("name" to "label", "type" to "STRING", "maxLength" to 4096)))
        assertFalse(maximum.toString(), maximum["ok"] == false)

        val wrapped = register(
            "schema_wrapped",
            listOf(mapOf("name" to "label", "type" to "STRING", "maxLength" to 4_294_967_297L)),
        )
        assertTrue(wrapped.toString(), wrapped["ok"] == false)
        assertEquals("invalid_schema", wrapped["error_type"])

        val fractionalBound = register(
            "schema_fractional",
            listOf(mapOf("name" to "count", "type" to "INT", "minValue" to 1.5, "maxValue" to 10L)),
        )
        assertTrue(fractionalBound.toString(), fractionalBound["ok"] == false)
        assertEquals("invalid_schema", fractionalBound["error_type"])

        val oversizedLong = register(
            "schema_oversized_long",
            listOf(mapOf("name" to "count", "type" to "INT", "minValue" to Double.POSITIVE_INFINITY)),
        )
        assertTrue(oversizedLong.toString(), oversizedLong["ok"] == false)
        assertEquals("invalid_schema", oversizedLong["error_type"])
    }
}
