# AGENTS.md

AI 聚合网关：Android 上运行的本地 OpenAI 兼容网关（Kotlin / Compose / NanoHTTPD / Gradle）。

**先读 [ARCHITECTURE.md](ARCHITECTURE.md)**（架构地图 + 协议陷阱 + 改动守则）。本文只记 ARCHITECTURE 里没有、或与现状不一致、但会让 AI 直接做错的事。

## 构建与验证

Gradle wrapper **9.9.1**，JDK **17**（`/usr/lib/jvm/java-17-openjdk-arm64`），Android SDK 在 `~/android/sdk`（`local.properties` 写 `sdk.dir`，已 gitignore；`compileSdk 37` / 平台 `android-37.0` / `buildToolsVersion 36.0.0`）。

```sh
./gradlew :core:test                     # 核心协议/网关/路由单测（kotlin.test + JUnit Platform）
./gradlew :core:detekt                   # 静态检查，只扫 src/main/kotlin，失败门槛=Error
./gradlew :app:testReleaseUnitTest       # app 单测（唯一变体是 release，见下）
./gradlew :app:compileReleaseKotlin      # 只验证编译时先跑这个，比 assembleRelease 快得多
./gradlew :cli:installDist               # 产 cli/build/install/aigw/bin/aigw（CLI 联调用）
```

单测聚焦示例：`./gradlew :core:test --tests 'dev.aigw.core.provider.trae.*'`。

- **`:app` 只有 release 变体**，debug 被 `androidComponents.beforeVariants` 显式禁用，`ui-tooling` 也无。app 测试任务就是 `testReleaseUnitTest`（AGP 9 默认只给被测试的 build type 建任务）；写 `assembleDebug` / `testDebugUnitTest` 会 Task not found。
- **app 单测用 Robolectric**（`unitTests.isIncludeAndroidResources = true`），没有 emulator/instrumented 测试。
- ⚠️ **ARCHITECTURE.md 第 7 节第 5 条已过时**：它要求 `LD_PRELOAD=/opt/android-sdk/lib/libdelfix.so` 且 `aapt2/zipalign` 换 aarch64 静态版。当前 Ubuntu PRoot 镜像里 `/opt/android-sdk` 根本不存在，也不需要 libdelfix；只需给 `~/.gradle/gradle.properties` 设 `android.aapt2FromMavenOverride=/root/android/sdk/build-tools/35.0.0/aapt2`（已设好）。别按那条去搞 libdelfix。
- **本机打不了 release 包**：缺 `keystore.properties`，发版包统一由 GitHub Actions 云端构建。`keystore.properties` 缺失时 release 构建直接失败是期望行为，别去「修」它。
- detekt 配置 `config/detekt/detekt.yml` **刻意只开少量规则**（LongMethod 520 行、CyclomaticComplexMethod 130 等），注释密度高、MagicNumber/TooManyFunctions 已关。别为过检加 `@Suppress`，也别收紧阈值。

## 发版流程

1. 版本纪律（交付前）：`app/build.gradle.kts` 里 `versionCode + 1`、`versionName` patch + 1。
2. 推 main 后手动触发 `build-release.yml`（`workflow_dispatch`，只出 artifact 不建 Release）：CI 依次跑 `:core:detekt` → `:core:test :app:testReleaseUnitTest` → `:app:assembleRelease`，产物名 `ai-gateway-<versionName>-release.apk`。正式发版用 `android-release.yml`（建 Release + tag）。
3. 拿到包用 `aapt2 dump badging <apk>` 核对 `versionCode` / `versionName` 再交付。

## 模块边界

- `:core` 纯 JVM，**不得引入 Android 依赖**（仅 HttpURLConnection + 纯 Java 库），这样既能本地 JVM 单测又能原样打进 app。依赖只有 gson + nanohttpd。
- `:cli` 纯 JVM，依赖 `:core`，可执行名 `aigw`。
- `:app` Compose UI / 前景服务保活 / 加密存储 / 磁贴；依赖 `:core`。
- `:crashlab` 仅当目录存在时才纳入构建（已 gitignore），别人克隆后没有它。
- 新增供应商三步：core 实现 `Provider` → `ProviderBootstrap` 登记 → app 实现 `ProviderUi` 并登记到 `ProviderUiRegistry`。供应商协议都在 `core/.../provider/<id>/`。

## 交付与代码约束

- 协议相关改动必须**先加失败用例再修**（复现→修→锁住），`:core:test` 全绿才能出包。
- 参考了外部项目的协议细节/动效参数：代码注释写明来源，并在 `THIRD-PARTY-NOTICES.md` 汇总（项目/作者/地址/许可证/借鉴内容）；提交信息正文标注「借鉴自 …」。无许可证项目只参考行为不复制代码。
