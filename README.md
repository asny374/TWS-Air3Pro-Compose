# TWS-Air3Pro-Compose

面向 **iQOO TWS Air3 Pro** 的新一代第三方控制应用，基于 **Kotlin + Jetpack Compose（Material 3）+ Coroutines / StateFlow** 全面重写与视觉大改。

> 直连已配对耳机私有 GAIA RFCOMM 通道，无需等待 A2DP 握手，响应迅速、界面现代、全程离线本地存储。

## 核心升级亮点

### 1. 全新 Material 3 Expressive 视觉界面
- **Hero 电量仪表主卡**：270° 圆环动画电量仪表盘（左耳 / 右耳 / 充电盒独立电芯环）、充电闪电标识、低电量告警、连接脉冲指示灯与预计剩余续航徽章。
- **降噪大图标可视化卡片**：均衡降噪 / 轻度降噪 / 关闭降噪 / 通透模式 2×2 大圆角卡片，带图标与流畅过渡动画。
- **首页快捷瓷砖与醒目查找**：首页直达游戏低延迟、入耳检测；查找耳机响铃中自动高亮红色「立即停止响铃」。
- **全新现代图标与桌面小部件**：全新莫奈渐变声波耳机盒自适应图标，2x1 / 4x1 / 2x2 / 4x2 四规格自适应小部件同步升级。

### 2. 重构的一级信息架构
- **耳机**：电量圆环、降噪切换、快捷开关、快捷查找、设备快速连接。
- **控制**：手势自定义（双击 / 长按 / 三击）+ 佩戴播放功能 + 双设备连接管理。
- **统计**（全新一级数据可视化页）：
  - **Compose Canvas 降噪时长占比环形图**
  - **Compose Canvas 充电盒 7 天电量趋势折线图**
  - **Compose Canvas 24 小时使用热力柱状图** + 本地习惯预测 & 手动常用时段网格
  - 左右耳耗电率对比、电池健康评估、异常耗电检测、CSV / 习惯报告导出
- **设置**：外观主题预览卡（莫奈动态取色 + 跟随系统 / 浅色 / 深色 + 动效开关）、前台服务保活、通知权限管理；连点版本号 5 次开启**开发者模式**（原始 GAIA 帧日志导出与精确脱敏、帧版本策略、自定义刷新参数、底层调试开关）。

### 3. 架构与稳定性
- **协程 + `StateFlow` / `SharedFlow`**：结构化并发管理 RFCOMM 连接、看门狗、心跳探活、退避重连与单写线程队列。
- **系统蓝牙状态响应**：实时监听系统蓝牙开关与 ACL 广播，关蓝牙自动停连不消耗重连预算，开蓝牙/授权后自动恢复连接。
- **Android 12–15 前台服务合规**：避免 `ForegroundServiceDidNotStartInTimeException`，通知按状态桶更新去重。

## 构建说明

需要 JDK 17 与 Android SDK 35（Android 12+ / `minSdk = 31`）：

```bash
# Debug 包
./gradlew assembleDebug

# Release 包（开启 R8 混淆与资源裁剪，体积约 2.1 MB）
./gradlew assembleRelease
```

如需签名 Release 包，可设置环境变量 `KEYSTORE_FILE`、`KEYSTORE_PASS`、`KEYSTORE_ALIAS`。推送到 GitHub 后 `.github/workflows/build.yml` 也会自动构建 Debug & Release APK。

## 说明与许可

- 包名：`com.asny374.twsair3pro`（可与旧版 Java 包共存安装）
- 协议为 GAIA 帧 + 私有 RFCOMM SPP UUID，不支持开盒弹窗、蓝心 AI、固件升级、离线查找、空间音频。
- GPL-3.0 开源许可，详见 [LICENSE](LICENSE)。
