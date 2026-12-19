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
        assertFalse(required("uses-feature", "android.hardware.microphone"))
        assertFalse(required("uses-library", "wear-sdk"))

        val activities = manifest.getElementsByTagName("activity")
        val activityNames = (0 until activities.length).map { (activities.item(it) as Element).getAttribute("android:name") }
        assertFalse("合并清单不应包含未使用的 Play Services Activity", activityNames.contains("com.google.android.gms.common.api.GoogleApiActivity"))

        val metaNodes = manifest.getElementsByTagName("meta-data")
        val metaNames = (0 until metaNodes.length).map { (metaNodes.item(it) as Element).getAttribute("android:name") }
        assertFalse("合并清单不应包含未使用的 GMS 版本元数据", metaNames.contains("com.google.android.gms.version"))

        val queryPackages = manifest.getElementsByTagName("package")
        val visiblePackages = (0 until queryPackages.length).map { (queryPackages.item(it) as Element).getAttribute("android:name") }
        assertEquals(true, visiblePackages.contains("moe.shizuku.privileged.api"))
    }
}
