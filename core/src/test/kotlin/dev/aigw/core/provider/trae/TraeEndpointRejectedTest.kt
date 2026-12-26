package dev.aigw.core.provider.trae

import dev.aigw.core.InMemoryKeyValueStore
import dev.aigw.core.failover.BreakerState
import dev.aigw.core.failover.ClassifiedError
import dev.aigw.core.failover.FailoverDecision
import dev.aigw.core.gateway.GatewayEngine
import dev.aigw.core.gateway.GatewayErrorMapping
import dev.aigw.core.gateway.GatewayHttpServer
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.UpstreamError
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 端点级拒绝（403 + `access_rejected`）的分类与快速失败行为。
 *
 * 上游从 2026-12-21 起对 Trae 明文端点 `llm_utils_chat` 做端点级拒绝：
 * HTTP 403 JSON `{"code":4011,"message":"access_rejected [U002]"}`。
 * 它同样带 4011，落到 4011 分支会被误判成限流（冷却账号、换号重试），而 403 又会被
 * `FailoverDecision` 当成鉴权失效去换供应商——两者都是错的：换号换设备重登都无效。
 */
class TraeEndpointRejectedTest {

    private val u002 = """{"code":4011,"message":"access_rejected [U002]"}"""

    // ---------------------------------------------------------------- 判据矩阵

    @Test
    fun `403 且 message 含 access_rejected 判为端点拒绝`() {
        assertTrue(TraeErrors.isEndpointRejected(403, u002))
        assertTrue(TraeErrors.isEndpointRejected(403, """{"code":4011,"message":"access_rejected [U001]"}"""))
        // 忽略大小写、不硬编码 [U002] 后缀
        assertTrue(TraeErrors.isEndpointRejected(403, """{"message":"ACCESS_REJECTED"}"""))
        assertTrue(TraeErrors.isEndpointRejected(403, """{"message":"access_rejected [U999] extra"}"""))
    }

    @Test
    fun `msg 与 error_message 兜底，空 message 不挡后面的键`() {
        assertTrue(TraeErrors.isEndpointRejected(403, """{"code":4011,"msg":"access_rejected [U002]"}"""))
        assertTrue(TraeErrors.isEndpointRejected(403, """{"message":"","msg":"access_rejected"}"""))
        assertTrue(
            TraeErrors.isEndpointRejected(403, """{"code":4011,"error":{"message":"access_rejected [U002]"}}"""),
            "error.message 嵌套也要认",
        )
    }

    @Test
    fun `裸 4011 或非 403 状态不判为端点拒绝`() {
        assertFalse(TraeErrors.isEndpointRejected(403, """{"code":4011}"""), "裸 code 不够：必须带 access_rejected 文案")
        assertEquals(TraeErrorKind.SOFT_RATE, TraeErrors.fromStatus(403, """{"code":4011}"""))
        assertFalse(TraeErrors.isEndpointRejected(200, u002))
        assertFalse(TraeErrors.isEndpointRejected(400, u002))
        assertFalse(TraeErrors.isEndpointRejected(401, u002))
        assertFalse(TraeErrors.isEndpointRejected(429, u002))
        assertFalse(TraeErrors.isEndpointRejected(500, u002))
        assertFalse(TraeErrors.isEndpointRejected(403, ""))
    }

    @Test
    fun `HTML、WAF 页与 invalid token 不判为端点拒绝`() {
        assertFalse(TraeErrors.isEndpointRejected(403, "<html><body>403 access_rejected</body></html>"))
        assertFalse(TraeErrors.isEndpointRejected(403, """{"code":403,"message":"invalid token"}"""))
        assertFalse(TraeErrors.isEndpointRejected(403, """{"message":"access rejected"}"""), "缺下划线不算")
        assertFalse(TraeErrors.isEndpointRejected(403, """{"message":"some other reason"}"""))
    }

    // ---------------------------------------------------------------- 分类与文案

    @Test
    fun `fromStatus 优先判端点拒绝而不是 4011 限流`() {
        assertEquals(TraeErrorKind.ENDPOINT_REJECTED, TraeErrors.fromStatus(403, u002))
        // 同一文案但状态不是 403 时仍按原分类走
        assertEquals(TraeErrorKind.SOFT_RATE, TraeErrors.fromStatus(429, u002))
    }

    @Test
    fun `流内 4011 access_rejected 也判端点拒绝且对客文案不写成限流`() {
        val error = SoloStreamError(4011L, "access_rejected [U002]")
        assertEquals(TraeErrorKind.ENDPOINT_REJECTED, error.kind)
        assertEquals(TraeErrors.ENDPOINT_REJECTED_MESSAGE, error.userMessage())
        assertFalse(error.userMessage().contains("限流"), "不应仍写成上游限流")
        // 裸 4011 没有 access_rejected 时仍是限流，避免误伤真实限流
        val rate = SoloStreamError(4011L, "too many requests")
        assertEquals(TraeErrorKind.SOFT_RATE, rate.kind)
        assertEquals("too many requests", rate.userMessage())
    }

    @Test
    fun `classify 得到 ENDPOINT_REJECTED 且文案不含限流或额度字样`() {
        val provider = TraeProvider(
            store = InMemoryKeyValueStore(),
            version = { TraeVersion() },
            defaultModel = { "glm-5.2" },
        )
        val error = provider.classify(403, u002)
        assertEquals(ErrorKind.ENDPOINT_REJECTED, error.kind)
        assertEquals(4011L, error.code)
        for (word in listOf("限流", "额度", "频繁")) {
            assertFalse(error.message.contains(word), "文案不应写成 $word：${error.message}")
        }
        assertTrue(error.message.contains("端点"), "应说明是端点/通道被拒：${error.message}")

        val exception = TraeHttpException(403, TraeErrorKind.ENDPOINT_REJECTED, u002, 4011L)
        assertEquals(error.message, exception.message)
    }

    @Test
    fun `错误决策与网关映射对端点拒绝是快速失败`() {
        assertEquals(
            FailoverDecision.ABORT_IMMEDIATELY,
            ClassifiedError(403, "ENDPOINT_REJECTED", "rejected").decide(),
        )
        val mapped = GatewayErrorMapping.map(listOf(ErrorKind.ENDPOINT_REJECTED), attemptedUpstream = true)
        assertEquals(502, mapped.status)
        assertEquals("upstream_endpoint_rejected", mapped.code)
        assertTrue(mapped.headline.contains("不是账号问题"), mapped.headline)
    }

    // ---------------------------------------------------------------- 网关快速失败

    /** 桩：按 Trae 的错误分类逻辑工作，openChat 恒定返回 403 access_rejected。 */
    private class RejectedProvider : Provider {
        var calls = 0
        override val id = "rej"
        override val displayName = "端点拒绝桩"
        override val authKind = AuthKind.NONE
        override fun listModels(account: ProviderAccount?) =
            ProviderModelCatalogView(listOf(ProviderModel("m", "m")), false, "")
        override fun resolveModel(requested: String) = requested
        override fun classify(status: Int, body: String): UpstreamError {
            val kind = TraeErrors.fromStatus(status, body)
            val e = TraeHttpException(status, kind, body, TraeErrors.extractCode(body))
            return UpstreamError(kind.toErrorKind(), e.message ?: "上游错误", e.upstreamCode)
        }
        override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
            calls++
            return FailedChatCall(403, """{"code":4011,"message":"access_rejected [U002]"}""")
        }
    }

    private fun post(port: Int): Pair<Int, String> {
        val conn = URL("http://127.0.0.1:$port/v1/chat/completions").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.write(
            """{"model":"rej/m","messages":[{"role":"user","content":"hi"}]}""".toByteArray(Charsets.UTF_8),
        )
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        return code to text
    }

    @Test
    fun `403 access_rejected 快速失败：不冷却、不计熔断、不换号`() {
        val engine = GatewayEngine(InMemoryKeyValueStore())
        val provider = RejectedProvider()
        engine.registry.register(provider)
        engine.pool.upsert(ProviderAccount(provider.id, "u1", "账号1", "{}"))
        engine.pool.upsert(ProviderAccount(provider.id, "u2", "账号2", "{}"))

        val server = GatewayHttpServer(engine, "127.0.0.1", 0)
        server.start(0, true)
        try {
            val (code, body) = post(server.listeningPort)
            assertEquals(502, code, "应映射为 502，实际：$body")
            assertTrue(body.contains("upstream_endpoint_rejected"), body)
            assertEquals(1, provider.calls, "不得换号重试（只应打一次上游）")
            assertFalse(engine.pool.isCooling(provider.id, "u1"), "端点拒绝不得冷却账号")
            assertEquals(
                BreakerState.CLOSED,
                engine.circuitBreakerOf(provider.id).currentState(),
                "端点拒绝不代表供应商故障，不得计入熔断",
            )
            // 账号仍可用：下一次请求继续选中同一账号，仍快速失败（没有被冷却挡掉）
            val (code2, _) = post(server.listeningPort)
            assertEquals(502, code2)
            assertEquals(2, provider.calls, "账号未冷却，第二次请求仍应真实打到上游")
        } finally {
            server.stop()
        }
    }
}
