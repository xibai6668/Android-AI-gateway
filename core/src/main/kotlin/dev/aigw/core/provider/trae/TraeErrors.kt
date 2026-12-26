package dev.aigw.core.provider.trae

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.util.long
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str

/** 上游返回的业务错误分类，决定重试策略、换号/切换供应商与硬禁用。 */
enum class TraeErrorKind {
    /** 1005：套餐权益拒绝，**模型级**——换号无用、换模型立刻可用。 */
    MODEL_LIMIT,

    /** 4008：账号级额度不足，等重置或签到。 */
    PLAN_LIMIT,

    /** 4011 / 429：触发限流，可退避重试。 */
    SOFT_RATE,

    /**
     * HTTP 403 + `access_rejected`：上游对该客户端形态 / 端点的拒绝。
     * 换号、换设备、重登、刷新 token 都无效；不是账号问题，也不是限流。
     */
    ENDPOINT_REJECTED,

    /** 1001 / HTTP 401：凭证失效，必须重新登录。 */
    SESSION_DEAD,

    /** HTTP 404：上游路由不存在，可重试且不累计错误次数。 */
    NOT_FOUND,

    /** 参数或模型不合法（如 4001），通常是客户端问题。 */
    CLIENT,

    /** 上游 5xx。 */
    SERVER,
}

/** SSE 流内的 `event:error` 业务错误。 */
class SoloStreamError(val code: Long, val message: String) {
    val kind: TraeErrorKind
        get() {
            // 流内错误也可能带端点级拒绝的原文（`access_rejected [U002]`）且 code 同样是 4011；
            // 必须先判它，否则落到 4011 分支会被判成限流，对客文案也变成「上游限流」。
            if (message.contains("access_rejected", ignoreCase = true)) return TraeErrorKind.ENDPOINT_REJECTED
            return when (code) {
                1001L -> TraeErrorKind.SESSION_DEAD
                1005L -> TraeErrorKind.MODEL_LIMIT
                4008L -> TraeErrorKind.PLAN_LIMIT
                4011L -> TraeErrorKind.SOFT_RATE
                else -> TraeErrorKind.CLIENT
            }
        }

    /** 对客文案：端点拒绝给 [TraeErrors.ENDPOINT_REJECTED_MESSAGE]，其余用上游原话。 */
    fun userMessage(): String = when (kind) {
        TraeErrorKind.ENDPOINT_REJECTED -> TraeErrors.ENDPOINT_REJECTED_MESSAGE
        else -> message.ifEmpty { "上游流内错误" }
    }

    override fun toString(): String = "solo error code=$code msg=$message"
}

/**
 * 上游 HTTP 层的错误。
 *
 * `message` 刻意写成**用户能直接看懂**的一句话（上游原话优先，否则按状态码分类），
 * 因为上层会把它直接当提示文案用。曾经这里是 `upstream http 200 kind=CLIENT body=...`
 * 这种调试格式，结果原样弹给了用户（“upstream http 200 kind=CLIENT body=活动暂不可用”）。
 * 调试细节仍可通过 [debugSummary] / [body] / [kind] 拿到。
 */
class TraeHttpException(
    val status: Int,
    val kind: TraeErrorKind,
    val body: String,
    val upstreamCode: Long = 0L,
) : Exception(userMessage(status, kind, body, upstreamCode)) {

    /** 写日志用的单行摘要，包含分类与响应片段。 */
    fun debugSummary(): String = "upstream http $status kind=$kind " +
        (if (upstreamCode != 0L) "code=$upstreamCode " else "") +
        "body=${body.take(500)}"

    private companion object {
        /**
         * 优先用上游返回的人类可读文案（`message`/`msg`/`error`），
         * 拿不到再回退到按分类的中文说明。
         */
        fun userMessage(status: Int, kind: TraeErrorKind, body: String, code: Long): String {
            // 端点级拒绝：上游原话只是 access_rejected [U002] 这类内部码，直接给出能看懂的说明
            if (kind == TraeErrorKind.ENDPOINT_REJECTED) return TraeErrors.ENDPOINT_REJECTED_MESSAGE
            val upstream = TraeErrors.extractMessage(body).trim()
            // 只接受「看起来像人话」的上游消息。extractMessage 找不到 message/msg 字段时
            // 会回退返回原始 body（那是给日志用的），直接展示会把 {"code":4008} 这种 JSON 弹给用户。
            if (isHumanReadable(upstream)) return upstream
            return when (code) {
                1001L -> "凭证已失效，需要重新登录"
                1005L -> "该模型当前不可用（套餐权益拒绝），换其它模型或等重置"
                4008L -> "额度已耗尽，等每日重置或签到"
                4011L -> "请求过于频繁，已被上游限流"
                9074L -> "签到被拒：设备指纹未通过校验"
                4001L -> "模型或客户端版本不被上游接受"
                else -> when (kind) {
                    TraeErrorKind.ENDPOINT_REJECTED -> TraeErrors.ENDPOINT_REJECTED_MESSAGE
                    TraeErrorKind.SESSION_DEAD -> "凭证已失效，需要重新登录"
                    TraeErrorKind.MODEL_LIMIT -> "该模型当前不可用（套餐权益拒绝），换其它模型或等重置"
                    TraeErrorKind.PLAN_LIMIT -> "额度已耗尽，等每日重置或签到"
                    TraeErrorKind.SOFT_RATE -> "请求过于频繁，已被上游限流"
                    TraeErrorKind.NOT_FOUND -> "上游接口不存在"
                    TraeErrorKind.SERVER -> "上游服务异常（HTTP $status）"
                    TraeErrorKind.CLIENT -> "上游拒绝了本次请求（HTTP $status）"
                }
            }
        }

        /**
         * 判断一段文本是否适合直接展示给用户：
         * 非空、长度合理，且不是 JSON/HTML 这类结构化报文片段。
         */
        fun isHumanReadable(text: String): Boolean {
            if (text.isEmpty() || text.length > 200) return false
            if (text.startsWith("{") || text.startsWith("[") || text.startsWith("<")) return false
            return true
        }
    }
}

object TraeErrors {

    const val ENDPOINT_REJECTED_MESSAGE =
        "Trae 拒绝了本客户端的对话通道（上游端点风控），换号或重新登录都无效；请等待上游放开或改用其它供应商"

    /** 按 HTTP 状态码 + 响应体里的业务 code 判断错误类别。 */
    fun fromStatus(status: Int, body: String): TraeErrorKind {
        // 端点级拒绝必须先判定：它同样带 4011，落到 4011 分支会被误判成限流，
        // 导致网关冷却账号、换号重试（换号换设备都无效）。
        if (isEndpointRejected(status, body)) return TraeErrorKind.ENDPOINT_REJECTED
        val code = extractCode(body)
        return when {
            status == 401 -> TraeErrorKind.SESSION_DEAD
            status == 404 -> TraeErrorKind.NOT_FOUND
            status == 429 -> TraeErrorKind.SOFT_RATE
            status in 500..599 -> TraeErrorKind.SERVER
            status in 400..499 -> when (code) {
                1001L, 20101L -> TraeErrorKind.SESSION_DEAD
                1005L -> TraeErrorKind.MODEL_LIMIT
                4008L -> TraeErrorKind.PLAN_LIMIT
                4011L -> TraeErrorKind.SOFT_RATE
                else -> TraeErrorKind.CLIENT
            }
            else -> TraeErrorKind.CLIENT
        }
    }

    /**
     * 是否是端点级拒绝：只认 `status == 403` + JSON 对象 body 里
     * `message` / `msg` / `error.message` 任一非空字符串含 `access_rejected`（忽略大小写）。
     *
     * 不硬编码 `[U002]` 后缀：上游后缀（U001/U002…）会变。裸 `{"code":4011}`、
     * 429/401/500 同文案、HTML/WAF 页、`invalid token` 都不算。
     */
    fun isEndpointRejected(status: Int, body: String): Boolean {
        if (status != 403 || body.isEmpty()) return false
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return false
        val candidates = listOf(
            obj.get("message"),
            obj.get("msg"),
            obj.objOrNull("error")?.get("message"),
        )
        for (element in candidates) {
            if (element == null || element.isJsonNull || !element.isJsonPrimitive) continue
            if (!element.asJsonPrimitive.isString) continue
            val text = element.asString
            if (text.isNotEmpty() && text.contains("access_rejected", ignoreCase = true)) return true
        }
        return false
    }

    /** 从响应体里取业务 code，取不到返回 0。 */
    fun extractCode(body: String): Long {
        if (body.isEmpty()) return 0L
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return 0L
        val direct = obj.long("code")
        if (direct != 0L) return direct
        return obj.objOrNull("data")?.long("code") ?: 0L
    }

    /** 从响应体里取可读的错误消息。 */
    fun extractMessage(body: String): String {
        if (body.isEmpty()) return ""
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return body.take(300)
        for (key in listOf("message", "msg", "error_msg", "error")) {
            val v = obj.str(key)
            if (v.isNotEmpty()) return v
        }
        val data: JsonObject? = obj.objOrNull("data")
        if (data != null) {
            for (key in listOf("message", "msg")) {
                val v = data.str(key)
                if (v.isNotEmpty()) return v
            }
        }
        return body.take(300)
    }
}
