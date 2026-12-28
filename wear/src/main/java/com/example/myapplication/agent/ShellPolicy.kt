package com.example.myapplication.agent

import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.contract.RiskLevel
import com.example.myapplication.agent.contract.SecurityMode

/**
 * 一条 shell 命令的破坏性分档。
 *
 * 只有 [DESTRUCTIVE] 是绝对档：一律弹审批、永远不可"记住此命令"、清单命中也不放行。
 * [RISKY] 与 [SAFE] 都允许被用户显式记住后跳过审批。
 */
enum class ShellDanger { SAFE, RISKY, DESTRUCTIVE }

/**
 * 特权 shell 工具的安全策略（纯 Kotlin，零 Android / 零 org.json 依赖）。
 *
 * 三件事收敛在这里：
 * 1. 危险命令识别（黑名单全文见 [DESTRUCTIVE_RULES]）：危险命令只降级成"必须审批"，不做静默硬拦截；
 * 2. 审批文案（命令原文 + 风险等级 + 最坏情况）；
 * 3. 会话级"记住此命令"清单的归一化与命中判定。
 */
object ShellPolicy {
    const val TOOL_RUN_SHELL = "run_shell"
    const val TOOL_DEFINE_TOOL = "define_tool"
    const val TOOL_LIST_TOOLS = "list_tools"
    const val TOOL_REMOVE_TOOL = "remove_tool"

    /** 长期记忆写入方：不执行任何命令，但会把内容持久化成之后每一轮都注入的上下文。 */
    const val TOOL_REMEMBER_FACT = "remember_fact"

    const val DEFAULT_TIMEOUT_MS = 15_000L
    const val MIN_TIMEOUT_MS = 1_000L
    const val MAX_TIMEOUT_MS = 120_000L
    const val MAX_COMMAND_LENGTH = 2_000

    /** 危险命令的强制冷却：破坏性命令在任何安全模式下都要压住 3 秒防误触。 */
    const val DESTRUCTIVE_COOLDOWN_SECONDS = 3

    private const val IMPACT_RISKY = "命令以能拿到的最高权限执行，可能改动系统状态且无法自动回滚"
    private const val IMPACT_SAFE = "只读命令，理论上不改变任何系统状态"

    /** 一条破坏性规则：id 用于报告与回归定位，pattern 在归一化后的命令上匹配。 */
    private data class DangerRule(val id: String, val pattern: Regex, val worstCase: String)

    /**
     * 破坏性命令黑名单全文。rm 的目标路径另行按 [classifyRmTarget] 判定，
     * 因此「删 /data/local/tmp/x」是风险而非破坏，只有整棵树/系统树才是破坏。
     */
    private val DESTRUCTIVE_RULES: List<DangerRule> = listOf(
        DangerRule(
            "dd_block_device",
            Regex("""\bdd\b[^;&|]*\bof=/dev/(?:block|by-name|mmcblk|sda|sdb|sdc|nvme)"""),
            "向块设备裸写数据，分区表与文件系统会被直接覆盖"
        ),
        DangerRule(
            "mkfs",
            Regex("""\b(?:mkfs(?:\.\w+)?|mke2fs|make_f2fs)\b"""),
            "格式化分区，分区内所有数据立即丢失且不可恢复"
        ),
        DangerRule(
            "fastboot",
            Regex("""\bfastboot\s+(?:flash|erase|format|oem)\b"""),
            "刷写或擦除闪存分区，操作失败会让设备变砖"
        ),
        DangerRule(
            "format",
            Regex("""\bformat\s+(?:/|/data|/system|/sdcard|userdata|system|cache|emmc)\b"""),
            "格式化存储，目标分区数据全部清空"
        ),
        DangerRule(
            "wipe",
            Regex("""\bwipe\s+(?:data|system|cache|dalvik|all|/data|/system)\b"""),
            "擦除数据分区，全部用户数据不可恢复"
        ),
        DangerRule(
            "pm_system_package",
            Regex("""\bpm\s+(?:uninstall|clear|disable(?:-user)?|suspend)\b[^;&|]*\s(?:android|com\.android[\w.]*|com\.google\.android[\w.]*|system)\b"""),
            "卸载或停用系统应用，系统组件会崩溃甚至无法进入桌面"
        ),
        DangerRule(
            "reboot_bootloader",
            Regex("""\breboot\s+(?:recovery|bootloader|fastboot|edl|sideload)\b"""),
            "重启进入引导/恢复模式，异常时无法回到系统"
        ),
        DangerRule(
            "fork_bomb",
            Regex(""":\(\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:"""),
            "派生无限进程，设备会瞬间卡死并重启"
        ),
        DangerRule(
            "chmod_root",
            Regex("""\bchmod\b[^;&|]*\s[0-7]{3,4}\s+(?:/|/\*)(?:\s|$)"""),
            "放开根目录权限，任何进程都能改写系统文件"
        ),
        DangerRule(
            "remount_rw",
            Regex("""\bmount\b[^;&|]*\bremount\b[^;&|]*\brw\b"""),
            "把分区重挂为可写，后续改动会破坏系统完整性与校验"
        ),
        DangerRule(
            "raw_block_redirect",
            Regex("""(?:>>?|tee)\s*/dev/(?:block|by-name|mmcblk)"""),
            "直接覆写块设备，分区数据即刻损坏"
        )
    )

    /** rm 的整棵树目标：删掉就是破坏性。 */
    private val wholeTreeTargets = setOf(
        "/", "/*", "/data", "/data/*", "/storage", "/storage/*", "/sdcard", "/sdcard/*"
    )

    /** 系统自有的目录树：删掉其中任何一段都算破坏性。 */
    private val systemTreePrefixes = listOf(
        "/system", "/vendor", "/boot", "/persist", "/etc", "/proc", "/sys", "/dev",
        "/data/system", "/data/adb"
    )

    private val rmInvocation = Regex("""(?:^|[\s;&|(`"'/])rm\s+([^\n\r;&|]+)""")

    /** 只读命令白名单：命中且整条命令不含 shell 元字符才算 SAFE。 */
    private val readOnlyCommands = setOf(
        "ls", "cat", "head", "tail", "grep", "wc", "stat", "id", "whoami", "uname", "date",
        "uptime", "ps", "df", "du", "free", "getprop", "dumpsys", "which", "echo", "printf",
        "pwd", "file", "md5sum", "sha1sum", "sha256sum", "logcat", "printenv", "nproc", "pgrep",
        "pidof", "netstat", "ss", "ip", "top", "vmstat", "lsblk"
    )

    /** 出现任何一个就直接失去只读资格：反引号与美元符用转义写法，避免与 Kotlin 模板冲突。 */
    private val shellMetaCharacters = listOf("|", "&", ";", ">", "<", "\u0060", "\u0024")

    /** 归一化即"记住此命令"的键：折叠空白并去掉首尾空格，不做任何语义改写。 */
    fun normalize(command: String): String = command.trim().replace(Regex("\\s+"), " ")

    /**
     * 命令分隔符：分号 / 换行 / 管道 / 与或。
     *
     * 为什么需要它：`normalize` 会把 `\n` 折成空格，`ls\nreboot -p` 归一化后只剩 `ls reboot -p`
     * —— 只看首词就判成"只读命令 SAFE"，而 `sh -c` 拿到的是**原始串**，两条命令都会真的执行。
     * 所以判档必须按原始串拆开、逐条判、取最坏一档。
     */
    private val commandSeparators = Regex("[\\n\\r;|&]+")

    /**
     * 用变量拼分隔符的写法（`$IFS`、`${IFS}`、`$@`、`$*`）。
     *
     * 这类命令没法静态判读真正的参数切分，而它们只有一个用途：绕过关键词匹配。
     * 命中即按破坏性处理，不做意图猜测。
     */
    private val separatorEvasion = Regex("\\$\\{?IFS\\}?|\\$[@*]")
    private val inlineShellCommand = Regex("""\b(?:sh|bash|mksh)\s+-c(?:\s|$)""")
    private val positionalParameter = Regex("""\$(?:\d+|\{\d+\})""")
    private val dynamicRmCommand = Regex("""(?:^|[\s;&|(`"'/])rm(?:\$(?:\d+|\{\d+\}))""")

    private data class LexicalForm(
        val text: String,
        val metaScan: String,
        val hasMalformedEscape: Boolean,
    )

    /**
     * 判档前的**词法归一**：剥掉引号与反斜杠转义，并解析 Android mksh 支持的 ANSI-C 引号 `$'...'`。
     *
     * shell 会在执行前吃掉引号并展开 `$'...'` 转义，所以 `rm -rf "/data"`、`rm -rf '/system'`、
     * `rm -rf $'/data'`、`rm -rf $'\x2fdata'`、`rm -rf $'/sys\x74em'`、`dd if=x of="/dev/block/mmcblk0"`、
     * `pm uninstall "com.android.systemui"` 与不带引号的写法**执行效果完全一样**；但黑名单是对字符串做
     * 正则匹配的，引号或转义夹在中间会让规则失效，把破坏性降级成 RISKY。
     *
     * 非 ANSI-C 的单引号 `'...'` 按字面量处理（不做反斜杠转义，也不在只读元字符检查中把其中的
     * `$` 等字符误判为展开，避免 `echo '$foo'` 被误报）；双引号内不解析 `$'...'`。
     * 遇到非法或未闭合的转义时不抛异常，并标记 [LexicalForm.hasMalformedEscape] 让只读判定失败关闭。
     *
     * 注意：这个变换**只用于判档**，"记住此命令"的键仍是 [normalize] 的结果（用户看到的原文）。
     */
    private fun decodeLexical(input: String): LexicalForm {
        val text = StringBuilder(input.length)
        val meta = StringBuilder(input.length)
        var malformed = false
        var i = 0
        val n = input.length

        while (i < n) {
            val ch = input[i]
            when {
                ch == '$' && i + 1 < n && input[i + 1] == '\'' -> {
                    i += 2
                    var closed = false
                    while (i < n) {
                        val c = input[i]
                        if (c == '\'') {
                            i++
                            closed = true
                            break
                        }
                        if (c == '\\') {
                            if (i + 1 >= n) {
                                malformed = true
                                i = n
                                break
                            }
                            i++
                            when (val esc = input[i]) {
                                'a' -> { text.append('\u0007'); meta.append('\u0007'); i++ }
                                'b' -> { text.append('\b'); meta.append('\b'); i++ }
                                'e', 'E' -> { text.append('\u001b'); meta.append('\u001b'); i++ }
                                'f' -> { text.append('\u000c'); meta.append('\u000c'); i++ }
                                'n' -> { text.append('\n'); meta.append('\n'); i++ }
                                'r' -> { text.append('\r'); meta.append('\r'); i++ }
                                't' -> { text.append('\t'); meta.append('\t'); i++ }
                                'v' -> { text.append('\u000b'); meta.append('\u000b'); i++ }
                                '\\' -> { text.append('\\'); meta.append('\\'); i++ }
                                '\'' -> { text.append('\''); meta.append('\''); i++ }
                                '"' -> { text.append('"'); meta.append('"'); i++ }
                                'c' -> {
                                    if (i + 1 >= n) {
                                        malformed = true
                                        text.append("\\c")
                                        meta.append("\\c")
                                        i++
                                    } else {
                                        val escaped = input[i + 1]
                                        val control = if (escaped == '?') {
                                            '\u007f'
                                        } else {
                                            (escaped.code and 0x9f).toChar()
                                        }
                                        text.append(control)
                                        meta.append(control)
                                        i += 2
                                    }
                                }
                                'x' -> {
                                    val (decoded, nextIdx) = parseHexEscape(input, i + 1, maxDigits = 2)
                                    if (decoded == null) {
                                        malformed = true
                                        text.append("\\x")
                                        meta.append("\\x")
                                        i++
                                    } else {
                                        val chDecoded = (decoded and 0xFF).toChar()
                                        text.append(chDecoded)
                                        meta.append(chDecoded)
                                        i = nextIdx
                                    }
                                }
                                'u' -> {
                                    val (decoded, nextIdx) = parseHexEscape(input, i + 1, maxDigits = 4)
                                    if (decoded == null || !Character.isValidCodePoint(decoded)) {
                                        malformed = true
                                        text.append("\\u")
                                        meta.append("\\u")
                                        i = nextIdx.coerceAtLeast(i + 1)
                                    } else {
                                        text.appendCodePoint(decoded)
                                        meta.appendCodePoint(decoded)
                                        i = nextIdx
                                    }
                                }
                                'U' -> {
                                    val (decoded, nextIdx) = parseHexEscape(input, i + 1, maxDigits = 8)
                                    if (decoded == null || !Character.isValidCodePoint(decoded)) {
                                        malformed = true
                                        text.append("\\U")
                                        meta.append("\\U")
                                        i = nextIdx.coerceAtLeast(i + 1)
                                    } else {
                                        text.appendCodePoint(decoded)
                                        meta.appendCodePoint(decoded)
                                        i = nextIdx
                                    }
                                }
                                in '0'..'7' -> {
                                    val (decoded, nextIdx) = parseOctalEscape(input, i, maxDigits = 3)
                                    val chDecoded = (decoded and 0xFF).toChar()
                                    text.append(chDecoded)
                                    meta.append(chDecoded)
                                    i = nextIdx
                                }
                                else -> {
                                    malformed = true
                                    text.append('\\').append(esc)
                                    meta.append('\\').append(esc)
                                    i++
                                }
                            }
                        } else {
                            text.append(c)
                            meta.append(c)
                            i++
                        }
                    }
                    if (!closed) malformed = true
                }

                ch == '\'' -> {
                    i++
                    var closed = false
                    while (i < n) {
                        val c = input[i++]
                        if (c == '\'') {
                            closed = true
                            break
                        }
                        text.append(c)
                        if (c.toString() !in shellMetaCharacters) {
                            meta.append(c)
                        }
                    }
                    if (!closed) malformed = true
                }

                ch == '"' -> {
                    i++
                    var closed = false
                    while (i < n) {
                        val c = input[i++]
                        if (c == '"') {
                            closed = true
                            break
                        }
                        if (c == '\\') {
                            if (i < n) {
                                val next = input[i++]
                                text.append(next)
                                meta.append(next)
                            }
                        } else if (c == '\'') {
                            meta.append(c)
                        } else {
                            text.append(c)
                            meta.append(c)
                        }
                    }
                    if (!closed) malformed = true
                }

                ch == '\\' -> {
                    i++
                    if (i < n) {
                        val next = input[i++]
                        text.append(next)
                        meta.append(next)
                    }
                }

                else -> {
                    text.append(ch)
                    meta.append(ch)
                    i++
                }
            }
        }
        return LexicalForm(text = text.toString(), metaScan = meta.toString(), hasMalformedEscape = malformed)
    }

    private fun parseHexEscape(input: String, start: Int, maxDigits: Int): Pair<Int?, Int> {
        var idx = start
        var count = 0
        var value = 0
        while (idx < input.length && count < maxDigits) {
            val digit = hexDigitValue(input[idx]) ?: break
            value = (value shl 4) or digit
            idx++
            count++
        }
        return if (count == 0) null to start else value to idx
    }

    private fun hexDigitValue(c: Char): Int? = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> null
    }

    private fun parseOctalEscape(input: String, start: Int, maxDigits: Int): Pair<Int, Int> {
        var idx = start
        var count = 0
        var value = 0
        while (idx < input.length && count < maxDigits) {
            val c = input[idx]
            if (c !in '0'..'7') break
            value = (value shl 3) or (c - '0')
            idx++
            count++
        }
        return value to idx
    }

    fun dangerOf(command: String): ShellDanger {
        val normalized = normalize(command)
        if (normalized.isEmpty()) return ShellDanger.SAFE
        // 变量展开会隐藏分隔符：`rm$IFS-rf$IFS/data` 在静态正则里连 `rm ` 都不匹配，
        // 归一化后判不出 rm → 掉到 RISKY。而 RISKY 可以被「记住此命令」永久免审批、
        // 也能过 WORKSPACE 沙箱（只挡 DESTRUCTIVE），`sh -c` 一执行就真的删了。
        // 这里不猜语义：凡是拿 IFS 之类拼分隔符的，一律按破坏性处理。
        if (separatorEvasion.containsMatchIn(normalized) || hasDestructivePositionalExpansion(normalized)) {
            return ShellDanger.DESTRUCTIVE
        }
        val lexical = decodeLexical(normalized)
        // 整串先过黑名单：`:(){ :|:& };:` 这类命令拆开就什么都不剩，必须整串匹配
        if (matchedRule(lexical.text) != null) return ShellDanger.DESTRUCTIVE
        val whole = classifySingle(lexical)
        if (!commandSeparators.containsMatchIn(command)) return whole
        var worst = whole
        for (part in command.split(commandSeparators)) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            val danger = classifySingle(decodeLexical(normalize(trimmed)))
            if (danger.ordinal > worst.ordinal) worst = danger
        }
        return worst
    }

    private fun hasDestructivePositionalExpansion(normalized: String): Boolean {
        if (!inlineShellCommand.containsMatchIn(normalized) ||
            !positionalParameter.containsMatchIn(normalized)
        ) return false

        val expandedSeparators = decodeLexical(positionalParameter.replace(normalized, " ")).text
        return matchedRule(expandedSeparators) != null ||
            classifyRmTarget(expandedSeparators) == ShellDanger.DESTRUCTIVE ||
            dynamicRmCommand.containsMatchIn(normalized)
    }

    /** 单条命令（无分隔符）的分档：黑名单 → rm 目标 → 只读白名单。 */
    private fun classifySingle(lexical: LexicalForm): ShellDanger {
        if (matchedRule(lexical.text) != null) return ShellDanger.DESTRUCTIVE
        if (classifyRmTarget(lexical.text) == ShellDanger.DESTRUCTIVE) return ShellDanger.DESTRUCTIVE
        return if (isReadOnly(lexical)) ShellDanger.SAFE else ShellDanger.RISKY
    }

    /** 审批页"最坏情况"整段文案：破坏性命令用命中的规则原文，其余用分档兜底。 */
    fun impactOf(command: String): String {
        val normalized = normalize(command)
        matchedRule(normalized)?.let { return it.worstCase }
        return when (dangerOf(normalized)) {
            ShellDanger.DESTRUCTIVE -> "命令会不可逆地破坏系统数据"
            ShellDanger.RISKY -> IMPACT_RISKY
            ShellDanger.SAFE -> IMPACT_SAFE
        }
    }

    fun isRemembered(command: String, remembered: Collection<String>): Boolean {
        if (dangerOf(command) == ShellDanger.DESTRUCTIVE) return false
        val key = normalize(command)
        if (key.isEmpty()) return false
        return remembered.any { normalize(it) == key }
    }

    /** 记住清单命中且非破坏性才跳过审批；破坏性命令无论清单如何都要人批。 */
    fun gate(danger: ShellDanger, remembered: Boolean): ApprovalGate.Decision =
        if (remembered && danger != ShellDanger.DESTRUCTIVE) ApprovalGate.Decision.AUTO_ALLOW
        else ApprovalGate.Decision.REQUIRE_APPROVAL

    fun assess(command: String, mode: SecurityMode): RiskAssessment {
        val normalized = normalize(command)
        val danger = dangerOf(normalized)
        val impact = impactOf(normalized)
        val action = when (danger) {
            ShellDanger.DESTRUCTIVE -> "以最高可用权限执行一条破坏性 shell 命令"
            ShellDanger.RISKY -> "以最高可用权限执行一条 shell 命令"
            ShellDanger.SAFE -> "以最高可用权限执行一条只读 shell 命令"
        }
        return when (danger) {
            ShellDanger.DESTRUCTIVE -> RiskAssessment(
                isHardBlocked = false,
                isHighRisk = true,
                riskSummary = "危险命令：" + impact,
                requireCooldownSeconds = DESTRUCTIVE_COOLDOWN_SECONDS,
                whatItDoes = action,
                worstCase = impact,
                aiRiskLevel = RiskLevel.CRITICAL,
                commandText = normalized,
                rememberable = false
            )

            ShellDanger.RISKY -> RiskAssessment(
                isHardBlocked = false,
                isHighRisk = true,
                riskSummary = "特权命令：将以最高可用权限执行",
                requireCooldownSeconds = 0,
                whatItDoes = action,
                worstCase = impact,
                aiRiskLevel = RiskLevel.HIGH,
                commandText = normalized,
                rememberable = true
            )

            ShellDanger.SAFE -> RiskAssessment(
                isHardBlocked = false,
                isHighRisk = false,
                riskSummary = "只读命令：不改变系统状态",
                requireCooldownSeconds = 0,
                whatItDoes = action,
                worstCase = impact,
                aiRiskLevel = RiskLevel.LOW,
                commandText = normalized,
                rememberable = true
            )
        }
    }

    /**
     * AI 定级只允许加严，不允许把特权命令的等级降下来；命令原文与"可否记住"永远以本地判定为准。
     * 否则一次"低风险"的 AI 判断就能让危险命令在审批页上显示成低危。
     */
    fun enforceRiskFloor(assessed: RiskAssessment, narrated: RiskAssessment): RiskAssessment {
        val level = if (narrated.aiRiskLevel.ordinal >= assessed.aiRiskLevel.ordinal) {
            narrated.aiRiskLevel
        } else {
            assessed.aiRiskLevel
        }
        return narrated.copy(
            aiRiskLevel = level,
            isHighRisk = assessed.isHighRisk || narrated.isHighRisk,
            isHardBlocked = assessed.isHardBlocked,
            commandText = assessed.commandText,
            rememberable = assessed.rememberable
        )
    }

    /** null 表示参数合法；非 null 是要回给模型的错误说明。 */
    fun validate(command: String): String? {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return "命令不可为空"
        if (trimmed.length > MAX_COMMAND_LENGTH) return "命令过长（上限 " + MAX_COMMAND_LENGTH + " 字符）"
        return null
    }

    /**
     * 把一次执行的超时夹进 [MIN_TIMEOUT_MS]..[MAX_TIMEOUT_MS]。
     *
     * [fallbackMs] 是"调用方没有指定超时"时的取值：默认仍是 [DEFAULT_TIMEOUT_MS]，
     * 生产路径传入设置项 `shell_command_timeout_ms`
     * （[AgentPreferences.shellCommandTimeoutMs]），于是同一次夹紧既守住了上下限，
     * 又让设置页的滑杆真的决定长命令能跑多久。
     */
    fun clampTimeout(requested: Long?, fallbackMs: Long = DEFAULT_TIMEOUT_MS): Long =
        (requested ?: fallbackMs).coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)

    /** run_shell 与全部自写工具都是特权工具：执行前必须过审批闸门。 */
    fun isPrivilegedTool(toolName: String, selfDefinedNames: Set<String>): Boolean =
        toolName == TOOL_RUN_SHELL || toolName in selfDefinedNames

    /**
     * 强制审批档（无视安全模式与审批策略，一律先问人）。
     *
     * 判据不是"这一下危险不危险"，而是"之后会不会一直生效"：
     * - run_shell / 自写工具：以最高可用权限执行任意命令；
     * - define_tool：扩大能力面，新工具会留在清单里；
     * - remember_fact：**持久化数据**，写进去的条目之后每一轮都进系统提示词 ——
     *   这是唯一一条能长期影响后续对话的隐式通道，因此与 define_tool 同档，
     *   而不是退回按 AI 风险等级分的通用闸门（那条闸门会按低风险自动放行）。
     * 元数据类工具（list_tools / remove_tool / 设备状态等）仍走通用分级闸门。
     */
    fun requiresApprovalAlways(toolName: String, selfDefinedNames: Set<String>): Boolean =
        isPrivilegedTool(toolName, selfDefinedNames) ||
            toolName == TOOL_DEFINE_TOOL ||
            toolName == TOOL_REMEMBER_FACT

    /** 长期记忆写入不是 shell 命令：它持久化数据，但不进沙箱分档、也不执行任何命令。 */
    fun isMemoryTool(toolName: String): Boolean = toolName == TOOL_REMEMBER_FACT

    private fun matchedRule(normalized: String): DangerRule? =
        DESTRUCTIVE_RULES.firstOrNull { it.pattern.containsMatchIn(normalized) }

    /**
     * `rm` 的每个目标都要查，不是只查第一个。
     *
     * 旧实现只捕获 `rm` 后的**一个**非选项词，`rm -rf /sdcard/Download /data` 里的 `/data`
     * 从来没被检查过 —— 于是整条只判 RISKY（可被"记住此命令"永久放行），而实际执行会清掉 /data。
     */
    private fun classifyRmTarget(normalized: String): ShellDanger {
        var destructive = false
        for (match in rmInvocation.findAll(normalized)) {
            val args = match.groupValues[1].split(Regex("\\s+")).filter { it.isNotEmpty() }
            // 选项与目标可能任意排序（`rm /data -rf` 也合法），所以先整体扫一遍选项
            val flags = args.filter { it.startsWith("-") }.joinToString("").lowercase()
            val recursive = flags.contains('r') || flags.contains('f')
            for (raw in args) {
                if (raw.startsWith("-")) continue
                // 目标可能是 `/data/`、`//data`、`/./data`：shell 眼里它们是同一个路径
                val arg = canonicalPath(raw)
                if (!recursive && arg !in wholeTreeTargets) continue
                if (arg in wholeTreeTargets) return ShellDanger.DESTRUCTIVE
                if (systemTreePrefixes.any { arg == it || arg.startsWith("$it/") }) {
                    destructive = true
                }
            }
        }
        return if (destructive) ShellDanger.DESTRUCTIVE else ShellDanger.RISKY

    }

    /**
     * 把 rm 目标收敛成 shell 眼里的规范形式：去重复斜杠、去 `/./`、去尾随斜杠。
     *
     * `/data/`、`//data`、`/./data` 与 `/data` 在执行时是同一个路径，但字符串比较会漏。
     * 通配（`/d*`）不展开 —— 那需要真正的 glob，这里只做保守的路径规范化。
     */
    private fun canonicalPath(raw: String): String {
        var path = raw.replace(Regex("/{2,}"), "/")
        while (path.contains("/./")) path = path.replace("/./", "/")
        // 命令替换的收尾定界符会被正则一起捕获：`echo $(rm -rf /data)` 里目标是 `/data)`，
        // 反引号写法是 `/data\``。不剥掉就不等于 `/data` —— 破坏性判档会漏成 RISKY（可记住免审批）。
        path = path.trimEnd(')', '`', ';', '&', '|', '"', '\'')
        if (path.length > 1) path = path.trimEnd('/')
        // 逐段消掉 `..`：`/storage/..` 执行时就是 `/`，字符串比较却认不出。
        if (path.contains("..")) {
            val parts = ArrayDeque<String>()
            for (segment in path.split('/')) {
                when (segment) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeLast()
                    else -> parts.addLast(segment)
                }
            }
            path = "/" + parts.joinToString("/")
        }
        return if (path.isEmpty()) "/" else path
    }

    private fun isReadOnly(lexical: LexicalForm): Boolean {
        if (lexical.hasMalformedEscape) return false
        val metaText = lexical.metaScan
        if (shellMetaCharacters.any { metaText.contains(it) }) return false
        val tokens = metaText.split(' ').filter { it.isNotEmpty() }
        val head = tokens.firstOrNull() ?: return false
        return when (head) {
            "pm" -> tokens.getOrNull(1) == "list"
            "cmd" -> tokens.getOrNull(1) == "-l"
            else -> head in readOnlyCommands
        }
    }
}
