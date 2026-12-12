package dev.aigw.core.provider.loomy

/**
 * Loomy 上游接口常量。
 *
 * 来源：Loomy 桌面端 0.9.38（Electron 打包产物）的 `resources/.env.prod` 与
 * `electron/` 主进程源码。桌面端把该配置加密成 `LOOMYENC1:` 密文分发，
 * 解密口令随客户端一起下发——本质是混淆而非密钥保密，这里如实照搬即可。
 */
object LoomyConstants {

    /** 讯飞账号服务（登录/用户信息）。请求需要 HMAC-SHA1 签名。 */
    const val ACCOUNT_BASE = "https://account.xfinfr.com"

    /** 积分与 iModel（OpenAI 兼容对话）服务。请求带 `token` 头即可。 */
    const val API_BASE = "https://loomyad.xunfei.cn"

    /** 客户端标识，随每个请求的 base 字段上报。 */
    const val APP_ID = "GM3LOOMY"

    /** 签名用的 AccessKey，随客户端分发。 */
    const val ACCESS_KEY_ID = "2thryby66wxi53sk"

    /** 签名用的 AccessKeySecret，随客户端分发。 */
    const val ACCESS_KEY_SECRET = "zsak6eadrbawz683wf5r3m2snrwj868r"

    /** 上报的客户端版本；上游对未知版本较宽容，但仍按官方客户端的形态发。 */
    const val CLIENT_VERSION = "0.9.38"

    // ------------------------------------------------------------------ 账号

    const val PATH_SEND_SMS_CODE = "/login/phone/sendMsgCode"
    const val PATH_LOGIN_BY_SMS = "/login/phone/checkCode"
    const val PATH_USER_INFO = "/userinfo/query/baseInfo"

    // ------------------------------------------------------------------ 积分与模型

    const val PATH_MODELS = "/api/v1/models"
    const val PATH_CHAT_COMPLETIONS = "/api/v1/chat/completions"
    const val PATH_POINTS_RECORDS = "/api/v1/points/records"
    const val PATH_POINTS_ACTIVATION = "/api/v1/points/activation"
    const val PATH_REDEMPTION_REDEEM = "/api/v1/points/redemption-codes/redeem"

    /** 团队积分余额（账号加入团队时，消耗走的是这里）。 */
    const val PATH_TEAM_POINTS_BALANCE = "/api/v1/team-points/balance"

    /** 新手任务：列表与完成。 */
    const val PATH_ONBOARDING_TASKS = "/api/v1/onboarding/tasks"
    const val PATH_ONBOARDING_COMPLETE = "/api/v1/onboarding/tasks/complete"

    // ------------------------------------------------------------------ 协议常量

    /** 上游业务成功码。 */
    const val CODE_OK = "000000"

    /** session 失效（账号服务）。 */
    const val CODE_SESSION_INVALID = "020002"

    /** token 缺失或失效（积分/模型服务）。 */
    const val CODE_TOKEN_INVALID = "100002"

    /**
     * 默认国家码（中国大陆）。
     *
     * 讯飞按国家码路由短信通道：只发 `phone` 不带对的国家码，非大陆号码收不到验证码。
     */
    const val DEFAULT_CCODE = "86"

    /** 短信验证码有效期（秒），与官方客户端一致。 */
    const val SMS_CODE_EXPIRE_SECONDS = 300

    /** 登录 session 有效期（秒）：14 天。 */
    const val SESSION_EXPIRE_SECONDS = 14 * 24 * 3600

    /** 模型服务对缺 `traceparent` 的请求会挂到超时，所以每个请求都要带。 */
    const val TRACEPARENT_HEADER = "traceparent"

    /** 版本头，官方客户端用 `loomy-version`。
     *  0.9 客户端的版本头；Loomy 2.0 客户端改由 `X-Loomy-Client` 等身份头表明自身，
     *  对话请求不再发这个头（实测对齐 2.0 的实现不发）。积分/模型等接口仍按存在性校验，保留。 */
    const val VERSION_HEADER = "loomy-version"

    /** Loomy 2.0 客户端身份头：固定契约，上游请求指纹按它判定（2026-12-03 Loomy 2.0 上线后，
     *  不带身份头的 chat 请求不再得到回复）。值与官方 2.0 客户端 `loomy-desktop/2.0.0` 一致。 */
    const val CLIENT_ID_HEADER = "X-Loomy-Client"
    const val CLIENT_ID_VALUE = "loomy-desktop/2.0.0"

    /** Loomy 2.0 的对话内核标识（官方默认内核 `pi/1.4.0`），仅对话请求携带。 */
    const val KERNEL_HEADER = "X-Loomy-Kernel"
    const val KERNEL_VALUE = "pi/1.4.0"

    /** 安装实例设备 id（官方客户端每个安装固定一个，`desktop-<uuid>`）。按账号从 userid 派生，
     *  保证同一账号每次请求看起来是同一台安装。 */
    const val DEVICE_ID_HEADER = "X-Loomy-Device-ID"

    /** 轮次 id，官方 2.0 客户端与 MsgId 同值。 */
    const val TURN_ID_HEADER = "turnid"

    /** 请求体 Content-Type 必须带 charset=utf-8：上游对无 charset 的 body 按 GBK 解码，中文会乱码。 */
    const val JSON_CHARSET_CONTENT_TYPE = "application/json;charset=utf-8"

    /** session 认证头（非标准，官方客户端用裸 `token`）。
     *  注意：只有积分/模型类接口用它；对话接口要 `Authorization: Bearer`（已实测）。 */
    const val TOKEN_HEADER = "token"

    /** 调用来源：`user` = 用户主动发起，`system` = 后台子调用。 */
    const val INVOKE_ORIGIN_HEADER = "invokeorigin"

    /** 会话 id（`chat-<uuid>`），官方客户端每个对话一个。 */
    const val CHAT_ID_HEADER = "chatid"

    /** 消息 id（`msg-<uuid>`），官方客户端每条消息一个。 */
    const val MESSAGE_ID_HEADER = "msgid"
}
