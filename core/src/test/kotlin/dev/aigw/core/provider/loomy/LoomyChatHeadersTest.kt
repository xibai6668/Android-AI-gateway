package dev.aigw.core.provider.loomy

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 对话请求头的形状回归。
 *
 * `chatid`/`msgid` 是上游**可选的计费归因头**（官方逆向文档：Optional attribution headers,
 * used for points bookkeeping server-side），不是前缀缓存的分桶键。官方客户端每个请求
 * 都发新的 chatid，参照实现（loomy2api）则完全不发这两个头。
 *
 * 曾经把 chatid 改成「同会话稳定」，随后出现偶发 HTTP 409——稳定的 chatid 配每请求换新的
 * msgid 会被上游当成同一对话内的重放/并发。这里锁住「两个 id 每请求都唯一」。
 *
 * Loomy 2.0（2026-12-03）起上游要求请求表明客户端身份（`X-Loomy-Client` 等）与
 * `charset=utf-8`，缺了对话不再回复/中文乱码，这两组头也一并锁住。
 */
class LoomyChatHeadersTest {

    /** 打一轮真实 HTTP 到本地假上游，回收每请求的已知请求头（com.sun 的 Headers 会规范化头名大小写，故按名取值而非遍历原始 map）。 */
    private fun capture(account: LoomyAccount, bodies: List<String>): List<Map<String, String>> {
        val captured = ConcurrentLinkedQueue<Map<String, String>>()
        val known = listOf(
            "Content-Type",
            LoomyConstants.CLIENT_ID_HEADER,
            LoomyConstants.KERNEL_HEADER,
            LoomyConstants.DEVICE_ID_HEADER,
            LoomyConstants.TRACEPARENT_HEADER,
            LoomyConstants.INVOKE_ORIGIN_HEADER,
            LoomyConstants.CHAT_ID_HEADER,
            LoomyConstants.MESSAGE_ID_HEADER,
            LoomyConstants.TURN_ID_HEADER,
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext(LoomyConstants.PATH_CHAT_COMPLETIONS) { exchange ->
            captured.add(buildMap { for (name in known) exchange.requestHeaders.getFirst(name)?.let { put(name, it) } })
            val bytes = "data: [DONE]\n\n".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = LoomyChatClient(apiBase = "http://127.0.0.1:${server.address.port}")
            for (body in bodies) client.openStream(account, body).close()
        } finally {
            server.stop(0)
        }
        return captured.toList()
    }

    private fun account() = LoomyAccount(uid = "u1", phone = "__AIGW_359ea74a__", session = "s")

    @Test
    fun `同一会话的两轮请求 chatid 也必须各不相同`() {
        val first = """{"model":"m","messages":[{"role":"system","content":"你是助手"},{"role":"user","content":"第一条"}]}"""
        val second = """{"model":"m","messages":[{"role":"system","content":"你是助手"},{"role":"user","content":"第一条"},""" +
            """{"role":"assistant","content":"回复"},{"role":"user","content":"第二条"}]}"""
        val hops = capture(account(), listOf(first, second))
        assertEquals(2, hops.size)
        assertNotEquals(
            hops[0][LoomyConstants.CHAT_ID_HEADER],
            hops[1][LoomyConstants.CHAT_ID_HEADER],
            "chatid 复用同值会被上游当成同一对话的重复请求（实测偶发 HTTP 409）",
        )
        assertNotEquals(hops[0][LoomyConstants.MESSAGE_ID_HEADER], hops[1][LoomyConstants.MESSAGE_ID_HEADER], "msgid 每请求唯一")
    }

    @Test
    fun `chatid 与 msgid 形状与官方客户端一致`() {
        val hops = capture(account(), listOf("""{"messages":[{"role":"user","content":"A"}]}"""))
        val headers = hops.single()
        val uuid = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
        assertEquals(true, Regex("^chat-$uuid$").matches(headers[LoomyConstants.CHAT_ID_HEADER].orEmpty()),
            "实际：${headers[LoomyConstants.CHAT_ID_HEADER]}")
        assertEquals(true, Regex("^msg-$uuid$").matches(headers[LoomyConstants.MESSAGE_ID_HEADER].orEmpty()),
            "实际：${headers[LoomyConstants.MESSAGE_ID_HEADER]}")
    }

    @Test
    fun `Loomy 新版身份头齐全且设备 ID 每账号固定`() {
        val hops = capture(account(), listOf("{}", "{}"))
        assertEquals(2, hops.size)
        for (headers in hops) {
            assertEquals(LoomyConstants.CLIENT_ID_VALUE, headers[LoomyConstants.CLIENT_ID_HEADER],
                "Loomy 2.0 起上游按 X-Loomy-Client 判定客户端身份，缺了对话不回复")
            assertEquals(LoomyConstants.KERNEL_VALUE, headers[LoomyConstants.KERNEL_HEADER])
            // turnid 与 msgid 同值（官方 2.0 客户端在可用时两者同值）
            assertEquals(headers[LoomyConstants.MESSAGE_ID_HEADER], headers[LoomyConstants.TURN_ID_HEADER])
            assertTrue(
                headers["Content-Type"]?.contains("charset=utf-8") == true,
                "Content-Type 必须带 charset=utf-8，否则上游按 GBK 解码中文 body（实际：${headers["Content-Type"]}）",
            )
        }
        assertEquals(
            hops[0][LoomyConstants.DEVICE_ID_HEADER],
            hops[1][LoomyConstants.DEVICE_ID_HEADER],
            "设备 ID 按账号派生，同一账号每次请求必须同值",
        )
        assertEquals(true, Regex("^desktop-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
            .matches(hops[0][LoomyConstants.DEVICE_ID_HEADER].orEmpty()), "实际：${hops[0][LoomyConstants.DEVICE_ID_HEADER]}")
    }

    @Test
    fun `无 userid 的账号不发设备 ID 头`() {
        val hops = capture(LoomyAccount(uid = "", phone = "__AIGW_359ea74a__", session = "s"), listOf("{}"))
        assertNull(hops.single()[LoomyConstants.DEVICE_ID_HEADER])
    }
}
