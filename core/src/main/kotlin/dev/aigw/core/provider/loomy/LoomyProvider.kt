package dev.aigw.core.provider.loomy

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.AggregatedChatCall
import dev.aigw.core.provider.ACTION_TASKS
import dev.aigw.core.provider.AudioTranscriptionRequest
import dev.aigw.core.provider.AudioTranscriptionResult
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.isStreamingBody
import dev.aigw.core.provider.MediaCall
import dev.aigw.core.provider.OpenAiSseAggregator
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.ProviderTask
import dev.aigw.core.provider.ProviderTaskListView
import dev.aigw.core.provider.QuotaPack
import dev.aigw.core.provider.requestedModelOf
import dev.aigw.core.provider.SmsLoginSupport
import dev.aigw.core.provider.StreamFailureChatCall
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.util.asObjectOrNull
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.stringOrNull
import java.util.Base64

/**
 * Loomy（讯飞）免费积分通道。
 *
 * 上游 `/api/v1/chat/completions` 本身就是 OpenAI 兼容协议，所以这里几乎不做协议改写：
 * 选号 → 补认证/追踪头 → 转发 → 原样回传 SSE。需要注意上游对鉴权失败返回的是
 * **HTTP 200 + 业务码**（不是 4xx），必须按业务码判定，否则会把错误 JSON 当正常响应透传。
 */
class LoomyProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val pointsClient: LoomyPointsClient = LoomyPointsClient(),
    private val taskClient: LoomyTaskClient = LoomyTaskClient(),
    private val hooks: ProviderHooks = ProviderHooks(),
) : Provider, SmsLoginSupport, dev.aigw.core.provider.ConversationalTranscriber {

    override val id: String = ID
    override val displayName: String = "Loomy"
    override val authKind: AuthKind = AuthKind.SMS_CODE
    override val capabilities: Set<ProviderCapability> =
        setOf(ProviderCapability.CREDIT_REFRESH, ProviderCapability.TASKS)

    private val authClient = LoomyAuthClient(nowMillis = nowMillis)
    private val chatClient = LoomyChatClient()
    private val catalog = LoomyModelCatalog(nowMillis = nowMillis)

    // ------------------------------------------------------------------ 模型

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        val session = account?.let { parseOrNull(it)?.session }
        val models = catalog.models(session)
        return ProviderModelCatalogView(
            models = models.map {
                ProviderModel(
                    id = it.id,
                    name = it.name,
                    contextWindow = it.contextLength,
                    extra = buildMap {
                        if (it.reasoning) put("reasoning", "1")
                        if (it.toolCall) put("tool_call", "1")
                        if (it.attachment) put("attachment", "1")
                        if (it.audio) put("audio", "1")
                    },
                )
            },
            fromFallback = catalog.fromFallback,
            error = catalog.lastError,
        )
    }

    override fun invalidateModelCache() {
        catalog.invalidate()
    }

    override fun resolveModel(requested: String): String {
        val model = requested.trim()
        // 不设「供应商默认模型」：未指定或 auto 时取模型目录首项（最近一次成功拉到的清单）。
        if (model.isEmpty() || model == "auto") return catalog.firstModelId()
        // 去掉 `provider/model` 里的 provider 前缀
        return model.substringAfter('/').trim().ifEmpty { model }
    }

    override fun hosts(): List<String> = listOf("xfinfr.com", "xunfei.cn")

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val loomy = parseOrNull(account) ?: return FailedChatCall(401, "账号凭证无法解析")
        val model = resolveModel(requestedModelOf(openAiBody))
        val streaming = isStreamingBody(openAiBody)

        val call = try {
            chatClient.openStream(loomy, if (streaming) withIncludeUsage(openAiBody) else openAiBody)
        } catch (e: LoomyApiException) {
            return FailedChatCall(e.status, e.body)
        }
        if (call.status !in 200..299) {
            // 失败原文只进日志：调用记录里只留截断的错误体，排查 409 这类无描述状态码全靠这一行。
            hooks.onLog("Loomy 对话失败（HTTP ${call.status}）：${call.errorBody.take(500)}")
            return FailedChatCall(call.status, call.errorBody)
        }

        // 上游回 JSON：可能是正常非流式响应，也可能是「HTTP 200 + 业务错误码」
        if (!call.isEventStream) {
            val text = runCatching { call.stream?.use { it.readBytes().toString(Charsets.UTF_8) } }
                .getOrNull() ?: call.errorBody
            call.close()
            val code = LoomyErrors.extractCode(text)
            if (code.isNotEmpty() && code != LoomyConstants.CODE_OK) {
                val kind = LoomyErrors.fromStatus(200, text)
                return StreamFailureChatCall(
                    200,
                    UpstreamError(kind.toErrorKind(), LoomyErrors.extractMessage(text), 0),
                )
            }
            return AggregatedChatCall(200, text)
        }

        if (streaming) {
            return StreamingChatCall(200, call.stream!!) { call.close() }
        }
        val aggregated = try {
            OpenAiSseAggregator.aggregate(call.stream!!, model)
        } finally {
            call.close()
        }
        return AggregatedChatCall(200, aggregated)
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val kind = LoomyErrors.fromStatus(status, body)
        val exception = LoomyApiException(status, kind, body, LoomyErrors.extractCode(body))
        return UpstreamError(kind.toErrorKind(), exception.message ?: "上游错误")
    }

    /**
     * 语音转写：上游是 OpenAI 兼容协议，直接把音频作为 `input_audio` part 发给
     * **模型目录里声明了音频输入**的模型，让它逐字转写。
     *
     * 目录里没有音频模型、或上游其实不认这个 part 时，如实报错而不返回编造文本。
     */
    override val supportsAudioTranscription: Boolean get() = true

    override fun transcribeAudio(
        account: ProviderAccount,
        request: AudioTranscriptionRequest,
    ): MediaCall<AudioTranscriptionResult> {
        val loomy = parseOrNull(account) ?: return MediaCall.Failure(401, "账号凭证无法解析")
        val model = audioModelOf(request.model, account)
            ?: return MediaCall.Failure(
                400,
                "该账号的模型目录里没有声明音频输入的模型，无法用对话通道转写",
            )
        val instruction = buildString {
            append("把这段录音逐字转写成文本，只输出转写正文，不要解释、不要加标题或引言。")
            if (request.language.isNotEmpty()) append(" 录音语言是 ${request.language}。")
            if (request.prompt.isNotEmpty()) append(" 上下文提示：${request.prompt}")
        }
        val body = JsonObject().apply {
            addProperty("model", model)
            addProperty("stream", true)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    add("content", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("type", "input_audio")
                            add("input_audio", JsonObject().apply {
                                addProperty("data", Base64.getEncoder().encodeToString(request.audio))
                                addProperty("format", request.mimeType.substringAfter('/', "wav").ifEmpty { "wav" })
                            })
                        })
                        add(JsonObject().apply {
                            addProperty("type", "text")
                            addProperty("text", instruction)
                        })
                    })
                })
            })
        }.toString()

        val call = try {
            chatClient.openStream(loomy, body)
        } catch (e: LoomyApiException) {
            return MediaCall.Failure(e.status, e.body)
        }
        if (call.status !in 200..299) {
            val errorBody = call.errorBody
            call.close()
            return MediaCall.Failure(call.status, errorBody)
        }
        val text = try {
            if (call.isEventStream) {
                readTranscriptionStream(call.stream)
            } else {
                val raw = call.stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                // 上游「HTTP 200 + 业务错误码」：不能当成功
                val code = LoomyErrors.extractCode(raw)
                if (code.isNotEmpty() && code != LoomyConstants.CODE_OK) {
                    return MediaCall.Failure(200, LoomyErrors.extractMessage(raw))
                }
                runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
                    ?.arrayOrNull("choices")?.firstOrNull()?.asObjectOrNull()
                    ?.objOrNull("message")?.stringOrNull("content").orEmpty()
            }
        } catch (e: Exception) {
            return MediaCall.Failure(0, e.message ?: "读取上游响应失败")
        } finally {
            call.close()
        }
        if (text.isBlank()) return MediaCall.Failure(502, "上游未返回转写文本")
        return MediaCall.Success(AudioTranscriptionResult(text = text.trim(), language = request.language))
    }

    /** 只在模型目录真的声明了音频输入时才选中；不靠模型名猜。 */
    private fun audioModelOf(requested: String, account: ProviderAccount): String? {
        val audioCapable = catalog.models(parseOrNull(account)?.session).filter { it.audio }
        val model = requested.trim().removePrefix("models/").trim()
        if (model.isNotEmpty()) {
            audioCapable.firstOrNull { it.id.equals(model, ignoreCase = true) }?.let { return it.id }
        }
        return audioCapable.firstOrNull()?.id
    }

    private fun readTranscriptionStream(stream: java.io.InputStream?): String {
        if (stream == null) return ""
        val text = StringBuilder()
        stream.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload.isEmpty() || payload == "[DONE]") continue
                val obj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: continue
                obj.arrayOrNull("choices")?.firstOrNull()?.asObjectOrNull()
                    ?.objOrNull("delta")?.stringOrNull("content")?.let { text.append(it) }
            }
        }
        return text.toString()
    }

    // ------------------------------------------------------------------ 额度 / 动作

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val loomy = parseOrNull(account)
            ?: throw IllegalStateException("账号凭证无法解析，请重新登录")
        return try {
            val snapshot = pointsClient.balance(loomy.session)
            // 对话扣的是当日赠送账本（实测会随消耗下降），而 balance 字段是永久账本不动；
            // 可用总余额 = 主账本 + 当日剩余，两者都来自 records。
            // 当日剩余的取值必须与 creditPacks 的「当日赠送」行完全一致：
            // 上游实测只回 dailyBalance 不回 dailyRemainingPoints，这里漏兑底就会出现
            // 「额度包有 2992、余额还是一万」的不同步（0.1.83 就是这个 bug）。
            // （Web 版的 /api/auth/points-summary 在桌面端 base 下实测 404，不要再用。）
            val daily = when {
                snapshot.dailyRemaining >= 0 -> snapshot.dailyRemaining
                snapshot.dailyBalance >= 0 -> snapshot.dailyBalance
                else -> 0L
            }
            CreditInfo(
                balance = snapshot.balance + daily,
                known = snapshot.known,
                detail = when {
                    snapshot.known -> "${snapshot.source}=${snapshot.balance}，当日剩余=${formatOrDash(if (daily > 0) daily else -1L)}"
                    // 两个账本都没拿到数：带响应片段，便于区分 session 失效与接口口径变化
                    else -> "未取到余额（响应片段：${snapshot.personalRaw.take(120)}）"
                },
            )
        } catch (e: LoomyApiException) {
            CreditInfo(0, known = false, detail = e.message ?: "刷新积分失败")
        } catch (e: Exception) {
            CreditInfo(0, known = false, detail = e.message ?: "刷新积分失败")
        }
    }

    /** Loomy 没有「额度包」，但有两个账本（个人/团队）与当日赠送额度，都列出来。 */
    override fun creditPacks(account: ProviderAccount): List<QuotaPack> {
        val loomy = parseOrNull(account)
            ?: throw IllegalStateException("账号凭证无法解析，请重新登录")
        return try {
            val snapshot = pointsClient.balance(loomy.session)
            buildList {
                if (snapshot.personal >= 0) {
                    add(QuotaPack(name = "个人积分", group = "个人", remain = snapshot.personal))
                }
                if (snapshot.team >= 0) {
                    add(QuotaPack(name = "团队积分", group = "团队", remain = snapshot.team))
                }
                // 官方 Web 版读的是 dailyBalance；桌面 records 可能只回 dailyRemainingPoints，两者任一存在都列出
                val dailyRemain = when {
                    snapshot.dailyRemaining >= 0 -> snapshot.dailyRemaining
                    snapshot.dailyBalance >= 0 -> snapshot.dailyBalance
                    else -> -1L
                }
                if (dailyRemain >= 0) {
                    add(
                        QuotaPack(
                            name = "当日赠送",
                            group = "每日",
                            limit = snapshot.dailyLimit.coerceAtLeast(0),
                            used = snapshot.dailyConsumed.coerceAtLeast(0),
                            remain = dailyRemain,
                        ),
                    )
                }
            }
        } catch (e: Exception) {
            // 同上：额度包拉不到时留原因，不让「失败」与「本来就没有」混淆
            hooks.onLog("Loomy 拉取额度包失败：${e.message ?: "未知错误"}")
            emptyList()
        }
    }

    /**
     * 新手任务明细（只读，不发任何写操作）。
     *
     * Loomy 的任务只有「完成 / 未完成」两态，没有进度与目标，这里映射成 target=1、current=0|1：
     * 于是 UI 的「已完成」判定（进度达标或已领取）与真实状态一致，也顺带把每条任务的积分当奖励展示。
     */
    override fun taskList(account: ProviderAccount): ProviderTaskListView? {
        val loomy = parseOrNull(account) ?: return null
        return try {
            val snapshot = taskClient.tasks(loomy.session)
            ProviderTaskListView(
                tasks = snapshot.tasks.map { task ->
                    ProviderTask(
                        code = task.key,
                        title = task.title,
                        current = if (task.completed) 1L else 0L,
                        target = 1L,
                        rewardCredit = task.points.toLong(),
                    )
                },
            )
        } catch (e: Exception) {
            ProviderTaskListView(emptyList(), error = e.message ?: "拉取任务列表失败")
        }
    }

    override fun performAction(
        account: ProviderAccount,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult {
        val loomy = parseOrNull(account) ?: return ProviderActionResult.failure("账号凭证无法解析")
        return try {
            when (action) {
                ACTION_REDEEM_INVITE -> {
                    val code = payload.get("inviteCode")?.asString.orEmpty().trim()
                    if (code.isEmpty()) return ProviderActionResult.failure("邀请码不能为空")
                    pointsClient.activate(loomy.session, code)
                    ProviderActionResult.success("邀请码兑换成功")
                }

                ACTION_REDEEM_CODE -> {
                    val code = payload.get("code")?.asString.orEmpty().trim()
                    if (code.isEmpty()) return ProviderActionResult.failure("兑换码不能为空")
                    pointsClient.redeemCode(loomy.session, code)
                    ProviderActionResult.success("兑换码兑换成功")
                }

                ACTION_COMPLETE_TASK -> {
                    val key = payload.get("key")?.asString.orEmpty()
                    val result = taskClient.complete(loomy.session, key)
                    val title = LoomyTaskClient.titleOf(key)
                    if (result.alreadyCompleted) {
                        ProviderActionResult.success("$title：此前已完成")
                    } else {
                        ProviderActionResult.success("$title：已完成")
                    }
                }

                // 认通用动作名 ACTION_TASKS：UI 的「一键完成新手任务」与批量任务传的都是它。
                // 从前只认私有的 complete_all_tasks，于是两者都落到 unsupported，
                // 用户看到「该供应商不支持「tasks」」。
                ACTION_TASKS -> {
                    val pending = taskClient.tasks(loomy.session).tasks.filter { !it.completed }
                    if (pending.isEmpty()) return ProviderActionResult.success("所有任务都已完成")
                    // 逐条提交：任务本身对应真实动作（首次对话、生成 PPT 等），服务端会校验，
                    // 单条被拒不该中断整批、更不该把已经完成的那几条一起丢掉。
                    val done = ArrayList<String>(pending.size)
                    val failed = ArrayList<String>()
                    for (task in pending) {
                        runCatching { taskClient.complete(loomy.session, task.key) }
                            .onSuccess { result ->
                                done.add("${task.title}（${if (result.alreadyCompleted) "此前已完成" else "已完成"}）")
                            }
                            .onFailure { e -> failed.add("${task.title}（${e.message ?: "失败"}）") }
                    }
                    val message = buildString {
                        if (done.isNotEmpty()) append(done.joinToString("；"))
                        if (failed.isNotEmpty()) {
                            if (isNotEmpty()) append("；")
                            append("未能完成：").append(failed.joinToString("；"))
                        }
                    }
                    ProviderActionResult(failed.isEmpty(), message)
                }

                else -> ProviderActionResult.unsupported(action)
            }
        } catch (e: LoomyApiException) {
            ProviderActionResult.failure(e.message ?: "操作失败")
        } catch (e: Exception) {
            ProviderActionResult.failure(e.message ?: "操作失败")
        }
    }

    // ------------------------------------------------------------------ 登录

    override fun sendSmsCode(phone: String, ccode: String): String {
        val normalized = phone.trim()
        validatePhone(normalized, ccode)
        return authClient.sendSmsCode(normalized, ccode)
    }

    override fun loginBySmsCode(
        phone: String,
        code: String,
        msgid: String,
        ccode: String,
    ): ProviderAccount {
        val account = authClient.loginBySmsCode(phone.trim(), code.trim(), msgid, ccode)
        var nickname = ""
        runCatching { nickname = authClient.nicknameOf(authClient.getUserInfo(account.session)) }
        // 上游没给 userid 时退回手机号当 uid，账号至少可用且可重复登录覆盖
        val uid = account.uid.ifEmpty { account.phone }
        return toProviderAccount(account.copy(uid = uid, nickname = nickname))
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 校验手机号。
     *
     * 大陆号严格要求 11 位；其它国家码只校验位数区间——
     * 各国家号码长度不一（香港 8 位、日本 10 位…），写死大陆规则会把它们全挡掉。
     */
    private fun validatePhone(phone: String, ccode: String) {
        val pattern = if (ccode == LoomyConstants.DEFAULT_CCODE) CN_PHONE else GENERIC_PHONE
        if (!pattern.matches(phone)) {
            throw IllegalArgumentException(
                if (ccode == LoomyConstants.DEFAULT_CCODE) "手机号格式不正确（大陆号码为 11 位）"
                else "手机号格式不正确（当前国家码 +$ccode，应为 4–15 位数字）",
            )
        }
    }

    private fun toProviderAccount(account: LoomyAccount): ProviderAccount =
        ProviderAccount(id, account.uid, account.nickname, account.toJson().toString())

    private fun parseOrNull(account: ProviderAccount): LoomyAccount? =
        runCatching { LoomyAccount.parse(account.secret) }.getOrNull()

    companion object {
        const val ID = "loomy"

        /** Loomy 的 provider 专属动作，UI 组件与 provider 约定一致。 */
        const val ACTION_REDEEM_INVITE = "redeem_invite"
        const val ACTION_REDEEM_CODE = "redeem_code"
        const val ACTION_COMPLETE_TASK = "complete_task"

        /** 中国大陆手机号：11 位、1 开头。 */
        private val CN_PHONE = Regex("1[3-9]\\d{9}")

        /** 其它地区比较宽松：4–15 位纯数字（国际号码标准上限是 15 位）。 */
        private val GENERIC_PHONE = Regex("\\d{4,15}")
    }

}

internal fun LoomyErrorKind.toErrorKind(): ErrorKind = when (this) {
    LoomyErrorKind.SESSION_DEAD -> ErrorKind.SESSION_DEAD
    LoomyErrorKind.QUOTA -> ErrorKind.QUOTA
    LoomyErrorKind.SOFT_RATE -> ErrorKind.SOFT_RATE
    LoomyErrorKind.NOT_FOUND -> ErrorKind.NOT_FOUND
    LoomyErrorKind.CLIENT -> ErrorKind.CLIENT
    LoomyErrorKind.SERVER -> ErrorKind.SERVER
    LoomyErrorKind.NETWORK -> ErrorKind.NETWORK
}

/** 当日剩余额度未知（-1 哨兵值）时显示破折号。 */
private fun formatOrDash(value: Long): String = if (value < 0) "—" else value.toString()
