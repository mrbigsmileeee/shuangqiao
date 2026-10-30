# 双桥 P1.2 无感连接 — 设计收口与一致性审查（返工版）

> 文档性质：**设计收口 + 一致性审查**，**暂不写实施代码**（实施按 §7 拆分交 Codex TDD）。
> 日期：2026-10-29 ｜ 目标版本定位：**v0.9 RC**（见 §1）
> 作者：WorkBuddy（设计/文档落盘）｜ 编码/单测：Codex ｜ 验收：真机（魅族 21 Pro + iPhone）
> 返工依据：一审 12 项发现（见 §10 返工记录）+ 二审补充 S1–S4 源码核实（见 §11）。本文为 `2026-10-29-140800` 返工产出，经 `2026-10-29-151117` 就地修正正文（S1–S4 不止追加 §11，正文同步改毕）。
> 终审归属：**技术终审由 Codex 完成**（非用户、非 WorkBuddy）。终审通过后方可进入 TDD 与首个代码提交。

---

## 0. 范围与边界

P1.2 只解决一件事：**设备选择 + 点击连接 的手动环节**——让用户打开 App 即自动连回上次配对的 iPhone，不再需要进设备选择框、不再需要点"连接"按钮（正常路径）。

明确**不做**（已在编排方默认决定中确认，P1.2 不碰）：
- 不做开机自启、不做后台复活（进程被杀不自动拉起，`START_NOT_STICKY` 隐私优先口径保留）。
- 不改 P1.1 已验收的自动复制 / 120s 倒计时 / 历史 / 通知展示链路（见 §3 守护清单）。
- 不改隐私三条底线（无 INTERNET 权限、验证码不进日志、无硬编码密钥）。
- P1.2 **不创建签名密钥、不接触私钥/密码**（归 P1.3）；但 v0.9 RC 首个对外包必须使用 Release 正式签名（见 §1、§9）。

---

## 1. 定位与版本

| 项 | 值 |
|---|---|
| 阶段定位 | **v0.9 RC**（无感连接收口，P1.1 自动复制/历史已稳定，距 1.0 仅剩多设备/多品牌长跑，故 0.9） |
| versionName | `0.9.0`（当前 P1.1 为 `0.1.0`） |
| versionCode | `2`（当前为 `1`） |
| applicationId | 沿用 `com.shuangqiao.ancsdetector`（双桥自身 Android 包名） |
| minSdk / targetSdk | 沿用 `26` / `36` |
| 签名 | **v0.9 RC 起必须使用 Release 正式签名**。Debug 签名仅限内部自测，**不得作为第一个对外包**。Release 密钥创建、离线备份（≥2 处安全位置）、固定包名/versionCode/versionName 由 **P1.3** 在 v0.9 RC 对外分发前落实；P1.2 编码阶段不创建密钥、不接触私钥。 |

> 版本号/签名的具体落地与公开下载仓库结构归 **P1.3**。本设计只确认"P1.2 应打 v0.9 RC 构建，且该构建必须为 Release 签名"。

> **术语澄清**：`com.tencent.xin`（微信）、`com.tencent.mqq`（QQ）是 **ANCS 返回的 AppIdentifier（来源标识）**，与短信 `com.apple.MobileSMS` 同属"通知来源"；它们**不是**双桥包名。双桥自身包名恒为 `com.shuangqiao.ancsdetector`。后续核查须区分"来源标识"与"双桥包名"。

---

## 2. 现状核对：真实源码入口（一致性审查的基础）

> 本节所有引用均来自 2026-10-29 当前源码（**HEAD `cadb69f`**；其中 `ab72924` 为 P1.1 应用源码基线提交，非 HEAD），非旧交接文档。

### 2.1 连接链路时序（当前 = 纯手动）

```
App 冷启动
  └─ MainActivity.onCreate → bindActions()
       ├─ chooseDeviceButton.onClick → ensureBluetoothReady(SHOW_DEVICES)
       │     └─ showBondedDevicePicker()  // AlertDialog 列已配对设备，写入内存变量 selectedAddress（不持久化）
       └─ connectButton.onClick → ensureBluetoothReady(CONNECT)
             └─ continueBluetoothAction(CONNECT) → prepareAndStartConnection()
                   ├─ viewModel.prepareConnection(address)  // 校验仍配对，写 ConnectionIntent.Connecting
                   ├─ requestNotificationPermissionOrStartService()  // 权限门控
                   └─ startConnectionService() → startForegroundService(AncsConnectionService)

AncsConnectionService.onStartCommand
  ├─ 权限校验（无 BLUETOOTH_CONNECT → onPermissionRequired + stopSelf）
  ├─ startForeground(..., FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
  ├─ observeStateForNotification() / observeResolvedNotifications()
  └─ repository.beginConnection() → connectNow()  // 读 currentAddress()（来自 ConnectionIntent）
```

### 2.2 关键文件与职责（P1.2 要挂接/改动的位置）

| 文件 | 当前职责 | P1.2 关系 |
|---|---|---|
| `MainActivity.kt` | 手动选设备 + 手动 connect 按钮；`selectedAddress` 为**内存变量** | 改为：有上次设备且非主动断开则**自动**走 `ensureBluetoothReady` 链路（onCreate 冷启动触发）；首次才弹选择框；按钮启用策略交给 §4.4 |
| `MainViewModel.kt` | 暴露 `prepareConnection/state/bondedDevices`；无持久化 | 增加"读取上次设备并自动接线"的入口（委托给 `StartupCoordinator`） |
| `bluetooth/ConnectionRepository.kt` | 持有内存 `ConnectionIntent`（Idle/Connecting/Active/DisconnectedByUser），**无失败次数上限**，重复启动会 `transport.close()` 重连 | **不持有 `LastDeviceStore`**；增加**失败计数 + 24 次上限**；增加"已 Active 不重复连接"守卫（幂等依据 `ConnectionIntent` 状态，Repository 内部保证，不依赖 transport/GATT 探测） |
| `bluetooth/ConnectionIntent.kt` | 4 态密封接口 | 不变 |
| `bluetooth/AncsConnectionState.kt` | 状态标签混合中英 | 本地化剩余英文态；仅新增连接层终态 `ReconnectPaused`，不承载设备配对判断 |
| `ui/ConnectionUiPolicy.kt` | 仅按连接状态和是否已选设备控制按钮 | 改为同时消费 `DeviceSetupState` 与连接状态，区分首次设置、正常连接、重试和重新配对 |
| `service/AncsConnectionService.kt` | 前台服务；蓝牙电源接收器挂在 Service 上（P0.5 已定） | 不改蓝牙恢复逻辑；`onStartCommand` 守卫改为依据 `ConnectionIntent` 状态避免双连接 |
| `StartupCoordinator.kt`（**新增，纯 Kotlin**） | — | 接收保存设备、`BondedDeviceSnapshot`、权限/蓝牙和当前会话状态，输出 `StartupAction`；零 Android import、无直接副作用 |
| `ShuangqiaoApp.kt` | 装配 clipboardController / historyRepository / connectionRepository | 注入 `LastDeviceStore`（私有 SP）到 **`StartupCoordinator`**，**不再**注入 ConnectionRepository |
| `service/ClipboardController.kt` | **`RETENTION_MILLIS = 120_000L`**（OTP 剪贴板 120s 保留）——即"120 秒倒计时"真实出处 | **P1.2 不动** |
| `history/*` | 历史收录 + 落盘（`files/history/otp_history_v1`） | **P1.2 不动** |
| `service/ResolvedNotificationDispatcher.kt` + `SmsOtpPresenter.kt` + `ConnectionNotifications.kt` | 通知展示 + 自动复制分发 | **P1.2 不动** |

**结论**：当前**没有**任何"上次设备"持久化，也没有自动连接触发点——确认 P1.2 是从零新增能力，挂接点在 `MainActivity` 冷启动路径 + 新增 `StartupCoordinator` + `ConnectionRepository` 失败上限/幂等守卫。

---

## 3. P1.1 守护清单（已真机验收 PASS，P1.2 不得改动）

来源：`docs/testing/p1-1-auto-copy-history-result-2026-10-29.md`（魅族 21 Pro / Android 16，真实验证码短信，136 单测全绿）。

| # | 守护对象 | 真实源码落点 | P1.2 约束 |
|---|---|---|---|
| G1 | 验证码**自动复制**到剪贴板 | `ClipboardController` + `OtpTokenStore` + `SmsOtpCopyReceiver` + `ResolvedNotificationDispatcher.copyStep` | 不得改动复制触发、敏感标记、120s 清理 |
| G2 | **120 秒倒计时**与过期态 | `ClipboardController.RETENTION_MILLIS=120_000L` + UI `otp_remaining_seconds` | 不得改动保留时长与倒数展示 |
| G3 | 历史**收录与落盘** | `history/HistoryRepository`、`HistoryStore`、`HistorySourceResolver`（来源标识四规则：微信 `com.tencent.xin` / QQ `com.tencent.mqq` / 短信 `com.apple.MobileSMS` / 标题兜底） | 不得改动序列化格式（`SQH1` 魔数 v1）、过滤维度、私有目录落位 |
| G4 | 通知**展示**与 Ready 稳定 | `ResolvedNotificationDispatcher.recordStep/notifyStep`、`SmsOtpPresenter`、`ConnectionNotifications`、`AncsGattClient`（LE 链路） | 不得改动通知内容/样式与 LE 连接建立 |
| G5 | 蓝牙关/开**自动恢复** | `AncsConnectionService` 上的 `BluetoothPowerState` 接收器 + `ConnectionRepository.onBluetoothPowerStateChanged` | 不得改动接收器挂载位置与恢复路径 |
| G6 | 三条隐私底线 | `AndroidManifest.xml` 无 INTERNET；全源码无验证码写 Log；无硬编码密钥 | 不得引入任何网络权限/上报/日志明文 |

**一致性审查结论（G 系列）**：P1.2 不改变 OTP、历史、通知的业务语义。允许为连接幂等和失败上限修改 `ConnectionRepository`，但必须复跑既有蓝牙 OFF→ON 自动恢复及 P1.1 全量回归测试。

---

## 4. 无感连接设计

### 4.1 总体心智模型

```
打开 App（新进程冷启动）
  ├─ 有"上次设备"且仍配对 且 非主动断开  →  自动：权限门控 → 蓝牙门控 → 启动 Service → 连回（无选择框、无连接按钮）
  └─ 无"上次设备"（首次/已清空）  →  仍显示设备选择框（首次选择后即存即连）

用户主动断开  →  置 DisconnectedByUser（**内存态**：仅当前进程内存中保持，当前进程内不自动连）；进程被回收或用户重开 App（新进程冷启动）后 → 按"上次设备"自动重连（遵循"能自动就不手动"原则；用户只是临时断开、并未解除配对）
临时故障（连续 24 次失败）  →  停止重连计时器，进入「重连已暂停 / 需要帮助」态（不断言配对丢失）；提供「重试」入口
系统已配对列表明确无该设备  →  清除失效记忆，进入「需要重新配对」态，提供「重新配对」入口
```

### 4.2 上次设备存储

- 领域模型：`SavedDevice(address: String, label: String?)`，不保存无需求字段。
- 接口：`LastDeviceStore.read/save/clear`，只负责保存、读取和清除。
- Android 实现：`SharedPreferencesLastDeviceStore` 写入应用私有配置区 `shuangqiao_last_device`；不访问蓝牙 API、不写日志、不上传。
- 测试边界：普通 JVM 测试使用 `FakeLastDeviceStore`。Android `SharedPreferences` 适配器保持足够薄，不在 JVM 测试中实例化，也不引入 Robolectric；若存在编解码逻辑，抽成纯 Kotlin codec 单测。
- 写入时机：用户首次选择已配对 iPhone 后立即保存，并继续连接。保存动作不以真正到达 Ready 为前提，避免用户重复选择。
### 4.3 `StartupCoordinator`（纯 Kotlin 决策层）

协调器不读取 Android API、不启动 Service、不直接操作 UI。Android 层先把系统状态转换为纯 Kotlin 输入：

- `savedDevice: SavedDevice?`
- `bondedDevices: List<BondedDeviceSnapshot>`，由 `MainViewModel`/`BondedDeviceProvider` 从 `BluetoothAdapter.bondedDevices` 读取后转换
- `hasBluetoothPermission: Boolean`
- `isBluetoothEnabled: Boolean`
- `connectionIntent: ConnectionIntent`
- `connectionState: AncsConnectionState`

输出单一 `StartupAction`：

- `ShowSetup`：首次使用、没有保存设备；
- `RequestBluetoothPermission`：缺少 `BLUETOOTH_CONNECT`；
- `RequestBluetoothEnable`：蓝牙关闭；
- `RestoreAndConnect(device)`：保存设备仍在 bonded 列表且当前没有活动连接；
- `ShowNeedsRepair(staleDevice)`：保存设备明确不在 bonded 列表；
- `NoOp`：已 Connecting/Discovering/Subscribing/Ready/WaitingToRetry，或同进程内用户主动断开。

`Activity` 只执行动作。若发现保存设备已失效，由 Activity/应用编排层清除 `LastDeviceStore` 并进入 `DeviceSetupState.NeedsRepair`；`ConnectionRepository` 不读取 bonded 列表。

用户主动断开后，进程级 `ConnectionRepository.intent` 保持 `DisconnectedByUser`，配置变更、Activity 重建和 `onResume` 均得到 `NoOp`。真正的新进程会重建 Repository，intent 初始为 `Idle`，协调器自然根据保存设备恢复连接；不需要把 `onCreate` 错判为新进程，也不新增持久化“退出”标志。
### 4.4 Activity / Service 接线与权限顺序

- `MainActivity.onCreate` 与 `onResume` 都可以调用同一 `resolveStartupAction()`；幂等由 `StartupCoordinator` 和 `ConnectionRepository` 共同保证，而不是靠生命周期回调猜测是否新进程。
- 首次无保存设备：显示主按钮「设置 iPhone」。选中 bonded iPhone 后保存 `SavedDevice`，立即 `prepareConnection` 并启动前台服务，不再要求点击“连接”。
- 正常已配置路径：隐藏旧「连接」按钮；Connecting/Ready/WaitingToRetry 等状态重复 resolve 必须返回 `NoOp`。
- `BLUETOOTH_CONNECT` 是连接硬门。授权回调或用户从系统设置返回后的 `onResume` 重新 resolve；`onPermissionRequired()` 将内存 intent 复位为 `Idle`，但不清除保存设备。
- `POST_NOTIFICATIONS` 不得成为连接前置门：先启动 connected-device 前台服务并开始连接，再单独请求通知权限。用户拒绝通知权限时连接仍继续；只影响通知栏展示能力。
- `ConnectionRepository.beginConnection()` 必须幂等：Connecting/Discovering/Subscribing/Ready/WaitingToRetry 时重复调用不执行 `transport.close()+connect()`。Service 保持薄接线，不探测不存在的 `hasActiveGatt()`。
- `DeviceSetupState` 与 `AncsConnectionState` 分层：`DeviceSetupState.Unconfigured/Configured/NeedsRepair` 属启动和 UI；`ReconnectPaused` 属连接状态机。

UI动作：

1. `Unconfigured`：主按钮「设置 iPhone」；
2. 正常已配置：无连接按钮，仅保留用户主动断开；
3. `ReconnectPaused`：主按钮「重新尝试」，辅助入口「重新配对」；
4. `NeedsRepair`：主按钮「重新配对」。
### 4.5 失败上限与重试语义

- `ConnectionRepository` 维护当前进程内的连续失败次数。
- 第 1–23 次失败继续使用现有 `ReconnectBackoff`：`1/2/4/8/16/32/60` 秒，第 7 次起严格 60 秒。
- 第 24 次失败不再安排计时器，进入 `AncsConnectionState.ReconnectPaused`；不得称为配对丢失。
- 以下情况清零失败次数与 Backoff：到达 Ready；用户点击「重新尝试」；Android 蓝牙 OFF→ON 后开始新一轮；新进程创建。用户主动断开不计入失败。
- `ReconnectPaused` 的「重新尝试」调用 Repository 的显式恢复入口，清零后立即连接一次。
- 只有 bonded snapshot 明确不含保存地址时，启动协调层才进入 `DeviceSetupState.NeedsRepair` 并清除应用内保存设备。绝不静默调用 `removeBond`。
### 4.6 用户文案

剩余英文/技术状态全部映射为普通用户可理解的中文：`未连接`、`连接中…`、`已连接`、`蓝牙已关闭`、`需要附近设备权限`、`正在尝试恢复连接`、`连接遇到困难`、`需要重新配对`。不得向普通用户直出 Idle、Ready、Failed、GATT、ANCS、UID、attempt 或 backoff。
## 5. 旧口径扫描与修订清单（"清除仍需手动点击连接"的旧口径）

> 以下为**待修订**项，P1.2 实施合并后由 Codex/WorkBuddy 统一修订文档，本设计先行标记。

| 文件 | 旧口径（需改） | 修订为 |
|---|---|---|
| `PROJECT_HANDOFF.md` §13 进度快照 | HEAD `c0520bc`、APK 源码提交 `c0520bc`、`outputs/双桥-ancs-detector-debug.apk` | 实际 HEAD `cadb69f`（`ab72924` 为 P1.1 源码基线）、APK `双桥-p1-1-debug.apk`、P1.1 已签收 |
| `PROJECT_HANDOFF.md` §15 任务清单 | 仅列 P0 / P1 / P2 / P3 / P4，无 P1.1/P1.2 | 增补 P1.1 已完成、P1.2 进行中 |
| `PROJECT_HANDOFF.md` §7.2 / §9.1 | "应用被系统杀死 → 前台服务保住连接" | 与 P0.5 已更正口径冲突，应以 `2026-10-27-p0-5-connection-reliability-design.md` 为准（START_NOT_STICKY 隐私优先） |
| `PROJECT_HANDOFF.md` 全文 | "用户需手动选择设备并点击连接""列出已配对设备 → 连接 iPhone"等 | P1.2 后改为"打开即自动连接上次设备；仅在首次/清空后需选择" |
| `README.md` "当前阶段" | "**P0 连接/配对验证**" | 更新为"P1.1 自动复制与历史已真机验收；P1.2 无感连接进行中" |
| `AGENTS.md` "当前状态" | "**P0 ANCS 连接探测器已真机验证通过**" | 更新为"P1.1 已签收；P1.2 无感连接设计收口中" |
| 各文档"连接"相关图示 | 含"点击连接"节点 | 无感后移除手动连接节点（正常路径） |

> 修订动作**不在 P1.2 设计阶段执行**（遵循"暂不写实施代码/文档待落地后统一改"），但本设计已锁定清单，避免 P1.2 落地后仍残留旧口径。本设计文档自身已不含"正常路径需手动点连接"表述。

---

## 6. 一致性审查结论

1. **无退回"手动点连接"**：设计明确"打开即自动连上次设备"，手动连接按钮降级/隐藏；旧文档中"手动点连接"表述列入 §5 修订清单，P1.2 落地后统一清除；本设计文档自身不含该旧口径。
2. **P1.1 无回归**：不改变自动复制、120 秒、历史和通知业务语义；ConnectionRepository 的幂等/失败上限改动必须通过既有蓝牙恢复与 P1.1 全量回归。
3. **真实源码入口已核对**：挂接点锁定在 `MainActivity` 冷启动路径 + 新增 `StartupCoordinator` + `ConnectionRepository` 失败上限/幂等守卫，与现有 `ensureBluetoothReady` / `prepareConnection` / `beginConnection` 流程衔接，不另起炉灶。
4. **版本与签名定位确认**：P1.2 打 v0.9 RC（0.9.0 / versionCode 2）；**v0.9 RC 首个对外包必须为 Release 正式签名，Debug 仅限内部自测**（不沿用 Debug 签名对外）。
5. **范围确认**：不做开机自启/后台复活，不引入网络权限；P1.2 不创建/不接触签名密钥（归 P1.3）。
6. **一审 12 项 + 二审补充 S1–S4 已逐条就地修正**：见 §10、§11（正文同步改毕，非仅附录说明）。

**Codex 终审结论（2026-10-29）：PASS。本文关键正文已按最终模块边界收口，可以进入 TDD 计划与实施。**

---

## 7. TDD 实施拆分

1. **设备存储与领域模型**：`SavedDevice`、`LastDeviceStore`、`SharedPreferencesLastDeviceStore` 薄适配器及 Fake；先写纯 JVM RED。
2. **启动决策层**：`BondedDeviceSnapshot`、`DeviceSetupState`、`StartupAction`、`StartupCoordinator`；覆盖无保存设备、有效保存设备、失效 bonded、权限/蓝牙门控、活动连接 NoOp、主动断开 NoOp。
3. **连接状态机可靠性**：Repository begin 幂等、连续失败 24 次暂停、Ready/重试/蓝牙 OFF→ON 清零；保留原退避序列。
4. **Android 接线与 UI**：onCreate/onResume统一 resolve、首次选择即存即连、POST_NOTIFICATIONS 解耦、正常路径隐藏连接按钮、设置/重试/重新配对三类入口、中文状态。
5. **全量验证**：P1.1 136 项基线及新增测试全部通过，lint/assemble通过，再进入真机。

每个生产行为必须先有失败测试，再写最小实现；Android组件保持薄，核心决策使用普通 JVM 测试。
## 8. 真机验收标准（P1.2，需魅族 21 Pro + iPhone 在线）

1. 首次选择并连接后，force-stop 再打开 App —— **不点任何连接按钮，自动到 Ready**。
2. force-stop 后重新打开 —— 自动恢复并连接（不进设备选择框）。
3. 蓝牙关闭再开启 —— 自动恢复（G5 不被破坏）。
4. 权限在系统设置恢复后 —— **不重开 App，`onResume` 自动重新接线**（读取上次设备重新连接）。
5. 已配对时 —— 不再弹设备选择框。
6. 删除系统配对后 —— 显示"重新配对"入口（不静默删配对）。
7. 用户主动断开后，Activity 重建与 onResume 不自动连；force-stop 后重新打开时按保存设备恢复。
8. 连续多次失败达上限 —— 进入「重连已暂停/需要帮助」，**不**显示"配对已丢失"；提供「重试」而非「重新配对」。
9. **回归校验**：短信验证码自动复制 + 120s 倒计时 + 历史记录恢复 **全部仍 PASS**（G1–G4 无回归）。
10. UI 全程无英文技术态（Idle/Ready/Failed 不得直出）。

---

## 9. 与 P1.3 衔接

- P1.3（发布准备）负责：Release 正式签名密钥创建 + 离线备份（≥2 处）、固定包名/versionCode/versionName、私有源码仓 + 公开下载仓结构、多设备/长时间稳定性验收矩阵。
- **v0.9 RC 首个对外包必须是 Release 签名**：P1.3 的签名工作在 v0.9 RC 对外分发前完成；P1.2 编码阶段不创建密钥、不接触私钥/密码（归 P1.3）。
- P1.3 可并行推进，不阻塞 P1.2 编码。

---

## 10. 返工记录（2026-10-29，一审 12 项修正；任务 `2026-10-29-140800`）

| # | 一审发现 | 本文修正位置 |
|---|---|---|
| 1 | HEAD 应为 `cadb69f`，`ab72924` 仅为 P1.1 源码基线 | §2 开头、§5（`c0520bc`→`cadb69f`，标注 `ab72924` 为基线） |
| 2 | Debug 签名只能内部验收，不能作为第一个对外包 | §1 签名行、§6.4、§9（明确 v0.9 RC 必须 Release 签名） |
| 3 | 实际退避 `1/2/4/8/16/32/60` 秒，文档写错 | §4.5 退避序列更正 |
| 4 | 微信 `com.tencent.xin`、QQ `com.tencent.mqq`（文档曾写错） | §1 术语澄清、§3 G3 来源标识四规则 |
| 5 | `LastDeviceStore` 不应塞进 `ConnectionRepository`，应属启动协调层 | §2.2（Repository 行删 LastDeviceStore；新增 `StartupCoordinator` 行；`ShuangqiaoApp` 注入改指协调器） |
| 6 | 存储只管存/读；系统配对校验归纯 Kotlin 协调器 | §4.2（存储不再做蓝牙校验）、§4.3（校验移入协调器） |
| 7 | `AncsTransport` 无 `hasActiveGatt()`；幂等由 Repository 内部保证 | §4.3、§4.4（删除 transport 活跃探测，改依据 `ConnectionIntent` 状态） |
| 8 | 连续 24 次失败不能直接断言"配对已丢失"，只能进"重连已暂停/需要帮助"；仅系统列表确无设备才清失效记录 | §4.1、§4.5（第 24 次→`ReconnectPaused` 非 `PairingLost`；`NeedRePair` 仅在系统明确无配对时） |
| 9 | 系统设置恢复权限后 `onResume` 应自动继续，不能要求重开 App | §4.3、§4.4（"重开 App"→"`onResume` 自动继续"） |
| 10 | 主动断开后 Activity 重建不能马上自动连；仅新进程启动恢复 | §4.1、§4.3、§4.4、§8.7（区分冷启动与重建） |
| 11 | 正常路径隐藏"连接"按钮，但首次设置/暂时失败/明确配对失效需不同操作入口 | §4.4（三种入口：选择/重试/重新配对） |
| 12 | 文档须彻底清除未注明失效的"手动点连接"旧口径 | §5（修订清单）、§6.1、全文档自查（本设计自身不含该旧口径） |

> 一审与二审问题均已并入正文；最终以 §4 和 §7 为实施依据。

---

## 11. 二审补充修正（2026-10-29，对照真实源码核实；`144152` 提出、`151117` 就地修正正文）

> 以下为 WorkBuddy 对照 `HEAD=cadb69f` 真实源码（`MainActivity.kt` / `ConnectionRepository.kt` / `AncsConnectionState.kt` / `AncsConnectionService.kt` / `ReconnectBackoff.kt` / `AndroidManifest.xml`）重新核查发现的**文档与源码事实不符**项，**已同步就地修订正文**（§2.2 / §4.1 / §4.3 / §4.4 / §4.6 / §7 / §8），非仅本节附录说明。提交 **Codex 技术终审**。

| # | 原文档表述（有误） | 真实源码事实 | 修订位置 |
|---|---|---|---|
| S1 | 主动断开"跨 Activity 重建保持，不立即自动连；仅新进程冷启动才再尝试""除非用户清除了配对或显式退出" | `DisconnectedByUser` 为**内存态**（`ConnectionRepository`），进程存活时抑制自动连；进程死亡后 `intent` 复位 `Idle`，冷启动按上次设备自动重连。文档虚构了"显式退出"持久态 | §4.1、§4.3 |
| S2 | 权限缺失"不阻断蓝牙连接意图" | `onPermissionRequired()` 将 `ConnectionIntent` **复位为 `Idle`**（`ConnectionRepository.kt:63-69`），非保留；`onResume` 是"从头重新接线"而非"续接" | §4.4 |
| S3 | "`AncsConnectionState.label` 当前为英文" | 实为**混合中英**：`Idle/Connecting/Ready/Failed/Disconnected/Discovering/Subscribing` 仍英文；`蓝牙已关闭/需要附近设备权限/重连等待中` 已中文 | §4.6 |
| S4 | （隐含）服务 `onStartCommand` 已有"Active 则跳过"守卫 | 实测 `onStartCommand` **无此守卫**，始终 `beginConnection()`→`connectNow()`；`connectNow` 在 `intent=Active` 时会 `transport.close()` 重连——双连接风险需 P1.2 新增守卫（已写入 §4.4 设计） | §4.4（设计新增） |

**待 Codex 技术终审确认**：上述 S1–S4 为 WorkBuddy 源码核查结论，正文已同步修正；若 Codex 终审另有独立发现的矛盾，发回 WorkBuddy 合并修正后再判定通过。终审通过前**不修改源码**。

---

## 12. Codex 最终收口记录（2026-10-29）

已删除无需求字段，拆开 Android 适配与纯 Kotlin 决策，明确会话级主动断开、POST_NOTIFICATIONS 解耦、状态分层和失败计数重置规则。技术终审：**PASS**。

