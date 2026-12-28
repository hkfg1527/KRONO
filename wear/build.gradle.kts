import java.util.Properties
import java.io.FileInputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing credentials come from keystore.properties, which is git-ignored.
// Release packaging is blocked unless the complete configuration and keystore exist.
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        FileInputStream(keystorePropertiesFile).use { load(it) }
    }
}
val releaseStoreFile = keystoreProperties.getProperty("storeFile")
    ?.takeIf { it.isNotBlank() }
    ?.let { rootProject.file(it) }
val releaseStorePassword = keystoreProperties.getProperty("storePassword")?.takeIf { it.isNotBlank() }
val releaseKeyAlias = keystoreProperties.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
val releaseKeyPassword = keystoreProperties.getProperty("keyPassword")?.takeIf { it.isNotBlank() }
val hasReleaseSigning = releaseStoreFile?.isFile == true &&
    releaseStorePassword != null &&
    releaseKeyAlias != null &&
    releaseKeyPassword != null

// Default APK stays Kotlin-only. Local opt-in requires Android NDK 28.2 and CMake 3.22.1.
val withNativePty = providers.gradleProperty("kronoNativePty").orNull == "true"

android {
    if (withNativePty) {
        ndkVersion = "28.2.13676358"
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }
    namespace = "com.example.myapplication"
    compileSdk {
        version = release(37)
    }

    // 实验包：-PcompatMinSdk=30 出给非 Wear OS / API 30 手表试装；默认仍是 33 的主包
    val compatMinSdkProperty = providers.gradleProperty("compatMinSdk").orNull
    require(compatMinSdkProperty == null || compatMinSdkProperty == "30") {
        "compatMinSdk only supports 30; omit it for the default API 33 build."
    }
    val compatMinSdk = compatMinSdkProperty?.toInt()
    // API 30 的 Robolectric 无法加载默认 minSdk 33 的资源包。
    if (compatMinSdk == 30) {
        sourceSets.getByName("test").kotlin.directories.add("src/testAndroid11/java")
    }

    defaultConfig {
        if (withNativePty) ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        applicationId = "dev.ghr.wristagent"
        minSdk = compatMinSdk ?: 33
        targetSdk = 37
        manifestPlaceholders["wearableLibRequired"] = (compatMinSdk == null).toString()
        versionCode = 371
        versionName = "4.0.0"
        // 任何密钥都不参与构建：API key 只能由用户在应用设置里填，进 SharedPreferences。
        buildConfigField("String", "DEEPSEEK_API_KEY", "\"\"")
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = requireNotNull(releaseStoreFile)
                storePassword = requireNotNull(releaseStorePassword)
                keyAlias = requireNotNull(releaseKeyAlias)
                keyPassword = requireNotNull(releaseKeyPassword)
            }
        }
    }
    buildTypes {
        release {
            signingConfig = if (hasReleaseSigning) signingConfigs.getByName("release") else null
            isMinifyEnabled = true
            // 少了这一行，isMinifyEnabled = true 只会吃 AGP 默认规则 —— 仓库里那份
            // proguard-rules.pro（coroutines ServiceLoader / Shizuku / AIDL 的 keep）**根本没生效**。
            // 这是 2026-11-17 全量审查（tests-build）抓出来的：配置写了、文件在、就是没接上。
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    useLibrary("wear-sdk")
    buildFeatures {
        compose = true
        buildConfig = true
        // Shizuku UserService 的 IUserService 走 AIDL 生成 Stub，AGP 8+ 默认关闭该开关。
        aidl = true
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    testOptions {
        // 单测直接构造 Application/AndroidViewModel：框架方法返回默认值而不是抛 Stub!
        unitTests.isReturnDefaultValues = true
        // Robolectric 要读 res/（Compose 语义里的中文文案全在 strings_settings.xml）
        unitTests.isIncludeAndroidResources = true
        // Robolectric 运行时会自己去 Maven 下 android-all（~200MB）；本机这个下载器连不上，
        // 于是改成离线读本地目录，jar 由脚本预置（不在仓库里）。
        //
        // 关键：**目录不存在就别设离线**。CI（GitHub 的 ubuntu-latest）没有 D 盘，
        // 写死这套属性会让 Robolectric 找不到 android-all → 所有 Robolectric 用例全红，
        // 而本机行为完全不变（目录在 → 照旧离线、不下载）。
        val robolectricDeps = file(
            providers.gradleProperty("robolectricDepsDir").getOrElse("D:/gradle-home/robolectric-deps")
        )
        unitTests.all { test ->
            test.systemProperty("krono.compatMinSdk", compatMinSdk?.toString().orEmpty())
            if (robolectricDeps.isDirectory) {
                test.systemProperty("robolectric.offline", "true")
                test.systemProperty("robolectric.dependency.dir", robolectricDeps.absolutePath)
            }
        }
        // 实测过 maxParallelForks = 4：50.3s → 1 fork 51.3s，差 2%（噪声内）。
        // 原因很朴素 —— 1295 条测试真正执行只占约 10s，剩下 40s 是编译。
        // 既然零收益，按"简洁优先"不引入这条配置。
    }
}

val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    group = "verification"
    description = "Checks that release packaging has a complete, existing signing configuration."
    doLast {
        check(hasReleaseSigning) {
            "Release signing is required for release builds. Configure keystore.properties with " +
                "storeFile, storePassword, keyAlias, and keyPassword, and ensure the keystore exists."
        }
    }
}

// Keep Debug unit tests unaffected while ensuring every Release variant passes
// the signing check before its build tasks can produce distributable artifacts.
tasks.configureEach {
    if (name == "preReleaseBuild" || name == "assembleRelease" ||
        name == "packageRelease" || name == "bundleRelease"
    ) {
        dependsOn(verifyReleaseSigning)
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.splashscreen)
    debugImplementation(libs.androidx.wear.tooling.preview)
    implementation(libs.compose.material3)
    debugImplementation(libs.compose.ui.tooling)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation(libs.nanohttpd)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // Robolectric：JVM 上渲染 Compose，让"控件点了到底有没有变"不必等真机
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.compose.ui.test.manifest)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
