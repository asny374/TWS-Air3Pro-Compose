# Changelog

All notable changes to **TWS-Air3Pro-Compose** are documented in this file.

## [v1.1.8] - 2027-01-01 (`versionCode = 11`)

### Changed & Optimized
- **小部件按到期时间调度（修复 60 秒档错位）**：`BackgroundPowerPolicy`、`GaiaClient` 与 `TwsWidget` 改用按到期时间调度（`max(lastRxAt, lastWidgetPollAt) + 当前档位周期`），周期触发若因回包 RTT 或刚收到独立实时帧被跳过，按剩余时间（下限 `250ms`）补一次精确调度，消除 60 秒档实际约 120 秒才查一次的偏差，同时保持 120s/180s 档行为及息屏/断连/无小部件零轮询。
- **剩余时长预测改近期加权 + 抗异常**：`UsageTracker.computeRatePerHour` 改为 21 天半衰期指数衰减加权（进行中会话权重 `1.0`），并在有效会话 ≥4 次时按 1.8× 中位数口径剔除极端高耗电异常（剔除后不足门槛则降权 `0.1×`）；首页 `predictMinutes` 与统计页 `summary` 统一口径，保留既有样本门槛与回退顺序。
- **重连预算短连接衰减替代清零**：`ReconnectBudgetEngine.onStableConnected(now, stableDurationMs)` 改为稳定满 15 秒仅衰减 `attempt - 1`、连续稳定满 5 分钟才完全清零；引入 60 秒短连抖动回收窗口，确保正常短听收盒（间隔 ≥2 分钟）仍为 0ms 无退避，而 15 秒连断抖动循环可正常累积并触发递增退避。

## [v1.1.7] - 2027-01-01 (`versionCode = 10`)

### Fixed
- 合并 PR #5：修复握手降级 TTL 被后续连接不断刷新的问题；更新弹窗长说明支持滚动展示。

## [v1.1.6] - 2026-12-31 (`versionCode = 9`)

### Fixed
- 合并 PR #3：加固设备切换期间使用统计归属与 CSV 导出隔离。

## [v1.1.5] - 2026-12-30 (`versionCode = 8`)

### Fixed
- **亮屏/小部件唤醒 stale 链路漏分支（P0）**：修复息屏深度省电降级为 `linkAlive=false`（`connected && handshakeOk && !usable`）后，亮屏解锁（`onScreenWake`）与小部件刷新（`onWidgetVisibleSync`）漏判分支不发 `519` 探活的问题。
- **待机期降噪计时重启（P1）**：`UsageTracker.onAnc` / `onBattery` 在 `inStandby=true` 时不再重启 `ancSegStart`，彻底杜绝待机期收到 `560`/`519` 污染 `ancMs`。
- **蓝牙重开双重自动连接（P1）**：移除 `MainActivity.btStateReceiver` 在 `STATE_ON` 0ms 的重复 `autoConnectLast`，统一由 `GaiaClient` 1.5s 缓冲发起回连，避免秒败扣预算。
- **统计清空/重开未同步待机态（P1）**：新增 `GaiaClient.syncUsageStateNow()`，在统计页清空记录或重新启用统计时立即同步当前待机态与降噪模式。
- **控制页状态误报（P1）**：控制页未就绪卡片区分「链路无响应（支持一键探活）」「连接/重连中」与「未连接」；双连接当前活动设备禁用重复点击「切换到它」。
- **双连接 `587` 失败立即反馈与延迟补查防串代（P1）**：透传 `587` 业务结果字节 `p[7]`，失败时立即报错回滚而不再干等 4 秒超时；手势与双连延迟读回均增加 `gen` 与活跃身份校验。
- **单耳充电吞掉另一只低电量提醒（P1）**：新增 `UsageTracker.lowestUnchargedBattery()`，统一用于后台低电量通知与首页低电量警示横幅。
- **`2×1` 小部件顶栏权重挤压（P1）**：修正 `widget_tws_2x1.xml` 为状态 `weight=1`、电量 `wrap_content`，避免长状态文本把电量挤没。
- **开发者刷新滑块拖动轰炸 IPC（P1）**：`DevRefreshSlider` 改为仅在松手（`onValueChangeFinished`）时落盘并刷新小部件/轮询。
- **其余完善（P2）**：`StatusPulseDot` 在 `pulsing=false` 时不再空转无限动画；无统计记录时 `exportCsv` 返回空串供校验器准确提示；`548` 解析的 `fwVerStr` 同步落盘缓存；小部件实时充电态显示 `⚡` 标识并修正 stale 链路无障碍文案；设置页「连接保持」新增系统电池优化白名单状态检测与一键跳转入口；修正日志页开关名称提示。

## [v1.1.4] - 2026-12-30 (`versionCode = 7`)

### Fixed
- **1.1 重连预算防系统在线清零（P0）**：`ReconnectBudgetEngine.requestAutoConnect` 中 `deviceOnlineInOs = true` 不再清零 `attempt` 与 `flapDetected`，仅复用「冷却满后放行 1 次试探」语义；预算清零严格限定为用户手动点连接或稳定连接满 15 秒，并始终受 20 次/小时频控保护。
- **1.2 深度省电假活收敛（P0）**：深度省电心跳空闲阈值封顶 180 秒、退避收敛为 60s→90s→120s、检查休眠与阈值/退避截止时间严格对齐，保证深度档断连在 6 分钟内判死（345 秒）；超过新鲜度窗口自动降级 `linkAlive = false` 并在小部件标注「（上次）」，恢复收包后自动回正。
- **2.1 待机状态进程被杀后不重复累加时长（P1）**：`UsageTracker` 持久化当前会话待机标志与段起点，进程重启恢复改为幂等函数 `recoverPersistedSession`，待机段不再重复计入 `activeMs` / `ancMs`，向后兼容旧记录格式。
- **2.2 握手 v3 降级解除永久棘轮（P1）**：`GaiaVersionNegotiator` 为握手 v3 降级增加 7 天 TTL 时间戳（无时间戳旧档案视为已过期重探一次）；到期自动重探 v4，成功清除降级、失败刷新时间戳且单次连接不反复横跳；手动统一 v3 策略不受 TTL 影响。
- **3.1 发送队列独立 5 秒写出看门狗（P1）**：拆分 `GaiaWriteDispatcher`，单帧写出阻塞超 5 秒独立触发看门狗（与心跳解耦），立即关闭套接字、标记卡死代次拒绝新帧入队、清空所有排队帧并逐帧回调失败（同步清 `pendingQuery`）后走 `onLinkDead`。
- **3.2 小部件事件驱动节能与真机响应修复（P1/P2）**：
  - 后台亮屏保底同步周期放宽为 ≥120 秒（关闭自动省电 ≥60 秒），近期 60 秒内已有实时收包免发冗余蓝牙包；息屏与断连保持零轮询。
  - 修复桌面小部件真机点击迟钝/无响应：`ancIntent` 增加 `FLAG_RECEIVER_FOREGROUND` 走前台广播队列；`onReceive`/`onUpdate` 使用 `goAsync()` 防止系统冻结进程；未连接时按钮直接绑定 `PendingIntent.getActivity` 避免 Android 14/15 BAL 拦截；小部件切换降噪改为 `StateFlow.first` 实时等待读回并支持 stale 态先探活再切换。
- **3.3 更新检查结构化 JSON 与严格安装包校验（P2）**：`UpdateChecker` 移除全文正则，改用结构化 RFC 8259 JSON 解析并按资产项逐一校验仓库路径、文件名匹配（`TWS-Air3Pro` + `release` + `.apk`，排除 `debug`/`unsigned`）及唯一性，歧义或不合格资产自动回退至 Release 页面；同步统一 CI 发布资产命名为 `TWS-Air3Pro-Compose-<tag>-release.apk`。

## [v1.1.3] - 2026-12-30 (`versionCode = 6`)

### Added
- 新增后台自动省电策略开关（设置 → 连接保持），息屏自动暂停小部件定时刷新与额外电量轮询。
- 新增亮屏/解锁（`ACTION_SCREEN_ON` / `ACTION_USER_PRESENT`）同步与关键状态零延迟推送小部件。

## [v1.1.2] - 2026-12-30 (`versionCode = 5`)

### Added
- 在「设置 → 关于」新增在线检查更新按钮与一键邮件反馈按钮（`asny374yx@gmail.com`）。
- 统计页面新增耳机待机状态识别（盒内充电 / 离耳待机 / 链路待机），待机期间暂停有效使用与降噪时长累计。
- 重构 2×1 / 4×1 / 2×2 / 4×2 桌面小组件布局，启用自适应字号消除文字裁切与按钮遮挡。

### Fixed
- 合并 PR #2（Issue #1 全部 10 项静态审计修复）。

## [v1.1.1] - 2026-12-29 (`versionCode = 4`)

### Fixed
- 修复实机 iQOO TWS Air3 Pro 发 v4 握手回 v3 帧头被误拒、握手超时定时器过早取消、时间同步 `1289` 0 字节载荷被拦截等问题。
- 提升开盖自动连接灵敏度（动态 ACL + A2DP/HFP 监听、800ms 通道就绪缓冲、2s 首次快速补连、稳定 15s 重置失败计数）。

## [v1.1.0] - 2026-12-29 (`versionCode = 3`)

### Added
- 全新 Kotlin + Jetpack Compose Material 3 重写版，支持莫奈动态取色、实时电量/降噪/手势/双连管理、使用统计、桌面小部件与正式版 v2 签名发布流程。
