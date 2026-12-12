package dev.aigw.core.provider.loomy

import java.security.MessageDigest

/**
 * Loomy 2.0 客户端身份：每个安装实例固定的设备 id。
 *
 * 官方 2.0 客户端在每次模型请求上带 `X-Loomy-Device-ID`（`desktop-<uuid>`，安装时生成一次、
 * 之后不变）。网关没有安装实例，这里按账号派生一个稳定的值：同一账号的每次请求看起来
 * 都是同一台安装，且不把任何设备信息写进账号凭证。
 *
 * 派生算法对齐官方客户端的 `device-id-store.js`（v4 形态 uuid，版本位与变体位按 uuid 规则
 * 从 sha256 摘要里取），参照实现（magpie-community/plugins 的 loomy 插件）同款。
 */
object LoomyIdentity {

    /** 账号 userid → 该账号固定的 `desktop-<uuid>`；userid 为空时返回 null（不发这个头）。 */
    fun deviceIdFor(uid: String): String? {
        val who = uid.trim()
        if (who.isEmpty()) return null
        val h = MessageDigest.getInstance("SHA-256")
            .digest(("loomy-device:$who").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        // 变体位：摘要第 17 个十六进制位取低两位置为 10b，版本位固定 4
        val variant = ((h[16].digitToInt() and 0x3) or 0x8).toString(16)
        return "desktop-${h.substring(0, 8)}-${h.substring(8, 12)}-4${h.substring(13, 16)}" +
            "-$variant${h.substring(17, 20)}-${h.substring(20, 32)}"
    }
}
