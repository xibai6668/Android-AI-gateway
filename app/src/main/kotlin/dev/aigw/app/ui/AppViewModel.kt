package dev.aigw.app.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.service.quicksettings.TileService
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.app.data.ApkInstaller
import dev.aigw.app.data.CrashReporter
import dev.aigw.app.data.KeepAlive
import dev.aigw.app.data.KeepAliveStatus
import dev.aigw.app.gatewayEngine
import dev.aigw.app.diagnosticDir
import dev.aigw.app.updateApkDir
import dev.aigw.app.ui.theme.Md3Contrast
import dev.aigw.app.ui.theme.MiuixColorSpec
import dev.aigw.app.ui.theme.MiuixPaletteStyle
import dev.aigw.app.ui.theme.ThemeMode
import dev.aigw.app.ui.theme.UiStyle
import dev.aigw.app.ui.theme.defaultAppColors
import dev.aigw.app.ui.theme.formatHex
import dev.aigw.app.ui.theme.md3DefaultSeed
import dev.aigw.app.ui.theme.miuixDefaultKeyColor
import dev.aigw.app.ui.theme.parseHexColor
import dev.aigw.app.service.GatewayService
import dev.aigw.app.service.GatewayTileService
import dev.aigw.app.service.LoginWaitService
import dev.aigw.core.gateway.BatchActionResult
import dev.aigw.core.gateway.BatchProgress
import dev.aigw.core.gateway.BatchTarget
import dev.aigw.core.gateway.CreditRefreshResult
import dev.aigw.core.gateway.CustomProviderConfig
import dev.aigw.core.gateway.GatewayEngine
import dev.aigw.core.gateway.GatewaySettings
import dev.aigw.core.gateway.LoginOutcome
import dev.aigw.core.gateway.ModelExposureSettings
import dev.aigw.core.gateway.ModelsCatalog
import dev.aigw.core.gateway.ProviderInfo
import dev.aigw.core.gateway.ProviderModelsChunk
import dev.aigw.core.gateway.ProviderSettings
import dev.aigw.core.gateway.ProxyProfile
import dev.aigw.core.gateway.ProxyProbeResult
import dev.aigw.core.gateway.ProxySettings
import dev.aigw.core.gateway.ProxyTarget
import dev.aigw.core.pool.AccountStatus
import dev.aigw.core.pool.PoolSummary
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.ACTION_TASKS
import dev.aigw.core.provider.DeviceAuthPoll
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.QuotaPack
import dev.aigw.core.provider.custom.CustomProvider
import dev.aigw.core.provider.RoutedModel
import dev.aigw.core.provider.trae.TraeProvider
import dev.aigw.core.store.KeyValueStore
import dev.aigw.core.update.ApkDownloader
import dev.aigw.core.update.MirrorSpeedTest
import dev.aigw.core.update.UpdateRepository
import dev.aigw.core.update.UpdateSources
import dev.aigw.core.usage.CallRecord
import dev.aigw.core.usage.DiagnosticInput
import dev.aigw.core.usage.DiagnosticReport
import dev.aigw.core.usage.DiagnosticReportBuilder
import dev.aigw.core.usage.LogLine
import dev.aigw.core.usage.StorageAudit
import dev.aigw.core.usage.StorageReport
import dev.aigw.core.usage.UsageStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 验证码重发间隔（秒）：上游有频率限制，连点只会被拒。 */
private const val SMS_RESEND_INTERVAL_MS = 60_000L

/** 金色渐变落盘去抖：取色拖动每帧都调 setGoldColors，攒一小段再写加密存储。 */
private const val GOLD_PERSIST_DEBOUNCE_MS = 300L

/** 项目仓库地址（GitHub）。 */
private const val PROJECT_URL = "https://github.com/xibai6668/Android-AI-gateway"

/** 新 Issue 链接的长度上限：留出余量，GitHub 与浏览器会在 8K 附近截断。 */
private const val ISSUE_URL_MAX_CHARS = 6_000

/** 外观偏好：动态取色、明暗模式、页面底色与金色渐变两端。 */
class AppearanceStore(private val store: KeyValueStore) {
    fun dynamicColor(): Boolean = store.read(KEY_DYNAMIC) == "1"

    /**
     * 落盘（同步写加密存储，必须在 IO 线程调用）：界面先更新内存状态，
     * 这里只负责持久化。拖动取色每帧都会调，落盘时机由调用方去抖。
     */
    fun setDynamicColor(enabled: Boolean) {
        store.write(KEY_DYNAMIC, if (enabled) "1" else "0")
    }

    fun themeMode(): ThemeMode = when (store.read(KEY_MODE)) {
        "light" -> ThemeMode.Light
        "dark" -> ThemeMode.Dark
        else -> ThemeMode.System
    }

    fun setThemeMode(mode: ThemeMode) {
        store.write(
            KEY_MODE,
            when (mode) {
                ThemeMode.Light -> "light"
                ThemeMode.Dark -> "dark"
                ThemeMode.System -> "system"
            },
        )
    }

    /** 页面底色覆盖；null 或空串表示无覆盖（用默认底色）。 */
    fun backgroundHex(): String? = store.read(KEY_BG)?.takeIf { it.isNotBlank() }

    fun setBackgroundHex(hex: String?) {
        if (hex.isNullOrBlank()) store.delete(KEY_BG) else store.write(KEY_BG, hex)
    }

    fun goldStartHex(): String = store.read(KEY_GOLD_START) ?: DEFAULT_GOLD_START

    fun setGoldStartHex(hex: String) {
        store.write(KEY_GOLD_START, hex)
    }

    fun goldEndHex(): String = store.read(KEY_GOLD_END) ?: DEFAULT_GOLD_END

    fun setGoldEndHex(hex: String) {
        store.write(KEY_GOLD_END, hex)
    }

    /** 清空全部自定义外观，恢复默认（含界面风格）。 */
    fun reset() {
        store.delete(KEY_MODE)
        store.delete(KEY_BG)
        store.delete(KEY_GOLD_START)
        store.delete(KEY_GOLD_END)
        store.delete(KEY_FLOATING_NAV)
        store.delete(KEY_UI_STYLE)
        store.delete(KEY_MD3_SEED)
        store.delete(KEY_MD3_CONTRAST)
        store.delete(KEY_MIUIX_KEY)
        store.delete(KEY_MIUIX_PALETTE)
        store.delete(KEY_MIUIX_SPEC)
        store.delete(KEY_MIUIX_DYNAMIC)
    }

    /**
     * 底部导航悬浮样式开关：默认**关闭**。
     *
     * 跟动态取色一样属于主题的一部分，所以放在同页；但默认关：贴边底栏是默认布局，
     * 悬浮是可选项，不应该因为升级就改变用户已习惯的位置。
     */
    fun floatingNavBar(): Boolean = store.read(KEY_FLOATING_NAV) == "1"

    fun setFloatingNavBar(enabled: Boolean) {
        store.write(KEY_FLOATING_NAV, if (enabled) "1" else "0")
    }

    /** 界面风格；未写过或值非法时回落默认黑金。 */
    fun uiStyle(): UiStyle = when (store.read(KEY_UI_STYLE)) {
        "miuix" -> UiStyle.Miuix
        "md3" -> UiStyle.Md3
        else -> UiStyle.Default
    }

    fun setUiStyle(style: UiStyle) {
        store.write(
            KEY_UI_STYLE,
            when (style) {
                UiStyle.Miuix -> "miuix"
                UiStyle.Md3 -> "md3"
                UiStyle.Default -> "default"
            },
        )
    }

    /** MD3 源色（hex）；未写过或非法时回落 M3 基线紫。 */
    fun md3SeedHex(): String = store.read(KEY_MD3_SEED) ?: DEFAULT_MD3_SEED

    fun setMd3SeedHex(hex: String) {
        store.write(KEY_MD3_SEED, hex)
    }

    /** MD3 对比度档位；未写过或非法时回落标准。 */
    fun md3Contrast(): Md3Contrast = Md3Contrast.of(store.read(KEY_MD3_CONTRAST))

    fun setMd3Contrast(contrast: Md3Contrast) {
        store.write(KEY_MD3_CONTRAST, contrast.name)
    }

    /** Miuix 主题色（hex）；未写过或非法时回落 HyperOS 蓝。 */
    fun miuixKeyHex(): String = store.read(KEY_MIUIX_KEY) ?: DEFAULT_MIUIX_KEY

    fun setMiuixKeyHex(hex: String) {
        store.write(KEY_MIUIX_KEY, hex)
    }

    /** Miuix 色板风格；未写过或非法时回落 TonalSpot。 */
    fun miuixPaletteStyle(): MiuixPaletteStyle = MiuixPaletteStyle.of(store.read(KEY_MIUIX_PALETTE))

    fun setMiuixPaletteStyle(style: MiuixPaletteStyle) {
        store.write(KEY_MIUIX_PALETTE, style.name)
    }

    /** Miuix 色彩规格；未写过或非法时回落 Spec2021。 */
    fun miuixColorSpec(): MiuixColorSpec = MiuixColorSpec.of(store.read(KEY_MIUIX_SPEC))

    fun setMiuixColorSpec(spec: MiuixColorSpec) {
        store.write(KEY_MIUIX_SPEC, spec.name)
    }

    /** Miuix 是否跟随系统壁纸取色（Android 12+）。 */
    fun miuixDynamicColor(): Boolean = store.read(KEY_MIUIX_DYNAMIC) == "1"

    fun setMiuixDynamicColor(enabled: Boolean) {
        store.write(KEY_MIUIX_DYNAMIC, if (enabled) "1" else "0")
    }

    companion object {
        const val DEFAULT_GOLD_START = "#D4A843"
        const val DEFAULT_GOLD_END = "#B88A20"
        const val DEFAULT_MD3_SEED = "#6750A4"
        const val DEFAULT_MIUIX_KEY = "#3482FF"

        private const val KEY_DYNAMIC = "settings/appearance.dynamicColor"
        private const val KEY_MODE = "settings/appearance.themeMode"
        private const val KEY_BG = "settings/appearance.backgroundHex"
        private const val KEY_GOLD_START = "settings/appearance.goldStartHex"
        private const val KEY_GOLD_END = "settings/appearance.goldEndHex"
        private const val KEY_FLOATING_NAV = "settings/appearance.floatingNavBar"
        private const val KEY_UI_STYLE = "settings/appearance.uiStyle"
        private const val KEY_MD3_SEED = "settings/appearance.md3SeedHex"
        private const val KEY_MD3_CONTRAST = "settings/appearance.md3Contrast"
        private const val KEY_MIUIX_KEY = "settings/appearance.miuixKeyHex"
        private const val KEY_MIUIX_PALETTE = "settings/appearance.miuixPaletteStyle"
        private const val KEY_MIUIX_SPEC = "settings/appearance.miuixColorSpec"
        private const val KEY_MIUIX_DYNAMIC = "settings/appearance.miuixDynamicColor"
    }
}

/** 更新检查偏好与上次检查日期。 */
class UpdateStore(private val store: KeyValueStore) {
    /** 是否自动检查更新，默认开启。 */
    fun autoCheck(): Boolean = store.read(KEY_AUTO) != "0"

    fun setAutoCheck(enabled: Boolean) {
        store.write(KEY_AUTO, if (enabled) "1" else "0")
    }

    /** 上次自动检查的日期（epoch day），从未检查过返回 Long.MIN_VALUE。 */
    fun lastCheckEpochDay(): Long = store.read(KEY_LAST)?.toLongOrNull() ?: Long.MIN_VALUE

    fun setLastCheckEpochDay(day: Long) {
        store.write(KEY_LAST, day.toString())
    }

    private companion object {
        const val KEY_AUTO = "settings/update.autoCheck"
        const val KEY_LAST = "settings/update.lastCheckEpochDay"
    }
}

/** 检查更新发现的新版本信息。 */
data class UpdateInfo(
    val version: String,
    /** 发布页地址（浏览器打开用）。 */
    val url: String,
    val notes: String,
    /** APK 直链；为空时只能去发布页手动下载。 */
    val apkUrl: String? = null,
    val apkSize: Long = 0L,
)

/** 应用内更新的下载阶段（界面据此切换「测速中 / 下载中 / 可安装 / 失败」）。 */
sealed interface UpdateDownload {
    /** 正在并发测速所有线路。 */
    data object Probing : UpdateDownload
    data class Downloading(
        val downloaded: Long,
        val total: Long,
        val bytesPerSecond: Long,
        val source: String,
        val threads: Int,
    ) : UpdateDownload
    /** 下载完成且已校验可安装。 */
    data class Ready(val path: String, val source: String) : UpdateDownload
    data class Failed(val reason: String) : UpdateDownload
}

sealed interface ModelTestStatus {
    data object Testing : ModelTestStatus
    data class Success(val latencyMs: Long) : ModelTestStatus
    data class Failed(val reason: String) : ModelTestStatus
}

/** 代理连通性测试状态（键为配置 id，见 [AppUiState.proxyProbeResults]）。 */
sealed interface ProxyProbeState {
    data object Testing : ProxyProbeState
    data class Done(val result: ProxyProbeResult) : ProxyProbeState
}

/**
 * 单个供应商模型目录的流式加载状态（键为 providerId，见 [AppUiState.modelLoadStates]）。
 * 模型页可用它画骨架屏/逐组点亮的动画，而不必等全部供应商拉完。
 */
sealed interface ModelLoadState {
    /** 已发起、尚未就绪。 */
    data object Loading : ModelLoadState
    /** 就绪，[count] 为该供应商贡献的模型条数（区域型供应商按区域拆分后合计）。 */
    data class Done(val count: Int) : ModelLoadState
    /** 拉取失败，[reason] 为异常消息或供应商自报的目录错误。 */
    data class Failed(val reason: String) : ModelLoadState
}

/**
 * 批量动作进行中的进度（供 UI 显示「已完成 X/N（当前：某账号）」）。
 */
@Immutable
data class BatchProgressUi(val done: Int, val total: Int, val current: String)

/** 批量结果里的单个失败账号条目。 */
@Immutable
data class BatchItem(val account: String, val message: String)

/**
 * 一次批量动作的结构化结果：UI 据此展示「成功 N 个 / 失败 M 个」+ 逐条原因，
 * 而不是把整批失败拼成一条读不完的字符串。
 */
@Immutable
data class BatchOutcome(
    val title: String,
    val succeeded: Int,
    val failed: Int,
    val items: List<BatchItem>,
)

/**
 * 界面状态的唯一快照。
 *
 * 标 [Immutable]：字段虽含 List/Map，但都是每次整体替换、不再就地修改，
 * 让 Compose 能把接收它的页面当作稳定参数，字段未变时跳过重组。
 */
@Immutable
data class AppUiState(
    val running: Boolean = false,
    val port: Int = GatewaySettings.DEFAULT_PORT,
    val localUrl: String = "",
    val lanUrls: List<String> = emptyList(),
    val pool: PoolSummary = PoolSummary(0, 0, 0, 0, 0, 0, 0),
    val today: UsageStats = UsageStats(),
    /** 最近 30 天的每日聚合（下标 0 最早、末尾今天）。 */
    val daily: List<UsageStats> = emptyList(),
    /** 全部记录汇总（今日 + 历史）。 */
    val total: UsageStats = UsageStats(),
    val providers: List<ProviderInfo> = emptyList(),
    val accounts: List<AccountStatus> = emptyList(),
    val customProviders: List<CustomProviderConfig> = emptyList(),
    val models: List<RoutedModel> = emptyList(),
    val modelsError: String = "",
    /** 模型目录是否正在流式加载（各供应商就绪即增量写入 [models]）。 */
    val modelsLoading: Boolean = false,
    /** 进行中这轮加载里每个供应商的状态，键为 providerId；加载结束后保留终态供回看。 */
    val modelLoadStates: Map<String, ModelLoadState> = emptyMap(),
    /** 模型测速状态，键为 `model.fullId`。 */
    val modelTestLatencies: Map<String, ModelTestStatus> = emptyMap(),
    /** 代理页的候选路由（供应商或供应商×区域），启动与供应商变动后刷新。 */
    val proxyTargets: List<ProxyTarget> = emptyList(),
    /** 代理连通性测试结果，键为配置 id。 */
    val proxyProbeResults: Map<String, ProxyProbeState> = emptyMap(),
    val calls: List<CallRecord> = emptyList(),
    /** 存储中的记录条数（含未载入内存的）。 */
    val storedCalls: Int = 0,
    /** 已拉取的额度包明细，键为 `providerId/uid`。 */
    val creditPacks: Map<String, List<QuotaPack>> = emptyMap(),
    /** 已拉取的成长任务明细，键为 `providerId/uid`。 */
    val taskLists: Map<String, dev.aigw.core.provider.ProviderTaskListView> = emptyMap(),
    /** 已拉取的积分流水明细，键为 `providerId/uid`。 */
    val pointsBills: Map<String, dev.aigw.core.provider.PointsBillListView> = emptyMap(),
    val logs: List<LogLine> = emptyList(),
    val settings: GatewaySettings = GatewaySettings(),
    /** 代理设置。 */
    val proxy: ProxySettings = ProxySettings(),
    val dynamicColor: Boolean = false,
    /** 明暗模式。 */
    val themeMode: ThemeMode = ThemeMode.System,
    /** 页面底色覆盖；null 表示用默认底色。 */
    val backgroundOverride: Color? = null,
    /** 金色渐变起始色。 */
    val goldStart: Color = defaultAppColors.goldStart,
    /** 金色渐变结束色（也是金色文字色）。 */
    val goldEnd: Color = defaultAppColors.goldEnd,
    val keepAlive: KeepAliveStatus? = null,
    /** 存储占用明细（含各类记录与设置）。 */
    val storage: StorageReport? = null,
    /** 安全防护与风控设置。 */
    val security: dev.aigw.core.security.SecuritySettings = dev.aigw.core.security.SecuritySettings(),
    /** 可选的悬浮窗保活是否开启（需「显示在其他应用上层」权限）。 */
    val overlayKeepAlive: Boolean = false,
    /** 开机 / 应用更新后自动恢复网关（默认关）。 */
    val startOnBoot: Boolean = false,
    /** 实时状态通知（仅网关有请求在途时显示）是否开启，默认开。 */
    val liveNotification: Boolean = true,
    /** 模型开放名单：只对外暴露勾选的模型。 */
    val modelExposure: dev.aigw.core.gateway.ModelExposureSettings = dev.aigw.core.gateway.ModelExposureSettings(),
    /** 故障转移与并发配置。 */
    val failover: dev.aigw.core.failover.ModelFailoverSettings = dev.aigw.core.failover.ModelFailoverSettings(),
    /** 出网取证记录列表。 */
    val evidences: List<dev.aigw.core.security.OutboundEvidence> = emptyList(),
    /** 风控提示词替换的命中记录。 */
    val promptRewriteEvidences: List<dev.aigw.core.security.PromptRewriteEvidence> = emptyList(),
    val busy: String = "",
    val notice: String = "",
    /** 批量动作进行中的进度；非空时 UI 显示「已完成 X/N（当前：某账号）」。 */
    val batchProgress: BatchProgressUi? = null,
    /** 批量动作结束后要展示的结构化结果；非空时弹结果面板，逐条列出失败原因。 */
    val batchOutcome: BatchOutcome? = null,
    /** 是否正在检查更新。 */
    val updateChecking: Boolean = false,
    /** 检查到的新版本；非空时界面弹更新窗。 */
    val updateInfo: UpdateInfo? = null,
    /** 应用内更新下载进度；null 表示没有进行中的下载。 */
    val updateDownload: UpdateDownload? = null,
    /** 是否自动检查更新（启动时每天最多一次）。 */
    val autoCheckUpdate: Boolean = true,
    /** 当前网关在途请求列表（轻量快照）。 */
    val activeRequests: List<dev.aigw.core.gateway.ActiveRequest> = emptyList(),
    /** 客户端密钥（谁能调用网关）。 */
    val clientKeys: List<dev.aigw.core.gateway.ClientKey> = emptyList(),
    /** 各密钥的累计用量，键为密钥 id。 */
    val clientKeyUsages: Map<String, dev.aigw.core.gateway.KeyUsage> = emptyMap(),
    /** 路由组与规则。 */
    val routingGroups: dev.aigw.core.gateway.RoutingGroupSettings = dev.aigw.core.gateway.RoutingGroupSettings(),
    /** 模型价格表。 */
    val pricing: dev.aigw.core.usage.PricingTable = dev.aigw.core.usage.PricingTable(),
    /** 请求改写设置。 */
    val middleware: dev.aigw.core.gateway.MiddlewareSettings = dev.aigw.core.gateway.MiddlewareSettings(),
    /** 各改写中间件最近一次失败原因，键为中间件 id。 */
    val middlewareFailures: Map<String, String> = emptyMap(),
    /** 首页组件顺序（含被隐藏的项，隐藏态看 [homeHidden]）。 */
    val homeOrder: List<HomeWidget> = HomeWidget.entries,
    /** 首页被隐藏的组件。 */
    val homeHidden: Set<HomeWidget> = emptySet(),
    /** 底部导航是否悬浮（主题设置里的开关，默认关闭）。 */
    val floatingNavBar: Boolean = false,
    /** 界面风格：默认黑金、Miuix（HyperOS）或 MD3（Material 3）。 */
    val uiStyle: UiStyle = UiStyle.Default,
    /** MD3 源色（Material 3 色彩体系的 seed）。 */
    val md3Seed: Color = md3DefaultSeed,
    /** MD3 对比度档位。 */
    val md3Contrast: Md3Contrast = Md3Contrast.Standard,
    /** Miuix 主题色（默认 HyperOS 蓝）。 */
    val miuixKeyColor: Color = miuixDefaultKeyColor,
    /** Miuix 色板风格。 */
    val miuixPaletteStyle: MiuixPaletteStyle = MiuixPaletteStyle.TonalSpot,
    /** Miuix 色彩规格。 */
    val miuixColorSpec: MiuixColorSpec = MiuixColorSpec.Spec2021,
    /** Miuix 是否跟随系统壁纸取色。 */
    val miuixDynamicColor: Boolean = false,
) {
    /** 某个供应商的账号。 */
    fun accountsOf(providerId: String): List<AccountStatus> = accounts.filter { it.providerId == providerId }

    fun providerOf(providerId: String): ProviderInfo? = providers.firstOrNull { it.id == providerId }
}

private class Snapshot(
    val running: Boolean,
    val port: Int,
    val localUrl: String,
    val lanUrls: List<String>,
    val pool: PoolSummary,
    val today: UsageStats,
    val daily: List<UsageStats>,
    val total: UsageStats,
    val providers: List<ProviderInfo>,
    val accounts: List<AccountStatus>,
    val customProviders: List<CustomProviderConfig>,
    val calls: List<CallRecord>,
    val logs: List<LogLine>,
    val settings: GatewaySettings,
    val proxy: ProxySettings,
    val proxyTargets: List<ProxyTarget>,
    val keepAlive: KeepAliveStatus,
    val security: dev.aigw.core.security.SecuritySettings,
    val evidences: List<dev.aigw.core.security.OutboundEvidence>,
    /** 风控提示词替换的命中记录。 */
    val promptRewriteEvidences: List<dev.aigw.core.security.PromptRewriteEvidence> = emptyList(),
    val modelExposure: dev.aigw.core.gateway.ModelExposureSettings,
    val failover: dev.aigw.core.failover.ModelFailoverSettings,
    val overlayKeepAlive: Boolean,
    val liveNotification: Boolean,
    val startOnBoot: Boolean,
    val clientKeys: List<dev.aigw.core.gateway.ClientKey>,
    val clientKeyUsages: Map<String, dev.aigw.core.gateway.KeyUsage>,
    val routingGroups: dev.aigw.core.gateway.RoutingGroupSettings,
    val pricing: dev.aigw.core.usage.PricingTable,
    val middleware: dev.aigw.core.gateway.MiddlewareSettings,
    val middlewareFailures: Map<String, String>,
)

class AppViewModel(
    private val app: Application,
    private val engine: GatewayEngine = app.gatewayEngine,
) : ViewModel() {

    private val appearance = AppearanceStore(engine.store())
    private val updateStore = UpdateStore(engine.store())
    private val homeLayout = HomeLayoutStore(engine.store())

    private val _state = MutableStateFlow(
        AppUiState(
            dynamicColor = appearance.dynamicColor(),
            autoCheckUpdate = updateStore.autoCheck(),
            themeMode = appearance.themeMode(),
            // 存储里的非法 HEX 一律回落到默认值，不让坏数据把界面卡死
            backgroundOverride = appearance.backgroundHex()?.let { parseHexColor(it) },
            goldStart = parseHexColor(appearance.goldStartHex()) ?: defaultAppColors.goldStart,
            goldEnd = parseHexColor(appearance.goldEndHex()) ?: defaultAppColors.goldEnd,
            homeOrder = homeLayout.order(),
            homeHidden = homeLayout.hidden(),
            floatingNavBar = appearance.floatingNavBar(),
            uiStyle = appearance.uiStyle(),
            md3Seed = parseHexColor(appearance.md3SeedHex()) ?: md3DefaultSeed,
            md3Contrast = appearance.md3Contrast(),
            miuixKeyColor = parseHexColor(appearance.miuixKeyHex()) ?: miuixDefaultKeyColor,
            miuixPaletteStyle = appearance.miuixPaletteStyle(),
            miuixColorSpec = appearance.miuixColorSpec(),
            miuixDynamicColor = appearance.miuixDynamicColor(),
        ),
    )
    val state: StateFlow<AppUiState> = _state.asStateFlow()

    /** 短信验证码的 msgid，按供应商暂存（发送与登录是两次调用）。 */
    private val smsMsgIds = HashMap<String, String>()

    /** 下次可重新发送验证码的时间，按供应商记（界面倒计时会随页面重置，不能只靠界面拦）。 */
    private val smsResendAt = HashMap<String, Long>()

    /** 金色渐变去抖落盘的挂起任务；每次取色取消上一轮，松手后才真正写盘。 */
    private var persistAppearanceJob: Job? = null

    /** 应用内更新的下载任务；取消时置 [cancelRequested] 让分段线程尽快收手。 */
    private var updateJob: Job? = null

    @Volatile
    private var cancelRequested = false

    /** 账号集合签名：判断账号变化是否真的影响模型目录，避免刷新凭证也重复拉取。 */
    private var lastAccountSignature: String = ""

    /** 流式加载代次：连发多次刷新时，只有最新一轮的增量与终态能写入 state。 */
    @Volatile
    private var modelsGeneration = 0

    /** 上次发起模型目录刷新的时刻；为 0 表示本次进程内还没拉过。 */
    @Volatile
    private var modelsFetchedAt = 0L

    /** 在途请求快照签名：只在内容真正变化时写入 state，避免每帧重组拓扑卡。 */
    private var lastActiveSignature = ""
    private val activeRequestsListener: (List<dev.aigw.core.gateway.ActiveRequest>) -> Unit = { list ->
        val sig = list.joinToString(";") { "${it.id}:${it.providerId}:${it.phase}" }
        if (sig != lastActiveSignature) {
            lastActiveSignature = sig
            viewModelScope.launch(Dispatchers.Main.immediate) {
                _state.value = _state.value.copy(activeRequests = list)
            }
        }
    }

    init {
        engine.activeRequests.addListener(activeRequestsListener)
        val initialActive = engine.activeRequests.snapshot()
        lastActiveSignature = initialActive.joinToString(";") { "${it.id}:${it.providerId}:${it.phase}" }
        _state.value = _state.value.copy(activeRequests = initialActive)
        // 登录在浏览器里完成、由网关的回调监听落池，这里接住通知刷新界面。
        // 只有账号集合真的变了才重拉模型：刷新凭证（refreshAccount 回存）也会触发本回调，
        // 那类更新不影响模型列表，重复拉取只是白白多打一轮上游。
        engine.onAccountsChanged = {
            viewModelScope.launch {
                val signature = withContext(Dispatchers.IO) { accountSignature(engine.accounts()) }
                if (signature != lastAccountSignature) {
                    lastAccountSignature = signature
                    refreshModels(silent = true)
                }
                refresh()
            }
        }
        // 历史遗留的账号标识自愈（如小浣熊早期把 JWT 的 iss 当 uid，导致多账号在池里共用一个 key）：
        // 后台跑一次，真搬了 key 再刷界面；没搬动就不打扰
        viewModelScope.launch {
            val moved = withContext(Dispatchers.IO) { engine.migrateAccounts() }
            if (moved > 0) refresh()
        }
        // 调用记录与统计改在引擎后台预载（冷启动不阻塞主线程），就绪后补一次刷新
        engine.setStartupDataReadyListener { refresh() }
        refresh()
        // 被系统强停过（force-stop 会清掉粘性服务与所有定时唤醒）时，打开应用就地恢复，
        // 不再要求用户多点一次「启动网关服务」。
        maybeAutoResume()
        // 自动检查更新：默认开启，每天最多一次，失败静默
        maybeAutoCheckUpdate()
        // 冷启动也判一次每日签到：被 force-stop 清掉粘性服务时，服务节拍可能整天都没机会跑。
        // 与 GatewayService 侧的巡检共用同一个引擎实例，CAS + 台账保证不会重复。
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val auto = engine.autoCheckin
                if (auto.shouldRun()) auto.tick()
            }
        }
    }

    private fun accountSignature(accounts: List<AccountStatus>): String =
        accounts.joinToString("|") { "${it.providerId}/${it.uid}/${it.disabled}/${it.enabled}" }

    override fun onCleared() {
        engine.activeRequests.removeListener(activeRequestsListener)
        engine.onAccountsChanged = null
        engine.setStartupDataReadyListener(null)
    }

    // ------------------------------------------------------------------ 读取

    fun refresh() {
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                Snapshot(
                    running = engine.isRunning(),
                    port = engine.settings().port,
                    localUrl = engine.localUrl(),
                    lanUrls = engine.lanUrls(),
                    pool = engine.pool.summary(),
                    today = engine.callLogStore.todayStats(System.currentTimeMillis()),
                    daily = engine.callLogStore.dailyStats(System.currentTimeMillis()),
                    total = engine.callLogStore.totalStats(),
                    providers = engine.providers(),
                    accounts = engine.accounts(),
                    customProviders = engine.settingsRepository.loadCustomProviders(),
                    calls = engine.callLogStore.list(),
                    logs = engine.requestLog.lines(),
                    settings = engine.settings(),
                    proxy = engine.proxySettings(),
                    proxyTargets = engine.proxyTargets(),
                    keepAlive = KeepAlive.status(app),
                    security = engine.securitySettings(),
                    evidences = engine.sanitizer.evidenceList(),
                    promptRewriteEvidences = engine.promptRewriter.evidenceList(),
                    modelExposure = engine.modelExposureSettings(),
                    failover = engine.failoverSettings(),
                    overlayKeepAlive = dev.aigw.app.data.KeepAlivePrefs.overlayEnabled(engine.store()),
                    liveNotification = dev.aigw.app.data.KeepAlivePrefs.liveNotificationEnabled(engine.store()),
                    startOnBoot = dev.aigw.app.data.KeepAlivePrefs.startOnBoot(engine.store()),
                    clientKeys = engine.clientKeyStore.list(),
                    clientKeyUsages = engine.clientKeyStore.list().associate { it.id to engine.clientKeyUsage.usageOf(it.id) },
                    routingGroups = engine.routingGroupSettings(),
                    pricing = engine.pricingTable(),
                    middleware = engine.middlewareSettings(),
                    middlewareFailures = engine.middleware().failures(),
                )
            }
            _state.value = _state.value.copy(
                running = snapshot.running,
                port = snapshot.port,
                localUrl = snapshot.localUrl,
                lanUrls = snapshot.lanUrls,
                pool = snapshot.pool,
                today = snapshot.today,
                daily = snapshot.daily,
                total = snapshot.total,
                providers = snapshot.providers,
                accounts = snapshot.accounts,
                customProviders = snapshot.customProviders,
                calls = snapshot.calls,
                logs = snapshot.logs,
                settings = snapshot.settings,
                proxy = snapshot.proxy,
                proxyTargets = snapshot.proxyTargets,
                keepAlive = snapshot.keepAlive,
                security = snapshot.security,
                evidences = snapshot.evidences,
                promptRewriteEvidences = snapshot.promptRewriteEvidences,
                modelExposure = snapshot.modelExposure,
                failover = snapshot.failover,
                overlayKeepAlive = snapshot.overlayKeepAlive,
                liveNotification = snapshot.liveNotification,
                startOnBoot = snapshot.startOnBoot,
                clientKeys = snapshot.clientKeys,
                clientKeyUsages = snapshot.clientKeyUsages,
                routingGroups = snapshot.routingGroups,
                pricing = snapshot.pricing,
                middleware = snapshot.middleware,
                middlewareFailures = snapshot.middlewareFailures,
            )
        }
    }

    /**
     * 只刷新记录（调用记录 + 请求日志）。
     *
     * 供「记录」页的定时轮询用：那里每 5 秒刷一次，没必要顺带枚举局域网、
     * 复制账号池状态与设置（这些都是低频变化的数据）。
     */
    fun refreshRecords() {
        viewModelScope.launch {
            val (calls, logs) = withContext(Dispatchers.IO) {
                engine.callLogStore.list() to engine.requestLog.lines()
            }
            val current = _state.value
            // 记录页每 5 秒轮询一次：内容没变就不赋值。CallRecord 带大段请求/响应原文，
            // 整体 equals 在主线程上是 O(总字符数) 的开销。
            if (calls.size == current.calls.size && logs.size == current.logs.size &&
                calls.firstOrNull()?.id == current.calls.firstOrNull()?.id &&
                // 用 seq（单调自增）而不是时间戳：同一毫秒内的多条新日志时间戳相同，会漏刷一轮
                logs.firstOrNull()?.seq == current.logs.firstOrNull()?.seq
            ) {
                return@launch
            }
            _state.value = current.copy(calls = calls, logs = logs)
        }
    }

    /**
     * 单独刷新存储占用（用量统计页展示用）。
     *
     * 刻意不放在 [refresh] 里：它要扫全部加密存储键并遍历缓存目录，代价高，
     * 而记录页每 5 秒就会调一次 refresh。
     */
    fun refreshStorage() {
        viewModelScope.launch {
            val (report, count) = withContext(Dispatchers.IO) {
                engine.storageReport() to engine.callLogStore.storedCount()
            }
            _state.value = _state.value.copy(storage = report, storedCalls = count)
        }
    }

    /**
     * 清理缓存类占用（更新包、崩溃日志、完整原文溢出），保留调用记录与用量。
     *
     * 这是「空间吃紧但不想丢历史」时的默认动作：删掉的只是能从记录重新生成或无关紧要的副本。
     */
    fun clearCaches() = action(alsoRefreshStorage = true) {
        val (bytes, files) = engine.clearCaches()
        if (files == 0L) "没有可清理的缓存" else "已清理 ${StorageAudit.formatSize(bytes)}（$files 个文件）"
    }

    fun refreshModels(silent: Boolean = false, forceRefresh: Boolean = false) {
        val gen = ++modelsGeneration
        modelsFetchedAt = System.currentTimeMillis()
        viewModelScope.launch {
            // 已有目录可展示时降级为静默：旧数据立即可见，新数据分批到货逐组替换，不弹全屏 busy
            val quiet = silent || _state.value.models.isNotEmpty()
            if (!quiet) _state.value = _state.value.copy(busy = "正在拉取模型目录")
            val participants = withContext(Dispatchers.IO) {
                engine.providers().filter { it.enabled }.map { it.id }
            }
            if (gen != modelsGeneration) return@launch
            _state.value = _state.value.copy(
                modelsLoading = true,
                modelsError = "",
                modelLoadStates = participants.associateWith { ModelLoadState.Loading as ModelLoadState },
            )
            val (catalog, error) = withContext(Dispatchers.IO) {
                runCatching {
                    engine.modelsStreaming(forceRefresh = forceRefresh) { chunk ->
                        viewModelScope.launch {
                            if (gen == modelsGeneration) applyModelsChunk(chunk)
                        }
                    }
                }.fold(
                    { it to "" },
                    { ModelsCatalog(emptyList()) to (it.message ?: "拉取失败") },
                )
            }
            if (gen != modelsGeneration) return@launch
            // 全部完成后用最终聚合覆盖：失败供应商的旧条目随之清除（与整体刷新语义一致）
            val providerError = catalog.failures.entries.joinToString("；") { "${it.key}：${it.value}" }
            _state.value = _state.value.copy(
                models = catalog.models,
                modelsLoading = false,
                modelsError = listOf(error, providerError).filter { it.isNotEmpty() }.joinToString("；"),
                busy = if (quiet) _state.value.busy else "",
            )
            // 清名单要读写加密存储（同步落盘），放到 IO 线程，避免主线程卡帧
            pruneStaleExposure(catalog.models)
        }
    }

    /**
     * 清掉开放名单里远端已不存在的模型。
     *
     * 只处理「本轮真的拉到了模型」的前缀：拉不到（无账号、上游临时故障）时目录可能只是暂时取不到，
     * 不能凭此抹掉用户的勾选。
     */
    private suspend fun pruneStaleExposure(live: List<RoutedModel>) {
        if (live.isEmpty()) return
        val current = engine.modelExposureSettings()
        if (current.exposed.isEmpty()) return
        val liveIds = live.map { it.fullId }.toSet()
        val prefixes = live.map { it.routePrefix }.toSet()
        val stale = current.exposed.filter { it.substringBefore('/') in prefixes && it !in liveIds }
        if (stale.isEmpty()) return
        // 同步落盘（加密存储 commit），必须在 IO 线程
        withContext(Dispatchers.IO) {
            engine.updateModelExposure(current.copy(exposed = current.exposed - stale.toSet()))
        }
        _state.value = _state.value.copy(modelExposure = engine.modelExposureSettings())
    }

    /**
     * 进入模型页时首次拉取：本次进程内还没拉过才拉，之后进入不再自动重拉。
     *
     * 模型目录只在「首次进入模型页」与「手动刷新」时更新，避免每次切页都打上游。
     */
    fun ensureModelsLoaded() {
        if (modelsFetchedAt == 0L) refreshModels()
    }

    /** 流式增量：把一个供应商就绪的目录合并进 state（已在主线程串行执行，替换该供应商旧条目）。 */
    private fun applyModelsChunk(chunk: ProviderModelsChunk) {
        val current = _state.value
        val states = current.modelLoadStates.toMutableMap()
        val failure = chunk.error
        states[chunk.providerId] =
            if (failure != null) ModelLoadState.Failed(failure) else ModelLoadState.Done(chunk.models.size)
        _state.value = current.copy(
            models = current.models.filter { it.providerId != chunk.providerId } + chunk.models,
            modelLoadStates = states,
        )
    }

    /** 对指定模型执行一次轻量连通性与延迟探测。 */
    fun testModel(routedModel: RoutedModel) {
        val fullId = routedModel.fullId
        val current = _state.value.modelTestLatencies.toMutableMap()
        current[fullId] = ModelTestStatus.Testing
        _state.value = _state.value.copy(modelTestLatencies = current)

        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                engine.probeModelLatency(routedModel.providerId, routedModel.model.id, routedModel.region)
            }
            val updated = _state.value.modelTestLatencies.toMutableMap()
            updated[fullId] = if (result.latencyMs > 0) {
                ModelTestStatus.Success(result.latencyMs)
            } else {
                ModelTestStatus.Failed(result.error.ifEmpty { "连接失败" })
            }
            _state.value = _state.value.copy(modelTestLatencies = updated)
        }
    }

    // ------------------------------------------------------------------ 模型开放名单

    fun updateModelExposure(updated: ModelExposureSettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateModelExposure(updated) }
            _state.value = _state.value.copy(modelExposure = updated)
        }
    }

    /** 单个模型勾选/取消勾选。 */
    fun toggleModelExposed(fullId: String, checked: Boolean) {
        val current = engine.modelExposureSettings()
        val exposed = current.exposed.toMutableSet()
        if (checked) exposed.add(fullId) else exposed.remove(fullId)
        updateModelExposure(current.copy(exposed = exposed))
    }

    /** 按分组（routePrefix）批量勾选/取消勾选当前已加载的模型。 */
    fun toggleGroupExposed(routePrefix: String, checked: Boolean) {
        val current = engine.modelExposureSettings()
        val exposed = current.exposed.toMutableSet()
        val groupIds = _state.value.models.filter { it.routePrefix == routePrefix }.map { it.fullId }
        if (checked) exposed.addAll(groupIds) else exposed.removeAll(groupIds.toSet())
        updateModelExposure(current.copy(exposed = exposed))
    }

    fun consumeNotice() {
        _state.value = _state.value.copy(notice = "")
    }

    /** 直接弹一条提示（供 UI 组件上报本地错误）。 */
    fun notice(message: String) {
        _state.value = _state.value.copy(notice = message)
    }

    // ------------------------------------------------------------------ 服务

    fun startGateway() {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在启动服务")
            // 先拉前台服务再启动引擎：startForegroundService 立即弹出通知，
            // engine.start() 幂等（server != null 直接返回），Service 里会再调一次兑底
            ContextCompat.startForegroundService(app, Intent(app, GatewayService::class.java))
            val error = withContext(Dispatchers.IO) {
                runCatching { engine.start() }.exceptionOrNull()?.let { it.message ?: "启动失败" }
            }
            _state.value = _state.value.copy(busy = "")
            if (error != null) {
                // 引擎没起来就撤掉前台通知，避免「通知说运行中、端口没人听」
                app.stopService(Intent(app, GatewayService::class.java))
                _state.value = _state.value.copy(notice = "启动失败：$error")
            } else {
                // 兜底：若服务在启动竞态里先退了（onStartCommand 时引擎还没就绪会
                // stopSelf），这里把服务再拉回来——引擎在跑就必须有服务看管，
                // 否则又回到「端口开着、无人看管」的孤儿态。onStartCommand 幂等。
                ContextCompat.startForegroundService(app, Intent(app, GatewayService::class.java))
                dev.aigw.app.data.KeepAlivePrefs.setWantRunning(engine.store(), true)
            }
            refresh()
            requestTileUpdate()
        }
    }

    /**
     * 应用打开时恢复上次状态（见 [dev.aigw.app.data.KeepAlivePrefs.wantRunning]）。
     * 只在意图为真、且引擎确实没在跑时动作一次，不会与用户手动操作打架。
     */
    private fun maybeAutoResume() {
        if (engine.isRunning()) return
        if (!dev.aigw.app.data.KeepAlivePrefs.wantRunning(engine.store())) return
        startGateway()
        _state.value = _state.value.copy(notice = "已自动恢复上次的运行状态")
    }

    fun stopGateway() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.stop() }
            dev.aigw.app.data.KeepAlivePrefs.setWantRunning(engine.store(), false)
            app.stopService(Intent(app, GatewayService::class.java))
            _state.value = _state.value.copy(notice = "服务已停止")
            refresh()
            requestTileUpdate()
        }
    }

    /** App 内启停后让控制中心磁贴同步状态。 */
    private fun requestTileUpdate() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            TileService.requestListeningState(
                app,
                ComponentName(app, GatewayTileService::class.java),
            )
        }
    }

    // ------------------------------------------------------------------ 设置

    fun updateSettings(updated: GatewaySettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateSettings(updated) }
            refresh()
        }
    }

    fun updateSecuritySettings(updated: dev.aigw.core.security.SecuritySettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateSecuritySettings(updated) }
            refresh()
        }
    }

    fun updateFailoverSettings(updated: dev.aigw.core.failover.ModelFailoverSettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateFailoverSettings(updated) }
            refresh()
        }
    }

    // ------------------------------------------------------------ 客户端密钥

    /** 新建密钥；[onCreated] 在创建后回调（用于立刻把新密钥展示给用户复制，之后仍可在列表里查看）。 */
    fun addClientKey(
        name: String,
        secret: String?,
        allowedModels: List<String>,
        limits: List<dev.aigw.core.gateway.KeyLimit>,
        onCreated: (dev.aigw.core.gateway.ClientKey) -> Unit = {},
    ) {
        viewModelScope.launch {
            val created = withContext(Dispatchers.IO) {
                runCatching { engine.clientKeyStore.add(name, secret, allowedModels, limits) }.getOrNull()
            }
            if (created == null) {
                _state.value = _state.value.copy(notice = "密钥不合法：长度需 8~256 个可打印字符且不能重复")
            } else {
                onCreated(created)
            }
            refresh()
        }
    }

    fun updateClientKey(key: dev.aigw.core.gateway.ClientKey) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.clientKeyStore.update(key) }
            refresh()
        }
    }

    fun removeClientKey(id: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                engine.clientKeyStore.remove(id)
                engine.clientKeyUsage.clear(id)
            }
            refresh()
        }
    }

    /** 轮换密钥：[onRotated] 拿到新密钥后立刻展示给用户；旧密钥立即失效，新密钥之后仍可在列表里查看。 */
    fun rotateClientKey(id: String, onRotated: (String) -> Unit) {
        viewModelScope.launch {
            val secret = withContext(Dispatchers.IO) { engine.clientKeyStore.rotate(id) }
            if (secret != null) onRotated(secret)
            refresh()
        }
    }

    fun resetClientKeyUsage(id: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.clientKeyUsage.reset(id) }
            refresh()
        }
    }

    // ------------------------------------------------------------ 路由组 / 价格 / 改写

    fun updateRoutingGroups(updated: dev.aigw.core.gateway.RoutingGroupSettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateRoutingGroups(updated) }
            refresh()
        }
    }

    fun updatePricing(updated: dev.aigw.core.usage.PricingTable) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updatePricingTable(updated) }
            refresh()
        }
    }

    fun updateMiddleware(updated: dev.aigw.core.gateway.MiddlewareSettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateMiddlewareSettings(updated) }
            refresh()
        }
    }

    /**
     * 开关「悬浮窗保活」：落盘后立即生效。
     *
     * 悬浮窗只在**网关服务运行时**显示（它服务于保活，网关没跑时没有意义）；
     * 未启动时只记开关，下次启动网关时由前台服务拉起。
     */
    fun setOverlayKeepAlive(enabled: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { dev.aigw.app.data.KeepAlivePrefs.setOverlayEnabled(engine.store(), enabled) }
            if (enabled) {
                if (!engine.isRunning()) {
                    notice("已开启，悬浮窗将在网关服务启动后显示")
                } else {
                    val label = "网关 ${engine.settings().port}"
                    val shown = dev.aigw.app.service.FloatingKeepAlive.show(app, label)
                    notice(
                        if (shown) "悬浮窗保活已开启"
                        else "已开启，但缺少「显示在其他应用上层」权限，请在上方授权",
                    )
                }
            } else {
                dev.aigw.app.service.FloatingKeepAlive.hide(app)
                notice("悬浮窗保活已关闭")
            }
            refresh()
        }
    }

    /**
     * 开关「开机自动恢复」：落盘后由 [dev.aigw.app.service.GatewayBootReceiver] 在
     * BOOT_COMPLETED / MY_PACKAGE_REPLACED 时读取并拉起前台服务。
     *
     * 只影响「下次开机」；当前这次运行不受影响，所以这里不碰服务。
     */
    fun setStartOnBoot(enabled: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dev.aigw.app.data.KeepAlivePrefs.setStartOnBoot(engine.store(), enabled)
            }
            notice(if (enabled) "已开启：手机重启或应用更新后自动恢复网关" else "已关闭：重启后不会自动恢复网关")
            refresh()
        }
    }

    /**
     * 授权返回后重新应用悬浮窗：仅在网关服务运行时补显示（开关开着且未在显示）。
     */
    fun reapplyOverlayIfEnabled() {
        if (!engine.isRunning()) return
        if (!dev.aigw.app.data.KeepAlivePrefs.overlayEnabled(engine.store())) return
        if (dev.aigw.app.service.FloatingKeepAlive.isShowing()) return
        dev.aigw.app.service.FloatingKeepAlive.show(app, "网关 ${engine.settings().port}")
    }

    /**
     * 开关「实时状态通知」（Android 16 Live Updates）。
     *
     * 发布本身由前台服务按在途请求驱动，这里只负责落盘 + 把新开关值同步给通知器：
     * 关闭时立即撤销正在显示的那条，不必等服务重启。
     */
    fun setLiveNotification(enabled: Boolean) {
        _state.value = _state.value.copy(liveNotification = enabled)
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dev.aigw.app.data.KeepAlivePrefs.setLiveNotificationEnabled(engine.store(), enabled)
            }
            dev.aigw.app.service.LiveStatusNotifier.setEnabled(app, enabled)
            notice(if (enabled) "实时状态通知已开启" else "实时状态通知已关闭")
        }
    }

    /** 重新加载反审核脱敏处理链。 */
    fun reloadSanitizerPipeline() = action {
        val count = engine.reloadSanitizerPipeline()
        "处理链已重载，生效规则数：$count"
    }

    /** 清空出网取证流水。 */
    fun clearEvidences() {
        engine.sanitizer.clearEvidence()
        _state.value = _state.value.copy(evidences = emptyList())
    }

    /** 清空风控提示词替换的命中记录。 */
    fun clearPromptRewriteEvidences() {
        engine.promptRewriter.clearEvidence()
        _state.value = _state.value.copy(promptRewriteEvidences = emptyList())
    }

    /** 开关某个内置替换预设。 */
    fun togglePromptRewritePreset(setName: String) {
        val current = engine.securitySettings().effectivePromptPresets()
        val next = if (setName in current) current - setName else current + setName
        // 存全量列表：空列表会被当成「未配置」而回落到全部开启，所以必须先落成显式集合。
        updateSecuritySettings(engine.securitySettings().copy(promptRewritePresets = next.toList()))
    }

    /** 新增一条自定义替换规则。 */
    fun addPromptRewriteRule(name: String, pattern: String, replacement: String) {
        val trimmed = pattern.trim()
        if (trimmed.isEmpty()) {
            notice("匹配文本不能为空")
            return
        }
        val settings = engine.securitySettings()
        val rule = dev.aigw.core.security.PromptRule(
            name = name.trim().ifEmpty { "自定义/${trimmed.take(24)}" },
            pattern = trimmed,
            replacement = replacement,
        )
        updateSecuritySettings(settings.copy(promptRewriteRules = settings.promptRewriteRules + rule))
    }

    /** 删除一条自定义替换规则。 */
    fun removePromptRewriteRule(rule: dev.aigw.core.security.PromptRule) {
        val settings = engine.securitySettings()
        updateSecuritySettings(settings.copy(promptRewriteRules = settings.promptRewriteRules - rule))
    }

    /** 禁用一条内置替换规则（内置规则写死在代码里，用禁用列表实现「删除」）。 */
    fun disableBuiltinPromptRule(ruleName: String) {
        val settings = engine.securitySettings()
        if (settings.isBuiltinRuleDisabled(ruleName)) return
        updateSecuritySettings(
            settings.copy(promptRewriteDisabledRules = settings.promptRewriteDisabledRules + ruleName),
        )
    }

    /** 恢复一条被禁用的内置规则。 */
    fun enableBuiltinPromptRule(ruleName: String) {
        val settings = engine.securitySettings()
        updateSecuritySettings(
            settings.copy(promptRewriteDisabledRules = settings.promptRewriteDisabledRules - ruleName),
        )
    }

    /** 恢复全部被禁用的内置规则。 */
    fun enableAllBuiltinPromptRules() {
        val settings = engine.securitySettings()
        if (settings.promptRewriteDisabledRules.isEmpty()) return
        updateSecuritySettings(settings.copy(promptRewriteDisabledRules = emptyList()))
    }

    /** 导出全部自定义规则（JSON 文本），供用户存成文件或分享。 */
    fun exportPromptRewriteRules(): String =
        dev.aigw.core.security.PromptRiskRewriter.encodeRules(engine.securitySettings().promptRewriteRules)

    /**
     * 导入规则。同名（name）的覆盖，其余追加，所以重复导入同一份文件不会堆出重复规则。
     *
     * @return 导入的条数；解析失败返回 -1。
     */
    fun importPromptRewriteRules(raw: String): Int {
        val parsed = dev.aigw.core.security.PromptRiskRewriter.decodeRules(raw)
            ?: return -1
        if (parsed.isEmpty()) return 0
        val settings = engine.securitySettings()
        val existing = settings.promptRewriteRules.associateBy { it.name }
        val merged = LinkedHashMap<String, dev.aigw.core.security.PromptRule>()
        for ((name, rule) in existing) merged[name] = rule
        for (rule in parsed) merged[rule.name] = rule
        updateSecuritySettings(settings.copy(promptRewriteRules = merged.values.toList()))
        return parsed.size
    }

    fun setDynamicColor(enabled: Boolean) {
        _state.value = _state.value.copy(dynamicColor = enabled)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setDynamicColor(enabled) } }
    }

    /** 切换明暗模式（立即生效并落盘）。 */
    fun setThemeMode(mode: ThemeMode) {
        _state.value = _state.value.copy(themeMode = mode)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setThemeMode(mode) } }
    }

    /** 设置页面底色；[hex] 为 null 表示清除覆盖（恢复默认底色）。 */
    fun setBackgroundOverride(hex: String?) {
        if (hex == null) {
            _state.value = _state.value.copy(backgroundOverride = null)
            viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setBackgroundHex(null) } }
            return
        }
        val parsed = parseHexColor(hex)
        if (parsed == null) {
            notice("颜色代码需要是 #RRGGBB 格式")
            return
        }
        _state.value = _state.value.copy(backgroundOverride = parsed)
        val code = formatHex(parsed)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setBackgroundHex(code) } }
    }

    /**
     * 设置金色渐变两端；任一非法则整组忽略并提示。
     *
     * 界面状态立即更新（取色拖动时每帧都会调用），落盘走 300ms 去抖：
     * 加密存储的写入是同步阻塞的，逐帧落盘会让拖动明显掉帧。
     */
    fun setGoldColors(startHex: String, endHex: String) {
        val start = parseHexColor(startHex)
        val end = parseHexColor(endHex)
        if (start == null || end == null) {
            notice("颜色代码需要是 #RRGGBB 格式")
            return
        }
        _state.value = _state.value.copy(goldStart = start, goldEnd = end)
        val startCode = formatHex(start)
        val endCode = formatHex(end)
        persistAppearanceJob?.cancel()
        persistAppearanceJob = viewModelScope.launch {
            delay(GOLD_PERSIST_DEBOUNCE_MS)
            withContext(Dispatchers.IO) {
                appearance.setGoldStartHex(startCode)
                appearance.setGoldEndHex(endCode)
            }
        }
    }

    /** 恢复默认外观（界面风格、明暗模式、页面底色、金色渐变、悬浮底栏、两风格自定义）。 */
    fun resetAppearance() {
        persistAppearanceJob?.cancel()
        _state.value = _state.value.copy(
            uiStyle = UiStyle.Default,
            themeMode = ThemeMode.System,
            backgroundOverride = null,
            goldStart = defaultAppColors.goldStart,
            goldEnd = defaultAppColors.goldEnd,
            floatingNavBar = false,
            md3Seed = md3DefaultSeed,
            md3Contrast = Md3Contrast.Standard,
            miuixKeyColor = miuixDefaultKeyColor,
            miuixPaletteStyle = MiuixPaletteStyle.TonalSpot,
            miuixColorSpec = MiuixColorSpec.Spec2021,
            miuixDynamicColor = false,
        )
        viewModelScope.launch {
            withContext(Dispatchers.IO) { appearance.reset() }
            _state.value = _state.value.copy(notice = "外观主题已恢复默认")
        }
    }

    /** 底部导航悬浮开关。 */
    fun setFloatingNavBar(enabled: Boolean) {
        _state.value = _state.value.copy(floatingNavBar = enabled)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setFloatingNavBar(enabled) } }
    }

    /** 切换界面风格（立即生效并落盘）。 */
    fun setUiStyle(style: UiStyle) {
        _state.value = _state.value.copy(uiStyle = style)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setUiStyle(style) } }
    }

    /** 设置 MD3 源色（hex，需为 #RRGGBB）。 */
    fun setMd3Seed(hex: String) {
        val parsed = parseHexColor(hex)
        if (parsed == null) {
            notice("颜色代码需要是 #RRGGBB 格式")
            return
        }
        _state.value = _state.value.copy(md3Seed = parsed)
        val code = formatHex(parsed)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setMd3SeedHex(code) } }
    }

    /** 设置 MD3 对比度档位。 */
    fun setMd3Contrast(contrast: Md3Contrast) {
        _state.value = _state.value.copy(md3Contrast = contrast)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setMd3Contrast(contrast) } }
    }

    /** 设置 Miuix 主题色（hex，需为 #RRGGBB）。 */
    fun setMiuixKeyColor(hex: String) {
        val parsed = parseHexColor(hex)
        if (parsed == null) {
            notice("颜色代码需要是 #RRGGBB 格式")
            return
        }
        _state.value = _state.value.copy(miuixKeyColor = parsed)
        val code = formatHex(parsed)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setMiuixKeyHex(code) } }
    }

    /** 设置 Miuix 色板风格。 */
    fun setMiuixPaletteStyle(style: MiuixPaletteStyle) {
        _state.value = _state.value.copy(miuixPaletteStyle = style)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setMiuixPaletteStyle(style) } }
    }

    /** 设置 Miuix 色彩规格。 */
    fun setMiuixColorSpec(spec: MiuixColorSpec) {
        _state.value = _state.value.copy(miuixColorSpec = spec)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setMiuixColorSpec(spec) } }
    }

    /** Miuix 跟随系统壁纸取色开关。 */
    fun setMiuixDynamicColor(enabled: Boolean) {
        _state.value = _state.value.copy(miuixDynamicColor = enabled)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setMiuixDynamicColor(enabled) } }
    }

    /**
     * 保存首页布局：顺序与隐藏项一起落盘。
     *
     * 编辑模式下每次拖动/删除都调一次（FlClash 也是拖完即落盘），
     * 这样中途退出或进程被杀都不会丢掉刚才的调整。
     */
    fun saveHomeLayout(order: List<HomeWidget>, hidden: Set<HomeWidget>) {
        _state.value = _state.value.copy(homeOrder = order, homeHidden = hidden)
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                homeLayout.setOrder(order)
                homeLayout.setHidden(hidden)
            }
        }
    }

    fun providerSettings(providerId: String): ProviderSettings = engine.providerSettings(providerId)

    fun updateProviderSettings(providerId: String, settings: ProviderSettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateProviderSettings(providerId, settings) }
            refresh()
        }
    }

    // ------------------------------------------------------------------ 登录

    /**
     * 设备授权的区域感知版本（WorkBuddy）：先把区域同步写进供应商设置，
     * 引擎开登录页时才能读到正确的端点（cn=copilot.tencent.com / global=workbuddy.ai）。
     */
    fun beginDeviceLogin(providerId: String, region: String) {
        val settings = providerSettings(providerId)
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                engine.updateProviderSettings(providerId, settings.copy(options = settings.options + ("region" to region)))
            }
        }
        beginBrowserLogin(providerId, region)
    }

    fun providerOption(providerId: String, key: String, fallback: String = ""): String =
        providerSettings(providerId).option(key, fallback)

    fun updateProviderOption(providerId: String, key: String, value: String) {
        val settings = providerSettings(providerId)
        updateProviderSettings(providerId, settings.copy(options = settings.options + (key to value)))
    }

    /**
     * 打开系统浏览器完成登录（Trae / Antigravity / WorkBuddy）。
     *
     * 网关会在本地临时监听回调端口（Trae 51120、Antigravity 51121），
     * 浏览器完成登录后由网关接住回调并落池；WorkBuddy 没有本地回调，
     * 返回轮询用的 state，由 [pollDeviceLogin] 换取 token。
     */
    fun beginBrowserLogin(providerId: String, region: String = "") {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在准备登录")
            val result = withContext(Dispatchers.IO) {
                runCatching { engine.beginBrowserLogin(providerId, region) }
            }
            _state.value = _state.value.copy(busy = "")
            result.fold(
                onSuccess = { ticket ->
                    // 先拉起前台服务再开浏览器：回调端口在本进程里，进程若被判 idle 冻结，
                    // 授权结果就只能挂在 listen backlog 里没人应答（浏览器一直转圈）
                    LoginWaitService.start(app)
                    if (!openLoginPage(ticket.loginUrl)) {
                        LoginWaitService.stop(app)
                        _state.value = _state.value.copy(notice = "没有可用的浏览器，无法打开登录页")
                        return@fold
                    }
                    if (ticket.pollState.isNotEmpty()) {
                        // 用票据自带的区域轮询：授权页创建在哪个区域，就只能在该区域查这个 state
                        pollDeviceLogin(providerId, ticket.pollState, ticket.region)
                    } else {
                        _state.value = _state.value.copy(notice = "已在浏览器打开登录页，完成后会自动添加账号")
                    }
                },
                onFailure = {
                    LoginWaitService.stop(app)
                    _state.value = _state.value.copy(notice = it.message ?: "打开登录页失败")
                },
            )
        }
    }

    /**
     * 用 Custom Tab 打开登录页，而不是裸 [Intent.ACTION_VIEW]。
     *
     * 裸 intent 会把登录页甩给外部浏览器，本应用随即被推到后台；Custom Tab 至少与宿主
     * 保持返回栈关系，观感和返回行为都更接近应用内（rikkahub 也是这么做的）。
     * 但真正保住回调端口的是 [LoginWaitService] 提供的前台服务级别 —— 只有它能让本进程
     * 在后台期间不被判 idle 冻结，单靠 Custom Tab 挡不住。
     *
     * 设备上没有 Custom Tab 提供方时退回系统浏览器。
     */
    private fun openLoginPage(url: String): Boolean {
        val opened = runCatching {
            val customTabs = CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
            customTabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            customTabs.launchUrl(app, Uri.parse(url))
            true
        }.getOrDefault(false)
        return opened || openBrowser(url)
    }

    private fun openBrowser(url: String): Boolean = runCatching {
        app.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.isSuccess

    /**
     * 设备授权（WorkBuddy）：浏览器里登录完成后轮询换取 token，最长 5 分钟。
     */
    fun pollDeviceLogin(providerId: String, state: String, region: String = "") {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "等待授权完成")
            val deadline = System.currentTimeMillis() + 5 * 60 * 1000
            var message = "授权超时，请重试"
            while (System.currentTimeMillis() < deadline) {
                val poll = withContext(Dispatchers.IO) { engine.pollDeviceAuth(providerId, state, region) }
                when (poll) {
                    is DeviceAuthPoll.Pending -> delay(3_000)
                    is DeviceAuthPoll.Success -> {
                        LoginWaitService.stop(app)
                        _state.value = _state.value.copy(busy = "", notice = "登录成功：${poll.account.nickname.ifEmpty { poll.account.uid }}")
                        refresh()
                        return@launch
                    }
                    is DeviceAuthPoll.Failed -> {
                        message = poll.error
                        break
                    }
                }
            }
            LoginWaitService.stop(app)
            _state.value = _state.value.copy(busy = "", notice = message)
            refresh()
        }
    }

    /** 用当前填写的地址与 Key 拉取模型列表（新建供应商时还没保存也能用）。 */
    fun fetchCustomModels(baseUrl: String, apiKey: String, onResult: (List<String>, String) -> Unit) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在拉取模型")
            val result = withContext(Dispatchers.IO) {
                runCatching { CustomProvider.fetchModels(baseUrl, apiKey) }
            }
            _state.value = _state.value.copy(busy = "")
            result.fold(
                onSuccess = { fetched -> onResult(fetched.models, fetched.error) },
                onFailure = { onResult(emptyList(), it.message ?: "拉取失败") },
            )
        }
    }

    /** 发短信验证码（msgid 内部暂存）；[onResult] 回传错误信息（空串表示成功）。 */
    fun sendSmsCode(
        providerId: String,
        phone: String,
        ccode: String = "86",
        onResult: (String) -> Unit = {},
    ) {
        val remain = smsResendRemaining(providerId)
        if (remain > 0) {
            val message = "请 $remain 秒后再获取验证码"
            notice(message)
            onResult(message)
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在发送验证码")
            val result = withContext(Dispatchers.IO) {
                runCatching { engine.sendSmsCode(providerId, phone, ccode.ifBlank { "86" }) }
            }
            _state.value = _state.value.copy(busy = "")
            result.fold(
                onSuccess = {
                    smsMsgIds[providerId] = it
                    smsResendAt[providerId] = System.currentTimeMillis() + SMS_RESEND_INTERVAL_MS
                    _state.value = _state.value.copy(notice = "验证码已发送")
                    onResult("")
                },
                onFailure = {
                    val message = it.message ?: "发送验证码失败"
                    _state.value = _state.value.copy(notice = message)
                    onResult(message)
                },
            )
        }
    }

    /** 距离下次可发送验证码还有多少秒（0 表示可以发）。 */
    fun smsResendRemaining(providerId: String): Int {
        val at = smsResendAt[providerId] ?: return 0
        val remain = (at - System.currentTimeMillis()) / 1000
        return remain.coerceAtLeast(0).toInt()
    }

    fun smsLogin(
        providerId: String,
        phone: String,
        code: String,
        ccode: String = "86",
        onResult: (String) -> Unit = {},
    ) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在登录")
            val msgid = smsMsgIds[providerId].orEmpty()
            val outcome = withContext(Dispatchers.IO) {
                engine.completeSmsLogin(providerId, phone, code, msgid, ccode.ifBlank { "86" })
            }
            _state.value = _state.value.copy(busy = "", notice = noticeOf(outcome))
            onResult(if (outcome.ok) "" else outcome.error)
            refresh()
        }
    }

    /** 粘贴凭证导入（Trae 的凭证 JSON、自定义供应商的 API Key）。 */
    fun importCredentials(providerId: String, raw: String) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在导入")
            val outcome = withContext(Dispatchers.IO) { engine.importAccountJson(providerId, raw) }
            _state.value = _state.value.copy(busy = "", notice = noticeOf(outcome))
            refresh()
        }
    }

    /** 添加自定义供应商账号：每个 key 一个账号，名称可选（默认用供应商名）；同时保存供应商的模型列表。 */
    fun addCustomAccount(providerId: String, nickname: String, apiKey: String, models: List<String>) = action {
        val key = apiKey.trim()
        if (key.isEmpty()) throw IllegalStateException("API Key 不能为空")
        val provider = engine.registry.get(providerId) as? CustomProvider
            ?: throw IllegalStateException("供应商不存在")
        val uid = CustomProvider.uidOf(key)
        if (engine.account(providerId, uid) != null) throw IllegalStateException("这个 API Key 已经添加过了")
        engine.addAccount(providerId, uid, nickname.trim().ifEmpty { provider.displayName }, CustomProvider.secretOf(key))
        saveCustomModels(providerId, models)
        "账号已添加"
    }

    /** 把模型列表写入供应商配置（供「添加账号」时一并保存）。 */
    private fun saveCustomModels(providerId: String, models: List<String>) {
        val repository = engine.settingsRepository
        if (repository.loadCustomProviders().none { it.providerId == providerId }) return
        repository.saveCustomProviders(
            repository.loadCustomProviders().map { if (it.providerId == providerId) it.copy(models = models) else it },
        )
        engine.reloadCustomProviders()
    }

    /** 修改账号显示名称。 */
    fun renameAccount(providerId: String, uid: String, nickname: String) = action {
        val account = engine.account(providerId, uid) ?: throw IllegalStateException("账号不存在")
        val name = nickname.trim()
        if (name.isEmpty()) throw IllegalStateException("名称不能为空")
        engine.addAccount(providerId, uid, name, account.secret)
        "名称已更新"
    }

    /** 读账号的 API Key（仅自定义供应商的凭证里有）。 */
    fun accountApiKey(providerId: String, uid: String): String {
        val account = engine.account(providerId, uid) ?: return ""
        return runCatching {
            com.google.gson.JsonParser.parseString(account.secret).asJsonObject.get("apiKey")?.asString.orEmpty()
        }.getOrDefault("")
    }

    /** 读自定义供应商已保存的模型列表。 */
    fun customModels(providerId: String): List<String> {
        val provider = engine.registry.get(providerId) as? CustomProvider ?: return emptyList()
        return provider.savedModels()
    }

    /** 读自定义供应商的接口地址。 */
    fun customBaseUrl(providerId: String): String {
        val provider = engine.registry.get(providerId) as? CustomProvider ?: return ""
        return provider.baseUrl
    }

    private fun noticeOf(outcome: LoginOutcome): String =
        if (outcome.ok) "登录成功：${outcome.nickname.ifEmpty { outcome.uid }}" else "失败：${outcome.error}"

    // ------------------------------------------------------------------ 账号

    fun setAccountEnabled(providerId: String, uid: String, enabled: Boolean) = action {
        engine.setAccountEnabled(providerId, uid, enabled)
        if (enabled) "已启用该账号" else "已停用该账号"
    }

    fun removeAccount(providerId: String, uid: String) = action {
        if (!engine.removeAccount(providerId, uid)) throw IllegalStateException("账号不存在")
        "账号已删除"
    }

    /** 调整账号使用优先级（↑/↓）：排在前面的先用，同级仍按余额。 */
    fun moveAccountPriority(providerId: String, uid: String, up: Boolean) = action {
        if (!engine.moveAccountPriority(providerId, uid, up)) throw IllegalStateException("已到列表尽头")
        ""
    }

    /** 导出账号为 JSON 文本；[selection] 为 `providerId/uid` 集合，空集表示全部。 */
    fun exportAccountsJson(selection: Set<String>): String = engine.exportAccounts(selection)

    /** 解析导出内容（只读），供导入前预览；格式不对抛错，消息可直接展示。 */
    fun parseAccountTransfer(json: String) = engine.parseAccountTransfer(json)

    /** 导入勾选的账号；返回逐条结果。 */
    fun importAccountsJson(json: String, selection: Set<String>, overwrite: Boolean) =
        engine.importAccounts(json, overwrite, selection)

    /**
     * 刷新额度；uid 为空表示刷新该供应商的全部账号。
     *
     * 单账号与「某个供应商全部账号」都可能从供应商详情页这类没有批量结果面板的页面触发，
     * 所以走提示（notice）而不是结果面板；全局的「刷新全部额度」才走 [runBatch]（首页/任务中心有面板）。
     */
    fun refreshCredits(providerId: String, uid: String?) {
        if (uid != null) {
            action {
                val result = engine.refreshCredits(providerId, uid)
                if (result.error.isNotEmpty()) throw IllegalStateException(result.error)
                "额度已刷新"
            }
            return
        }
        // 有界并发（默认并发度）替掉串行；结果汇总成一句话，避免整批失败拼成一条读不完的串。
        action {
            val results = engine.refreshAllCredits(providerId)
            if (results.isEmpty()) throw IllegalStateException("该供应商还没有账号")
            summarizeCredits(results, "（${results.size} 个账号）")
        }
    }

    /** 刷新全部供应商的额度（首页 / 任务中心入口）：有进度与结构化结果面板。 */
    fun refreshAllCredits() = runBatch("刷新额度") { onProgress ->
        if (engine.accounts().isEmpty()) throw IllegalStateException("还没有账号，先去「供应商」页添加")
        engine.refreshAllCredits(onProgress = onProgress).map { it.toBatchResult() }
    }

    /** 额度刷新结果 → 批量结果条目（error 为空即成功）。 */
    private fun CreditRefreshResult.toBatchResult(): BatchActionResult =
        BatchActionResult(providerId, uid, nickname, error.isEmpty(), error)

    /** 无结果面板的场景：把额度刷新结果压成一句提示（失败最多列 3 个，其余折叠）。 */
    private fun summarizeCredits(results: List<CreditRefreshResult>, suffix: String): String {
        val failed = results.filter { it.error.isNotEmpty() }
        if (failed.isEmpty()) return "额度已刷新$suffix"
        val head = failed.take(3).joinToString("；") { "${it.nickname.ifEmpty { it.uid }}：${it.error}" }
        val rest = if (failed.size > 3) "…等 ${failed.size} 个" else ""
        return "额度刷新完成：成功 ${results.size - failed.size} 个，失败 ${failed.size} 个（$head$rest）"
    }

    /**
     * 对所有支持签到的账号批量签到。
     *
     * 目标由供应商自己判定（[Provider.supportsAction]）：WorkBuddy 国际版、Trae 国际版
     * 本就没有签到制度，选目标时就排掉，不会跑完再报一堆「没有签到」的错。
     * 并发与失败隔离由 [GatewayEngine.performActionAll] 负责；这里只负责选目标与汇总结果。
     */
    fun checkinAll() = runBatch("批量签到") { onProgress ->
        val targets = batchTargets(ACTION_CHECKIN, ProviderCapability.CHECKIN)
        if (targets.isEmpty()) throw IllegalStateException("还没有支持签到的账号")
        engine.performActionAll(targets, ACTION_CHECKIN, onProgress = onProgress)
    }

    /** 今日自动签到是否已成功跑完（界面状态展示用）。 */
    fun autoCheckinDoneToday(): Boolean = engine.autoCheckin.doneToday()

    /**
     * 试跑一次自动签到（手动验证整条链路，不改变「今天已跑过」的判定依据之外的行为）。
     *
     * [force] 绕过日期闸门与失败退避，但**不**绕过并发重入；上游对已签到账号回
     * 「今日已签到」（ok=true），不会重复领取，因此今天就能安全地验证
     * 「选目标 → 批量执行 → 逐条回执 → 日志」是否真的接通。
     *
     * 结果除顶部提示外还写进请求日志页：日志是可回读的现场证据，提示一闪就没了。
     */
    fun runAutoCheckinSelfTest() {
        viewModelScope.launch {
            val report = withContext(Dispatchers.IO) { engine.autoCheckin.tick(force = true) }
            _state.value = _state.value.copy(notice = report.summary())
            engine.requestLog.info("自动签到试跑：${report.summary()}")
            report.messages.forEach { engine.requestLog.info("自动签到试跑 · $it") }
            refresh()
        }
    }

    /**
     * 对所有支持任务的账号批量执行任务（Loomy 的新手任务、WorkBuddy 成长中心）。
     *
     * WorkBuddy 侧是「一条龙」：先接单、按官方客户端的口径把未完成的任务推进（上报埋点 /
     * 真发对话），再统一领已达标的奖励；没配方的任务会在结果里点名。
     * 全部成功时把各账号的上游原话拼进提示（如 Loomy 的领取结果），失败时走结果面板逐条展示。
     */
    fun runAllTasks(): Unit {
        // 任务进度马上会被推进，已缓存的快照就过期了：清掉，账号页下次进入会重新拉
        _state.value = _state.value.copy(taskLists = emptyMap())
        runBatch(
            busyText = "批量任务",
            successNotice = { results ->
                results.filter { it.message.isNotEmpty() }
                    .joinToString("；") { "${it.nickname.ifEmpty { it.uid }}：${it.message}" }
                    .ifEmpty { "任务完成（${results.size} 个账号）" }
            },
        ) { onProgress ->
            val targets = batchTargets(ACTION_TASKS, ProviderCapability.TASKS)
            if (targets.isEmpty()) throw IllegalStateException("还没有支持任务的账号")
            engine.performActionAll(targets, ACTION_TASKS, onProgress = onProgress)
        }
    }

    /**
     * 选批量目标：供应商声明支持该能力，且**这个账号**适用该动作。
     *
     * 账号级判定交给供应商（区域型供应商的国际版、企业账号本就没有签到/成长中心），
     * 于是这类账号压根不进入流程，而不是跑完再逐条报错。
     */
    private fun batchTargets(action: String, capability: ProviderCapability): List<BatchTarget> =
        engine.batchTargetsFor(action, capability)

    /**
     * 批量动作的可执行目标概览：有哪些供应商、各几个账号会被实际执行。
     *
     * 界面用它决定按钮是否可点、并列出「这次会动到谁」——避免用户点下去才看到
     * 「还没有支持任务的账号」这种无意义报错。
     */
    fun batchTargetSummary(action: String, capability: ProviderCapability): List<Pair<String, Int>> =
        engine.providers()
            .filter { capability in it.capabilities }
            .map { info ->
                val count = engine.accounts(info.id)
                    .count { engine.supportsAction(it.providerId, it.uid, action) }
                info.displayName to count
            }
            .filter { it.second > 0 }

    /**
     * 跑一批批量动作：后台 IO 执行、过程中把进度写回状态、结束后给结构化结果并刷新界面。
     *
     * [block] 在 IO 线程执行，[onProgress] 由引擎在后台线程回调（不保证顺序），
     * 这里只负责把它翻译成 [BatchProgressUi]；窗口内的 Composable 直接读这个字段画进度。
     * [successNotice] 只在全部成功时决定提示文案（默认「成功 N 个」）。
     */
    private fun runBatch(
        busyText: String,
        successNotice: ((List<BatchActionResult>) -> String)? = null,
        block: (onProgress: (BatchProgress) -> Unit) -> List<BatchActionResult>,
    ) {
        viewModelScope.launch {
            // 先置空上一次的结果面板，避免新一轮的进度被旧面板挡住
            _state.value = _state.value.copy(batchProgress = BatchProgressUi(0, 0, ""), batchOutcome = null)
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val results = block { progress -> onBatchProgress(progress) }
                    val failed = results.filter { !it.ok }
                    BatchOutcome(
                        title = busyText,
                        succeeded = results.count { it.ok },
                        failed = failed.size,
                        // 只把失败账号进结果面板：成功账号的文案千篇一律，逐条列出反而淹没真正要看的原因
                        items = failed.map { BatchItem(it.nickname.ifEmpty { it.uid }, it.message) },
                    ) to results
                }
            }
            _state.value = _state.value.copy(batchProgress = null)
            outcome.fold(
                { (result, results) ->
                    if (result.failed > 0) {
                        _state.value = _state.value.copy(
                            batchOutcome = result,
                            notice = "${busyText}完成：成功 ${result.succeeded} 个，失败 ${result.failed} 个",
                        )
                    } else {
                        val text = successNotice?.invoke(results)
                            ?: "${busyText}完成：成功 ${result.succeeded} 个"
                        _state.value = _state.value.copy(notice = text)
                    }
                },
                { error -> _state.value = _state.value.copy(notice = error.message ?: "操作失败") },
            )
            refresh()
        }
    }

    private fun onBatchProgress(progress: BatchProgress) {
        // 多个账号在后台线程并发回调：CAS 循环逐个重试，避免并发写把已完成数覆盖回去。
        val next = BatchProgressUi(progress.done, progress.total, progress.nickname.ifEmpty { progress.uid })
        while (true) {
            val prev = _state.value
            if (_state.compareAndSet(prev, prev.copy(batchProgress = next))) return
        }
    }

    /** 关闭批量结果面板。 */
    fun dismissBatchOutcome() {
        _state.value = _state.value.copy(batchOutcome = null)
    }

    fun performAction(providerId: String, uid: String, action: String, payload: JsonObject = JsonObject()) = action {
        val result: ProviderActionResult = engine.performAction(providerId, uid, action, payload)
        if (!result.ok) throw IllegalStateException(result.message)
        // 任务进度刚变，账号页里缓存的快照要重拉，否则仍显示「未完成」
        if (action == ACTION_TASKS) loadTaskList(providerId, uid)
        result.message.ifEmpty { "操作完成" }
    }

    fun updateAccountSecret(providerId: String, uid: String, secret: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateAccountSecret(providerId, uid, secret) }
            refresh()
        }
    }

    // ------------------------------------------------------------------ 设备指纹（Trae 专属）

    private fun traeProvider(): TraeProvider =
        engine.registry.get(TraeProvider.ID) as? TraeProvider
            ?: throw IllegalStateException("Trae 供应商不可用")

    fun deviceIdOf(providerId: String, uid: String): String {
        if (providerId != TraeProvider.ID) return ""
        val provider = engine.registry.get(providerId) as? TraeProvider ?: return ""
        val account = engine.account(providerId, uid) ?: return ""
        return provider.deviceIdOf(account)
    }

    /**
     * 账号所属区域（无区域概念的供应商返回空串）；判定统一走 provider 的
     * [dev.aigw.core.provider.RegionAwareSupport.regionOf]——各家的凭证结构与区域字段口径
     * 都不同（Trae 的 secret 是嵌套结构且存区域 id，WorkBuddy 是扁平结构且存主机名），
     * UI 再解析一遍 secret 必然走样。
     */
    fun accountRegion(providerId: String, uid: String): String {
        val provider = engine.registry.get(providerId) as? dev.aigw.core.provider.RegionAwareSupport
            ?: return ""
        val account = engine.account(providerId, uid) ?: return ""
        return provider.regionOf(account).orEmpty()
    }

    fun regenerateDeviceId(providerId: String, uid: String) = action {
        val provider = traeProvider()
        val account = engine.account(providerId, uid) ?: throw IllegalStateException("账号不存在")
        engine.updateAccountSecret(providerId, uid, provider.regenerateDeviceIds(account))
        "已重新生成设备指纹，重新签到试试"
    }

    fun setDeviceId(providerId: String, uid: String, value: String) = action {
        val provider = traeProvider()
        val error = provider.validateDeviceId(value)
        if (error.isNotEmpty()) throw IllegalStateException(error)
        val account = engine.account(providerId, uid) ?: throw IllegalStateException("账号不存在")
        engine.updateAccountSecret(providerId, uid, provider.withDeviceId(account, value))
        "设备指纹已更新，重新签到试试"
    }

    // ------------------------------------------------------------------ 自定义供应商

    /**
     * 新建或编辑自定义供应商：配置、首个账号的多个 Key、模型列表一次写完。
     *
     * 以前分两步（先存基本信息，再进详情页添加账号），用户按直觉填完保存得到的是一个
     * 0 账号、不可用的供应商。校验失败直接抛异常，`action` 会把原文弹出来。
     */
    fun saveCustomProvider(config: CustomProviderConfig) = action {
        val key = CustomProviderConfig.normalizeKey(config.key)
        if (key.isEmpty()) throw IllegalStateException("短名不能为空")
        val baseUrl = CustomProvider.normalizeBaseUrl(config.baseUrl)
        if (baseUrl.isEmpty()) throw IllegalStateException("请填写接口地址")
        val keys = config.apiKeys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        val repository = engine.settingsRepository
        val list = repository.loadCustomProviders()
        if (list.any { it.key == key && it.providerId != config.providerId }) {
            throw IllegalStateException("短名「$key」已经被另一个供应商使用")
        }
        // 改短名会把 providerId 一起改掉，旧 id 下的账号就成孤儿：先拦下来
        val renaming = config.providerId != "custom:$key"
        if (renaming && engine.accounts(config.providerId).isNotEmpty()) {
            throw IllegalStateException("已有账号的供应商不能改短名，先删掉账号或重建供应商")
        }

        val saved = config.copy(key = key, baseUrl = baseUrl, apiKeys = keys)
        val updated = list.toMutableList()
        val index = updated.indexOfFirst { it.key == key }
        if (index >= 0) updated[index] = saved else updated.add(saved)
        repository.saveCustomProviders(updated)
        engine.reloadCustomProviders()
        engine.syncCustomAccounts(saved)

        // 账号可能变了（新增 Key / 删除 Key），模型目录跟着重拉一遍
        if (keys.isNotEmpty()) refreshModels(silent = true)
        "供应商已保存"
    }

    fun removeCustomProvider(key: String) = action {
        val providerId = "custom:$key"
        // 先清掉账号池里的 key，再删配置
        for (account in engine.accounts(providerId)) {
            engine.removeAccount(providerId, account.uid)
        }
        val list = engine.settingsRepository.loadCustomProviders().filterNot { it.key == key }
        engine.settingsRepository.saveCustomProviders(list)
        engine.reloadCustomProviders()
        "供应商已删除"
    }

    // ------------------------------------------------------------------ 代理

    fun updateProxySettings(settings: ProxySettings) {
        _state.value = _state.value.copy(proxy = settings)
        viewModelScope.launch { withContext(Dispatchers.IO) { engine.updateProxySettings(settings) } }
    }

    /** 新增或更新一套代理配置（保存后立即成为当前使用的配置）。 */
    fun saveProxyProfile(profile: ProxyProfile) {
        updateProxySettings(_state.value.proxy.upsertProfile(profile))
    }

    fun removeProxyProfile(id: String) {
        updateProxySettings(_state.value.proxy.removeProfile(id))
        val results = _state.value.proxyProbeResults - id
        _state.value = _state.value.copy(proxyProbeResults = results)
    }

    fun activateProxyProfile(id: String) {
        updateProxySettings(_state.value.proxy.copy(activeProfileId = id))
    }

    /** 勾选/取消某个路由（供应商或供应商×区域）走代理。 */
    fun toggleProxyRoute(routeKey: String, proxied: Boolean) {
        val current = _state.value.proxy
        // 白名单里的 `*` 要先展开成具体路由：否则取消单项后 `*` 仍把它命中，开关看起来没反应
        val base = if (ProxySettings.ALL_ROUTES in current.proxiedRoutes) {
            _state.value.proxyTargets.map { it.routeKey }.toSet()
        } else {
            current.proxiedRoutes
        }
        val routes = if (proxied) base + routeKey else base - routeKey
        updateProxySettings(current.copy(proxiedRoutes = routes))
    }

    fun toggleAllProxyRoutes(proxied: Boolean) {
        val current = _state.value.proxy
        if (!proxied) {
            updateProxySettings(current.copy(proxiedRoutes = emptySet()))
            return
        }
        // 全选落到具体路由键，而不是 `*`：之后新增的供应商不应被默默纳入代理
        val all = current.proxiedRoutes.filterNot { it == ProxySettings.ALL_ROUTES }.toSet() +
            _state.value.proxyTargets.map { it.routeKey }
        updateProxySettings(current.copy(proxiedRoutes = all))
    }

    /** 测试一套代理配置的连通性；结果保留在状态里供页面展示。 */
    fun testProxyProfile(id: String) {
        _state.value = _state.value.copy(
            proxyProbeResults = _state.value.proxyProbeResults + (id to ProxyProbeState.Testing),
        )
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { engine.probeProxyProfile(id) }
            _state.value = _state.value.copy(
                proxyProbeResults = _state.value.proxyProbeResults + (id to ProxyProbeState.Done(result)),
            )
        }
    }

    // ------------------------------------------------------------------ 额度包

    /** 拉取某账号的额度包明细（会打上游）。 */
    fun loadCreditPacks(providerId: String, uid: String) {
        viewModelScope.launch {
            val packs = withContext(Dispatchers.IO) { engine.creditPacks(providerId, uid) }
            _state.value = _state.value.copy(
                creditPacks = _state.value.creditPacks + ("$providerId/$uid" to packs),
            )
        }
    }

    /** 拉取某账号的成长任务明细（会打上游）；支持任务中心的供应商才返回结果。 */
    fun loadTaskList(providerId: String, uid: String) {
        viewModelScope.launch {
            val view = withContext(Dispatchers.IO) { engine.taskList(providerId, uid) }
            if (view == null) return@launch
            _state.value = _state.value.copy(
                taskLists = _state.value.taskLists + ("$providerId/$uid" to view),
            )
        }
    }

    /** 拉取某账号的积分流水明细（会打上游）；支持账本的供应商才返回结果。 */
    fun loadPointsBills(providerId: String, uid: String) {
        viewModelScope.launch {
            val view = withContext(Dispatchers.IO) { engine.pointsBills(providerId, uid) }
            if (view == null) return@launch
            _state.value = _state.value.copy(
                pointsBills = _state.value.pointsBills + ("$providerId/$uid" to view),
            )
        }
    }

    // ------------------------------------------------------------------ 数据管理

    /** 更新保留天数（越界由 core 夹回 1~3650）。 */
    fun setLogRetentionDays(days: Int) = action {
        val clamped = GatewaySettings.clampRetentionDays(days)
        engine.updateSettings(engine.settings().copy(logRetentionDays = clamped))
        if (clamped != days) "保留天数需在 1~3650 之间，已按 $clamped 天保存" else "保留天数已设为 $clamped 天"
    }

    // ------------------------------------------------------------------ 记录

    fun deleteCall(id: String) = action(alsoRefreshStorage = true) {
        engine.callLogStore.delete(id)
        "记录已删除"
    }

    fun clearCalls() = action(alsoRefreshStorage = true) {
        engine.callLogStore.clear()
        "调用记录已清空"
    }

    fun clearLogs() = action(alsoRefreshStorage = true) {
        engine.requestLog.clear()
        "请求日志已清空"
    }

    /** 回读调用记录某字段的完整原文（溢出文件缺失时返回 null，调用方回落用摘要）。 */
    fun engineFullText(id: String, field: dev.aigw.core.usage.CallTextField): String? =
        engine.callLogStore.fullText(id, field)

    // ------------------------------------------------------------------ 关于与更新

    /** 手动检查更新：无论有无新版本都给出提示。 */
    fun checkUpdate() = performUpdateCheck(manual = true)

    /**
     * 自动检查更新：默认开启，每天最多一次（当天检查过即跳过），失败静默。
     * 启动进入主页时调用。
     */
    fun maybeAutoCheckUpdate() {
        if (!_state.value.autoCheckUpdate) return
        if (updateStore.lastCheckEpochDay() == currentEpochDay()) return
        performUpdateCheck(manual = false)
    }

    fun setAutoCheckUpdate(enabled: Boolean) {
        _state.value = _state.value.copy(autoCheckUpdate = enabled)
        viewModelScope.launch { withContext(Dispatchers.IO) { updateStore.setAutoCheck(enabled) } }
    }

    fun openProjectRepo() {
        if (!openBrowser(PROJECT_URL)) {
            _state.value = _state.value.copy(notice = "没有可用的浏览器，无法打开项目地址")
        }
    }

    // ------------------------------------------------------------------ 诊断报告

    /**
     * 生成脱敏诊断包。
     *
     * 采集与压缩都在 IO 线程：请求日志可能上千条，崩溃堆栈动辄几十 KB，
     * 在主线程拼字符串会直接掉帧。
     *
     * [onResult] 回传报告与错误信息（空串表示成功）。
     */
    fun buildDiagnostics(description: String, onResult: (DiagnosticReport?, String) -> Unit) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在生成诊断包")
            val result = withContext(Dispatchers.IO) {
                runCatching { DiagnosticReportBuilder.build(diagnosticInput(description), diagnosticSecrets()) }
            }
            _state.value = _state.value.copy(busy = "")
            result.fold(
                onSuccess = { onResult(it, "") },
                onFailure = { onResult(null, it.message ?: "生成诊断包失败") },
            )
        }
    }

    /**
     * 把诊断包写进缓存目录，供系统分享经 FileProvider 交付。
     *
     * 文件落在 `cacheDir/diagnostics/`（可被系统回收），不占用户存储。
     */
    fun prepareDiagnosticZip(report: DiagnosticReport, onReady: (File?) -> Unit) {
        viewModelScope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = app.diagnosticDir().apply { mkdirs() }
                    File(dir, report.zipFileName).apply { writeBytes(report.zipBytes) }
                }.getOrNull()
            }
            onReady(file)
        }
    }

    /**
     * 打开预填好的 GitHub 新 Issue 页。
     *
     * 只预填标题与摘要正文，日志本体让用户手动把 zip 拖进附件框——
     * 新 Issue 的 URL 长度有限（浏览器与 GitHub 都会在 8K 附近截断），塞日志必然失败。
     */
    fun openDiagnosticsIssue(report: DiagnosticReport) {
        val title = "问题反馈：v${installedVersionName()} / ${android.os.Build.MODEL}"
        val body = report.issueBody
        val url = buildString {
            append(PROJECT_URL)
            append("/issues/new?title=")
            append(urlEncode(title))
            append("&body=")
            append(urlEncode(body))
        }
        // 超长时按比例截断正文：宁可少一段模板，也不能让用户点开一个被截断到一半的正文
        val safe = if (url.length <= ISSUE_URL_MAX_CHARS) {
            url
        } else {
            val keep = (body.length * (ISSUE_URL_MAX_CHARS.toDouble() / url.length)).toInt().coerceAtLeast(200)
            "$PROJECT_URL/issues/new?title=" + urlEncode(title) +
                "&body=" + urlEncode(body.take(keep) + "\n\n（正文过长已截断，完整信息见附件诊断包）")
        }
        if (!openBrowser(safe)) {
            _state.value = _state.value.copy(notice = "没有可用的浏览器，无法打开反馈页")
        }
    }

    private fun diagnosticInput(description: String): DiagnosticInput {
        val settings = engine.settings()
        val security = engine.securitySettings()
        val summary = engine.pool.summary()
        val clients = engine.clientKeyStore.list()
        val environment = buildList {
            add("应用版本" to "${installedVersionName()}（build ${installedVersionCode()}）")
            add("设备" to "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
            add(
                "系统" to "Android ${android.os.Build.VERSION.RELEASE}（API ${android.os.Build.VERSION.SDK_INT}，" +
                    "${android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}）",
            )
            add("界面风格" to "${_state.value.uiStyle.name} / ${_state.value.themeMode.name}")
            add("网关" to if (engine.isRunning()) "运行中，端口 ${settings.port}" else "已停止，端口 ${settings.port}")
            add(
                "供应商" to engine.providers().joinToString("、") {
                    "${it.id}${if (it.enabled) "" else "(停用)"}=${it.accountCount}"
                }.ifEmpty { "（无）" },
            )
            add(
                "账号池" to "共 ${summary.total}，可用 ${summary.usable}，" +
                    "上游禁用 ${summary.disabled}，人工停用 ${summary.disabledByUser}",
            )
            add(
                "接入" to "局域网友好 ${settings.exposeLan}，无 Key 调用 ${settings.allowNoKey}，" +
                    "客户端密钥 ${clients.size} 把",
            )
            add(
                "安全" to "反审核脱敏 ${security.sanitizeEnabled}，提示词替换 ${security.promptRewriteEnabled}，" +
                    "账号限速 ${security.minIntervalMillis}ms",
            )
            add(
                "日志" to "详细日志 ${settings.verboseLogging}，调用记录 ${settings.callLoggingEnabled}，" +
                    "保留 ${settings.logRetentionDays} 天，环形容量 ${settings.requestLogCapacity} 条",
            )
            add("容错" to "最大换号 ${settings.maxRotate} 次，预刷新窗口 ${settings.refreshSkewSeconds} 秒")
            add("默认供应商" to settings.defaultProvider)
        }
        return DiagnosticInput(
            environment = environment,
            logLines = engine.requestLog.lines(),
            crashes = CrashReporter.list(app).take(CrashReporter.MAX_FILES).map { CrashReporter.read(it) },
            calls = engine.callLogStore.list(),
            health = engine.healthWindowOf().snapshot(),
            description = description,
        )
    }

    /**
     * 需要精确抹除的密钥原文：网关密钥、客户端密钥与自定义供应商的 API Key。
     *
     * 这些值大部分没有能靠正则识别的固定前缀（客户端密钥可被用户自填），
     * 只靠脱敏规则必然漏，所以按「本机实际存在的值」逐个替换。
     */
    private fun diagnosticSecrets(): List<String> = buildList {
        add(engine.settings().apiKey)
        addAll(engine.clientKeyStore.list().map { it.secret })
        addAll(engine.settingsRepository.loadCustomProviders().flatMap { it.apiKeys })
    }.filter { it.isNotBlank() }

    private fun urlEncode(text: String): String =
        java.net.URLEncoder.encode(text, "UTF-8").replace("+", "%20")

    private fun installedVersionCode(): Long = runCatching {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION") info.versionCode.toLong()
        }
    }.getOrDefault(0L)

    fun openReleasePage(url: String) {
        if (!openBrowser(url)) {
            _state.value = _state.value.copy(notice = "没有可用的浏览器，无法打开下载页")
        }
    }

    /** 应用内更新：先并发测速所有线路（GitHub 直连 + 国内镜像），再让最快的线路
     * 多线程下载 APK；某条失败就依次换下一条。
     */
    fun downloadUpdate(info: UpdateInfo) {
        val apkUrl = info.apkUrl ?: run {
            _state.value = _state.value.copy(
                updateDownload = UpdateDownload.Failed("该版本没有提供 APK，请前往发布页手动下载"),
            )
            return
        }
        if (_state.value.updateDownload is UpdateDownload.Probing ||
            _state.value.updateDownload is UpdateDownload.Downloading
        ) {
            return
        }
        cancelRequested = false
        _state.value = _state.value.copy(updateDownload = UpdateDownload.Probing)
        val target = File(app.updateApkDir().apply { mkdirs() }, "update-${info.version}.apk")
        updateJob = viewModelScope.launch {
            // 下载前先清掉旧包：每次升级都留一份 APK，几轮下来就是几十 MB。
            // 放在 IO 线程做，避免目录很大时卡主线程。
            withContext(Dispatchers.IO) {
                app.updateApkDir().listFiles()?.forEach { old ->
                    if (old.isFile && old.absolutePath != target.absolutePath) old.delete()
                }
            }
            // 线路按实测带宽降序；全部探测失败时退回内置顺序逐一尝试
            val candidates = withContext(Dispatchers.IO) {
                MirrorSpeedTest().measure(apkUrl, UpdateSources.DOWNLOAD)
            }.map { it.source }.ifEmpty { UpdateSources.DOWNLOAD }
            if (cancelRequested) return@launch
            downloadWithCandidates(info, apkUrl, target, candidates)
        }
    }

    /** 依次尝试候选线路：某条失败就换下一条，全部失败才报错。 */
    private suspend fun downloadWithCandidates(
        info: UpdateInfo,
        apkUrl: String,
        target: File,
        candidates: List<dev.aigw.core.update.MirrorSource>,
    ) {
        var lastError = "没有可用的下载线路"
        for (source in candidates) {
            if (cancelRequested) return
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    target.delete()
                    ApkDownloader().download(
                        url = apkUrl,
                        source = source,
                        targetPath = target.path,
                        isCancelled = { cancelRequested },
                        onProgress = { done, total, speed, threads ->
                            val totalBytes = if (total > 0) total else info.apkSize
                            _state.value = _state.value.copy(
                                updateDownload = UpdateDownload.Downloading(
                                    downloaded = done,
                                    total = totalBytes,
                                    bytesPerSecond = speed,
                                    source = source.label,
                                    threads = threads,
                                ),
                            )
                        },
                    )
                }
            }
            result.fold(
                onSuccess = {
                    val archiveVersion = ApkInstaller.archiveVersion(app, target)
                    if (archiveVersion == null) {
                        lastError = "下载包无法识别（${source.label}）"
                        target.delete()
                        return@fold
                    }
                    _state.value = _state.value.copy(
                        updateDownload = UpdateDownload.Ready(target.path, source.label),
                    )
                    return
                },
                onFailure = { e ->
                    if (cancelRequested) return
                    lastError = "${source.label}：${e.message ?: "下载失败"}"
                    target.delete()
                },
            )
        }
        if (!cancelRequested) {
            _state.value = _state.value.copy(updateDownload = UpdateDownload.Failed(lastError))
        }
    }

    fun cancelUpdateDownload() {
        cancelRequested = true
        updateJob?.cancel()
        updateJob = null
        _state.value = _state.value.copy(updateDownload = null)
    }

    /** 本包自身是否具备安装 APK 的能力（清单里声明了 REQUEST_INSTALL_PACKAGES）。 */
    fun canInstallUpdate(): Boolean = ApkInstaller.canRequestInstall(app)

    /** 安装已下载的 APK：无「安装未知应用」权限时先引导去授权，授权页打不开要说清楚。 */
    fun installUpdate() {
        val ready = _state.value.updateDownload as? UpdateDownload.Ready ?: return
        val file = File(ready.path)
        if (!file.exists()) {
            _state.value = _state.value.copy(updateDownload = UpdateDownload.Failed("安装包已不存在，请重新下载"))
            return
        }
        if (!ApkInstaller.canInstall(app)) {
            // 打不开授权页通常意味着包内没声明 REQUEST_INSTALL_PACKAGES（2.13.1 及更早即如此），
            // 这时只能让用户去仓库手动下载，不能只弹一句「请授权」让人反复点。
            val opened = ApkInstaller.openInstallPermission(app)
            _state.value = _state.value.copy(
                notice = if (opened) {
                    "请在设置里允许本应用安装未知来源应用，返回后再点安装"
                } else {
                    "本版本应用内更新无法安装，请到项目仓库下载更新"
                },
            )
            return
        }
        if (!ApkInstaller.install(app, file)) {
            _state.value = _state.value.copy(notice = "没有可用的安装器，请到项目仓库下载更新")
        }
    }

    /**
     * 检查更新的统一实现。
     *
     * [manual] 为 true（用户点「检查更新」）时无论结果都给提示；false（自动检查）只在
     * 发现新版本时弹窗，其余情况静默，避免打扰。
     */
    private fun performUpdateCheck(manual: Boolean) {
        if (_state.value.updateChecking) return
        _state.value = _state.value.copy(updateChecking = true)
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) { runCatching { fetchLatestRelease() } }
            // 自动检查无论成败都记一次「今天已检查」，保证每天最多一次
            if (!manual) updateStore.setLastCheckEpochDay(currentEpochDay())
            outcome.fold(
                onSuccess = { info ->
                    if (dev.aigw.core.update.isNewerVersion(info.version, installedVersionName())) {
                        _state.value = _state.value.copy(updateInfo = info)
                    } else if (manual) {
                        _state.value = _state.value.copy(notice = "已是最新版本（${installedVersionName()}）")
                    }
                },
                onFailure = { e ->
                    if (manual) {
                        _state.value = _state.value.copy(notice = "检查更新失败：${e.message ?: "网络异常"}")
                    }
                },
            )
            _state.value = _state.value.copy(updateChecking = false)
        }
    }

    /** 直连 GitHub 取最新 Release（多线路竞争，不在主线程阻塞）。 */
    private fun fetchLatestRelease(): UpdateInfo {
        val release = UpdateRepository.fetchLatest()
        return UpdateInfo(
            version = release.version,
            url = release.pageUrl,
            notes = release.notes,
            apkUrl = release.apkUrl,
            apkSize = release.apkSize,
        )
    }

    /** 当前安装的版本名。 */
    private fun installedVersionName(): String = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    private fun currentEpochDay(): Long = java.time.LocalDate.now().toEpochDay()

    // ------------------------------------------------------------------ 内部

    /**
     * 执行一个操作并在完成后刷新界面。
     *
     * [alsoRefreshStorage] 只在操作会改变存储占用时开启：占用统计要扫全量存储键并逐个解密，
     * 挂在每次点击上都太贵。
     */
    private fun action(alsoRefreshStorage: Boolean = false, block: () -> String) {
        viewModelScope.launch {
            val notice = withContext(Dispatchers.IO) {
                try {
                    block()
                } catch (e: Exception) {
                    e.message ?: "操作失败"
                }
            }
            _state.value = _state.value.copy(notice = notice)
            refresh()
            if (alsoRefreshStorage) refreshStorage()
        }
    }
}
