package com.example.myapplication

import java.io.File
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.w3c.dom.Element

/** Check the merged installation requirements, including declarations from dependencies. */
class WatchManifestTest {
    private fun mergedManifest(): org.w3c.dom.Document {
        val config = Properties()
        checkNotNull(javaClass.getResourceAsStream("/com/android/tools/test_config.properties"))
            .use { config.load(it) }
        return DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(config.getProperty("android_merged_manifest")))
    }

    @Test fun reminderReceiverIsPrivateAndKeepsSystemReschedulingActions() {
        val receivers = mergedManifest().getElementsByTagName("receiver")
        val reminder = (0 until receivers.length).map { receivers.item(it) as Element }
            .single { it.getAttribute("android:name") == "com.example.myapplication.agent.toolbox.ReminderReceiver" }
        assertEquals("false", reminder.getAttribute("android:exported"))
        val actions = reminder.getElementsByTagName("action")
        assertEquals(
            setOf(
                "android.intent.action.BOOT_COMPLETED",
                "android.intent.action.TIME_SET",
                "android.intent.action.TIMEZONE_CHANGED",
                "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
            ),
            (0 until actions.length).map { (actions.item(it) as Element).getAttribute("android:name") }.toSet()
        )
    }

    @Test fun androidWatchBuildDoesNotRequireWearOsHardwareOrLibraries() {
        val manifest = mergedManifest()
        fun required(tag: String, name: String): Boolean {
            val nodes = manifest.getElementsByTagName(tag)
            val node = (0 until nodes.length).map { nodes.item(it) as Element }
                .single { it.getAttribute("android:name") == name }
            return node.getAttribute("android:required") != "false"
        }
        val minSdk = (manifest.getElementsByTagName("uses-sdk").item(0) as Element)
            .getAttribute("android:minSdkVersion").toInt()
        val compat = System.getProperty("krono.compatMinSdk")?.toIntOrNull()
        assertEquals(compat ?: 33, minSdk)
        assertEquals(compat == null, required("uses-library", "com.google.android.wearable"))
        assertEquals(compat == null, required("uses-feature", "android.hardware.type.watch"))
        assertFalse(required("uses-library", "wear-sdk"))
    }
}
