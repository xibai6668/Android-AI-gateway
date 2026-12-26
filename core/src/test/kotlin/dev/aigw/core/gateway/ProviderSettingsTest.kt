package dev.aigw.core.gateway

import dev.aigw.core.InMemoryKeyValueStore
import dev.aigw.core.provider.trae.TraeConstants
import dev.aigw.core.provider.trae.TraeProvider
import dev.aigw.core.provider.trae.TraeVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ProviderSettings 的「默认模型」字段已废除：旧存储里残留时读一次就回写清掉。
 */
class ProviderSettingsTest {

    @Test
    fun `旧版 defaultModel 字段读后回写清掉`() {
        val store = InMemoryKeyValueStore()
        store.write(
            "settings/provider/trae.json",
            """{"enabled":false,"defaultModel":"deepseek-v4.1-flash","options":{"region":"cn"}}""",
        )
        val repo = SettingsRepository(store)

        val loaded = repo.loadProvider("trae")
        assertFalse(loaded.enabled, "enabled 要照常读出")
        assertEquals("cn", loaded.options["region"], "options 要照常读出")
        assertEquals("""{"enabled":false,"options":{"region":"cn"}}""", store.read("settings/provider/trae.json"))
        assertFalse(store.read("settings/provider/trae.json")!!.contains("defaultModel"))
    }

    @Test
    fun `没有旧字段时读不会改写存储`() {
        val store = InMemoryKeyValueStore()
        val raw = """{"enabled":true,"options":{"ideVersion":"0.1.52"}}"""
        store.write("settings/provider/trae.json", raw)

        val loaded = SettingsRepository(store).loadProvider("trae")
        assertTrue(loaded.enabled)
        assertEquals(raw, store.read("settings/provider/trae.json"), "干净数据不该被回写")
    }

    @Test
    fun `Trae 空模型回落固定默认而不是供应商设置`() {
        val provider = TraeProvider(store = InMemoryKeyValueStore(), version = { TraeVersion() })
        assertEquals(TraeConstants.DEFAULT_CONFIG_NAME, provider.resolveModel(""))
        assertEquals(TraeConstants.DEFAULT_CONFIG_NAME, provider.resolveModel("auto"))
        assertEquals(TraeConstants.DEFAULT_CONFIG_NAME, TraeConstants.DEFAULT_CONFIG_NAME)
    }
}
