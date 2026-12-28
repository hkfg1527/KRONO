package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.ReplyStyle
import com.example.myapplication.agent.TtsQueueMode
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.profile.ExecutionProfile
import com.example.myapplication.appearance.SettingsStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置页数据的可执行规格（不依赖 Android：全是纯函数与纯常量）。
 *
 * 为什么这条测试必须存在：两套外观（M3E / 终端）共用这一份数据。条目少了、顺序变了、
 * 密钥原文漏进渲染层、步进漂出一格 —— 这四类错在真机上都表现为"界面看着还行，但值和存的不是一回事"，
 * 只有断言能当场抓住。
 */
class SettingsSpecTest {

    @Test fun exposesChatReadingControlsInBothStyles() {
        val expected = setOf("AUTO_EXPAND_THOUGHT", "FOLD_THOUGHT", "FOLLOW_REPLY", "BAR_HIDE_SECONDS")
        for (style in SettingsStyle.entries) {
            val names = buildSettingsSections(values(style = style)).allItems().map { it.key.name }
            assertEquals(expected, names.intersect(expected))
        }
    }

    @Test
    fun executionProfileIsOneSharedChoiceWithAllManualProfiles() {
        val item = item(SettingsKey.EXECUTION_PROFILE)
        val choice = item.control as SettingControl.Choice
        assertEquals(ExecutionProfile.BALANCED.storageId, choice.current)
        assertEquals(
            ExecutionProfile.entries.map { it.storageId },
            choice.options.map { it.value },
        )
        assertTrue(item.enabled)
    }

    private fun values(
        apiKeySet: Boolean = true,
        mcpEnabled: Boolean = true,
        haptics: Boolean = true,
        autoCompress: Boolean = true,
        autoSpeak: Boolean = false,
        style: SettingsStyle = SettingsStyle.M3E,
    ) = SettingsValues(
        baseUrl = "https://api.deepseek.com",
        apiKeySet = apiKeySet,
        modelName = "deepseek-chat",
        modelOptions = listOf("deepseek-chat", "deepseek-reasoner"),
        requestTimeoutSeconds = 40,
        requestRetries = 1,
        wifiOnly = false,
        consoleAddress = "192.168.1.23:8080",
        consoleCode = "4821",
        mcpEndpoint = "http://127.0.0.1:8790",
        mcpEnabled = mcpEnabled,
        temperature = 0.7f,
        samplingTopP = 1f,
        maxOutputTokens = 2048,
        reasoningEffort = ReasoningEffort.MEDIUM,
        replyStyle = ReplyStyle.BALANCED,
        defaultThinking = true,
        showThoughtChain = true,
        maxContextTurns = 30,
        stream = true,
        autoCompress = autoCompress,
        compressThreshold = 0.8f,
        toolDeviceStatus = true,
        toolVibrate = false,
        toolWeather = true,
        toolWebSearch = true,
        asr = true,
        autoSpeak = autoSpeak,
        ttsSpeechRate = 1f,
        ttsVolume = 0.8f,
        ttsQueue = TtsQueueMode.INTERRUPT,
        style = style,
        rotaryGain = 1f,
        haptics = haptics,
        hapticAmplitude = HapticAmplitude.STANDARD,
        hapticStrength = 0.35f,
        animations = true,
        compact = false,
        memoryEnabled = true,
        systemPrompt = "",
    )

    private fun item(key: SettingsKey, v: SettingsValues = values()): SettingItem =
        buildSettingsSections(v).itemOf(key)!!

    @Test
    fun pageHasTwelveSectionsInRedesignOrder() {
        val sections = buildSettingsSections(values())
        assertEquals(
            "12 个一级分区顺序固定",
            listOf(
                SettingsSectionId.CONNECTION,
                SettingsSectionId.MODELS_AGENT,
                SettingsSectionId.CONSOLE,
                SettingsSectionId.TOOLS,
                SettingsSectionId.REMINDERS,
                SettingsSectionId.MCP,
                SettingsSectionId.CONTEXT,
                SettingsSectionId.RUNTIME,
                SettingsSectionId.VOICE,
                SettingsSectionId.APPEARANCE,
                SettingsSectionId.DIAGNOSTICS,
                SettingsSectionId.ABOUT,
            ),
            sections.map { it.id },
        )
        assertTrue("每个分区都必须有行，空分区等于死页面", sections.all { it.items.isNotEmpty() })
    }

    @Test
    fun everyItemAppearsExactlyOnceInSpecOrder() {
        val keys = buildSettingsSections(values()).allItems().map { it.key }
        val expected = listOf(
            SettingsKey.PROVIDER_PROFILE, SettingsKey.BASE_URL, SettingsKey.API_KEY, SettingsKey.MODEL,
            SettingsKey.MODEL_ALIAS, SettingsKey.MODEL_EFFORT_VALUE, SettingsKey.MODEL_PROTOCOL,
            SettingsKey.FETCH_MODELS, SettingsKey.MODEL_CONFIG, SettingsKey.TIMEOUT,
            SettingsKey.REQUEST_RETRIES, SettingsKey.WIFI_ONLY, SettingsKey.RETRY_BACKOFF_MS,
            SettingsKey.PROXY_URL, SettingsKey.CUSTOM_HEADERS,
            SettingsKey.STREAM, SettingsKey.STREAM_EMIT_INTERVAL_MS, SettingsKey.STREAM_EMIT_CHARS,

            SettingsKey.MODEL_REVIEW_OPEN,
            SettingsKey.TEMPERATURE, SettingsKey.TOP_P, SettingsKey.MAX_OUTPUT,
            SettingsKey.REASONING_EFFORT, SettingsKey.REPLY_STYLE, SettingsKey.DEFAULT_THINKING,
            SettingsKey.THOUGHT_CHAIN, SettingsKey.AUTO_EXPAND_THOUGHT, SettingsKey.FOLD_THOUGHT,
            SettingsKey.VISION_ENABLED, SettingsKey.PROVIDER_SEARCH, SettingsKey.IMAGE_DETAIL,
            SettingsKey.ACTIVE_PROMPT_PRESET, SettingsKey.SYSTEM_PROMPT,

            SettingsKey.CONSOLE,

            SettingsKey.SECURITY_MODE, SettingsKey.APPROVAL_POLICY, SettingsKey.SANDBOX_LEVEL,
            SettingsKey.TOOL_WORKSPACE, SettingsKey.TOOL_MONITOR,
            SettingsKey.TOOL_DEVICE_STATUS, SettingsKey.TOOL_VIBRATE, SettingsKey.TOOL_WEATHER,
            SettingsKey.TOOL_WEB_SEARCH, SettingsKey.TOOL_MATRIX_DENSITY, SettingsKey.TOOL_POWER_MODE,
            SettingsKey.PARALLEL_TOOL_CALLS, SettingsKey.MAX_AGENT_STEPS, SettingsKey.IDLE_SPIN_STOP_AFTER,
            SettingsKey.TOOL_RESULT_MAX_CHARS, SettingsKey.SHELL_TIMEOUT_SECONDS, SettingsKey.APPROVAL_ALLOW_THRESHOLD,
            SettingsKey.SUBAGENT_ENABLED, SettingsKey.SUBAGENT_MAX_DEPTH, SettingsKey.SUBAGENT_IDLE_SPIN_LIMIT,

            SettingsKey.REMINDERS_MANAGE, SettingsKey.TOOL_PERSONAL, SettingsKey.TOOL_PLANNING,
            SettingsKey.TOOL_CLOCK, SettingsKey.TOOL_CALENDAR,

            SettingsKey.MCP_ENABLED, SettingsKey.MCP_ENDPOINT, SettingsKey.MCP_MAX_TOOL_PAGES,
            SettingsKey.MCP_HEADERS, SettingsKey.MCP_DISABLED_TOOLS,
            SettingsKey.EXTENSIONS_OPEN, SettingsKey.PYTHON_EXTENSION, SettingsKey.CLI_EXTENSION,

            SettingsKey.MEMORY_ENABLED, SettingsKey.MEMORY_MANAGE,
            SettingsKey.CONTEXT_TURNS, SettingsKey.FOLLOW_REPLY, SettingsKey.AUTO_COMPRESS,
            SettingsKey.COMPRESS_THRESHOLD, SettingsKey.CONTEXT_WINDOW_TOKENS, SettingsKey.KEEP_LAST_TURNS,
            SettingsKey.COMPACT_STRATEGY, SettingsKey.SUMMARY_MODEL, SettingsKey.SESSION_RETENTION_DAYS,
            SettingsKey.LEGACY_HISTORY_MIGRATION,

            SettingsKey.EXECUTION_PROFILE, SettingsKey.RUNTIME_MODE, SettingsKey.ROOT_CHANNEL,
            SettingsKey.BACKGROUND_TASKS, SettingsKey.MAX_CONCURRENT_TASKS,
            SettingsKey.MODEL_CALL_BUDGET, SettingsKey.MODEL_REPEAT_LIMIT, SettingsKey.MODEL_RUN_TIMEOUT_SECONDS,
            SettingsKey.PROACTIVE_PROFILE, SettingsKey.CURRENT_CAPABILITIES,
            SettingsKey.LOCAL_TASK_DETAILS, SettingsKey.OWNER_ARTIFACTS,

            SettingsKey.ASR, SettingsKey.ASR_PROVIDER, SettingsKey.ASR_LIVE_TRANSCRIPT,
            SettingsKey.BAIDU_API_KEY, SettingsKey.BAIDU_SECRET_KEY,
            SettingsKey.AUTO_SPEAK, SettingsKey.TTS_RATE, SettingsKey.TTS_VOLUME,
            SettingsKey.TTS_QUEUE, SettingsKey.TTS_INTERRUPT,

            SettingsKey.STYLE, SettingsKey.FONT_SCALE, SettingsKey.ACCENT_PRESET,
            SettingsKey.MATRIX_SPACING_DP, SettingsKey.ROTARY_GAIN, SettingsKey.HAPTICS,
            SettingsKey.HAPTIC_STRENGTH, SettingsKey.ANIMATIONS, SettingsKey.COMPACT,
            SettingsKey.BAR_HIDE_SECONDS, SettingsKey.CLOCK_FORMAT,
            SettingsKey.GESTURE_LONG_PRESS, SettingsKey.GESTURE_DOUBLE_TAP,
            SettingsKey.SIDE_KEY_SHORT, SettingsKey.SIDE_KEY_LONG,

            SettingsKey.NET_DIAG, SettingsKey.NET_DIAG_TIMEOUT_MS,
            SettingsKey.DIAG_EXPORT, SettingsKey.LOCAL_PTY_OPEN,

            SettingsKey.ONBOARDING_REPLAY, SettingsKey.ABOUT,
        )
        assertEquals("全部 122 个条目顺序必须与 12 分区方案一致，且不重不漏", expected, keys)
        assertEquals("枚举里的每个键都必须出现在页面上", SettingsKey.entries.size, keys.size)
        assertEquals("键不许重复", keys.size, keys.toSet().size)
    }

    @Test
    fun localHistoryActionIsHiddenWithoutEligiblePreflight() {
        assertNull(buildSettingsSections(values(), migrationAvailable = false)
            .itemOf(SettingsKey.LEGACY_HISTORY_MIGRATION))
        val action = buildSettingsSections(values(), migrationAvailable = true)
            .itemOf(SettingsKey.LEGACY_HISTORY_MIGRATION)?.control as SettingControl.Action
        assertEquals(ACTION_LEGACY_HISTORY_MIGRATION, action.actionId)
    }

    @Test
    fun everyItemCarriesATitleResource() {
        buildSettingsSections(values()).allItems().forEach { item ->
            assertTrue("${item.key} 缺标题资源", item.titleRes != 0)
        }
    }

    @Test
    fun apiKeyControlIsMaskedAndNeverCarriesPlaintext() {
        val set = item(SettingsKey.API_KEY).control
        assertTrue("密钥行必须是 Text 控件", set is SettingControl.Text)
        set as SettingControl.Text
        assertTrue("密钥行必须标记为 secret", set.secret)
        assertEquals("已设置时只显示固定掩码，长度不泄露真实位数", MASKED_SECRET, set.display)

        val unset = item(SettingsKey.API_KEY, values(apiKeySet = false)).control as SettingControl.Text
        assertEquals("未设置时不显示任何内容", "", unset.display)
        assertFalse(
            "掩码与空串必须不同，否则两套外观分不清'已设置'与'未设置'",
            MASKED_SECRET == unset.display,
        )
    }

    @Test
    fun mcpEndpointIsOnlyEditableWhenMcpIsOn() {
        assertEquals(true, item(SettingsKey.MCP_ENDPOINT, values(mcpEnabled = true)).enabled)
        assertEquals(false, item(SettingsKey.MCP_ENDPOINT, values(mcpEnabled = false)).enabled)
        // 关掉 MCP 只让地址行不可编辑，不许把整行藏掉：藏了用户会以为设置项被删了
        assertNotNull(item(SettingsKey.MCP_ENDPOINT, values(mcpEnabled = false)))
    }

    @Test
    fun hapticStrengthIsOnlyEditableWhenHapticsIsOn() {
        assertEquals(true, item(SettingsKey.HAPTIC_STRENGTH, values(haptics = true)).enabled)
        assertEquals(false, item(SettingsKey.HAPTIC_STRENGTH, values(haptics = false)).enabled)
        val control = item(SettingsKey.HAPTIC_STRENGTH).control as SettingControl.Number
        assertEquals(AgentPreferences.MIN_HAPTIC_STRENGTH, control.min)
        assertEquals(AgentPreferences.MAX_HAPTIC_STRENGTH, control.max)
        assertTrue(control.continuous)
    }

    @Test
    fun compressThresholdIsOnlyEditableWhenAutoCompressIsOn() {
        assertEquals(true, item(SettingsKey.COMPRESS_THRESHOLD, values(autoCompress = true)).enabled)
        assertEquals(false, item(SettingsKey.COMPRESS_THRESHOLD, values(autoCompress = false)).enabled)
    }

    @Test
    fun speechSettingsFollowTheAutoSpeakSwitch() {
        // 不开播报时，语速/音量/队列都没有意义，但必须看得见（藏起来等于删掉）
        listOf(SettingsKey.TTS_RATE, SettingsKey.TTS_VOLUME, SettingsKey.TTS_QUEUE).forEach { key ->
            assertEquals("$key 关播报时必须不可编辑", false, item(key, values(autoSpeak = false)).enabled)
            assertEquals("$key 开播报时必须可编辑", true, item(key, values(autoSpeak = true)).enabled)
        }
    }

    @Test
    fun styleChoiceOffersExactlyTheTwoSurvivingStyles() {
        val choice = item(SettingsKey.STYLE).control as SettingControl.Choice
        assertEquals(listOf("M3E", "TERMINAL"), choice.options.map { it.value })
        assertEquals("当前值必须是枚举名，写成标签会让回写失配", SettingsStyle.M3E.name, choice.current)
        assertTrue("两个选项都要有本地化标签", choice.options.all { it.labelRes != null })
    }

    @Test
    fun enumeratedChoicesStoreEnumNamesNotLabels() {
        // 回答风格存的是 storageKey，推理努力与播报队列存的是 name
        val reply = item(SettingsKey.REPLY_STYLE).control as SettingControl.Choice
        assertEquals(ReplyStyle.entries.map { it.storageKey }, reply.options.map { it.value })
        assertEquals(ReplyStyle.BALANCED.storageKey, reply.current)

        val reasoning = item(SettingsKey.REASONING_EFFORT).control as SettingControl.Choice
        assertEquals(ReasoningEffort.entries.map { it.name }, reasoning.options.map { it.value })
        assertEquals(ReasoningEffort.MEDIUM.name, reasoning.current)

        val queue = item(SettingsKey.TTS_QUEUE).control as SettingControl.Choice
        assertEquals(TtsQueueMode.entries.map { it.name }, queue.options.map { it.value })

        val fontScale = item(SettingsKey.FONT_SCALE).control as SettingControl.Choice
        assertEquals(FontScaleTier.entries.map { it.name }, fontScale.options.map { it.value })
        assertEquals(FontScaleTier.STANDARD.name, fontScale.current)

        val accent = item(SettingsKey.ACCENT_PRESET).control as SettingControl.Choice
        assertEquals(
            listOf(AccentPreset.MONO.name, "MONET") + AccentPreset.entries.filterNot { it == AccentPreset.MONO }.map { it.name },
            accent.options.map { it.value },
        )
        assertEquals(AccentPreset.MONO.name, accent.current)
        assertTrue("强调色选项必须全部带本地化标签", accent.options.all { it.labelRes != null })
    }

    @Test
    fun temperatureStepsStayOnTheTenthGrid() {
        // 常规：0.7 往上走一格
        assertEquals(0.8f, stepNumber(0.7f, 1, TEMPERATURE_MIN, TEMPERATURE_MAX, TEMPERATURE_STEP), 1e-4f)
        // 连按十格回到整数：只取整一次的实现会在这里偏出 0.1
        var v = 0f
        repeat(10) { v = stepNumber(v, 1, TEMPERATURE_MIN, TEMPERATURE_MAX, TEMPERATURE_STEP) }
        assertEquals(1.0f, v, 1e-4f)
        // 边界：上限夹住、下限夹住
        assertEquals(TEMPERATURE_MAX, stepNumber(2f, 1, TEMPERATURE_MIN, TEMPERATURE_MAX, TEMPERATURE_STEP), 1e-4f)
        assertEquals(TEMPERATURE_MIN, stepNumber(0f, -1, TEMPERATURE_MIN, TEMPERATURE_MAX, TEMPERATURE_STEP), 1e-4f)
    }

    @Test
    fun rotaryGainStepsLandOnQuarterGrid() {
        assertEquals(1.25f, stepNumber(1f, 1, ROTARY_GAIN_MIN, ROTARY_GAIN_MAX, ROTARY_GAIN_STEP), 1e-4f)
        assertEquals(0.75f, stepNumber(1f, -1, ROTARY_GAIN_MIN, ROTARY_GAIN_MAX, ROTARY_GAIN_STEP), 1e-4f)
        // 从下限开始第一次向上：0.5 + 0.25 = 0.75，不能漂成 0.7500001
        assertEquals(0.75f, stepNumber(0.5f, 1, ROTARY_GAIN_MIN, ROTARY_GAIN_MAX, ROTARY_GAIN_STEP), 1e-4f)
        assertEquals(ROTARY_GAIN_MAX, stepNumber(3f, 1, ROTARY_GAIN_MIN, ROTARY_GAIN_MAX, ROTARY_GAIN_STEP), 1e-4f)
    }

    @Test
    fun integerStepsClampInsteadOfWrapping() {
        assertEquals(180f, stepNumber(175f, 1, TIME_SECONDS_MIN, TIME_SECONDS_MAX, TIMEOUT_STEP_SECONDS), 1e-4f)
        assertEquals(10f, stepNumber(10f, -3, TIME_SECONDS_MIN, TIME_SECONDS_MAX, TIMEOUT_STEP_SECONDS), 1e-4f)
        assertEquals(200f, stepNumber(200f, 5, CONTEXT_TURNS_MIN, CONTEXT_TURNS_MAX, CONTEXT_TURNS_STEP), 1e-4f)
    }

    @Test
    fun percentSlidersCoverTheirWholeRangeInExactSteps() {
        // 阈值 0.3..0.95 步长 0.05 → 13 档，最后一步正好落在上限
        var threshold = COMPRESS_MIN
        repeat(13) { threshold = stepNumber(threshold, 1, COMPRESS_MIN, COMPRESS_MAX, COMPRESS_STEP) }
        assertEquals("压缩阈值必须能走到上限", COMPRESS_MAX, threshold, 1e-4f)

        // 播报音量 0.1..1.0 步长 0.05 → 18 档
        var volume = TTS_VOLUME_MIN
        repeat(18) { volume = stepNumber(volume, 1, TTS_VOLUME_MIN, TTS_VOLUME_MAX, TTS_VOLUME_STEP) }
        assertEquals("播报音量必须能走到上限", TTS_VOLUME_MAX, volume, 1e-4f)

        // top_p 0.05..1.0 步长 0.05 → 19 档
        var topP = TOP_P_MIN
        repeat(19) { topP = stepNumber(topP, 1, TOP_P_MIN, TOP_P_MAX, TOP_P_STEP) }
        assertEquals("top_p 必须能走到 1.0", TOP_P_MAX, topP, 1e-4f)
    }

    @Test
    fun numberBoundsMatchThePreferenceClamps() {
        // 与 AgentPreferences 的 coerceIn 保持一致；不一致会出现"界面允许写、仓库立刻改回去"
        assertEquals(10f, TIME_SECONDS_MIN, 0f)
        assertEquals(180f, TIME_SECONDS_MAX, 0f)
        assertEquals(0f, RETRIES_MIN, 0f)
        assertEquals(3f, RETRIES_MAX, 0f)
        assertEquals(1f, CONTEXT_TURNS_MIN, 0f)
        assertEquals(200f, CONTEXT_TURNS_MAX, 0f)
        assertEquals(0.5f, ROTARY_GAIN_MIN, 0f)
        assertEquals(3f, ROTARY_GAIN_MAX, 0f)
        assertEquals(0f, TEMPERATURE_MIN, 0f)
        assertEquals(2f, TEMPERATURE_MAX, 0f)
        assertEquals("top_p 下界与 SamplingPolicy 一致", 0.05f, TOP_P_MIN, 0f)
        assertEquals(1f, TOP_P_MAX, 0f)
        assertEquals("压缩阈值与 CompressPolicy 一致", 0.3f, COMPRESS_MIN, 0f)
        assertEquals(0.95f, COMPRESS_MAX, 0f)
        assertEquals("播报语速与 Min/MaxTtsSpeechRate 一致", 0.5f, TTS_RATE_MIN, 0f)
        assertEquals(2f, TTS_RATE_MAX, 0f)
        assertEquals(0.1f, TTS_VOLUME_MIN, 0f)
        assertEquals(1f, TTS_VOLUME_MAX, 0f)
    }

    @Test
    fun sliderStepsAreTheIntervalsBetweenTheTwoEnds() {
        // RETRIES 0..3 步长 1 → 3 档区间 → 中间 2 个停靠点
        val retries = item(SettingsKey.REQUEST_RETRIES).control as SettingControl.Number
        assertEquals(3, retries.intervals)
        assertEquals(2, sliderSteps(retries))
        // TEMPERATURE 0..2 步长 0.1 → 20 档
        val temperature = item(SettingsKey.TEMPERATURE).control as SettingControl.Number
        assertEquals(20, temperature.intervals)
        assertEquals(19, sliderSteps(temperature))
    }

    @Test
    fun endpointRulesAcceptBothSchemesAndRejectTheRest() {
        assertEquals(null, validateEndpoint("https://api.deepseek.com"))
        assertEquals(null, validateEndpoint("http://127.0.0.1:8080"))
        assertEquals(null, validateEndpoint("  https://example.com/path?x=1  "))

        assertEquals(EndpointProblem.EMPTY, validateEndpoint(""))
        assertEquals(EndpointProblem.EMPTY, validateEndpoint("   "))
        assertEquals(EndpointProblem.SCHEME, validateEndpoint("api.deepseek.com"))
        assertEquals(EndpointProblem.SCHEME, validateEndpoint("ftp://example.com"))
        assertEquals(EndpointProblem.HOST, validateEndpoint("https://"))
        assertEquals(EndpointProblem.HOST, validateEndpoint("https:///path"))
    }

    @Test
    fun optionalEndpointAllowsEmptyButStillRejectsGarbage() {
        assertNull("MCP 地址可以留空（等于不接）", validateEndpoint("", allowEmpty = true))
        assertEquals(EndpointProblem.SCHEME, validateEndpoint("127.0.0.1:8790", allowEmpty = true))
    }

    @Test
    fun numberFormattingDropsTrailingZeros() {
        assertEquals("0.7", formatNumber(0.7f, 1))
        assertEquals("1", formatNumber(1f, 2))
        assertEquals("0.75", formatNumber(0.75f, 2))
        assertEquals("40", formatNumber(40f, 0))
        assertEquals("2048", formatNumber(2048f, 0))
    }

    @Test
    fun textValidationIsSharedByBothSkins() {
        // 接口地址：必须有 scheme 和 host
        assertEquals(EndpointProblem.EMPTY, validateSettingText(SettingsKey.BASE_URL, ""))
        assertEquals(EndpointProblem.SCHEME, validateSettingText(SettingsKey.BASE_URL, "api.deepseek.com"))
        assertEquals(null, validateSettingText(SettingsKey.BASE_URL, "https://api.deepseek.com"))

        // MCP：留空合法（等于不接），但写了就必须是 http(s)
        assertEquals(null, validateSettingText(SettingsKey.MCP_ENDPOINT, ""))
        assertEquals(EndpointProblem.SCHEME, validateSettingText(SettingsKey.MCP_ENDPOINT, "127.0.0.1:8790"))

        // 密钥：空草稿不许直接放行 —— 密钥输入框永远从空开始，"点保存"与"清空密钥"
        // 在界面上是同一个动作，必须先拦一次、由编辑器在第二次确认后才写盘。
        assertEquals(EndpointProblem.CLEAR_CONFIRM, validateSettingText(SettingsKey.API_KEY, ""))
        assertEquals(EndpointProblem.CLEAR_CONFIRM, validateSettingText(SettingsKey.API_KEY, "   "))
        assertEquals(null, validateSettingText(SettingsKey.API_KEY, "sk-anything"))

        // 系统提示词是自由文本，不做端点校验
        assertEquals(null, validateSettingText(SettingsKey.SYSTEM_PROMPT, "任意内容 https:// 也行"))
    }

    @Test
    fun ratioSettingsAreMarkedAsPercentSoTheUnitIsNotOffBy100() {
        // 压缩阈值与播报音量存的是 0..1 的比值；直接拼 `%` 会显示成「0.65%」（真值 65%）
        val threshold = item(SettingsKey.COMPRESS_THRESHOLD).control as SettingControl.Number
        assertTrue("压缩阈值必须按百分数显示", threshold.percent)
        assertEquals(COMPRESS_MIN, threshold.min, 0f)
        assertEquals(COMPRESS_MAX, threshold.max, 0f)

        val volume = item(SettingsKey.TTS_VOLUME).control as SettingControl.Number
        assertTrue("播报音量必须按百分数显示", volume.percent)
        assertEquals(TTS_VOLUME_MIN, volume.min, 0f)
        assertEquals(TTS_VOLUME_MAX, volume.max, 0f)

        // 其余数值项是真值，不能被换算
        listOf(
            SettingsKey.TIMEOUT,
            SettingsKey.REQUEST_RETRIES,
            SettingsKey.TEMPERATURE,
            SettingsKey.TOP_P,
            SettingsKey.MAX_OUTPUT,
            SettingsKey.CONTEXT_TURNS,
            SettingsKey.TTS_RATE,
            SettingsKey.ROTARY_GAIN,
        ).forEach { key ->
            val number = item(key).control as SettingControl.Number
            assertFalse("$key 不是比例项，不该按百分数换算", number.percent)
        }
    }

    @Test
    fun lookupHelpersFindTheOwningSection() {
        val sections = buildSettingsSections(values())
        assertEquals(SettingsSectionId.CONNECTION, sections.sectionOfKey(SettingsKey.API_KEY)?.id)
        assertEquals(SettingsSectionId.CONNECTION, sections.sectionOfKey(SettingsKey.STREAM)?.id)
        assertEquals(SettingsSectionId.MODELS_AGENT, sections.sectionOfKey(SettingsKey.MODEL_REVIEW_OPEN)?.id)
        assertEquals(SettingsSectionId.MODELS_AGENT, sections.sectionOfKey(SettingsKey.TEMPERATURE)?.id)
        assertEquals(SettingsSectionId.MODELS_AGENT, sections.sectionOfKey(SettingsKey.SYSTEM_PROMPT)?.id)
        assertEquals(SettingsSectionId.MODELS_AGENT, sections.sectionOfKey(SettingsKey.AUTO_EXPAND_THOUGHT)?.id)
        assertEquals(SettingsSectionId.MODELS_AGENT, sections.sectionOfKey(SettingsKey.FOLD_THOUGHT)?.id)
        assertEquals(SettingsSectionId.CONSOLE, sections.sectionOfKey(SettingsKey.CONSOLE)?.id)
        assertEquals(SettingsSectionId.REMINDERS, sections.sectionOfKey(SettingsKey.REMINDERS_MANAGE)?.id)
        assertEquals(SettingsSectionId.MCP, sections.sectionOfKey(SettingsKey.EXTENSIONS_OPEN)?.id)
        assertEquals(SettingsSectionId.CONTEXT, sections.sectionOfKey(SettingsKey.MEMORY_MANAGE)?.id)
        assertEquals(SettingsSectionId.CONTEXT, sections.sectionOfKey(SettingsKey.FOLLOW_REPLY)?.id)
        assertEquals(SettingsSectionId.RUNTIME, sections.sectionOfKey(SettingsKey.RUNTIME_MODE)?.id)
        assertEquals(SettingsSectionId.RUNTIME, sections.sectionOfKey(SettingsKey.OWNER_ARTIFACTS)?.id)
        assertEquals(SettingsSectionId.APPEARANCE, sections.sectionOfKey(SettingsKey.BAR_HIDE_SECONDS)?.id)
        assertEquals(SettingsSectionId.DIAGNOSTICS, sections.sectionOfKey(SettingsKey.NET_DIAG)?.id)
        assertEquals(SettingsSectionId.DIAGNOSTICS, sections.sectionOfKey(SettingsKey.LOCAL_PTY_OPEN)?.id)
        assertEquals(SettingsSectionId.ABOUT, sections.sectionOfKey(SettingsKey.ABOUT)?.id)
        assertEquals(SettingsKey.STYLE, sections.itemOf(SettingsKey.STYLE)?.key)
        assertEquals(ACTION_MODEL_REVIEW, (sections.itemOf(SettingsKey.MODEL_REVIEW_OPEN)!!.control as SettingControl.Action).actionId)
        assertEquals(ACTION_EXTENSIONS, (sections.itemOf(SettingsKey.EXTENSIONS_OPEN)!!.control as SettingControl.Action).actionId)
        assertEquals(ACTION_LOCAL_PTY, (sections.itemOf(SettingsKey.LOCAL_PTY_OPEN)!!.control as SettingControl.Action).actionId)
        assertEquals(122, sections.allItems().size)
    }

    @Test
    fun consoleRowReportsOnlyWhatTheServerActuallyHas() {
        // 服务没在跑：没有地址，也就没有能用的完整地址 —— 不许编一个端口出来
        val stopped = item(
            SettingsKey.CONSOLE,
            values().copy(consoleAddress = ""),
        ).control as SettingControl.Info
        assertEquals("", stopped.address)
        assertEquals("", stopped.copyText)
        assertEquals("地址与服务状态无关的那个字段不受牵连", "4821", stopped.code)

        // 跑起来了：地址带真正绑上的端口，完整串带 ?t=
        val running = item(SettingsKey.CONSOLE).control as SettingControl.Info
        assertEquals("192.168.1.23:8080", running.address)
        assertEquals("http://192.168.1.23:8080/?t=4821", running.copyText)
        assertEquals("4821", running.code)
    }

    @Test
    fun consoleUrlRefusesToAssembleAHalfAddress() {
        // 端口漂移到后备端口也照样拼对（漂移是常态：8080 被占就是 8081）
        assertEquals(
            "http://192.168.1.23:8081/?t=4821",
            consoleUrl("192.168.1.23:8081", "4821"),
        )
        // 半个地址打开只会得到 401，用户看到的却像"服务坏了"：宁可返回空、不给复制动作
        assertEquals("没有地址就没有可复制的地址", "", consoleUrl("", "4821"))
        assertEquals("访问码缺失时同样不拼", "", consoleUrl("192.168.1.23:8080", ""))
        // 判据与鉴权同一个：不是 4 位数字就不算可用访问码
        assertEquals("", consoleUrl("192.168.1.23:8080", "48"))
        assertEquals("", consoleUrl("192.168.1.23:8080", "48a1"))
        assertEquals("", consoleUrl("192.168.1.23:8080", "12345"))
    }

    // ===================== S 组：时间制式 / 会话清理 / 诊断导出 / 播报打断 =====================

    @Test
    fun newSGroupRowsAreDataDrivenForBothSkins() {
        val sections = buildSettingsSections(values())

        // 时间制式：存枚举名，默认必须等于旧实现的行为（24 小时制）
        val clock = sections.itemOf(SettingsKey.CLOCK_FORMAT)!!.control as SettingControl.Choice
        assertEquals(ClockFormat.entries.map { it.name }, clock.options.map { it.value })
        assertEquals(ClockFormat.H24.name, clock.current)
        assertTrue("两个制式都要有本地化标签", clock.options.all { it.labelRes != null })

        // 会话保留：存天数本身（0/7/30/90），不是枚举名
        val retention = sections.itemOf(SettingsKey.SESSION_RETENTION_DAYS)!!.control as SettingControl.Choice
        assertEquals(listOf("0", "7", "30", "90"), retention.options.map { it.value })
        assertEquals("默认不清理", "0", retention.current)
        assertTrue("四档都要有本地化标签", retention.options.all { it.labelRes != null })

        // 播报打断：存枚举名
        val interrupt = sections.itemOf(SettingsKey.TTS_INTERRUPT)!!.control as SettingControl.Choice
        assertEquals(TtsInterruptMode.entries.map { it.name }, interrupt.options.map { it.value })
        assertEquals(TtsInterruptMode.QUEUE.name, interrupt.current)

        // 诊断导出：动作行，外壳按 actionId 分发（与 FETCH_MODELS 同一种控件）
        val action = sections.itemOf(SettingsKey.DIAG_EXPORT)!!.control
        assertTrue("诊断导出必须是动作行", action is SettingControl.Action)
        action as SettingControl.Action
        assertEquals(ACTION_DIAG_EXPORT, action.actionId)
        assertEquals("未导出前不许编一个路径出来", "", action.statusLabel)
    }

    @Test
    fun replayOnboardingIsAnInlineActionWithAStableId() {
        val sections = buildSettingsSections(values())
        val control = sections.itemOf(SettingsKey.ONBOARDING_REPLAY)!!.control
        assertTrue("重看引导是动作行，不是开关也不是选项", control is SettingControl.Action)
        control as SettingControl.Action
        assertEquals(ACTION_REPLAY_ONBOARDING, control.actionId)
        assertEquals("这条动作没有可回显的结果，不许编一个状态文案", "", control.statusLabel)
        assertEquals(SettingsSectionId.ABOUT, sections.sectionOfKey(SettingsKey.ONBOARDING_REPLAY)?.id)

        // id 是外壳分发的凭据：撞了就会点这条跑那条
        val actionIds = sections.allItems()
            .mapNotNull { it.control as? SettingControl.Action }
            .map { it.actionId }
        assertEquals("动作 id 不许重复", actionIds.size, actionIds.toSet().size)
    }

    @Test
    fun toolsSummaryCountsEveryToggleRowInsteadOfAHandWrittenNumber() {
        // 真机抓到的缺陷：加了第 5 个开关后根页仍显示 "2/4 active"，因为分母是手写的 4 个字段。
        val sections = buildSettingsSections(values())
        val toggles = sections.first { it.id == SettingsSectionId.TOOLS }
            .items
            .mapNotNull { it.control as? SettingControl.Toggle }
        assertTrue("工具分区至少要有 5 个开关，实际 " + toggles.size, toggles.size >= 5)
        assertEquals(
            "分母必须等于真实开关行数",
            toggles.count { it.on }.toString() + "/" + toggles.size + " active",
            toolsToggleSummary(sections),
        )
    }

    @Test
    fun toolsSummaryMovesWhenAToggleIsFlipped() {
        val on = toolsToggleSummary(buildSettingsSections(values().copy(toolWebSearch = true)))
        val off = toolsToggleSummary(buildSettingsSections(values().copy(toolWebSearch = false)))
        assertEquals("关掉联网搜索工具后活跃数必须少一", on.substringBefore("/").toInt(), off.substringBefore("/").toInt() + 1)
        assertEquals("分母不该随开关状态变化", on.substringAfter("/"), off.substringAfter("/"))
    }

    @Test
    fun newRowsFollowTheCurrentSnapshotInsteadOfHardcodedValues() {
        val sections = buildSettingsSections(
            values().copy(
                clockFormat = ClockFormat.H12,
                sessionRetentionDays = SessionRetention.DAYS_30.days,
                ttsInterrupt = TtsInterruptMode.RESTART,
                diagExportStatus = "diag-20261211-020638.txt",
            ),
        )
        assertEquals(
            ClockFormat.H12.name,
            (sections.itemOf(SettingsKey.CLOCK_FORMAT)!!.control as SettingControl.Choice).current,
        )
        assertEquals(
            "30",
            (sections.itemOf(SettingsKey.SESSION_RETENTION_DAYS)!!.control as SettingControl.Choice).current,
        )
        assertEquals(
            TtsInterruptMode.RESTART.name,
            (sections.itemOf(SettingsKey.TTS_INTERRUPT)!!.control as SettingControl.Choice).current,
        )
        assertEquals(
            "diag-20261211-020638.txt",
            (sections.itemOf(SettingsKey.DIAG_EXPORT)!!.control as SettingControl.Action).statusLabel,
        )
    }

    @Test
    fun newRowsLiveInTheirSectionsAndSpeakFollowsAutoSpeak() {
        val sections = buildSettingsSections(values())
        assertEquals(SettingsSectionId.APPEARANCE, sections.sectionOfKey(SettingsKey.CLOCK_FORMAT)?.id)
        assertEquals(SettingsSectionId.CONTEXT, sections.sectionOfKey(SettingsKey.SESSION_RETENTION_DAYS)?.id)
        assertEquals(SettingsSectionId.DIAGNOSTICS, sections.sectionOfKey(SettingsKey.DIAG_EXPORT)?.id)
        assertEquals(SettingsSectionId.VOICE, sections.sectionOfKey(SettingsKey.TTS_INTERRUPT)?.id)

        // 与 TTS_RATE / TTS_VOLUME / TTS_QUEUE 同一口径：不开播报时看得见但不可编辑
        assertEquals(true, item(SettingsKey.TTS_INTERRUPT, values(autoSpeak = true)).enabled)
        assertEquals(false, item(SettingsKey.TTS_INTERRUPT, values(autoSpeak = false)).enabled)
        assertNotNull(
            "关播报也不许把这一行藏掉（藏了用户会以为设置项被删了）",
            item(SettingsKey.TTS_INTERRUPT, values(autoSpeak = false)),
        )
    }
}
