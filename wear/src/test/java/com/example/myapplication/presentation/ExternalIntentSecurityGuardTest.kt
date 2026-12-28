package com.example.myapplication.presentation

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalIntentSecurityGuardTest {

    @Test
    fun externalApiKeyNeverWritesPreferences() {
        val source = readProjectFile("src/main/java/com/example/myapplication/presentation/MainActivity.kt")
        assertTrue(source.contains("intent.removeExtra(\"api_key\")"))
        assertFalse(source.contains("preferences.apiKey = apiKey"))
    }
}
