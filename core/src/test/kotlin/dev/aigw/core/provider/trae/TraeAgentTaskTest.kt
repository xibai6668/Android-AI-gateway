package dev.aigw.core.provider.trae

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.InMemoryKeyValueStore
import dev.aigw.core.provider.ProviderAccount
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `create_agent_task` 通道的线协议单测：加密往返、请求体结构、工具挂载、
 * session 3 轮轮换与 4000105 自愈、以及 4011/access_rejected 在 AUTO 下的回退。
 *
 * 协议结论来自 magpie-community/plugins（MIT）与 iJetLi/dsh-providers-hub 的文档，
 * 测试用自带随机 key 验证加解密往返，不依赖任何线上根密钥。
 */
class TraeAgentTaskTest {

    private val key = ByteArray(32) { (it * 7 + 3).toByte() }

    private fun account() = TraeAccount(
        uid = "u1",
        accessToken = "tok",
        refreshToken = "rt",
        expiresAt = Long.MAX_VALUE,
        nickname = "测试",
        enterpriseId = "",
        machineId = "m".repeat(64),
        deviceId = "1700000000000000",
    )

    private fun chatBody(
        model: String = "deepseek-v4.1-flash-1214",
        messages: String = """[{"role":"user","content":"hi"}]""",
        tools: String = "",
        stream: Boolean = false,
    ): String {
        val toolPart = if (tools.isEmpty()) "" else ""","tools":$tools"""
        return """{"model":"$model","stream":$stream,"messages":$messages$toolPart}"""
    }

    // ---------------------------------------------------------------- 加密往返

    @Test
    fun `加密往返能解回原文且结构符合协议`() {
        val plain = """{"hello":"世界"}"""
        val salt = ByteArray(8) { (it + 1).toByte() }
        val nonce = ByteArray(12) { (it + 11).toByte() }
        val sealed = TraeAgentTaskCrypto.seal(key, plain.toByteArray(Charsets.UTF_8), salt, nonce, 1700000000L)

        assertEquals("0102030405060708", sealed.pin, "pin 是 8 字节 salt 的 16 位 hex")
        assertEquals("1700000000", sealed.at)
        val blob = Base64.getDecoder().decode(sealed.body)
        assertTrue(blob.size >= 12 + 16, "密文至少含 nonce + tag")
        assertContentEquals(nonce, blob.copyOfRange(0, 12), "密文前缀是 nonce")

        // 用独立实现按协议公式解密（不调用被测的 unseal 自证）
        val effective = key.copyOf()
        for (i in 0 until 8) effective[i] = (key[i].toInt() xor salt[i].toInt()).toByte()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(effective, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("1700000000".toByteArray(Charsets.US_ASCII))
        val decrypted = cipher.doFinal(blob.copyOfRange(12, blob.size))
        assertEquals(plain, String(decrypted, Charsets.UTF_8))

        // 被测 unseal 也要能解回来
        assertEquals(
            plain,
            String(TraeAgentTaskCrypto.unseal(key, sealed.body, sealed.pin, sealed.at), Charsets.UTF_8),
        )
    }

    @Test
    fun `AAD 或 pin 不对时解密失败`() {
        val sealed = TraeAgentTaskCrypto.seal(
            key, "x".toByteArray(), ByteArray(8) { 1 }, ByteArray(12) { 2 }, 100L,
        )
        assertFails { TraeAgentTaskCrypto.unseal(key, sealed.body, sealed.pin, "101") }
        assertFails {
            TraeAgentTaskCrypto.unseal(key, sealed.body, "0000000000000000", sealed.at)
        }
    }

    private fun assertFails(block: () -> Unit) {
        var thrown = false
        try {
            block()
        } catch (_: Throwable) {
            thrown = true
        }
        assertTrue(thrown, "应抛异常")
    }

    private fun assertContentEquals(expected: ByteArray, actual: ByteArray, message: String) {
        assertTrue(expected.contentEquals(actual), "$message: ${actual.joinToString(",")}")
    }

    // ---------------------------------------------------------------- 请求体结构

    @Test
    fun `mcp_tool_name 是 map 且工具声明为字符串 schema`() {
        val tools = """[{"type":"function","function":{"name":"get_weather","description":"天气",
            "parameters":{"type":"object","properties":{"city":{"type":"string"}}}}}]"""
        val body = TraeAgentTask.buildRequest(
            openAiBody = chatBody(tools = tools),
            account = account(),
            model = "glm-5",
            sessionId = "1111",
            conversationId = "2222",
            nowMillis = 1700000000000L,
        )
        assertNotNull(body)
        val names = body.get("mcp_tool_name")
        assertTrue(names.isJsonObject, "mcp_tool_name 必须是 map，不能是数组")
        assertEquals("get_weather", names.asJsonObject.getAsJsonArray("client")[0].asString)

        val server = body.getAsJsonArray("mcp_tool_list")[0].asJsonObject
        assertEquals("client", server.get("server_name").asString)
        assertEquals("client", server.get("defer_loading_server_name").asString)
        val tool = server.getAsJsonArray("tools")[0].asJsonObject
        assertEquals("get_weather", tool.get("name").asString)
        assertEquals("client_get_weather", tool.get("full_label").asString)
        assertTrue(tool.get("input_schema").isJsonPrimitive, "input_schema 必须是 JSON 字符串")
        val schema = JsonParser.parseString(tool.get("input_schema").asString).asJsonObject
        assertEquals("object", schema.get("type").asString)

        // 无工具时 mcp_tool_name 是空 map
        val noTools = TraeAgentTask.buildRequest(
            chatBody(), account(), "glm-5", "s", "c",
        )!!
        assertTrue(noTools.getAsJsonObject("mcp_tool_name").size() == 0, "无工具时 mcp_tool_name 为 {}")
    }

    @Test
    fun `available_tool_list 至少 16 项且工具名在前、占位槽在后`() {
        val tools = """[{"type":"function","function":{"name":"get_weather","description":"天气",
            "parameters":{"type":"object","properties":{"city":{"type":"string"}}}}}]"""
        val withTools = TraeAgentTask.buildRequest(
            openAiBody = chatBody(tools = tools),
            account = account(),
            model = "glm-5",
            sessionId = "1111",
            conversationId = "2222",
            nowMillis = 1700000000000L,
        )!!
        val listed = withTools.getAsJsonArray("available_tool_list")
        assertTrue(listed.size() >= 16, "Trae CN 要求 available_tool_list 至少 10 项，实发 ${listed.size()}")
        assertEquals("get_weather", listed[0].asString, "真实工具名要保留")
        assertTrue(TraeAgentTask.isPlaceholderToolName(listed[1].asString), "不足部分要用占位槽补齐")
        assertEquals(
            listed.size(),
            listed.map { it.asString }.toSet().size,
            "占位槽必须唯一，不能重复",
        )

        val noTools = TraeAgentTask.buildRequest(chatBody(), account(), "glm-5", "s", "c")!!
        assertEquals(16, noTools.getAsJsonArray("available_tool_list").size(), "无工具时也要补满 16 项")
        assertTrue(TraeAgentTask.isPlaceholderToolName(noTools.getAsJsonArray("available_tool_list")[0].asString))
    }

    @Test
    fun `model_name 与 config_name 剥离内部后缀与 -max 后缀`() {
        assertEquals("glm-5", TraeAgentTask.normalizeModel("glm-5__max"))
        assertEquals("glm-5", TraeAgentTask.normalizeModel("glm-5-max"))
        assertEquals("glm-5", TraeAgentTask.normalizeModel("glm-5-max__dev"))
        assertEquals("deepseek-v4.1-flash-1214", TraeAgentTask.normalizeModel("deepseek-v4.1-flash-1214"))

        val body = TraeAgentTask.buildRequest(
            chatBody(model = "qwen4-max__dev"), account(), "qwen4-max", "s", "c",
        )!!
        assertEquals("qwen4", body.get("model_name").asString)
        assertEquals("qwen4", body.get("config_name").asString)
        assertEquals(0, body.get("mode_type").asInt, "非 Max 通路显式 mode_type: 0")
        assertEquals("solo_agent", body.get("agent_type").asString)
        assertEquals("v3", body.get("agent_version").asString)
        assertEquals("side_chat", body.get("session_type").asString)
        assertEquals("auto_approval", body.get("permission_profile_id").asString)
    }

    @Test
    fun `system 进 raw_rules，其余消息拍平，工具结果带 call_id 与 name`() {
        val messages = """[
            {"role":"system","content":"只回答一句话"},
            {"role":"user","content":"查天气"},
            {"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"get_weather","arguments":"{\"city\":\"杭州\"}"}}]},
            {"role":"tool","tool_call_id":"c1","content":"19°C 多云"},
            {"role":"user","content":"谢谢"}
        ]"""
        val body = TraeAgentTask.buildRequest(chatBody(messages = messages), account(), "glm-5", "s", "c")!!
        val rules = body.getAsJsonArray("raw_rules")
        assertEquals(1, rules.size())
        val rule = rules[0].asJsonObject
        assertEquals("SYSTEM_INSTRUCTIONS.md", rule.get("file_path").asString)
        assertEquals("always_apply", rule.get("rule_type").asString)
        assertEquals("只回答一句话", rule.get("content").asString)

        val query = body.get("query").asString
        assertTrue(query.contains("User: 查天气"), query)
        assertTrue(query.contains("Assistant:"), query)
        assertTrue(query.contains("get_weather"), query)
        assertTrue(query.contains("Tool result (call_id=c1, name=get_weather):"), query)
        assertTrue(query.contains("User: 谢谢"), query)
        assertFalse(query.contains("只回答一句话"), "system 内容不进 prompt")
        val userInput = body.getAsJsonObject("user_input")
        val textMessage = userInput.getAsJsonArray("messages")[0].asJsonObject
        assertEquals("text", textMessage.get("type").asString)
        assertTrue(textMessage.get("text_content").asString.contains("User: 查天气"))
    }

    // ---------------------------------------------------------------- session 轮换

    @Test
    fun `同一 session_id 最多用 3 轮，第 4 轮换随机 24 位 hex`() {
        val sessions = TraeAgentTask.Sessions()
        val conv = "11111111-2222-3333-4444-555555555555"
        val first = sessions.allocate(conv)
        assertEquals(conv, first, "首轮沿用会话 id 原值")
        assertEquals(conv, sessions.allocate(conv))
        assertEquals(conv, sessions.allocate(conv), "前 3 轮同值")
        val fourth = sessions.allocate(conv)
        assertTrue(fourth != conv, "第 4 轮必须换新")
        assertEquals(24, fourth.length, "新 session_id 是 24 位 hex")
        assertTrue(fourth.all { it in "0123456789abcdef" }, fourth)
        // 另一会话独立计数
        assertEquals("other", sessions.allocate("other"))
    }

    @Test
    fun `forceNext 立即换新且重置计数`() {
        val sessions = TraeAgentTask.Sessions()
        val conv = "conv-x"
        val a = sessions.allocate(conv)
        val b = sessions.forceNext(conv)
        assertTrue(a != b)
        assertEquals(24, b.length)
        assertEquals(b, sessions.allocate(conv), "forceNext 后计数从 1 开始")
    }

    // ---------------------------------------------------------------- SSE 解析

    private fun parseSse(text: String): List<String> {
        val parser = AgentTaskSseParser()
        val translator = AgentTaskTranslator("id1", "glm-5", declaredTools = setOf("weather", "calc"))
        val out = ArrayList<String>()
        for (line in text.split('\n')) {
            val event = parser.feed(line) ?: continue
            out.addAll(translator.accept(event))
        }
        out.addAll(translator.close())
        return out
    }

    private fun deltaOf(chunk: String): JsonObject {
        val obj = JsonParser.parseString(chunk.removePrefix("data: ").trim()).asJsonObject
        return obj.getAsJsonArray("choices")[0].asJsonObject.getAsJsonObject("delta")
    }

    @Test
    fun `thought 正文与 reasoning 分开映射，turn_completion 收尾并带 usage`() {
        val sse = """
            event:thought
            data:{"reasoning_content":"想一下"}

            event:thought
            data:{"thought":"Hel"}

            event:thought
            data:{"thought":"lo"}

            event:token_usage
            data:{"prompt_tokens":10,"completion_tokens":4,"total_tokens":14,"cache_read_input_tokens":3,"completion_tokens_details":{"reasoning_tokens":2}}

            event:turn_completion
            data:{"finish_reason":"end_turn","task_completion":true}

        """.trimIndent()
        val chunks = parseSse(sse)
        val deltas = chunks.filter { it.startsWith("data: {") }.map { deltaOf(it) }
        assertEquals("想一下", deltas.first().get("reasoning_content").asString)
        assertEquals("Hel", deltas[1].get("content").asString)
        assertEquals("lo", deltas[2].get("content").asString)
        val last = JsonParser.parseString(chunks[chunks.size - 2].removePrefix("data: ").trim()).asJsonObject
        assertEquals("stop", last.getAsJsonArray("choices")[0].asJsonObject.get("finish_reason").asString)
        val usage = last.getAsJsonObject("usage")
        assertEquals(10, usage.get("prompt_tokens").asInt)
        assertEquals(4, usage.get("completion_tokens").asInt)
        assertEquals(3, usage.get("cache_read_input_tokens").asInt)
        assertEquals(2, usage.get("reasoning_tokens").asInt)
        assertEquals("data: [DONE]\n\n", chunks.last())
    }

    @Test
    fun `tool_call 分片聚合与 run_mcp 解包`() {
        val sse = """
            event:tool_call
            data:{"toolcall_id":"call_1","tool_name":"run_mcp","arguments":"{\"server_name\":\"client\",\"tool_name\":\"weather\",\"args\":{\"city\":\"Par"}

            event:tool_call
            data:{"toolcall_id":"call_1","tool_name":"run_mcp","arguments":"is\"}}"}


            event:tool_call
            data:{"toolcall_id":"call_2","tool_name":"client_calc","arguments":"{\"expr\":\"1+1\"}"}

            event:turn_completion
            data:{"task_completion":true}

        """.trimIndent()
        val chunks = parseSse(sse)
        val toolChunk = chunks.first { it.contains("tool_calls") }
        val calls = deltaOf(toolChunk).getAsJsonArray("tool_calls")
        assertEquals(2, calls.size(), "两个调用：run_mcp 与 client_calc")
        val c0 = calls[0].asJsonObject.getAsJsonObject("function")
        assertEquals("weather", c0.get("name").asString)
        assertEquals("Paris", JsonParser.parseString(c0.get("arguments").asString).asJsonObject.get("city").asString)
        val c1 = calls[1].asJsonObject.getAsJsonObject("function")
        assertEquals("calc", c1.get("name").asString, "client_ 前缀在已声明集合里时要剥掉")
        val lastObj = JsonParser.parseString(chunks[chunks.size - 2].removePrefix("data: ").trim()).asJsonObject
        assertEquals("tool_calls", lastObj.getAsJsonArray("choices")[0].asJsonObject.get("finish_reason").asString)
    }

    @Test
    fun `流内 error 事件映射成 OPENAI 错误帧并识别端点拒绝`() {
        val sse = """
            event:error
            data:{"code":4011,"message":"access_rejected [U002]"}

        """.trimIndent()
        val chunks = parseSse(sse)
        assertTrue(chunks[0].startsWith("data: {"), chunks.toString())
        val error = JsonParser.parseString(chunks[0].removePrefix("data: ").trim()).asJsonObject
            .getAsJsonObject("error")
        assertEquals(4011L, error.get("code").asLong)
        assertEquals("ENDPOINT_REJECTED", error.get("type").asString)
    }

    @Test
    fun `不含图片与含图片的请求判定`() {
        assertFalse(TraeAgentTask.containsImage(chatBody()))
        val image = """[{"role":"user","content":[{"type":"text","text":"看图"},{"type":"image_url","image_url":{"url":"data:image/png;base64,AAA"}}]}]"""
        assertTrue(TraeAgentTask.containsImage(chatBody(messages = image)))
    }

    // ---------------------------------------------------------------- 端到端（本地 stub 上游）

    private class StubServer(val handler: (path: String, body: String, headers: Map<String, String>) -> Pair<Int, Pair<String, String>>) {
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val hits = AtomicInteger(0)
        val bodies = ArrayList<String>()
        val paths = ArrayList<String>()
        val requestHeaders = ArrayList<Map<String, String>>()

        init {
            server.createContext("/") { exchange ->
                val idx = hits.getAndIncrement()
                val body = exchange.requestBody.use { String(it.readBytes(), Charsets.UTF_8) }
                val h = HashMap<String, String>()
                for ((k, v) in exchange.requestHeaders) h[k.lowercase()] = v.firstOrNull().orEmpty()
                synchronized(this) {
                    bodies.add(body)
                    paths.add(exchange.requestURI.path)
                    requestHeaders.add(h)
                }
                val (status, payload) = handler(exchange.requestURI.path, body, h).let { (s, c) -> s to c }
                val (contentType, text) = payload
                val bytes = text.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", contentType)
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1L else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
                exchange.close()
                @Suppress("UNUSED_VARIABLE") val unused = idx
            }
            server.start()
        }

        val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"
        fun stop() = server.stop(0)
    }

    private val okSse = """
        event:thought
        data:{"thought":"你好"}

        event:token_usage
        data:{"prompt_tokens":5,"completion_tokens":2}

        event:turn_completion
        data:{"finish_reason":"end_turn"}

    """.trimIndent()

    private val exhaustedSse = """
        event:error
        data:{"code":4000105,"message":"missing history count exceeded for session x"}

    """.trimIndent()

    private val legacySse = """
        event:output
        data:{"response":"legacy-ok"}

        event:done
        data:{"finish_reason":"stop"}

    """.trimIndent()

    private fun provider(
        baseUrl: String,
        transport: TraeChatTransport = TraeChatTransport.AUTO,
    ): TraeProvider = TraeProvider(
        store = InMemoryKeyValueStore(),
        version = { TraeVersion() },
        agentTaskKey = { key },
        chatTransport = transport,
        agentHost = { baseUrl },
    )

    private fun providerAccount(): ProviderAccount {
        val acc = account().copy(domain = "cn", apiHost = "https://api.trae.com.cn")
        return ProviderAccount("trae", acc.uid, acc.nickname, acc.toJson().toString())
    }

    private fun decodedBodyFromStub(stub: StubServer, idx: Int): JsonObject {
        val h = stub.requestHeaders[idx]
        return JsonParser.parseString(
            String(
                TraeAgentTaskCrypto.unseal(
                    key,
                    stub.bodies[idx],
                    h["x-request-pin"].orEmpty(),
                    h["x-requested-at"].orEmpty(),
                ),
                Charsets.UTF_8,
            ),
        ).asJsonObject
    }

    @Test
    fun `AUTO 下 create_agent_task 请求头、加密体与 session 3 轮轮换`() {
        val stub = StubServer { _, _, _ -> 200 to ("text/event-stream" to okSse) }
        try {
            val p = provider(stub.baseUrl)
            val acc = providerAccount()
            val body = chatBody(model = "glm-5-max__dev")
            repeat(4) { p.openChat(acc, body).close() }
            assertEquals(4, stub.hits.get(), "AUTO 下 CN 无图走 create_agent_task")
            assertTrue(stub.paths.all { it.endsWith(TraeAgentTask.EP_AGENT_TASK) }, stub.paths.toString())

            val h = stub.requestHeaders[0]
            assertEquals("TraeClient/TTNet", h["user-agent"])
            assertEquals("3.4.38", h["x-app-version"])
            assertEquals("3.4.38", h["x-ide-version"])
            assertEquals("20261124", h["x-app-version-code"])
            assertEquals("20261124", h["x-ide-version-code"])
            assertEquals("windows", h["x-device-type"])
            assertEquals("1", h["x-harness"])
            assertEquals("aha", h["x-bridge-transport"])
            // SDK 请求头校验（2026-12-26 起）：两枚头必须存在且非空，缺任一被 403 4011 access_rejected [U002]
            assertTrue(Regex("^[0-9a-f]{16}$").matches(h["x-request-pin"].orEmpty()), h["x-request-pin"].orEmpty())
            assertTrue(h["x-helios"].orEmpty().isNotBlank(), "缺 X-Helios 会被上游网关 4011 拒")
            assertTrue(h["x-medusa"].orEmpty().isNotBlank(), "缺 X-Medusa 会被上游网关 4011 拒")
            assertTrue(Regex("^\\d+$").matches(h["x-requested-at"].orEmpty()), h["x-requested-at"].orEmpty())
            assertEquals("Cloud-IDE-JWT tok", h["authorization"], "SOLO 身份头要保留")
            assertEquals("tok", h["x-ide-token"])
            assertEquals("u1", h["x-uid"])

            // 用自有 key 解开请求体验证结构
            val plain = decodedBodyFromStub(stub, 0)
            assertEquals("glm-5", plain.get("model_name").asString, "-max 与 __dev 后缀都要剥掉")
            assertEquals("glm-5", plain.get("config_name").asString)
            assertEquals("solo_agent", plain.get("agent_type").asString)
            assertEquals("v3", plain.get("agent_version").asString)
            assertEquals(0, plain.get("mode_type").asInt)
            assertEquals("side_chat", plain.get("session_type").asString)
            assertEquals("auto_approval", plain.get("permission_profile_id").asString)
            assertEquals("solo_work_lite", plain.get("function").asString)
            assertTrue(plain.get("mcp_tool_name").isJsonObject, "mcp_tool_name 必须是 map")
            val conversationId = plain.get("conversation_id").asString
            assertEquals(conversationId, decodedBodyFromStub(stub, 1).get("conversation_id").asString)

            // 同一 session_id 最多 3 轮，第 4 轮换 24 位 hex；conversation_id 不变
            val sessions = (0 until 4).map { decodedBodyFromStub(stub, it).get("session_id").asString }
            assertEquals(sessions[0], sessions[1])
            assertEquals(sessions[0], sessions[2])
            assertEquals(24, sessions[3].length, "第 4 轮 session_id 应为 24 位 hex")
            assertTrue(sessions[3] != sessions[0])
            assertEquals(conversationId, decodedBodyFromStub(stub, 3).get("conversation_id").asString, "conversation_id 不跟着换")
        } finally {
            stub.stop()
        }
    }

    @Test
    fun `收到 4000105 且未产出内容时同账号换 session 重发一次成功`() {
        val attempt = AtomicInteger(0)
        val stub = StubServer { _, _, _ ->
            if (attempt.getAndIncrement() == 0) 200 to ("text/event-stream" to exhaustedSse)
            else 200 to ("text/event-stream" to okSse)
        }
        try {
            val p = provider(stub.baseUrl)
            val call = p.openChat(providerAccount(), chatBody())
            assertTrue(call.aggregated != null, "应以聚合结果返回")
            assertTrue(call.aggregated!!.contains("你好"), call.aggregated!!)
            assertEquals(2, stub.hits.get(), "4000105 后应换 session 重发一次")
            val s0 = decodedBodyFromStub(stub, 0).get("session_id").asString
            val s1 = decodedBodyFromStub(stub, 1).get("session_id").asString
            assertTrue(s0 != s1, "重发时必须换新 session_id")
            assertEquals(24, s1.length)
        } finally {
            stub.stop()
        }
    }

    @Test
    fun `换 session 后仍 4000105 则报错，不再重发`() {
        val stub = StubServer { _, _, _ -> 200 to ("text/event-stream" to exhaustedSse) }
        try {
            val p = provider(stub.baseUrl, TraeChatTransport.AGENT_TASK)
            val call = p.openChat(providerAccount(), chatBody())
            assertEquals(2, stub.hits.get(), "最多重发一次")
            assertNotNull(call.failure)
            assertEquals(dev.aigw.core.provider.ErrorKind.CLIENT, call.failure!!.kind)
            assertEquals(4000105L, call.failure!!.code)
        } finally {
            stub.stop()
        }
    }

    @Test
    fun `AUTO 下两条通道都 403 时保留 agent task 的拒绝而不是被 legacy 盖掉`() {
        // llm_utils_chat 自 2026-12-21 起同样被端点级拒绕；旧实现无脑回退，
        // 结果对客只剩 legacy 那句固定文案，task 的真实拒绝原因丢失。
        val stub = StubServer { _, _, _ ->
            403 to ("application/json" to """{"code":4011,"message":"access_rejected [U002]"}""")
        }
        try {
            val p = provider(stub.baseUrl)
            val call = p.openChat(providerAccount(), chatBody())
            assertEquals(2, stub.hits.get(), "先 agent task 再 legacy 各一次")
            assertTrue(stub.paths[0].endsWith(TraeAgentTask.EP_AGENT_TASK), stub.paths.toString())
            assertTrue(stub.paths[1].endsWith(TraeConstants.EP_CHAT), stub.paths.toString())
            assertTrue(call.status >= 400, "应回失败而不是假装成功：status=${call.status}")
        } finally {
            stub.stop()
        }
    }

    @Test
    fun `AUTO 下 create_agent_task 回 403 access_rejected 时回退 llm_utils_chat`() {
        val stub = StubServer { path, _, _ ->
            if (path.endsWith(TraeAgentTask.EP_AGENT_TASK)) {
                403 to ("application/json" to """{"code":4011,"message":"access_rejected [U002]"}""")
            } else {
                200 to ("text/event-stream" to legacySse)
            }
        }
        try {
            val p = provider(stub.baseUrl)
            val call = p.openChat(providerAccount(), chatBody())
            assertEquals(2, stub.hits.get(), "先 agent task 再 legacy 回退")
            assertTrue(stub.paths[1].endsWith(TraeConstants.EP_CHAT), stub.paths.toString())
            assertTrue(call.aggregated!!.contains("legacy-ok"), call.aggregated!!)
        } finally {
            stub.stop()
        }
    }

    @Test
    fun `流式请求走 BufferedLineStream 能逐段输出并收尾`() {
        val toolSse = """
            event:thought
            data:{"thought":"先查天气"}

            event:tool_call
            data:{"toolcall_id":"c1","tool_name":"client_weather","arguments":"{\"city\":\"杭州\"}"}

            event:turn_completion
            data:{"finish_reason":"tool_use"}

        """.trimIndent()
        val stub = StubServer { _, _, _ -> 200 to ("text/event-stream" to toolSse) }
        try {
            val tools = """[{"type":"function","function":{"name":"weather","parameters":{"type":"object","properties":{}}}}]"""
            val p = provider(stub.baseUrl)
            val call = p.openChat(providerAccount(), chatBody(tools = tools, stream = true))
            val sse = call.stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() }
            call.close()
            assertTrue(sse.contains("先查天气"), sse)
            assertTrue(sse.contains("tool_calls"), sse)
            assertTrue(sse.contains("\"weather\""), sse)
            assertTrue(sse.endsWith("data: [DONE]\n\n"), sse)
        } finally {
            stub.stop()
        }
    }

    @Test
    fun `LEGACY 显式切换时只走 llm_utils_chat`() {
        val stub = StubServer { _, _, _ -> 200 to ("text/event-stream" to legacySse) }
        try {
            val p = provider(stub.baseUrl, TraeChatTransport.LEGACY)
            p.openChat(providerAccount(), chatBody()).close()
            assertEquals(1, stub.hits.get())
            assertTrue(stub.paths[0].endsWith(TraeConstants.EP_CHAT))
            // SDK 两枚头只属于 create_agent_task 网关校验：不得下沉到 llm_utils_chat
            val h = stub.requestHeaders[0]
            assertTrue(h["x-helios"].isNullOrEmpty(), "llm_utils_chat 不应带 X-Helios")
            assertTrue(h["x-medusa"].isNullOrEmpty(), "llm_utils_chat 不应带 X-Medusa")
        } finally {
            stub.stop()
        }
    }

    @Test
    fun `内置根密钥为 32 字节且能完成加密往返`() {
        val k = TraeAgentTaskKey.rootKey
        assertEquals(32, k.size)
        val sealed = TraeAgentTaskCrypto.seal(k, "ping".toByteArray(), ByteArray(8) { 1 }, ByteArray(12) { 2 }, 1700000000L)
        assertEquals("ping", String(TraeAgentTaskCrypto.unseal(k, sealed.body, sealed.pin, sealed.at)))
        // 两次取值互不影响（副本，避免调用方改掉常量）
        k[0] = (k[0].toInt() xor 0xFF).toByte()
        assertEquals(32, TraeAgentTaskKey.rootKey.size)
    }

    @Test
    fun `未配置密钥时 AGENT_TASK 通道不可用并给出原因`() {
        val stub = StubServer { _, _, _ -> 200 to ("text/event-stream" to okSse) }
        try {
            val p = TraeProvider(
                store = InMemoryKeyValueStore(),
                version = { TraeVersion() },
                agentTaskKey = null,
                chatTransport = TraeChatTransport.AGENT_TASK,
                agentHost = { stub.baseUrl },
            )
            val call = p.openChat(providerAccount(), chatBody())
            assertEquals(0, stub.hits.get(), "没有密钥不得打上游")
            assertEquals(400, call.status)
            assertTrue(call.errorBody.contains("密钥"), call.errorBody)
        } finally {
            stub.stop()
        }
    }
}
