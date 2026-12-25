package dev.aigw.core.usage

import dev.aigw.core.security.PrivacyRedactor
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 一份诊断包的输入：全部由调用方从引擎与 Android 侧取来，core 只负责脱敏、拼装与压缩。 */
data class DiagnosticInput(
    /** 参与排障的环境信息（版本、机型、设置摘要等），逐行「键：值」。 */
    val environment: List<Pair<String, String>>,
    /** 请求日志（最新在前，来自 [RequestLog.lines]）。 */
    val logLines: List<LogLine>,
    /** 崩溃堆栈原文，可多条（来自 `CrashReporter`）。 */
    val crashes: List<String>,
    /** 近期调用记录，用于生成摘要表；不含请求/响应原文。 */
    val calls: List<CallRecord>,
    /** 供应商 × 模型的健康窗口快照（来自 `ModelHealthWindow.snapshot`）。 */
    val health: Map<String, Map<String, Any>>,
    /** 用户填写的现象描述。 */
    val description: String = "",
    val nowMillis: Long = System.currentTimeMillis(),
)

/** 生成结果：ZIP 字节与可直接粘进 Issue 的摘要文案。 */
data class DiagnosticReport(
    val zipFileName: String,
    val zipBytes: ByteArray,
    /** 预览用：包里每个文件的「文件名 → 内容」，顺序与 ZIP 内一致。 */
    val files: List<Pair<String, String>>,
    /** Issue 正文（Markdown），不含任何日志正文。 */
    val issueBody: String,
) {
    val zipSizeBytes: Int get() = zipBytes.size

    /** 日志文件里的非空行数（预览页展示用）。 */
    val logLines: Int by lazy {
        files.firstOrNull { it.first == DiagnosticReportBuilder.FILE_LOGS }
            ?.second?.lineSequence()?.count { it.isNotEmpty() } ?: 0
    }
}

/**
 * 诊断包：把「用户自己说不清、作者又必须要」的运行现场整理成一个可附件上传的 ZIP。
 *
 * 三条硬约束：
 * 1. **只放日志与摘要，不放请求/响应原文**。调用原文里有用户的提示词与模型回复，
 *    对排障的价值远低于它带来的隐私代价；需要原文时让用户自己贴那一条。
 * 2. **一切文本先脱敏再入包**。走 [PrivacyRedactor.redactPlainText]，与出网脱敏同一套规则，
 *    并额外按用户实际存在的密钥值精确抹除——网关密钥（`sk-gw-…`）与自定义上游密钥
 *    都不具备现有规则能识别的固定前缀，只靠正则必然漏。
 * 3. **不联网**。生成、预览、压缩全在本地，发不发、发到哪由用户在系统分享面板里决定。
 *
 * 之所以打包而不是直接拼一段长文本外发：GitHub 新 Issue 的 URL 有长度上限
 * （浏览器与 GitHub 都会在 8K 附近截断），几百条日志根本塞不进去；主流做法
 * （Hiddify、pixel-volte-patch 等）同样是「预填一句摘要 + 让用户手动附上 zip」。
 */
object DiagnosticReportBuilder {

    const val FILE_ENVIRONMENT = "environment.txt"
    const val FILE_LOGS = "logs.txt"
    const val FILE_CALLS = "calls.txt"
    const val FILE_HEALTH = "health.txt"
    const val FILE_CRASH = "crash.txt"
    const val FILE_README = "README.txt"

    /** 单个文件的内容上限：手机上一份诊断包不该超过几 MB，超出部分截断并注明。 */
    private const val MAX_LOG_CHARS = 400_000
    private const val MAX_CRASH_CHARS = 200_000
    private const val MAX_CALLS = 200

    private val TIME_FORMAT = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val FILE_STAMP = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    /**
     * 生成诊断报告。
     *
     * @param secrets 需要精确抹除的敏感值（客户端密钥、自定义供应商 API Key、网关 API Key）；
     *   空串会被忽略。它们以「原文 → 占位符」方式整体替换，不做任何形态推断。
     */
    fun build(input: DiagnosticInput, secrets: List<String> = emptyList()): DiagnosticReport {
        val redactor = PrivacyRedactor()
        val scrubber = Scrubber(redactor, secrets)
        val now = input.nowMillis

        val environment = buildString {
            appendLine("ai-gateway 诊断包")
            appendLine("生成时间：${TIME_FORMAT.format(Date(now))}")
            appendLine()
            for ((key, value) in input.environment) {
                appendLine("$key：${scrubber.apply(value)}")
            }
        }

        val logs = buildString {
            appendLine("# 请求日志（最新在前，共 ${input.logLines.size} 条）")
            appendLine("# 已按脱敏规则处理：密钥、邮箱、手机号、身份证、银行卡替换为 __AIGW_xxxxxxxx__")
            appendLine()
            var budget = MAX_LOG_CHARS
            for (line in input.logLines) {
                if (budget <= 0) {
                    appendLine("…（已达单文件上限，剩余 ${input.logLines.size} 条中的其余部分被截断）")
                    break
                }
                val rendered = line.render()
                val text = scrubber.apply(rendered)
                appendLine(text)
                budget -= text.length + 1
            }
        }

        val calls = buildString {
            appendLine("# 近期调用摘要（不含请求/响应原文，共 ${minOf(input.calls.size, MAX_CALLS)} 条）")
            appendLine("# 时间 | 供应商 | 模型 | 状态 | HTTP | 尝试 | 耗时 | TTFB | tokens | 错误")
            appendLine()
            for (record in input.calls.take(MAX_CALLS)) {
                appendLine(callLine(record, scrubber))
            }
        }

        val health = buildString {
            appendLine("# 供应商 × 模型 近期健康（最近 ${dev.aigw.core.usage.ModelHealthWindow.DEFAULT_CAPACITY} 次）")
            appendLine()
            if (input.health.isEmpty()) {
                appendLine("（本轮运行还没有样本）")
            }
            for ((key, values) in input.health) {
                appendLine("[$key]")
                for ((name, value) in values) {
                    appendLine("  $name = ${scrubber.apply(value.toString())}")
                }
            }
        }

        val crash = buildString {
            appendLine("# 崩溃堆栈（共 ${input.crashes.size} 份，最新在前）")
            appendLine()
            if (input.crashes.isEmpty()) {
                appendLine("（没有崩溃记录）")
            }
            var budget = MAX_CRASH_CHARS
            input.crashes.forEachIndexed { index, text ->
                if (budget <= 0) return@forEachIndexed
                val body = scrubber.apply(text).take(maxOf(budget, 0))
                appendLine("<<< 第 ${index + 1} 份 >>>")
                appendLine(body.trimEnd())
                appendLine()
                budget -= body.length
            }
        }

        val readme = buildString {
            appendLine("这是 ai-gateway 生成的诊断包，用于排查问题。")
            appendLine()
            appendLine("内容：")
            appendLine("  $FILE_ENVIRONMENT  版本、设备、设置摘要")
            appendLine("  $FILE_LOGS         网关运行日志（最新在前）")
            appendLine("  $FILE_CALLS        近期调用摘要（不含请求/响应原文）")
            appendLine("  $FILE_HEALTH       供应商 × 模型 的健康窗口")
            appendLine("  $FILE_CRASH        崩溃堆栈（如有）")
            appendLine()
            appendLine("隐私说明：")
            appendLine("  · 已按内置规则抹除密钥、邮箱、手机号、身份证与银行卡号，以及本机配置里的密钥原文；")
            appendLine("  · 不包含对话请求/响应正文、账号凭证（token）与完整 API Key；")
            appendLine("  · 仍可能残留设备型号、系统版本、自定义供应商的域名等信息，提交前请自行检查。")
        }

        val files = listOf(
            FILE_ENVIRONMENT to environment,
            FILE_LOGS to logs,
            FILE_CALLS to calls,
            FILE_HEALTH to health,
            FILE_CRASH to crash,
            FILE_README to readme,
        )

        return DiagnosticReport(
            zipFileName = "aigw-diagnostics-${FILE_STAMP.format(Date(now))}.zip",
            zipBytes = zip(files),
            files = files,
            issueBody = issueBody(input, scrubber),
        )
    }

    /** Issue 正文只放摘要，不放日志：正文要塞进 URL，且贴到公开仓库前用户应先自己看过。 */
    private fun issueBody(input: DiagnosticInput, scrubber: Scrubber): String = buildString {
        appendLine("**现象描述**")
        appendLine(scrubber.apply(input.description.trim()).ifEmpty { "（请补充：做了什么、期望什么、实际什么）" })
        appendLine()
        appendLine("**复现步骤**")
        appendLine("1. ")
        appendLine("2. ")
        appendLine()
        appendLine("**环境**")
        for ((key, value) in input.environment) {
            appendLine("- $key：${scrubber.apply(value)}")
        }
        appendLine()
        appendLine("**诊断日志**")
        appendLine("> 打包的日志里有请求流转细节，请把生成的 zip 拖进这里作为附件。")
        appendLine("> 已脱敏（密钥/邮箱/手机号等），仍建议发送前自行检查一遍。")
    }

    private fun callLine(record: CallRecord, scrubber: Scrubber): String {
        val time = TIME_FORMAT.format(Date(record.startedAtMillis))
        val ttfb = if (record.firstByteMillis >= 0) "${record.firstByteMillis}ms" else "-"
        val error = scrubber.apply(record.error.replace('\n', ' ')).take(160)
        return listOf(
            time,
            record.providerId,
            record.model,
            record.status.name,
            record.httpStatus.toString(),
            record.tries.toString(),
            "${record.durationMillis}ms",
            ttfb,
            record.totalTokens.toString(),
            error,
        ).joinToString(" | ")
    }

    private fun zip(files: List<Pair<String, String>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { stream ->
            for ((name, content) in files) {
                stream.putNextEntry(ZipEntry(name))
                stream.write(content.toByteArray(Charsets.UTF_8))
                stream.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /**
     * 统一脱敏入口：先按已知密钥原文精确替换，再交给 [PrivacyRedactor] 兜底识别。
     *
     * 顺序不能反：密钥里可能含 `@`、`sk-` 等形状，先跑正则会被替换成占位符，
     * 精确值就再也匹配不上，残留的半个串反而更难排查。
     */
    private class Scrubber(
        private val redactor: PrivacyRedactor,
        secrets: List<String>,
    ) {
        // 长的先替换：短密钥恰好是长密钥前缀时会先把长串切断
        private val secrets = secrets.filter { it.length >= 6 }.distinctBy { it }.sortedByDescending { it.length }

        fun apply(text: String): String {
            if (text.isEmpty()) return text
            var result = text
            for (secret in secrets) {
                result = result.replace(secret, mask(secret))
            }
            return redactor.redactPlainText(result)
        }

        /** 只留末 4 位，便于用户自己判断「是不是这把」而不泄露原文。 */
        private fun mask(secret: String): String =
            if (secret.length <= 4) "****" else "${PrivacyRedactor.PLACEHOLDER_PREFIX}secret_${secret.takeLast(4)}__"
    }
}
