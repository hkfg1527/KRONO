package com.example.myapplication.agent.runtime.ipc

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PocketListsProviderTest {
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("wrist_lists", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun consecutiveOwnerOperationsKeepBothIndependentChangesAcrossStores() {
        val first = call(false, JSONObject().put("action", "add").put("list", "todo").put("text", "Call the bank"))
        val second = call(false, JSONObject().put("action", "add").put("list", "shopping").put("text", "Buy tea"))
        val listed = call(false, JSONObject().put("action", "list"))
        val planned = call(true, JSONObject().put("action", "add").put("text", "Pack charger"))
        val planList = call(true, JSONObject().put("action", "list"))

        assertEquals("success", first.getString("status"))
        assertEquals("success", second.getString("status"))
        assertEquals("success", planned.getString("status"))
        assertEquals(2, listed.getInt("count"))
        val rows = listed.getJSONArray("items")
        assertEquals(setOf("Call the bank", "Buy tea"), (0 until rows.length()).map {
            rows.getJSONObject(it).getString("text")
        }.toSet())
        assertEquals(1, planList.getInt("count"))
        assertEquals("Pack charger", planList.getJSONArray("items").getJSONObject(0).getString("text"))
    }

    private fun call(plan: Boolean, args: JSONObject): JSONObject {
        val uri = Uri.parse("content://${app.packageName}.runtime-settings")
        val result = app.contentResolver.call(
            uri,
            RuntimeSettingsProvider.POCKET_LISTS_EXECUTE,
            null,
            Bundle().apply {
                putBoolean("plan", plan)
                putString("args", args.toString())
                putLong("today", LocalDate.of(2026, 12, 28).toEpochDay())
            },
        )
        requireNotNull(result)
        assertTrue("provider did not return an operation result", result.containsKey("result"))
        return JSONObject(requireNotNull(result.getString("result")))
    }
}
