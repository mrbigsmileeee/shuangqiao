# 双桥 P1.3 后续 — 连接自检（Connection Self-Check）设计

> 文档性质：**设计草案，暂不写实施代码**（实施按 §8 拆分交 Codex TDD）。
> 日期：2026-10-30 ｜ 归属：P1.3 后续（**不阻塞 v0.9 RC**）
> 任务：`2026-10-30-182039` ｜ 作者：WorkBuddy（设计/文档落盘）｜ 编码/单测：Codex ｜ 验收：真机
> 来源：Codex 独立核查 `2026-10-30` 收尾结论——同意纳入排期，但**修正判断方式**（不能简单实现为"N 分钟无 ANCS → 提示重新配对"）。
> 应用源码基线 = `f566840`（HEAD `a7dce0f` 仅含文档，`app/` 内容等同 `f566840`；`app/` 当前无未提交差异）。

---

## 0. 范围与边界

连接自检只解决一件事：**当用户"觉得没收到通知"时，提供一个傻瓜化入口，让 App 自己诊断"到底卡在哪一层"，并给出唯一正确的下一步动作**——且**绝不**因为"暂时没收到通知"就误报"需要重新配对"。

明确**不做**（防止自检变成第三套连接状态机 / 制造新故障）：

- 不新增 `INTERNET`、位置、通知监听权限；不引入任何网络上报。
- 不新增 Activity（入口挂在 `MainActivity` 首页状态区 + 一个轻量自检 sheet）。
- 不改动 P1.1 已验收的自动复制 / 120s 倒计时 / 历史 / 通知展示链路（见 §6 守护清单）。
- 不改动 P1.2 已验收的无感连接 / 冷启动自动连接 / 失败上限（§5 仅**复用**，不重造）。
- 不向用户暴露任何技术词（ANCS / GATT / UID / 退避 / 重连风暴 / PEER_USER / 订阅 等）。
- 不因为"一段时间没收到通知"就主动提示重新配对（这是本方案相对朴素实现的**核心修正点**）。

---

## 1. 问题陈述：为什么不能朴素实现

朴素方案："连接状态已 Ready，但 N 分钟没有 ANCS 数据 → 提示重新配对"。

**为什么错**：用户可能几小时都没有新通知；或者 iPhone 正处于解锁状态、且微信/短信在前台——此时消息直接进 App 气泡、**不进 iOS 通知中心**，Apple ANCS 规范本就不会推送。没有 ANCS 事件 **≠** 连接损坏。朴素方案会制造大量误报，把正常的"没通知"误判成"需要重新配对"，破坏体验且掩盖真问题。

**正确判断方式（Codex 锁定）**：必须综合"蓝牙开关 + 附近设备权限 + 系统配对列表 + 连接状态 + 最近 Ready 时间 + 最近 ANCS 事件时间 + 最近 GATT 错误/断开原因"七类信号，分层诊断；**只有系统配对记录确实缺失，或有明确绑定/认证失效证据时，才提示"重新配对"**。其余情况给对应轻量建议，且重新连接必须复用现有退避与失败上限，不制造重连风暴。

---

## 2. 监测信号（ConnectionHealthMonitor 记录的内容）

所有信号均为**会话内**数据（App 打开期间采集），不做持久化、不含任何敏感内容（无 MAC、无验证码、无通知正文）。App 关闭后自然清零，下次打开重新累积——自检本就只在 App 打开时由用户触发。

| 信号 | 类型 | 采集点（现有组件） | 语义 |
|---|---|---|---|
| `lastReadyTime` | `Long?` | `AncsConnectionState` 进入 Ready/已连接（`ConnectionRepository` 状态流） | 最近一次 ANCS 订阅完成、链路真正可用的时刻 |
| `lastAncsEventTime` | `Long?` | `ResolvedNotificationDispatcher.recordStep` / `HistoryRepository.record()`（每一条被解析的通知） | 最近一次 ANCS 实际推送并到达 Android 侧；**注意：长时间为 null 是常态，不单独构成故障** |
| `lastGattError` | `GattFailureKind?` | `AncsGattClient.onConnectionStateChange(status, newState)` 中 `status != 0` | 内部枚举（仅代码使用）：`PeerUser` / `Timeout` / `Local` / `Unknown` |
| `lastDisconnectReason` | `DisconnectReason?` | 同上；另含蓝牙关→开（`BLUETOOTH_OFF`）、用户主动断开 | 区分"iPhone 主动掐断"与"本地/环境" |
| `lastGattErrorTime` | `Long?` | 与上同行 | 用于判断错误是否"近期" |

**关键映射（内部，不暴露）**：`GATT_CONN_TERMINATE_PEER_USER`（status 19）且发生在 Ready 后短时间（约 ≤ 3 分钟）→ 记为 `PeerUser` 绑定失效特征。这正是项目历史记录的"坏绑定"签名（系统蓝牙手动配对走 BR/EDR、未建 LE 加密，iPhone 约 3 分钟 `PEER_USER` 掐断）。

`ConnectionHealthMonitor` 为纯 Kotlin 记录器 + 极薄的 Android 观察者挂接；信号只写内存字段，提供 `recordReady()` / `recordAncsEvent()` / `recordGattError(...)` / `recordDisconnect(...)` / `reset()`。

---

## 3. 自检决策（ConnectionSelfCheck，纯 Kotlin）

输入（由 Android 层采集后传入，判定逻辑不在 Activity 内）：

```kotlin
data class SelfCheckInputs(
    val isBluetoothEnabled: Boolean,
    val hasBluetoothConnectPermission: Boolean,
    val savedDevice: SavedDevice?,                 // 来自 LastDeviceStore
    val bondedDevices: List<BondedDeviceSnapshot>,  // 系统已配对列表（非 count）
    val connectionState: AncsConnectionState,
    val lastReadyTime: Long?,
    val lastAncsEventTime: Long?,
    val lastGattError: GattFailureKind?,
    val lastGattErrorTime: Long?,
)
```

输出（单一 `SelfCheckResult`）：

```kotlin
sealed interface SelfCheckResult {
    data object AllGood : SelfCheckResult
    data object AdviseEnableBluetooth : SelfCheckResult
    data object AdviseGrantPermission : SelfCheckResult
    data object AdviseSetup : SelfCheckResult            // 无保存设备，交回现有设置/向导
    data object AdviseRetry : SelfCheckResult            // 临时失败（ReconnectPaused），复用现有重试
    data object AdviseRePair : SelfCheckResult           // 系统配对缺失 OR 明确绑定/认证失效
    data object AdviseCheckIphoneForeground : SelfCheckResult // 已连接但 ANCS 长时间静默
}
```

决策顺序（命中即返回，与 `StartupCoordinator` 同风格、蓝牙/权限优先）：

1. `!isBluetoothEnabled` → `AdviseEnableBluetooth`
2. `!hasBluetoothConnectPermission` → `AdviseGrantPermission`
3. `savedDevice == null` → `AdviseSetup`（无保存设备属设置问题，交回 P1.2/P1.3 向导，非自检范畴）
4. `savedDevice.address !in bondedDevices` → `AdviseRePair`（**系统配对记录确实缺失——合法重配对触发条件之一**）
5. `connectionState in {Failed, ReconnectPaused}` **且** 近期有绑定/认证失效证据（`lastGattError == PeerUser` 且 `lastGattErrorTime` 距 `lastReadyTime` 很近 / 反复 `PeerUser`）→ `AdviseRePair`（**明确绑定失效证据——合法重配对触发条件之二**）
6. `connectionState in {Failed, ReconnectPaused}` 但无上述证据（瞬时失败）→ `AdviseRetry`（复用现有「重新尝试」，`ConnectionIntent.ReconnectPaused` → 清零后 `beginConnection()`）
7. `connectionState == Ready/Connected` 但 `lastAncsEventTime` 超过阈值（如 > 30 min）且 `lastReadyTime` 较新 → `AdviseCheckIphoneForeground`（**信息性提示，绝不触发重配对**）
8. 其余 → `AllGood`

> **阈值用途边界**：第 7 步的"30 分钟"阈值**只用于决定是否显示一条温和建议**，绝不用于自动触发重配对、绝不修改连接行为。它在"连接正常但用户疑惑"时给出合理解释，而非报警。

---

## 4. UI 入口与文案（傻瓜化、无技术词）

### 4.1 首页入口

`MainActivity` 首页状态区（验证码卡片上方/状态行旁）新增一个**低调、非告警**的内联入口：

> **「没有收到通知？连接自检」**

点按打开一个轻量自检 sheet（复用现有 dialog/sheet 样式，**不新增 Activity**）。

### 4.2 自检结果展示（纯用户语言）

| 结果 | 文案（示例） | 主操作 |
|---|---|---|
| `AllGood` | 「连接正常。如果暂时没收到通知，多半是 iPhone 正解锁使用、对应 App 在前台，通知不会推过来。可在 iPhone 锁屏时让对方再发一条试试。」 | 关闭 |
| `AdviseEnableBluetooth` | 「请打开安卓蓝牙。」 | 去打开蓝牙 |
| `AdviseGrantPermission` | 「需要「附近设备」权限才能连 iPhone。」 | 去授权 |
| `AdviseSetup` | 「还没有设置 iPhone，先完成一次设置。」 | 去设置（走现有向导/选择） |
| `AdviseRetry` | 「连接暂时遇到困难，正在尝试恢复。」 | 「重新尝试」（复用现有重试） |
| `AdviseRePair` | 「需要重新与 iPhone 配对。请在系统蓝牙里先删除与 iPhone 的配对，再由本应用触发重新配对。」 | 「重新配对」（复用 `NeedsRepair` 链路） |
| `AdviseCheckIphoneForeground` | 「连接正常，但最近没收到新通知。iPhone 解锁、且微信/短信在前台时，通知不会推过来。建议锁屏后让对方再发一条试试。」（可选）「也可以重新连接一次。」 | 关闭 / 可选「重新连接」 |

### 4.3 文案禁令

禁止出现：ANCS、GATT、UID、退避、重连风暴、PEER_USER、订阅、BLE、LE 加密、MAC 地址。界面与 sheet 中所有状态一律映射为 §4.2 的普通用户语言。

---

## 5. 复用现有机制（不重造，防重连风暴）

- **重新连接**：自检若建议重连（`AdviseRetry` / `AdviseCheckIphoneForeground` 的可选重连），**必须走现有 `ConnectionRepository.beginConnection()`**（已幂等：Connecting/Discovering/Subscribing/Ready/WaitingToRetry 时重复调用不 `transport.close()+connect()`），**禁止**新开裸 GATT 连接循环。
- **退避序列**：复用 `ReconnectBackoff`（`1/2/4/8/16/32/60` 秒，第 7 次起严格 60 秒），不新增函数。
- **失败上限**：复用 `ConnectionRepository` 的 24 次连续失败上限（达上限进 `ReconnectPaused`，不称配对丢失）。
- **重新配对**：`AdviseRePair` 复用 `StartupCoordinator.ShowNeedsRepair` / `DeviceSetupState.NeedsRepair` 既有语义与 UI 入口；绝不静默调用 `removeBond`。
- **权限/蓝牙门控**：复用 `StartupCoordinator` 既有 `RequestBluetoothPermission` / `RequestBluetoothEnable` 逻辑，不重复实现。

---

## 6. P1.1 / P1.2 守护清单（自检不得改动）

| # | 守护对象 | 约束 |
|---|---|---|
| G1 | 验证码自动复制 | 自检不触碰 `ClipboardController` / `OtpTokenStore` / 复制分发 |
| G2 | 120 秒倒计时与过期态 | 不改动 `RETENTION_MILLIS` 与倒数展示 |
| G3 | 历史收录与落盘 | 不改动 `HistoryRepository` 序列化/过滤/私有目录 |
| G4 | 通知展示与 Ready 稳定 | 不改动 `ResolvedNotificationDispatcher` / `SmsOtpPresenter` / `AncsGattClient` LE 链路 |
| G5 | 蓝牙关/开自动恢复 | 不改动 `AncsConnectionService` 蓝牙电源接收器与 `onBluetoothPowerStateChanged` |
| G6 | 三条隐私底线 | 不引入网络/上报/日志明文；监测信号仅存内存、不含 MAC/验证码 |

---

## 7. 模块挂接位置

| 组件 | 关系 |
|---|---|
| `ConnectionHealthMonitor`（新增，纯 Kotlin + 薄观察者） | 观察 `ConnectionRepository` 状态流与 `ResolvedNotificationDispatcher`/`HistoryRepository` 事件，写入内存信号；不读蓝牙 API、不写日志 |
| `ConnectionSelfCheck`（新增，纯 Kotlin） | `resolve(inputs): SelfCheckResult`，全单测覆盖 |
| `MainActivity` 首页状态区 | 新增「没有收到通知？连接自检」内联入口 + 轻量自检 sheet（不新增 Activity） |
| `MainViewModel` / `ShuangqiaoApp` | 提供 `ConnectionHealthMonitor` 与 `ConnectionSelfCheck` 实例 |
| `StartupCoordinator` / `ConnectionUiPolicy` | **不改**；`AdviseRePair`/`AdviseRetry` 复用其既有产物 |
| `ConnectionRepository` | **不改接口**；仅作为信号采集源与重连接口被观察/调用 |

---

## 8. TDD 实施拆分（纯 JVM 单测，先测后实现）

所有新增测试位于 `app/src/test/java/com/shuangqiao/ancsdetector/selfcheck/`，不依赖 Robolectric（判定已下沉为纯 Kotlin）。

### 8.1 `ConnectionSelfCheckTest`（~14）

覆盖 §3 决策顺序每条分支 + 优先级：

| # | 输入 | 期望 |
|---|---|---|
| 1 | 蓝牙关 | `AdviseEnableBluetooth` |
| 2 | 蓝牙开 + 无权限 | `AdviseGrantPermission` |
| 3 | 有权限 + 无保存设备 | `AdviseSetup` |
| 4 | 保存设备不在系统配对列表 | `AdviseRePair`（系统配对缺失） |
| 5 | 保存设备在列表 + Failed + 近期 `PeerUser` | `AdviseRePair`（绑定失效证据） |
| 6 | 保存设备在列表 + Failed + 无 `PeerUser`（瞬时） | `AdviseRetry` |
| 7 | 已连接 + `lastAncsEventTime` 超时 + `lastReadyTime` 新 | `AdviseCheckIphoneForeground` |
| 8 | 已连接 + `lastAncsEventTime` 新鲜 | `AllGood` |
| 9 | 已连接 + `lastAncsEventTime` 过期但 `lastReadyTime` 也旧（从未真正 Ready） | 落回对应故障分支（非 `AllGood`） |
| 10 | 蓝牙关 优先于 无权限 | `AdviseEnableBluetooth` |
| 11 | 无权限 优先于 无保存设备 | `AdviseGrantPermission` |
| 12 | `PeerUser` 但发生在 Ready 之前（非绑定失效特征） | 不判 `AdviseRePair`（区分时序） |
| 13 | 同一输入连续 resolve 两次 | 结果一致（幂等） |
| 14 | 任意正常路径 | 结果**绝不**为 `AdviseRePair`（除非 4/5 条件命中） |

### 8.2 `ConnectionHealthMonitorTest`（~5）

| # | 动作 | 期望 |
|---|---|---|
| 1 | `recordReady()` | `lastReadyTime` 更新、`lastGattError` 清空 |
| 2 | `recordAncsEvent()` | `lastAncsEventTime` 更新 |
| 3 | `recordGattError(PeerUser)` | `lastGattError == PeerUser`、时间记录 |
| 4 | `recordDisconnect(BLUETOOTH_OFF)` | `lastDisconnectReason` 正确 |
| 5 | `reset()` | 全部信号清零 |

### 8.3 `SelfCheckCopyTest`（~3，文案禁令门禁）

| # | 用例 | 期望 |
|---|---|---|
| 1 | 对所有 `SelfCheckResult` 取展示文案 | 不含 `ANCS`/`GATT`/`UID`/`退避`/`重连风暴`/`PEER_USER`/`订阅` 任一子串 |
| 2 | `AdviseRePair` 文案 | 含「重新配对」且**不含**技术词 |
| 3 | `AdviseCheckIphoneForeground` 文案 | 含「锁屏」建议且**不含**「重新配对」 |

---

## 9. 真机验收（P1.3 后续，魅族 21 Pro + iPhone）

| # | 场景 | 期望 |
|---|---|---|
| 1 | 连接正常、数小时无通知 | 自检 = `AllGood` 或 `AdviseCheckIphoneForeground`，**绝不出现**「重新配对」 |
| 2 | 系统蓝牙删除与 iPhone 配对 | 自检 = `AdviseRePair` |
| 3 | 安卓蓝牙关闭 | 自检 = `AdviseEnableBluetooth` |
| 4 | 撤销附近设备权限 | 自检 = `AdviseGrantPermission` |
| 5 | 坏绑定（反复 `PEER_USER`） | 自检 = `AdviseRePair` |
| 6 | 临时失败进入 `ReconnectPaused` | 自检 = `AdviseRetry` |
| 7 | 任意结果界面 | 无 ANCS/GATT/UID/退避等技术词 |
| 8 | 自检触发重连 | 日志仅一次 `beginConnection()`，退避遵循 `1/2/4/8/16/32/60`，无重连风暴 |

---

## 10. 与 v0.9 RC / Public Beta 的关系

- **不阻塞 v0.9 RC**：当前冻结包 `A7C9F46C…`（源码 `f566840`）已通过独立核查，具备小范围测试资格。
- **首轮 Beta 先行**：先找 5–10 名双持用户做第一轮测试，收集品牌、Android 版本、首次配对结果、24h 稳定性、漏通知情况。
- **自检在首轮反馈后实现**：不为此项延迟首轮测试；本设计为后续排期依据。
- **Release 密钥独立介质加密备份**：Public Beta 扩大前需再次确认可恢复（用户侧动作，与本文无关）。

---

## 11. 备注

- 本文为设计草案，终审归属 **Codex 技术终审**；通过后方可进入 TDD 与首个代码提交。
- 监测信号刻意只存内存、不含敏感字段，与 G6 隐私底线一致。
- 与 P1.2 设计（`2026-10-29-p1-2-seamless-connection-design.md`）、P1.3 首次向导（`2026-10-30-p1-3-onboarding-wizard-design.md`）共享 `StartupCoordinator` / `ConnectionUiPolicy` / `ConnectionRepository` 既有产物，不自建连接状态机。
