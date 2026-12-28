package com.example.myapplication.agent.toolbox

import android.system.Os
import android.system.OsConstants
import com.example.myapplication.agent.ToolAccessPolicy
import com.example.myapplication.agent.ToolAccessRejection
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Allowed parameter types for a bound workspace script. */
enum class ScriptArgType {
    STRING,
    INT,
    BOOLEAN
}

/** Fixed schema entry for one argument forwarded via `KRONO_ARG_<NAME>`. */
data class ScriptArgSpec(
    val name: String,
    val type: ScriptArgType,
    val required: Boolean = true,
    val maxLength: Int = 128,
    val minValue: Long? = null,
    val maxValue: Long? = null
)

/** Immutable manifest record stored in `workspace/scripts/.registry.json`. */
data class WorkspaceScriptRecord(
    val id: String,
    val relativePath: String,
    val sha256: String,
    val version: Int,
    val timeoutMs: Long,
    val description: String,
    val argsSchema: List<ScriptArgSpec>,
    val registeredAtMs: Long,
    val tags: List<String> = emptyList(),
    val maxOutputBytes: Int = WorkspaceScriptRegistry.MAX_OUTPUT_BYTES
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("relative_path", relativePath)
        put("sha256", sha256)
        put("version", version)
        put("timeout_ms", timeoutMs)
        put("max_output_bytes", maxOutputBytes)
        put("description", description)
        put("tags", JSONArray(tags))
        put("args_schema", WorkspaceScriptRegistry.argsSchemaToJson(argsSchema))
        put("registered_at_ms", registeredAtMs)
    }
}

/** Structured dry-run argument validation report (never spawns a shell or reads env secrets). */
data class ScriptValidationResult(
    val valid: Boolean,
    val missingRequired: List<String> = emptyList(),
    val unknownArgs: List<String> = emptyList(),
    val typeErrors: List<String> = emptyList(),
    val resolvedEnvKeys: List<String> = emptyList(),
    val warnings: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", valid)
        put("valid", valid)
        put("missing_required", JSONArray(missingRequired))
        put("unknown_args", JSONArray(unknownArgs))
        put("type_errors", JSONArray(typeErrors))
        put("resolved_env_keys", JSONArray(resolvedEnvKeys))
        put("warnings", JSONArray(warnings))
    }
}

/** Compact scrubbed line-diff summary comparing stdout against the previous execution. */
data class ScriptOutputDiff(
    val hasPrevious: Boolean,
    val addedLines: Int = 0,
    val removedLines: Int = 0,
    val changedSummary: String = "",
    val truncated: Boolean = false,
    val unchanged: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("has_previous", hasPrevious)
        put("added_lines", addedLines)
        put("removed_lines", removedLines)
        put("changed_summary", changedSummary)
        put("truncated", truncated)
        put("unchanged", unchanged)
    }
}

/** Redacted persisted record of a single script execution (stored in a bounded ring). */
data class ScriptRunRecord(
    val runAtMs: Long,
    val durationMs: Long,
    val exitCode: Int?,
    val timedOut: Boolean,
    val truncated: Boolean,
    val outputBytes: Int,
    val diffSummary: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("run_at_ms", runAtMs)
        put("duration_ms", durationMs)
        put("exit_code", exitCode ?: JSONObject.NULL)
        put("timed_out", timedOut)
        put("truncated", truncated)
        put("output_bytes", outputBytes)
        put("diff_summary", diffSummary)
    }
}

/** Execution receipt for a bound workspace script. */
data class WorkspaceScriptResult(
    val ok: Boolean,
    val status: String,
    val exitCode: Int? = null,
    val stdout: String = "",
    val stderr: String = "",
    val truncated: Boolean = false,
    val errorType: String? = null,
    val message: String? = null,
    val durationMs: Long = 0L,
    val outputBytes: Int = 0,
    val diff: ScriptOutputDiff? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("status", status)
        put("exit_code", exitCode ?: JSONObject.NULL)
        put("stdout", stdout)
        put("stderr", stderr)
        put("truncated", truncated)
        put("duration_ms", durationMs)
        put("output_bytes", outputBytes)
        if (diff != null) put("diff", diff.toJson())
        if (errorType != null) put("error_type", errorType)
        if (message != null) put("message", message)
    }
}

/**
 * Bounded workspace script registry and runner.
 *
 * - All scripts, the `.registry.json` manifest, bounded `.history/` snapshots, and bounded
 *   `.runs/` execution rings live strictly inside `<workspaceRoot>/scripts`.
 * - Every execution re-validates canonical path/symlink confinement and verifies the script's
 *   SHA-256 digest in constant time before spawning a process.
 * - Arguments are validated strictly against the registered schema and passed only via
 *   `KRONO_ARG_<NAME>` environment variables alongside a minimal non-secret allowlist.
 * - No Root escalation, network variables, model API keys, or caller `ANDROID_*` variables
 *   are ever forwarded.
 */
class WorkspaceScriptRegistry @JvmOverloads constructor(
    private val workspaceRoot: File,
    private val processStarter: ((argv: List<String>, cwd: File, env: Map<String, String>) -> Process)? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val baseEnvProvider: () -> Map<String, String> = { System.getenv() }
) {
    private val lock = sharedLockFor(workspaceRoot)

    private inline fun <T> withRegistryLock(action: () -> T): T = kotlin.synchronized(lock) {
        val canonicalRoot = workspaceRoot.canonicalFile.toPath()
        Files.createDirectories(canonicalRoot)
        val lockFile = canonicalRoot.resolve(REGISTRY_LOCK_FILE_NAME)
        FileChannel.open(
            lockFile,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        ).use { channel ->
            channel.lock().use { action() }
        }
    }

    /**
     * Registers or updates a workspace script binding and records its SHA-256 digest.
     *
     * [relativePath] is workspace-relative and must begin with `scripts/` (for example,
     * `scripts/check.sh`). When updating an existing script with changed content, schema, or
     * metadata, the prior revision is archived up to [MAX_REVISIONS_PER_SCRIPT].
     *
     * [timeoutMs] is strictly validated against `[MIN_TIMEOUT_MS, MAX_TIMEOUT_MS]`;
     * [maxOutputBytes] is clamped strictly inside `[MIN_OUTPUT_BYTES, MAX_OUTPUT_BYTES]`.
     */
    fun register(
        id: String,
        relativePath: String,
        description: String,
        argsSchema: List<ScriptArgSpec> = emptyList(),
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        tags: List<String> = emptyList(),
        maxOutputBytes: Int = MAX_OUTPUT_BYTES
    ): JSONObject {
        if (!SCRIPT_ID_PATTERN.matches(id)) {
            return errorJson("invalid_id", "脚本 ID 必须匹配 ^[a-z][a-z0-9_-]{1,39}$")
        }
        if (description.indexOf('\u0000') >= 0 || description.length > MAX_DESCRIPTION_LENGTH) {
            return errorJson("invalid_description", "脚本描述无效或超过长度上限 ($MAX_DESCRIPTION_LENGTH)")
        }
        if (timeoutMs !in MIN_TIMEOUT_MS..MAX_TIMEOUT_MS) {
            return errorJson("invalid_timeout", "timeoutMs 必须在 ${MIN_TIMEOUT_MS}..${MAX_TIMEOUT_MS} ms 范围内")
        }
        validateSchema(argsSchema)?.let { return errorJson(it.errorType, it.message) }
        val sanitizedTags = sanitizeTags(tags)
        val clampedOutputBytes = clampOutputBytes(maxOutputBytes)

        return withRegistryLock {
            val resolved = resolveScriptFile(relativePath)
            resolved.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
            val normalizedPath = resolved.normalizedPath!!
            val scriptFile = resolved.file!!

            val bytesResult = readRegularScriptBytes(scriptFile)
            bytesResult.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
            val scriptBytes = bytesResult.bytes!!
            val sha256 = sha256Hex(scriptBytes)

            val loaded = loadManifestLocked()
            loaded.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
            val records = loaded.records!!.toMutableMap()

            val existing = records[id]
            if (existing == null && records.size >= MAX_SCRIPTS) {
                return@withRegistryLock errorJson("registry_limit_reached", "已注册脚本数量达到上限 ($MAX_SCRIPTS)")
            }

            val nowMs = clock()
            val version = (existing?.version ?: 0) + 1
            val record = WorkspaceScriptRecord(
                id = id,
                relativePath = normalizedPath,
                sha256 = sha256,
                version = version,
                timeoutMs = timeoutMs,
                description = description.trim(),
                argsSchema = argsSchema.toList(),
                registeredAtMs = nowMs,
                tags = sanitizedTags,
                maxOutputBytes = clampedOutputBytes
            )

            val changed = existing != null && diffRecordFields(existing, record).isNotEmpty()
            val snapshotRejection = writeRevisionSnapshotLocked(id, version, scriptBytes)
            if (snapshotRejection != null) {
                return@withRegistryLock errorJson(snapshotRejection.errorType, snapshotRejection.message)
            }

            records[id] = record
            val saveRejection = saveManifestLocked(records)
            if (saveRejection != null) {
                deleteRevisionSnapshotBestEffortLocked(id, version)
                return@withRegistryLock errorJson(saveRejection.errorType, saveRejection.message)
            }

            if (existing != null) {
                if (changed) {
                    archiveRevisionLocked(existing, archivedAtMs = nowMs, protectedVersion = version)
                } else {
                    deleteRevisionSnapshotBestEffortLocked(id, existing.version)
                }
            }
            enforceGlobalRevisionCapsLocked(protectedScriptId = id, protectedVersion = version)

            JSONObject().apply {
                put("status", "success")
                put("id", record.id)
                put("relative_path", record.relativePath)
                put("sha256", record.sha256)
                put("version", record.version)
                put("timeout_ms", record.timeoutMs)
                put("max_output_bytes", record.maxOutputBytes)
                put("tags", JSONArray(record.tags))
            }
        }
    }

    /**
     * Lists registered script metadata only (never script contents), optionally filtered by
     * [tag] and/or case-insensitive [query], enriched with persisted run statistics.
     */
    fun list(tag: String? = null, query: String? = null): JSONObject = withRegistryLock {
        val loaded = loadManifestLocked()
        loaded.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }

        val hasTagFilter = tag != null && tag.isNotBlank()
        val tagFilter = if (hasTagFilter) sanitizeSingleTag(tag!!) else ""
        if (hasTagFilter && tagFilter.isEmpty()) {
            return@withRegistryLock JSONObject().apply {
                put("status", "success")
                put("count", 0)
                put("scripts", JSONArray())
            }
        }
        val queryFilter = query?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

        val sorted = loaded.records!!.values.sortedBy { it.id }
        val scripts = JSONArray()
        for (record in sorted) {
            if (hasTagFilter && tagFilter !in record.tags) continue
            if (queryFilter != null) {
                val matches = record.id.lowercase(Locale.ROOT).contains(queryFilter) ||
                    record.description.lowercase(Locale.ROOT).contains(queryFilter) ||
                    record.relativePath.lowercase(Locale.ROOT).contains(queryFilter) ||
                    record.tags.any { it.contains(queryFilter) }
                if (!matches) continue
            }
            val runState = loadRunStateLocked(record.id)
            val entry = record.toJson().apply {
                put("run_count", runState.runCount)
                put("fail_count", runState.failCount)
                put("last_run_at_ms", runState.lastRunAtMs ?: JSONObject.NULL)
                put("last_exit_code", runState.lastExitCode ?: JSONObject.NULL)
            }
            scripts.put(entry)
        }
        JSONObject().apply {
            put("status", "success")
            put("count", scripts.length())
            put("scripts", scripts)
        }
    }

    /** Returns archived revision metadata (no script body) for [scriptId], newest first. */
    fun history(scriptId: String): JSONObject = withRegistryLock {
        if (!SCRIPT_ID_PATTERN.matches(scriptId)) {
            return@withRegistryLock errorJson("not_found", "未找到指定脚本")
        }
        val loaded = loadManifestLocked()
        loaded.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
        val current = loaded.records!![scriptId]
            ?: return@withRegistryLock errorJson("not_found", "未找到指定脚本")
        val revisions = loadHistoryIndexLocked(scriptId)
            .sortedByDescending { it.version }
        val array = JSONArray()
        for (rev in revisions) {
            val hasBlob = hasRegularRevisionBlobLocked(scriptId, rev.version)
            array.put(rev.copy(hasSnapshot = hasBlob).toJson())
        }
        JSONObject().apply {
            put("status", "success")
            put("id", scriptId)
            put("current_version", current.version)
            put("count", array.length())
            put("revisions", array)
        }
    }

    /**
     * Restores archived [version] of [scriptId] after verifying its SHA-256 digest in constant
     * time, archives the current active version, and bumps the manifest version cleanly.
     */
    fun rollback(scriptId: String, version: Int): JSONObject = withRegistryLock {
        if (!SCRIPT_ID_PATTERN.matches(scriptId)) {
            return@withRegistryLock errorJson("not_found", "未找到指定脚本")
        }
        val loaded = loadManifestLocked()
        loaded.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
        val records = loaded.records!!.toMutableMap()
        val current = records[scriptId]
            ?: return@withRegistryLock errorJson("not_found", "未找到指定脚本")
        if (version < 1) {
            return@withRegistryLock errorJson("revision_not_found", "未找到指定历史版本")
        }
        val revisions = loadHistoryIndexLocked(scriptId)
        val target = revisions.firstOrNull { it.version == version }
            ?: return@withRegistryLock errorJson("revision_not_found", "未找到指定历史版本")

        val resolved = resolveScriptFile(target.relativePath)
        resolved.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
        val targetFile = resolved.file!!
        val innerPath = validateLexicalScriptPath(target.relativePath).innerPath
            ?: return@withRegistryLock errorJson("invalid_path", "历史版本路径无效")

        val blobResult = readRevisionSnapshotLocked(scriptId, target.version)
        blobResult.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
        val blobBytes = blobResult.bytes!!
        val expectedDigest = decodeSha256Hex(target.sha256)
            ?: return@withRegistryLock errorJson("digest_mismatch", "历史版本摘要无效，已拒绝回滚")
        val actualDigest = sha256Bytes(blobBytes)
        if (!MessageDigest.isEqual(expectedDigest, actualDigest)) {
            return@withRegistryLock errorJson("digest_mismatch", "历史快照摘要与记录不一致，已拒绝回滚")
        }

        val scriptsDirCheck = resolveScriptsDir(createIfMissing = true)
        scriptsDirCheck.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
        val parentCheck = ensureSafeParentDirs(scriptsDirCheck.file!!, innerPath, createIfMissing = true)
        parentCheck.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
        val parentDir = parentCheck.file!!

        val targetPath = targetFile.toPath()
        if (Files.isSymbolicLink(targetPath)) {
            return@withRegistryLock errorJson("path_outside_workspace", "目标脚本路径不能是符号链接")
        }
        if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)
        ) {
            return@withRegistryLock errorJson("not_regular_file", "目标脚本路径不是普通文件")
        }
        val previousFileBytes = if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
            readBoundedBytesOrNull(targetFile, MAX_SCRIPT_BYTES)
        } else {
            null
        }

        val nowMs = clock()
        val newVersion = current.version + 1
        val restored = WorkspaceScriptRecord(
            id = current.id,
            relativePath = resolved.normalizedPath!!,
            sha256 = target.sha256,
            version = newVersion,
            timeoutMs = clampTimeoutMs(target.timeoutMs),
            description = target.description,
            argsSchema = target.argsSchema.toList(),
            registeredAtMs = nowMs,
            tags = sanitizeTags(target.tags),
            maxOutputBytes = clampOutputBytes(target.maxOutputBytes)
        )

        val snapshotRejection = writeRevisionSnapshotLocked(scriptId, newVersion, blobBytes)
        if (snapshotRejection != null) {
            return@withRegistryLock errorJson(snapshotRejection.errorType, snapshotRejection.message)
        }
        val writeRejection = atomicWriteBytes(parentDir, targetFile.name, SCRIPT_TEMP_PREFIX, blobBytes)
        if (writeRejection != null) {
            deleteRevisionSnapshotBestEffortLocked(scriptId, newVersion)
            return@withRegistryLock errorJson(writeRejection.errorType, writeRejection.message)
        }

        records[scriptId] = restored
        val saveRejection = saveManifestLocked(records)
        if (saveRejection != null) {
            if (previousFileBytes != null) {
                atomicWriteBytes(parentDir, targetFile.name, SCRIPT_TEMP_PREFIX, previousFileBytes)
            } else {
                runCatching { targetFile.delete() }
            }
            deleteRevisionSnapshotBestEffortLocked(scriptId, newVersion)
            return@withRegistryLock errorJson(saveRejection.errorType, saveRejection.message)
        }

        archiveRevisionLocked(current, archivedAtMs = nowMs, protectedVersion = newVersion)
        enforceGlobalRevisionCapsLocked(protectedScriptId = scriptId, protectedVersion = newVersion)

        JSONObject().apply {
            put("status", "success")
            put("id", restored.id)
            put("rolled_back_from_version", current.version)
            put("restored_from_version", target.version)
            put("version", restored.version)
            put("relative_path", restored.relativePath)
            put("sha256", restored.sha256)
            put("timeout_ms", restored.timeoutMs)
            put("max_output_bytes", restored.maxOutputBytes)
            put("tags", JSONArray(restored.tags))
        }
    }

    /**
     * Dry-run argument validator against [scriptId]'s registered schema.
     *
     * Never spawns `/system/bin/sh` and never invokes [baseEnvProvider].
     */
    fun validateArgs(scriptId: String, args: JSONObject = JSONObject()): ScriptValidationResult =
        withRegistryLock {
            if (!SCRIPT_ID_PATTERN.matches(scriptId)) {
                return@withRegistryLock ScriptValidationResult(
                    valid = false,
                    warnings = listOf("not_found: 未找到指定脚本")
                )
            }
            val loaded = loadManifestLocked()
            loaded.rejection?.let {
                return@withRegistryLock ScriptValidationResult(
                    valid = false,
                    warnings = listOf("${it.errorType}: ${it.message}")
                )
            }
            val record = loaded.records!![scriptId]
                ?: return@withRegistryLock ScriptValidationResult(
                    valid = false,
                    warnings = listOf("not_found: 未找到指定脚本")
                )

            val byName = record.argsSchema.associateBy { it.name }
            val unknownArgs = ArrayList<String>()
            val providedKeys = args.keys()
            while (providedKeys.hasNext()) {
                val key = providedKeys.next()
                if (key !in byName) {
                    unknownArgs.add(key)
                }
            }
            unknownArgs.sort()

            val missingRequired = ArrayList<String>()
            val typeErrors = ArrayList<String>()
            val resolvedEnvKeys = ArrayList<String>()
            val warnings = ArrayList<String>()

            for (spec in record.argsSchema) {
                if (!args.has(spec.name)) {
                    if (spec.required) missingRequired.add(spec.name)
                    continue
                }
                when (val check = validateSingleArg(spec, args)) {
                    is ArgCheck.Valid -> {
                        resolvedEnvKeys.add(ARG_ENV_PREFIX + spec.name)
                        if (check.warning != null) warnings.add(check.warning)
                    }
                    is ArgCheck.Invalid -> {
                        typeErrors.add("${spec.name}: ${check.detail}")
                    }
                }
            }

            // Advisory non-executing integrity check (reads script file only, never base env).
            val resolved = resolveScriptFile(record.relativePath)
            if (resolved.rejection != null) {
                warnings.add("${resolved.rejection.errorType}: ${resolved.rejection.message}")
            } else {
                val bytesResult = readRegularScriptBytes(resolved.file!!)
                if (bytesResult.rejection != null) {
                    warnings.add("${bytesResult.rejection.errorType}: ${bytesResult.rejection.message}")
                } else {
                    val expected = decodeSha256Hex(record.sha256)
                    val actual = sha256Bytes(bytesResult.bytes!!)
                    if (expected == null || !MessageDigest.isEqual(expected, actual)) {
                        warnings.add("digest_mismatch: 脚本内容与注册摘要不一致，执行时会被拒绝")
                    }
                }
            }

            val valid = missingRequired.isEmpty() && unknownArgs.isEmpty() && typeErrors.isEmpty()
            ScriptValidationResult(
                valid = valid,
                missingRequired = missingRequired,
                unknownArgs = unknownArgs,
                typeErrors = typeErrors,
                resolvedEnvKeys = resolvedEnvKeys,
                warnings = warnings
            )
        }

    /** Returns the persisted redacted execution history ring (up to [MAX_RUN_HISTORY]) for [scriptId]. */
    fun runHistory(scriptId: String): JSONObject = withRegistryLock {
        if (!SCRIPT_ID_PATTERN.matches(scriptId)) {
            return@withRegistryLock errorJson("not_found", "未找到指定脚本")
        }
        val loaded = loadManifestLocked()
        loaded.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
        if (!loaded.records!!.containsKey(scriptId)) {
            return@withRegistryLock errorJson("not_found", "未找到指定脚本")
        }
        val state = loadRunStateLocked(scriptId)
        val runs = JSONArray()
        state.history.forEach { runs.put(it.toJson()) }
        JSONObject().apply {
            put("status", "success")
            put("id", scriptId)
            put("run_count", state.runCount)
            put("fail_count", state.failCount)
            put("last_run_at_ms", state.lastRunAtMs ?: JSONObject.NULL)
            put("last_exit_code", state.lastExitCode ?: JSONObject.NULL)
            put("last_stdout_sha256", state.lastStdoutSha256 ?: JSONObject.NULL)
            put("count", runs.length())
            put("runs", runs)
        }
    }

    /**
     * Produces a deterministic export manifest for all scripts (or the specified [scriptIds]).
     * Set [includeBody] to `false` for a metadata + SHA-256 manifest only.
     */
    fun exportBundle(
        scriptIds: Collection<String>? = null,
        includeBody: Boolean = true
    ): JSONObject = withRegistryLock {
        val loaded = loadManifestLocked()
        loaded.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
        val records = loaded.records!!

        val selected = if (scriptIds == null) {
            records.values.sortedBy { it.id }
        } else {
            val uniqueIds = scriptIds.toCollection(LinkedHashSet()).sorted()
            val list = ArrayList<WorkspaceScriptRecord>(uniqueIds.size)
            for (id in uniqueIds) {
                if (!SCRIPT_ID_PATTERN.matches(id)) {
                    return@withRegistryLock errorJson("not_found", "未找到指定脚本")
                }
                val record = records[id]
                    ?: return@withRegistryLock errorJson("not_found", "未找到指定脚本")
                list.add(record)
            }
            list
        }

        if (selected.size > MAX_SCRIPTS) {
            return@withRegistryLock errorJson("bundle_limit_reached", "导出脚本数量超过上限 ($MAX_SCRIPTS)")
        }

        val entries = JSONArray()
        val canonicalEntries = ArrayList<CanonicalBundleEntry>(selected.size)
        var totalBodyBytes = 0

        for (record in selected) {
            var bodyBase64: String? = null
            var sizeBytes: Long? = null
            if (includeBody) {
                val resolved = resolveScriptFile(record.relativePath)
                resolved.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
                val bytesResult = readRegularScriptBytes(resolved.file!!)
                bytesResult.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
                val bytes = bytesResult.bytes!!
                val expected = decodeSha256Hex(record.sha256)
                    ?: return@withRegistryLock errorJson("digest_mismatch", "注册摘要无效，已拒绝导出")
                if (!MessageDigest.isEqual(expected, sha256Bytes(bytes))) {
                    return@withRegistryLock errorJson("digest_mismatch", "脚本内容摘要与注册记录不一致，已拒绝导出")
                }
                totalBodyBytes += bytes.size
                if (totalBodyBytes > MAX_BUNDLE_BYTES) {
                    return@withRegistryLock errorJson("bundle_too_large", "导出 bundle 超过大小上限 ($MAX_BUNDLE_BYTES bytes)")
                }
                bodyBase64 = Base64.getEncoder().encodeToString(bytes)
                sizeBytes = bytes.size.toLong()
            }

            val item = record.toJson().apply {
                if (includeBody) {
                    put("body_encoding", "base64")
                    put("body_base64", bodyBase64)
                    put("size_bytes", sizeBytes)
                }
            }
            entries.put(item)
            canonicalEntries.add(CanonicalBundleEntry(record, bodyBase64))
        }

        val digest = computeBundleDigest(canonicalEntries)
        JSONObject().apply {
            put("status", "success")
            put("bundle_version", BUNDLE_VERSION)
            put("include_body", includeBody)
            put("exported_at_ms", clock())
            put("count", entries.length())
            put("bundle_digest", digest)
            put("scripts", entries)
        }
    }

    /**
     * Validates and optionally applies an exported bundle manifest.
     *
     * Reports per-entry status in `NEW`, `CONFLICT_DIFF`, `IDENTICAL`, or `INVALID_DIGEST`.
     * When [dryRun] is `true`, no filesystem or manifest mutations are performed.
     */
    fun importBundle(bundle: JSONObject, dryRun: Boolean = true): JSONObject = withRegistryLock {
        val bundleVersion = exactInt(bundle.opt("bundle_version"))
            ?: return@withRegistryLock errorJson("invalid_bundle", "bundle_version 缺失或无效")
        if (bundleVersion != BUNDLE_VERSION) {
            return@withRegistryLock errorJson("invalid_bundle", "不支持的 bundle_version ($bundleVersion)")
        }
        val scriptsArray = bundle.optJSONArray("scripts")
            ?: return@withRegistryLock errorJson("invalid_bundle", "bundle 缺少 scripts 数组")
        if (scriptsArray.length() > MAX_SCRIPTS) {
            return@withRegistryLock errorJson("bundle_limit_reached", "bundle 条目数量超过上限 ($MAX_SCRIPTS)")
        }

        val loaded = loadManifestLocked()
        loaded.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
        val existingRecords = loaded.records!!

        val parsedEntries = ArrayList<ParsedBundleEntry>(scriptsArray.length())
        val seenIds = HashSet<String>()
        val canonicalForDigest = ArrayList<CanonicalBundleEntry>(scriptsArray.length())
        var totalDecodedBytes = 0

        for (i in 0 until scriptsArray.length()) {
            val item = scriptsArray.optJSONObject(i)
                ?: return@withRegistryLock errorJson("invalid_bundle", "bundle scripts 项必须是对象")
            val parsed = parseBundleEntry(item, totalDecodedBytes)
            if (parsed.duplicateCheckId != null && !seenIds.add(parsed.duplicateCheckId)) {
                return@withRegistryLock errorJson("invalid_bundle", "bundle 存在重复脚本 ID")
            }
            if (parsed.record != null) {
                canonicalForDigest.add(CanonicalBundleEntry(parsed.record, parsed.rawBodyBase64))
            }
            if (parsed.decodedBytes != null) {
                totalDecodedBytes += parsed.decodedBytes.size
            }
            parsedEntries.add(parsed)
        }

        val expectedBundleDigest = if (!bundle.has("bundle_digest") || bundle.isNull("bundle_digest")) {
            null
        } else {
            bundle.opt("bundle_digest") as? String ?: ""
        }
        val bundleDigestStatus = when {
            expectedBundleDigest == null -> "missing"
            parsedEntries.any { it.record == null } -> "mismatch"
            else -> {
                val expectedBytes = decodeSha256Hex(expectedBundleDigest)
                val actualBytes = decodeSha256Hex(computeBundleDigest(canonicalForDigest))
                if (expectedBytes != null && actualBytes != null && MessageDigest.isEqual(expectedBytes, actualBytes)) {
                    "valid"
                } else {
                    "mismatch"
                }
            }
        }
        val bundleDigestValid = bundleDigestStatus == "valid"

        var newCount = 0
        var identicalCount = 0
        var conflictDiffCount = 0
        var invalidDigestCount = 0

        val classifications = ArrayList<ClassifiedBundleEntry>(parsedEntries.size)
        for (entry in parsedEntries) {
            if (entry.invalidReason != null || entry.record == null) {
                invalidDigestCount++
                classifications.add(
                    ClassifiedBundleEntry(
                        id = entry.displayId,
                        status = BUNDLE_STATUS_INVALID_DIGEST,
                        relativePath = entry.displayPath,
                        sha256 = entry.displaySha256,
                        reason = entry.invalidReason ?: "invalid_entry",
                        diffFields = emptyList(),
                        parsed = entry
                    )
                )
                continue
            }

            val candidate = entry.record
            val expectedDigest = decodeSha256Hex(candidate.sha256)
            if (expectedDigest == null) {
                invalidDigestCount++
                classifications.add(
                    ClassifiedBundleEntry(
                        id = candidate.id,
                        status = BUNDLE_STATUS_INVALID_DIGEST,
                        relativePath = candidate.relativePath,
                        sha256 = candidate.sha256,
                        reason = "invalid_sha256",
                        diffFields = emptyList(),
                        parsed = entry
                    )
                )
                continue
            }

            var verifiedBytes = entry.decodedBytes
            if (verifiedBytes != null) {
                if (!MessageDigest.isEqual(expectedDigest, sha256Bytes(verifiedBytes))) {
                    invalidDigestCount++
                    classifications.add(
                        ClassifiedBundleEntry(
                            id = candidate.id,
                            status = BUNDLE_STATUS_INVALID_DIGEST,
                            relativePath = candidate.relativePath,
                            sha256 = candidate.sha256,
                            reason = "digest_mismatch",
                            diffFields = emptyList(),
                            parsed = entry
                        )
                    )
                    continue
                }
            } else {
                // Metadata-only entry: must match an existing confined local script file.
                val resolved = resolveScriptFile(candidate.relativePath)
                if (resolved.rejection != null) {
                    invalidDigestCount++
                    classifications.add(
                        ClassifiedBundleEntry(
                            id = candidate.id,
                            status = BUNDLE_STATUS_INVALID_DIGEST,
                            relativePath = candidate.relativePath,
                            sha256 = candidate.sha256,
                            reason = resolved.rejection.errorType,
                            diffFields = emptyList(),
                            parsed = entry
                        )
                    )
                    continue
                }
                val bytesResult = readRegularScriptBytes(resolved.file!!)
                if (bytesResult.rejection != null) {
                    invalidDigestCount++
                    classifications.add(
                        ClassifiedBundleEntry(
                            id = candidate.id,
                            status = BUNDLE_STATUS_INVALID_DIGEST,
                            relativePath = candidate.relativePath,
                            sha256 = candidate.sha256,
                            reason = "metadata_only_missing_script",
                            diffFields = emptyList(),
                            parsed = entry
                        )
                    )
                    continue
                }
                val localBytes = bytesResult.bytes!!
                if (!MessageDigest.isEqual(expectedDigest, sha256Bytes(localBytes))) {
                    invalidDigestCount++
                    classifications.add(
                        ClassifiedBundleEntry(
                            id = candidate.id,
                            status = BUNDLE_STATUS_INVALID_DIGEST,
                            relativePath = candidate.relativePath,
                            sha256 = candidate.sha256,
                            reason = "local_digest_mismatch",
                            diffFields = emptyList(),
                            parsed = entry
                        )
                    )
                    continue
                }
                verifiedBytes = localBytes
            }

            val existing = existingRecords[candidate.id]
            if (existing == null) {
                newCount++
                classifications.add(
                    ClassifiedBundleEntry(
                        id = candidate.id,
                        status = BUNDLE_STATUS_NEW,
                        relativePath = candidate.relativePath,
                        sha256 = candidate.sha256,
                        reason = null,
                        diffFields = emptyList(),
                        parsed = entry.copy(decodedBytes = verifiedBytes)
                    )
                )
            } else {
                val diffs = diffRecordFields(existing, candidate)
                if (diffs.isEmpty()) {
                    identicalCount++
                    classifications.add(
                        ClassifiedBundleEntry(
                            id = candidate.id,
                            status = BUNDLE_STATUS_IDENTICAL,
                            relativePath = candidate.relativePath,
                            sha256 = candidate.sha256,
                            reason = null,
                            diffFields = emptyList(),
                            parsed = entry.copy(decodedBytes = verifiedBytes)
                        )
                    )
                } else {
                    conflictDiffCount++
                    classifications.add(
                        ClassifiedBundleEntry(
                            id = candidate.id,
                            status = BUNDLE_STATUS_CONFLICT_DIFF,
                            relativePath = candidate.relativePath,
                            sha256 = candidate.sha256,
                            reason = null,
                            diffFields = diffs,
                            parsed = entry.copy(decodedBytes = verifiedBytes)
                        )
                    )
                }
            }
        }

        val summaryJson = JSONObject().apply {
            put("new", newCount)
            put("identical", identicalCount)
            put("conflict_diff", conflictDiffCount)
            put("invalid_digest", invalidDigestCount)
        }

        if (dryRun) {
            val reportEntries = JSONArray()
            classifications.forEach { reportEntries.put(it.toJson(applied = false)) }
            return@withRegistryLock JSONObject().apply {
                put("status", "success")
                put("dry_run", true)
                put("applied", false)
                put("applied_count", 0)
                put("bundle_digest_status", bundleDigestStatus)
                put("bundle_digest_valid", bundleDigestValid)
                put("total", classifications.size)
                put("summary", summaryJson)
                put("entries", reportEntries)
            }
        }

        if (bundleDigestStatus == "mismatch") {
            val reportEntries = JSONArray()
            classifications.forEach { reportEntries.put(it.toJson(applied = false)) }
            return@withRegistryLock JSONObject().apply {
                put("status", "error")
                put("error_type", "invalid_bundle_digest")
                put("message", "bundle_digest 与条目内容不一致，已拒绝应用")
                put("dry_run", false)
                put("applied", false)
                put("applied_count", 0)
                put("bundle_digest_status", bundleDigestStatus)
                put("bundle_digest_valid", false)
                put("total", classifications.size)
                put("summary", summaryJson)
                put("entries", reportEntries)
            }
        }

        if (existingRecords.size + newCount > MAX_SCRIPTS) {
            return@withRegistryLock errorJson("registry_limit_reached", "导入后脚本数量超过上限 ($MAX_SCRIPTS)")
        }

        val updatedRecords = existingRecords.toMutableMap()
        val appliedResults = ArrayList<JSONObject>(classifications.size)
        val pendingArchives = ArrayList<Triple<WorkspaceScriptRecord, Long, Int>>()
        var appliedCount = 0
        val nowMs = clock()

        for (item in classifications) {
            if (item.status != BUNDLE_STATUS_NEW && item.status != BUNDLE_STATUS_CONFLICT_DIFF) {
                appliedResults.add(item.toJson(applied = false))
                continue
            }
            val candidate = item.parsed.record!!
            val bytes = item.parsed.decodedBytes!!
            val hasBody = item.parsed.hasBody
            val resolved = resolveScriptFile(candidate.relativePath)
            if (resolved.rejection != null) {
                appliedResults.add(item.toJson(applied = false, overrideReason = resolved.rejection.errorType))
                continue
            }
            val targetFile = resolved.file!!
            val innerPath = validateLexicalScriptPath(candidate.relativePath).innerPath
            if (innerPath == null) {
                appliedResults.add(item.toJson(applied = false, overrideReason = "invalid_path"))
                continue
            }

            if (hasBody) {
                val scriptsDirCheck = resolveScriptsDir(createIfMissing = true)
                if (scriptsDirCheck.rejection != null) {
                    appliedResults.add(item.toJson(applied = false, overrideReason = scriptsDirCheck.rejection.errorType))
                    continue
                }
                val parentCheck = ensureSafeParentDirs(scriptsDirCheck.file!!, innerPath, createIfMissing = true)
                if (parentCheck.rejection != null) {
                    appliedResults.add(item.toJson(applied = false, overrideReason = parentCheck.rejection.errorType))
                    continue
                }
                val targetPath = targetFile.toPath()
                if (Files.isSymbolicLink(targetPath) ||
                    (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS) &&
                        !Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS))
                ) {
                    appliedResults.add(item.toJson(applied = false, overrideReason = "path_outside_workspace"))
                    continue
                }
                val writeRejection = atomicWriteBytes(parentCheck.file!!, targetFile.name, SCRIPT_TEMP_PREFIX, bytes)
                if (writeRejection != null) {
                    appliedResults.add(item.toJson(applied = false, overrideReason = writeRejection.errorType))
                    continue
                }
            }

            val existing = existingRecords[candidate.id]
            val newVersion = (existing?.version ?: 0) + 1
            val snapshotRejection = writeRevisionSnapshotLocked(candidate.id, newVersion, bytes)
            if (snapshotRejection != null) {
                appliedResults.add(item.toJson(applied = false, overrideReason = snapshotRejection.errorType))
                continue
            }
            updatedRecords[candidate.id] = candidate.copy(
                relativePath = resolved.normalizedPath!!,
                version = newVersion,
                registeredAtMs = nowMs
            )
            if (existing != null) {
                pendingArchives.add(Triple(existing, nowMs, newVersion))
            }
            appliedCount++
            appliedResults.add(item.toJson(applied = true, newVersion = newVersion))
        }

        if (appliedCount > 0) {
            val saveRejection = saveManifestLocked(updatedRecords)
            if (saveRejection != null) {
                return@withRegistryLock errorJson(saveRejection.errorType, saveRejection.message)
            }
            for ((prior, archivedAt, activeVersion) in pendingArchives) {
                archiveRevisionLocked(prior, archivedAtMs = archivedAt, protectedVersion = activeVersion)
            }
            enforceGlobalRevisionCapsLocked(protectedScriptId = null, protectedVersion = -1)
        }

        val reportEntries = JSONArray()
        appliedResults.forEach { reportEntries.put(it) }
        JSONObject().apply {
            put("status", "success")
            put("dry_run", false)
            put("applied", appliedCount > 0)
            put("applied_count", appliedCount)
            put("bundle_digest_status", bundleDigestStatus)
            put("bundle_digest_valid", bundleDigestValid)
            put("total", classifications.size)
            put("summary", summaryJson)
            put("entries", reportEntries)
        }
    }

    /** Removes a script entry from the manifest without deleting the underlying script file. */
    fun remove(id: String): JSONObject = withRegistryLock {
        if (!SCRIPT_ID_PATTERN.matches(id)) {
            return@withRegistryLock errorJson("not_found", "未找到指定脚本")
        }
        val loaded = loadManifestLocked()
        loaded.rejection?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
        val records = loaded.records!!.toMutableMap()
        if (records.remove(id) == null) {
            return@withRegistryLock errorJson("not_found", "未找到指定脚本")
        }
        saveManifestLocked(records)?.let { return@withRegistryLock errorJson(it.errorType, it.message) }
        deleteHistoryBestEffortLocked(id)
        deleteRunStateBestEffortLocked(id)
        JSONObject().apply {
            put("status", "success")
            put("id", id)
            put("removed", true)
        }
    }

    /**
     * Re-validates confinement, SHA-256 digest, and argument schema, then runs the script
     * with a strictly allowlisted environment, clamped timeout/output ceilings, scrubbed line
     * diffing, and persisted execution history.
     */
    fun run(id: String, args: JSONObject = JSONObject()): WorkspaceScriptResult {
        val prepared = withRegistryLock {
            if (!SCRIPT_ID_PATTERN.matches(id)) {
                return@withRegistryLock PreparedRun.Rejected("not_found", "未找到指定脚本")
            }
            val loaded = loadManifestLocked()
            loaded.rejection?.let { return@withRegistryLock PreparedRun.Rejected(it.errorType, it.message) }
            val record = loaded.records!![id]
                ?: return@withRegistryLock PreparedRun.Rejected("not_found", "未找到指定脚本")

            val resolved = resolveScriptFile(record.relativePath)
            resolved.rejection?.let { return@withRegistryLock PreparedRun.Rejected(it.errorType, it.message) }
            val scriptFile = resolved.file!!

            val bytesResult = readRegularScriptBytes(scriptFile)
            bytesResult.rejection?.let { return@withRegistryLock PreparedRun.Rejected(it.errorType, it.message) }
            val expectedDigest = decodeSha256Hex(record.sha256)
                ?: return@withRegistryLock PreparedRun.Rejected("digest_mismatch", "注册摘要无效，已拒绝执行")
            val actualDigest = sha256Bytes(bytesResult.bytes!!)
            if (!MessageDigest.isEqual(expectedDigest, actualDigest)) {
                return@withRegistryLock PreparedRun.Rejected("digest_mismatch", "脚本内容摘要与注册记录不一致，已拒绝执行")
            }

            val validatedArgs = validateAndEncodeArgs(record.argsSchema, args)
            validatedArgs.rejection?.let { return@withRegistryLock PreparedRun.Rejected(it.errorType, it.message) }

            val env = buildRestrictedEnv(baseEnvProvider(), validatedArgs.envEntries!!)
            PreparedRun.Ready(
                record = record,
                effectiveTimeoutMs = clampTimeoutMs(record.timeoutMs),
                effectiveMaxOutputBytes = clampOutputBytes(record.maxOutputBytes),
                validatedScriptBytes = bytesResult.bytes!!,
                canonicalWorkspace = workspaceRoot.canonicalFile,
                env = env
            )
        }

        if (prepared is PreparedRun.Rejected) {
            return WorkspaceScriptResult(
                ok = false,
                status = "error",
                errorType = prepared.errorType,
                message = prepared.message
            )
        }

        val ready = prepared as PreparedRun.Ready
        val startedAtMs = clock()
        val scriptSnapshot = try {
            File.createTempFile("krono-workspace-script-", ".sh")
        } catch (_: Throwable) {
            return WorkspaceScriptResult(
                ok = false,
                status = "error",
                errorType = "launch_failed",
                message = "准备脚本快照失败"
            )
        }
        try {
            scriptSnapshot.writeBytes(ready.validatedScriptBytes)
        } catch (_: Throwable) {
            scriptSnapshot.delete()
            return WorkspaceScriptResult(
                ok = false,
                status = "error",
                errorType = "launch_failed",
                message = "准备脚本快照失败"
            )
        }
        val isolateProcessGroup = processStarter == null
        val argv = if (isolateProcessGroup) {
            listOf(
                SETSID_BINARY,
                "-w",
                SHELL_BINARY,
                "-c",
                PROCESS_GROUP_WRAPPER,
                "krono-workspace-script",
                SHELL_BINARY,
                scriptSnapshot.canonicalPath
            )
        } else {
            listOf(SHELL_BINARY, scriptSnapshot.canonicalPath)
        }
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ready.effectiveTimeoutMs)
        val process = try {
            processStarter?.invoke(argv, ready.canonicalWorkspace, ready.env) ?: ProcessBuilder(argv).apply {
                directory(ready.canonicalWorkspace)
                environment().clear()
                environment().putAll(ready.env)
            }.start()
        } catch (_: Throwable) {
            scriptSnapshot.delete()
            return WorkspaceScriptResult(
                ok = false,
                status = "error",
                errorType = "launch_failed",
                message = "启动脚本进程失败"
            )
        }
        val stdoutCapture = BoundedStreamCapture(ready.effectiveMaxOutputBytes)
        val stderrCapture = BoundedStreamCapture(ready.effectiveMaxOutputBytes)

        return try {
            var processGroupId: Int? = null
            if (isolateProcessGroup) {
                val handshake = readProcessGroupId(process, deadlineNanos)
                if (handshake.interrupted) {
                    closeProcessStdin(process)
                    terminateProcess(process)
                    Thread.currentThread().interrupt()
                    return WorkspaceScriptResult(
                        ok = false,
                        status = "error",
                        errorType = "interrupted",
                        message = "脚本执行被中断"
                    )
                }
                processGroupId = handshake.processGroupId
                if (processGroupId == null) {
                    closeProcessStdin(process)
                    terminateProcess(process)
                    if (handshake.timedOut) {
                        val durationMs = (clock() - startedAtMs).coerceAtLeast(0L)
                        val diff = recordRunLocked(
                            scriptId = ready.record.id,
                            runAtMs = startedAtMs,
                            durationMs = durationMs,
                            ok = false,
                            exitCode = null,
                            timedOut = true,
                            truncated = false,
                            outputBytes = 0,
                            stdout = ""
                        )
                        return WorkspaceScriptResult(
                            ok = false,
                            status = "timed_out",
                            errorType = "timeout",
                            message = "脚本执行超时 (${ready.effectiveTimeoutMs}ms)",
                            durationMs = durationMs,
                            diff = diff
                        )
                    }
                    return WorkspaceScriptResult(
                        ok = false,
                        status = "error",
                        errorType = "launch_failed",
                        message = "无法确认脚本进程组，已终止进程"
                    )
                }
            }

            val outDrain = drainStreamAsync(process.inputStream, stdoutCapture, "ws-script-out-${ready.record.id}")
            val errDrain = drainStreamAsync(process.errorStream, stderrCapture, "ws-script-err-${ready.record.id}")
            if (isolateProcessGroup) {
                if (remainingTimeoutMs(deadlineNanos) <= 0) {
                    terminateProcessAndDrain(process, processGroupId, outDrain, errDrain)
                    val durationMs = (clock() - startedAtMs).coerceAtLeast(0L)
                    val diff = recordRunLocked(
                        scriptId = ready.record.id,
                        runAtMs = startedAtMs,
                        durationMs = durationMs,
                        ok = false,
                        exitCode = null,
                        timedOut = true,
                        truncated = false,
                        outputBytes = 0,
                        stdout = ""
                    )
                    return WorkspaceScriptResult(
                        ok = false,
                        status = "timed_out",
                        errorType = "timeout",
                        message = "脚本执行超时 (${ready.effectiveTimeoutMs}ms)",
                        durationMs = durationMs,
                        diff = diff
                    )
                }
                val acknowledged = runCatching {
                    process.outputStream.write(SCRIPT_START_ACK.toByteArray(Charsets.US_ASCII))
                    process.outputStream.flush()
                }.isSuccess
                if (!acknowledged) {
                    terminateProcessAndDrain(process, processGroupId, outDrain, errDrain)
                    return WorkspaceScriptResult(
                        ok = false,
                        status = "error",
                        errorType = "launch_failed",
                        message = "无法确认脚本进程组，已终止进程"
                    )
                }
            }

            val exited = try {
                val remainingMs = remainingTimeoutMs(deadlineNanos)
                if (remainingMs <= 0) false else process.waitFor(remainingMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                terminateProcessAndDrain(process, processGroupId, outDrain, errDrain)
                val (stdout, outTruncated) = stdoutCapture.snapshot()
                val (stderr, errTruncated) = stderrCapture.snapshot()
                val totalOutputBytes = stdoutCapture.byteCount() + stderrCapture.byteCount()
                val durationMs = (clock() - startedAtMs).coerceAtLeast(0L)
                val diff = recordRunLocked(
                    scriptId = ready.record.id,
                    runAtMs = startedAtMs,
                    durationMs = durationMs,
                    ok = false,
                    exitCode = null,
                    timedOut = false,
                    truncated = outTruncated || errTruncated,
                    outputBytes = totalOutputBytes,
                    stdout = stdout
                )
                Thread.currentThread().interrupt()
                return WorkspaceScriptResult(
                    ok = false,
                    status = "error",
                    stdout = stdout,
                    stderr = stderr,
                    truncated = outTruncated || errTruncated,
                    errorType = "interrupted",
                    message = "脚本执行被中断",
                    durationMs = durationMs,
                    outputBytes = totalOutputBytes,
                    diff = diff
                )
            }

            if (!exited) {
                terminateProcessAndDrain(process, processGroupId, outDrain, errDrain)
                val (stdout, outTruncated) = stdoutCapture.snapshot()
                val (stderr, errTruncated) = stderrCapture.snapshot()
                val totalOutputBytes = stdoutCapture.byteCount() + stderrCapture.byteCount()
                val durationMs = (clock() - startedAtMs).coerceAtLeast(0L)
                val diff = recordRunLocked(
                    scriptId = ready.record.id,
                    runAtMs = startedAtMs,
                    durationMs = durationMs,
                    ok = false,
                    exitCode = null,
                    timedOut = true,
                    truncated = outTruncated || errTruncated,
                    outputBytes = totalOutputBytes,
                    stdout = stdout
                )
                return WorkspaceScriptResult(
                    ok = false,
                    status = "timed_out",
                    exitCode = null,
                    stdout = stdout,
                    stderr = stderr,
                    truncated = outTruncated || errTruncated,
                    errorType = "timeout",
                    message = "脚本执行超时 (${ready.effectiveTimeoutMs}ms)",
                    durationMs = durationMs,
                    outputBytes = totalOutputBytes,
                    diff = diff
                )
            }

            processGroupId?.let(::terminateProcessGroup)
            finishOutputDrain(process, outDrain, errDrain)
            val exitCode = runCatching { process.exitValue() }.getOrDefault(-1)
            val (stdout, outTruncated) = stdoutCapture.snapshot()
            val (stderr, errTruncated) = stderrCapture.snapshot()
            val totalOutputBytes = stdoutCapture.byteCount() + stderrCapture.byteCount()
            val durationMs = (clock() - startedAtMs).coerceAtLeast(0L)
            val ok = exitCode == 0
            val diff = recordRunLocked(
                scriptId = ready.record.id,
                runAtMs = startedAtMs,
                durationMs = durationMs,
                ok = ok,
                exitCode = exitCode,
                timedOut = false,
                truncated = outTruncated || errTruncated,
                outputBytes = totalOutputBytes,
                stdout = stdout
            )
            WorkspaceScriptResult(
                ok = ok,
                status = if (ok) "completed" else "failed",
                exitCode = exitCode,
                stdout = stdout,
                stderr = stderr,
                truncated = outTruncated || errTruncated,
                errorType = if (ok) null else "non_zero_exit",
                message = if (ok) null else "脚本以非零状态退出 ($exitCode)",
                durationMs = durationMs,
                outputBytes = totalOutputBytes,
                diff = diff
            )
        } finally {
            closeProcessStreams(process)
            scriptSnapshot.delete()
        }
    }

    private fun validateSchema(schema: List<ScriptArgSpec>): ToolAccessRejection? {
        if (schema.size > MAX_ARGS) {
            return ToolAccessRejection("invalid_schema", "参数数量超过上限 ($MAX_ARGS)")
        }
        val seenNames = HashSet<String>()
        for (spec in schema) {
            if (!ARG_NAME_PATTERN.matches(spec.name)) {
                return ToolAccessRejection("invalid_arg_name", "参数名不合法")
            }
            if (!seenNames.add(spec.name.lowercase(Locale.ROOT))) {
                return ToolAccessRejection("duplicate_arg_name", "参数名重复")
            }
            when (spec.type) {
                ScriptArgType.STRING -> {
                    if (spec.maxLength !in 1..MAX_STRING_ARG_LENGTH) {
                        return ToolAccessRejection(
                            "invalid_schema",
                            "字符串参数 maxLength 必须在 1..$MAX_STRING_ARG_LENGTH 范围内"
                        )
                    }
                }
                ScriptArgType.INT -> {
                    if (spec.minValue != null && spec.maxValue != null && spec.minValue > spec.maxValue) {
                        return ToolAccessRejection("invalid_schema", "整数参数 minValue 不能大于 maxValue")
                    }
                }
                ScriptArgType.BOOLEAN -> Unit
            }
        }
        return null
    }

    private fun validateSingleArg(spec: ScriptArgSpec, args: JSONObject): ArgCheck {
        val raw = try {
            args.get(spec.name)
        } catch (_: JSONException) {
            return ArgCheck.Invalid("invalid_arg_type", "参数读取失败")
        }
        if (raw === JSONObject.NULL) {
            return ArgCheck.Invalid("invalid_arg_type", "参数值不能为 null")
        }
        return when (spec.type) {
            ScriptArgType.STRING -> {
                if (raw !is String) {
                    return ArgCheck.Invalid("invalid_arg_type", "参数类型应为 STRING")
                }
                if (raw.indexOf('\u0000') >= 0) {
                    return ArgCheck.Invalid("invalid_arg_value", "字符串参数不能包含空字符")
                }
                if (raw.length > spec.maxLength) {
                    return ArgCheck.Invalid("arg_too_long", "字符串参数超过最大长度限制 (${spec.maxLength})")
                }
                val warning = when {
                    raw.isEmpty() -> "${spec.name}: 空字符串"
                    looksLikeSecret(raw) -> "${spec.name}: 疑似包含敏感凭据，请避免通过参数传递密钥"
                    else -> null
                }
                ArgCheck.Valid(raw, warning)
            }
            ScriptArgType.INT -> {
                val number = when (raw) {
                    is Byte -> raw.toLong()
                    is Short -> raw.toLong()
                    is Int -> raw.toLong()
                    is Long -> raw
                    is java.math.BigInteger -> {
                        return ArgCheck.Invalid("arg_out_of_range", "整数参数超出范围")
                    }
                    else -> {
                        return ArgCheck.Invalid("invalid_arg_type", "参数类型应为 INT")
                    }
                }
                if (spec.minValue != null && number < spec.minValue) {
                    return ArgCheck.Invalid("arg_out_of_range", "整数参数低于最小值限制 (${spec.minValue})")
                }
                if (spec.maxValue != null && number > spec.maxValue) {
                    return ArgCheck.Invalid("arg_out_of_range", "整数参数高于最大值限制 (${spec.maxValue})")
                }
                ArgCheck.Valid(number.toString(), null)
            }
            ScriptArgType.BOOLEAN -> {
                if (raw !is Boolean) {
                    return ArgCheck.Invalid("invalid_arg_type", "参数类型应为 BOOLEAN")
                }
                ArgCheck.Valid(raw.toString(), null)
            }
        }
    }

    private fun validateAndEncodeArgs(schema: List<ScriptArgSpec>, args: JSONObject): EncodedArgs {
        val byName = schema.associateBy { it.name }
        val providedKeys = args.keys()
        while (providedKeys.hasNext()) {
            val key = providedKeys.next()
            if (key !in byName) {
                return EncodedArgs(rejection = ToolAccessRejection("unknown_arg", "存在未在参数模式中声明的参数"))
            }
        }

        val encoded = LinkedHashMap<String, String>()
        for (spec in schema) {
            if (!args.has(spec.name)) {
                if (spec.required) {
                    return EncodedArgs(rejection = ToolAccessRejection("missing_arg", "缺少必填参数"))
                }
                continue
            }
            when (val check = validateSingleArg(spec, args)) {
                is ArgCheck.Valid -> encoded[ARG_ENV_PREFIX + spec.name] = check.valueString
                is ArgCheck.Invalid -> return EncodedArgs(
                    rejection = ToolAccessRejection(check.errorType, check.detail)
                )
            }
        }
        return EncodedArgs(envEntries = encoded)
    }

    private fun resolveScriptsDir(createIfMissing: Boolean): PathCheck {
        val wsCheck = ToolAccessPolicy.resolveWorkspacePath(workspaceRoot, SCRIPTS_DIR_NAME)
        wsCheck.rejection?.let { return PathCheck(rejection = it) }

        val canonicalRoot = try {
            workspaceRoot.canonicalFile
        } catch (_: IOException) {
            return PathCheck(rejection = ToolAccessRejection("workspace_unavailable", "无法解析 workspace 目录"))
        } catch (_: SecurityException) {
            return PathCheck(rejection = ToolAccessRejection("workspace_unavailable", "无法访问 workspace 目录"))
        }

        val scriptsDir = File(canonicalRoot, SCRIPTS_DIR_NAME)
        if (Files.isSymbolicLink(scriptsDir.toPath())) {
            return PathCheck(rejection = ToolAccessRejection("path_outside_workspace", "scripts 目录不能是符号链接"))
        }
        if (scriptsDir.exists() && !scriptsDir.isDirectory) {
            return PathCheck(rejection = ToolAccessRejection("workspace_unavailable", "scripts 路径必须是目录"))
        }
        if (!scriptsDir.exists() && createIfMissing && !scriptsDir.mkdirs() && !scriptsDir.isDirectory) {
            return PathCheck(rejection = ToolAccessRejection("workspace_unavailable", "无法创建 scripts 目录"))
        }

        val verified = ToolAccessPolicy.resolveWorkspacePath(workspaceRoot, SCRIPTS_DIR_NAME)
        verified.rejection?.let { return PathCheck(rejection = it) }
        val resolved = verified.resolvedFile
            ?: return PathCheck(rejection = ToolAccessRejection("workspace_unavailable", "无法解析 scripts 目录"))
        if (resolved.path != scriptsDir.canonicalFile.path) {
            return PathCheck(rejection = ToolAccessRejection("path_outside_workspace", "scripts 目录解析位置异常"))
        }
        return PathCheck(file = resolved, normalizedPath = SCRIPTS_DIR_NAME)
    }

    private fun resolveInternalSubdir(parentDir: File, name: String, createIfMissing: Boolean): PathCheck {
        val candidate = File(parentDir, name)
        val path = candidate.toPath()
        if (Files.isSymbolicLink(path)) {
            return PathCheck(rejection = ToolAccessRejection("path_outside_workspace", "内部目录不能是符号链接"))
        }
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            return PathCheck(rejection = ToolAccessRejection("workspace_unavailable", "内部路径必须是目录"))
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (!createIfMissing) return PathCheck(file = candidate)
            if (!candidate.mkdirs() && !candidate.isDirectory) {
                return PathCheck(rejection = ToolAccessRejection("workspace_unavailable", "无法创建内部目录"))
            }
        }
        val check = ToolAccessPolicy.resolveWorkspacePath(parentDir, name)
        check.rejection?.let { return PathCheck(rejection = it) }
        return PathCheck(file = check.resolvedFile)
    }

    private fun ensureSafeParentDirs(scriptsDir: File, innerPath: String, createIfMissing: Boolean): PathCheck {
        val segments = innerPath.split('/')
        var current = scriptsDir
        for (i in 0 until segments.size - 1) {
            val check = resolveInternalSubdir(current, segments[i], createIfMissing)
            check.rejection?.let { return PathCheck(rejection = it) }
            current = check.file!!
        }
        return PathCheck(file = current)
    }

    private fun resolveScriptFile(rawPath: String): PathCheck {
        val lexical = validateLexicalScriptPath(rawPath)
        lexical.rejection?.let { return PathCheck(rejection = it) }
        val normalizedPath = lexical.normalizedPath!!
        val innerPath = lexical.innerPath!!

        val dirCheck = resolveScriptsDir(createIfMissing = false)
        dirCheck.rejection?.let { return PathCheck(rejection = it) }
        val scriptsDir = dirCheck.file!!

        val wsCheck = ToolAccessPolicy.resolveWorkspacePath(workspaceRoot, normalizedPath)
        wsCheck.rejection?.let { return PathCheck(rejection = it) }
        val scriptsCheck = ToolAccessPolicy.resolveWorkspacePath(scriptsDir, innerPath)
        scriptsCheck.rejection?.let { return PathCheck(rejection = it) }

        val candidate = scriptsCheck.resolvedFile
            ?: return PathCheck(rejection = ToolAccessRejection("invalid_path", "无法解析脚本路径"))
        val caseInsensitive = File.separatorChar == '\\'
        val scriptsRootPath = scriptsDir.canonicalFile.path.trimEnd(File.separatorChar)
        val isStrictDescendant = candidate.path.startsWith(
            scriptsRootPath + File.separator,
            ignoreCase = caseInsensitive
        )
        if (!isStrictDescendant || !candidate.path.equals(wsCheck.resolvedFile?.path, ignoreCase = caseInsensitive)) {
            return PathCheck(rejection = ToolAccessRejection("path_outside_workspace", "脚本路径必须严格位于 scripts 目录内"))
        }

        val manifestPath = File(scriptsDir, MANIFEST_FILE_NAME).canonicalFile.path
        if (candidate.path.equals(manifestPath, ignoreCase = caseInsensitive)) {
            return PathCheck(rejection = ToolAccessRejection("invalid_path", "不能将注册表文件作为脚本"))
        }
        return PathCheck(file = candidate, normalizedPath = normalizedPath)
    }

    private fun validateLexicalScriptPath(rawPath: String): LexicalPathCheck {
        if (rawPath.isBlank() || rawPath.indexOf('\u0000') >= 0 || rawPath.any { it.code < 0x20 || it.code == 0x7F }) {
            return LexicalPathCheck(rejection = ToolAccessRejection("invalid_path", "脚本路径为空或包含无效字符"))
        }
        if (rawPath.contains(':')) {
            return LexicalPathCheck(rejection = ToolAccessRejection("path_outside_workspace", "脚本路径不能包含盘符或备用数据流标识"))
        }
        val slashNormalized = rawPath.replace('\\', '/')
        if (slashNormalized.startsWith('/')) {
            return LexicalPathCheck(rejection = ToolAccessRejection("path_outside_workspace", "脚本路径不能为绝对路径"))
        }
        val slashSegments = slashNormalized.split('/')
        if (slashSegments.any { it == ".." }) {
            return LexicalPathCheck(rejection = ToolAccessRejection("path_outside_workspace", "脚本路径不能包含路径跳转"))
        }
        if (rawPath.contains('\\')) {
            return LexicalPathCheck(rejection = ToolAccessRejection("invalid_path", "脚本路径仅支持正斜杠分隔"))
        }
        val segments = rawPath.split('/')
        if (segments.any { it.isEmpty() || it == "." }) {
            return LexicalPathCheck(rejection = ToolAccessRejection("invalid_path", "脚本路径包含无效片段"))
        }
        if (segments[0] != SCRIPTS_DIR_NAME) {
            return LexicalPathCheck(rejection = ToolAccessRejection("path_outside_workspace", "脚本路径必须位于 scripts/ 目录内"))
        }
        if (segments.size < 2) {
            return LexicalPathCheck(rejection = ToolAccessRejection("invalid_path", "脚本路径必须指向 scripts/ 内的文件"))
        }
        val firstInner = segments[1]
        if (firstInner == MANIFEST_FILE_NAME ||
            firstInner.startsWith(".registry.") ||
            firstInner == HISTORY_DIR_NAME ||
            firstInner == RUNS_DIR_NAME ||
            firstInner.startsWith(".history.") ||
            firstInner.startsWith(".runs.") ||
            firstInner.startsWith(SCRIPT_TEMP_PREFIX)
        ) {
            return LexicalPathCheck(rejection = ToolAccessRejection("invalid_path", "不能将内部注册表文件作为脚本"))
        }
        return LexicalPathCheck(
            normalizedPath = segments.joinToString("/"),
            innerPath = segments.drop(1).joinToString("/")
        )
    }

    private fun readRegularScriptBytes(file: File): BytesResult {
        return try {
            val path = file.toPath()
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return BytesResult(rejection = ToolAccessRejection("script_missing", "脚本文件不存在"))
            }
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                return BytesResult(rejection = ToolAccessRejection("not_regular_file", "脚本路径必须是普通文件"))
            }
            if (Files.size(path) > MAX_SCRIPT_BYTES) {
                return BytesResult(rejection = ToolAccessRejection("script_too_large", "脚本文件超过 128 KiB 上限"))
            }
            val bytes = readBoundedBytes(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), MAX_SCRIPT_BYTES)
                ?: return BytesResult(rejection = ToolAccessRejection("script_too_large", "脚本文件超过 128 KiB 上限"))
            BytesResult(bytes = bytes)
        } catch (_: IOException) {
            BytesResult(rejection = ToolAccessRejection("script_read_failed", "无法读取脚本文件"))
        } catch (_: SecurityException) {
            BytesResult(rejection = ToolAccessRejection("script_read_denied", "系统拒绝读取脚本文件"))
        }
    }

    private fun loadManifestLocked(): ManifestLoadResult {
        val dirCheck = resolveScriptsDir(createIfMissing = false)
        dirCheck.rejection?.let { return ManifestLoadResult(rejection = it) }
        val scriptsDir = dirCheck.file!!
        val manifestCheck = ToolAccessPolicy.resolveWorkspacePath(scriptsDir, MANIFEST_FILE_NAME)
        manifestCheck.rejection?.let { return ManifestLoadResult(rejection = it) }
        val manifestFile = File(scriptsDir, MANIFEST_FILE_NAME)
        val path = manifestFile.toPath()
        if (Files.isSymbolicLink(path)) {
            return ManifestLoadResult(rejection = ToolAccessRejection("path_outside_workspace", "注册表文件不能是符号链接"))
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return ManifestLoadResult(records = LinkedHashMap())
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return ManifestLoadResult(rejection = ToolAccessRejection("registry_corrupted", "注册表路径不是普通文件"))
        }
        return try {
            val bytes = readBoundedBytes(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), MAX_MANIFEST_BYTES)
                ?: return ManifestLoadResult(rejection = ToolAccessRejection("registry_corrupted", "注册表文件超过大小上限"))
            val root = JSONObject(bytes.toString(Charsets.UTF_8))
            val version = root.optInt("schema_version", -1)
            if (version != MANIFEST_SCHEMA_VERSION) {
                return ManifestLoadResult(rejection = ToolAccessRejection("registry_corrupted", "注册表版本不受支持"))
            }
            val array = root.getJSONArray("scripts")
            if (array.length() > MAX_SCRIPTS) {
                return ManifestLoadResult(rejection = ToolAccessRejection("registry_corrupted", "注册表条目超过上限"))
            }
            val records = LinkedHashMap<String, WorkspaceScriptRecord>()
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val record = parseRecord(item)
                    ?: return ManifestLoadResult(rejection = ToolAccessRejection("registry_corrupted", "注册表条目无效"))
                if (records.containsKey(record.id)) {
                    return ManifestLoadResult(rejection = ToolAccessRejection("registry_corrupted", "注册表存在重复脚本 ID"))
                }
                records[record.id] = record
            }
            ManifestLoadResult(records = records)
        } catch (_: IOException) {
            ManifestLoadResult(rejection = ToolAccessRejection("registry_corrupted", "无法读取注册表文件"))
        } catch (_: JSONException) {
            ManifestLoadResult(rejection = ToolAccessRejection("registry_corrupted", "注册表文件格式损坏"))
        } catch (_: SecurityException) {
            ManifestLoadResult(rejection = ToolAccessRejection("registry_corrupted", "系统拒绝读取注册表文件"))
        }
    }

    private fun saveManifestLocked(records: Map<String, WorkspaceScriptRecord>): ToolAccessRejection? {
        val dirCheck = resolveScriptsDir(createIfMissing = true)
        dirCheck.rejection?.let { return it }
        val scriptsDir = dirCheck.file!!
        val manifestCheck = ToolAccessPolicy.resolveWorkspacePath(scriptsDir, MANIFEST_FILE_NAME)
        manifestCheck.rejection?.let { return it }

        val array = JSONArray()
        records.values.sortedBy { it.id }.forEach { array.put(it.toJson()) }
        val payload = JSONObject()
            .put("schema_version", MANIFEST_SCHEMA_VERSION)
            .put("scripts", array)
            .toString()
            .toByteArray(Charsets.UTF_8)
        if (payload.size > MAX_MANIFEST_BYTES) {
            return ToolAccessRejection("registry_limit_reached", "注册表内容超过大小上限")
        }
        return atomicWriteBytes(scriptsDir, MANIFEST_FILE_NAME, ".registry.", payload)
    }

    private fun atomicWriteBytes(
        dir: File,
        fileName: String,
        tempPrefix: String,
        bytes: ByteArray
    ): ToolAccessRejection? {
        if (Files.isSymbolicLink(dir.toPath())) {
            return ToolAccessRejection("path_outside_workspace", "目标目录不能是符号链接")
        }
        val targetFile = File(dir, fileName)
        if (Files.isSymbolicLink(targetFile.toPath())) {
            return ToolAccessRejection("path_outside_workspace", "目标文件不能是符号链接")
        }
        val temporary = try {
            File.createTempFile(tempPrefix, ".tmp", dir)
        } catch (_: IOException) {
            return ToolAccessRejection("registry_write_failed", "无法创建临时文件")
        } catch (_: SecurityException) {
            return ToolAccessRejection("registry_write_denied", "系统拒绝写入文件")
        }
        return try {
            temporary.outputStream().use { it.write(bytes) }
            if (Files.isSymbolicLink(targetFile.toPath())) {
                return ToolAccessRejection("path_outside_workspace", "目标文件不能是符号链接")
            }
            try {
                Files.move(
                    temporary.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            null
        } catch (_: IOException) {
            ToolAccessRejection("registry_write_failed", "写入文件失败")
        } catch (_: SecurityException) {
            ToolAccessRejection("registry_write_denied", "系统拒绝写入文件")
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    // ---- #41 Version History & Rollback storage helpers ----

    private fun resolveHistoryRootLocked(createIfMissing: Boolean): PathCheck {
        val scriptsCheck = resolveScriptsDir(createIfMissing)
        scriptsCheck.rejection?.let { return PathCheck(rejection = it) }
        return resolveInternalSubdir(scriptsCheck.file!!, HISTORY_DIR_NAME, createIfMissing)
    }

    private fun resolveScriptHistoryDirLocked(scriptId: String, createIfMissing: Boolean): PathCheck {
        if (!SCRIPT_ID_PATTERN.matches(scriptId)) {
            return PathCheck(rejection = ToolAccessRejection("invalid_id", "脚本 ID 无效"))
        }
        val rootCheck = resolveHistoryRootLocked(createIfMissing)
        rootCheck.rejection?.let { return PathCheck(rejection = it) }
        val rootDir = rootCheck.file!!
        if (!createIfMissing && !Files.exists(rootDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return PathCheck(file = File(rootDir, scriptId))
        }
        return resolveInternalSubdir(rootDir, scriptId, createIfMissing)
    }

    private fun revisionBlobFileName(version: Int): String = "rev_$version.blob"

    private fun writeRevisionSnapshotLocked(
        scriptId: String,
        version: Int,
        bytes: ByteArray
    ): ToolAccessRejection? {
        val dirCheck = resolveScriptHistoryDirLocked(scriptId, createIfMissing = true)
        dirCheck.rejection?.let { return it }
        return atomicWriteBytes(dirCheck.file!!, revisionBlobFileName(version), ".history.", bytes)
    }

    private fun hasRegularRevisionBlobLocked(scriptId: String, version: Int): Boolean {
        val dirCheck = resolveScriptHistoryDirLocked(scriptId, createIfMissing = false)
        if (dirCheck.rejection != null) return false
        val blobFile = File(dirCheck.file!!, revisionBlobFileName(version))
        val path = blobFile.toPath()
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS) &&
            Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(path)
    }

    private fun readRevisionSnapshotLocked(scriptId: String, version: Int): BytesResult {
        val dirCheck = resolveScriptHistoryDirLocked(scriptId, createIfMissing = false)
        dirCheck.rejection?.let { return BytesResult(rejection = it) }
        val blobFile = File(dirCheck.file!!, revisionBlobFileName(version))
        val path = blobFile.toPath()
        if (Files.isSymbolicLink(path)) {
            return BytesResult(rejection = ToolAccessRejection("path_outside_workspace", "历史快照不能是符号链接"))
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return BytesResult(rejection = ToolAccessRejection("revision_missing", "历史快照文件不存在"))
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return BytesResult(rejection = ToolAccessRejection("revision_missing", "历史快照不是普通文件"))
        }
        return try {
            val bytes = readBoundedBytes(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), MAX_SCRIPT_BYTES)
                ?: return BytesResult(rejection = ToolAccessRejection("script_too_large", "历史快照超过大小上限"))
            BytesResult(bytes = bytes)
        } catch (_: IOException) {
            BytesResult(rejection = ToolAccessRejection("revision_missing", "读取历史快照失败"))
        } catch (_: SecurityException) {
            BytesResult(rejection = ToolAccessRejection("revision_missing", "系统拒绝读取历史快照"))
        }
    }

    private fun deleteRevisionSnapshotBestEffortLocked(scriptId: String, version: Int) {
        val dirCheck = resolveScriptHistoryDirLocked(scriptId, createIfMissing = false)
        if (dirCheck.rejection != null) return
        val blobFile = File(dirCheck.file!!, revisionBlobFileName(version))
        runCatching { Files.deleteIfExists(blobFile.toPath()) }
    }

    private fun loadHistoryIndexLocked(scriptId: String): List<RevisionEntry> {
        val dirCheck = resolveScriptHistoryDirLocked(scriptId, createIfMissing = false)
        if (dirCheck.rejection != null) return emptyList()
        val indexFile = File(dirCheck.file!!, HISTORY_INDEX_FILE_NAME)
        val path = indexFile.toPath()
        if (Files.isSymbolicLink(path) ||
            !Files.exists(path, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
        ) {
            return emptyList()
        }
        return try {
            val bytes = readBoundedBytes(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), MAX_HISTORY_INDEX_BYTES)
                ?: return emptyList()
            val root = JSONObject(bytes.toString(Charsets.UTF_8))
            if (root.optInt("schema_version", -1) != HISTORY_SCHEMA_VERSION) return emptyList()
            val array = root.optJSONArray("revisions") ?: return emptyList()
            val result = ArrayList<RevisionEntry>(minOf(array.length(), MAX_REVISIONS_PER_SCRIPT))
            for (i in 0 until array.length()) {
                val entry = parseRevisionEntry(array.optJSONObject(i) ?: continue) ?: continue
                result.add(entry)
            }
            result.sortedByDescending { it.version }.take(MAX_REVISIONS_PER_SCRIPT)
        } catch (_: IOException) {
            emptyList()
        } catch (_: JSONException) {
            emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    private fun saveHistoryIndexLocked(scriptId: String, revisions: List<RevisionEntry>): ToolAccessRejection? {
        val dirCheck = resolveScriptHistoryDirLocked(scriptId, createIfMissing = true)
        dirCheck.rejection?.let { return it }
        val trimmed = revisions.sortedByDescending { it.version }.take(MAX_REVISIONS_PER_SCRIPT)
        val array = JSONArray()
        trimmed.forEach { array.put(it.toJson()) }
        val payload = JSONObject()
            .put("schema_version", HISTORY_SCHEMA_VERSION)
            .put("id", scriptId)
            .put("revisions", array)
            .toString()
            .toByteArray(Charsets.UTF_8)
        if (payload.size > MAX_HISTORY_INDEX_BYTES) {
            return ToolAccessRejection("history_limit_reached", "历史索引超过大小上限")
        }
        return atomicWriteBytes(dirCheck.file!!, HISTORY_INDEX_FILE_NAME, ".history.", payload)
    }

    private fun archiveRevisionLocked(
        prior: WorkspaceScriptRecord,
        archivedAtMs: Long,
        protectedVersion: Int
    ) {
        val dirCheck = resolveScriptHistoryDirLocked(prior.id, createIfMissing = true)
        if (dirCheck.rejection != null) return
        val scriptHistoryDir = dirCheck.file!!
        val blobFile = File(scriptHistoryDir, revisionBlobFileName(prior.version))
        if (!Files.exists(blobFile.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            Files.isSymbolicLink(blobFile.toPath())
        ) {
            // Best-effort backfill only if the file currently on disk still matches prior.sha256.
            val resolved = resolveScriptFile(prior.relativePath)
            val diskBytes = resolved.file?.let { readRegularScriptBytes(it).bytes }
            val expected = decodeSha256Hex(prior.sha256)
            if (diskBytes != null && expected != null && MessageDigest.isEqual(expected, sha256Bytes(diskBytes))) {
                writeRevisionSnapshotLocked(prior.id, prior.version, diskBytes)
            }
        }
        val hasSnapshot = hasRegularRevisionBlobLocked(prior.id, prior.version)
        val sizeBytes = if (hasSnapshot) {
            runCatching { Files.size(blobFile.toPath()) }.getOrDefault(0L)
        } else {
            0L
        }

        val entry = RevisionEntry(
            version = prior.version,
            relativePath = prior.relativePath,
            sha256 = prior.sha256,
            timeoutMs = clampTimeoutMs(prior.timeoutMs),
            maxOutputBytes = clampOutputBytes(prior.maxOutputBytes),
            description = prior.description,
            tags = sanitizeTags(prior.tags),
            argsSchema = prior.argsSchema.toList(),
            registeredAtMs = prior.registeredAtMs,
            archivedAtMs = archivedAtMs,
            sizeBytes = sizeBytes,
            hasSnapshot = hasSnapshot
        )

        val currentList = loadHistoryIndexLocked(prior.id)
            .filterNot { it.version == prior.version }
            .toMutableList()
        currentList.add(entry)
        currentList.sortByDescending { it.version }

        val kept = currentList.take(MAX_REVISIONS_PER_SCRIPT)
        val evicted = currentList.drop(MAX_REVISIONS_PER_SCRIPT)
        if (saveHistoryIndexLocked(prior.id, kept) == null) {
            for (old in evicted) {
                if (old.version != protectedVersion) {
                    deleteRevisionSnapshotBestEffortLocked(prior.id, old.version)
                }
            }
        }
    }

    private fun enforceGlobalRevisionCapsLocked(protectedScriptId: String?, protectedVersion: Int) {
        val rootCheck = resolveHistoryRootLocked(createIfMissing = false)
        if (rootCheck.rejection != null) return
        val historyRoot = rootCheck.file!!
        if (!Files.exists(historyRoot.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            !Files.isDirectory(historyRoot.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            return
        }
        val subdirs = historyRoot.listFiles() ?: return
        val perScript = LinkedHashMap<String, MutableList<RevisionEntry>>()
        var totalArchived = 0
        var totalBlobBytes = 0L

        for (dir in subdirs) {
            val id = dir.name
            if (!SCRIPT_ID_PATTERN.matches(id)) continue
            val path = dir.toPath()
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) continue
            val entries = loadHistoryIndexLocked(id).toMutableList()
            if (entries.isNotEmpty()) {
                perScript[id] = entries
                totalArchived += entries.size
            }
            val files = dir.listFiles() ?: continue
            for (file in files) {
                if (file.name.endsWith(".blob") &&
                    !Files.isSymbolicLink(file.toPath()) &&
                    Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
                ) {
                    totalBlobBytes += runCatching { Files.size(file.toPath()) }.getOrDefault(0L)
                }
            }
        }

        if (totalArchived <= MAX_TOTAL_REVISIONS && totalBlobBytes <= MAX_TOTAL_REVISION_BYTES) {
            return
        }

        val candidates = ArrayList<Pair<String, RevisionEntry>>(totalArchived)
        for ((id, entries) in perScript) {
            for (entry in entries) {
                candidates.add(id to entry)
            }
        }
        candidates.sortWith(
            compareBy<Pair<String, RevisionEntry>>(
                { it.second.archivedAtMs },
                { it.second.version },
                { it.first }
            )
        )

        val dirtyScripts = HashSet<String>()
        for ((id, entry) in candidates) {
            if (totalArchived <= MAX_TOTAL_REVISIONS && totalBlobBytes <= MAX_TOTAL_REVISION_BYTES) break
            val list = perScript[id] ?: continue
            if (!list.removeAll { it.version == entry.version }) continue
            dirtyScripts.add(id)
            totalArchived--
            if (!(id == protectedScriptId && entry.version == protectedVersion)) {
                val dirCheck = resolveScriptHistoryDirLocked(id, createIfMissing = false)
                if (dirCheck.rejection == null) {
                    val blob = File(dirCheck.file!!, revisionBlobFileName(entry.version))
                    val size = if (!Files.isSymbolicLink(blob.toPath()) && blob.isFile) {
                        runCatching { Files.size(blob.toPath()) }.getOrDefault(0L)
                    } else {
                        0L
                    }
                    runCatching { Files.deleteIfExists(blob.toPath()) }
                    totalBlobBytes = (totalBlobBytes - size).coerceAtLeast(0L)
                }
            }
        }
        for (id in dirtyScripts) {
            saveHistoryIndexLocked(id, perScript[id].orEmpty())
        }
    }

    private fun deleteHistoryBestEffortLocked(scriptId: String) {
        val rootCheck = resolveHistoryRootLocked(createIfMissing = false)
        if (rootCheck.rejection != null) return
        val dir = File(rootCheck.file!!, scriptId)
        val path = dir.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(path)) {
            runCatching { Files.deleteIfExists(path) }
            return
        }
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            dir.listFiles()?.forEach { child ->
                runCatching { Files.deleteIfExists(child.toPath()) }
            }
            runCatching { Files.deleteIfExists(path) }
        }
    }

    // ---- #44 & #46 Run State, Diffing & Redaction helpers ----

    private fun resolveRunsRootLocked(createIfMissing: Boolean): PathCheck {
        val scriptsCheck = resolveScriptsDir(createIfMissing)
        scriptsCheck.rejection?.let { return PathCheck(rejection = it) }
        return resolveInternalSubdir(scriptsCheck.file!!, RUNS_DIR_NAME, createIfMissing)
    }

    private fun loadRunStateLocked(scriptId: String): ScriptRunState {
        if (!SCRIPT_ID_PATTERN.matches(scriptId)) return ScriptRunState()
        val rootCheck = resolveRunsRootLocked(createIfMissing = false)
        if (rootCheck.rejection != null) return ScriptRunState()
        val stateFile = File(rootCheck.file!!, "$scriptId.json")
        val path = stateFile.toPath()
        if (Files.isSymbolicLink(path) ||
            !Files.exists(path, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
        ) {
            return ScriptRunState()
        }
        return try {
            val bytes = readBoundedBytes(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), MAX_RUN_STATE_BYTES)
                ?: return ScriptRunState()
            val root = JSONObject(bytes.toString(Charsets.UTF_8))
            if (root.optInt("schema_version", -1) != RUN_STATE_SCHEMA_VERSION) return ScriptRunState()
            val runCount = (root.opt("run_count") as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
            val failCount = (root.opt("fail_count") as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
            val lastRunAtMs = if (root.isNull("last_run_at_ms")) null else (root.opt("last_run_at_ms") as? Number)?.toLong()
            val lastExitCode = if (root.isNull("last_exit_code")) null else exactInt(root.opt("last_exit_code"))
            val lastStdoutSha = (root.opt("last_stdout_sha256") as? String)?.takeIf { SHA256_HEX_PATTERN.matches(it) }
            val lastStdoutTruncated = root.optBoolean("last_stdout_truncated", false)
            val rawSnippet = root.optString("last_stdout_snippet", "")
            val (boundedSnippet, _) = truncateUtf8(scrubSecrets(normalizeNewlines(rawSnippet)), MAX_STORED_STDOUT_BYTES)
            val historyArray = root.optJSONArray("history")
            val history = ArrayList<ScriptRunRecord>(MAX_RUN_HISTORY)
            if (historyArray != null) {
                for (i in 0 until minOf(historyArray.length(), MAX_RUN_HISTORY)) {
                    val item = historyArray.optJSONObject(i) ?: continue
                    val recRunAt = (item.opt("run_at_ms") as? Number)?.toLong() ?: continue
                    val recDuration = (item.opt("duration_ms") as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
                    val recExit = if (item.isNull("exit_code")) null else exactInt(item.opt("exit_code"))
                    val recTimedOut = item.optBoolean("timed_out", false)
                    val recTruncated = item.optBoolean("truncated", false)
                    val recOutputBytes = exactInt(item.opt("output_bytes"))?.coerceAtLeast(0) ?: 0
                    val recDiff = scrubSecrets(item.optString("diff_summary", "")).take(MAX_DIFF_SUMMARY_CHARS)
                    history.add(
                        ScriptRunRecord(
                            runAtMs = recRunAt,
                            durationMs = recDuration,
                            exitCode = recExit,
                            timedOut = recTimedOut,
                            truncated = recTruncated,
                            outputBytes = recOutputBytes,
                            diffSummary = recDiff
                        )
                    )
                }
            }
            ScriptRunState(
                runCount = runCount,
                failCount = failCount,
                lastRunAtMs = lastRunAtMs,
                lastExitCode = lastExitCode,
                lastStdoutSha256 = lastStdoutSha,
                lastStdoutTruncated = lastStdoutTruncated,
                lastStdoutSnippet = boundedSnippet,
                history = history
            )
        } catch (_: IOException) {
            ScriptRunState()
        } catch (_: JSONException) {
            ScriptRunState()
        } catch (_: SecurityException) {
            ScriptRunState()
        }
    }

    private fun saveRunStateLocked(scriptId: String, state: ScriptRunState): ToolAccessRejection? {
        val rootCheck = resolveRunsRootLocked(createIfMissing = true)
        rootCheck.rejection?.let { return it }
        val runsDir = rootCheck.file!!
        val historyArray = JSONArray()
        state.history.take(MAX_RUN_HISTORY).forEach { historyArray.put(it.toJson()) }
        val payload = JSONObject()
            .put("schema_version", RUN_STATE_SCHEMA_VERSION)
            .put("id", scriptId)
            .put("run_count", state.runCount)
            .put("fail_count", state.failCount)
            .put("last_run_at_ms", state.lastRunAtMs ?: JSONObject.NULL)
            .put("last_exit_code", state.lastExitCode ?: JSONObject.NULL)
            .put("last_stdout_sha256", state.lastStdoutSha256 ?: JSONObject.NULL)
            .put("last_stdout_truncated", state.lastStdoutTruncated)
            .put("last_stdout_snippet", state.lastStdoutSnippet)
            .put("history", historyArray)
            .toString()
            .toByteArray(Charsets.UTF_8)
        if (payload.size > MAX_RUN_STATE_BYTES) {
            // Drop snippet bytes first if JSON escaping pushed the file past the hard cap.
            val (smallerSnippet, _) = truncateUtf8(state.lastStdoutSnippet, MAX_STORED_STDOUT_BYTES / 2)
            val fallbackPayload = JSONObject()
                .put("schema_version", RUN_STATE_SCHEMA_VERSION)
                .put("id", scriptId)
                .put("run_count", state.runCount)
                .put("fail_count", state.failCount)
                .put("last_run_at_ms", state.lastRunAtMs ?: JSONObject.NULL)
                .put("last_exit_code", state.lastExitCode ?: JSONObject.NULL)
                .put("last_stdout_sha256", state.lastStdoutSha256 ?: JSONObject.NULL)
                .put("last_stdout_truncated", true)
                .put("last_stdout_snippet", smallerSnippet)
                .put("history", historyArray)
                .toString()
                .toByteArray(Charsets.UTF_8)
            if (fallbackPayload.size > MAX_RUN_STATE_BYTES) {
                return ToolAccessRejection("run_state_too_large", "执行状态超过大小上限")
            }
            return atomicWriteBytes(runsDir, "$scriptId.json", ".runs.", fallbackPayload)
        }
        return atomicWriteBytes(runsDir, "$scriptId.json", ".runs.", payload)
    }

    private fun deleteRunStateBestEffortLocked(scriptId: String) {
        val rootCheck = resolveRunsRootLocked(createIfMissing = false)
        if (rootCheck.rejection != null) return
        val stateFile = File(rootCheck.file!!, "$scriptId.json")
        runCatching { Files.deleteIfExists(stateFile.toPath()) }
    }

    private fun recordRunLocked(
        scriptId: String,
        runAtMs: Long,
        durationMs: Long,
        ok: Boolean,
        exitCode: Int?,
        timedOut: Boolean,
        truncated: Boolean,
        outputBytes: Int,
        stdout: String
    ): ScriptOutputDiff = withRegistryLock {
        val scrubbedNormalized = scrubSecrets(normalizeNewlines(stdout))
        val currSha256 = sha256Hex(scrubbedNormalized.toByteArray(Charsets.UTF_8))
        val (snippet, snippetTruncated) = truncateUtf8(scrubbedNormalized, MAX_STORED_STDOUT_BYTES)
        val loaded = loadManifestLocked()
        val previous = loadRunStateLocked(scriptId)

        val diff = if (timedOut && stdout.isEmpty()) {
            ScriptOutputDiff(
                hasPrevious = previous.lastStdoutSha256 != null,
                addedLines = 0,
                removedLines = 0,
                changedSummary = "执行超时，未产生输出",
                truncated = false,
                unchanged = false
            )
        } else {
            computeLineDiff(
                prevSnippet = previous.lastStdoutSnippet,
                prevTruncated = previous.lastStdoutTruncated,
                prevSha256 = previous.lastStdoutSha256,
                currSnippet = snippet,
                currTruncated = snippetTruncated || truncated,
                currSha256 = currSha256
            )
        }

        val entry = ScriptRunRecord(
            runAtMs = runAtMs,
            durationMs = durationMs,
            exitCode = exitCode,
            timedOut = timedOut,
            truncated = truncated,
            outputBytes = outputBytes,
            diffSummary = diff.changedSummary
        )
        val nextHistory = ArrayList<ScriptRunRecord>(MAX_RUN_HISTORY).apply {
            add(entry)
            addAll(previous.history.take(MAX_RUN_HISTORY - 1))
        }
        val preserveBaseline = timedOut && stdout.isEmpty()
        val nextState = ScriptRunState(
            runCount = previous.runCount + 1,
            failCount = previous.failCount + if (ok) 0L else 1L,
            lastRunAtMs = runAtMs,
            lastExitCode = exitCode,
            lastStdoutSha256 = if (preserveBaseline) previous.lastStdoutSha256 else currSha256,
            lastStdoutTruncated = if (preserveBaseline) previous.lastStdoutTruncated else snippetTruncated,
            lastStdoutSnippet = if (preserveBaseline) previous.lastStdoutSnippet else snippet,
            history = nextHistory
        )
        if (loaded.rejection == null && loaded.records!!.containsKey(scriptId)) {
            saveRunStateLocked(scriptId, nextState)
        }
        diff
    }

    // ---- Parsing & Bundle helpers ----

    private fun parseRecord(item: JSONObject): WorkspaceScriptRecord? {
        val id = item.opt("id") as? String ?: return null
        if (!SCRIPT_ID_PATTERN.matches(id)) return null
        val relativePath = item.opt("relative_path") as? String ?: return null
        val sha256 = item.opt("sha256") as? String ?: return null
        val version = exactInt(item.opt("version")) ?: return null
        if (version < 1) return null
        val rawTimeoutMs = (item.opt("timeout_ms") as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            ?: return null
        val timeoutMs = clampTimeoutMs(rawTimeoutMs)
        val maxOutputBytes = if (!item.has("max_output_bytes") || item.isNull("max_output_bytes")) {
            MAX_OUTPUT_BYTES
        } else {
            val rawMaxOutput = (item.opt("max_output_bytes") as? Number)
                ?.takeIf { it is Int || it is Long }
                ?.toLong()
                ?: return null
            clampOutputBytesLong(rawMaxOutput)
        }
        val description = item.opt("description") as? String ?: return null
        if (description.indexOf('\u0000') >= 0 || description.length > MAX_DESCRIPTION_LENGTH) return null
        val registeredAtMs = (item.opt("registered_at_ms") as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            ?: return null
        val tags = parseTags(item.optJSONArray("tags"))
        val schema = parseArgsSchema(item.optJSONArray("args_schema")) ?: return null

        return WorkspaceScriptRecord(
            id = id,
            relativePath = relativePath,
            sha256 = sha256,
            version = version,
            timeoutMs = timeoutMs,
            description = description,
            argsSchema = schema,
            registeredAtMs = registeredAtMs,
            tags = tags,
            maxOutputBytes = maxOutputBytes
        )
    }

    private fun parseRevisionEntry(item: JSONObject): RevisionEntry? {
        val version = exactInt(item.opt("version")) ?: return null
        if (version < 1) return null
        val relativePath = item.opt("relative_path") as? String ?: return null
        val sha256 = item.opt("sha256") as? String ?: return null
        if (!SHA256_HEX_PATTERN.matches(sha256)) return null
        val rawTimeout = (item.opt("timeout_ms") as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            ?: return null
        val rawMaxOutput = if (!item.has("max_output_bytes") || item.isNull("max_output_bytes")) {
            MAX_OUTPUT_BYTES.toLong()
        } else {
            (item.opt("max_output_bytes") as? Number)?.takeIf { it is Int || it is Long }?.toLong() ?: return null
        }
        val description = item.opt("description") as? String ?: return null
        if (description.indexOf('\u0000') >= 0 || description.length > MAX_DESCRIPTION_LENGTH) return null
        val registeredAtMs = (item.opt("registered_at_ms") as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            ?: return null
        val archivedAtMs = (item.opt("archived_at_ms") as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            ?: registeredAtMs
        val sizeBytes = (item.opt("size_bytes") as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            ?.coerceAtLeast(0L) ?: 0L
        val hasSnapshot = item.optBoolean("has_snapshot", false)
        val tags = parseTags(item.optJSONArray("tags"))
        val schema = parseArgsSchema(item.optJSONArray("args_schema")) ?: return null
        return RevisionEntry(
            version = version,
            relativePath = relativePath,
            sha256 = sha256,
            timeoutMs = clampTimeoutMs(rawTimeout),
            maxOutputBytes = clampOutputBytesLong(rawMaxOutput),
            description = description,
            tags = tags,
            argsSchema = schema,
            registeredAtMs = registeredAtMs,
            archivedAtMs = archivedAtMs,
            sizeBytes = sizeBytes,
            hasSnapshot = hasSnapshot
        )
    }

    private fun parseArgsSchema(schemaArray: JSONArray?): List<ScriptArgSpec>? {
        if (schemaArray == null || schemaArray.length() > MAX_ARGS) return null
        val schema = ArrayList<ScriptArgSpec>(schemaArray.length())
        for (j in 0 until schemaArray.length()) {
            val entry = schemaArray.optJSONObject(j) ?: return null
            val name = entry.opt("name") as? String ?: return null
            val typeName = entry.opt("type") as? String ?: return null
            val type = ScriptArgType.values().firstOrNull { it.name == typeName } ?: return null
            val required = entry.opt("required") as? Boolean ?: return null
            val maxLength = exactInt(entry.opt("max_length")) ?: return null
            val minValue = if (!entry.has("min_value") || entry.isNull("min_value")) {
                null
            } else {
                (entry.opt("min_value") as? Number)?.takeIf { it is Int || it is Long }?.toLong() ?: return null
            }
            val maxValue = if (!entry.has("max_value") || entry.isNull("max_value")) {
                null
            } else {
                (entry.opt("max_value") as? Number)?.takeIf { it is Int || it is Long }?.toLong() ?: return null
            }
            schema.add(ScriptArgSpec(name, type, required, maxLength, minValue, maxValue))
        }
        if (validateSchema(schema) != null) return null
        return schema
    }

    private fun exactInt(value: Any?): Int? {
        val number = (value as? Number)?.takeIf { it is Int || it is Long } ?: return null
        val longValue = number.toLong()
        if (longValue !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) return null
        return longValue.toInt()
    }

    private fun parseTags(tagsArray: JSONArray?): List<String> {
        if (tagsArray == null) return emptyList()
        val raw = ArrayList<String>(minOf(tagsArray.length(), MAX_TAGS_PER_SCRIPT * 2))
        for (i in 0 until tagsArray.length()) {
            val value = tagsArray.opt(i) as? String ?: continue
            raw.add(value)
        }
        return sanitizeTags(raw)
    }

    private fun parseBundleEntry(item: JSONObject, existingBodyBytes: Int): ParsedBundleEntry {
        val rawId = item.opt("id") as? String ?: ""
        val rawPath = item.opt("relative_path") as? String ?: ""
        val rawSha = item.opt("sha256") as? String ?: ""
        val dupId = rawId.takeIf { SCRIPT_ID_PATTERN.matches(it) }

        if (!SCRIPT_ID_PATTERN.matches(rawId)) {
            return ParsedBundleEntry(rawId, rawPath, rawSha, null, null, null, false, null, "invalid_id")
        }
        val lexical = validateLexicalScriptPath(rawPath)
        if (lexical.rejection != null) {
            return ParsedBundleEntry(
                rawId, rawPath, rawSha, dupId, null, null, false, null, lexical.rejection.errorType
            )
        }
        if (!SHA256_HEX_PATTERN.matches(rawSha)) {
            return ParsedBundleEntry(rawId, rawPath, rawSha, dupId, null, null, false, null, "invalid_sha256")
        }
        val description = item.opt("description") as? String
            ?: return ParsedBundleEntry(rawId, rawPath, rawSha, dupId, null, null, false, null, "invalid_description")
        if (description.indexOf('\u0000') >= 0 || description.length > MAX_DESCRIPTION_LENGTH) {
            return ParsedBundleEntry(rawId, rawPath, rawSha, dupId, null, null, false, null, "invalid_description")
        }
        val timeoutMs = if (!item.has("timeout_ms") || item.isNull("timeout_ms")) {
            DEFAULT_TIMEOUT_MS
        } else {
            val rawTimeout = (item.opt("timeout_ms") as? Number)?.takeIf { it is Int || it is Long }?.toLong()
                ?: return ParsedBundleEntry(rawId, rawPath, rawSha, dupId, null, null, false, null, "invalid_timeout")
            clampTimeoutMs(rawTimeout)
        }
        val maxOutputBytes = if (!item.has("max_output_bytes") || item.isNull("max_output_bytes")) {
            MAX_OUTPUT_BYTES
        } else {
            val rawMaxOutput = (item.opt("max_output_bytes") as? Number)?.takeIf { it is Int || it is Long }?.toLong()
                ?: return ParsedBundleEntry(rawId, rawPath, rawSha, dupId, null, null, false, null, "invalid_output_cap")
            clampOutputBytesLong(rawMaxOutput)
        }
        val schema = parseArgsSchema(item.optJSONArray("args_schema"))
            ?: return ParsedBundleEntry(rawId, rawPath, rawSha, dupId, null, null, false, null, "invalid_schema")
        val tags = parseTags(item.optJSONArray("tags"))
        val version = if (!item.has("version") || item.isNull("version")) {
            1
        } else {
            exactInt(item.opt("version"))?.coerceAtLeast(1)
                ?: return ParsedBundleEntry(rawId, rawPath, rawSha, dupId, null, null, false, null, "invalid_version")
        }
        val registeredAtMs = (item.opt("registered_at_ms") as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            ?.coerceAtLeast(0L) ?: 0L

        val hasBody = item.has("body_base64") && !item.isNull("body_base64")
        var rawBodyBase64: String? = null
        var decodedBytes: ByteArray? = null
        if (hasBody) {
            val encoding = if (!item.has("body_encoding") || item.isNull("body_encoding")) {
                "base64"
            } else {
                item.opt("body_encoding") as? String ?: ""
            }
            if (encoding != "base64") {
                return ParsedBundleEntry(rawId, rawPath, rawSha, dupId, null, null, true, null, "invalid_encoding")
            }
            val bodyStr = item.opt("body_base64") as? String
                ?: return ParsedBundleEntry(rawId, rawPath, rawSha, dupId, null, null, true, null, "invalid_base64")
            rawBodyBase64 = bodyStr
            decodedBytes = try {
                Base64.getDecoder().decode(bodyStr)
            } catch (_: IllegalArgumentException) {
                return ParsedBundleEntry(rawId, rawPath, rawSha, dupId, null, bodyStr, true, null, "invalid_base64")
            }
            if (decodedBytes.size > MAX_SCRIPT_BYTES) {
                return ParsedBundleEntry(rawId, rawPath, rawSha, dupId, null, bodyStr, true, null, "script_too_large")
            }
            if (existingBodyBytes + decodedBytes.size > MAX_BUNDLE_BYTES) {
                return ParsedBundleEntry(rawId, rawPath, rawSha, dupId, null, bodyStr, true, null, "bundle_too_large")
            }
        }

        val record = WorkspaceScriptRecord(
            id = rawId,
            relativePath = lexical.normalizedPath!!,
            sha256 = rawSha,
            version = version,
            timeoutMs = timeoutMs,
            description = description.trim(),
            argsSchema = schema,
            registeredAtMs = registeredAtMs,
            tags = tags,
            maxOutputBytes = maxOutputBytes
        )
        return ParsedBundleEntry(
            displayId = rawId,
            displayPath = record.relativePath,
            displaySha256 = rawSha,
            duplicateCheckId = dupId,
            record = record,
            rawBodyBase64 = rawBodyBase64,
            hasBody = hasBody,
            decodedBytes = decodedBytes,
            invalidReason = null
        )
    }

    private fun diffRecordFields(
        existing: WorkspaceScriptRecord,
        candidate: WorkspaceScriptRecord
    ): List<String> {
        val diffs = ArrayList<String>()
        if (existing.relativePath != candidate.relativePath) diffs.add("relative_path")
        if (existing.sha256 != candidate.sha256) diffs.add("sha256")
        if (existing.timeoutMs != candidate.timeoutMs) diffs.add("timeout_ms")
        if (existing.maxOutputBytes != candidate.maxOutputBytes) diffs.add("max_output_bytes")
        if (existing.description != candidate.description) diffs.add("description")
        if (existing.tags != candidate.tags) diffs.add("tags")
        if (existing.argsSchema != candidate.argsSchema) diffs.add("args_schema")
        return diffs
    }

    private fun computeBundleDigest(entries: List<CanonicalBundleEntry>): String {
        val builder = StringBuilder()
        val sorted = entries.sortedBy { it.record.id }
        for (entry in sorted) {
            val r = entry.record
            builder.append("id=").append(r.id)
                .append("|path=").append(r.relativePath)
                .append("|sha256=").append(r.sha256)
                .append("|timeout_ms=").append(r.timeoutMs)
                .append("|max_output_bytes=").append(r.maxOutputBytes)
                .append("|description=").append(r.description)
                .append("|tags=").append(r.tags.joinToString(","))
                .append("|schema=")
            for (spec in r.argsSchema) {
                builder.append(spec.name).append(':').append(spec.type.name)
                    .append(':').append(spec.required)
                    .append(':').append(spec.maxLength)
                    .append(':').append(spec.minValue ?: "null")
                    .append(':').append(spec.maxValue ?: "null")
                    .append(';')
            }
            builder.append("|body_base64=").append(entry.bodyBase64 ?: "<none>")
                .append('\n')
        }
        return sha256Hex(builder.toString().toByteArray(Charsets.UTF_8))
    }

    private sealed interface ArgCheck {
        data class Valid(val valueString: String, val warning: String?) : ArgCheck
        data class Invalid(val errorType: String, val detail: String) : ArgCheck
    }

    private sealed interface PreparedRun {
        data class Ready(
            val record: WorkspaceScriptRecord,
            val effectiveTimeoutMs: Long,
            val effectiveMaxOutputBytes: Int,
            val validatedScriptBytes: ByteArray,
            val canonicalWorkspace: File,
            val env: Map<String, String>
        ) : PreparedRun

        data class Rejected(val errorType: String, val message: String) : PreparedRun
    }

    private data class ProcessGroupHandshake(
        val processGroupId: Int?,
        val timedOut: Boolean = false,
        val interrupted: Boolean = false
    )

    private data class PathCheck(
        val file: File? = null,
        val normalizedPath: String? = null,
        val rejection: ToolAccessRejection? = null
    )

    private data class LexicalPathCheck(
        val normalizedPath: String? = null,
        val innerPath: String? = null,
        val rejection: ToolAccessRejection? = null
    )

    private data class BytesResult(
        val bytes: ByteArray? = null,
        val rejection: ToolAccessRejection? = null
    )

    private data class EncodedArgs(
        val envEntries: Map<String, String>? = null,
        val rejection: ToolAccessRejection? = null
    )

    private data class ManifestLoadResult(
        val records: Map<String, WorkspaceScriptRecord>? = null,
        val rejection: ToolAccessRejection? = null
    )

    private data class RevisionEntry(
        val version: Int,
        val relativePath: String,
        val sha256: String,
        val timeoutMs: Long,
        val maxOutputBytes: Int,
        val description: String,
        val tags: List<String>,
        val argsSchema: List<ScriptArgSpec>,
        val registeredAtMs: Long,
        val archivedAtMs: Long,
        val sizeBytes: Long,
        val hasSnapshot: Boolean
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("version", version)
            put("relative_path", relativePath)
            put("sha256", sha256)
            put("timeout_ms", timeoutMs)
            put("max_output_bytes", maxOutputBytes)
            put("description", description)
            put("tags", JSONArray(tags))
            put("args_schema", argsSchemaToJson(argsSchema))
            put("registered_at_ms", registeredAtMs)
            put("archived_at_ms", archivedAtMs)
            put("size_bytes", sizeBytes)
            put("has_snapshot", hasSnapshot)
        }
    }

    private data class ScriptRunState(
        val runCount: Long = 0L,
        val failCount: Long = 0L,
        val lastRunAtMs: Long? = null,
        val lastExitCode: Int? = null,
        val lastStdoutSha256: String? = null,
        val lastStdoutTruncated: Boolean = false,
        val lastStdoutSnippet: String = "",
        val history: List<ScriptRunRecord> = emptyList()
    )

    private data class CanonicalBundleEntry(
        val record: WorkspaceScriptRecord,
        val bodyBase64: String?
    )

    private data class ParsedBundleEntry(
        val displayId: String,
        val displayPath: String,
        val displaySha256: String,
        val duplicateCheckId: String?,
        val record: WorkspaceScriptRecord?,
        val rawBodyBase64: String?,
        val hasBody: Boolean,
        val decodedBytes: ByteArray?,
        val invalidReason: String?
    )

    private data class ClassifiedBundleEntry(
        val id: String,
        val status: String,
        val relativePath: String,
        val sha256: String,
        val reason: String?,
        val diffFields: List<String>,
        val parsed: ParsedBundleEntry
    ) {
        fun toJson(
            applied: Boolean,
            overrideReason: String? = null,
            newVersion: Int? = null
        ): JSONObject = JSONObject().apply {
            put("id", id)
            put("status", status)
            put("relative_path", relativePath)
            put("sha256", sha256)
            put("applied", applied)
            val effectiveReason = overrideReason ?: reason
            if (effectiveReason != null) put("reason", effectiveReason)
            if (diffFields.isNotEmpty()) put("diff_fields", JSONArray(diffFields))
            if (newVersion != null) put("version", newVersion)
        }
    }

    private class BoundedStreamCapture(private val maxBytes: Int) {
        private val out = ByteArrayOutputStream(minOf(maxBytes, 4096))
        private var truncatedFlag = false

        @Synchronized
        fun write(chunk: ByteArray, length: Int) {
            if (length <= 0) return
            val remaining = maxBytes - out.size()
            if (remaining > 0) {
                out.write(chunk, 0, minOf(length, remaining))
            }
            if (length > remaining) {
                truncatedFlag = true
            }
        }

        @Synchronized
        fun snapshot(): Pair<String, Boolean> =
            out.toByteArray().toString(Charsets.UTF_8) to truncatedFlag

        @Synchronized
        fun byteCount(): Int = out.size()
    }

    private fun drainStreamAsync(stream: InputStream, capture: BoundedStreamCapture, threadName: String): Thread =
        Thread {
            try {
                stream.use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count <= 0) break
                        capture.write(buffer, count)
                    }
                }
            } catch (_: Throwable) {
            }
        }.apply {
            isDaemon = true
            name = threadName
            start()
        }

    private fun joinDrainThreads(outThread: Thread, errThread: Thread): Boolean {
        var interrupted = false
        for (thread in listOf(outThread, errThread)) {
            val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DRAIN_JOIN_MS)
            while (thread.isAlive) {
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0) break
                try {
                    val millis = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
                    thread.join(millis)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        }
        return interrupted
    }

    private fun readProcessGroupId(process: Process, deadlineNanos: Long): ProcessGroupHandshake {
        val readGroupId = java.util.concurrent.FutureTask {
            val value = StringBuilder()
            while (value.length <= MAX_PROCESS_GROUP_ID_CHARS) {
                val next = process.inputStream.read()
                if (next < 0 || next == '\n'.code) break
                value.append(next.toChar())
            }
            value.toString().toIntOrNull()?.takeIf { it > 1 }
        }
        Thread(readGroupId, "ws-script-pgid").apply {
            isDaemon = true
            start()
        }
        val remainingMs = remainingTimeoutMs(deadlineNanos)
        if (remainingMs <= 0) {
            readGroupId.cancel(true)
            return ProcessGroupHandshake(processGroupId = null, timedOut = true)
        }
        return try {
            ProcessGroupHandshake(
                processGroupId = readGroupId.get(remainingMs, TimeUnit.MILLISECONDS),
                timedOut = false
            )
        } catch (_: InterruptedException) {
            readGroupId.cancel(true)
            ProcessGroupHandshake(processGroupId = null, interrupted = true)
        } catch (_: java.util.concurrent.TimeoutException) {
            readGroupId.cancel(true)
            ProcessGroupHandshake(processGroupId = null, timedOut = true)
        } catch (_: Throwable) {
            readGroupId.cancel(true)
            ProcessGroupHandshake(processGroupId = null)
        }
    }

    private fun terminateProcess(process: Process) {
        closeProcessStdin(process)
        runCatching { process.destroyForcibly() }
        closeProcessStreams(process)
    }

    private fun terminateProcessAndDrain(
        process: Process,
        processGroupId: Int?,
        outThread: Thread,
        errThread: Thread
    ) {
        processGroupId?.let(::terminateProcessGroup)
        val exited = try {
            process.waitFor(TERMINATE_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!exited) runCatching { process.destroyForcibly() }
        finishOutputDrain(process, outThread, errThread)
    }

    private fun finishOutputDrain(process: Process, outThread: Thread, errThread: Thread) {
        var interrupted = joinDrainThreads(outThread, errThread)
        if (outThread.isAlive || errThread.isAlive) {
            closeProcessOutputStreams(process)
            interrupted = joinDrainThreads(outThread, errThread) || interrupted
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun terminateProcessGroup(processGroupId: Int) {
        runCatching { Os.kill(-processGroupId, OsConstants.SIGKILL) }
    }

    private fun closeProcessStdin(process: Process) {
        runCatching { process.outputStream.close() }
    }

    private fun closeProcessOutputStreams(process: Process) {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    private fun closeProcessStreams(process: Process) {
        closeProcessStdin(process)
        closeProcessOutputStreams(process)
    }

    private fun remainingTimeoutMs(deadlineNanos: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceAtLeast(0L)

    private fun readBoundedBytesOrNull(file: File, maxBytes: Int): ByteArray? = try {
        val path = file.toPath()
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            null
        } else {
            readBoundedBytes(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), maxBytes)
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
        input.use { stream ->
            val out = ByteArrayOutputStream(minOf(maxBytes, 4096))
            val buffer = ByteArray(4096)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    private fun errorJson(errorType: String, message: String): JSONObject = JSONObject().apply {
        put("status", "error")
        put("error_type", errorType)
        put("message", message)
    }

    companion object {
        private val workspaceLocks = ConcurrentHashMap<String, Any>()
        private const val REGISTRY_LOCK_FILE_NAME = ".workspace-scripts.lock"

        private fun sharedLockFor(root: File): Any {
            val key = runCatching { root.canonicalFile.path }
                .getOrElse { root.absoluteFile.path }
            val candidate = Any()
            return workspaceLocks.putIfAbsent(key, candidate) ?: candidate
        }

        const val SCRIPTS_DIR_NAME = "scripts"
        const val MANIFEST_FILE_NAME = ".registry.json"
        const val HISTORY_DIR_NAME = ".history"
        const val RUNS_DIR_NAME = ".runs"
        const val SHELL_BINARY = "/system/bin/sh"
        const val DEFAULT_TIMEOUT_MS = 5_000L
        const val MIN_TIMEOUT_MS = 500L
        const val MAX_TIMEOUT_MS = 30_000L
        const val MIN_OUTPUT_BYTES = 256
        const val MAX_SCRIPTS = 64
        const val MAX_SCRIPT_BYTES = 128 * 1024
        const val MAX_OUTPUT_BYTES = 16 * 1024
        const val SETSID_BINARY = "/system/bin/setsid"
        private const val SCRIPT_START_ACK = "start\n"
        private const val MAX_PROCESS_GROUP_ID_CHARS = 10
        private const val PROCESS_GROUP_WRAPPER =
            "printf '%s\\n' \"\$\$\"; IFS= read -r ack || exit 125; " +
                "[ \"\$ack\" = 'start' ] || exit 125; exec \"\$1\" \"\$2\""
        const val MAX_MANIFEST_BYTES = 256 * 1024
        const val MAX_ARGS = 16
        const val MAX_STRING_ARG_LENGTH = 4096
        const val MAX_DESCRIPTION_LENGTH = 256
        const val MAX_REVISIONS_PER_SCRIPT = 5
        const val MAX_TOTAL_REVISIONS = 64
        const val MAX_TOTAL_REVISION_BYTES = 2 * 1024 * 1024
        const val MAX_TAGS_PER_SCRIPT = 6
        const val MAX_TAG_LENGTH = 24
        const val MAX_STORED_STDOUT_BYTES = 4 * 1024
        const val MAX_DIFF_SUMMARY_LINES = 8
        const val MAX_DIFF_SUMMARY_CHARS = 512
        const val MAX_RUN_HISTORY = 10
        const val MAX_RUN_STATE_BYTES = 48 * 1024
        const val MAX_BUNDLE_BYTES = 1024 * 1024
        const val BUNDLE_VERSION = 1
        const val ARG_ENV_PREFIX = "KRONO_ARG_"

        const val BUNDLE_STATUS_NEW = "NEW"
        const val BUNDLE_STATUS_CONFLICT_DIFF = "CONFLICT_DIFF"
        const val BUNDLE_STATUS_IDENTICAL = "IDENTICAL"
        const val BUNDLE_STATUS_INVALID_DIGEST = "INVALID_DIGEST"

        private const val MANIFEST_SCHEMA_VERSION = 1
        private const val HISTORY_SCHEMA_VERSION = 1
        private const val RUN_STATE_SCHEMA_VERSION = 1
        private const val HISTORY_INDEX_FILE_NAME = "index.json"
        private const val MAX_HISTORY_INDEX_BYTES = 32 * 1024
        private const val MAX_DIFF_LINE_CHARS = 120
        private const val MAX_LCS_CELLS = 40_000
        private const val SCRIPT_TEMP_PREFIX = ".ws-script."
        private const val DRAIN_JOIN_MS = 500L
        private const val TERMINATE_WAIT_MS = 250L

        val SCRIPT_ENV_ALLOWLIST: Set<String> = setOf("PATH", "TMPDIR", "LANG", "LC_ALL")

        private val SCRIPT_ID_PATTERN = Regex("^[a-z][a-z0-9_-]{1,39}$")
        private val ARG_NAME_PATTERN = Regex("^[a-zA-Z_][a-zA-Z0-9_]{0,31}$")
        private val SHA256_HEX_PATTERN = Regex("^[0-9a-f]{64}$")

        private val AUTH_BEARER_REGEX = Regex("(?i)(Authorization\\s*:\\s*Bearer\\s+)\\S+")
        private val BEARER_REGEX = Regex("(?i)\\b(Bearer\\s+)[A-Za-z0-9._~+/=-]{4,}")
        private val SK_TOKEN_REGEX = Regex("\\bsk-[A-Za-z0-9_-]{4,}")
        private val GH_TOKEN_REGEX = Regex("\\bgh[pousr]_[A-Za-z0-9]{12,}")
        private val GOOGLE_API_KEY_REGEX = Regex("\\bAIza[0-9A-Za-z_-]{20,}")
        private val JWT_REGEX = Regex("\\beyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}")
        private val KV_SECRET_REGEX = Regex(
            "(?i)\\b(api[_-]?key|access[_-]?token|refresh[_-]?token|auth[_-]?token|client[_-]?secret|password|passwd|secret[_-]?key|token)(\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;&\"']+)"
        )

        /** Clamps a per-script timeout strictly inside `[MIN_TIMEOUT_MS, MAX_TIMEOUT_MS]`. */
        fun clampTimeoutMs(timeoutMs: Long): Long = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)

        /** Clamps a per-script output cap strictly inside `[MIN_OUTPUT_BYTES, MAX_OUTPUT_BYTES]`. */
        fun clampOutputBytes(maxOutputBytes: Int): Int = maxOutputBytes.coerceIn(MIN_OUTPUT_BYTES, MAX_OUTPUT_BYTES)

        private fun clampOutputBytesLong(maxOutputBytes: Long): Int =
            maxOutputBytes.coerceIn(MIN_OUTPUT_BYTES.toLong(), MAX_OUTPUT_BYTES.toLong()).toInt()

        /** Sanitizes, deduplicates, lowercases, and caps script tags at [MAX_TAGS_PER_SCRIPT]. */
        fun sanitizeTags(rawTags: List<String>): List<String> {
            val result = LinkedHashSet<String>()
            for (raw in rawTags) {
                if (result.size >= MAX_TAGS_PER_SCRIPT) break
                val clean = sanitizeSingleTag(raw)
                if (clean.isNotEmpty()) result.add(clean)
            }
            return result.toList()
        }

        private fun sanitizeSingleTag(raw: String): String {
            val lower = raw.trim().lowercase(Locale.ROOT)
            if (lower.isEmpty()) return ""
            val sb = StringBuilder(minOf(lower.length, MAX_TAG_LENGTH))
            var lastWasDash = false
            for (ch in lower) {
                when {
                    ch in 'a'..'z' || ch in '0'..'9' -> {
                        sb.append(ch)
                        lastWasDash = false
                    }
                    ch == '_' || ch == '-' -> {
                        if (sb.isNotEmpty() && !lastWasDash) {
                            sb.append(ch)
                            lastWasDash = ch == '-'
                        }
                    }
                    ch.isWhitespace() -> {
                        if (sb.isNotEmpty() && !lastWasDash) {
                            sb.append('-')
                            lastWasDash = true
                        }
                    }
                    else -> Unit
                }
                if (sb.length >= MAX_TAG_LENGTH) break
            }
            return sb.toString().trim('-', '_')
        }

        /** Scrubs obvious credential/token patterns from stdout snippets and diff summaries. */
        fun scrubSecrets(text: String): String {
            var out = AUTH_BEARER_REGEX.replace(text, "$1[REDACTED]")
            out = JWT_REGEX.replace(out, "[REDACTED_JWT]")
            out = BEARER_REGEX.replace(out, "$1[REDACTED]")
            out = KV_SECRET_REGEX.replace(out, "$1$2[REDACTED]")
            out = SK_TOKEN_REGEX.replace(out, "sk-[REDACTED]")
            out = GH_TOKEN_REGEX.replace(out, "[REDACTED_GH_TOKEN]")
            out = GOOGLE_API_KEY_REGEX.replace(out, "[REDACTED_API_KEY]")
            return out
        }

        private fun looksLikeSecret(value: String): Boolean =
            AUTH_BEARER_REGEX.containsMatchIn(value) ||
                JWT_REGEX.containsMatchIn(value) ||
                BEARER_REGEX.containsMatchIn(value) ||
                KV_SECRET_REGEX.containsMatchIn(value) ||
                SK_TOKEN_REGEX.containsMatchIn(value) ||
                GH_TOKEN_REGEX.containsMatchIn(value) ||
                GOOGLE_API_KEY_REGEX.containsMatchIn(value)

        private fun normalizeNewlines(text: String): String =
            text.replace("\r\n", "\n").replace('\r', '\n').replace("\u0000", "")

        private fun truncateUtf8(text: String, maxBytes: Int): Pair<String, Boolean> {
            if (maxBytes <= 0) return "" to text.isNotEmpty()
            var bytes = 0
            var index = 0
            while (index < text.length) {
                val cp = text.codePointAt(index)
                val cpBytes = when {
                    cp <= 0x7F -> 1
                    cp <= 0x7FF -> 2
                    cp <= 0xFFFF -> 3
                    else -> 4
                }
                if (bytes + cpBytes > maxBytes) {
                    return text.substring(0, index) to true
                }
                bytes += cpBytes
                index += Character.charCount(cp)
            }
            return text to false
        }

        private fun splitNormalizedLines(text: String): List<String> {
            if (text.isEmpty()) return emptyList()
            val raw = text.split('\n')
            return if (raw.isNotEmpty() && raw.last().isEmpty()) raw.dropLast(1) else raw
        }

        private fun computeLineDiff(
            prevSnippet: String,
            prevTruncated: Boolean,
            prevSha256: String?,
            currSnippet: String,
            currTruncated: Boolean,
            currSha256: String
        ): ScriptOutputDiff {
            if (prevSha256 == null) {
                return ScriptOutputDiff(
                    hasPrevious = false,
                    addedLines = 0,
                    removedLines = 0,
                    changedSummary = "首次执行，已记录基线输出",
                    truncated = currTruncated,
                    unchanged = false
                )
            }
            if (prevSha256 == currSha256) {
                return ScriptOutputDiff(
                    hasPrevious = true,
                    addedLines = 0,
                    removedLines = 0,
                    changedSummary = "输出无变化",
                    truncated = false,
                    unchanged = true
                )
            }
            if (prevSnippet == currSnippet) {
                return ScriptOutputDiff(
                    hasPrevious = true,
                    addedLines = 0,
                    removedLines = 0,
                    changedSummary = "前 4 KiB 无变化，尾部输出已变更",
                    truncated = true,
                    unchanged = false
                )
            }

            val prevLines = splitNormalizedLines(prevSnippet)
            val currLines = splitNormalizedLines(currSnippet)
            var prefix = 0
            val minLen = minOf(prevLines.size, currLines.size)
            while (prefix < minLen && prevLines[prefix] == currLines[prefix]) {
                prefix++
            }
            var suffix = 0
            while (suffix < (minLen - prefix) &&
                prevLines[prevLines.size - 1 - suffix] == currLines[currLines.size - 1 - suffix]
            ) {
                suffix++
            }

            val prevMid = prevLines.subList(prefix, prevLines.size - suffix)
            val currMid = currLines.subList(prefix, currLines.size - suffix)

            val diffLines = ArrayList<String>()
            var removedCount = 0
            var addedCount = 0

            if (prevMid.size.toLong() * currMid.size.toLong() <= MAX_LCS_CELLS) {
                val m = prevMid.size
                val n = currMid.size
                val dp = Array(m + 1) { IntArray(n + 1) }
                for (i in m - 1 downTo 0) {
                    for (j in n - 1 downTo 0) {
                        dp[i][j] = if (prevMid[i] == currMid[j]) {
                            dp[i + 1][j + 1] + 1
                        } else {
                            maxOf(dp[i + 1][j], dp[i][j + 1])
                        }
                    }
                }
                var i = 0
                var j = 0
                while (i < m && j < n) {
                    when {
                        prevMid[i] == currMid[j] -> {
                            i++
                            j++
                        }
                        dp[i + 1][j] >= dp[i][j + 1] -> {
                            removedCount++
                            diffLines.add("- ${prevMid[i]}")
                            i++
                        }
                        else -> {
                            addedCount++
                            diffLines.add("+ ${currMid[j]}")
                            j++
                        }
                    }
                }
                while (i < m) {
                    removedCount++
                    diffLines.add("- ${prevMid[i]}")
                    i++
                }
                while (j < n) {
                    addedCount++
                    diffLines.add("+ ${currMid[j]}")
                    j++
                }
            } else {
                val currCounts = HashMap<String, Int>()
                currMid.forEach { currCounts[it] = (currCounts[it] ?: 0) + 1 }
                for (line in prevMid) {
                    val c = currCounts[line] ?: 0
                    if (c > 0) {
                        currCounts[line] = c - 1
                    } else {
                        removedCount++
                        diffLines.add("- $line")
                    }
                }
                val prevCounts = HashMap<String, Int>()
                prevMid.forEach { prevCounts[it] = (prevCounts[it] ?: 0) + 1 }
                for (line in currMid) {
                    val c = prevCounts[line] ?: 0
                    if (c > 0) {
                        prevCounts[line] = c - 1
                    } else {
                        addedCount++
                        diffLines.add("+ $line")
                    }
                }
            }

            if (removedCount == 0 && addedCount == 0) {
                return ScriptOutputDiff(
                    hasPrevious = true,
                    addedLines = 0,
                    removedLines = 0,
                    changedSummary = "仅空白/换行符变更",
                    truncated = prevTruncated || currTruncated,
                    unchanged = false
                )
            }

            var truncated = prevTruncated || currTruncated
            val suffixMarker = "\n... (truncated)"
            val summaryBuilder = StringBuilder()
            val maxLines = minOf(diffLines.size, MAX_DIFF_SUMMARY_LINES)
            var shown = 0
            for (idx in 0 until maxLines) {
                val rawLine = diffLines[idx]
                val clipped = if (rawLine.length > MAX_DIFF_LINE_CHARS) {
                    truncated = true
                    rawLine.substring(0, MAX_DIFF_LINE_CHARS - 3) + "..."
                } else {
                    rawLine
                }
                val sepLen = if (summaryBuilder.isEmpty()) 0 else 1
                val needReserve = if (idx < diffLines.size - 1) suffixMarker.length else 0
                if (summaryBuilder.length + sepLen + clipped.length + needReserve > MAX_DIFF_SUMMARY_CHARS) {
                    truncated = true
                    break
                }
                if (sepLen > 0) summaryBuilder.append('\n')
                summaryBuilder.append(clipped)
                shown++
            }
            if (shown < diffLines.size) {
                truncated = true
                if (summaryBuilder.length + suffixMarker.length <= MAX_DIFF_SUMMARY_CHARS) {
                    summaryBuilder.append(suffixMarker)
                }
            }

            return ScriptOutputDiff(
                hasPrevious = true,
                addedLines = addedCount,
                removedLines = removedCount,
                changedSummary = summaryBuilder.toString(),
                truncated = truncated,
                unchanged = false
            )
        }

        internal fun argsSchemaToJson(schema: List<ScriptArgSpec>): JSONArray = JSONArray().apply {
            schema.forEach { spec ->
                put(JSONObject().apply {
                    put("name", spec.name)
                    put("type", spec.type.name)
                    put("required", spec.required)
                    put("max_length", spec.maxLength)
                    put("min_value", spec.minValue ?: JSONObject.NULL)
                    put("max_value", spec.maxValue ?: JSONObject.NULL)
                })
            }
        }

        fun buildRestrictedEnv(
            baseEnv: Map<String, String>,
            argEnvEntries: Map<String, String> = emptyMap()
        ): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            for (key in SCRIPT_ENV_ALLOWLIST) {
                val value = baseEnv[key] ?: continue
                if (value.indexOf('\u0000') < 0) {
                    result[key] = value
                }
            }
            for ((key, value) in argEnvEntries) {
                result[key] = value
            }
            return result
        }

        private fun sha256Bytes(bytes: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun sha256Hex(bytes: ByteArray): String =
            sha256Bytes(bytes).joinToString("") { "%02x".format(it) }

        private fun decodeSha256Hex(hex: String): ByteArray? {
            if (!SHA256_HEX_PATTERN.matches(hex)) return null
            return ByteArray(32) { index ->
                hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        }
    }
}
