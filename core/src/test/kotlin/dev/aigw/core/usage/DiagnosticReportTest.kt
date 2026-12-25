package dev.aigw.core.usage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * 诊断包：给作者排障用，但会被发到公开仓库，所以「别把用户的密钥和对话发出去」比「信息尽量全」重要得多。
 *
 * 这里锁住四件事：① 已知密钥原文不出现在任何文件；② 请求/响应正文压根不参与打包；
 * ③ 脱敏规则能兜住常见的 key/邮箱；④ ZIP 结构完整、Issue 正文字数可控。
 */
class DiagnosticReportTest {

    private fun logLine(seq: Long, text: String) = LogLine(seq, 1_700_000_000_000L, "INFO", text)

    private fun call(error: String = "") = CallRecord(
        id = "c1",
        startedAtMillis = 1_700_000_000_000L,
        providerId = "trae",
        model = "doubao-1.5",
        accountUid = "u1",
        accountNickname = "nick",
        streaming = true,
        status = CallStatus.FAILED,
        httpStatus = 429,
        promptTokens = 10,
        completionTokens = 0,
        totalTokens = 10,
        durationMillis = 1234,
        error = error,
        requestBody = "{\"messages\":[{\"role\":\"user\",\"content\":\"我的私密提示词\"}]}",
        responseBody = "模型回复正文",
    )

    private fun input(
        logs: List<LogLine> = emptyList(),
        calls: List<CallRecord> = emptyList(),
        crashes: List<String> = emptyList(),
        description: String = "",
    ) = DiagnosticInput(
        environment = listOf("应用版本" to "2.38.8(238)", "设备" to "Xiaomi 15"),
        logLines = logs,
        crashes = crashes,
        calls = calls,
        health = emptyMap(),
        description = description,
        nowMillis = 1_700_000_000_000L,
    )

    private fun allText(report: DiagnosticReport): String = report.files.joinToString("\n") { it.second }

    @Test
    fun `已知密钥原文不会出现在任何文件里`() {
        val clientSecret = "sk-gw-0123456789abcdef0123456789abcdef"
        val customKey = "my-custom-upstream-token-abcdef"
        val report = DiagnosticReportBuilder.build(
            input(
                logs = listOf(
                    logLine(2, "收到请求，密钥 $clientSecret 已通过"),
                    logLine(1, "自定义供应商鉴权 $customKey"),
                ),
                calls = listOf(call()),
            ),
            secrets = listOf(clientSecret, customKey),
        )

        val text = allText(report)
        assertFalse(text.contains(clientSecret))
        assertFalse(text.contains(customKey))
        // 末 4 位保留：用户要能判断「是不是这把」
        assertTrue(text.contains("cdef"))
    }

    @Test
    fun `请求与响应正文不会被写进诊断包`() {
        val report = DiagnosticReportBuilder.build(input(calls = listOf(call(error = "上游 429"))))
        val text = allText(report)

        assertFalse(text.contains("我的私密提示词"))
        assertFalse(text.contains("模型回复正文"))
        // 但错误摘要要留，否则调用记录毫无排障价值
        assertTrue(text.contains("上游 429"))
    }

    @Test
    fun `规则脱敏能兜住常见的 key 与邮箱`() {
        val report = DiagnosticReportBuilder.build(
            input(logs = listOf(logLine(1, "key=sk-ant-abcdefghijklmnopqrstuvwx 邮箱 who@example.com"))),
        )
        val logs = report.files.first { it.first == DiagnosticReportBuilder.FILE_LOGS }.second

        assertFalse(logs.contains("sk-ant-abcdefghijklmnopqrstuvwx"))
        assertFalse(logs.contains("who@example.com"))
        assertTrue(logs.contains("__AIGW_"))
    }

    @Test
    fun `崩溃堆栈同样经过脱敏`() {
        val report = DiagnosticReportBuilder.build(
            input(crashes = listOf("异常：IllegalStateException: token ghp_abcdefghijklmnopqrstuvwxyz0123 失效")),
        )
        val crash = report.files.first { it.first == DiagnosticReportBuilder.FILE_CRASH }.second

        assertFalse(crash.contains("ghp_abcdefghijklmnopqrstuvwxyz0123"))
        assertTrue(crash.contains("IllegalStateException"))
    }

    @Test
    fun `zip 结构与文件名稳定`() {
        val report = DiagnosticReportBuilder.build(input(logs = listOf(logLine(1, "hello"))))

        assertTrue(report.zipFileName.startsWith("aigw-diagnostics-"))
        assertTrue(report.zipFileName.endsWith(".zip"))

        val entries = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(report.zipBytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                entries.add(entry.name)
                entry = zip.nextEntry
            }
        }
        assertEquals(
            listOf(
                DiagnosticReportBuilder.FILE_ENVIRONMENT,
                DiagnosticReportBuilder.FILE_LOGS,
                DiagnosticReportBuilder.FILE_CALLS,
                DiagnosticReportBuilder.FILE_HEALTH,
                DiagnosticReportBuilder.FILE_CRASH,
                DiagnosticReportBuilder.FILE_README,
            ),
            entries,
        )
    }

    @Test
    fun `日志超长时截断而不是无限膨胀`() {
        val bigLine = "x".repeat(2_000)
        val lines = (1..1_000).map { logLine(it.toLong(), bigLine) }
        val report = DiagnosticReportBuilder.build(input(logs = lines))
        val logs = report.files.first { it.first == DiagnosticReportBuilder.FILE_LOGS }.second

        // 上限 400K 字符，加上表头也只在这个量级
        assertTrue(logs.length < 420_000, "日志文件过大：${logs.length}")
        assertTrue(logs.contains("截断"))
    }

    @Test
    fun `现象描述会进 Issue 正文且被脱敏`() {
        val report = DiagnosticReportBuilder.build(
            input(description = "配置了 who@example.com 之后一直 401"),
        )

        assertTrue(report.issueBody.contains("**现象描述**"))
        assertFalse(report.issueBody.contains("who@example.com"))
    }

    @Test
    fun `没有崩溃与调用时给出可读的空态而不是空白`() {
        val report = DiagnosticReportBuilder.build(input())
        val crash = report.files.first { it.first == DiagnosticReportBuilder.FILE_CRASH }.second

        assertTrue(crash.contains("没有崩溃记录"))
        assertTrue(report.files.first { it.first == DiagnosticReportBuilder.FILE_HEALTH }.second.contains("还没有样本"))
    }
}
