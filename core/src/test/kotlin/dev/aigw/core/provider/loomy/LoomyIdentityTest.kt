package dev.aigw.core.provider.loomy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 设备 ID 派生的算法回归。
 *
 * 值必须与官方客户端 `device-id-store.js` 的形态、以及参照实现
 * （magpie-community/plugins 的 loomy 插件）逐位一致：同一账号每次请求
 * 都以同一台「安装」出现，换账号则不同。
 */
class LoomyIdentityTest {

    @Test
    fun `设备 ID 从 userid 派生且与参照实现逐位一致`() {
        // sha256("loomy-device:u1") 按参照实现的 uuid 排版（版本位 4、变体位取摘要第 17 位低两位）
        assertEquals("desktop-dd4ce756-7c74-4559-8446-2c1c9d8e710d", LoomyIdentity.deviceIdFor("u1"))
    }

    @Test
    fun `不同账号的设备 ID 不同且同账号稳定`() {
        val a = LoomyIdentity.deviceIdFor("user-a")!!
        val b = LoomyIdentity.deviceIdFor("user-b")!!
        assertEquals(a, LoomyIdentity.deviceIdFor("user-a"))
        assertEquals(true, a != b)
    }

    @Test
    fun `userid 为空时不派生设备 ID`() {
        assertNull(LoomyIdentity.deviceIdFor(""))
        assertNull(LoomyIdentity.deviceIdFor("   "))
    }
}
