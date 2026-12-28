package com.example.myapplication.agent

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
class AgentToolRegistrySchemaBoundsTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun workspaceScriptSchemaRejectsNarrowedAndNonIntegralBounds() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val isolatedContext = object : ContextWrapper(app) {
            override fun getFilesDir(): File = temp.root
            override fun getApplicationContext(): Context = this
        }
        File(temp.root, "workspace/scripts").apply { mkdirs() }
        File(temp.root, "workspace/scripts/schema.sh").writeText("#!/system/bin/sh\nexit 0\n")
        val registry = AgentToolRegistry(isolatedContext, AgentPreferences(FakeSharedPreferences()))

        suspend fun register(id: String, schema: String) = registry.executeTool(
            ToolCall(
                id = id,
                name = "workspace_script",
                arguments = """{"action":"register","id":"$id","relative_path":"scripts/schema.sh","description":"test","args_schema":$schema,"timeout_ms":5000}""",
            )
        )

        val ordinary = register("schema_ordinary", "[{\"name\":\"label\",\"type\":\"string\",\"max_length\":128}]")
        assertFalse(ordinary.output, ordinary.isError)

        val maximum = register(
            "schema_maximum",
            "[{\"name\":\"label\",\"type\":\"string\",\"max_length\":4096}]",
        )
        assertFalse(maximum.output, maximum.isError)

        val wrapped = register(
            "schema_wrapped",
            "[{\"name\":\"label\",\"type\":\"string\",\"max_length\":4294967297}]",
        )
        assertTrue(wrapped.output, wrapped.isError)
        assertEquals("invalid_arg_schema", JSONObject(wrapped.output).getString("error_type"))

        val fractionalBound = register(
            "schema_fractional",
            "[{\"name\":\"count\",\"type\":\"int\",\"min_value\":1.5,\"max_value\":10}]",
        )
        assertTrue(fractionalBound.output, fractionalBound.isError)
        assertEquals("invalid_arg_schema", JSONObject(fractionalBound.output).getString("error_type"))

        val oversizedLong = register(
            "schema_oversized_long",
            "[{\"name\":\"count\",\"type\":\"int\",\"min_value\":9223372036854775808}]",
        )
        assertTrue(oversizedLong.output, oversizedLong.isError)
        assertEquals("invalid_arg_schema", JSONObject(oversizedLong.output).getString("error_type"))
    }
}
