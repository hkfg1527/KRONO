package com.example.myapplication.agent.extensions

import android.content.Context
import android.os.Build
import com.example.myapplication.agent.ExtensionKind
import com.example.myapplication.agent.ExtensionState
import com.example.myapplication.agent.SettingsChangeBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStream

internal class AndroidExtensions(context: Context) {
    private val app = context.applicationContext ?: context
    private val installer by lazy {
        val pins = runCatching {
            app.assets.open("runtime/trusted-extensions.tsv").use(ExtensionCatalog::parse)
        }.getOrDefault(emptyList())
        // On multi-ABI devices do not install an executable for an ABI other than the current app process.
        val abis = if (android.os.Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        ExtensionInstaller(File(app.filesDir, "runtime-extensions"), pins, abis.toList(),
            directorySync = DirectorySync.android)
    }

    private val downloader by lazy { TrustedExtensionDownloader(installer) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cache = mutableMapOf<ExtensionKind, ExtensionState>()
    private val epochs = mutableMapOf<ExtensionKind, Long>()

    /** UI-only snapshot. Eligibility and use must call the full, uncached check. */
    fun settingsState(kind: ExtensionKind): ExtensionState = synchronized(cache) {
        if (!installer.hasPins(kind)) return@synchronized ExtensionState.UNAVAILABLE
        cache[kind]?.let { return@synchronized it }
        cache[kind] = ExtensionState.CHECKING
        val epoch = epochs[kind] ?: 0L
        scope.launch {
            val verified = status(kind, enabled = true)
            val published = synchronized(cache) {
                if ((epochs[kind] ?: 0L) != epoch) false
                else { cache[kind] = verified; true }
            }
            if (published) SettingsChangeBus.bump()
        }
        ExtensionState.CHECKING
    }

    fun hasTrustedArchive(kind: ExtensionKind): Boolean = installer.hasPins(kind)

    /** Slow disk verification. Call from an IO worker, never a Compose recomposition. */
    fun status(kind: ExtensionKind, enabled: Boolean): ExtensionState =
        if (!enabled) ExtensionState.OFF else installer.inspect(kind).state

    /** Native settings/diagnostics may call from IO; never used to enable a runner. */
    internal fun preflight(kind: ExtensionKind): ExtensionPreflight = installer.preflight(kind)

    fun trustedRelease(kind: ExtensionKind): TrustedExtensionRelease? = installer.trustedRelease(kind)

    suspend fun download(release: TrustedExtensionRelease): InstallResult =
        reportInstallation(release.kind, downloader.download(release))

    fun importArchive(kind: ExtensionKind, selectedFile: InputStream): InstallResult =
        reportInstallation(kind, installer.importArchive(kind, selectedFile))

    private fun reportInstallation(kind: ExtensionKind, result: InstallResult): InstallResult {
        if (result == InstallResult.INSTALLED || result == InstallResult.COMMIT_UNCERTAIN) {
            synchronized(cache) {
                epochs[kind] = (epochs[kind] ?: 0L) + 1L
                cache.remove(kind)
            }
            SettingsChangeBus.bump()
        }
        return result
    }

    companion object {
        @Volatile private var shared: AndroidExtensions? = null
        fun from(context: Context): AndroidExtensions = synchronized(this) {
            val app = context.applicationContext ?: context
            shared?.takeIf { it.app === app } ?: AndroidExtensions(app).also { shared = it }
        }
    }
}
