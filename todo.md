# TODO

## 已完成

- [x] **堵住 `phone_sh` 命令拦截绕过并修正 Root 提示词与规则校验**
  - 将 `phone_sh` (`cmd`) 纳入 `js/packages/plugin-guard/index.js` 的 `DEVICE_SHELL_TOOLS`，受内置 hardline 与自定义命令规则约束；同步补充 `js/test/guard-ask.test.mjs` 测试。
  - 根据 `DSH_ENGINE_IDENTITY === 'root'` 动态调整 `systemPromptSection` 的 Root 描述，去掉自相矛盾的 `"there is no root"` 与 `RootTools.kt` 的 `"No app allowlist."` 描述；同步补充 `js/test/prompt.test.mjs` 测试。
  - 将 `phone_sh` 加入 `RuleValidation.kt` 的 `ENGINE_ONLY_STEP_TOOLS`，禁止其作为固定步骤直接写入自动化规则；同步更新 `RuleValidationTest.kt`。
  - 在 WSL 中重编 `engine.zip` 并更新 `app/src/main/assets/{engine.zip,engine.sha256,engine-version.txt}`（SHA-256 与构建阶段测试均已验证）。

- [x] **修复 Root 与引擎服务生命周期缺陷**
  - `RootGrant.check()`：在未写入 `disabled_by_user` 时按 `enabled` 默认关闭处理，避免未启用 Root 的用户每次切回前台都静默触发 `su` 探测。
  - `EngineStateOwnership`：增加 `DELETE_SELF | MOVE_SELF` 监听并在目录删除/移动时注销释放 `FileObserver`。
  - `EngineService.start()`：以 `AtomicBoolean.compareAndSet` 替代包住整段 `runBlocking` 启动流程的 `synchronized(this)`，避免堵死 Binder 线程与同锁调用。
  - `NativeRoot.kt`：删除已弃用且无调用方的 FUSE 挂载死代码（`target`、`helper`、`mountedSource`、`restore`、`disconnect`）。

- [x] **加固配置与规则持久化容错**
  - `CommandPolicyRepository`：`DataStoreFactory.create` 增加 `ReplaceFileCorruptionHandler { CommandPolicy() }`，序列化器开启 `ignoreUnknownKeys = true`，并在 `CommandPolicyRepositoryTest` 新增损坏恢复与未知字段兼容用例。
  - `SessionStore`：对 `rules.get(ruleId)` 返回的 `specJson` 解码补齐 `runCatching { ... }.getOrNull()` 防护。

- [x] **补齐 CI、归拢依赖与清理告警/跨平台测试缺陷**
  - `.github/workflows/regression.yml`：启用 Node 24 并运行 10 套独立 JS 引擎单测；将 `:app:testDebugUnitTest` 从 7 个过滤项扩展为全量单测。
  - `gradle/libs.versions.toml` & `app/build.gradle.kts`：将 `libsu-service` 与 `okhttp` 纳入版本目录管理。
  - 移除 `AndroidManifest.xml` 中冗余的 `android:extractNativeLibs="true"`（已确认 Merged Manifest 仍由 `useLegacyPackaging = true` 正确注入）。
  - 清零 `:app:compileDebugKotlin` 与 `:app:processDebugMainManifest` 的全部编译/Lint 告警（含 Kotlin 2.5 `KTLC-288`、`rememberTransformableState` 4 参新重载、`isChecked` API 36 兼容及冗余空安全操作符）。
  - 修复 `ShellFiles.kt` 与 `ShellFilesTest.kt` 在 Windows 下的路径分隔符硬编码问题（防止 `move` 校验失效触发无限递归 `copyRecursively`），以及 `ExtensionsStoreTest.kt` 中 `SharedFlow` 订阅竞态死锁。
  - 清理本地残留的 `native-probe/` 目录与旧版 `jackwener` Hilt 增量构建缓存。

- [x] **完善 Root 按会话工作区与细节打磨**
  - Room 升级至 v6（`SessionEntity.workspace` + `M_5_6` 迁移），冻结 v5 schema 并在 `MigrationTest` 补齐 v5→v6 迁移验证。
  - 新增 `SessionWorkspaces` 及 `SessionWorkspaceTest`，在 `SessionStore`、`RootTools`（`phone_workspace`）与 `HomeScreen` 的 `LocalLinkBase` 全面接入按会话绑定工作目录，并修复取消默认项目后旧会话卡在旧目录的问题。
  - `Composer` 的 `+`/`/` 菜单在开启 Root 时新增「工作项目」切换弹窗（支持应用私有目录与已添加项目即时切换）。
  - `NativeRootActivity` 复用 `NativeRoot.projects`/`saveProjects` 与 `RootConnection` 执行 `canonical()` 避免重复冷起 `su`，修正过时文案并补充 `uid 0` 扩展安全提示。
  - 修复 `PrivilegedScreen` 副屏已销毁时 `getDisplay(display)` 的空指针风险，为 `AppDirectoryPicker` 添加 `LruCache` 应用图标缓存。
- [x] **细化 Root 模式提示词分工并重编引擎**
  - 细化 Root 模式下 `bash` 与 `phone_sh` 的系统提示词分工并重编 `engine.zip`（`0.2.2-rc.5-abc7fb242ea`）。

- [x] **确认精选源与清理废弃 FUSE 挂载产物**
  - 确认 `MarketIndex.CURATED_URL` 与 `js/packages/plugin-extensions/boot.js` 继续复用上游 `jackwener/DSH-Android` 精选插件市场索引。
  - 删除无生产调用方的废弃 FUSE 挂载产物 `app/src/main/jniLibs/arm64-v8a/libdshworkspace.so`、`tools/root-workspace.c`，并清理 `PhoneBackendTest` 中的 `mountOnly` 测试及文档过时引用。

- [x] **打磨设置与 Root 页 UI 顺序**
  - 「手机权限」页（`SettingsScreen.PhoneSection`）：将 `BackgroundScreenCard` 提至 `PhoneAccessCard` 之下，并过滤掉与顶部重复的 `accessibility` 系统权限行。
  - 设置一级菜单（`SettingsIndex`）：将 10 行大卡按账号与模型 / 助手配置 / 权限与安全 / 用量与系统拆分为 4 张逻辑卡片。
  - 「命令规则」页（`CommandRulesSection`）：将命令规则测试框 `RulePreview` 移到 14 条内置规则之前。
  - 「Root 与项目」页（`NativeRootActivity`）：在已开启 Root 授权时将「工作项目」区块提至「Root 操作」状态卡之前。

- [x] **完整版自动化任务升级与缺陷修复**
  - **Bug 修复**：修复 `RuleMonitorService` 无定位权限时不限 SSID Wi-Fi 连接不触发（新增 `wifiConnected` 状态追踪）；支持 `RuleMonitorService` 按当前启用规则所需广播掩码动态注册/注销；新增系统时间/时区变更广播监听（`TIME_SET` / `TIMEZONE_CHANGED`）重排闹钟；单次定时任务（`onceAtEpochMs`）触发或同步发现过期后自动关闭；删除规则时同步清理 `rule_runs` 与防抖状态；`editAllowedTools`/`editSpec` 后及时 `sync()`；Play Services 地理围栏改用顺序挂起避免竞态。
  - **执行与配置能力扩展**：`RuleSpec` 向后兼容新增 `cooldownSeconds`、`notifyOnSuccess`、`modelProvider`/`modelId`/`modelEffort`、`workspace`，`Trigger` 新增 `Trigger.Manual`（手动触发）；`SessionStore` 在自动会话创建、失败、降级、停止、完成时真实回写 `rule_runs.outcome` 并应用规则级模型/工作目录/静默配置；`RuleTools.rule_delete` 补齐 `unattended` 与存在性校验。
  - **UI 与测试补全**：`AutomationScreen` / `RuleDetailScreen` 新增 5 个快捷模板、缺失权限高亮标签与一键跳转、下次预计触发时间、手动一键运行、「立即运行」/「快速编辑」弹窗（改名称/时间/关键词/Prompt/冷却/成功通知/模型/工作项目）/「对话修改」及 5 种运行态映射；新建 `RuleMatcher.kt` 与 `RuleMatcherTest.kt` 并扩充 `RuleValidationTest.kt`。

- [x] **自动化支持多触发器（OR）与扩展状态条件（AND）**
  - `RuleSpec` 新增 `extraTriggers`（最多共 8 个触发器，任一命中即触发，独立管理多定时/多围栏 `triggerIndex` 槽位）；`Trigger.Notification` 新增 `excludeKeyword` 排除词。
  - `Condition` 新增 `wifi`、`screen`（`on`/`off`/`unlocked`/`locked`）、`bluetooth` 持续状态条件，接入 `TriggerHub.collectDeviceState()` 懒采集系统状态。
  - 列表/详情 UI 展示多触发标签、排除词与新条件，并同步更新 `RuleTools.RULE_DOC`、三语资源与单测。

- [x] **独立全屏可视化规则编辑器（`RuleEditorScreen`）**
  - 新增 `RuleEditorRoute` 与 `RuleEditorScreen.kt`，支持从零手动创建、详情页进入全屏编辑以及从 5 个结构化模板直接载入编辑器。
  - 支持可视化逐条添加/修改/删除多触发器（OR，含星期胶囊点选）与状态条件（AND）、直接编辑智能体 Prompt/工具权限/专用模型/Root 工作项目、设置防抖冷却与成功通知开关。
  - 更新 `BackNavigationTest` 覆盖新编辑页返回栈路径。

- [x] **规则引擎全面补全与多步固定动作流水线**
  - 新增 7 种触发器（`call` 来电响铃/接听/挂断/未接、`sms` 收到短信、`app_closed` 退出应用、`battery_high` 高电量、`network` 网络切换、`airplane_mode` 飞行模式、`boot` 开机完成）与 5 种状态条件（`in_call`、`foreground_app`、`network`、`sound_mode`、`headset`），补齐 `READ_PHONE_STATE`/`RECEIVE_SMS` 权限声明与 `PermissionCatalog` 映射。
  - `RuleEditorScreen` 固定动作升级为可增删改顺序的多步流水线（支持 10 种免 token 本地工具：`sound_mode`、`volume_set`、`dnd_set`、`brightness_set`、`flashlight`、`wifi_toggle`、`bluetooth_toggle`、`mobile_data_toggle`、`media_control`、`app_launch`），并修正模板里错误的 `read_notifications` 工具名为 `notification_list`。

- [x] **三星 Routines 式「三段式」自动化与 0 Token 本地步骤引擎**
  - **三段式机制（开始 → 执行 → 结束时中止并还原）**：`RuleSpec` 新增向后兼容的 `revertOnEnd` 与 `endSteps`，`Trigger.Time` 新增可选结束时间 `endAt`（含跨午夜星期计算与独立 End Alarm）。`TriggerHub` 通过 `RoutineStateStore` 首次写入快照捕获原设置（音量整数级数/铃声模式/勿扰/亮度/手电/网络开关/系统开关），当配对结束事件（接听或挂断来电、退出应用、断开 Wi‑Fi/蓝牙/耳机/充电、结束闹钟等）到达时毫秒级取消 `wait` 协程、还原原设置并运行 `endSteps`。
  - **内置 0 Token 控制与反馈步骤（`RoutineSteps.kt`）**：新增 `wait`、`notify`、`speak`（TTS 播报）、`vibrate`（震动，Manifest 已声明 `VIBRATE`）、`state_save`/`state_restore`、`cancel_rule`、`rule_toggle`、`stop_if`、`system_toggle`（`auto_rotate`/`screen_timeout`/`dark_mode`/`power_save`/`nfc`）；增强 `volume_set` 支持相对增减 `delta`；支持 `{{event.number|sender|text|app|summary}}` / `{{time}}` / `{{battery}}` / `{{rule.name}}` 文本占位符。
  - **编辑器、模板与单测**：`RuleEditorScreen` 新增「当日常程序结束时」卡片、步骤上下排序按钮、全部 24 种动作弹窗与「来电铃声渐强（接听即还原）」等 6 套模板；新增 `RoutineStepsTest.kt` 并扩充 `RuleValidationTest`、`RuleMatcherTest`。

- [x] **自动化列表排序、置顶与删除后安全回收 ID**
  - **排序与置顶（`RuleSorting.kt` / `AutomationScreen.kt`）**：`RuleSpec` 新增向后兼容的 `pinned` 与 `sortOrder`；列表支持「默认（置顶→启用/手动→已停用沉底分隔）/ 手动调序（↑↓保存顺序）/ 最近触发 / 名称」4 种模式并记住偏好；列表与详情页均支持置顶且去掉 `#id` 主键外露。
  - **删除彻底清理并复用最小空闲 ID（`TriggerHub.kt` / `Database.kt`）**：删除规则时同步清除关联 `auto_<id>_*` 会话与事件、`rule_runs` 与取消闹钟/围栏；新建规则在并发互斥锁下结合 `rules`、`rule_runs` 与 `sessions.ruleId` 分配最小未使用正整数 ID，既防止跨规则串权又避免 ID 不断虚增。
  - **单测**：新增 `RuleSortingTest.kt`。

- [x] **准备并发布 DSH 安卓 0.5.7（`versionCode: 107`）**
  - 更新 `client.json`（`0.5.7` / `107`）、`README.md` 与 `docs/release-notes-0.5.7.md`，走 GitHub Actions `workflow_dispatch` 签发正式版并同步 `update/latest.json`。

- [x] **常驻通知治理、长按快捷方式/桌面固定与编辑器可视化选择器**
  - **常驻通知治理**：`Trigger.Call` 从 `RuleMonitorService` 迁移至静态清单接收器 `CallReceiver`（`android.intent.action.PHONE_STATE`），仅开来电/短信/定时/应用/通知/开机规则不再挂出后台监听常驻通知；`EngineService`、`FloatingBallService`、`RuleMonitorService` 统一隐藏时间戳、设最低优先级并附带「隐藏提示」直达系统对应通知渠道设置（`Notifications.openChannelSettings`），「设置 → 手机权限」新增「隐藏后台常驻通知」入口。
  - **长按快捷入口与规则钉选桌面**：`shortcuts.xml` 从 1 项扩展至 3 项（「开始对话」「语音提问」「自动化任务」）；`AppShortcuts` 基于 `ShortcutManagerCompat` 动态同步最多 2 条置顶/手动规则并在 `RuleDetailScreen` 提供「添加到桌面」固定快捷方式；`ShortcutRunActivity` 校验每机随机令牌后静默触发并弹 Toast。
  - **编辑器可视化选择器（`AutomationPickers.kt` / `RuleEditorScreen.kt`）**：为应用选择、通知、前台应用与启动应用补充带图标与搜索的已安装应用弹窗，并为 Wi‑Fi、蓝牙、地理围栏补充一键填入当前连接、已配对设备与当前位置按钮。
  - **单测**：更新 `RuleMatcherTest.kt` 并新增 `AppShortcutsAndNotificationsTest.kt`。

- [x] **输入框「拍照（/camera）」附件与 EXIF 方向摆正（`Composer.kt`）**
  - 在 `+` / `/` 菜单加入「拍照」（`dsw_camera_outline.xml`）并支持直接输入 `/camera` 拉起系统相机；使用 `rememberSaveable` 保存缓存照片路径，不依赖相机返回值 `ok` 而是以实际文件落盘为准并及时清理缓存，避免 OEM 相机误报取消导致丢图。
  - 在 `loadImage` 解码后读取 `ExifInterface` 旋转与镜像标记并统一摆正输出，补齐 `ComposerPhotoOrientationTest.kt`。

- [x] **全面移植上游 `jackwener/DSH-Android` 新特性（不含重复的 `#79` 引擎核升级）并重编 `engine.zip`**
  - **`#90` / `#95` / `#91`（输入框、扩展兼容提示与 Token 用量估算）**：`Primitives.kt` 的 `DInput` 改为受控状态同步以修复硬件键盘方向键，补 `TextSyncTest.kt`；插件市场与详情展示 `webOnly` 仅网页端提示（`KNOWN_WEB_ONLY`）；新增 `ModelPrice.kt`、`SessionUsage.kt`、`UsageSheet.kt`、`SessionUsageTest.kt`，在模型设置与 `+`/`/`「用量」中统计并按模型单价估算会话与子代理开销。
  - **`#93`（规则防抖冷静期、每日上限与多事件合并）**：新增 `RuleGate.kt` / `RuleGateTest.kt`，为自动化规则补齐 `debounceSeconds`、时间窗口合并与 `dailyLimit`，并将定时周期下限放宽至 `MIN_EVERY_MINUTES = 1`，接入 `TriggerHub`、`RuleEditorScreen` 与详情页。
  - **`#15` / `#2`（思考过程按需翻译与消息编辑/重试/分叉）**：JS `plugin-guard` 新增 `translate.js`（Bing/Google 双通道）与 `session-fork.js`，客户端新增 `ReasoningTranslator.kt`、`Forks.kt` 并升级 Room DB v7（`forkOf`、`forkKind`、`M_6_7`），支持历史消息长按编辑、重试、任意轮次分叉及来源谱系跳转。
  - **`#76` / `#92` / `#79`（内联 `/` 命令、工作目录与 UI 稳定化融合）**：将 `/` 改为输入框上方内联实时过滤列表，消息流新增状态行 `RunPhase`、跟随底部滚动修复与 `SaveableStateHolder`、超长用户消息默认折叠（`USER_FOLD_LINES = 5`）、`DDialog` 滚动支持；新增 `WorkspaceProvider` 对系统文件管理器暴露 `"DSH"` 根，同时融合非 Root 共享存储目录（`/sdcard` / SD 卡）选择（`Workspace.kt` / `WorkdirAccess.kt`）与原有 Root `NativeRoot`/`SessionWorkspaces`（无锁切换互不冲突），并过滤 `web/deepseek-search-llm-request`。
  - **`#51`（SSH 远程控制电脑端 dsh）**：新增 `SdkEngine.kt` 与 `core/remote/*`（Apache MINA SSHD 2.20.1 + `eddsa 0.3.0`，主机密钥 TOFU、`RemoteService`、`RemoteEngine` 断线续传、`RemoteUi.kt`、`WorkspaceUi.kt`），升级 Room DB v8（`SessionEntity.hostId`、`M_7_8`）并冻结 v7 schema；对远程会话隔离本机设备能力、文件附件、Root/本地工作目录与分叉操作。
  - **重编内置引擎包**：在 WSL (`Ubuntu-26.04`, Node `v24.14.1`) 执行 `js/build-engine.sh` 并同步至 `app/src/main/assets/{engine.zip,engine.sha256,engine-version.txt}`（版本 `0.2.2-rc.5-abf6c3705c3`，SHA-256 `d55188c3e85f4fbec01eb91f9633ae3683f0963e32b8000b4af1d8a0b5b45e3c`）；Windows 6 套 JS 单测（119 项）与 WSL stage 5 套 JS 引擎测试（39 项，含 `working-directory-engine.test.mjs`）全部通过。

## 待办 / 需确认项

- [ ] **R8 混淆与资源裁剪真机验证**（`app/build.gradle.kts` 当前保持 `isMinifyEnabled = false` / `isShrinkResources = false`；开启前需在真机上完整验证 JNI、Shizuku、RootService 反射与序列化流程）。
