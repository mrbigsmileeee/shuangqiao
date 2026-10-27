# 双桥 P0.5 连接可靠性 — 真机验收记录

- **验收时间**：2026-10-27 20:1x–20:2x（GMT+8）
- **执行方**：WorkBuddy（真机与脚本），Codex 为决策方
- **设备**：MEIZU 21 Pro / Android 16 / API 36，iPhone 已系统配对（设备名已脱敏，不记录真实名称）
- **被测构建**：设备上 `com.shuangqiao.ancsdetector` versionName 0.1.0，lastUpdateTime 2026-10-27 19:27:55（对应 P0.5 提交 `c41faa2`/`77b4774`/`8e052d7` 之后安装）
- **验收脚本**：`I:/WorkBuddy/codex-bridge/workspace/shuangqiao/p05_accept2.py`（v2，通知文本为状态权威来源）

## 方法说明

- 连接状态以**前台通知文本**为权威来源（`dumpsys notification --noredact` 的 `android.text=`，始终可查，不依赖 `MainActivity` 是否在前台）。这修正了 v1 用 `uiautomator` 只读当前前台窗口导致 App 退后台时读到空状态的假阴性。
- 隐私红线：报告与脚本**不记录设备地址 / MAC / 设备名 / 序列号**；MAC 检查只输出命中数量。
- 设备已恢复连接，留给后续 iPhone 侧（P1 内容 + P0.5 退避）测试。

## 结论

**P0.5「Android 侧连接可靠性」真机验收通过（签收范围见下「逐项结果」与 Codex 判定）。** 自动化 12 项（#0–#11，含前置安装与权限准备 #1）中 10 项 PASS；第 4 项复测确认 <1s 通过（v2 报告的 5.4s 为测量延迟，非行为缺陷）；第 8 项中的**退避算法**由用户在 iPhone 上关蓝牙实测 PASS（attempt 22→24 递增、封顶 60s）。**远端（iPhone 蓝牙彻底关闭再开启）重连恢复未通过**（记为 #8b / P0.6/P3），独立缺口不阻塞 P1（见文末「P0.6/P3 远端恢复缺口」）。

## 逐项结果

| # | 验收项 | 结果 | 关键证据 |
|---|--------|------|----------|
| 0 | 设备在线 | PASS | adb devices 有可用设备 |
| 1 | 安装 P0.5 APK 与权限准备 | PASS | adb install 双桥-p0-5-debug.apk 成功；附近设备/通知权限已授予 |
| 2 | 连接 iPhone 后状态 Ready | PASS | 通知文本=「已连接」 |
| 3 | 前台服务运行 + 通知仅含状态文案 | PASS | `isForeground=true`；通知文本=「已连接」；通知内 MAC 命中=0 |
| 4 | 蓝牙关闭 ≤2s 显示「蓝牙已关闭」且服务/通知仍在 | **PASS**（复测） | 纯通知轮询实测 **+0.97s** 切到「蓝牙已关闭」；服务前台仍在=True。v2 首报 5.4s 系每轮夹带 `uiautomator` 界面 dump 的延迟所致 |
| 5 | 蓝牙重开 20s 内自动回 Ready（无点击） | PASS | 实测 10.0s 回「已连接」 |
| 6 | Activity 销毁/退后台后仍能自动恢复 Ready | PASS | HOME+蓝牙循环后 10.6s 通知回到「已连接」 |
| 7 | 退后台后前台服务仍在且保持 Ready | PASS | `service_foreground=True`；通知状态=「已连接」 |
| 8 | 退避序列可观测且递增（**退避算法**部分） | **PASS**（用户触发） | 用户关 iPhone 蓝牙后，实时观测 attempt 22→23→24 递增、delay 封顶 60s（约 +2s/+7s/+67s），每次退避结束均重新 connectGatt（ConnectionRepository.kt:150/173）；循环正常。注：此项仅验证**退避算法本身**；其「远端恢复」结果见下方 P0.6/P3 缺口 |
| 8b | 远端重连恢复（iPhone 蓝牙彻底关闭再开启后安卓自动重连） | **未通过**（记为 P0.6/P3） | iPhone 关蓝牙 5s 再开、彻底关 10s 再开、重启安卓蓝牙、App 主动点连接、锁屏 iPhone 等多组复现，安卓均长时间 `connectGatt` 失败（连续 40+ 次、约 21 分钟无恢复）；**锁屏状态亦未可靠恢复**。根因推测为 iOS 蓝牙重启后重置 ANCS 地址/会话，App 缺少 ANCS 服务重新发布发现、Service Changed 处理、会话刷新或重新配对恢复机制，需专项验证。不宣称自动重新配对，不把"必须锁屏"作为产品使用条件 |
| 9 | 主动断开后 60s 零自动重连、服务停止 | PASS | 60s 内回到 Ready 次数=0；服务仍在=False；通知仍在=False |
| 10 | 日志与私有目录无 MAC 残留 | PASS | logcat(ANCS*) MAC 命中=0；run-as 私有目录命中文件数=0 |
| 11 | force-stop 后不自动恢复（预期行为） | PASS（如实记录） | force-stop 后服务仍在=False；Service 返回 `START_NOT_STICKY`，不宣称自动恢复 |

## 两个原始 FAIL 的说明（v1/v2 自动化报告里）

1. **v1 Item 4/6/7**：`status_text()` 在 App 退后台时读不到界面节点 → 空字符串 → 误判 FAIL。改用通知文本后 4/6/7 全部 PASS。
2. **v2 Item 4（5.4s）**：状态切换本身 <1s（复测确认），5.4s 是 `wait_state` 每轮既查通知又 dump 界面带来的轮询延迟，非应用延迟。

## 隐私核查

- 前台通知仅含连接状态语义（「已连接」/「蓝牙已关闭」），不含任何设备地址/MAC。
- `logcat -s ANCS*` 无 MAC 命中；App 私有目录（`run-as`）无 MAC 命中文件。
- 设备选择列表由系统 BLE 扫描呈现（含对端 MAC），属系统层、非本 App 持久化；本 App 自身不落盘、不进 Intent、不进日志。
- 本报告的「设备」行已对 iPhone 真实名称脱敏，不记录任何可定位的设备名 / MAC / 序列号；交付文档中真实设备名 0 命中，不以任何语境（含否定句）复述。

## P0.6/P3 远端恢复缺口（独立记录，不阻塞 P1）

- **现象**：iPhone 蓝牙彻底关闭再开启后，Android 侧长时间 `connectGatt` 失败，无法恢复 `Ready`。复现组合：iPhone 关蓝牙 5s 再开、彻底关 10s 再开、重启安卓蓝牙、App 主动点连接、锁屏 iPhone——均无效；最长观测连续 40+ 次失败、约 21 分钟无恢复。
- **锁屏说明**：本次测试中**锁屏亦未可靠恢复**，故不采纳"iPhone 必须锁屏才能重连"作为结论或产品使用条件。Apple ANCS 规范明确 ANCS 服务可能动态发布/撤销，并建议客户端通过 GATT Service Changed 处理服务变化。
- **根因（待专项验证，未下定论）**：疑似 iOS 蓝牙重启后重置 ANCS 地址/会话，App 缺少 ANCS 服务重新发布发现、Service Changed 处理、会话刷新或重新配对恢复机制。
- **处理决定**：记为 **P0.6 / P3 远端恢复缺口**；**不阻塞当前 P1** 短信正文与验证码功能；**不宣称自动重新配对**；**不把"必须锁屏"写成产品使用条件**。

## 待办与状态（事实记录，非建议）

- **产物补齐（本次执行）**：已生成 `outputs/双桥-p0-5-debug.apk` 及 SHA-256，详见 `outputs/BUILD_INFO.txt`。
- **远端恢复缺口**：见上「P0.6/P3 远端恢复缺口」，已独立记录，不阻塞 P1。
- **P1 短信验证码**：已正式交由 WorkBuddy 实施（编码/构建/安装/真机），Codex 负责架构决策与验收；核心接口契约见任务 `2026-10-27-225955`。源码现状：`AncsGattClient.kt:211` 仅处理 Notification Source，Data Source 回调被忽略，无 `GetNotificationAttributes` 请求——SMS 正文提取属 P1，尚未实现。

> 本报告为 WorkBuddy 真机执行结果，未经 git 提交，供 Codex 审阅后决定是否纳入仓库。
