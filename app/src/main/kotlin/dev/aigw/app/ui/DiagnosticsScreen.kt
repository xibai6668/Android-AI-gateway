package dev.aigw.app.ui

import android.content.ClipData
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import dev.aigw.core.usage.DiagnosticReport

/**
 * 问题反馈页：在本机生成一份脱敏诊断包，再由用户自己决定发给谁。
 *
 * 不做任何自动上传：日志里即便脱敏也仍含设备型号、供应商域名这类信息，
 * 外发必须由用户按下最后那一下。
 */
@Composable
fun DiagnosticsScreen(viewModel: AppViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var description by remember { mutableStateOf("") }
    var report by remember { mutableStateOf<DiagnosticReport?>(null) }
    var error by remember { mutableStateOf("") }
    var generating by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf<String?>(null) }
    // 保存走系统文件选择器，回调是异步的：先把要写的内容存起来
    var pendingSave by remember { mutableStateOf<DiagnosticReport?>(null) }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val target = pendingSave
        pendingSave = null
        if (uri == null || target == null) return@rememberLauncherForActivityResult
        val ok = runCatching {
            context.contentResolver.openOutputStream(uri)?.use { it.write(target.zipBytes) }
        }.isSuccess
        Toast.makeText(context, if (ok) "已保存诊断包" else "保存失败", Toast.LENGTH_SHORT).show()
    }

    fun share(target: DiagnosticReport) {
        viewModel.prepareDiagnosticZip(target) { file ->
            if (file == null) {
                Toast.makeText(context, "生成临时文件失败", Toast.LENGTH_SHORT).show()
                return@prepareDiagnosticZip
            }
            val uri = runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }.getOrNull()
            if (uri == null) {
                Toast.makeText(context, "无法分享诊断包", Toast.LENGTH_SHORT).show()
                return@prepareDiagnosticZip
            }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, target.zipFileName)
                clipData = ClipData.newRawUri(target.zipFileName, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { context.startActivity(Intent.createChooser(send, "分享诊断包")) }
                .onFailure { Toast.makeText(context, "没有可用的分享目标", Toast.LENGTH_SHORT).show() }
        }
    }

    PageScaffold(
        title = "问题反馈",
        subtitle = "生成脱敏诊断包并提交到 GitHub",
        leading = { BackButton(onBack) },
    ) {
        SectionCard(enterIndex = 0) {
            SectionLabel("现象描述")
            Text(
                text = "写下做了什么、期望什么、实际什么。这段文字会进 GitHub Issue 正文，也会进诊断包。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = description,
                onValueChange = { description = it },
                modifier = Modifier.fillMaxWidth(),
                minLines = 3,
                label = { Text("遇到的问题") },
            )
            Spacer(Modifier.height(2.dp))
            OutlineActionButton(if (generating) "正在生成…" else "生成诊断包") {
                if (generating) return@OutlineActionButton
                generating = true
                error = ""
                report = null
                expanded = null
                viewModel.buildDiagnostics(description) { result, message ->
                    generating = false
                    report = result
                    error = message
                }
            }
            if (error.isNotEmpty()) {
                Text(
                    text = "生成失败：$error",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        report?.let { current ->
            SectionCard(enterIndex = 1) {
                SectionLabel("诊断包内容")
                Text(
                    text = "${current.zipFileName} · ${formatBytes(current.zipSizeBytes.toLong())} · 日志 ${current.logLines} 行",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "点任意一项预览内容。提交前请自己过一遍，确认没有不想公开的信息。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                current.files.forEachIndexed { index, (name, content) ->
                    if (index > 0) HorizontalDivider(Modifier.padding(vertical = 2.dp))
                    val open = expanded == name
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .clickable { expanded = if (open) null else name }
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (open) "▾ " else "▸ ",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = "${content.length} 字符",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (open) {
                        Text(
                            text = content.take(PREVIEW_CHARS).ifEmpty { "（空）" } +
                                if (content.length > PREVIEW_CHARS) "\n…（预览已截断，完整内容在 zip 里）" else "",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(12.dp),
                        )
                    }
                }
            }

            SectionCard(enterIndex = 2) {
                SectionLabel("发送")
                Text(
                    text = "生成全程在本机完成，不会自动上传。GitHub Issue 只预填摘要，日志文件需要你在页面里手动附加。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                OutlineActionButton("打开 GitHub Issue（附上诊断包）") {
                    viewModel.openDiagnosticsIssue(current)
                }
                Spacer(Modifier.height(8.dp))
                OutlineActionButton("保存诊断包到文件") {
                    pendingSave = current
                    saveLauncher.launch(current.zipFileName)
                }
                Spacer(Modifier.height(8.dp))
                OutlineActionButton("用其它应用分享") { share(current) }
                Spacer(Modifier.height(8.dp))
                OutlineActionButton("复制 Issue 正文") {
                    clipboard.setText(AnnotatedString(current.issueBody))
                    Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                }
            }
        }

        SectionCard(enterIndex = 3) {
            SectionLabel("包含什么")
            Text(
                text = "版本与设备、网关设置摘要、账号池数量、请求日志、近期调用摘要、供应商 × 模型的健康窗口、崩溃堆栈。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "不包含对话请求/响应正文与账号凭证；密钥、邮箱、手机号、身份证、银行卡会替换为 __AIGW_xxxxxxxx__ 占位符。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 预览上限：几百 KB 的日志一次性塞进 Text 会让展开动作掉帧。 */
private const val PREVIEW_CHARS = 12_000
