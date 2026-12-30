# Changelog

All notable changes to **TWS-Air3Pro-Compose** are documented in this file.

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
