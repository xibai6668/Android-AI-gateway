package dev.aigw.core.provider.trae

import java.io.InputStream

/** 一次对话调用的上游响应：2xx 时 [stream] 非空，否则 [errorBody] 非空。 */
class TraeChatCall(
    val status: Int,
    val stream: InputStream?,
    val errorBody: String,
    /** 非流式响应（错误体 / 非 SSE 200）持有的连接，关闭时一并断开，避免 socket 泄漏。 */
    private val conn: java.net.HttpURLConnection? = null,
) : AutoCloseable {
    override fun close() {
        stream?.close()
        conn?.disconnect()
    }
}

/** SOLO 对话通道客户端。请求体改写交给 [TraePayload]。 */
class TraeChatClient(
    private val version: TraeVersion,
    private val host: String,
    private val idleTimeoutMs: Int = TraeHttp.STREAM_IDLE_TIMEOUT_MS,
    /**
     * `create_agent_task` 的 AES-256-GCM 根密钥（32 字节），由使用者自行提供。
     * 缺省为 null：该通道不可用（不硬编码、不编造密钥）。
     */
    private val agentTaskKey: () -> ByteArray? = { null },
    private val clock: () -> Long = ::nowSeconds,
) {

    /**
     * 发起 `llm_utils_chat`。返回的对象里 [TraeChatCall.stream] 是 SOLO 的 SSE 原始字节流，
     * 调用方负责解析与关闭。
     *
     * 上游 200 但没回 event-stream（签名失效时常直接回 JSON 错误体）时，
     * 不能把非 SSE 字节流交给 SSE 解析器——那会被静默忽略成「成功但零输出」。
     */
    fun openStream(account: TraeAccount, openAiBody: String): TraeChatCall {
        val payload = TraePayload.prepare(openAiBody)
        val conn = TraeHttp.post(
            url = host + TraeConstants.EP_CHAT,
            body = payload,
            connectTimeoutMs = TraeHttp.CONNECT_TIMEOUT_MS,
            readTimeoutMs = idleTimeoutMs,
        ) { TraeHeaders.solo(it, account, version, stream = true) }

        val status = conn.responseCode
        if (status >= 400) {
            val raw = TraeHttp.readBody(conn)
            return TraeChatCall(status, null, raw, conn)
        }
        val contentType = conn.contentType.orEmpty()
        if (!contentType.contains("event-stream", ignoreCase = true)) {
            val raw = TraeHttp.readBody(conn)
            return TraeChatCall(
                status,
                null,
                "上游未返回 SSE 流（Content-Type: ${contentType.ifEmpty { "—" }}）：${raw.trim().take(200).ifEmpty { "<空响应>" }}",
                conn,
            )
        }
        return TraeChatCall(status, conn.inputStream, "")
    }

    /** `create_agent_task` 通道是否已配置可用密钥（必须为 32 字节）。 */
    fun agentTaskAvailable(): Boolean = agentTaskKey()?.size == 32

    /**
     * 发起 `create_agent_task`（官方桌面客户端协议）：请求体 AES-256-GCM 加密，
     * 随机 8 字节 salt 走 `X-Request-Pin`、unix 秒走 `X-Requested-At`（同时是 AAD）。
     * 返回的 [TraeChatCall.stream] 是上游原始 SSE 字节流，由调用方解析与关闭。
     */
    fun openAgentTaskStream(account: TraeAccount, plainJson: String): TraeChatCall {
        val key = agentTaskKey()
        if (key == null || key.size != 32) {
            return TraeChatCall(0, null, "未配置 create_agent_task 密钥（需 32 字节根密钥，由使用者自行提供）")
        }
        val at = clock()
        val sealed = TraeAgentTaskCrypto.seal(
            rootKey = key,
            plaintext = plainJson.toByteArray(Charsets.UTF_8),
            salt = TraeAgentTaskCrypto.randomBytes(8),
            nonce = TraeAgentTaskCrypto.randomBytes(12),
            atSeconds = at,
        )
        val conn = TraeHttp.post(
            url = host + TraeAgentTask.EP_AGENT_TASK,
            body = sealed.body,
            connectTimeoutMs = TraeHttp.CONNECT_TIMEOUT_MS,
            readTimeoutMs = idleTimeoutMs,
        ) { TraeHeaders.agentTask(it, account, version, sealed.pin, sealed.at) }

        val status = conn.responseCode
        if (status >= 400) {
            val raw = TraeHttp.readBody(conn)
            return TraeChatCall(status, null, raw, conn)
        }
        val contentType = conn.contentType.orEmpty()
        if (!contentType.contains("event-stream", ignoreCase = true)) {
            val raw = TraeHttp.readBody(conn)
            return TraeChatCall(
                status,
                null,
                "上游未返回 SSE 流（Content-Type: ${contentType.ifEmpty { "—" }}）：${raw.trim().take(200).ifEmpty { "<空响应>" }}",
                conn,
            )
        }
        return TraeChatCall(status, conn.inputStream, "")
    }

    /** 拉取模型目录（`get_detail_param`）。 */
    fun fetchModels(account: TraeAccount): List<TraeModel> {
        val body = TraePayloadModels.requestBody()
        val conn = TraeHttp.post(
            url = host + TraeConstants.EP_MODELS,
            body = body,
            connectTimeoutMs = TraeHttp.CONNECT_TIMEOUT_MS,
            readTimeoutMs = TraeHttp.READ_TIMEOUT_MS,
        ) { TraeHeaders.solo(it, account, version, stream = false) }

        val status = conn.responseCode
        val raw = try {
            TraeHttp.readBody(conn)
        } finally {
            // 目录是非流式请求：读完就断开，异常路径也不能漏
            conn.disconnect()
        }
        if (status >= 400) {
            throw TraeHttpException(status, TraeErrors.fromStatus(status, raw), raw, TraeErrors.extractCode(raw))
        }
        return TraePayloadModels.parse(raw)
    }
}
