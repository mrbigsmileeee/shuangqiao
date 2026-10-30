# 双桥 P0.5：连接可靠性与后台连接基础 — 设计

> 状态：待 Codex 验收 ｜ 里程碑：P0.5（修 G2/G4，建立后台连接基础）
> 依据：P0 真机联调实测 FAIL（2026-10-27）+ Apple ANCS Specification
> 上游：P0 已签收（连接 / 服务发现 / 串行订阅 / 接收原始事件 / 断开重连 全部 PASS）
> 下游：为 P1（取属性 / OTP 识别 / 一键复制）提供稳定连接底座

---

## Intent

P0 证明了 ANCS 链路能跑通，但真机联调同时暴露了**两个连接可靠性缺陷**和**一个架构缺口**：

| 编号 | 现象 | 实测证据 | 后果 |
|---|---|---|---|
| **G2** | Android 关闭蓝牙后，App 状态**仍显示 `Ready`** | `svc bluetooth disable` 后栈侧 `GATT_Disconnect: conn_id=310`、`killBluetoothProcess: Calling System.exit`、`BLE_TURNING_OFF entered`，但 `onConnectionStateChange` **从未回调** | 用户看到"已连接"，实际一条通知都收不到 —— **静默失效** |
| **G4** | 蓝牙重开后**不会自动重连** | `svc bluetooth enable` 后观察 20 秒无任何动作；`AncsGattClient.connectGatt` 第三参 `autoConnect=false`，且全文件无 `retry`/`reconnect`/`delay` 逻辑 | 必须用户手动点「连接」 |
| **架构缺口** | **无前台服务**，GATT 由 Activity 进程持有 | `grep -rln "ForegroundService\|WorkManager\|JobScheduler"` **零命中**；`MainViewModel.onCleared()` 里调 `client.disconnect()` | Activity 销毁即断连；息屏/切后台被回收即永久断开 |

P1 要做「向 Control Point 发请求 → 等 Data Source 回属性」的多往返交互，
**连接不稳会让 P1 联调反复失败**，因此必须在进入 P1 正文工作之前先修好连接。

本阶段的目标不是"把功能做多"，而是**把连接这件事做得可预测、可观测、活得久**。

## Goal

1. 蓝牙关闭 → **2 秒内**界面状态变为「蓝牙已关闭」，**不再显示 `Ready`**。
2. 蓝牙开启 → **无需用户点击**，**20 秒内**自动回到 `Ready`。
3. 远端断开 / GATT 失败 → 按**可观测的指数退避**自动重连；**任意时刻仅一个重试计时器、一个活跃 GATT**。
4. Activity 退到后台或被划掉 → **前台服务存活，连接保持**。
5. 用户主动断开 → **60 秒内不得自动重连**，并停止前台服务。
6. 建立**连接意图**（用户是否希望保持连接）的显式模型，区分「用户主动断开」与「意外断开」。
7. 为 ANCS 事件补充 **`isPreExisting` 语义**，并明确 **uid 只在当前 ANCS 会话内唯一**，不得跨重连去重。
8. 全链路**不落盘**：设备地址、连接状态、日志只在进程内存中存活。

## Non-goals（P0.5 明确不做）

- ❌ **Android 开机自启 / 重启后自动恢复** —— 明确留给 **P3**，本阶段**不声称完成**。
- ❌ **通知正文取回、OTP 识别、一键复制** —— 属 P1，本阶段只做连接底座。
- ❌ **历史通知是否展示** —— P0.5 只建立 `isPreExisting` **模型与测试**，
  **展示策略由 P1 决定**（P1 计划中已按 pre-existing 位过滤，不在本阶段实现）。
- ❌ 多设备并发连接 —— 仍为单 iPhone。
- ❌ 云端、数据库、通知历史、微信/QQ 过滤 —— 属 P2/P3。
- ❌ 前台服务的完整产品形态（多设备、通知分类、开机自启、电池优化白名单） —— 本阶段只做**最小保活**。

---

## 关键设计决定（Codex 指定，本设计照此展开）

### 决定 1：自建可观测退避，**不**依赖 `autoConnect=true`

`autoConnect=true` 在不同 ROM 上行为不一致（部分厂商 ROM 静默失败、部分无限重连），
且**状态不可观测**——App 不知道系统到底在不在重连。

因此：

- **首次连接**与**每一次显式重试**都用 `connectGatt(autoConnect = false, ...)`。
- 由 App 自己维护退避序列并显式调用 `connectGatt`，**每次重连都产生一条可观测的日志与状态**。

**退避序列**：`1s → 2s → 4s → 8s → 16s → 32s → 60s`（**封顶 60s**），每次叠加 **0–20% 抖动**。
到达 `Ready` 后计数**清零**。

### 决定 2：前台服务拥有连接生命周期，Activity 不再拥有 GATT

```
Activity / ViewModel                ConnectionRepository (进程级单例)
        │                                    │
        │ connect(intent) ──────────────────▶ │ 持有 AncsGattClient
        │                                    │ 持有 StateFlow<AncsConnectionState>
        │                                    │ 持有内存日志
        │                                    │
        ▼                                    ▼
   AncsConnectionService (前台服务)
        │ startForeground(connectedDevice)
        │ onStartCommand(START_NOT_STICKY)
        ▼
   持有 ConnectionRepository 引用（目标设备地址只留进程内存）
```

- 前台服务**从用户可见的 Activity 启动**（Android 12+ 后台启动 FGS 的限制要求）。
- `foregroundServiceType = "connectedDevice"`；声明 `FOREGROUND_SERVICE` 与
  `FOREGROUND_SERVICE_CONNECTED_DEVICE`（Android 14+ 强制）。
- **Activity 销毁不得断开连接**——移除 `MainViewModel.onCleared()` 中的 `client.disconnect()`。
- `ConnectionRepository` 放在**服务与 Activity 同进程**（同一 Application 容器），
  用 `Application` 持单例，或用 `Service.onCreate()` 初始化并由 Activity 绑定。
  **推荐**：`Application` 持单例 + `Service` 启动时确保已初始化。

> **修正（2026-10-27，独立审查 BLOCKER-3）**：Repository **不能**直接依赖具体的 `AncsGattClient`。
> 现状：`AncsGattClient` 是 **final 具体类**，内部私有持有 `BluetoothGatt` / `BluetoothGattCallback` / StateFlow / 日志，
> 且成功、失败、断开**只更新它自己的 StateFlow**，没有任何地方会回调 Repository。
> 后果：① fake 无法注入 → 状态机无法单测；② **真机断链时 Repository 收不到事件** → 不安排退避 → 真机永不重连。
>
> 因此引入**传输边界接口 `AncsGattSession`**（`AncsGattClient` 实现它）：
> `phase`（会话阶段）+ `events`（`Ready`/`Disconnected(reason)`/`Failed(reason)`/`Notification(event)` 一次性事件流）
> + `connect(address)` / `close()` / `hasActiveGatt()`。
> **重连状态机只由 `ConnectionRepository` 一家持有**；
> `AncsGattClient` **不得**再自行维护任何「是否需要重连」一类的策略状态，只负责建立/关闭会话并向上抛事件。

> **修正（2026-10-27，独立审查 HIGH-1）**：Android 14+（targetSdk 36）对 `connectedDevice` 类型前台服务，
> **除声明 `FOREGROUND_SERVICE_CONNECTED_DEVICE` 外，还必须满足运行时前置条件**——本项目对应 **`BLUETOOTH_CONNECT` 已授予**。
> 仅在 Manifest 声明权限**不够**：用户在选好设备后撤销权限，服务启动时 `startForeground()` 可能抛 `SecurityException`。
> 因此：**启动服务前 + `startForeground()` 前各复核一次**；权限缺失时**不创建 GATT**、状态转「需要附近设备权限」、**不得崩溃**。

> **修正（2026-10-27，独立审查 HIGH-3）**：**Service 是连接命令的唯一入口**。
> Activity 只发送「连接 / 断开」命令（命令 Intent **不含地址**），由 Service 在 **`startForeground()` 成功之后**调用 `repository.connect()`。
> 顺序铁律：`startForeground()` 成功 → 再 `connect()`；反之会在 `startForeground` 抛异常时留下一个无人管理的 GATT。
> 职责归属：谁调 `connect()` / 谁调 `disconnectByUser()` / 谁 `stopSelf()`（仅 `DisconnectedByUser`）/ 谁更新前台通知（订阅 `repository.state`）/ 启动失败谁关闭 GATT —— **全部是 Service**。

### 决定 3：连接意图（Connection Intent）显式建模

必须能区分两种"断开"：

| 断开类型 | 语义 | 退避重连 |
|---|---|---|
| **用户主动断开** | 用户点了「断开」 | **不重连**，取消计时器，停止前台服务 |
| **意外断开** | 远端关闭、GATT 失败、蓝牙被关 | 走退避重连 |

纯 Kotlin 模型 `ConnectionIntent`：

```kotlin
sealed interface ConnectionIntent {
    data object Idle : ConnectionIntent                    // 用户未表达连接意图
    data class Connecting(val deviceAddress: String) : ConnectionIntent
    data class Active(val deviceAddress: String) : ConnectionIntent
    data object DisconnectedByUser : ConnectionIntent       // 用户主动断开，终止态
}
```

> `deviceAddress` 只存在于**当前进程内存**，不写数据库、不写 SharedPreferences、不写日志、不写文档。

### 决定 4：蓝牙开关监听

注册 `BluetoothAdapter.ACTION_STATE_CHANGED`：

| 广播状态 | 动作 |
|---|---|
| `STATE_TURNING_OFF` / `STATE_OFF` | **立即**关闭当前 GATT、**取消重试计时器**、状态置 `BluetoothOff`、**前台服务继续运行**（通知内容改为「蓝牙已关闭」）、**不发起重连** |
| `STATE_TURNING_ON` / `STATE_ON` | 若**用户连接意图仍有效**（`ConnectionIntent` 不是 `Idle` 也不是 `DisconnectedByUser`）→ **1 秒后**直接重连 |

> 「1 秒后」是刻意留的缓冲：蓝牙刚 `STATE_ON` 时协议栈往往还没完全就绪，立刻 `connectGatt` 高概率失败。

> **修正说明（2026-10-27，Codex 复核后）**：蓝牙关闭时**不停止前台服务**。
> 原设计在此处写「停止前台服务」是错的——`ACTION_STATE_CHANGED` 的**动态广播接收器必须注册在 Service 上**
> （动态注册的接收器生命周期跟随其注册 Context；若注册在 Activity 上，Activity 一销毁就收不到蓝牙开关事件，
> 蓝牙重开时无法自动恢复，G4 修复会失效）。
> 若蓝牙关闭即停服务，接收器随服务一起消失，同样收不到 `STATE_ON`。
> 正确做法：**服务继续运行**，前台通知内容改为「蓝牙已关闭」，仅**用户主动断开**才 `stopSelf()`。
> 副作用检查：蓝牙关闭期间服务仍在前台，属 Android 允许的常态（前台服务不要求蓝牙可用）；
> 通知不显示设备信息，符合最小化原则。

### 决定 5：可测试性分层 —— 纯 Kotlin 承载全部判定

| 层 | 纯 Kotlin（可 JVM 单测） | Android（只做胶水） |
|---|---|---|
| 退避计算 | `ReconnectBackoff` | 定时器调度 |
| 蓝牙状态映射 | `BluetoothPowerState.of(adapterState)` | 广播接收 |
| 连接意图 | `ConnectionIntent` 状态机 | 转发用户操作 |
| 事件语义 | `NotificationSourceEvent.isPreExisting` | — |
| 状态文案 | `AncsConnectionState.label` | 渲染 |

Android 层**只负责**：广播、服务生命周期、GATT 调用、UI 渲染。
所有**分支判定**都在纯 Kotlin 里，因此 `ReconnectBackoff`、状态映射、意图状态机
都能在 `:app:testDebugUnitTest`（JVM，无需真机）里穷举覆盖。

---

## 状态模型

### `AncsConnectionState` 扩展

```kotlin
sealed interface AncsConnectionState {
    val label: String
    val isTerminal: Boolean get() = false

    data object Idle : AncsConnectionState            // label = "Idle"
    data object Connecting : AncsConnectionState      // label = "Connecting"
    data object DiscoveringServices : AncsConnectionState
    data object Subscribing : AncsConnectionState
    data object Ready : AncsConnectionState           // label = "Ready"

    data class BluetoothOff : AncsConnectionState {   // ← 新增：蓝牙已关闭
        override val label = "蓝牙已关闭"
    }
    data class WaitingToRetry(                        // ← 新增：退避等待中
        val attempt: Int,
        val delayMillis: Long,
    ) : AncsConnectionState {
        override val label = "重连等待中（第 $attempt 次，${delayMillis / 1000}s 后）"
    }
    data class Failed(val message: String) : AncsConnectionState
    data class Disconnected(val reason: String) : AncsConnectionState
}
```

> `BluetoothOff` 与 `Failed`/`Disconnected` 的区别很重要：
> `Failed`/`Disconnected` 是**连接层**的失败，`BluetoothOff` 是**环境层**的前置条件不满足，
> 二者的恢复路径不同（前者走退避，后者等 `STATE_ON` 广播）。

### 事件语义扩展

```kotlin
data class NotificationSourceEvent(
    val eventId: Int,
    val eventFlags: Int,
    val categoryId: Int,
    val categoryCount: Int,
    val notificationUid: Long,
) {
    /** ANCS EventFlags bit2 (0x04) = Pre-existing：该通知在订阅前就已存在。 */
    val isPreExisting: Boolean get() = (eventFlags and 0x04) != 0
}
```

**uid 语义边界（必须写死在代码注释里）**：

- uid 由 iPhone 分配，**只在当前 ANCS 会话内唯一**。
- 实测（P0 第二轮）：每次重连，iPhone 都从 **uid = 0** 重新编号。
- 因此 **uid 不能作为跨重连的去重主键**，也**不得写入数据库或持久化存储**。
- P0.5 **只建立模型与测试**；**历史通知是否展示由 P1 策略决定**
  （P1 计划已规定：pre-existing 事件不入队、不触发属性请求）。

---

## 退避策略

```kotlin
class ReconnectBackoff(
    private val baseDelaysMillis: List<Long> = DEFAULT_DELAYS,
    private val jitterRatio: Double = 0.20,
    private val random: () -> Double = { Math.random() },   // 注入以便单测
) {
    fun nextDelayMillis(): Long   // 状态方式：内部自己推进 attempt，调用方不传 attempt
    fun reset()
    val attempt: Int              // 只读暴露，供 WaitingToRetry(attempt, delay) 渲染
}
```

> **修正（2026-10-27，独立审查 MEDIUM-1 + Codex 决定）**：原设计是**纯函数式** `delayMillisFor(attempt)`，
> 由 Repository 自己维护并递增 attempt。独立审查指出这会形成**两个事实来源**
> （Repository 一份 attempt、`ReconnectBackoff` 内部再一份），实现者极易跳号、重复计数，
> 或让 `WaitingToRetry.attempt` 与实际延迟不一致。
> **统一为状态方式 `nextDelayMillis()`**：`ReconnectBackoff` 是 attempt 的**唯一持有者**，
> Repository **不得**再维护第二份计数，只能读 `backoff.attempt` 用于渲染。
> 该决策同时简化了设计文档「场景 C」时序图（见下）。

| 项 | 值 |
|---|---|
| 基础序列 | `1000, 2000, 4000, 8000, 16000, 32000, 60000` ms |
| 封顶 | 60000 ms（第 7 次及以后恒为 60s） |
| 抖动 | `delay × (1 + random() × 0.20)`，即 **+0–20%** |
| 整数化 | `floor` 后取整；**抖动后仍不超过 60s 的量级上限策略**（封顶项不再叠加抖动，避免超过 60s 上限约定） |
| `reset()` | 到达 `Ready` 时调用，`attempt` 归零 |

> **封顶项的抖动处理**：第 7 次起基础延迟已是 60s。为严格守住「最长等待不超过 60s」的约定，
> **封顶项不加抖动**；只有前 6 项加抖动。这样最坏等待恒为 60s。

**为什么加抖动**：多台设备 / 多个 App 同时重连时，固定退避会造成"惊群"，在协议栈上形成周期性尖峰。
0–20% 的小幅抖动足以打散相位，又不会让用户体验到明显延迟。

**可观测性要求**：每次退避必须产生一条**脱敏**日志与一个 `WaitingToRetry` 状态：

```
[I] conn.repo Disconnected reason=REMOTE_CLOSED
[W] conn.repo ScheduleRetry attempt=1 delayMs=1100
```

（`reason` 只允许取自固定枚举；**不记录设备地址**。）

---

## 模块设计

### 1. `BluetoothPowerState`（纯 Kotlin）

```kotlin
enum class BluetoothPowerState { On, TurningOn, Off, TurningOff, Unknown }

object BluetoothPowerMapper {
    fun map(adapterState: Int): BluetoothPowerState   // 复用 BluetoothAdapter 常量
}
```

映射依据 `BluetoothAdapter` 的 `STATE_ON(12) / STATE_TURNING_ON(11) / STATE_OFF(10) / STATE_TURNING_OFF(13)`。
**测试时不得直接引用 Android 常量**（JVM 单测里这些常量不可用），
因此在纯 Kotlin 侧**定义镜像常量**（`12/11/10/13`）并加注释说明其与 `BluetoothAdapter` 一致。

### 2. `ConnectionRepository`（进程级单例）

```kotlin
class ConnectionRepository(
    private val clientFactory: (Context) -> AncsGattClient,
    private val backoff: ReconnectBackoff,
    private val scope: CoroutineScope,
) {
    val state: StateFlow<AncsConnectionState>
    val logs: StateFlow<List<AncsLogEntry>>
    val intent: StateFlow<ConnectionIntent>

    fun connect(context: Context, deviceAddress: String)
    fun disconnectByUser()
    fun onBluetoothStateChanged(powerState: BluetoothPowerState)
    fun onGattDisconnected(reason: DisconnectReason)
    fun onReady()
}
```

**不变式（必须在代码注释与单测中固化）**

| # | 不变式 |
|---|---|
| I1 | 任意时刻**至多一个**活跃 `BluetoothGatt`（新建前必先 `close()` 旧的） |
| I2 | 任意时刻**至多一个**重试计时器；新计时器必然取消旧计时器 |
| I3 | `disconnectByUser()` 后 **60 秒内不得**发起任何连接尝试 |
| I4 | `BluetoothOff` 状态下**不得**发起连接尝试，也**不得**安排重试 |
| I5 | `Ready` 到达时 `backoff.reset()`，且**不**安排任何重试 |
| I6 | `WaitingToRetry` 期间再次断开 → **不**叠加新的计时器，沿用当前计时器 |
| I7 | 日志与状态中**永不出现**设备地址 |

### 3. `AncsConnectionService`（前台服务）

```kotlin
class AncsConnectionService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 启动/保持前台通知
        // 目标设备地址只存在于 ConnectionRepository 的进程内存，Intent 不携带
        return START_NOT_STICKY
    }
}
```

| 项 | 值 |
|---|---|
| `startForeground` 类型 | `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE`（API 29+ 分支需判版本） |
| 通知渠道 | **低打扰**（`IMPORTANCE_LOW`），无声音、无震动 |
| 通知内容 | **只显示连接状态**（如「双桥：已连接」/「双桥：连接中」/「双桥：等待重连」/「双桥：蓝牙已关闭」）；**不含** iPhone 名称、地址、通知正文、OTP |
| Intent extras | **不携带设备地址**。`EXTRA_DEVICE_ADDRESS` 在 P0.5 **删除**；目标设备只存于 `ConnectionRepository` 的进程内存 |
| 返回值 | `START_NOT_STICKY` —— 服务被系统回收后**不重投** Intent（避免重投意味着地址必须进 Intent，与「设备地址不落盘」冲突）。进程被杀后的自动恢复留给 **P3**，本阶段不声称完成 |
| 停止时机 | **仅**用户主动断开（`ConnectionIntent.DisconnectedByUser`）时 `stopSelf()`；**蓝牙关闭不停服务**（见「决定 4」的修正说明） |

> **权限清单（P0.5 新增到 Manifest）**
> ```xml
> <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
> <uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
> <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
> ```
> `POST_NOTIFICATIONS` 在 **API 33+ 必须运行时申请**。
>
> **事实修正**：当前 `app/src/main/AndroidManifest.xml` **没有**声明 `POST_NOTIFICATIONS`，
> 因此此前验收回执中「`POST_NOTIFICATIONS` 已授予」的表述**不成立**，已在
> `docs/testing/ancs-hardware-checklist-result-2026-10-27.md` 中改正。
> P0.5 补上声明后，**必须重新真机验证**（API 33+ 运行时弹窗 → 允许 → 通知可见）。

### 4. Activity / ViewModel 迁移

| 现状 | 迁移后 |
|---|---|
| `MainViewModel` 直接 `new AncsGattClient(application)` 并持有 | 改为**只读** `ConnectionRepository`（进程级单例）的 `state`/`logs`/`intent` |
| `MainViewModel.onCleared()` 调 `client.disconnect()` | **删除**该调用 —— Activity 销毁**不得**断开连接 |
| `MainActivity` 点「连接」→ `viewModel.connect(address)` | 点「连接」→ **启动前台服务并发送「连接」命令**（命令 Intent 不含地址；Service 在 `startForeground()` 成功后调 `repository.connect()`） |
| `MainActivity` 点「断开」→ `viewModel.disconnect()` | 点「断开」→ **发送「断开」命令** → Service 调 `repository.disconnectByUser()`（**取消重试 + 停服务**） |
| 状态渲染 | 新增 `BluetoothOff` 文案；`WaitingToRetry` 显示「第 N 次重连，Xs 后」 |

> **修正（2026-10-27，独立审查 MEDIUM-2）**：UI 的「连接」按钮**不得**在所有状态下都可点。
> 原设想「`Idle`/`Connecting`/`Active` 都可点连接」会允许**正在连接时再次连接**、**已 Ready 时再次连接**、
> **退避恢复期间重启整个流程**——虽由 I1 保证先关旧 GATT，仍会造成无意义的断开重建并**干扰退避计数**。
> 状态策略写死如下（实现方不得自选）：
>
> | 状态 | 主操作 |
> |---|---|
> | `Idle` / `DisconnectedByUser` | 可点「连接」 |
> | `Connecting` / `DiscoveringServices` / `Subscribing` | **禁用** |
> | `Active` / `Ready` | 主操作是「断开」，不给「再连一次」 |
> | `WaitingToRetry` | 「立即重试」或「断开」；**不得**启动第二个计时器 |
> | `BluetoothOff` | 「连接」禁用，提示先开启蓝牙 |

---

## 数据流时序

### 场景 A：用户关闭蓝牙（G2 修复）

```
用户            Android 系统          ConnectionRepository        Service
 │                 │                        │                    │
 │ 关闭蓝牙 ──────▶ │                       │                    │
 │                 │ ACTION_STATE_CHANGED   │                    │
 │                 │ state=TURNING_OFF ─────▶│                    │
 │                 │                        │ ① close 当前 GATT  │
 │                 │                        │ ② 取消重试计时器   │
 │                 │                        │ ③ state=BluetoothOff
 │                 │                        │ ④ intent 保持有效   │
 │                 │                        │ ⑤ 服务不停，通知改为
 │                 │                        │   「蓝牙已关闭」     │
 │  UI 显示「蓝牙已关闭」（< 2s）                                  │
 └─ 接收器注册在 Service 上，不随 Activity 销毁而失效 ─────────────┘
```

### 场景 B：蓝牙重新开启（G4 修复）

```
Android 系统          ConnectionRepository
 │  ACTION_STATE_CHANGED
 │  state=ON ─────────▶│ ① intent 仍有效？
 │                      │ ② 延迟 1s
 │                      │ ③ connectGatt(autoConnect=false)
 │                      │ ④ Connecting → DiscoveringServices → Subscribing → Ready
 │                      │ ⑤ backoff.reset()
 │  UI 显示「Ready」（< 20s，无需用户点击）
```

### 场景 C：远端断开（退避重连）

```
iPhone                ConnectionRepository
 │ 断开 GATT ─────────▶│ ① onGattDisconnected(REMOTE_CLOSED)
 │                      │ ② 关闭旧 GATT
 │                      │ ③ delay = backoff.nextDelayMillis()   ← attempt 由 backoff 内部推进
 │                      │ ④ state = WaitingToRetry(backoff.attempt, delay)
 │                      │ ⑤ 安排唯一计时器
 │   … delay 到期 …    │
 │                      │ ⑥ connectGatt(autoConnect=false) → … → Ready
 │                      │ ⑦ backoff.reset()
```

> 注意 ④：`WaitingToRetry` 的 attempt **读** `backoff.attempt`，Repository 不另存一份（单一事实来源）。

### 场景 D：用户主动断开（I3）

```
用户        ConnectionRepository        Service
 │ 点「断开」 ─▶│ ① intent = DisconnectedByUser
 │              │ ② 取消重试计时器
 │              │ ③ close GATT
 │              │ ④ state = Disconnected("requested by user")
 │              │ ⑤ stopSelf() ─────────▶│ 停前台服务
 │  60 秒内不得有任何连接尝试（I3）
```

---

## 安全与隐私边界

| 规则 | 说明 |
|---|---|
| **设备地址不落盘** | 只保存在 `ConnectionRepository` 的**当前进程内存**；**不写数据库 / SharedPreferences / 文件 / 日志 / 文档**，**也不进 Intent extras**（因此服务无法被 Intent 重投恢复，见下一行） |
| **设备地址不进日志** | 日志中**永不出现** MAC；只允许 `uid`/`state`/`attempt`/`delayMs`/`reason`/`attr`/`len` 等键。**现存违规需在 P0.5 修掉**：`AncsGattClient.kt` 当前有 `log("Connecting to ${device.address}")`（独立审查 HIGH-2 实测确认），会把 MAC 写进内存日志环、进而出现在 UI 上 —— 必须删除，且后续任何日志都不得拼接地址 |
| **不自动恢复（进程被杀 / 开机）** | P0.5 **不做**开机自启，也**不做**进程被杀后的自动恢复。因为「地址不落盘 / 不进 Intent」与「重投 Intent 恢复连接」无法同时严格成立，**P0.5 取隐私优先**：服务返回 `START_NOT_STICKY`，进程被系统回收后不自动恢复，需用户重新打开 App 发起连接（属 **P3**，本阶段不声称完成） |
| **前台通知最小化** | 只显示连接状态；**不含** iPhone 名称、地址、正文、OTP |
| **无正文、无 OTP** | P0.5 不涉及通知内容，不引入任何内容处理逻辑 |
| **日志上限** | 沿用 P0 的 200 条内存环形缓冲，**不持久化** |

---

## 异常处理矩阵

| 场景 | 处理 | 用户可见结果 |
|---|---|---|
| 蓝牙关闭 | 关 GATT、取消重试、状态 `BluetoothOff`、**服务不停**（通知改「蓝牙已关闭」） | 2 秒内显示「蓝牙已关闭」 |
| 蓝牙开启且意图有效 | 1 秒后重连 | 20 秒内回到 `Ready` |
| 蓝牙开启但用户已主动断开 | **不重连** | 保持 `Disconnected` |
| 远端断开 | 退避重连 | 「重连等待中（第 N 次，Xs 后）」 |
| GATT 打开失败 | 计入退避，重试 | 同上 |
| 退避期间再次断开 | **不叠加计时器**（I6） | 沿用当前等待 |
| 重试达到 `Ready` | `backoff.reset()`，不再安排重试 | `Ready` |
| 用户主动断开 | 取消重试、停服务 | `Disconnected`，60 秒内无尝试 |
| 前台服务被系统回收 | **不重投 Intent**（`START_NOT_STICKY`）；进程内状态一并丢失，用户需重新打开 App 发起连接（属 P3） | 状态回到 `Idle`，需用户重新连接 |
| Activity 被划掉 | 服务存活，连接保持 | 通知显示连接状态 |
| 权限被撤销 | 停止服务、状态提示 | 不发起连接 |

---

## P0.5 真机验收清单

**前置**：Android 设备（魅族 21 Pro / Android 16）、iPhone 已系统配对、安装新 APK。

| # | 步骤 | 期望 |
|---|---|---|
| 1 | App 连接到 `Ready` | 状态 `Ready`，前台服务通知出现且**只显示连接状态** |
| 2 | `adb shell svc bluetooth disable` | **2 秒内**状态变为「蓝牙已关闭」，**不再是 `Ready`**；连接关闭；不再安排重试 |
| 3 | `adb shell svc bluetooth enable` | **无需点击**，**20 秒内**自动回到 `Ready` |
| 4 | 在 iPhone 上关闭蓝牙 / 重新打开 | 状态正确变化，不崩溃 |
| 5 | 反复制造连接失败（如 iPhone 远离） | 观察日志出现**递增**的重试间隔（1→2→4→8→16→32→60s，含抖动）；**无并发多 GATT**（日志中 `connect` 与 `close` 严格配对） |
| 6 | Home 键退到后台 / 从最近任务划掉 App | **前台服务仍在**，通知可见，连接保持 `Ready` |
| 7 | 点「断开」后等待 60 秒 | **60 秒内没有任何自动重连尝试**；前台服务停止，通知消失 |
| 8 | 重连后观察事件 | pre-existing 事件带 `isPreExisting = true`（flags bit2 置位）；**不**被 P1 误判为实时新通知（只验模型与日志，不验 P1 展示） |
| 9 | `POST_NOTIFICATIONS` 运行时弹窗 | 允许后前台服务通知可见；**拒绝**时前台服务仍能运行（Android 13+ 允许 FGS 通知被拒） |
| 10 | 检查 App 私有目录与日志 | **无设备地址、无连接状态持久化**；日志中无 MAC |
| 11 | `adb shell am force-stop com.shuangqiao.ancsdetector` 后重开 | 进程被杀，**不应**声称"自动恢复"——P0.5 不做开机自启，此项仅确认**没有**错误地恢复 |

> 验收记录写入 `docs/testing/p0-5-connection-reliability-result-<date>.md`，
> **不记录**设备地址、设备名称、MAC、序列号、通知正文、验证码。

## 风险与开放问题

| # | 风险 / 问题 | 处置 |
|---|---|---|
| R1 | 部分国产 ROM 对 `connectedDevice` 类型 FGS 有额外限制（魅族 Flyme 需实测） | 已知 App 在后台存活过（本次 P0 联调）；Task 4 需在真机验证；若受限，降级为 `dataSync` 或申请电池优化白名单（P2） |
| R2 | ~~`START_REDELIVER_INTENT` 重投的 Intent 中含设备地址~~ **已消解**（2026-10-27 修正） | 改为 `START_NOT_STICKY` + Intent **不携带地址**，两条约束不再冲突；代价是失去进程被杀后的自动恢复（转 P3），见「安全与隐私边界」 |
| R3 | 退避上限 60s 对"用户明确希望重连"的场景偏长 | 用户主动点「连接」**立即**重试（不走退避）；退避只用于**意外**断开 |
| R4 | 60s 封顶项不加抖动，惊群风险略高 | 封顶期的重连是长尾场景，影响可接受；如后续需要可改为封顶项加**负向**抖动 |
| R5 | 息屏/doze 下系统可能限制 BLE 行为 | P0 实测熄屏 13 分钟连接未断；长时（30 分钟）在 P1/P3 继续观察 |
| R6 | `isPreExisting` 只解决"识别"，不解决"展示" | 展示策略明确归 P1；P0.5 不越界实现 |
