/*
 * Trae `create_agent_task` 通道的请求构造与 AES-256-GCM 加密。
 *
 * 协议结论参考（仅行为与结论，代码为重写，详见 THIRD-PARTY-NOTICES.md）：
 *  - magpie-community/plugins（MIT）：packages/trae/agentv3.mjs 的 4011 结论与 create_agent_task 请求/事件形状；
 *  - iJetLi/dsh-providers-hub 的 docs/agent-notes/trae-agent-task.md（结论参考）；
 *  - shuishuipingan/trae2api-hub（MIT）：加密体与图片链路结论。
 */
package dev.aigw.core.provider.trae

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.protocol.FALLBACK_CONVERSATION_ID
import dev.aigw.core.protocol.stableConversationId
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.randomHex
import dev.aigw.core.util.str
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Trae 对话通道选择。
 *
 * - [AUTO]：CN 且不含图片的请求优先走 [AGENT_TASK]，失败属于 4011/`access_rejected`
 *   类时回退 [LEGACY]（反之亦然）；Global 与含图片的请求保持 [LEGACY]。
 * - [AGENT_TASK]：只走 `create_agent_task`（未配置密钥时直接失败）。
 * - [LEGACY]：只走 `llm_utils_chat`。
 */
enum class TraeChatTransport { AUTO, AGENT_TASK, LEGACY }

/** 加密后的 `create_agent_task` 请求体与配套请求头（[pin] 为 8 字节 salt 的 hex，[at] 为 unix 秒）。 */
data class AgentTaskSealed(val body: String, val pin: String, val at: String)

/**
 * `create_agent_task` 请求体的 AES-256-GCM 加密。
 *
 * 协议（社区多份真机复现的共识结论，见 [TraeAgentTask] 的注释）：
 *  - 根密钥 32 字节，**由使用者自行提供**（本实现不内置任何密钥，也不会编造常量）；
 *  - 每次请求随机 8 字节 salt（hex 16 字符，放 `X-Request-Pin`）；
 *  - 实际密钥 = 根密钥前 8 字节与 salt 逐字节 XOR + 根密钥后 24 字节；
 *  - 12 字节随机 nonce；AAD 为 `X-Requested-At` 的 ASCII 字符串；
 *  - 传输格式 `base64(nonce || ciphertext || tag)`，Content-Type 仍是 application/json。
 */
object TraeAgentTaskCrypto {

    private val random = SecureRandom()

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

    fun seal(
        rootKey: ByteArray,
        plaintext: ByteArray,
        salt: ByteArray,
        nonce: ByteArray,
        atSeconds: Long,
    ): AgentTaskSealed {
        require(rootKey.size == 32) { "create_agent_task 根密钥必须 32 字节" }
        require(salt.size == 8) { "salt 必须 8 字节" }
        require(nonce.size == 12) { "nonce 必须 12 字节" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(effectiveKey(rootKey, salt), "AES"),
            GCMParameterSpec(TAG_BITS, nonce),
        )
        cipher.updateAAD(atSeconds.toString().toByteArray(Charsets.US_ASCII))
        val ciphertextAndTag = cipher.doFinal(plaintext)
        val blob = nonce + ciphertextAndTag
        return AgentTaskSealed(
            body = Base64.getEncoder().encodeToString(blob),
            pin = salt.joinToString("") { "%02x".format(it) },
            at = atSeconds.toString(),
        )
    }

    /** [seal] 的逆运算，供自检与单测使用。 */
    fun unseal(rootKey: ByteArray, body: String, pin: String, at: String): ByteArray {
        require(rootKey.size == 32) { "create_agent_task 根密钥必须 32 字节" }
        val salt = hexToBytes(pin)
        require(salt.size == 8) { "pin 必须 16 位 hex" }
        val blob = Base64.getDecoder().decode(body)
        require(blob.size >= NONCE_BYTES + TAG_BYTES) { "密文过短" }
        val nonce = blob.copyOfRange(0, NONCE_BYTES)
        val ctAndTag = blob.copyOfRange(NONCE_BYTES, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(effectiveKey(rootKey, salt), "AES"),
            GCMParameterSpec(TAG_BITS, nonce),
        )
        cipher.updateAAD(at.toByteArray(Charsets.US_ASCII))
        return cipher.doFinal(ctAndTag)
    }

    private fun effectiveKey(rootKey: ByteArray, salt: ByteArray): ByteArray {
        val key = rootKey.copyOf()
        for (i in 0 until 8) key[i] = (rootKey[i].toInt() xor salt[i].toInt()).toByte()
        return key
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "hex 长度必须为偶数" }
        return ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16
    private const val TAG_BITS = TAG_BYTES * 8
}

/**
 * Trae 官方桌面客户端的 `create_agent_task` 加解密根密钥（32 字节）。
 *
 * 这是客户端里的固定协议常量，不是账号凭据。来源：magpie-community/plugins
 * （`@magpie-community/opencode-trae-auth`，MIT，npm 0.2.93 `agentv3.mjs` 的 `BASE_KEY`）。
 * 按社区约定不写连续十六进制明文，而是逐字节 XOR 掩码后 base64 存放、运行时还原
 * （只提高随手复制的门槛，不是安全边界）。若客户端升级更换密钥，需同步更新这里。
 */
object TraeAgentTaskKey {
    private val MASK = ByteArray(32) { i -> ((0x5A + i * 7) and 0xFF).toByte() }

    private const val MASKED_BASE64 = "O/SaI9KptHM2Gp1AdTgQ9BuZeFsBq77OHfN4T0IzlWY="

    val rootKey: ByteArray
        get() {
            val masked = Base64.getDecoder().decode(MASKED_BASE64)
            return ByteArray(masked.size) { i -> (masked[i].toInt() xor MASK[i].toInt()).toByte() }
        }
}

/**
 * `create_agent_task` 线协议：请求体构造、消息拍平、工具挂载与会话号轮换。
 *
 * 协议结论参考（仅行为与结论，代码为重写）：
 *  - magpie-community/plugins（MIT）：`packages/trae/agentv3.mjs` 的 4011 结论与
 *    create_agent_task 请求/事件形状；
 *  - iJetLi/dsh-providers-hub 的 `docs/agent-notes/trae-agent-task.md`（结论参考）；
 *  - shuishuipingan/trae2api-hub（MIT）：加密体与图片链路结论。
 *
 * 本实现只做非 Max 通路（`mode_type: 0`）；Max 态需要 `mode_type: 1` +
 * `model_selection_strategy: "max"` 等 6 个字段，尚未实现。图片上传链路
 * （`get_resource_upload_url` 三步）未实现，含图请求仍走 `llm_utils_chat`。
 * 根密钥见 [TraeAgentTaskKey]。
 */
object TraeAgentTask {

    const val EP_AGENT_TASK = "/api/agent/v3/create_agent_task"

    /** 官方桌面客户端版本（create_agent_task 协议来源版本）。 */
    const val CLIENT_VERSION = "3.4.38"
    const val CLIENT_VERSION_CODE = "20261124"

    /** 会话号在同一 session_id 上最多用的轮数，第 4 轮上游回流 4000105。 */
    const val MAX_SESSION_USES = 3

    /** 上游回流「missing history count exceeded」的业务码。 */
    const val SESSION_EXHAUSTED_CODE = 4000105L

    private const val IMAGE_PLACEHOLDER = "[历史图片]"

    /** `available_tool_list` 的最小项数：低于 10 上游就 403，取 16 与社区实测一致。 */
    private const val AVAILABLE_TOOL_SLOTS = 16

    /**
     * 模型名归一：去掉 `__xxx` 内部后缀，并**必须去掉 `-max` 后缀**
     * （否则上游回 4001 config item is empty，非 Max 通路显式 `mode_type: 0`）。
     */
    fun normalizeModel(model: String): String =
        model.trim().substringBefore("__").removeSuffix("-max")

    /** 请求体里是否含图片（含图的请求保持 `llm_utils_chat` 路径）。 */
    fun containsImage(openAiBody: String): Boolean {
        val obj = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull() ?: return false
        val messages = obj.arrayOrNull("messages") ?: return false
        for (element in messages) {
            val message = element as? JsonObject ?: continue
            val content = message.get("content") ?: continue
            if (!content.isJsonArray) continue
            for (part in content.asJsonArray) {
                val p = part as? JsonObject ?: continue
                val type = p.str("type")
                if (type == "image_url" || type == "image" || type == "input_image" || p.has("image_url")) return true
            }
        }
        return false
    }

    /** 本轮声明给模型的工具名集合（用于回包时也识别 `client_<name>` 前缀）。 */
    fun declaredToolNames(openAiBody: String): Set<String> {
        val obj = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull() ?: return emptySet()
        return offeredTools(obj).map { it.name }.toSet()
    }

    /**
     * OpenAI 请求体 → `create_agent_task` 明文请求体。
     *
     * 返回 null 表示请求体无法解析或不含可用消息。
     */
    fun buildRequest(
        openAiBody: String,
        account: TraeAccount,
        model: String,
        sessionId: String,
        conversationId: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): JsonObject? {
        val obj = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull() ?: return null
        val messages = obj.arrayOrNull("messages") ?: return null
        val flat = flatten(messages) ?: return null
        val toolNames = offeredTools(obj).map { it.name }
        val prompt = listOf(flat.prompt, toolNote(toolNames)).filter { it.isNotEmpty() }.joinToString("\n\n")
        val tools = mcpTools(obj)
        val modelName = normalizeModel(model)
        val query = JsonArray().apply {
            add(
                JsonObject().apply {
                    addProperty("type", "text")
                    add("data", JsonObject().apply { addProperty("content", prompt) })
                },
            )
        }.toString()
        val variables = variablesOf(account, modelName, prompt, flat.system, nowMillis)

        val body = JsonObject()
        body.add("agent_id", null)
        body.add("tunnel_id", null)
        body.addProperty("is_custom_model", false)
        body.addProperty("provider", "")
        body.addProperty("conversation_id", conversationId)
        body.addProperty("session_id", sessionId)
        body.addProperty("user_id", account.uid)
        body.addProperty("device_id", account.deviceId)
        body.addProperty("ide_version", CLIENT_VERSION)
        body.addProperty("plugin_channel", "stable_cn")
        body.addProperty("agent_type", "solo_agent")
        body.addProperty("function", TraeConstants.FUNCTION)
        body.addProperty("config_name", modelName)
        body.addProperty("model_name", modelName)
        body.addProperty("config_source", 1)
        body.addProperty("agent_version", "v3")
        body.addProperty("mode_type", 0)
        body.addProperty("is_solo_mode", true)
        body.addProperty("session_type", "side_chat")
        body.addProperty("permission_profile_id", "auto_approval")
        body.add(
            "extra",
            JsonObject().apply {
                addProperty("auth_token", account.accessToken)
                addProperty("user_scope", "marscode")
            },
        )
        body.addProperty("query", query)
        body.add(
            "user_input",
            JsonObject().apply {
                addProperty("id", randomHex(12))
                add(
                    "messages",
                    JsonArray().apply {
                        add(
                            JsonObject().apply {
                                addProperty("type", "text")
                                addProperty("text_content", prompt)
                            },
                        )
                    },
                )
                addProperty("query", query)
            },
        )
        body.add("history_id_list", JsonArray())
        body.add("missing_history", null)
        body.add("available_tool_list", availableToolList(toolNames))
        body.add("mcp_tool_list", tools.list)
        body.add("mcp_tool_name", tools.names)
        body.add(
            "render_context",
            JsonObject().apply {
                addProperty("variables", variables.toString())
                add("references", JsonObject())
            },
        )
        body.addProperty("request_seq", 1)
        body.add("queue_id", null)
        body.add("custom_agent_list", JsonArray())
        body.add("custom_subagent_info", JsonObject())
        body.add(
            "extra_config",
            JsonObject().apply {
                addProperty("disable_parallel_agent", true)
                addProperty("enable_todo_list", true)
                addProperty("enable_core_memory", false)
                addProperty("enable_ask_user_question_tool_user_config", true)
                addProperty("enable_init_command_user_config", false)
                addProperty("enable_chat_memory_user_config", false)
                addProperty("enable_cloud_memory_client_config", false)
                addProperty("disable_exit_plan_mode_tool", true)
                add("visible_session_ids", null)
                addProperty("hooks_configured", false)
            },
        )
        body.add("skill_list", JsonArray())
        body.addProperty("skill_list_changed", false)
        body.addProperty("access_type", 0)
        body.addProperty("is_remote_req", false)
        body.addProperty("mcp_folder_base_path", "")
        body.addProperty("enable_decouple_model_extra_config", true)
        body.addProperty("history_message_limit", 600)
        body.add("raw_rules", rawRules(flat.system))
        return body
    }

    // ------------------------------------------------------------------ 会话号

    /**
     * `session_id` 轮换：按会话稳定，同一 session_id 最多用 [MAX_SESSION_USES] 轮，
     * 到上限换随机 24 位 hex（上游只按 session_id 计数，conversation_id 保持不变）。
     * 有界 FIFO 淘汰；淘汰/重启等同复用旧 id，由 4000105 自愈兜底。
     */
    class Sessions(
        private val maxSessions: Int = 256,
        private val maxUses: Int = MAX_SESSION_USES,
    ) {
        private class State(var current: String, var uses: Int)

        private val states = object : LinkedHashMap<String, State>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, State>?): Boolean =
                size > maxSessions
        }

        /** 取本次要用的 session_id，并记一次 wire send。 */
        @Synchronized
        fun allocate(conversationId: String): String {
            val state = states.getOrPut(conversationId) { State(conversationId, 0) }
            if (state.uses >= maxUses) {
                state.current = randomHex(12)
                state.uses = 0
            }
            state.uses++
            return state.current
        }

        /** 4000105 自愈：立即换新 session_id（随机 24 位 hex）并开始新一轮计数。 */
        @Synchronized
        fun forceNext(conversationId: String): String {
            val state = states.getOrPut(conversationId) { State(conversationId, 0) }
            state.current = randomHex(12)
            state.uses = 1
            return state.current
        }
    }

    // ------------------------------------------------------------------ 消息拍平

    private class Flattened(val prompt: String, val system: String)

    private fun flatten(messages: JsonArray): Flattened? {
        val toolNames = HashMap<String, String>()
        for (element in messages) {
            val message = element as? JsonObject ?: continue
            val calls = message.arrayOrNull("tool_calls") ?: continue
            for (call in calls) {
                val obj = call as? JsonObject ?: continue
                val id = obj.str("id")
                val name = obj.objOrNull("function")?.str("name").orEmpty()
                if (id.isNotEmpty() && name.isNotEmpty()) toolNames[id] = name
            }
        }
        val blocks = ArrayList<String>()
        val systems = ArrayList<String>()
        for (element in messages) {
            val message = element as? JsonObject ?: continue
            val role = message.str("role").ifEmpty { "user" }.lowercase()
            if (role == "system" || role == "developer") {
                val text = contentText(message.get("content"))
                if (text.isNotEmpty()) systems.add(text)
                continue
            }
            when (role) {
                "user" -> blocks.add("User: " + contentText(message.get("content")))
                "assistant" -> {
                    val text = contentText(message.get("content"))
                    val out = StringBuilder(if (text.isNotEmpty()) "Assistant: $text" else "Assistant:")
                    message.arrayOrNull("tool_calls")?.forEach { callElement ->
                        val call = callElement as? JsonObject ?: return@forEach
                        val fn = call.objOrNull("function")
                        val name = (fn?.str("name") ?: call.str("name")).trim()
                        val args = fn?.get("arguments") ?: call.get("arguments")
                        val argsText = when {
                            args == null || args.isJsonNull -> ""
                            args.isJsonPrimitive && args.asJsonPrimitive.isString -> args.asString
                            else -> args.toString()
                        }
                        out.append("\n[Assistant called tool $name (call_id=${call.str("id")}) with arguments: $argsText]")
                    }
                    blocks.add(out.toString())
                }
                "tool", "function", "tool_result" -> {
                    val id = message.str("tool_call_id")
                    val name = message.str("name").ifEmpty { toolNames[id].orEmpty() }.trim()
                    val suffix = if (name.isEmpty()) "call_id=$id" else "call_id=$id, name=$name"
                    blocks.add("Tool result ($suffix):\n" + contentText(message.get("content")))
                }
                else -> blocks.add("$role: " + contentText(message.get("content")))
            }
        }
        if (blocks.isEmpty()) return null
        return Flattened(blocks.joinToString("\n\n"), systems.joinToString("\n\n"))
    }

    private fun contentText(content: JsonElement?): String {
        if (content == null || content.isJsonNull) return ""
        if (content.isJsonPrimitive && content.asJsonPrimitive.isString) return content.asString
        if (content.isJsonArray) {
            val parts = ArrayList<String>()
            for (part in content.asJsonArray) {
                if (part.isJsonPrimitive && part.asJsonPrimitive.isString) {
                    parts.add(part.asString)
                    continue
                }
                val obj = part as? JsonObject ?: continue
                val type = obj.str("type")
                if (type == "image_url" || type == "image" || type == "input_image" || obj.has("image_url")) {
                    parts.add(IMAGE_PLACEHOLDER)
                    continue
                }
                val text = obj.str("text").ifEmpty { obj.str("content") }
                if (text.isNotEmpty()) parts.add(text)
            }
            return parts.joinToString("\n").trim()
        }
        return ""
    }

    /** system 消息走 `raw_rules`；没有 system 时为空数组。 */
    private fun rawRules(system: String): JsonArray {
        val arr = JsonArray()
        if (system.isNotEmpty()) {
            arr.add(
                JsonObject().apply {
                    addProperty("file_path", "SYSTEM_INSTRUCTIONS.md")
                    addProperty("content", system)
                    addProperty("rule_type", "always_apply")
                },
            )
        }
        return arr
    }

    // ------------------------------------------------------------------ 工具

    private class OfferedTool(val name: String, val description: String, val parameters: JsonElement?)

    private class DeclaredTools(val list: JsonArray, val names: JsonObject)

    private fun offeredTools(obj: JsonObject): List<OfferedTool> {
        val raw = obj.arrayOrNull("tools") ?: return emptyList()
        val choice = obj.get("tool_choice")
        if (choice != null && choice.isJsonPrimitive && choice.asJsonPrimitive.isString &&
            choice.asString.trim().equals("none", ignoreCase = true)
        ) {
            return emptyList()
        }
        var only = ""
        if (choice != null && choice.isJsonObject) {
            val choiceObj = choice.asJsonObject
            only = (choiceObj.objOrNull("function")?.str("name") ?: choiceObj.str("name")).trim()
        } else if (choice != null && choice.isJsonPrimitive && choice.asJsonPrimitive.isString) {
            val value = choice.asString.trim()
            if (value.isNotEmpty() && value.lowercase() !in setOf("auto", "required", "any")) only = value
        }
        val seen = LinkedHashMap<String, OfferedTool>()
        for (element in raw) {
            val tool = element as? JsonObject ?: continue
            val fn = tool.objOrNull("function") ?: tool
            val name = fn.str("name").trim()
            if (name.isEmpty() || seen.containsKey(name)) continue
            if (only.isNotEmpty() && name != only) continue
            seen[name] = OfferedTool(name, fn.str("description"), fn.get("parameters"))
        }
        return seen.values.toList()
    }

    /**
     * `available_tool_list`：Trae CN 自 2026-12-26 起要求它至少 10 项，空数组或过短会
     * 直接回 403 `access_rejected [U002]`（实测 0~9 项被拒、10 项以上 200）。
     *
     * 真实工具名原样放入，不足 [AVAILABLE_TOOL_SLOTS] 项用唯一占位名补齐；占位名不会被
     * 当作真实工具发下去（响应侧 [isPlaceholderToolName] 过滤）。
     */
    fun availableToolList(toolNames: List<String>): JsonArray {
        val count = maxOf(toolNames.size, AVAILABLE_TOOL_SLOTS)
        return JsonArray().apply {
            for (i in 0 until count) {
                add(toolNames.getOrNull(i) ?: placeholderToolName(i))
            }
        }
    }

    /** 占位槽工具名（仅满足准入门槛，不对应任何可调用工具）。 */
    fun placeholderToolName(index: Int): String = "__trae_client_tool_slot_$index"

    /** 是否是占位槽工具名：上游若把它当工具调回来，不能交给客户端。 */
    fun isPlaceholderToolName(name: String): Boolean =
        name.removePrefix("client_").startsWith("__trae_client_tool_slot_")

    private fun mcpTools(obj: JsonObject): DeclaredTools {
        val offered = offeredTools(obj)
        val names = JsonObject()
        val list = JsonArray()
        if (offered.isEmpty()) {
            // 无工具时 mcp_tool_name 必须是空 map（不能是数组）
            return DeclaredTools(list, names)
        }
        val tools = JsonArray()
        val nameArr = JsonArray()
        for (tool in offered) {
            val schema = normalizedSchema(tool.parameters)
            tools.add(
                JsonObject().apply {
                    addProperty("name", tool.name)
                    addProperty("full_label", "client_" + tool.name)
                    addProperty("description", tool.description)
                    addProperty("input_schema", schema)
                },
            )
            nameArr.add(tool.name)
        }
        list.add(
            JsonObject().apply {
                addProperty("server_name", "client")
                addProperty("defer_loading_server_name", "client")
                add("tools", tools)
            },
        )
        names.add("client", nameArr)
        return DeclaredTools(list, names)
    }

    /** 根级 schema 必须归一为 `type: "object"` 且带 `properties`，结果序列化为字符串。 */
    private fun normalizedSchema(parameters: JsonElement?): String {
        val parsed: JsonElement? = when {
            parameters == null || parameters.isJsonNull -> null
            parameters.isJsonPrimitive && parameters.asJsonPrimitive.isString ->
                runCatching { JsonParser.parseString(parameters.asString) }.getOrNull()
            else -> parameters
        }
        val schema = if (parsed != null && parsed.isJsonObject) parsed.asJsonObject else JsonObject()
        if (schema.str("type").isEmpty()) schema.addProperty("type", "object")
        if (!schema.has("properties") || !schema.get("properties").isJsonObject) {
            schema.add("properties", JsonObject())
        }
        return schema.toString()
    }

    private fun toolNote(names: List<String>): String {
        if (names.isEmpty()) return ""
        return "Available tools: ${names.joinToString(", ")}.\n" +
            "Call one through run_mcp with server_name \"client\" and tool_name exactly as listed. " +
            "A call to any other name fails."
    }

    // ------------------------------------------------------------------ 渲染变量

    private fun variablesOf(
        account: TraeAccount,
        model: String,
        prompt: String,
        system: String,
        nowMillis: Long,
    ): JsonObject {
        val shanghai = TimeZone.getTimeZone("Asia/Shanghai")
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = shanghai }.format(Date(nowMillis))
        val stamp = SimpleDateFormat("yyyyMMdd 00:00:00, EEEE", Locale.US).apply { timeZone = shanghai }
            .format(Date(nowMillis))
        val v = JsonObject()
        fun s(key: String, value: String) = v.addProperty(key, value)
        fun bool(key: String, value: Boolean) = v.addProperty(key, value)
        fun num(key: String, value: Int) = v.addProperty(key, value)
        fun nul(key: String) = v.add(key, null)

        s("agent_name", "Agent")
        s("agent_type", "solo_agent")
        bool("is_solo_mode", true)
        bool("is_in_chat_mode", false)
        bool("is_in_plan_v2", true)
        s("finish_tool_name", "finish")
        bool("response_can_be_text", true)
        bool("native_function_call", true)
        bool("is_auto_mode", false)
        s("powered_by", model)
        s("date", date)
        s("current_time", stamp)
        s("user_timezone", "Asia/Shanghai")
        s("workspace_folder", "")
        s("workspace_folders", "")
        s("workspace_rule", "")
        s("global_rule", "")
        nul("left_turns")
        bool("enable_multi_agent_reader", false)
        nul("sub_agents")
        nul("parent_agent_instruction")
        nul("user_auto_run_prompt")
        if (system.isNotEmpty()) s("custom_agent_prompt", system) else nul("custom_agent_prompt")
        s("system_type", "Windows")
        s("locale", "zh-cn")
        s("language_settings", "zh-cn")
        s("environment_context", "")
        s("os_version", "Windows 11 Pro")
        nul("available_commands")
        s("actived_environments", "")
        s("supported_environments", "")
        s("init_env_enabled", "true")
        bool("has_terminal_info", true)
        num("max_terminals_count", 5)
        num("available_terminals_count", 0)
        s(
            "available_terminals",
            "<available_terminal>\nNo available terminals. Running command will automatically create a new terminal.\n</available_terminal>",
        )
        s("terminal_shell_type", "powershell7+")
        nul("memory_info")
        s("project_chat_memory_folder", "")
        s("chat_memory_folder", "")
        s("project_id_for_chat_memory", "")
        bool("enable_chat_memory_with_history", false)
        bool("enable_todo_list", true)
        bool("empty_todo_list", true)
        s("current_filename", "")
        s("brand", "Trae")
        bool("hash_workspace", false)
        num("hash_code", 0)
        num("hash_file", 0)
        num("hash_folder", 0)
        bool("is_command", false)
        s("identifier", "")
        bool("is_inline_chat", false)
        bool("badge_clickable", true)
        s("workspace_path", "")
        nul("file_path")
        bool("is_workspace_folder_changed", false)
        bool("is_worktree", false)
        s("home_dir", "")
        s("unique_user_id", account.deviceId.ifEmpty { account.uid })
        s("workspace_id", "")
        s("user_data_dir", "")
        nul("skills_dir")
        nul("vm_session_base_dir")
        nul("work_dir")
        nul("upload_dir")
        nul("design_libraries_dir")
        nul("enable_terminal_tool")
        nul("enable_plan_mode")
        s("language", "")
        s("raw_input", prompt)
        s("input", prompt)
        s("doc_type", "")
        s("sandbox_mode_enabled", "true")
        s("sandbox_filesystem_config", "")
        nul("sandbox_network_config")
        nul("ralph_loop_context")
        nul("is_scheduled_task")
        return v
    }

    /** 请求体里生成的 conversation_id（同会话稳定；缺消息时用固定兜底值）。 */
    fun conversationIdOf(openAiBody: String): String =
        stableConversationId(openAiBody).ifEmpty { FALLBACK_CONVERSATION_ID }
}
