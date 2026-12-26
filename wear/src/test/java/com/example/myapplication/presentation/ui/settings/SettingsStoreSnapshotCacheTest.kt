package com.example.myapplication.presentation.ui.settings

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ModelConfig
import com.example.myapplication.agent.ModelConfigBook
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.SettingsChangeBus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN")
class SettingsStoreSnapshotCacheTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Before
    @After
    fun reset() {
        AgentPreferences(context).resetAll()
        RuntimeDependencies.from(context).memory.clearLongTermMemory()
    }

    @Test
    fun repeatedApplyNumberReusesDecodedModelConfigAndMemoryCount() {
        val prefs = AgentPreferences(context)
        prefs.modelName = "gpt-4o"
        prefs.modelConfigsJson = ModelConfigCodec.encode(
            ModelConfigBook(listOf(ModelConfig(id = "gpt-4o", displayName = "GPT-4o")))
        )
        val store = SettingsStore(context)
        store.addMemoryEntry("喜欢简短回答")

        val initial = store.uiSnapshot()
        assertEquals(1, store.modelConfigDecodeCount)
        assertEquals(1, store.memoryCountReadCount)
        assertEquals(1, initial.memoryEntryCount)

        for (step in 1..5) {
            val nextTemp = 0.2f + step * 0.1f
            store.applyNumber(SettingsKey.TEMPERATURE, nextTemp)
            val snap = store.uiSnapshot()
            assertEquals(nextTemp, snap.temperature, 0.001f)
            assertEquals(1, snap.memoryEntryCount)
            assertEquals("GPT-4o", snap.modelAliases["gpt-4o"])
        }
        assertEquals("连续数值调节不应重复解码模型配置", 1, store.modelConfigDecodeCount)
        assertEquals("连续数值调节不应重复读取记忆条目", 1, store.memoryCountReadCount)
    }

    @Test
    fun externalMutationsBusBumpAndFullSnapshotInvalidateCache() {
        val prefs = AgentPreferences(context)
        prefs.modelName = "model-a"
        prefs.modelConfigsJson = ModelConfigCodec.encode(
            ModelConfigBook(listOf(ModelConfig(id = "model-a", displayName = "Alpha")))
        )
        val store = SettingsStore(context)
        val first = store.uiSnapshot()
        assertEquals("Alpha", first.modelAliases["model-a"])
        assertEquals(1, store.modelConfigDecodeCount)
        assertEquals(1, store.memoryCountReadCount)

        // 外部直接修改模型配置 JSON，未触发总线也必须立即失效模型缓存
        prefs.modelConfigsJson = ModelConfigCodec.encode(
            ModelConfigBook(listOf(ModelConfig(id = "model-a", displayName = "Beta")))
        )
        val afterModelEdit = store.uiSnapshot()
        assertEquals("Beta", afterModelEdit.modelAliases["model-a"])
        assertEquals(2, store.modelConfigDecodeCount)
        assertEquals(1, store.memoryCountReadCount)

        // 外部总线递增应使易变快照缓存失效
        SettingsChangeBus.bump()
        store.uiSnapshot()
        assertEquals(2, store.modelConfigDecodeCount)
        assertEquals(2, store.memoryCountReadCount)

        // 切换模型应使模型配置缓存重新计算
        store.applyChoice(SettingsKey.MODEL, "model-b")
        store.uiSnapshot()
        assertEquals(3, store.modelConfigDecodeCount)
        assertEquals(3, store.memoryCountReadCount)

        // 绕过 SettingsStore 直接写记忆时，完整 snapshot() 必须强制读取最新记忆数量
        RuntimeDependencies.from(context).memory.addEntry("外部新增记忆")
        val fresh = store.snapshot()
        assertEquals(1, fresh.memoryEntryCount)
        assertEquals(4, store.memoryCountReadCount)
    }
}
