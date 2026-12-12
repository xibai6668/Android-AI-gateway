package dev.aigw.core.provider.loomy

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 模型目录在「没有账号」时的行为。
 *
 * 登录前本就不该有模型，这是正常状态：返回空列表即可，不能当成失败报错
 * （否则模型页会顶一条红色「没有可用账号，无法拉取模型列表」吓人）。
 */
class LoomyModelCatalogTest {

    @Test
    fun `没有账号时返回空列表且不算失败`() {
        val catalog = LoomyModelCatalog()
        val models = catalog.models(null)
        assertTrue(models.isEmpty(), "无账号不该列出模型，实际=${models.map { it.id }}")
        assertFalse(catalog.fromFallback, "无账号是正常状态，不是回退")
        assertEquals("", catalog.lastError, "无账号不该报错")
    }

    @Test
    fun `空 session 与 null 行为一致`() {
        val catalog = LoomyModelCatalog()
        assertTrue(catalog.models("").isEmpty())
        assertFalse(catalog.fromFallback)
        assertEquals("", catalog.lastError)
    }

    /** 用本地假上游返回一份 Loomy 2.0 扁平目录，核对解析与过滤。 */
    private fun withCatalog(body: String, block: (LoomyModelCatalog) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext(LoomyConstants.PATH_MODELS) { exchange ->
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block(LoomyModelCatalog(apiBase = "http://127.0.0.1:${server.address.port}"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `新版扁平目录：能力位从 input_modalities 采集，视频模型被过滤`() {
        val body = """{"code":"000000","data":[
            {"id":"spark-x2.6","type":"chat","input_modalities":["text"],"output_modalities":["text"],"context_length":1048576,"max_output_tokens":65536},
            {"id":"audio-model","type":"chat","input_modalities":["text","audio"],"output_modalities":["text"],"context_length":1048576,"max_output_tokens":65536},
            {"id":"img-model","type":"chat","input_modalities":["text","image"],"output_modalities":["text"],"context_length":1048576,"max_output_tokens":65536},
            {"id":"seedance-2-0","type":"chat","input_modalities":["text"],"output_modalities":["video"],"context_length":1048576,"max_output_tokens":65536},
            {"id":"legacy-row","capabilities":{"function_calling":true},"modalities":{"input":["text","image"]},"context_length":262144,"max_output_tokens":16384}
        ]}"""
        withCatalog(body) { catalog ->
            val models = catalog.models("session")
            assertEquals(listOf("spark-x2.6", "audio-model", "img-model", "legacy-row"), models.map { it.id },
                "输出不含 text 的行（seedance 视频模型）必须跳过，实际=${models.map { it.id }}")
            val spark = models.single { it.id == "spark-x2.6" }
            assertEquals(1048576L, spark.contextLength)
            assertEquals(65536L, spark.outputLength)
            val audio = models.single { it.id == "audio-model" }
            assertTrue(audio.audio, "扁平 input_modalities 里的 audio 要采集，转写端点靠它路由")
            val img = models.single { it.id == "img-model" }
            assertTrue(img.attachment)
            val legacy = models.single { it.id == "legacy-row" }
            assertTrue(legacy.toolCall, "旧的 capabilities 形态仍要识别")
            assertTrue(legacy.attachment, "旧的 modalities.input 形态仍要识别")
            assertFalse(catalog.fromFallback)
        }
    }

    @Test
    fun `目录里没有音频模型时不谎报音频能力`() {
        val body = """{"code":"000000","data":[
            {"id":"spark-x2.6","type":"chat","input_modalities":["text"],"output_modalities":["text"],"context_length":1048576,"max_output_tokens":65536}
        ]}"""
        withCatalog(body) { catalog ->
            val models = catalog.models("session")
            assertTrue(models.none { it.audio }, "未声明 audio 就是 false，不能编造能力")
        }
    }
}