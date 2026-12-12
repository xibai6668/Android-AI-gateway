package dev.aigw.core.provider.loomy

/**
 * 对话客户端。
 *
 * 上游 `/api/v1/chat/completions` **本身就是 OpenAI 兼容协议**（官方客户端的
 * `@ai-sdk/openai-compatible` provider 直连它），所以网关这一层只做：
 * 换账号 → 补认证/追踪头 → 转发 → 原样回传 SSE。
 *
 * 认证走裸 `token` 头（session），同时按官方客户端再带一个 `Authorization: Bearer`。
 *
 * ⚠️ Loomy 2.0（2026-12-03 上线）起，上游裁决层要求模型请求表明客户端身份：缺
 * `X-Loomy-Client`/`X-Loomy-Kernel`/`X-Loomy-Device-ID` 的 chat 请求不再得到回复。
 * 这些头按官方 2.0 客户端的形态补全（参照实现 magpie-community/plugins 的 loomy 插件，
 * 见 THIRD-PARTY-NOTICES.md）。`Content-Type` 必须带 `charset=utf-8`：上游对无 charset
 * 的 body 按 GBK 解码，中文内容会乱码。
 */
class LoomyChatClient(
    private val apiBase: String = LoomyConstants.API_BASE,
) {

    /** 发起一次流式对话，返回尚未读取的连接。 */
    fun openStream(account: LoomyAccount, body: String): LoomyStreamCall {
        val msgId = "msg-${LoomyTrace.newUuid()}"
        val headers = buildMap {
            put("Accept", "application/json")
            put("Content-Type", LoomyConstants.JSON_CHARSET_CONTENT_TYPE)
            put("Authorization", "Bearer ${account.session}")
            put(LoomyConstants.TOKEN_HEADER, account.session)
            put(LoomyConstants.TRACEPARENT_HEADER, LoomyTrace.newTraceparent())
            // Loomy 2.0 客户端身份（上游请求指纹的固定契约）
            put(LoomyConstants.CLIENT_ID_HEADER, LoomyConstants.CLIENT_ID_VALUE)
            put(LoomyConstants.KERNEL_HEADER, LoomyConstants.KERNEL_VALUE)
            LoomyIdentity.deviceIdFor(account.uid)?.let {
                put(LoomyConstants.DEVICE_ID_HEADER, it)
            }
            // 官方客户端会带这些归因/追踪头（用客户端自带的调试反代导出真实请求得到）：
            // `invokeorigin` 区分用户主动/后台子调用，`chatid`/`msgid` 用于服务端会话归因，
            // `turnid` 是 2.0 客户端新增的轮次 id（与 msgid 同值）。
            put(LoomyConstants.INVOKE_ORIGIN_HEADER, "user")
            // `chatid`/`msgid` 是**可选的计费归因头**（官方逆向文档：Optional attribution headers,
            // used for points bookkeeping server-side），不是前缀缓存的分桶键。
            // 2.11.0 曾把 chatid 改成「同会话稳定」，随后出现偶发 HTTP 409：
            // 稳定的 chatid + 每请求换新的 msgid 会被上游当成同一个对话里的并发/重放，
            // 而官方客户端每个请求的 chatid 都是新的。这里恢复「每请求唯一」。
            put(LoomyConstants.CHAT_ID_HEADER, "chat-${LoomyTrace.newUuid()}")
            put(LoomyConstants.MESSAGE_ID_HEADER, msgId)
            put(LoomyConstants.TURN_ID_HEADER, msgId)
        }
        return openStreamCall("$apiBase${LoomyConstants.PATH_CHAT_COMPLETIONS}", headers, body)
    }
}
