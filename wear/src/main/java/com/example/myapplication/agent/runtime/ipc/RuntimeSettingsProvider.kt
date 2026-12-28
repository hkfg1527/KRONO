package com.example.myapplication.agent.runtime.ipc

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.toolbox.PocketLists
import java.time.LocalDate
import org.json.JSONObject

/**
 * The detached process must see revocations immediately, not a per-process disk cache.
 * This app-private provider is the sole preference store used by the worker. Never export it.
 */
class RuntimeSettingsProvider : ContentProvider() {
    // Retain the listener strongly. Changes written by the normal SettingsStore must also
    // reach a headless worker; no activity/client lease needs to be present.
    private val watchMode = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != null && key !in setOf("runtime_mode", "root_channel", "cli_extension_enabled")) {
            return@OnSharedPreferenceChangeListener
        }
        val app = context ?: return@OnSharedPreferenceChangeListener
        app.contentResolver.notifyChange(modeChangesUri(app), null)
    }

    override fun onCreate(): Boolean {
        context?.getSharedPreferences(AgentPreferences.PreferencesName, Context.MODE_PRIVATE)
            ?.registerOnSharedPreferenceChangeListener(watchMode)
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        check(Binder.getCallingUid() == Process.myUid()) { "Runtime settings are app-private" }
        if (method == POCKET_LISTS_EXECUTE) {
            val request = requireNotNull(extras) { "Missing pocket lists request" }
            check(request.containsKey("plan") && request.containsKey("args") && request.containsKey("today")) {
                "Incomplete pocket lists request"
            }
            val result = PocketLists.executeLocally(
                requireNotNull(context),
                request.getBoolean("plan"),
                JSONObject(requireNotNull(request.getString("args"))),
                LocalDate.ofEpochDay(request.getLong("today")),
            )
            return Bundle().apply { putString("result", result.toString()) }
        }
        val name = arg?.takeIf { it in STORES } ?: error("Unknown runtime store")
        val prefs = requireNotNull(context).getSharedPreferences(name, Context.MODE_PRIVATE)
        return when (method) {
            "get" -> Bundle().apply {
                val key = requireNotNull(extras?.getString("key"))
                if (prefs.contains(key)) putTyped(this, "value", prefs.all[key])
            }
            "all" -> Bundle().apply { prefs.all.forEach { (key, value) -> putTyped(this, key, value) } }
            "edit" -> {
                val changes = requireNotNull(extras)
                val editor = prefs.edit()
                if (changes.getBoolean("clear")) editor.clear()
                changes.getStringArrayList("removed").orEmpty().forEach { editor.remove(it) }
                changes.getBundle("values")?.let { values ->
                    values.keySet().forEach { key ->
                        when (val value = values.get(key)) {
                            is String -> editor.putString(key, value)
                            is Boolean -> editor.putBoolean(key, value)
                            is Int -> editor.putInt(key, value)
                            is Long -> editor.putLong(key, value)
                            is Float -> editor.putFloat(key, value)
                            is ArrayList<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                            else -> error("Unsupported preference value")
                        }
                    }
                }
                Bundle().apply { putBoolean("ok", editor.commit()) }
            }
            else -> error("Unsupported runtime settings operation")
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        internal fun modeChangesUri(context: Context): Uri =
            Uri.parse("content://${context.packageName}.runtime-settings/mode")
        internal const val POCKET_LISTS_EXECUTE = "pocket_lists.execute"
        internal const val MEMORY = "wear_agent_memory"
        private val STORES = setOf(AgentPreferences.PreferencesName, MEMORY)
    }
}

private fun putTyped(target: Bundle, key: String, value: Any?) {
    when (value) {
        is String -> target.putString(key, value)
        is Boolean -> target.putBoolean(key, value)
        is Int -> target.putInt(key, value)
        is Long -> target.putLong(key, value)
        is Float -> target.putFloat(key, value)
        is Set<*> -> target.putStringArrayList(key, ArrayList(value.filterIsInstance<String>()))
        else -> error("Unsupported preference value")
    }
}

internal class WorkerPreferences(context: Context, private val store: String) : SharedPreferences {
    private val resolver = context.contentResolver
    private val uri = Uri.parse("content://${context.packageName}.runtime-settings")
    private fun call(method: String, data: Bundle? = null): Bundle =
        checkNotNull(resolver.call(uri, method, store, data)) { "Runtime settings owner unavailable" }

    private fun read(key: String) = call("get", Bundle().apply { putString("key", key) })
    override fun getAll(): MutableMap<String, *> = call("all").let { b ->
        b.keySet().associateWith { key -> when (val v = b.get(key)) {
            is ArrayList<*> -> v.filterIsInstance<String>().toSet()
            else -> v
        }}.toMutableMap()
    }
    override fun getString(key: String, defValue: String?) = read(key).getString("value", defValue)
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        read(key).getStringArrayList("value")?.toMutableSet() ?: defValues
    override fun getInt(key: String, defValue: Int) = read(key).getInt("value", defValue)
    override fun getLong(key: String, defValue: Long) = read(key).getLong("value", defValue)
    override fun getFloat(key: String, defValue: Float) = read(key).getFloat("value", defValue)
    override fun getBoolean(key: String, defValue: Boolean) = read(key).getBoolean("value", defValue)
    override fun contains(key: String) = read(key).containsKey("value")
    override fun edit(): SharedPreferences.Editor = Editor()
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    private inner class Editor : SharedPreferences.Editor {
        private val values = Bundle()
        private val removed = linkedSetOf<String>()
        private var clearRequested = false
        private fun set(key: String, value: Any?): SharedPreferences.Editor = apply {
            if (value == null) remove(key) else {
                removed.remove(key)
                putTyped(values, key, value)
            }
        }
        override fun putString(key: String, value: String?) = set(key, value)
        override fun putStringSet(key: String, values: MutableSet<String>?) = set(key, values)
        override fun putInt(key: String, value: Int) = set(key, value)
        override fun putLong(key: String, value: Long) = set(key, value)
        override fun putFloat(key: String, value: Float) = set(key, value)
        override fun putBoolean(key: String, value: Boolean) = set(key, value)
        override fun remove(key: String): SharedPreferences.Editor = apply {
            values.remove(key)
            removed.add(key)
        }
        override fun clear(): SharedPreferences.Editor = apply { clearRequested = true }
        override fun commit(): Boolean = call("edit", Bundle().apply {
            putBoolean("clear", clearRequested)
            putBundle("values", values)
            putStringArrayList("removed", ArrayList(removed))
        }).getBoolean("ok")
        override fun apply() { check(commit()) { "Runtime preference update failed" } }
    }
}
