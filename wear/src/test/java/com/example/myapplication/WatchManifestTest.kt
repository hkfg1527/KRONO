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
    @Test fun androidWatchBuildDoesNotRequireWearOsHardwareOrLibraries() {
        val config = Properties()
        checkNotNull(javaClass.getResourceAsStream("/com/android/tools/test_config.properties"))
            .use { config.load(it) }
        val manifest = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(config.getProperty("android_merged_manifest")))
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
