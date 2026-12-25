package dev.aigw.core.gateway

import com.google.gson.JsonObject
import dev.aigw.core.pool.AccountImportResult
import dev.aigw.core.pool.AccountPool
import dev.aigw.core.pool.AccountStatus
import dev.aigw.core.pool.AccountTransfer
import dev.aigw.core.pool.PoolSummary
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.DeviceAuthPoll
import dev.aigw.core.provider.DeviceAuthTicket
import dev.aigw.core.provider.DeviceCodeSupport
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.LoopbackOAuthSupport
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderTaskListView
import dev.aigw.core.provider.PointsBill
import dev.aigw.core.provider.PointsBillListView
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.ProviderRegistry
import dev.aigw.core.provider.QuotaPack
import dev.aigw.core.provider.RoutedModel
import dev.aigw.core.provider.SmsLoginSupport
import dev.aigw.core.provider.WebLoginSupport
import dev.aigw.core.provider.WebLoginTicket
import dev.aigw.core.provider.antigravity.AntigravityProvider
import dev.aigw.core.provider.custom.CustomProvider
import dev.aigw.core.provider.raccoon.RaccoonProvider
import dev.aigw.core.provider.trae.TraeProvider
import dev.aigw.core.store.KeyValueStore
import dev.aigw.core.failover.weightedOrder
import dev.aigw.core.usage.CallLogStore
import dev.aigw.core.usage.RequestLog
import dev.aigw.core.usage.StorageAudit
import dev.aigw.core.usage.StorageReport
import dev.aigw.core.usage.UsageStats
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

/** 登录状态。 */
enum class LoginState { SUCCESS, FAILED }

/** 一次登录/导入的结果。 */
data class LoginOutcome(
    val state: LoginState,
    val uid: String = "",
    val nickname: String = "",
    val error: String = "",
) {
    val ok: Boolean get() = state == LoginState.SUCCESS
}

/** 额度刷新结果。 */
data class CreditRefreshResult(
    val providerId: String,
    val uid: String,
    val nickname: String,
    val balance: Long,
    val known: Boolean,
    val error: String,
    /** 余额单位（[dev.aigw.core.provider.CreditUnit]）；空串等同 credits。 */
    val unit: String = "",
)

/** 批量动作的目标账号（providerId + uid）。 */
data class BatchTarget(val providerId: String, val uid: String)

/**
 * 批量动作中单个账号的结果。
 *
 * 用结构化对象逐个带回，调用方才能「成功 N 个 / 失败 M 个 + 失败逐条原因」地展示，
 * 而不是把整批失败拼成一条读不完的异常字符串。
 */
data class BatchActionResult(
    val providerId: String,
    val uid: String,
    val nickname: String,
    val ok: Boolean,
    val message: String,
)

/**
 * 批量任务进行中的进度事件（在后台线程发出，调用方自行切回 UI 线程）。
 * [done] 为已完成个数、[total] 为总个数，[nickname]/[uid] 是刚完成的那一个账号。
 */
data class BatchProgress(
    val done: Int,
    val total: Int,
    val providerId: String,
    val uid: String,
    val nickname: String,
)

/** 流式拉取模型目录时，单个供应商的就绪事件（成功带 models，失败带 error）。 */
data class ProviderModelsChunk(
    val providerId: String,
    val models: List<RoutedModel>,
    /** 非空表示该供应商拉取失败（异常消息或供应商自报的目录错误），此时 models 为空。 */
    val error: String? = null,
)

/** 全部供应商模型目录的最终聚合结果。 */
data class ModelsCatalog(
    val models: List<RoutedModel>,
    /** 拉取失败的供应商与原因，键为 providerId。 */
    val failures: Map<String, String> = emptyMap(),
)

/** 供应商概览，供「供应商」列表展示。 */
data class ProviderInfo(
    val id: String,
    val displayName: String,
    val authKind: AuthKind,
    val capabilities: Set<ProviderCapability>,
    val enabled: Boolean,
    val accountCount: Int,
    val usableCount: Int,
    /** 用户手动导入的供应商（可编辑/删除）。 */
    val custom: Boolean,
)

/** 服务运行状态，供「首页」展示。 */
data class GatewayStatus(
    val running: Boolean,
    val port: Int,
    val localUrl: String,
    val lanUrls: List<String>,
    val pool: PoolSummary,
    val today: UsageStats,
    val missingApiKey: Boolean,
    val providerCount: Int,
)

/**
 * 模型路由结果：哪个供应商的哪个模型。
 *
 * [region] 非空时（区域型前缀，如 `codebuddy-cn/xxx`）选号只在该区域的账号中进行。
 */
data class Route(val providerId: String, val model: String, val region: String? = null)

/**
 * 浏览器登录入口的返回值。
 *
 * [loginUrl] 交给系统浏览器打开；[pollState] 非空表示该供应商靠轮询换取 token
 * （WorkBuddy），调用方需要在打开浏览器后启动轮询。
 *
 * [region] 是创建本次授权所用的区域（区域型供应商）：轮询必须用同一个区域，
 * 否则会打到另一个站点、永远查不到这个 state。
 */
data class BrowserLoginTicket(val loginUrl: String, val pollState: String = "", val region: String = "")

/** 模型探测结果：延迟（毫秒）与失败原因。 */
data class ProbeResult(val latencyMs: Long, val error: String = "")

/** 局域网地址来源。Android 侧用系统 API 提供，命令行/测试用默认实现。 */
fun interface LanAddressProvider {
    fun lanAddresses(): List<String>
}

/**
 * 额外需要统计/清理的缓存目录。
 *
 * Android 侧提供更新包缓存与崩溃日志所在目录；它们是文件系统数据，不在键值存储里，
 * 但往往是应用占用的真正大头。core 不能引用 Android 路径，所以由 App 注入。
 */
fun interface StorageDirProvider {
    fun groups(): List<StorageAudit.DirectoryGroup>
}

/**
 * 网关引擎：把账号池、各供应商、HTTP 服务、日志与设置串起来。
 * UI 直接调用这里的方法，不需要走 HTTP。
 */
class GatewayEngine(
    private val store: KeyValueStore,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val lanAddressProvider: LanAddressProvider = DefaultLanAddressProvider,
    private val onLog: (String) -> Unit = {},
    /**
     * 调用记录是否在构造时同步载入。一次性 CLI 工具需要同步（命令立即读数据）；
     * App 传 false，预载与过期清理改在后台线程执行，冷启动不再阻塞主线程。
     */
    preloadCallLogs: Boolean = true,
    /** 完整原文溢出目录：加密存储只留每字段 8K 摘要，超出部分写这里供详情页回读；null 时仅摘要。 */
    spillDir: java.io.File? = null,
    /** 额外的缓存目录（更新包、崩溃日志等），用于统计与清理；null 时只统计键值存储。 */
    private val storageDirs: StorageDirProvider = StorageDirProvider { emptyList() },
) {
    val settingsRepository = SettingsRepository(store)
    val pool = AccountPool(store, nowMillis)
    val callLogStore = CallLogStore(store, preloadOnConstruction = preloadCallLogs, spillDir = spillDir)
    val requestLog = RequestLog(store, nowMillis = nowMillis)
    val registry = ProviderRegistry()

    val sanitizer = dev.aigw.core.security.RequestSanitizer(nowMillis)
    val rateLimiter = dev.aigw.core.security.AccountRateLimiter(nowMillis)

    /** 风控提示词替换：改写系统提示词里会被上游当成反代特征的句子。 */
    val promptRewriter = dev.aigw.core.security.PromptRiskRewriter(nowMillis)

    /** 本地隐私脱敏：出网前替换 API Key / 邮箱，响应后还原。无状态，可共享。 */
    val privacyRedactor = dev.aigw.core.security.PrivacyRedactor()

    /** 在途请求表（仅供状态展示：通知/界面）；不参与调度，见 [ActiveRequests]。 */
    val activeRequests = ActiveRequests(nowMillis)

    @Volatile
    private var failoverSettings: dev.aigw.core.failover.ModelFailoverSettings =
        dev.aigw.core.failover.ModelFailoverSettings.fromJson(store.read(dev.aigw.core.failover.ModelFailoverSettings.STORE_KEY))

    private val circuitBreakers = ConcurrentHashMap<String, dev.aigw.core.failover.ProviderCircuitBreaker>()
    private val providerMetrics = ConcurrentHashMap<String, dev.aigw.core.failover.ProviderMetricsTracker>()

    /** 供应商 × 模型的近期健康窗口（TTFB、P95、失败原因 Top-N），排障用。 */
    private val healthWindow = dev.aigw.core.usage.ModelHealthWindow()

    /** 模型级冷却表：该 (供应商, 模型) 暂时不可用时直接跳过，换号无意义。仅内存。 */
    private val modelCooldown = dev.aigw.core.failover.ModelCooldownTracker(nowMillis)

    /** 上游请求并发闸门：配置随 failoverSettings 动态生效。 */
    val concurrencyGate = dev.aigw.core.failover.ConcurrencyGate { failoverSettings.concurrency }

    @Volatile
    private var securitySettings: dev.aigw.core.security.SecuritySettings =
        dev.aigw.core.security.SecuritySettings.fromJson(store.read(dev.aigw.core.security.SecuritySettings.STORE_KEY))

    @Volatile
    private var settings: GatewaySettings = settingsRepository.load()

    private val providerSettingsCache = ConcurrentHashMap<String, ProviderSettings>()

    /**
     * 供应商上游域名表的缓存：`providerHosts()` 被 [GatewayProxySelector] 在每次建连时读取，
     * 原来每次新建一个 Map 并遍历全部 provider。
     * providers 注册变更（[reloadCustomProviders]）时失效即可，其余时间复用。
     */
    @Volatile
    private var providerHostsCache: Map<String, List<String>>? = null

    /**
     * 共享 I/O 线程池：模型目录、额度查询等会阻塞在网络上的并行任务都走这里。
     * 之前每次请求都 new 一个线程池再 shutdown，短连接 + 线程反复创建销毁纯属浪费；
     * 这里常驻复用，空闲线程 60 秒自行回收，不常占资源。
     */
    private val ioPool = ThreadPoolExecutor(
        0, 8, 60L, TimeUnit.SECONDS, SynchronousQueue(),
        { runnable -> Thread(runnable, "aigw-io").apply { isDaemon = true } },
        ThreadPoolExecutor.CallerRunsPolicy(),
    )

    /** 共享定时器：SSE 心跳等周期性小任务复用，避免每条流各建一个调度线程。 */
    private val scheduler: ScheduledExecutorService = ScheduledThreadPoolExecutor(2) { runnable ->
        Thread(runnable, "aigw-sched").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    /**
     * 模型目录拉取专用池。
     *
     * 不和 [ioPool] 共用：ioPool 是 `SynchronousQueue` + `CallerRunsPolicy`，饱和时会把任务压回
     * 调用线程——也就是 `/v1/models` 的 HTTP 工作线程，一次上游卡住就能把请求线拖到客户端超时。
     * 这里满了直接拒绝，调用方把该供应商记成拉取失败，响应照常返回。
     */
    private val modelsPool = ThreadPoolExecutor(
        0, 16, 60L, TimeUnit.SECONDS, SynchronousQueue(),
        { runnable -> Thread(runnable, "aigw-models").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    /**
     * `/v1/models` 等只读端点用的全量模型快照。
     *
     * 很多客户端（Cline / Cherry Studio）会周期轮询模型列表，每次都直打全部上游既慢又容易被
     * 单个卡住的供应商拖死。这里存一份快照：TTL 内直接返回，过期后先返回旧值、后台刷新
     * （stale-while-revalidate）——只要曾经拉成过，就不会再因为上游此刻不可用而返回空列表。
     */
    @Volatile
    private var modelsSnapshot: List<RoutedModel>? = null

    @Volatile
    private var modelsSnapshotAt: Long = 0L

    private val modelsSnapshotRefreshing = AtomicBoolean(false)

    /** 供 HTTP 层复用同一套后台线程池与定时器。 */
    internal fun ioExecutor(): ThreadPoolExecutor = ioPool

    internal fun schedulerExecutor(): ScheduledExecutorService = scheduler

    /** 对话成功后的额度补刷新：没有流内计费回报的供应商（如 Loomy）靠它让池里的数字跟上消耗。 */
    private val creditRefresher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "credit-refresh").apply { isDaemon = true }
    }
    private val lastAutoCreditRefresh = ConcurrentHashMap<String, Long>()

    private var server: GatewayHttpServer? = null

    /** 串行化 start/stop：startForegroundService 与 UI 协程可能同时调 start()，无锁会出现双建 server 或假失败。 */
    private val lifecycleLock = Any()

    @Volatile
    private var lastAutoPurgeDay: Long = -1L

    internal val hooks = ProviderHooks(
        onBilling = { providerId, uid, credits ->
            pool.updateCredits(providerId, uid, credits, known = true, detail = "来自对话计费回报")
            log("计费回报（$providerId/$uid）：可用额度=$credits")
        },
        onAccountError = { providerId, uid, error ->
            // 只有凭证失效才硬禁用；其它错误不再冷却账号，每次如实上报
            if (error.kind == ErrorKind.SESSION_DEAD) {
                pool.disable(providerId, uid, error.message)
            }
            log("供应商 [$providerId] 账号 ${uid} 流内错误：${error.message}")
        },
        onAccountUpdated = { account ->
            pool.saveAccount(account)
            log("账号凭证已自动持久化更新（${account.providerId}/${account.nickname.ifEmpty { account.uid }}）")
            onAccountsChanged?.invoke()
        },
        onLog = { log(it) },
        onVerbose = { tag, text -> logVerbose(tag, text) },
    )

    /** 账号池发生变化（登录成功、导入等）时回调，供 UI 刷新。 */
    var onAccountsChanged: (() -> Unit)? = null

    /** 代理设置（境外供应商需要）。 */
    @Volatile
    private var proxy: ProxySettings = ProxySettings.fromJson(store.read(ProxySettings.STORE_KEY))

    /** 模型开放名单：独立于 [settings] 存储与保存入口，勾选模型不触发 provider 重载。 */
    @Volatile
    private var modelExposure: ModelExposureSettings = ModelExposureSettings.load(store)

    // ------------------------------------------------- 客户端密钥 / 会话亲和 / 路由组 / 改写 / 价格

    /** 客户端密钥台账（与上游凭证完全分离，只管「谁能调网关」）。 */
    val clientKeyStore = ClientKeyStore(store, nowMillis)

    /** 密钥用量台账：独立于调用记录开关，清日志不会把额度「赚」回来。 */
    val clientKeyUsage = ClientKeyUsageLedger(store, nowMillis)

    /** 会话 → (供应商, 账号) 亲和表；只存内存，重启后重新学习。 */
    val sessionAffinity = SessionAffinity(nowMillis = nowMillis)

    @Volatile
    private var routingGroups: RoutingGroupSettings =
        RoutingGroupSettings.fromJson(store.read(RoutingGroupSettings.STORE_KEY))

    @Volatile
    private var middlewareSettings: MiddlewareSettings =
        MiddlewareSettings.fromJson(store.read(MiddlewareSettings.STORE_KEY))

    /** 由 [middlewareSettings] 构建的改写链；无任何改写时为空链（网关走零开销路径）。 */
    @Volatile
    private var middlewareChain: MiddlewareChain = MiddlewareChain.build(middlewareSettings)

    @Volatile
    private var pricingTable: dev.aigw.core.usage.PricingTable =
        dev.aigw.core.usage.PricingTable.fromJson(store.read(dev.aigw.core.usage.PricingTable.STORE_KEY))

    fun routingGroupSettings(): RoutingGroupSettings = routingGroups

    fun updateRoutingGroups(updated: RoutingGroupSettings) {
        routingGroups = updated
        store.write(RoutingGroupSettings.STORE_KEY, updated.toJson().toString())
        log("路由组已更新（共 ${updated.groups.size} 组）")
    }

    fun middlewareSettings(): MiddlewareSettings = middlewareSettings

    fun middleware(): MiddlewareChain = middlewareChain

    fun updateMiddlewareSettings(updated: MiddlewareSettings) {
        middlewareSettings = updated
        middlewareChain = MiddlewareChain.build(updated)
        store.write(MiddlewareSettings.STORE_KEY, updated.toJson().toString())
        log("请求改写已更新（别名 ${updated.aliases.size} 条，system 追加=${if (updated.systemPromptAppend.isNotBlank()) "有" else "无"}，清理 think 标签=${if (updated.stripThinkTags) "开" else "关"}）")
    }

    fun pricingTable(): dev.aigw.core.usage.PricingTable = pricingTable

    fun updatePricingTable(updated: dev.aigw.core.usage.PricingTable) {
        pricingTable = updated
        store.write(dev.aigw.core.usage.PricingTable.STORE_KEY, updated.toJson().toString())
        log("模型价格表已更新（共 ${updated.prices.size} 个模型）")
    }

    /** 账号选择策略：与路由/容错设置一起存，策略变更立即生效（选号每次实时读取）。 */
    fun accountStrategy(): dev.aigw.core.failover.AccountStrategy = failoverSettings.accountStrategy

    /**
     * 计算一次调用的费用（微美元）。
     *
     * 返回 `null` 表示该模型没配价格——调用方必须显示「未定价」而不是 0 元。
     */
    fun costMicrosOf(
        modelFullId: String,
        promptTokens: Long,
        completionTokens: Long,
        cacheReadTokens: Long,
        cacheWriteTokens: Long = 0L,
    ): Long? {
        val cost = dev.aigw.core.usage.costOf(
            price = pricingTable.priceOf(modelFullId),
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            cacheReadTokens = cacheReadTokens,
            cacheWriteTokens = cacheWriteTokens,
        ) ?: return null
        return dev.aigw.core.usage.toMicroUsd(cost)
    }

    /** 当前正在监听的登录回调服务（同一时间只允许一个登录流程）。 */
    private var callbackServer: LoopbackCallbackServer? = null

    /** 首屏数据（调用记录与统计、过期清理）是否已在后台就绪。 */
    @Volatile
    private var startupDataReady = false

    @Volatile
    private var startupDataListener: (() -> Unit)? = null

    init {
        registerBuiltinProviders(this)
        reloadCustomProviders()
        migrateLegacyProxyExclusions()
        installProxy()
        sanitizer.reloadPipeline(securitySettings.extraWords)
        promptRewriter.reload(
            securitySettings.effectivePromptPresets(),
            securitySettings.promptRewriteRules,
            securitySettings.promptRewriteDisabledRules.toSet(),
        )
        lastAutoPurgeDay = nowMillis() / DAY_MILLIS
        if (preloadCallLogs) {
            runCatching { purgeExpiredRecords() }
        } else {
            // 调用记录预载与过期清理要扫全部 logs/calls/ 键并逐个解密，
            // App 冷启动时丢到后台执行，不让主线程等它；完成后通知 UI 补一次刷新。
            ioExecutor().execute {
                runCatching {
                    callLogStore.load()
                    purgeExpiredRecords()
                }
                startupDataReady = true
                startupDataListener?.invoke()
            }
        }
    }

    /**
     * 注册首屏数据（调用记录/统计）就绪回调。
     *
     * 这些数据在后台线程预载，冷启动时可能晚于 UI 首帧；注册时若已就绪会立即触发一次。
     */
    fun setStartupDataReadyListener(listener: (() -> Unit)?) {
        startupDataListener = listener
        if (startupDataReady) listener?.invoke()
    }

    internal fun now(): Long = nowMillis()

    /** 上层（UI/CLI）复用同一个存储，避免重复打开加密容器。 */
    fun store(): KeyValueStore = store

    // ------------------------------------------------------------------ 安全防护与风控

    fun securitySettings(): dev.aigw.core.security.SecuritySettings = securitySettings

    fun updateSecuritySettings(updated: dev.aigw.core.security.SecuritySettings) {
        securitySettings = updated
        store.write(dev.aigw.core.security.SecuritySettings.STORE_KEY, updated.toJson().toString())
        sanitizer.reloadPipeline(updated.extraWords)
        promptRewriter.reload(
            updated.effectivePromptPresets(),
            updated.promptRewriteRules,
            updated.promptRewriteDisabledRules.toSet(),
        )
        log("安全防护设置已更新（脱敏=${if (updated.sanitizeEnabled) "开启" else "关闭"}，限速=${updated.minIntervalMillis}ms，抖动=${updated.jitterMillis}ms）")
    }

    /** 重新加载脱敏处理链与规则词表。 */
    fun reloadSanitizerPipeline(): Int {
        sanitizer.reloadPipeline(securitySettings.extraWords)
        promptRewriter.reload(
            securitySettings.effectivePromptPresets(),
            securitySettings.promptRewriteRules,
            securitySettings.promptRewriteDisabledRules.toSet(),
        )
        val count = sanitizer.currentRulesCount()
        log("反审核脱敏处理链已重新加载，当前生效规则词汇数：$count")
        return count
    }

    /** 风控提示词替换的当前生效规则数。 */
    fun promptRewriteRulesCount(): Int = promptRewriter.currentRulesCount()

    // ------------------------------------------------------------------ 故障转移与容灾调度

    fun failoverSettings(): dev.aigw.core.failover.ModelFailoverSettings = failoverSettings

    fun updateFailoverSettings(updated: dev.aigw.core.failover.ModelFailoverSettings) {
        failoverSettings = updated
        store.write(dev.aigw.core.failover.ModelFailoverSettings.STORE_KEY, updated.toJson().toString())
        log(
            "故障转移配置已更新（启用=${updated.enabled}，单供应商最大重试=${updated.retry.maxAttempts}，" +
                "熔断阈值=${updated.circuitBreaker.failureThreshold}，并发：单账号=${updated.concurrency.maxPerAccount}，" +
                "全局=${updated.concurrency.maxGlobal}，0 表示不限；模型级冷却=${updated.modelCooldown.cooldownMs}ms）",
        )
    }

    fun circuitBreakerOf(providerId: String): dev.aigw.core.failover.ProviderCircuitBreaker =
        circuitBreakers.computeIfAbsent(providerId) {
            dev.aigw.core.failover.ProviderCircuitBreaker(providerId, config = { failoverSettings.circuitBreaker }, nowMillis = nowMillis)
        }

    /**
     * 「供应商 × 模型」级熔断器（与供应商级独立）。
     *
     * 用于区分「这家整体挂了」与「只是这个模型在这家不可用」：后者若计进供应商熔断，
     * 会把该供应商其它仍可用的模型一起封掉。键为 `providerId|model`，阈值同供应商级配置。
     */
    fun modelBreakerOf(providerId: String, model: String): dev.aigw.core.failover.ProviderCircuitBreaker =
        circuitBreakers.computeIfAbsent("$providerId|$model") {
            dev.aigw.core.failover.ProviderCircuitBreaker(
                "$providerId|$model",
                config = { failoverSettings.circuitBreaker },
                nowMillis = nowMillis,
            )
        }

    fun metricsOf(providerId: String): dev.aigw.core.failover.ProviderMetricsTracker =
        providerMetrics.computeIfAbsent(providerId) { dev.aigw.core.failover.ProviderMetricsTracker() }

    fun modelCooldownOf(): dev.aigw.core.failover.ModelCooldownTracker = modelCooldown

    /** 供应商 × 模型的近期健康窗口（TTFB / P95 / 失败原因），只存内存。 */
    fun healthWindowOf(): dev.aigw.core.usage.ModelHealthWindow = healthWindow

    // ------------------------------------------------------------------ 模型开放名单

    fun modelExposureSettings(): ModelExposureSettings = modelExposure

    /** 更新开放名单并落盘；独立入口，不调用 reconfigureProviders。 */
    fun updateModelExposure(updated: ModelExposureSettings) {
        modelExposure = updated
        store.write(ModelExposureSettings.STORE_KEY, updated.toJson().toString())
        log("模型开放名单已更新（过滤=${if (updated.filterEnabled) "开启" else "关闭"}，已勾选=${updated.exposed.size}）")
    }

    /** [filterEnabled] 为 false 时原样返回，否则只保留在开放名单中的模型。 */
    private fun filterExposed(models: List<RoutedModel>): List<RoutedModel> =
        if (!modelExposure.filterEnabled) models else models.filter { modelExposure.allows(it.fullId) }

    /**
     * 对外暴露的模型目录：模型页 UI 用 `modelsStreaming`（不过滤，展示全量，供勾选）；
     * HTTP `/v1/models` 用本方法（按开放名单过滤）。
     *
     * 路由组也会出现在这里（`group/<id>`）：组对客户端就是一个模型，
     * 不列出来客户端就没法选它。
     */
    fun exposedModels(): List<RoutedModel> {
        // 只聚合一次：以前 groupModels() 内部又调了一次 models()，N 个路由组 = N+1 次打全部上游
        val all = models()
        return filterExposed(all) + groupModels(all)
    }

    /** 把路由组投影成模型条目；能力/上下文取自组内首位成员的模型元数据。 */
    private fun groupModels(all: List<RoutedModel>): List<RoutedModel> = routingGroups.groups
        .filter { it.enabled && it.members.isNotEmpty() }
        .mapNotNull { group ->
            val first = group.members.first()
            val memberModel = all.firstOrNull { it.providerId == first.providerId && it.model.id == first.model }
                ?: return@mapNotNull RoutedModel(
                    providerId = RoutingGroupSettings.PREFIX + group.id,
                    providerName = "路由组",
                    model = dev.aigw.core.provider.ProviderModel(group.displayName, group.displayName),
                    routePrefix = RoutingGroupSettings.ROUTE_PREFIX,
                )
            RoutedModel(
                providerId = RoutingGroupSettings.PREFIX + group.id,
                providerName = "路由组",
                model = memberModel.model.copy(id = group.id, name = group.displayName),
                routePrefix = RoutingGroupSettings.ROUTE_PREFIX,
            )
        }

    // ------------------------------------------------------------------ 代理

    fun proxySettings(): ProxySettings = proxy

    fun updateProxySettings(updated: ProxySettings) {
        proxy = updated
        store.write(ProxySettings.STORE_KEY, updated.toJson().toString())
        val profile = updated.activeProfile
        log(
            if (updated.usable && profile != null) {
                "代理已启用：${profile.name}（${profile.host}:${profile.port}），" +
                    "走代理的路由 ${if (ProxySettings.ALL_ROUTES in updated.proxiedRoutes) "全部" else "${updated.proxiedRoutes.size} 项"}"
            } else {
                "代理未启用（共 ${updated.profiles.size} 套配置）"
            },
        )
    }

    /** 探测一套代理配置的连通性；[id] 不在配置表里时返回失败结果，由调用方原样展示。 */
    fun probeProxyProfile(id: String, timeoutMs: Int = 8000): ProxyProbeResult {
        val profile = proxy.profiles.firstOrNull { it.id == id }
            ?: return ProxyProbeResult(ProxyProbeStatus.UNREACHABLE, message = "没有这套代理配置")
        return probeProxy(profile, timeoutMs)
    }

    /**
     * 各上游路由键 → 域名后缀，供代理规则匹配。
     *
     * 键的口径与 [ProxySettings.routeKey] 一致：普通供应商为 `id`，区域型供应商拆成
     * `id/region`。区域型供应商必须拆开：国内站与国际站是不同域名，「国内直连、国外走代理」
     * 只能用区域级键表达。
     *
     * provider 注册集合只在 [reloadCustomProviders] 改变，故建连热路径（ProxySelector 每次
     * `select`）复用缓存，避免每次都遍历全部 provider 现拼一个 Map。
     */
    fun providerHosts(): Map<String, List<String>> {
        providerHostsCache?.let { return it }
        val built = HashMap<String, List<String>>()
        for (provider in registry.all()) {
            val regions = (provider as? dev.aigw.core.provider.RegionAwareSupport)?.regions().orEmpty()
            if (regions.isEmpty()) {
                built[provider.id] = provider.hosts()
            } else {
                for (region in regions) {
                    built[ProxySettings.routeKey(provider.id, region)] = provider.hosts(region)
                }
            }
        }
        providerHostsCache = built
        return built
    }

    /**
     * 代理页的候选项：每个可由用户选择「是否走代理」的路由键。
     *
     * 展示名按区域后缀区分（如 `Trae（国内）/trae/cn`），避免同一供应商的国内外版本被合为一谈。
     */
    fun proxyTargets(): List<ProxyTarget> = registry.all().flatMap { provider ->
        val regions = (provider as? dev.aigw.core.provider.RegionAwareSupport)?.regions().orEmpty()
        if (regions.isEmpty()) {
            listOf(
                ProxyTarget(
                    routeKey = provider.id,
                    providerId = provider.id,
                    providerName = provider.displayName,
                    region = null,
                    hosts = provider.hosts(),
                ),
            )
        } else {
            regions.map { region ->
                ProxyTarget(
                    routeKey = ProxySettings.routeKey(provider.id, region),
                    providerId = provider.id,
                    providerName = provider.displayName,
                    region = region,
                    hosts = provider.hosts(region),
                )
            }
        }
    }

    /**
     * 旧代理配置的「不走代理的供应商」迁移成具体路由白名单。
     *
     * 旧格式只能表达供应商级排除，新格式是白名单；直接当成「全部走代理」会把用户
     * 特意直连的上游送进代理，所以这里按已有域名表把它转成具体路由键后回写。
     */
    private fun migrateLegacyProxyExclusions() {
        val raw = store.read(ProxySettings.STORE_KEY)
        val excluded = ProxySettings.legacyExcludedProviderIds(raw)
        if (excluded.isEmpty() || proxy.activeProfileId.isEmpty()) return
        val routes = providerHosts().keys.filterNot { key ->
            excluded.any { id -> key == id || key.startsWith("$id/") }
        }.toSet()
        val migrated = proxy.copy(proxiedRoutes = routes)
        proxy = migrated
        store.write(ProxySettings.STORE_KEY, migrated.toJson().toString())
        log("代理配置已迁移：旧配置的 ${excluded.size} 个排除项已转为路由白名单")
    }

    /**
     * 安装全局代理选择器。
     *
     * 用全局 [java.net.ProxySelector] 而不是逐请求传 Proxy：各 provider 自己 new 连接，
     * 逐个改造成本高；而「按供应商」本质上就是「按上游域名」，选择器能直接表达。
     */
    private fun installProxy() {
        runCatching {
            java.net.ProxySelector.setDefault(
                GatewayProxySelector(settings = { proxy }, routeHosts = { providerHosts() }),
            )
            java.net.Authenticator.setDefault(GatewayProxyAuthenticator { proxy })
        }.onFailure { logWarn("代理设置安装失败：${it.message}") }
    }

    // ------------------------------------------------------------------ 设置

    fun settings(): GatewaySettings = settings

    fun updateSettings(updated: GatewaySettings) {
        // 值未变时短路：避免每次保存都重建所有 provider 内部客户端
        if (updated == settings) return
        val oldCapacity = settings.requestLogCapacity
        settings = updated
        settingsRepository.save(updated)
        if (updated.requestLogCapacity != oldCapacity) requestLog.resize(updated.requestLogCapacity)
        reconfigureProviders()
    }

    fun providerSettings(id: String): ProviderSettings =
        providerSettingsCache.getOrPut(id) { settingsRepository.loadProvider(id) }

    fun updateProviderSettings(id: String, value: ProviderSettings) {
        if (providerSettingsCache[id] == value) return
        providerSettingsCache[id] = value
        settingsRepository.saveProvider(id, value)
        reconfigureProviders()
    }

    /** 设置变更后让 provider 重建内部客户端（如 Trae 的版本号）。 */
    private fun reconfigureProviders() {
        for (provider in registry.all()) {
            (provider as? Reconfigurable)?.reconfigure()
        }
    }

    /** 供应商可选实现：设置变更时需要重建内部状态。 */
    interface Reconfigurable {
        fun reconfigure()
    }

    // ------------------------------------------------------------------ 生命周期

    /** 启动网关；端口被占用等错误通过异常抛出。 */
    @Throws(Exception::class)
    fun start() {
        synchronized(lifecycleLock) {
            if (server != null) return
            val host = if (settings.exposeLan) null else "127.0.0.1"
            val created = GatewayHttpServer(this, host, settings.port)
            // 第二个参数是 socket 读超时（毫秒）：0 表示永不超时，半开连接会永久占住一个线程。
            created.start(SOCKET_READ_TIMEOUT_MS, false)
            server = created
            log("网关已启动，监听 ${created.listeningAddress()}")
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            server?.stop()
            server = null
            requestLog.flush()
            // 停止是最后一个能把待提交写入落盘的机会：服务被用户/系统停掉后
            // 进程可能很快回收，合并窗口里的调用记录与用量会跟着丢。
            store.flush()
            log("网关已停止")
        }
    }

    /** 存储待提交状态（仅合并提交型存储有内容）；供 `/metrics` 与健康页展示。 */
    fun storeFlushStats(): dev.aigw.core.store.FlushStats? =
        (store as? dev.aigw.core.store.BatchedKeyValueStore)?.flushStats()

    fun isRunning(): Boolean = server != null

    fun localUrl(): String = "http://127.0.0.1:${settings.port}/v1"

    fun lanUrls(): List<String> = lanAddressProvider.lanAddresses().map { "http://$it:${settings.port}/v1" }

    fun status(): GatewayStatus = GatewayStatus(
        running = isRunning(),
        port = settings.port,
        localUrl = localUrl(),
        lanUrls = lanUrls(),
        pool = pool.summary(),
        // 用注入的 nowMillis（而非系统时钟），“今天”才能在固定时钟的测试里可控
        today = callLogStore.todayStats(nowMillis()),
        missingApiKey = !settings.allowNoKey && settings.apiKey.isEmpty(),
        providerCount = registry.all().count { providerSettings(it.id).enabled },
    )

    // ------------------------------------------------------------------ 供应商

    fun providers(): List<ProviderInfo> = registry.all().map { provider ->
        val summary = pool.summary(provider.id)
        ProviderInfo(
            id = provider.id,
            displayName = provider.displayName,
            authKind = provider.authKind,
            capabilities = provider.capabilities,
            enabled = providerSettings(provider.id).enabled,
            accountCount = summary.total,
            usableCount = summary.usable,
            custom = provider.id.startsWith(CUSTOM_PREFIX),
        )
    }

    /** 重新读取自定义供应商配置并登记（增删改后调用）。 */
    fun reloadCustomProviders() {
        // provider 集合即将变化，先失效域名表缓存（见 [providerHosts]）
        providerHostsCache = null
        // 先摘掉已登记的，避免删掉的供应商还留在列表里
        for (provider in registry.all()) {
            if (provider.id.startsWith(CUSTOM_PREFIX)) registry.unregister(provider.id)
        }
        for (config in settingsRepository.loadCustomProviders()) {
            registry.register(
                dev.aigw.core.provider.custom.CustomProvider(
                    config = config,
                ),
            )
        }
    }

    /**
     * 把自定义供应商配置里的 API Key 同步成账号池里的账号（新增加入、移除的删号）。
     *
     * 两处存储容易脱节：详情页读的是账号池，而新建时填的 key 先落在供应商配置里，
     * 不同步的话保存完进详情页会看不到刚填的 key。
     */
    fun syncCustomAccounts(config: CustomProviderConfig) {
        // 空表保护：自定义供应商的 API Key 实际由「添加账号」单独维护，配置里的 apiKeys
        // 通常恒为空（编辑基本信息时也不填）。若不拦截，wanted 为空会走到下面的删除分支，
        // 把该供应商的账号全部删光。空表时绝不动账号池。
        if (config.apiKeys.isEmpty()) return
        val providerId = config.providerId
        val wanted = config.apiKeys.map { CustomProvider.uidOf(it) }
        val existing = accounts(providerId).map { it.uid }
        config.apiKeys.forEachIndexed { index, key ->
            val uid = wanted[index]
            if (uid !in existing) {
                pool.upsert(
                    ProviderAccount(providerId, uid, config.name, CustomProvider.secretOf(key)),
                )
            }
        }
        for (uid in existing - wanted.toSet()) {
            removeAccount(providerId, uid)
        }
    }

    // ------------------------------------------------------------------ 账号

    fun accounts(providerId: String? = null): List<AccountStatus> = pool.statuses(providerId)

    /** 取账号的原始凭证（供供应商专属 UI 组件做凭证级操作，如校正设备指纹）。 */
    fun account(providerId: String, uid: String): ProviderAccount? = pool.account(providerId, uid)

    /** 直接替换账号凭证（保留状态）。 */
    fun updateAccountSecret(providerId: String, uid: String, secret: String) {
        val account = pool.account(providerId, uid) ?: return
        pool.saveAccount(account.copy(secret = secret))
    }

    fun removeAccount(providerId: String, uid: String): Boolean {
        val removed = pool.remove(providerId, uid)
        if (removed) log("已删除账号：$providerId/$uid")
        return removed
    }

    fun setAccountEnabled(providerId: String, uid: String, enabled: Boolean) {
        pool.setEnabled(providerId, uid, enabled, reason = if (enabled) "" else "手动停用")
        log("${if (enabled) "启用" else "停用"}账号：$providerId/$uid")
    }

    /**
     * 对话成功后异步补刷一次该账号的额度。
     *
     * Trae 在流内回报余额（onBilling），其它供应商上游不回——对话扣了积分但池里
     * 还是上次手动刷新的旧值，看起来像「不消耗」。这里补一刷；同账号按时间窗节流。
     */
    fun refreshCreditsSoon(providerId: String, uid: String) {
        val key = "$providerId/$uid"
        val now = nowMillis()
        // 距上次不足最小间隔就直接跳过（连发对话时最多每 10s 补刷一次）。
        // 注意：判断必须用「读到的值」而不是当前值做 CAS 期望——
        // 原先的 replace(key, lastAutoCreditRefresh[key] ?: 0L, now) 期望值即当前值，
        // CAS 恒成功，节流形同虚设。
        val prev = lastAutoCreditRefresh[key]
        if (prev != null && now - prev < AUTO_CREDIT_REFRESH_MIN_INTERVAL_MS) return
        // 占坑式节流：同账号并发对话只放行一个，其余直接放弃（下一轮对话还会再试）。
        val acquired = if (prev == null) {
            lastAutoCreditRefresh.putIfAbsent(key, now) == null
        } else {
            lastAutoCreditRefresh.replace(key, prev, now)
        }
        if (acquired) creditRefresher.execute { runCatching { refreshCredits(providerId, uid) } }
    }

    fun refreshCredits(providerId: String, uid: String): CreditRefreshResult {
        val provider = registry.get(providerId)
            ?: return CreditRefreshResult(providerId, uid, "", 0, false, "未知供应商")
        val account = pool.account(providerId, uid)
            ?: return CreditRefreshResult(providerId, uid, "", 0, false, "账号不存在")
        val info: CreditInfo = try {
            // 额度刷新本身不保鲜：动作/对话成功后都会紧接着刷一次额度，这里再保鲜会让同一次动作多打一轮刷新端点，
            // 而「刷新额度」按钮所在的页面随后会走 creditPacks/pointsBills（它们会保鲜）。
            provider.creditInfo(account)
                ?: return CreditRefreshResult(providerId, uid, account.nickname, 0, false, "该供应商不支持额度刷新")
        } catch (e: Exception) {
            // 与「provider 自己报 known=false」保持一致：刷新失败不能把旧值继续当最新值展示
            logWarn("额度刷新异常（$providerId/${account.nickname.ifEmpty { uid }}）：${e.message}")
            val reason = e.message ?: "刷新额度失败"
            pool.updateCredits(providerId, uid, 0, false, reason)
            return CreditRefreshResult(providerId, uid, account.nickname, 0, false, reason)
        }
        pool.updateCredits(providerId, uid, info.balance, info.known, info.detail, info.unit)
        if (info.known) {
            log("额度刷新 $providerId/${account.nickname.ifEmpty { uid }}：${info.balance}（${info.detail}）")
        } else {
            logWarn("额度刷新失败（$providerId/${account.nickname.ifEmpty { uid }}）：${info.detail}")
        }
        return CreditRefreshResult(
            providerId, uid, account.nickname, info.balance, info.known,
            if (info.known) "" else info.detail, info.unit,
        )
    }

    /**
     * 刷新额度。
     *
     * [parallelism] 为并发度（默认 3）：逐个串行刷在多账号下慢得离谱，全部齐发又会同时打上游
     * 触发风控，3 是有界并发下的保守折中（见 [performActionAll]）。
     * [onProgress] 在每个账号刷完后于后台线程回调，供 UI 显示进度。
     */
    fun refreshAllCredits(
        providerId: String? = null,
        parallelism: Int = DEFAULT_BATCH_PARALLELISM,
        onProgress: ((BatchProgress) -> Unit)? = null,
    ): List<CreditRefreshResult> {
        val targets = pool.accounts(providerId).map { BatchTarget(it.providerId, it.uid) }
        return refreshCreditsBounded(targets, parallelism, onProgress)
    }

    /** 取某账号的额度包明细（会打上游，调用方自行控制频率）。 */
    fun creditPacks(providerId: String, uid: String): List<QuotaPack> {
        val provider = registry.get(providerId) ?: return emptyList()
        val account = pool.account(providerId, uid) ?: return emptyList()
        return try {
            provider.creditPacks(freshAccount(provider, account))
        } catch (e: Exception) {
            logWarn("拉取额度包失败（$providerId/$uid）：${e.message}")
            emptyList()
        }
    }

    /** 调整账号使用优先级（↑/↓）：排在前面的先用，同级仍按余额。 */
    fun moveAccountPriority(providerId: String, uid: String, up: Boolean): Boolean {
        val moved = pool.movePriority(providerId, uid, up)
        if (moved) onLog("账号优先级调整：$providerId/$uid ${if (up) "上移" else "下移"}")
        return moved
    }

    // ------------------------------------------------------------------ 账号导入导出

    /**
     * 导出账号（含明文凭证）。[selection] 是 `providerId/uid` 集合，空集合表示全部。
     *
     * 只取当前确实在池里的账号：勾选后又被删掉的不会凭空出现在导出内容里。
     */
    fun exportAccounts(selection: Set<String> = emptySet()): String {
        val all = pool.accounts()
        val picked = if (selection.isEmpty()) all else all.filter { "${it.providerId}/${it.uid}" in selection }
        return AccountTransfer.encode(picked.sortedWith(compareBy({ it.providerId }, { it.uid })), nowMillis())
    }

    /**
     * 导入账号。
     *
     * [overwrite] 为 true 时同 (providerId, uid) 的已有账号被覆盖（凭证与昵称），否则跳过。
     * 未注册的 providerId 不落池，单独报出来——否则会存下一个永远选不了号的死账号。
     * [selection] 是 `providerId/uid` 集合，空集合表示导入文件里的全部账号。
     */
    fun importAccounts(
        json: String,
        overwrite: Boolean,
        selection: Set<String> = emptySet(),
    ): AccountImportResult {
        val envelope = AccountTransfer.decode(json)
        val picked = if (selection.isEmpty()) {
            envelope.accounts
        } else {
            envelope.accounts.filter { "${it.providerId}/${it.uid}" in selection }
        }
        val added = ArrayList<String>()
        val updated = ArrayList<String>()
        val skipped = ArrayList<String>()
        val unknown = ArrayList<String>()
        for (account in picked) {
            val key = "${account.providerId}/${account.uid}"
            if (registry.get(account.providerId) == null) {
                unknown.add(key)
                continue
            }
            val existing = pool.account(account.providerId, account.uid)
            when {
                existing == null -> {
                    pool.upsert(account)
                    added.add(key)
                }
                overwrite -> {
                    pool.upsert(account)
                    updated.add(key)
                }
                else -> skipped.add(key)
            }
        }
        if (added.isNotEmpty() || updated.isNotEmpty()) {
            onLog("账号导入：新增 ${added.size}、覆盖 ${updated.size}、跳过 ${skipped.size}")
        }
        return AccountImportResult(added = added, updated = updated, skipped = skipped, unknownProviders = unknown)
    }

    /** 解析导出内容（只读、不落池），供导入前预览与勾选。 */
    fun parseAccountTransfer(json: String): List<ProviderAccount> = AccountTransfer.decode(json).accounts

    /**
     * 修正历史遗留的账号标识（uid 口径变过时自愈）。启动后调用一次，幂等。
     *
     * 逐账号问 provider 是否需要迁移（[Provider.migrateAccount]）：uid 变了就按新 key 重新登记、
     * 删掉旧条目，凭证与账号状态（启用开关、额度）一并跟着走。provider 未实现迁移时直接跳过。
     *
     * @return 实际迁移的账号数。
     */
    fun migrateAccounts(): Int {
        var moved = 0
        for (account in pool.accounts()) {
            val provider = registry.get(account.providerId) ?: continue
            val migrated = try {
                provider.migrateAccount(account)
            } catch (e: Exception) {
                logWarn("账号标识迁移失败（${account.providerId}/${account.uid}）：${e.message}")
                null
            } ?: continue
            if (migrated.uid == account.uid) continue
            if (pool.renameAccount(account.providerId, account.uid, migrated)) {
                onLog("账号标识已迁移：${account.providerId}/${account.uid} → ${migrated.uid}")
                moved++
            }
        }
        return moved
    }

    /**
     * 取某账号的成长任务明细（会打上游，调用方自行控制频率）。
     *
     * 只读快照，供任务中心展示「哪些任务做了、哪些没做」；不支持任务中心的供应商返回 null。
     */
    fun taskList(providerId: String, uid: String): ProviderTaskListView? {
        val provider = registry.get(providerId) ?: return null
        val account = pool.account(providerId, uid) ?: return null
        return try {
            provider.taskList(freshAccount(provider, account))
        } catch (e: Exception) {
            logWarn("拉取任务列表失败（$providerId/$uid）：${e.message}")
            ProviderTaskListView(emptyList(), error = e.message ?: "拉取任务列表失败")
        }
    }

    /**
     * 取某账号的积分流水明细（会打上游，调用方自行控制频率）。
     *
     * 只读快照；不支持账本的供应商返回 null。
     */
    fun pointsBills(providerId: String, uid: String): PointsBillListView? {
        val provider = registry.get(providerId) ?: return null
        val account = pool.account(providerId, uid) ?: return null
        return try {
            provider.pointsBills(freshAccount(provider, account))
        } catch (e: Exception) {
            logWarn("拉取积分明细失败（$providerId/$uid）：${e.message}")
            PointsBillListView(emptyList(), error = e.message ?: "拉取积分明细失败")
        }
    }

    /** 执行供应商专属动作（签到、兑换码等）；成功后顺带刷新额度。 */
    fun performAction(
        providerId: String,
        uid: String,
        action: String,
        payload: JsonObject = JsonObject(),
    ): ProviderActionResult {
        val result = performActionRaw(providerId, uid, action, payload)
        // 单账号动作：成功后立刻刷一次该账号额度，用户点一下就能看到最新数字。
        // 批量路径不走这里（见 performActionAll），否则 N 个账号会多打 N 次额度接口。
        if (result.ok) refreshCredits(providerId, uid)
        return result
    }

    /** 无参数动作的便捷重载（调用方不必依赖 JsonObject）。 */
    fun performAction(providerId: String, uid: String, action: String): ProviderActionResult =
        performAction(providerId, uid, action, JsonObject())

    /**
     * 批量执行同一动作（签到 / 任务等），**不**在动作成功后逐个补刷额度。
     *
     * 与逐个调用 [performAction] 的区别：
     * - 有界并发（默认并发 [DEFAULT_BATCH_PARALLELISM]=3）：多账号串行太慢，齐发又会被风控；
     * - 单账号失败不影响其它账号，结果逐条结构化返回（调用方才能「成功 N / 失败 M + 逐条原因」地展示）；
     * - **动作阶段不刷额度**：原先每个账号动作成功后立刻补刷，等于每个账号都要先排队等它刷完
     *   （串行的两倍耗时）；改成动作全部完成后统一刷一轮（见下方 [refreshCreditsBounded]），
     *   并把这一轮也并发起来。上游 creditInfo 天然是每账号一次，所以能省下的是重复时延与
     *   「已签到的账号不重复请求」——签到成功才补刷，失败账号不再白打一次上游。
     *
     * [targets] 会按 (providerId, uid) 去重，保证每个账号最多执行一次动作。
     * [onProgress] 在每个账号完成后于后台线程回调（已完成数 / 刚完成的账号），供 UI 显示进度；
     * 回调里不要直接碰 UI，调用方自行切线程。
     */
    fun performActionAll(
        targets: List<BatchTarget>,
        action: String,
        payload: JsonObject = JsonObject(),
        parallelism: Int = DEFAULT_BATCH_PARALLELISM,
        onProgress: ((BatchProgress) -> Unit)? = null,
    ): List<BatchActionResult> {
        // 去重：同一账号最多执行一次动作，避免调用方传入重复目标时重复签到。
        val ordered = targets.distinctBy { it.providerId to it.uid }
        if (ordered.isEmpty()) return emptyList()

        val results = runBounded(ordered, parallelism, onDone = { done, index ->
            if (onProgress != null) {
                val target = ordered[index]
                val nickname = pool.account(target.providerId, target.uid)?.nickname ?: ""
                onProgress(BatchProgress(done, ordered.size, target.providerId, target.uid, nickname))
            }
        }) { target ->
            // 单个账号抛异常也不能拖垮整批：就地转成失败结果。
            val outcome = runCatching { performActionRaw(target.providerId, target.uid, action, payload) }
            val nickname = pool.account(target.providerId, target.uid)?.nickname ?: ""
            outcome.fold(
                { result ->
                    // 「该供应商不支持」不是执行失败，而是选目标时就应该排掉的情况：
                    // 计入失败面板会让用户看到一堆无意义的报错，所以单独标出来（ok = true），
                    // 不计入失败数也不进补刷额度。
                    if (result.unsupported) {
                        BatchActionResult(target.providerId, target.uid, nickname, true, "")
                    } else {
                        BatchActionResult(target.providerId, target.uid, nickname, result.ok, result.message)
                    }
                },
                { BatchActionResult(target.providerId, target.uid, nickname, false, it.message ?: "操作失败") },
            )
        }

        // 批量结束后统一刷一次额度，替掉原先「每个账号动作成功后立刻补刷」的逐账号额外请求。
        // 只刷动作成功、余额可能已变的账号：失败的账号余额没动，再打一次上游只会徒增噪音与风控。
        val succeeded = results.filter { it.ok }.map { BatchTarget(it.providerId, it.uid) }
        if (succeeded.isNotEmpty()) refreshCreditsBounded(succeeded, parallelism)
        return results
    }

    /**
     * 选出可批量执行某动作的目标：供应商声明支持该能力，且**这个账号**适用该动作。
     *
     * 放在引擎里是为了让「一键签到」「批量任务」与自动签到共用同一份判据 ——
     * 自动签到若另写一份过滤，迟早会漏掉「国际版本来没有签到制度」这类账号级排除。
     */
    fun batchTargetsFor(action: String, capability: ProviderCapability): List<BatchTarget> =
        providers()
            .filter { capability in it.capabilities }
            .flatMap { info -> accounts(info.id) }
            .filter { account -> supportsAction(account.providerId, account.uid, action) }
            .map { BatchTarget(it.providerId, it.uid) }

    /** 每日自动签到的闸门。整个引擎只有这一个实例：服务节拍与冷启动共用，CAS 防重入。 */
    val autoCheckin = AutoCheckin(
        store = store,
        nowMillis = nowMillis,
        selectTargets = { batchTargetsFor(ACTION_CHECKIN, ProviderCapability.CHECKIN) },
        execute = { targets ->
            performActionAll(targets, ACTION_CHECKIN).map { result ->
                AutoCheckinResult(
                    label = result.nickname.ifEmpty { result.uid },
                    ok = result.ok,
                    message = result.message,
                )
            }
        },
        log = { log(it) },
    )

    /**
     * 这个账号是否适用该批量动作（供应商自报，默认适用）。
     *
     * 供批量选目标时调用：区域型供应商的国际版、企业账号本就没有签到/成长中心，
     * 应在选目标时排掉，而不是批量跑完再逐条报错。
     */
    fun supportsAction(providerId: String, uid: String, action: String): Boolean {
        val provider = registry.get(providerId) ?: return false
        val account = pool.account(providerId, uid) ?: return false
        return provider.supportsAction(account, action)
    }

    /** 批量动作的底层执行：不做额度补刷，供 [performAction] 与 [performActionAll] 共用。 */
    private fun performActionRaw(
        providerId: String,
        uid: String,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult {
        val provider = registry.get(providerId) ?: return ProviderActionResult.failure("未知供应商")
        val stored = pool.account(providerId, uid) ?: return ProviderActionResult.failure("账号不存在")
        val account = freshAccount(provider, stored)
        return provider.performAction(account, action, payload)
    }

    /**
     * 非对话路径（动作 / 模型目录）的凭证保鲜：临期则刷新并回存账号池，返回实际该用的账号。
     *
     * 与对话路径（[GatewayHttpServer] 自带换号重试语义）不同：这里保鲜失败**不能**中断操作，
     * 刷新返回 null 或抛异常都静默降级为原账号，让动作照原凭证执行——把「临期」当「可用」的
     * 代价远小于因保鲜失败直接拒绝用户操作。
     */
    private fun freshAccount(provider: Provider, account: ProviderAccount): ProviderAccount {
        return try {
            val refreshed = provider.refreshAccount(account, settings.refreshSkewSeconds)
            if (refreshed != null) {
                pool.saveAccount(refreshed)
                refreshed
            } else {
                account
            }
        } catch (_: Exception) {
            account
        }
    }

    /** 有界并发刷新一批账号的额度；结果顺序与 [targets] 一致（与串行版可比）。 */
    private fun refreshCreditsBounded(
        targets: List<BatchTarget>,
        parallelism: Int,
        onProgress: ((BatchProgress) -> Unit)? = null,
    ): List<CreditRefreshResult> = runBounded(
        targets,
        parallelism,
        onDone = { done, index ->
            if (onProgress != null) {
                val target = targets[index]
                val nickname = pool.account(target.providerId, target.uid)?.nickname ?: ""
                onProgress(BatchProgress(done, targets.size, target.providerId, target.uid, nickname))
            }
        },
    ) { target ->
        refreshCredits(target.providerId, target.uid)
    }

    /**
     * 有界并发跑一批任务，结果按 [targets] 下标存放（返回顺序与入参一致）。
     *
     * 不复用 [ioPool]：它是 0~8 线程 + SynchronousQueue + CallerRunsPolicy，
     * 队列满时会把任务丢回调用线程执行，并发度既保证不了、上限也不可控；
     * 这里每次批量调用新建一个固定大小线程池，跑完即销毁，天然把并发钉在 [parallelism] 以内。
     * 批量动作是低频操作，线程创建开销可忽略。
     */
    private fun <R> runBounded(
        targets: List<BatchTarget>,
        parallelism: Int,
        onDone: ((done: Int, index: Int) -> Unit)? = null,
        task: (BatchTarget) -> R,
    ): List<R> {
        if (targets.isEmpty()) return emptyList()
        val poolSize = parallelism.coerceIn(1, MAX_BATCH_PARALLELISM)
        val results = AtomicReferenceArray<R>(targets.size)
        val finished = AtomicInteger(0)
        val executor = ThreadPoolExecutor(
            poolSize, poolSize, 30L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(),
            { runnable -> Thread(runnable, "aigw-batch").apply { isDaemon = true } },
        )
        try {
            val futures = targets.mapIndexed { index, target ->
                executor.submit(Runnable {
                    try {
                        results.set(index, task(target))
                    } finally {
                        // 任务抛异常也要走完：否则进度少一拍、结果槽留 null，
                        // 下游拿到的 List<R> 会含 null（类型上不可见，运行时 NPE）。
                        onDone?.invoke(finished.incrementAndGet(), index)
                    }
                })
            }
            // 等全部完成；异常已被上面的 finally 消化（结果槽保持 null，下游需容忍）
            futures.forEach { runCatching { it.get() } }
        } finally {
            executor.shutdownNow()
        }
        return (0 until targets.size).map { index -> results.get(index) }
    }

    // ------------------------------------------------------------------ 登录

    /**
     * 打开系统浏览器完成登录，返回要打开的 URL。
     *
     * - **Trae**：临时监听 51120 接住 `/authorize` 回调；
     * - **Antigravity**：监听 51121（Google 客户端注册的 redirect_uri 固定为此端口）；
     * - **WorkBuddy**：没有本地回调，返回授权页 URL 并附上轮询用的 state。
     *
     * 用系统浏览器而不是内置 WebView，是为了绕开设备 WebView 的渲染异常；
     * 登录期间会临时占用一个本地端口，收到回调或超时后自动释放。
     */
    fun beginBrowserLogin(providerId: String, region: String = ""): BrowserLoginTicket {
        stopCallbackServer()
        val provider = registry.get(providerId) ?: throw IllegalStateException("未知供应商：$providerId")
        // 区域优先用调用方显式传入的：供应商设置是异步写入的，登录页与之后的轮询必须用同一区域，
        // 否则会在 A 站点创建 state、却去 B 站点轮询
        val loginRegion = region.ifEmpty { providerSettings(providerId).option("region", "") }
        return when {
            provider is WebLoginSupport && (providerId == TraeProvider.ID || providerId == RaccoonProvider.ID) -> {
                val (port, path) = if (providerId == RaccoonProvider.ID) {
                    RACCOON_CALLBACK_PORT to RACCOON_CALLBACK_PATH
                } else {
                    TRAE_CALLBACK_PORT to TRAE_CALLBACK_PATH
                }
                val callbackUrl = "http://127.0.0.1:$port$path"
                val ticket = provider.beginWebLogin(callbackUrl, loginRegion)
                startCallbackServer(port, path) { url ->
                    val outcome = completeWebLogin(providerId, url)
                    resultPage(outcome.ok, outcome.nickname.ifEmpty { outcome.uid }, outcome.error)
                }
                BrowserLoginTicket(ticket.loginUrl, "", loginRegion)
            }

            provider is LoopbackOAuthSupport -> {
                // 回调端口/路径由 provider 自己声明：redirect_uri 是上游注册值，写死会让第二家
                // loopback 供应商（如 ChatGPT 的 1455）永远收不到回调。
                startCallbackServer(provider.callbackPort, provider.callbackPath) { url ->
                    val outcome = completeOAuth(providerId, url)
                    resultPage(outcome.ok, outcome.nickname.ifEmpty { outcome.uid }, outcome.error)
                }
                BrowserLoginTicket(provider.buildAuthUrl())
            }

            provider is DeviceCodeSupport -> {
                // 区域感知的登录端点（WorkBuddy：cn=copilot.tencent.com / global=workbuddy.ai）
                val ticket = provider.startDeviceAuth(loginRegion)
                BrowserLoginTicket(ticket.loginUrl, ticket.state, loginRegion)
            }

            else -> throw IllegalStateException("该供应商不支持浏览器登录")
        }
    }

    private fun startCallbackServer(port: Int, path: String, handler: (String) -> String) {
        val server = try {
            LoopbackCallbackServer(port, path) { url ->
                val html = handler(url)
                // 先让响应写完再关端口，否则浏览器会看到连接被重置
                stopCallbackServerSoon()
                html
            }.also { it.startServer() }
        } catch (e: Exception) {
            throw IllegalStateException("无法监听本地回调端口 $port：${e.message}")
        }
        callbackServer = server
        log("已监听本地回调 http://127.0.0.1:$port$path")
        // 用户长时间不完成登录时释放端口，避免一直占着
        Thread {
            runCatching { Thread.sleep(CALLBACK_TIMEOUT_MS) }
            if (callbackServer === server) {
                callbackServer = null
                runCatching { server.stop() }
                log("浏览器登录超时，已释放回调端口 $port")
            }
        }.start()
    }

    private fun stopCallbackServerSoon() {
        val server = callbackServer ?: return
        callbackServer = null
        Thread {
            runCatching { Thread.sleep(1_500) }
            runCatching { server.stop() }
        }.start()
    }

    /** 释放登录回调端口（登录完成或用户取消时调用）。 */
    fun stopCallbackServer() {
        val server = callbackServer ?: return
        callbackServer = null
        runCatching { server.stop() }
    }

    fun beginWebLogin(providerId: String, callbackUrl: String, region: String = ""): WebLoginTicket {
        val support = registry.get(providerId) as? WebLoginSupport
            ?: throw IllegalStateException("该供应商不支持网页登录")
        return support.beginWebLogin(callbackUrl, region)
    }

    fun completeWebLogin(providerId: String, callbackUrl: String): LoginOutcome {
        val support = registry.get(providerId) as? WebLoginSupport
            ?: return LoginOutcome(LoginState.FAILED, error = "该供应商不支持网页登录")
        return try {
            val account = support.completeWebLogin(callbackUrl)
            adopt(providerId, account, "登录")
        } catch (e: Exception) {
            logWarn("登录失败（$providerId）：${e.message}")
            LoginOutcome(LoginState.FAILED, error = e.message ?: "登录失败")
        }
    }

    /** [ccode] 为国家码（不带 `+`）；非大陆号码必须传对，否则上游短信通道会拒发。 */
    fun sendSmsCode(providerId: String, phone: String, ccode: String = SmsLoginSupport.DEFAULT_CCODE): String {
        val support = registry.get(providerId) as? SmsLoginSupport
            ?: throw IllegalStateException("该供应商不支持短信登录")
        return support.sendSmsCode(phone, ccode)
    }

    fun completeSmsLogin(
        providerId: String,
        phone: String,
        code: String,
        msgid: String,
        ccode: String = SmsLoginSupport.DEFAULT_CCODE,
    ): LoginOutcome {
        val support = registry.get(providerId) as? SmsLoginSupport
            ?: return LoginOutcome(LoginState.FAILED, error = "该供应商不支持短信登录")
        return try {
            adopt(providerId, support.loginBySmsCode(phone, code, msgid, ccode), "登录")
        } catch (e: Exception) {
            logWarn("登录失败（$providerId）：${e.message}")
            LoginOutcome(LoginState.FAILED, error = e.message ?: "登录失败")
        }
    }

    fun startDeviceAuth(providerId: String, region: String = ""): DeviceAuthTicket {
        val support = registry.get(providerId) as? DeviceCodeSupport
            ?: throw IllegalStateException("该供应商不支持设备授权登录")
        return support.startDeviceAuth(region)
    }

    fun pollDeviceAuth(providerId: String, state: String, region: String = ""): DeviceAuthPoll {
        val support = registry.get(providerId) as? DeviceCodeSupport
            ?: return DeviceAuthPoll.Failed("该供应商不支持设备授权登录")
        val poll = support.pollDeviceAuth(state, region)
        if (poll is DeviceAuthPoll.Success) {
            adopt(providerId, poll.account, "登录")
        } else if (poll is DeviceAuthPoll.Failed) {
            // 授权页那边成功了、这里却失败时，先看这条日志确认轮询打的是不是同一个区域
            logWarn("设备授权轮询失败（$providerId，region=${region.ifEmpty { "默认" }}）：${poll.error}")
        }
        return poll
    }

    fun completeOAuth(providerId: String, callbackUrl: String): LoginOutcome {
        val support = registry.get(providerId) as? LoopbackOAuthSupport
            ?: return LoginOutcome(LoginState.FAILED, error = "该供应商不支持 OAuth 登录")
        return try {
            // 走 completeCallback 让供应商拿到完整 URL：需要校验 state / 一次性消费 code 的
            // 供应商（如 ChatGPT）在那一层做防重放；默认实现等价于只取 code。
            adopt(providerId, support.completeCallback(callbackUrl), "登录")
        } catch (e: Exception) {
            logWarn("OAuth 登录失败（$providerId）：${e.message}")
            LoginOutcome(LoginState.FAILED, error = e.message ?: "登录失败")
        }
    }

    /** 粘贴 JSON 凭证导入（各供应商自行解析）。 */
    fun importAccountJson(providerId: String, raw: String): LoginOutcome {
        val provider = registry.get(providerId)
            ?: return LoginOutcome(LoginState.FAILED, error = "未知供应商")
        return try {
            val account = provider.importCredentials(raw)
                ?: return LoginOutcome(LoginState.FAILED, error = "该供应商不支持粘贴导入")
            adopt(providerId, account, "导入")
        } catch (e: Exception) {
            logWarn("导入失败（$providerId）：${e.message}")
            LoginOutcome(LoginState.FAILED, error = e.message ?: "导入失败")
        }
    }

    /** 直接把账号写入账号池（自定义供应商手动添加 key 时用）。 */
    fun addAccount(providerId: String, uid: String, nickname: String, secret: String): LoginOutcome {
        if (registry.get(providerId) == null) return LoginOutcome(LoginState.FAILED, error = "未知供应商")
        return adopt(providerId, ProviderAccount(providerId, uid, nickname, secret), "添加")
    }

    private fun adopt(providerId: String, account: ProviderAccount, verb: String): LoginOutcome {
        pool.upsert(account)
        refreshCredits(providerId, account.uid)
        log("$verb 成功：${account.nickname.ifEmpty { account.uid }}（$providerId）")
        onAccountsChanged?.invoke()
        claimDesktopLoginRewardSoon(providerId, account.uid)
        return LoginOutcome(LoginState.SUCCESS, account.uid, account.nickname)
    }

    /**
     * 账号加入后自动领取小浣熊的「桌面端登录奖励」。
     *
     * 该积分不是「点一下加积分」的签到，而是服务端对官方桌面客户端登录发放的奖励；
     * 因此领取请求必须带桌面客户端标识（见 RaccoonProvider 的 desktopHeaders），
     * 不主动触发就只能等用户自己去任务中心点。异步执行：失败只记日志，不影响登录结果。
     */
    private fun claimDesktopLoginRewardSoon(providerId: String, uid: String) {
        if (providerId != dev.aigw.core.provider.raccoon.RaccoonProvider.ID) return
        ioExecutor().execute {
            val nickname = pool.account(providerId, uid)?.nickname ?: uid
            runCatching { performAction(providerId, uid, ACTION_CHECKIN) }
                .onSuccess { result ->
                    if (result.ok) {
                        log("已自动领取桌面端登录奖励（$nickname）：${result.message}")
                    } else {
                        logWarn("桌面端登录奖励自动领取未成功（$nickname）：${result.message}")
                    }
                }
                .onFailure { logWarn("桌面端登录奖励自动领取异常（$nickname）：${it.message}") }
        }
    }

    // ------------------------------------------------------------------ 模型

    /**
     * 流式拉取全部启用供应商的模型目录：每个供应商一就绪立即回调 [onChunk]，
     * 不等最慢的供应商（整体耗时从「最慢者」降到「最快者」即可见）。
     *
     * 回调在 ioPool 后台线程发出（多个供应商并发、顺序不保证），回调里不要碰 UI，
     * 调用方自行保证线程安全。返回值在全部完成后给出聚合目录与每个失败供应商的原因。
     *
     * [models] 等价于本函数丢弃回调、只取最终聚合的阻塞版本。
     *
     * [forceRefresh] 为 true 时先丢弃各供应商的模型目录缓存（部分供应商带 TTL 缓存，
     * 否则刷新按钮会命中缓存、远端已下架的模型仍滞留），保证本次真正重打上游。
     *
     * [totalTimeoutSeconds] 是**整轮聚合**的预算，不是每家一个超时：到点就返回已就绪的供应商，
     * 剩下的记失败。逐家各算一个超时的话，最慢那家能把整轮拖到 20s 以上，客户端往往先放弃。
     */
    fun modelsStreaming(
        forceRefresh: Boolean = false,
        totalTimeoutSeconds: Long = MODELS_FETCH_TIMEOUT_SECONDS,
        onChunk: (ProviderModelsChunk) -> Unit,
    ): ModelsCatalog {
        val enabledProviders = registry.all().filter { providerSettings(it.id).enabled }
        if (enabledProviders.isEmpty()) return ModelsCatalog(emptyList())

        // 刷新按钮要求忽略 TTL 缓存：在提交拉取任务前失效，保证任务里拿到的是新鲜上游结果
        if (forceRefresh) enabledProviders.forEach { it.invalidateModelCache() }

        val aggregated = ArrayList<RoutedModel>()
        val failures = LinkedHashMap<String, String>()
        val futures = ArrayList<Pair<String, java.util.concurrent.Future<ProviderModelsChunk>>>()
        for (provider in enabledProviders) {
            try {
                futures.add(
                    provider.id to modelsPool.submit<ProviderModelsChunk> {
                        val chunk = fetchProviderModels(provider)
                        onChunk(chunk)
                        chunk
                    },
                )
            } catch (_: RejectedExecutionException) {
                failures[provider.id] = "模型拉取通道繁忙"
            }
        }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(totalTimeoutSeconds)
        for ((providerId, future) in futures) {
            // 已完成的先收下（包括并行期间先跑完的）：“预算用完”只意味着不再等，不是丢掉已有结果
            val chunk: ProviderModelsChunk? = try {
                if (future.isDone) {
                    future.get()
                } else {
                    val remainNanos = deadline - System.nanoTime()
                    if (remainNanos <= 0) {
                        future.cancel(true)
                        failures[providerId] = "拉取模型目录超时"
                        null
                    } else {
                        future.get(remainNanos, TimeUnit.NANOSECONDS)
                    }
                }
            } catch (_: java.util.concurrent.TimeoutException) {
                future.cancel(true)
                logWarn("拉取模型目录超时（$providerId，总预算 ${totalTimeoutSeconds}s）")
                failures[providerId] = "拉取模型目录超时"
                null
            } catch (_: Exception) {
                null
            }
            if (chunk == null) continue
            aggregated.addAll(chunk.models)
            // 「没有账号」不是失败：登录前本就不该有模型，供应商自报的 error 也不该报红。
            // 这条约定原本只靠各 Provider 自觉（历史上 ChatGPT 就违反了），在这里统一兜住。
            if (chunk.error != null && pool.accounts(providerId).isEmpty()) continue
            chunk.error?.let { failures[chunk.providerId] = it }
        }
        return ModelsCatalog(aggregated, failures)
    }

    /**
     * 阻塞聚合版：HTTP `/v1/models`、CLI 等需要一次性完整列表的场景使用。
     *
     * 带快照缓存：TTL 内直接返回，过期后**先返回旧快照、后台刷新**（stale-while-revalidate）。
     * 只要曾经拉成过，上游此刻卡住也不会再返回空列表——这正是之前「概率空响应」的根因。
     */
    fun models(): List<RoutedModel> = modelsSnapshotForRequest()

    private fun modelsSnapshotForRequest(): List<RoutedModel> {
        val snapshot = modelsSnapshot
        if (snapshot != null) {
            if (now() - modelsSnapshotAt >= MODELS_SNAPSHOT_TTL_MILLIS) refreshModelsSnapshotInBackground()
            return snapshot
        }
        return refreshModelsSnapshot()
    }

    /**
     * 同步刷新快照。
     *
     * 全部供应商都失败时保留旧快照：拿空列表盖掉上一次的好数据，客户端会以为模型全没了。
     * 「所有供应商都正常返回、只是确实一个模型都没有」（例如都未登录）不算失败，照常写入。
     */
    private fun refreshModelsSnapshot(): List<RoutedModel> {
        val catalog = modelsStreaming(totalTimeoutSeconds = MODELS_HTTP_BUDGET_SECONDS) { }
        val previous = modelsSnapshot
        val keepPrevious = catalog.models.isEmpty() && catalog.failures.isNotEmpty() && previous != null
        if (keepPrevious) {
            logWarn("模型目录全部拉取失败，保留上次快照（${catalog.failures.size} 家：${catalog.failures.keys}）")
        }
        val fresh = if (keepPrevious) previous else catalog.models
        modelsSnapshot = fresh
        modelsSnapshotAt = now()
        return fresh
    }

    private fun refreshModelsSnapshotInBackground() {
        if (!modelsSnapshotRefreshing.compareAndSet(false, true)) return
        try {
            modelsPool.execute {
                try {
                    refreshModelsSnapshot()
                } catch (e: Exception) {
                    logWarn("后台刷新模型目录失败：${e.message}")
                } finally {
                    modelsSnapshotRefreshing.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            // 拉取通道繁忙：保留旧快照，下个请求再试
            modelsSnapshotRefreshing.set(false)
        }
    }

    /**
     * 拉取单个供应商的模型目录（id 带 `provider/` 前缀；区域型供应商按区域拆成多组）。
     *
     * 区域型供应商（见 [dev.aigw.core.provider.RegionAwareSupport]）必须**按区域各拉一次**：
     * 国内与国际是两套不同的上游站点、两份不同的模型清单，只用一个账号拉一次再复制给所有区域
     * 会把国内清单冒充成「国际版模型」。该区域没有可用账号时不为它生成任何条目——没有账号支撑的分组
     * 点进去必然调用失败，列出来只会误导用户。
     */
    private fun fetchProviderModels(provider: Provider): ProviderModelsChunk {
        return try {
            val regionAware = provider as? dev.aigw.core.provider.RegionAwareSupport
                ?: return fetchWholeProviderModels(provider)
            fetchRegionalModels(provider, regionAware)
        } catch (e: Exception) {
            logWarn("拉取模型目录失败（${provider.id}）：${e.message}")
            ProviderModelsChunk(provider.id, emptyList(), e.message ?: "拉取失败")
        }
    }

    /**
     * 区域型供应商的目录拉取：每个区域各用本区域账号拉一次，**并行**执行。
     *
     * 串行会把两个区域的耗时相加，容易顶穿 [MODELS_FETCH_TIMEOUT_SECONDS] 的聚合超时
     * （目录响应带内嵌图标、可能上百 KB，慢的时候单区域就要十几秒）。
     * 某区域没有可用账号就不为该区域生成分组。
     */
    private fun fetchRegionalModels(
        provider: Provider,
        regionAware: dev.aigw.core.provider.RegionAwareSupport,
    ): ProviderModelsChunk {
        val views = ConcurrentHashMap<String, ProviderModelCatalogView>()
        val failures = ConcurrentHashMap<String, String>()
        val started = ArrayList<String>()
        val jobs = ArrayList<Thread>()

        for (region in regionAware.regions()) {
            val picked = pickAccount(provider.id, region = region) ?: continue
            started.add(region)
            jobs.add(
                Thread {
                    val startedAt = now()
                    try {
                        views[region] = fetchCatalog(provider, picked)
                    } catch (e: Exception) {
                        val message = e.message ?: "拉取失败"
                        failures[region] = message
                        logWarn("拉取模型目录失败（${provider.id}/$region，${now() - startedAt}ms）：$message")
                    }
                }.apply {
                    isDaemon = true
                    start()
                },
            )
        }

        // 各区域的 HTTP 请求自带读超时；这里再兜一层，避免个别实现把整轮拖过网关侧的聚合超时
        val deadline = now() + REGIONAL_FETCH_WAIT_MS
        for (job in jobs) {
            val remain = deadline - now()
            if (remain > 0) job.join(remain)
        }

        val models = ArrayList<RoutedModel>()
        var firstError: String? = null
        var anyFallback = false
        for (region in started) {
            val view = views[region]
            if (view == null) {
                firstError = firstError ?: failures[region] ?: "拉取超时"
                continue
            }
            val label = when (region) {
                "cn" -> "国内"
                "global" -> "国外"
                else -> region
            }
            if (view.fromFallback) anyFallback = true
            for (model in view.models) {
                if (settings.onlyUsableModels && provider.isInternalModel(model.id)) continue
                models.add(
                    RoutedModel(
                        provider.id,
                        "${provider.displayName}（$label）",
                        model,
                        routePrefix = "${provider.id}-$region",
                        region = region,
                        cached = view.fromFallback,
                    ),
                )
            }
            if (view.error.isNotEmpty()) firstError = firstError ?: view.error
        }
        // 供应商自报错误只在拿不到任何模型、或这轮是回退的旧清单时才算失败；没有内置快照兜底后，
        // 无账号/拉取失败是否报红由各家 listModels 的 error 决定
        return ProviderModelsChunk(provider.id, models, if (models.isEmpty() || anyFallback) firstError else null)
    }

    /** 无区域概念的供应商：用池里挑出的那一个账号拉一份目录。 */
    private fun fetchWholeProviderModels(provider: Provider): ProviderModelsChunk {
        val view = fetchCatalog(provider, pool.pick(provider.id))
        val models = view.models
            .filterNot { settings.onlyUsableModels && provider.isInternalModel(it.id) }
            .map { RoutedModel(provider.id, provider.displayName, it, cached = view.fromFallback) }
        return ProviderModelsChunk(
            provider.id,
            models,
            if (models.isEmpty() || view.fromFallback) view.error.ifEmpty { null } else null,
        )
    }

    /** 用给定账号拉一份模型目录；凭证临期或已过期时先做一次安全的 refreshAccount 保鲜。 */
    private fun fetchCatalog(provider: Provider, picked: ProviderAccount?): ProviderModelCatalogView {
        val account = picked?.let { freshAccount(provider, it) }
        return provider.listModels(account)
    }

    /**
     * 把客户端传来的模型名解析成「哪个供应商 + 哪个模型」。
     *
     * 智能路由逻辑：
     * 1. `provider/model` 形式支持大小写不敏感与别名前缀映射（如 google/gemini-... -> antigravity/gemini-...）；
     * 2. 无前缀时，按模型名特征智能识别供应商（如 gemini/claude -> antigravity，doubao/seed -> trae）；
     * 3. 若只配置了一个供应商的账号，自动由该供应商接管所有请求；
     * 4. 其它情况落到有账号的供应商或 `defaultProvider`。
     */
    fun resolveRoute(requested: String, body: String = ""): Route? {
        var model = requested.trim()
        if (model.isEmpty()) return null

        // 路由组：首选路由由组内首位成员决定，其余成员在 resolveCandidateRoutes 里作为备用。
        // 放在最前面，因为组名本身就是对外模型 id，不该再进入后面的前缀/特征推断。
        val groupId = RoutingGroupSettings.groupIdOf(model, routingGroups)
        if (groupId != null) {
            val group = routingGroups.find(groupId)
            if (group != null) {
                val ordered = RoutingGroupResolver.orderMembers(group, ruleContextOf(body))
                val first = ordered.firstOrNull()
                if (first != null && registry.get(first.providerId) != null &&
                    providerSettings(first.providerId).enabled
                ) {
                    return Route(first.providerId, first.model)
                }
            }
        }

        // 剥离可能存在的 "models/" 前缀（Google/Gemini 客户端与 SDK 的常见标准命名）
        if (model.startsWith("models/", ignoreCase = true)) {
            model = model.substring(7).trim()
        }

        val slash = model.indexOf('/')
        if (slash > 0) {
            val rawPrefix = model.substring(0, slash).trim()
            val subModel = model.substring(slash + 1).trim()
            val normalized = normalizeProviderPrefix(rawPrefix)
            if (normalized != null && registry.get(normalized) != null) {
                // 区域型前缀（如 codebuddy-cn/glm-5.2）：路由到该供应商并把区域约束带上，
                // 选号只在该区域的账号中进行
                val region = regionPrefixOf(rawPrefix.lowercase(), normalized)
                return Route(normalized, subModel, region)
            }
        }

        // 无前缀或前缀未识别：按模型名特征推导
        val inferred = inferProviderByModel(model)
        if (inferred != null && registry.get(inferred) != null) {
            if (providerSettings(inferred).enabled && pool.size(inferred) > 0) {
                return Route(inferred, model)
            }
        }

        // 检查当前所有已启用且配置了可用账号的供应商
        val activeProviders = registry.all()
            .map { it.id }
            .filter { providerSettings(it).enabled && pool.size(it) > 0 }

        // 如果用户只配置了一个供应商的账号，所有请求由该供应商接管
        if (activeProviders.size == 1) {
            return Route(activeProviders.first(), model)
        }

        // 若推导出了供应商，即使暂未检测到账号也按推导走（报错时能清晰报出该供应商）
        if (inferred != null && registry.get(inferred) != null) {
            return Route(inferred, model)
        }

        // 最终兜底：优先选第一个有账号的供应商，再看 defaultProvider
        val fallback = activeProviders.firstOrNull()
            ?: settings.defaultProvider.takeIf { registry.get(it) != null && pool.size(it) > 0 }
            ?: settings.defaultProvider.takeIf { registry.get(it) != null }
            ?: registry.all().firstOrNull()?.id
            ?: return null

        return Route(fallback, model)
    }

    /**
     * 把路由前缀解析成区域约束。
     *
     * 两种形式都认：
     * - `codebuddy-cn` / `codebuddy-global`（模型页展示的区域后缀前缀）；
     * - `workbuddy-cn` / `workbuddy-global`。
     * 非区域型前缀（如 `trae`、`google`）返回 null。
     */
    private fun regionPrefixOf(rawPrefixLower: String, providerId: String): String? {
        val provider = registry.get(providerId) as? dev.aigw.core.provider.RegionAwareSupport ?: return null
        for (region in provider.regions()) {
            if (rawPrefixLower == "${providerId.lowercase()}-$region" ||
                rawPrefixLower == "workbuddy-$region" ||
                rawPrefixLower == "codebuddy-$region"
            ) {
                return region
            }
        }
        return null
    }

    /**
     * 在指定供应商中选号；[region] 非空时只选属于该区域且处于可用状态的账号中余额最高者。
     *
     * 有并发闸门时优先选还有在途余量的账号（[ConcurrencyGate.hasCapacity]）：闸门按账号串行，
     * 若选号不感知在途，多个请求会全挤在优先级最高的那一个账号上排队，其它账号完全闲着。
     * 全部账号都满载时仍返回首选账号，由调用方决定是排队还是快速拒绝。
     */
    fun pickAccount(
        providerId: String,
        exclude: Set<String> = emptySet(),
        region: String? = null,
        /** 会话键（亲和命中时优先用上一轮答过它的账号）。 */
        sessionKey: String = "",
    ): ProviderAccount? {
        // 亲和优先：命中时直接复用该账号，但**仍然走完整过滤**——账号可能已失效/被禁用/在冷却，
        // 那时不能因为它「曾经答过」就把请求送去撞墙。
        if (sessionKey.isNotEmpty()) {
            val binding = sessionAffinity.lookup(sessionKey)
            if (binding != null && binding.providerId == providerId && binding.uid !in exclude) {
                val account = pool.account(providerId, binding.uid)
                if (account != null && isAccountUsable(providerId, binding.uid) && hasLoadCapacity(providerId, binding.uid)) {
                    return account
                }
            }
        }
        val candidate = pickAccountIgnoringLoad(providerId, exclude, region) ?: return null
        if (hasLoadCapacity(providerId, candidate.uid)) return candidate
        return pickAccountIgnoringLoad(providerId, exclude, region, requireIdle = true) ?: candidate
    }

    /** 账号当前是否可用（未禁用、未冷却）。亲和复用前的最后一道闸。 */
    private fun isAccountUsable(providerId: String, uid: String): Boolean =
        pool.statuses(providerId).firstOrNull { it.uid == uid }?.usable == true &&
            !pool.isCooling(providerId, uid)

    private fun hasLoadCapacity(providerId: String, uid: String): Boolean =
        concurrencyGate.hasCapacity("$providerId/$uid")

    /** [requireIdle] 为 true 时只在还有并发余量的账号中选号（用于满载时兜底找空闲账号）。 */
    private fun pickAccountIgnoringLoad(
        providerId: String,
        exclude: Set<String>,
        region: String?,
        requireIdle: Boolean = false,
    ): ProviderAccount? {
        val idleFilter: (String) -> Boolean = { uid -> !requireIdle || hasLoadCapacity(providerId, uid) }
        if (region == null) {
            if (!requireIdle) return pool.pickByStrategy(providerId, accountStrategy(), exclude)
            return pool.pickByStrategy(providerId, accountStrategy(), exclude, accountFilter = idleFilter)
        }
        val regionAware = registry.get(providerId) as? dev.aigw.core.provider.RegionAwareSupport
            ?: return pickAccountIgnoringLoad(providerId, exclude, null, requireIdle)
        // 一次取状态快照（单次加锁），避免对每个账号各加一次读锁
        val statusByUid = pool.statuses(providerId).associateBy { it.uid }
        val candidates = pool.accounts(providerId)
            .filter { account -> account.uid !in exclude }
            .filter { account -> statusByUid[account.uid]?.usable == true }
            .filter { account -> regionAware.regionOf(account) == region }
            .filter { account -> idleFilter(account.uid) }
            .map { account ->
                val status = statusByUid[account.uid]
                dev.aigw.core.failover.AccountCandidate(
                    uid = account.uid,
                    priority = status?.priority ?: 0,
                    credits = status?.credits ?: 0L,
                    creditsKnown = status?.creditsKnown ?: false,
                )
            }
        val ordered = dev.aigw.core.failover.orderAccounts(candidates, accountStrategy())
        val byUid = pool.accounts(providerId).associateBy { it.uid }
        return ordered.firstNotNullOfOrNull { byUid[it] }
    }

    /**
     * 从请求体构造规则上下文。
     *
     * 只在解析候选路由时算一次：规则只在一轮开始时决策，工具回调过程中不重新判定，
     * 否则同一轮会在中途换模型，上游前缀缓存整段作废。
     */
    private fun ruleContextOf(body: String): RuleContext {
        if (body.isEmpty()) return RuleContext(nowMillis = now())
        return RuleContext(
            promptTokens = RoutingGroupResolver.estimatePromptTokens(body),
            hasImage = RoutingGroupResolver.bodyHasImage(body),
            compactRequest = RoutingGroupResolver.isCompactRequest(body),
            folder = RoutingGroupResolver.detectFolder(body),
            nowMillis = now(),
        )
    }

    /**
     * 解析请求模型的所有候选路由（支持同款模型跨供应商故障转移 Failover）。
     *
     * 优先级：路由组（`group/<id>` 或裸组名）> 显式多供应商映射表 > 启发式同名/同款探测。
     * [body] 非空时用于评估组规则的上下文（token 估算、图片、压缩、工作目录）；
     * 为空则依赖请求体的规则条件一律不命中，只剩时段/星期类条件生效。
     */
    fun resolveCandidateRoutes(requested: String, body: String = ""): List<Route> {
        // 路由组优先：组是用户显式声明的意图，不应被启发式回退盖过
        val groupId = RoutingGroupSettings.groupIdOf(requested, routingGroups)
        if (groupId != null) {
            val group = routingGroups.find(groupId)
            if (group != null) {
                val ordered = RoutingGroupResolver.orderMembers(group, ruleContextOf(body))
                val routes = ordered.mapNotNull { member ->
                    if (registry.get(member.providerId) == null) return@mapNotNull null
                    if (!providerSettings(member.providerId).enabled) return@mapNotNull null
                    Route(member.providerId, member.model)
                }
                if (routes.isNotEmpty()) return routes
            }
        }

        val primary = resolveRoute(requested) ?: return emptyList()
        // 开关关闭时**只**用首选路由：不得跨供应商转移。
        // 此前只在下面「显式路由表」分支判了 enabled，启发式回退照跑，
        // 导致界面上关了故障转移、实际仍会自动切到别的供应商。
        if (!failoverSettings.enabled) return listOf(primary)
        val requestedModelKey = requested.trim().removePrefix("models/").trim()
        val configuredCandidates = failoverSettings.routes[requestedModelKey]
            ?: failoverSettings.routes[primary.model]

        if (!configuredCandidates.isNullOrEmpty()) {
            val list = ArrayList<Route>()
            // 先按 priority 降序，同优先级内按 weight 加权随机（见 weightedOrder）
            for (c in weightedOrder(configuredCandidates)) {
                if (registry.get(c.providerId) != null && providerSettings(c.providerId).enabled) {
                    list.add(Route(c.providerId, c.upstreamModel))
                }
            }
            if (list.isNotEmpty()) return list
        }

        // 回退逻辑：启发式寻找支持同款模型的供应商
        val candidates = ArrayList<Route>()
        candidates.add(primary)
        val seen = HashSet<String>()
        seen.add(primary.providerId)

        val baseModel = primary.model.substringAfterLast('/').trim()
        val normBase = normalizeModelKey(baseModel)

        for (provider in registry.all()) {
            if (provider.id in seen) continue
            if (!providerSettings(provider.id).enabled) continue
            // 备用供应商必须有可用账号
            if (pool.pick(provider.id) == null) continue

            val matchedModel = findMatchingModel(provider, baseModel, normBase)
            if (matchedModel != null) {
                candidates.add(Route(provider.id, matchedModel))
                seen.add(provider.id)
            }
        }
        return candidates
    }

    private fun normalizeModelKey(raw: String): String {
        return raw.lowercase()
            .replace("_", "-")
            .replace(" ", "-")
            .trim()
    }

    private fun findMatchingModel(provider: Provider, baseModel: String, normBase: String): String? {
        if (provider is dev.aigw.core.provider.custom.CustomProvider) {
            for (m in provider.savedModels()) {
                if (normalizeModelKey(m) == normBase || m.equals(baseModel, ignoreCase = true) || isEquivalentModel(normalizeModelKey(m), normBase)) {
                    return m
                }
            }
            return null
        }

        val catalog = runCatching { provider.listModels(pool.pick(provider.id)) }.getOrNull()
        if (catalog != null) {
            for (m in catalog.models) {
                val norm = normalizeModelKey(m.id)
                if (norm == normBase || m.id.equals(baseModel, ignoreCase = true) || isEquivalentModel(norm, normBase)) {
                    return m.id
                }
            }
        }
        return null
    }

    private fun isEquivalentModel(a: String, b: String): Boolean {
        if (a == b) return true
        // 剥离版本或性能修饰符对比：如 deepseek-v4-pro vs deepseek-v4-flash, gemini-3.8-flash vs gemini-3.8-flash-high
        val cleanA = a.removeSuffix("-high").removeSuffix("-low").removeSuffix("-preview")
        val cleanB = b.removeSuffix("-high").removeSuffix("-low").removeSuffix("-preview")
        return cleanA == cleanB
    }

    /**
     * 探测指定供应商模型的连通性与网络延迟（毫秒）。
     *
     * 发送极轻量的探针请求，耗时低于 5000ms 返回正整数，超时或连接失败返回 -1L。
     */
    fun probeModelLatency(providerId: String, modelId: String, region: String? = null): ProbeResult {
        val provider = registry.get(providerId)
            ?: return ProbeResult(-1L, "未知供应商 $providerId")
        val account = pickAccount(providerId, region = region)
            ?: return ProbeResult(-1L, "没有可用账号")
        val resolvedModel = provider.resolveModel(modelId)
        // 不指定 max_tokens：上游对 max_output_tokens 有下限（传 1 会被模型提供方
        // 以 11133 integer_below_min_value 拒绝），而探测只需要建连与首字节时间。
        val probeBody = JsonObject().apply {
            addProperty("model", resolvedModel)
            addProperty("stream", false)
            add("messages", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", "ping")
                })
            })
        }.toString()

        val start = System.currentTimeMillis()
        val call = try {
            provider.openChat(account, probeBody)
        } catch (e: Exception) {
            val msg = e.message ?: "连接失败"
            logWarn("探测 $providerId/$resolvedModel 失败：$msg")
            return ProbeResult(-1L, msg)
        }

        try {
            if (call.status in 200..299 && call.failure == null) {
                return ProbeResult((System.currentTimeMillis() - start).coerceAtLeast(1L), "")
            }
            // 用上游统一的错误分类文案：如 Trae 端点级拒绝要告诉用户「不是账号/限流问题」，
            // 而不是把原始 JSON 报文当提示弹出去
            val classified = if (call.status >= 400) provider.classify(call.status, call.errorBody) else null
            val reason = call.failure?.message
                ?: classified?.message?.takeIf { it.isNotBlank() }
                ?: call.errorBody.ifEmpty { "HTTP ${call.status}" }
            logWarn("探测 $providerId/$resolvedModel 失败（HTTP ${call.status}）：${reason.take(300)}")
            return ProbeResult(-1L, "HTTP ${call.status}：${reason.take(300)}")
        } finally {
            call.close()
        }
    }

    private fun normalizeProviderPrefix(prefix: String): String? {
        val existing = registry.get(prefix)
        if (existing != null) return existing.id
        val lower = prefix.lowercase()
        return when {
            lower in listOf("antigravity", "google", "gemini", "agy", "alphabet") -> "antigravity"
            lower in listOf("codebuddy", "workbuddy", "tencent", "wb") -> "codebuddy"
            lower.startsWith("codebuddy-") || lower.startsWith("workbuddy-") -> "codebuddy"
            lower in listOf("trae", "bytedance", "doubao", "solo") -> "trae"
            // 区域型前缀：trae-cn / trae-global（少了这条，`trae-cn/模型名` 会整个
            // 当成模型名发给上游，Trae 直接以 4001「param is invalid」拒绝）
            lower.startsWith("trae-") -> "trae"
            lower in listOf("loomy", "iflytek", "spark", "xf") -> "loomy"
            else -> if (lower.startsWith("custom:")) lower else null
        }
    }

    private fun inferProviderByModel(model: String): String? {
        val lower = model.lowercase()
        return when {
            lower.startsWith("gemini") || lower.startsWith("antigravity") -> "antigravity"
            lower.startsWith("claude") && (lower.contains("thinking") || lower.contains("4-6") || lower.contains("sonnet") || lower.contains("opus")) -> "antigravity"
            lower.startsWith("doubao") || lower.startsWith("seed-") -> "trae"
            lower.startsWith("spark") || lower.contains("星火") -> "loomy"
            lower.startsWith("deepseek") || lower.startsWith("kimi") || lower.startsWith("minimax") || lower.startsWith("glm") || lower.startsWith("qwen") -> {
                // 只认已启用且有账号的供应商，避免推导到一个被用户关掉的供应商
                listOf("codebuddy", "trae").firstOrNull { providerSettings(it).enabled && pool.size(it) > 0 }
            }
            else -> null
        }
    }

    // ------------------------------------------------------------------ 数据管理

    /** 存储占用明细。 */
    fun storageReport(): StorageReport = StorageAudit.audit(store, storageDirs.groups())

    /**
     * 清理缓存类数据（更新包、崩溃日志、完整原文溢出），保留调用记录与用量。
     *
     * 一次性回收「不影响网关工作」的那部分占用：记录列表、额度台账与账号不受影响。
     * 真正想连记录一起清，走各自单独的清空入口。
     *
     * @return 释放的字节数与删掉的文件数。
     */
    fun clearCaches(): Pair<Long, Long> {
        var bytes = 0L
        var files = 0L
        for (group in storageDirs.groups()) {
            if (!group.clearable) continue
            val (freed, removed) = deleteDirectoryContents(group.dir)
            bytes += freed
            files += removed
        }
        // 溢出原文是占用大头，且删掉只影响「详情页看全文」，一并清掉。
        val (spillFiles, spillBytes) = callLogStore.clearFullText()
        bytes += spillBytes
        files += spillFiles.toLong()
        if (files > 0) {
            log("已清理缓存：${StorageAudit.formatSize(bytes)}（$files 个文件）")
        }
        return bytes to files
    }

    /** 递归删除目录内容但保留目录本身；返回（释放字节, 删除文件数）。 */
    private fun deleteDirectoryContents(dir: java.io.File): Pair<Long, Long> {
        if (!dir.isDirectory) return 0L to 0L
        var bytes = 0L
        var removed = 0L
        // 先收集再删：遍历中删除会让 walkTopDown 的惰性遍历漏掉部分条目。
        val targets = dir.walkTopDown().filter { it.isFile }.toList()
        for (file in targets) {
            val size = file.length()
            if (file.delete()) {
                bytes += size
                removed++
            }
        }
        // 顺手清掉删空的子目录，避免留下一堆空文件夹
        dir.walkBottomUp().filter { it != dir && it.isDirectory && it.list()?.isEmpty() == true }
            .forEach { it.delete() }
        return bytes to removed
    }

    /** 清理早于「保留天数」的记录；返回删除条数。 */
    fun purgeExpiredRecords(): Int {
        val cutoff = nowMillis() - settings.logRetentionDays.toLong() * DAY_MILLIS
        val removed = callLogStore.purgeOlderThan(cutoff)
        if (removed > 0) log("按保留 ${settings.logRetentionDays} 天清理了 $removed 条过期调用记录")
        return removed
    }

    /** 服务运行时调一次：跨天则按保留天数自动清理，保证长时间挂机不会无限增重。 */
    fun autoPurgeIfDue() {
        val today = nowMillis() / DAY_MILLIS
        if (lastAutoPurgeDay == today) return
        lastAutoPurgeDay = today
        purgeExpiredRecords()
    }

    // ------------------------------------------------------------------ 日志

    internal fun log(text: String) {
        requestLog.info(text)
        onLog(text)
    }

    internal fun logWarn(text: String) {
        requestLog.warn(text)
        onLog(text)
    }

    internal fun logError(text: String) {
        requestLog.error(text)
        onLog(text)
    }

    /** 详细日志开关（全链路请求/转发/发送/返回原文）。 */
    fun verboseLogging(): Boolean = settings.verboseLogging

    /** 详细日志：分多段写入请求日志，避免单条过长被环形缓冲截断。 */
    internal fun logVerbose(tag: String, text: String) {
        if (!settings.verboseLogging) return
        val limit = VERBOSE_LINE_LIMIT
        var start = 0
        var part = 0
        while (start < text.length) {
            val end = minOf(start + limit, text.length)
            requestLog.info("[${tag}] ${if (part == 0) "" else "(续${part}) "}" + text.substring(start, end))
            start = end
            part++
        }
        if (text.isEmpty()) requestLog.info("[$tag] （空）")
    }

    private companion object {
        const val DAY_MILLIS = 24L * 3600 * 1000

        /** 详细日志单条上限：环形日志每条都全量展示，太长会淹没其它日志。 */
        const val VERBOSE_LINE_LIMIT = 1500

        /** 模型页（UI）整轮拉取的默认预算（秒）：目录带内嵌图标、可能上百 KB，给宽一点。 */
        const val MODELS_FETCH_TIMEOUT_SECONDS = 20L

        /**
         * `/v1/models` 整轮聚合的预算（秒）。
         *
         * 客户端等这个接口的超时普遍在 30s 以内，且它们只是拿个模型清单，少列几个模型远比
         * 一整轮超时、客户端拿到空响应好。5s 够正常供应商返回，卡住的直接跳过。
         */
        const val MODELS_HTTP_BUDGET_SECONDS = 5L

        /** `/v1/models` 快照有效期（毫秒）：客户端轮询模型列表时不必每次都打上游。 */
        const val MODELS_SNAPSHOT_TTL_MILLIS = 60_000L

        /**
         * 客户端连接的 socket 读超时（毫秒）。
         *
         * 原本传 0（永不超时），于是半开连接或卡住的客户端会永久占住一个请求线程；
         * 60s 足够任何正常客户端把请求体发完，也远大于流式空闲心跳间隔（15s）。
         */
        private const val SOCKET_READ_TIMEOUT_MS = 60_000

        /** 区域型供应商：等待各区域目录拉取的预算（单个请求自身的读超时另算）。 */
        private const val REGIONAL_FETCH_WAIT_MS = 16_000L

        const val CUSTOM_PREFIX = "custom:"

        /** 自动补刷额度的同账号最小间隔：对话连发时不打爆上游积分接口。 */
        private const val AUTO_CREDIT_REFRESH_MIN_INTERVAL_MS = 10_000L

        /**
         * 批量动作的默认并发度：6 个账号同时打上游，是「吞吐较 3 明显提升」又「不齐发触发风控」
         * 的折中。上游风控与账号稳定是第一优先级，故不再往上抬；爱快的人可用显式 parallelism
         * 提到 [MAX_BATCH_PARALLELISM]。
         */
        const val DEFAULT_BATCH_PARALLELISM = 6

        /**
         * 并发度上限：给「想更快」留出的天花板（默认仍保守取 [DEFAULT_BATCH_PARALLELISM]）。
         * 再大就和「一次打全部」没区别，只会放大风控。
         */
        private const val MAX_BATCH_PARALLELISM = 12

        /** Trae 登录回调用的本地端口（避开 Antigravity 的 51121）。 */
        const val TRAE_CALLBACK_PORT = 51120
        const val TRAE_CALLBACK_PATH = "/authorize"

        /** 小浣熊（商汤）登录回调用的本地端口。 */
        const val RACCOON_CALLBACK_PORT = 51122
        const val RACCOON_CALLBACK_PATH = "/callback"

        /** 登录回调监听的存活上限。 */
        const val CALLBACK_TIMEOUT_MS = 5L * 60 * 1000
    }
}

/** 登录回调结果页（在系统浏览器里展示）。 */
private fun resultPage(ok: Boolean, who: String, error: String): String {
    val title = if (ok) "登录成功" else "登录失败"
    val message = if (ok) "账号 $who 已添加，可以关闭本页并返回应用。" else error.ifEmpty { "请回到应用重试" }
    return """
        <!doctype html>
        <html lang="zh-CN"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>$title</title>
        <style>
          body{margin:0;height:100vh;display:flex;align-items:center;justify-content:center;
               font-family:system-ui,-apple-system,"PingFang SC",sans-serif;background:#f6f8fb;color:#1b1c1e}
          .card{max-width:22rem;padding:2rem;border-radius:1.75rem;background:#fff;text-align:center;
                box-shadow:0 8px 30px rgba(0,0,0,.06)}
          h1{font-size:1.25rem;margin:0 0 .75rem}
          p{font-size:.95rem;line-height:1.6;color:#5a5f66;margin:0}
        </style></head>
        <body><div class="card"><h1>$title</h1><p>$message</p></div></body></html>
    """.trimIndent()
}

/** 默认用网络接口枚举局域网地址；Android 侧注入系统实现更准。 */
object DefaultLanAddressProvider : LanAddressProvider {
    override fun lanAddresses(): List<String> = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { nic -> nic.inetAddresses.toList() }
            .filterIsInstance<java.net.Inet4Address>()
            .filter { !it.isLoopbackAddress }
            .map { it.hostAddress.orEmpty() }
            .filter { it.isNotEmpty() }
    } catch (_: Exception) {
        emptyList()
    }
}
