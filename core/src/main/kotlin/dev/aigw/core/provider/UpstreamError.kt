package dev.aigw.core.provider

/** 统一的上游错误分类，决定重试策略、换号/切换供应商与硬禁用。 */
enum class ErrorKind {
    /** 额度/积分耗尽：换号或切换供应商。 */
    QUOTA,

    /** 限流（429 等）：可退避重试，不累计错误次数。 */
    SOFT_RATE,

    /** 凭证失效：硬禁用，必须重新登录。 */
    SESSION_DEAD,

    /** 路由不存在：换号或切换供应商。 */
    NOT_FOUND,

    /** 客户端问题（模型名/参数不对）：不该连累账号。 */
    CLIENT,

    /** 上游 5xx。 */
    SERVER,

    /** 网络层失败（连不上、超时）。 */
    NETWORK,

    /**
     * 该 (供应商, 模型) 级别暂时不可用（如 CodeBuddy 429/`6004`「该模型已超限」、
     * Trae `1005` 套餐权益拒绝）。换账号无用（所有账号撞同一道墙），
     * 所以不计账号健康、不计熔断，只对该模型做一段冷却。
     */
    MODEL_LIMIT,

    /**
     * 上游对该客户端形态 / 端点的端点级拒绝（如 Trae `llm_utils_chat` 403 `access_rejected`）。
     * 不是账号问题、不是限流，换号换设备重登刷新 token 都无效：网关不得冷却账号、
     * 不得换号重试、不得刷 token，应快速失败并如实告诉用户。
     */
    ENDPOINT_REJECTED,
}

/** 一次上游错误的分类结果；[message] 必须是能直接给用户看的人话。 */
data class UpstreamError(
    val kind: ErrorKind,
    val message: String,
    val code: Long = 0,
)
