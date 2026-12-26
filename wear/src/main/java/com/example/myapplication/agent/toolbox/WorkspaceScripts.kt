package com.example.myapplication.agent.toolbox

import com.example.myapplication.agent.ToolAccessPolicy
import com.example.myapplication.agent.ToolAccessRejection
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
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
    val registeredAtMs: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("relative_path", relativePath)
        put("sha256", sha256)
        put("version", version)
        put("timeout_ms", timeoutMs)
        put("description", description)
        put("args_schema", JSONArray().apply {
            argsSchema.forEach { spec ->
                put(JSONObject().apply {
                    put("name", spec.name)
                    put("type", spec.type.name)
                    put("required", spec.required)
                    put("max_length", spec.maxLength)
                    put("min_value", spec.minValue ?: JSONObject.NULL)
                    put("max_value", spec.maxValue ?: JSONObject.NULL)
                })
            }
        })
        put("registered_at_ms", registeredAtMs)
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
    val message: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("status", status)
        put("exit_code", exitCode ?: JSONObject.NULL)
        put("stdout", stdout)
        put("stderr", stderr)
        put("truncated", truncated)
        if (errorType != null) put("error_type", errorType)
        if (message != null) put("message", message)
    }
}

/**
 * Bounded workspace script registry and runner.
 *
 * - All scripts and the `.registry.json` manifest live strictly inside `<workspaceRoot>/scripts`.
 * - Every execution re-validates canonical path/symlink confinement and verifies the script's
 *   SHA-256 digest in constant time before spawning a process.
 * - Arguments are validated strictly against the registered schema and passed only via
 *   `KRONO_ARG_<NAME>` environment variables alongside a minimal non-secret allowlist.
 * - No Root escalation, network variables, model API keys, or caller `ANDROID_*` variables
 *   are ever forwarded.
 */
class WorkspaceScriptRegistry(
    private val workspaceRoot: File,
    private val processStarter: (argv: List<String>, cwd: File, env: Map<String, String>) -> Process = { argv, cwd, env ->
        ProcessBuilder(argv).apply {
            directory(cwd)
            environment().clear()
            environment().putAll(env)
        }.start()
    },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val baseEnvProvider: () -> Map<String, String> = { System.getenv() }
) {
    private val lock = Any()

    /**
     * Registers or updates a workspace script binding and records its SHA-256 digest.
     *
     * [relativePath] is workspace-relative and must begin with `scripts/` (for example,
     * `scripts/check.sh`).
     */
    fun register(
        id: String,
        relativePath: String,
        description: String,
        argsSchema: List<ScriptArgSpec> = emptyList(),
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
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

        return synchronized(lock) {
            val resolved = resolveScriptFile(relativePath)
            resolved.rejection?.let { return@synchronized errorJson(it.errorType, it.message) }
            val normalizedPath = resolved.normalizedPath!!
            val scriptFile = resolved.file!!

            val bytesResult = readRegularScriptBytes(scriptFile)
            bytesResult.rejection?.let { return@synchronized errorJson(it.errorType, it.message) }
            val sha256 = sha256Hex(bytesResult.bytes!!)

            val loaded = loadManifestLocked()
            loaded.rejection?.let { return@synchronized errorJson(it.errorType, it.message) }
            val records = loaded.records!!.toMutableMap()

            val existing = records[id]
            if (existing == null && records.size >= MAX_SCRIPTS) {
                return@synchronized errorJson("registry_limit_reached", "已注册脚本数量达到上限 ($MAX_SCRIPTS)")
            }

            val version = (existing?.version ?: 0) + 1
            val record = WorkspaceScriptRecord(
                id = id,
                relativePath = normalizedPath,
                sha256 = sha256,
                version = version,
                timeoutMs = timeoutMs,
                description = description.trim(),
                argsSchema = argsSchema.toList(),
                registeredAtMs = clock()
            )
            records[id] = record
            saveManifestLocked(records)?.let { return@synchronized errorJson(it.errorType, it.message) }

            JSONObject().apply {
                put("status", "success")
                put("id", record.id)
                put("relative_path", record.relativePath)
                put("sha256", record.sha256)
                put("version", record.version)
                put("timeout_ms", record.timeoutMs)
            }
        }
    }

    /** Lists registered script metadata only (never script contents). */
    fun list(): JSONObject = synchronized(lock) {
        val loaded = loadManifestLocked()
        loaded.rejection?.let { return@synchronized errorJson(it.errorType, it.message) }
        val sorted = loaded.records!!.values.sortedBy { it.id }
        val scripts = JSONArray()
        sorted.forEach { scripts.put(it.toJson()) }
        JSONObject().apply {
            put("status", "success")
            put("count", sorted.size)
            put("scripts", scripts)
        }
    }

    /** Removes a script entry from the manifest without deleting the underlying script file. */
    fun remove(id: String): JSONObject = synchronized(lock) {
        if (!SCRIPT_ID_PATTERN.matches(id)) {
            return@synchronized errorJson("not_found", "未找到指定脚本")
        }
        val loaded = loadManifestLocked()
        loaded.rejection?.let { return@synchronized errorJson(it.errorType, it.message) }
        val records = loaded.records!!.toMutableMap()
        if (records.remove(id) == null) {
            return@synchronized errorJson("not_found", "未找到指定脚本")
        }
        saveManifestLocked(records)?.let { return@synchronized errorJson(it.errorType, it.message) }
        JSONObject().apply {
            put("status", "success")
            put("id", id)
            put("removed", true)
        }
    }

    /**
     * Re-validates confinement, SHA-256 digest, and argument schema, then runs the script
     * with a strictly allowlisted environment and bounded timeout/output.
     */
    fun run(id: String, args: JSONObject = JSONObject()): WorkspaceScriptResult {
        val prepared = synchronized(lock) {
            if (!SCRIPT_ID_PATTERN.matches(id)) {
                return@synchronized PreparedRun.Rejected("not_found", "未找到指定脚本")
            }
            val loaded = loadManifestLocked()
            loaded.rejection?.let { return@synchronized PreparedRun.Rejected(it.errorType, it.message) }
            val record = loaded.records!![id]
                ?: return@synchronized PreparedRun.Rejected("not_found", "未找到指定脚本")

            val resolved = resolveScriptFile(record.relativePath)
            resolved.rejection?.let { return@synchronized PreparedRun.Rejected(it.errorType, it.message) }
            val scriptFile = resolved.file!!

            val bytesResult = readRegularScriptBytes(scriptFile)
            bytesResult.rejection?.let { return@synchronized PreparedRun.Rejected(it.errorType, it.message) }
            val expectedDigest = decodeSha256Hex(record.sha256)
                ?: return@synchronized PreparedRun.Rejected("digest_mismatch", "注册摘要无效，已拒绝执行")
            val actualDigest = sha256Bytes(bytesResult.bytes!!)
            if (!MessageDigest.isEqual(expectedDigest, actualDigest)) {
                return@synchronized PreparedRun.Rejected("digest_mismatch", "脚本内容摘要与注册记录不一致，已拒绝执行")
            }

            val validatedArgs = validateAndEncodeArgs(record.argsSchema, args)
            validatedArgs.rejection?.let { return@synchronized PreparedRun.Rejected(it.errorType, it.message) }

            val env = buildRestrictedEnv(baseEnvProvider(), validatedArgs.envEntries!!)
            PreparedRun.Ready(
                record = record,
                canonicalScript = scriptFile.canonicalFile,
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
        val argv = listOf(SHELL_BINARY, ready.canonicalScript.path)
        val process = try {
            processStarter(argv, ready.canonicalWorkspace, ready.env)
        } catch (_: Throwable) {
            return WorkspaceScriptResult(
                ok = false,
                status = "error",
                errorType = "launch_failed",
                message = "启动脚本进程失败"
            )
        }

        val stdoutCapture = BoundedStreamCapture(MAX_OUTPUT_BYTES)
        val stderrCapture = BoundedStreamCapture(MAX_OUTPUT_BYTES)
        val outThread = drainStreamAsync(process.inputStream, stdoutCapture, "ws-script-out-${ready.record.id}")
        val errThread = drainStreamAsync(process.errorStream, stderrCapture, "ws-script-err-${ready.record.id}")

        return try {
            val exited = try {
                process.waitFor(ready.record.timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                terminateProcess(process)
                joinDrainThreads(outThread, errThread)
                val (stdout, outTruncated) = stdoutCapture.snapshot()
                val (stderr, errTruncated) = stderrCapture.snapshot()
                return WorkspaceScriptResult(
                    ok = false,
                    status = "error",
                    stdout = stdout,
                    stderr = stderr,
                    truncated = outTruncated || errTruncated,
                    errorType = "interrupted",
                    message = "脚本执行被中断"
                )
            }

            if (!exited) {
                terminateProcess(process)
                joinDrainThreads(outThread, errThread)
                val (stdout, outTruncated) = stdoutCapture.snapshot()
                val (stderr, errTruncated) = stderrCapture.snapshot()
                return WorkspaceScriptResult(
                    ok = false,
                    status = "timed_out",
                    exitCode = null,
                    stdout = stdout,
                    stderr = stderr,
                    truncated = outTruncated || errTruncated,
                    errorType = "timeout",
                    message = "脚本执行超时 (${ready.record.timeoutMs}ms)"
                )
            }

            joinDrainThreads(outThread, errThread)
            val exitCode = runCatching { process.exitValue() }.getOrDefault(-1)
            val (stdout, outTruncated) = stdoutCapture.snapshot()
            val (stderr, errTruncated) = stderrCapture.snapshot()
            val ok = exitCode == 0
            WorkspaceScriptResult(
                ok = ok,
                status = if (ok) "completed" else "failed",
                exitCode = exitCode,
                stdout = stdout,
                stderr = stderr,
                truncated = outTruncated || errTruncated,
                errorType = if (ok) null else "non_zero_exit",
                message = if (ok) null else "脚本以非零状态退出 ($exitCode)"
            )
        } finally {
            closeProcessStreams(process)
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
            val raw = try {
                args.get(spec.name)
            } catch (_: JSONException) {
                return EncodedArgs(rejection = ToolAccessRejection("invalid_arg_type", "参数读取失败"))
            }
            if (raw === JSONObject.NULL) {
                return EncodedArgs(rejection = ToolAccessRejection("invalid_arg_type", "参数值不能为 null"))
            }
            val valueString = when (spec.type) {
                ScriptArgType.STRING -> {
                    if (raw !is String) {
                        return EncodedArgs(rejection = ToolAccessRejection("invalid_arg_type", "参数类型应为 STRING"))
                    }
                    if (raw.indexOf('\u0000') >= 0) {
                        return EncodedArgs(rejection = ToolAccessRejection("invalid_arg_value", "字符串参数不能包含空字符"))
                    }
                    if (raw.length > spec.maxLength) {
                        return EncodedArgs(rejection = ToolAccessRejection("arg_too_long", "字符串参数超过最大长度限制"))
                    }
                    raw
                }
                ScriptArgType.INT -> {
                    val number = when (raw) {
                        is Byte -> raw.toLong()
                        is Short -> raw.toLong()
                        is Int -> raw.toLong()
                        is Long -> raw
                        is java.math.BigInteger -> {
                            return EncodedArgs(rejection = ToolAccessRejection("arg_out_of_range", "整数参数超出范围"))
                        }
                        else -> {
                            return EncodedArgs(rejection = ToolAccessRejection("invalid_arg_type", "参数类型应为 INT"))
                        }
                    }
                    if (spec.minValue != null && number < spec.minValue) {
                        return EncodedArgs(rejection = ToolAccessRejection("arg_out_of_range", "整数参数低于最小值限制"))
                    }
                    if (spec.maxValue != null && number > spec.maxValue) {
                        return EncodedArgs(rejection = ToolAccessRejection("arg_out_of_range", "整数参数高于最大值限制"))
                    }
                    number.toString()
                }
                ScriptArgType.BOOLEAN -> {
                    if (raw !is Boolean) {
                        return EncodedArgs(rejection = ToolAccessRejection("invalid_arg_type", "参数类型应为 BOOLEAN"))
                    }
                    raw.toString()
                }
            }
            encoded[ARG_ENV_PREFIX + spec.name] = valueString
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
        if (segments.size == 2 && (segments[1] == MANIFEST_FILE_NAME || segments[1].startsWith(".registry."))) {
            return LexicalPathCheck(rejection = ToolAccessRejection("invalid_path", "不能将注册表文件作为脚本"))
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
        val manifestFile = File(scriptsDir, MANIFEST_FILE_NAME)
        if (Files.isSymbolicLink(manifestFile.toPath())) {
            return ToolAccessRejection("path_outside_workspace", "注册表文件不能是符号链接")
        }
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

        val temporary = try {
            File.createTempFile(".registry.", ".tmp", scriptsDir)
        } catch (_: IOException) {
            return ToolAccessRejection("registry_write_failed", "无法创建注册表临时文件")
        } catch (_: SecurityException) {
            return ToolAccessRejection("registry_write_denied", "系统拒绝写入注册表文件")
        }

        return try {
            temporary.outputStream().use { it.write(payload) }
            val finalDirCheck = resolveScriptsDir(createIfMissing = false)
            finalDirCheck.rejection?.let { return it }
            val targetPath = File(finalDirCheck.file!!, MANIFEST_FILE_NAME).toPath()
            if (Files.isSymbolicLink(targetPath)) {
                return ToolAccessRejection("path_outside_workspace", "注册表文件不能是符号链接")
            }
            try {
                Files.move(
                    temporary.toPath(),
                    targetPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
            null
        } catch (_: IOException) {
            ToolAccessRejection("registry_write_failed", "写入注册表文件失败")
        } catch (_: SecurityException) {
            ToolAccessRejection("registry_write_denied", "系统拒绝写入注册表文件")
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun parseRecord(item: JSONObject): WorkspaceScriptRecord? {
        val id = item.opt("id") as? String ?: return null
        if (!SCRIPT_ID_PATTERN.matches(id)) return null
        val relativePath = item.opt("relative_path") as? String ?: return null
        val sha256 = item.opt("sha256") as? String ?: return null
        val version = (item.opt("version") as? Number)?.takeIf { it is Int || it is Long }?.toInt() ?: return null
        if (version < 1) return null
        val timeoutMs = (item.opt("timeout_ms") as? Number)?.takeIf { it is Int || it is Long }?.toLong() ?: return null
        if (timeoutMs !in MIN_TIMEOUT_MS..MAX_TIMEOUT_MS) return null
        val description = item.opt("description") as? String ?: return null
        if (description.indexOf('\u0000') >= 0 || description.length > MAX_DESCRIPTION_LENGTH) return null
        val registeredAtMs = (item.opt("registered_at_ms") as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            ?: return null

        val schemaArray = item.optJSONArray("args_schema") ?: return null
        if (schemaArray.length() > MAX_ARGS) return null
        val schema = ArrayList<ScriptArgSpec>(schemaArray.length())
        for (j in 0 until schemaArray.length()) {
            val entry = schemaArray.optJSONObject(j) ?: return null
            val name = entry.opt("name") as? String ?: return null
            val typeName = entry.opt("type") as? String ?: return null
            val type = ScriptArgType.values().firstOrNull { it.name == typeName } ?: return null
            val required = entry.opt("required") as? Boolean ?: return null
            val maxLength = (entry.opt("max_length") as? Number)?.takeIf { it is Int || it is Long }?.toInt()
                ?: return null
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

        return WorkspaceScriptRecord(
            id = id,
            relativePath = relativePath,
            sha256 = sha256,
            version = version,
            timeoutMs = timeoutMs,
            description = description,
            argsSchema = schema,
            registeredAtMs = registeredAtMs
        )
    }

    private sealed interface PreparedRun {
        data class Ready(
            val record: WorkspaceScriptRecord,
            val canonicalScript: File,
            val canonicalWorkspace: File,
            val env: Map<String, String>
        ) : PreparedRun

        data class Rejected(val errorType: String, val message: String) : PreparedRun
    }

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

    private fun joinDrainThreads(outThread: Thread, errThread: Thread) {
        runCatching { outThread.join(DRAIN_JOIN_MS) }
        runCatching { errThread.join(DRAIN_JOIN_MS) }
    }

    private fun terminateProcess(process: Process) {
        runCatching { process.destroyForcibly() }
        closeProcessStreams(process)
    }

    private fun closeProcessStreams(process: Process) {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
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
        const val SCRIPTS_DIR_NAME = "scripts"
        const val MANIFEST_FILE_NAME = ".registry.json"
        const val SHELL_BINARY = "/system/bin/sh"
        const val DEFAULT_TIMEOUT_MS = 5_000L
        const val MIN_TIMEOUT_MS = 500L
        const val MAX_TIMEOUT_MS = 30_000L
        const val MAX_SCRIPTS = 64
        const val MAX_SCRIPT_BYTES = 128 * 1024
        const val MAX_OUTPUT_BYTES = 16 * 1024
        const val MAX_MANIFEST_BYTES = 256 * 1024
        const val MAX_ARGS = 16
        const val MAX_STRING_ARG_LENGTH = 4096
        const val MAX_DESCRIPTION_LENGTH = 256
        const val ARG_ENV_PREFIX = "KRONO_ARG_"

        private const val MANIFEST_SCHEMA_VERSION = 1
        private const val DRAIN_JOIN_MS = 500L

        val SCRIPT_ENV_ALLOWLIST: Set<String> = setOf("PATH", "TMPDIR", "LANG", "LC_ALL")

        private val SCRIPT_ID_PATTERN = Regex("^[a-z][a-z0-9_-]{1,39}$")
        private val ARG_NAME_PATTERN = Regex("^[a-zA-Z_][a-zA-Z0-9_]{0,31}$")
        private val SHA256_HEX_PATTERN = Regex("^[0-9a-f]{64}$")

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
