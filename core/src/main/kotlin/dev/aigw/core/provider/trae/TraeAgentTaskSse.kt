/*
 * Trae `create_agent_task` 的 SSE 事件解析与 OpenAI 翻译。
 *
 * 事件语义结论参考（仅行为与结论，代码为重写，详见 THIRD-PARTY-NOTICES.md）：
 *  - magpie-community/plugins（MIT）：packages/trae/agentv3.mjs；
 *  - iJetLi/dsh-providers-hub 的 docs/agent-notes/trae-agent-task.md。
 */
package dev.aigw.core.provider.trae

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.OpenAiSseAggregator
import dev.aigw.core.provider.SSE_DONE
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.util.long
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str
import java.io.BufferedReader
import java.io.InputStream

/**
 * `create_agent_task` 上游 SSE 的原始事件（`event:` + `data:`，与 OpenAI SSE 同构但事件名与字段完全不同）。
 */
data class AgentTaskRawEvent(val name: String, val data: JsonElement?)

/** 把 `create_agent_task` 的 SSE 文本逐行解析成 [AgentTaskRawEvent]。 */
class AgentTaskSseParser {
    private var event = ""
    private val data = StringBuilder()

    fun feed(rawLine: String): AgentTaskRawEvent? {
        val line = rawLine.trimEnd('\r', '\n')
        if (line.isEmpty()) {
            if (event.isEmpty() && data.isEmpty()) return null
            return flush()
        }
        return when {
            line.startsWith("event:") -> {
                event = line.removePrefix("event:").trim()
                null
            }
            line.startsWith("data:") -> {
                data.append(line.removePrefix("data:"))
                null
            }
            else -> null
        }
    }

    /** 流结束时把未以空行收尾的最后一个事件也吐出来。 */
    fun flush(): AgentTaskRawEvent? {
        if (event.isEmpty() && data.isEmpty()) return null
        val name = event
        val payload = data.toString()
        reset()
        val parsed = if (payload.isEmpty()) null else runCatching { JsonParser.parseString(payload) }.getOrNull()
        return AgentTaskRawEvent(name, parsed)
    }

    private fun reset() {
        event = ""
        data.setLength(0)
    }
}

/**
 * 从原始事件里提取业务错误：`event: error`，或没有事件名但 data 带 `code`/`error` 且不含正文。
 */
internal fun AgentTaskRawEvent.failureOrNull(): Pair<Long, String>? {
    val obj = data as? JsonObject
    val isErrorEvent = name == "error"
    if (!isErrorEvent) {
        if (obj == null) return null
        val hasCode = obj.has("code") || obj.has("error")
        val hasText = obj.str("thought").isNotEmpty() || obj.str("response").isNotEmpty() ||
            obj.str("content").isNotEmpty() || obj.str("reasoning_content").isNotEmpty()
        if (!hasCode || hasText) return null
    }
    val errorObj = obj?.objOrNull("error")
    val code = obj?.long("code")?.takeIf { it != 0L } ?: errorObj?.long("code") ?: 0L
    val message = obj?.str("message").orEmpty()
        .ifEmpty { obj?.str("msg").orEmpty() }
        .ifEmpty { errorObj?.str("message").orEmpty() }
        .ifEmpty { (data as? com.google.gson.JsonPrimitive)?.takeIf { it.isString }?.asString.orEmpty() }
        .ifEmpty { "上游 agent 任务返回错误" }
    return code to message
}

/**
 * `create_agent_task` 事件流 → OpenAI `chat.completion.chunk` 文本。
 *
 * 事件语义（社区多份真机复现结论）：
 *  - `thought`：`d.thought` 是正文、`d.reasoning_content` 是思考；
 *  - `output` / `message`：正文取 `d.response ?? d.content`；
 *  - `tool_call`：按 `toolcall_id || tool_call_id || id` 聚合，arguments 可能是被任意切分的
 *    JSON 字符串片段，也可能逐 key 累积；
 *  - `token_usage`：映射成平铺 `prompt_tokens` / `completion_tokens` /
 *    `cache_read_input_tokens` / `cache_creation_input_tokens` / `reasoning_tokens`；
 *  - `turn_completion` / `done` / `chat_done`：正常结束。
 */
class AgentTaskTranslator(
    private val id: String,
    private val model: String,
    private val declaredTools: Set<String> = emptySet(),
    private val created: Long = System.currentTimeMillis() / 1000,
) {
    private var sawVisibleContent = false
    private var done = false
    private val pendingUsage = ArrayList<JsonObject>()
    private val calls = LinkedHashMap<String, ToolCallAggregate>()
    private var finishReason = ""

    private class ToolCallAggregate(val id: String, var name: String) {
        val pieces = ArrayList<JsonElement>()
    }

    /** 本轮是否已产出可见正文/思考（决定 4000105 等能否换 session 重放）。 */
    val hasVisibleContent: Boolean get() = sawVisibleContent
    val isDone: Boolean get() = done

    fun accept(event: AgentTaskRawEvent): List<String> {
        val d = event.data as? JsonObject ?: return emptyList()
        return when (event.name) {
            "thought", "output", "message" -> contentChunks(event.name, d)
            "tool_call" -> { aggregateToolCall(d); emptyList() }
            "token_usage" -> {
                val usage = d.objOrNull("usage") ?: d
                pendingUsage.add(usage)
                emptyList()
            }
            "turn_completion", "done", "chat_done" -> finishTurn(d)
            "error" -> errorChunks(d)
            else -> {
                // 无事件名的错误体（部分网关直接回 JSON）已在调用侧判出；这里忽略 bookkeeping 事件
                emptyList()
            }
        }
    }

    /** 流提前结束（没收到 turn_completion）时补 [DONE]，与 legacy 的 close 语义一致。 */
    fun close(): List<String> {
        if (done) return emptyList()
        done = true
        return listOf(SSE_DONE)
    }

    private fun contentChunks(eventName: String, d: JsonObject): List<String> {
        val reasoning = d.str("reasoning_content")
        val text = if (eventName == "thought") {
            d.str("thought")
        } else {
            d.str("response").ifEmpty { d.str("content") }
        }
        val delta = JsonObject()
        if (text.isNotEmpty()) delta.addProperty("content", text)
        if (reasoning.isNotEmpty()) delta.addProperty("reasoning_content", reasoning)
        if (delta.size() == 0) return emptyList()
        sawVisibleContent = true
        return listOf(chunk(delta, null))
    }

    private fun aggregateToolCall(d: JsonObject) {
        val callId = d.str("toolcall_id").ifEmpty { d.str("tool_call_id") }
            .ifEmpty { d.str("toolCallId") }.ifEmpty { d.str("id") }.trim()
        val name = d.str("tool_name").ifEmpty { d.str("name") }.trim()
        if (callId.isEmpty() && name.isEmpty()) return
        val key = callId.ifEmpty { "name:$name" }
        val call = calls.getOrPut(key) { ToolCallAggregate(callId.ifEmpty { "call_${calls.size}" }, name) }
        if (name.isNotEmpty()) call.name = name
        val args = d.get("arguments") ?: d.get("args")
        if (args != null && args !is JsonNull) {
            val isEmptyString = args.isJsonPrimitive && args.asJsonPrimitive.isString && args.asString.isEmpty()
            if (!isEmptyString) call.pieces.add(args)
        }
    }

    private fun finishTurn(d: JsonObject): List<String> {
        if (done) return emptyList()
        done = true
        val raw = d.str("finish_reason").ifEmpty { d.str("stop_reason") }.trim().lowercase()
        finishReason = when (raw) {
            "end_turn", "stop" -> "stop"
            "tool_use", "tool_calls" -> "tool_calls"
            "max_tokens" -> "length"
            "content_filter" -> "content_filter"
            else -> ""
        }
        val out = ArrayList<String>()
        val toolCalls = JsonArray()
        var index = 0
        for (call in calls.values) {
            val unwrapped = unwrapCall(call.name, mergeArgs(call.pieces))
            if (unwrapped.first.isEmpty()) continue
            toolCalls.add(
                JsonObject().apply {
                    addProperty("index", index++)
                    addProperty("id", call.id)
                    addProperty("type", "function")
                    add(
                        "function",
                        JsonObject().apply {
                            addProperty("name", unwrapped.first)
                            addProperty("arguments", unwrapped.second.toString())
                        },
                    )
                },
            )
        }
        if (toolCalls.size() > 0) {
            sawVisibleContent = true
            val delta = JsonObject().apply { add("tool_calls", toolCalls) }
            out.add(chunk(delta, null))
        }
        val usage = combinedUsage()
        val effectiveFinish = when {
            toolCalls.size() > 0 && finishReason != "length" -> "tool_calls"
            finishReason.isNotEmpty() -> finishReason
            else -> "stop"
        }
        out.add(chunk(JsonObject(), effectiveFinish, usage))
        out.add(SSE_DONE)
        return out
    }

    private fun errorChunks(d: JsonObject): List<String> {
        done = true
        val failure = AgentTaskRawEvent("error", d).failureOrNull() ?: return listOf(SSE_DONE)
        return errorFrame(failure.first, failure.second)
    }

    /** 无事件名但带业务 code 的错误体，也按标准错误帧交给客户端。 */
    internal fun errorChunksFor(code: Long, message: String): List<String> {
        done = true
        return errorFrame(code, message)
    }

    /** 上游错误帧：OpenAI 标准顶层 `error` 对象，网关据此识别为失败。 */
    private fun errorFrame(code: Long, message: String): List<String> {
        val kind = errorKindOf(code, message).name
        return listOf(
            "data: " + errorGson.toJson(
                JsonObject().apply {
                    add("error", JsonObject().apply {
                        addProperty("code", code)
                        addProperty("message", message)
                        addProperty("type", kind)
                    })
                },
            ) + "\n\n",
            SSE_DONE,
        )
    }

    // ------------------------------------------------------------------ 工具解包

    private fun unwrapCall(name: String, args: JsonObject): Pair<String, JsonObject> {
        // 占位槽只为满足 available_tool_list 准入门槛，不对应可调用工具：上游若把它当工具调回来，丢弃
        if (TraeAgentTask.isPlaceholderToolName(name)) return "" to JsonObject()
        if (name != "run_mcp") {
            if (!declaredTools.contains(name) && name.startsWith("client_")) {
                val stripped = name.removePrefix("client_")
                if (declaredTools.contains(stripped)) return stripped to args
            }
            return name to args
        }
        var inner = args.str("tool_name").ifEmpty { args.str("name") }.trim()
        if (inner.isEmpty()) return name to args
        if (TraeAgentTask.isPlaceholderToolName(inner)) return "" to JsonObject()
        if (!declaredTools.contains(inner) && inner.startsWith("client_")) {
            val stripped = inner.removePrefix("client_")
            if (declaredTools.contains(stripped)) inner = stripped
        }
        val rawArgs: JsonElement? = args.get("args") ?: args.get("arguments")
        val parsed: JsonObject = when {
            rawArgs == null || rawArgs is JsonNull -> JsonObject()
            rawArgs.isJsonObject -> rawArgs.asJsonObject
            rawArgs.isJsonPrimitive && rawArgs.asJsonPrimitive.isString -> {
                runCatching { JsonParser.parseString(rawArgs.asString) }.getOrNull()
                    ?.takeIf { it.isJsonObject }?.asJsonObject
                    ?: JsonObject().apply { addProperty("arguments", rawArgs.asString) }
            }
            else -> JsonObject()
        }
        return inner to parsed
    }

    /**
     * 合并工具参数片段：
     * 1. 先整体拼接后尝试 `JSON.parse`（原始 JSON 字符串按任意位置切分）；
     * 2. 失败再按 key 拼接字符串值（Trae 逐 key 累积的形态：新片段若以已收集内容开头则替换）。
     */
    private fun mergeArgs(pieces: List<JsonElement>): JsonObject {
        val joined = pieces.joinToString("") { piece ->
            if (piece.isJsonPrimitive && piece.asJsonPrimitive.isString) piece.asString else piece.toString()
        }.trim()
        if (joined.isNotEmpty()) {
            val whole = runCatching { JsonParser.parseString(joined) }.getOrNull()
            if (whole != null && whole.isJsonObject) return whole.asJsonObject
        }
        val keys = LinkedHashMap<String, KeyPiece>()
        for (piece in pieces) {
            val obj: JsonObject = when {
                piece.isJsonObject -> piece.asJsonObject
                piece.isJsonPrimitive && piece.asJsonPrimitive.isString ->
                    runCatching { JsonParser.parseString(piece.asString) }.getOrNull()
                        ?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                else -> continue
            }
            for ((key, value) in obj.entrySet()) {
                val acc = keys.getOrPut(key) { KeyPiece() }
                if (value.isJsonPrimitive && value.asJsonPrimitive.isString) {
                    val v = value.asString
                    if (v.isEmpty()) continue
                    acc.isString = true
                    acc.text = if (acc.text.isNotEmpty() && v.startsWith(acc.text)) v else acc.text + v
                } else {
                    acc.raw = value
                }
            }
        }
        val out = JsonObject()
        for ((key, acc) in keys) {
            if (acc.isString) out.addProperty(key, acc.text) else acc.raw?.let { out.add(key, it) }
        }
        return out
    }

    private class KeyPiece {
        var isString = false
        var text = ""
        var raw: JsonElement? = null
    }

    // ------------------------------------------------------------------ 用量

    private fun combinedUsage(): JsonObject? {
        if (pendingUsage.isEmpty()) return null
        // 同一轮可能有多次 token_usage（逐次调用），prompt_tokens 相同的重复项只保留后者
        val each = pendingUsage.filterIndexed { i, u -> i + 1 >= pendingUsage.size || u.long("prompt_tokens") != pendingUsage[i + 1].long("prompt_tokens") }
        if (each.isEmpty()) return null
        fun promptOf(u: JsonObject) = u.long("prompt_tokens").takeIf { it != 0L } ?: u.long("input_tokens")
        fun completionOf(u: JsonObject) = u.long("completion_tokens").takeIf { it != 0L } ?: u.long("output_tokens")
        fun cacheReadOf(u: JsonObject) = u.long("cache_read_input_tokens")
            .takeIf { it != 0L } ?: u.long("cached_tokens").takeIf { it != 0L }
            ?: u.long("prompt_cache_hit_tokens")
        fun cacheCreateOf(u: JsonObject) = u.long("cache_creation_input_tokens")
        fun reasoningOf(u: JsonObject) = u.objOrNull("completion_tokens_details")?.long("reasoning_tokens")?.takeIf { it != 0L }
            ?: u.long("reasoning_tokens")

        val first = each.first()
        val prompt = promptOf(first)
        val completion = if (each.size == 1) completionOf(first) else each.sumOf { completionOf(it) }
        val cacheRead = each.sumOf { cacheReadOf(it) }
        val cacheCreate = each.sumOf { cacheCreateOf(it) }
        val reasoning = each.sumOf { reasoningOf(it) }
        return JsonObject().apply {
            addProperty("prompt_tokens", prompt)
            addProperty("completion_tokens", completion)
            addProperty("total_tokens", prompt + completion)
            addProperty("cache_read_input_tokens", cacheRead)
            addProperty("cache_creation_input_tokens", cacheCreate)
            addProperty("reasoning_tokens", reasoning)
        }
    }

    // ------------------------------------------------------------------ chunk

    private fun chunk(delta: JsonObject, finishReason: String?, usage: JsonObject? = null): String {
        val choice = JsonObject().apply {
            addProperty("index", 0)
            add("delta", delta)
            if (finishReason != null) addProperty("finish_reason", finishReason)
        }
        val obj = JsonObject().apply {
            addProperty("id", id)
            addProperty("object", "chat.completion.chunk")
            addProperty("created", created)
            addProperty("model", model)
            add("choices", JsonArray().apply { add(choice) })
            if (usage != null) add("usage", usage)
        }
        return "data: $obj\n\n"
    }

    companion object {
        private val errorGson = com.google.gson.Gson()
    }
}

/** agent-task 流内错误码 → 统一错误分类（供流内错误帧与 provider 决策共用）。 */
internal fun errorKindOf(code: Long, message: String): ErrorKind {
    val text = message.lowercase()
    if (code == 4011L || text.contains("access_rejected")) return ErrorKind.ENDPOINT_REJECTED
    return when (code) {
        1001L -> ErrorKind.SESSION_DEAD
        1005L -> ErrorKind.MODEL_LIMIT
        4008L -> ErrorKind.QUOTA
        4000105L -> ErrorKind.CLIENT
        else -> SoloStreamError(code, message).kind.toErrorKind()
    }
}

/**
 * 从已打开的 [BufferedReader] 逐行转换输出，并允许先输出已预读的 [initial] 片段。
 * 与 [dev.aigw.core.provider.LineTransformStream] 等价，区别是复用调用方已建好的 reader
 * （预缓冲阶段已经从该 reader 读掉若干行，不能再新建一个 reader）。
 */
internal class BufferedLineStream(
    private val reader: BufferedReader,
    private val transform: (String) -> List<String>,
    private val onFinish: () -> List<String> = { emptyList() },
    initial: List<String> = emptyList(),
) : InputStream() {
    private var pending: ByteArray = initial.joinToString("").toByteArray(Charsets.UTF_8)
    private var offset = 0
    private var finished = false

    private fun fill(): Boolean {
        while (offset >= pending.size) {
            if (finished) return false
            val line = reader.readLine()
            if (line == null) {
                finished = true
                pending = runCatching { onFinish().joinToString("") }.getOrDefault("").toByteArray(Charsets.UTF_8)
                offset = 0
                return pending.isNotEmpty()
            }
            pending = runCatching { transform(line).joinToString("") }
                .getOrDefault("")
                .toByteArray(Charsets.UTF_8)
            offset = 0
        }
        return true
    }

    override fun read(): Int {
        if (!fill()) return -1
        return pending[offset++].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val count = minOf(len, pending.size - offset)
        System.arraycopy(pending, offset, b, off, count)
        offset += count
        return count
    }

    override fun close() {
        runCatching { reader.close() }
    }
}

/** 把 agent-task 翻译出的 OpenAI SSE 文本聚合成一个 `chat.completion`（非流式 / 探测用）。 */
internal fun aggregateAgentTaskSse(sseText: String, model: String): String =
    OpenAiSseAggregator.aggregate(sseText.byteInputStream(Charsets.UTF_8), model)

/** 预缓冲之后的流式尾部泵：逐行解事件、记录业务错误并翻译输出。 */
internal class AgentTaskTailPump(
    private val parser: AgentTaskSseParser,
    private val translator: AgentTaskTranslator,
) {
    var failure: Pair<Long, String>? = null
        private set

    fun transform(line: String): List<String> {
        val event = parser.feed(line) ?: return emptyList()
        return handle(event)
    }

    private fun handle(event: AgentTaskRawEvent): List<String> {
        val error = event.failureOrNull()
        if (error != null) {
            failure = error
            if (event.name != "error") return translator.errorChunksFor(error.first, error.second)
        }
        return translator.accept(event)
    }

    fun onFinish(): List<String> {
        val out = ArrayList<String>()
        parser.flush()?.let { out.addAll(handle(it)) }
        out.addAll(translator.close())
        return out
    }

    fun drainRest(reader: BufferedReader): List<String> {
        val out = ArrayList<String>()
        while (true) {
            val line = reader.readLine() ?: break
            out.addAll(transform(line))
        }
        out.addAll(onFinish())
        return out
    }
}

/** agent-task 流内错误 → 对用户可读的一句人话（端点拒绝不复述上游内部码）。 */
internal fun agentTaskErrorMessage(kind: ErrorKind, message: String): String = when {
    kind == ErrorKind.ENDPOINT_REJECTED -> TraeErrors.ENDPOINT_REJECTED_MESSAGE
    message.isNotEmpty() -> message
    else -> "上游 agent 任务返回错误"
}
