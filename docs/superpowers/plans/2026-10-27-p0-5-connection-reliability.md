# 双桥 P0.5 连接可靠性与后台连接基础 — 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 修复 P0 真机联调暴露的 G2（蓝牙关闭后状态仍显示 `Ready`）与 G4（蓝牙重开后不自动重连），并补上前台服务与进程级 `ConnectionRepository`，让 Activity 销毁不再断开连接，为 P1 的属性请求交互提供稳定底座。

**Architecture:** 全部**分支判定**下沉到不依赖 Android SDK 的纯 Kotlin 包（`bluetooth` 里的 `ReconnectBackoff` / `BluetoothPowerState` / `ConnectionIntent`），用 JVM 单测穷举覆盖；Android 层只做胶水——广播接收、前台服务生命周期、GATT 调用、UI 渲染。连接由进程级单例 `ConnectionRepository` 持有，前台服务 `AncsConnectionService` 拥有连接生命周期并返回 `START_NOT_STICKY`。

**Tech Stack:** AGP 9.4.1 内置 Kotlin，Android SDK 36，Gradle 9.8，JUnit 4，Kotlin Coroutines（`StateFlow`），`tools/build-i.ps1`（全量隔离到 I 盘）。

**Spec:** `docs/superpowers/specs/2026-10-27-p0-5-connection-reliability-design.md`

**必须先知道的三个事实**
- P0 真机 FAIL：G2 关闭蓝牙后 App 状态**卡在 `Ready`**（`onConnectionStateChange` 在蓝牙进程被 kill 时**不会**回调）；G4 蓝牙重开**不自动重连**（`connectGatt` 的 `autoConnect=false` 且无任何重试逻辑）。
- 全项目**无**前台服务 / WorkManager / JobScheduler（`grep` 零命中）；`MainViewModel.onCleared()` 会 `client.disconnect()`，Activity 销毁即断连。
- `app/src/main/AndroidManifest.xml` **未声明** `POST_NOTIFICATIONS`，此前验收回执中「POST_NOTIFICATIONS 已授予」的表述**不成立**，本阶段补声明后须重新真机验证。

---

## Global Constraints

- **禁止写入 C 盘**：工程文件、Gradle 缓存、Android 用户目录、临时文件一律落 I 盘；工具临时目录用本项目 `work/`。
- 所有 Gradle 命令**必须**经 `powershell -File tools/build-i.ps1 -Task test|build|verify`
  （脚本已把 `HOME`/`USERPROFILE`/`TMP`/`TEMP`/`GRADLE_USER_HOME`/`ANDROID_USER_HOME`/`ANDROID_SDK_HOME` 全部指向项目 `work\env`，
  并使用已知干净 PATH，避免主机 PATH 中多余引号导致 Gradle 测试 JVM 启动失败）。**不得**直接调用 `gradle`。
- `minSdk = 26`，`compileSdk = 36`，`targetSdk = 36`。
- **只用 `connectGatt(autoConnect = false, ...)`**。`autoConnect = true` **禁止**使用（行为在不同 ROM 上不可预测且状态不可观测）。
- **设备地址永不落盘**：不写数据库、不写 SharedPreferences、不写文件、**不写日志**、不写文档；**也不写进 Intent extras**，只保存在 `ConnectionRepository` 的当前进程内存。
- **前台服务通知只显示连接状态**：不含 iPhone 名称、地址、通知正文、OTP；使用**低打扰**渠道。
- **不做开机自启 / 重启后自动恢复**（属 P3）。服务返回 `START_NOT_STICKY`，**进程被系统回收后不自动恢复**（地址不进 Intent 就无法通过重投恢复，两条约束无法同时严格成立，**P0.5 取隐私优先**）；不得在文档或提交信息中宣称"重启后自动恢复"或"进程被杀后自动恢复"。
- **P0.5 只建 `isPreExisting` 模型与测试**，历史通知是否展示由 **P1** 决定，本阶段不实现展示策略。
- 不做：通知正文取回、OTP 识别、一键复制、多设备、云端、数据库、通知历史、微信/QQ 过滤。
- 一次只推进一个 Task；每个 Task 结束提交一次，commit message 用中文描述做了什么。

---

## Review Focus

自检与评审时重点看这 9 条：

1. **退避序列必须严格是** `1s/2s/4s/8s/16s/32s/60s`，**封顶 60s**；抖动 **+0–20%**；**封顶项不加抖动**（保证最坏等待恒为 60s）。
2. **任意时刻至多一个活跃 GATT、至多一个重试计时器**；新建 GATT 前必须先 `close()` 旧的。
3. **用户主动断开后 60 秒内不得有任何连接尝试**，且必须停止前台服务。
4. **蓝牙关闭（`STATE_TURNING_OFF`/`STATE_OFF`）必须立即**关 GATT、取消重试、置 `BluetoothOff`；`BluetoothOff` 状态下**不得**发起连接或安排重试。**但前台服务不得停止**（接收器注册在 Service 上，服务停了就收不到 `STATE_ON`，G4 修复会失效）；前台通知内容改为「蓝牙已关闭」，仅用户主动断开才停服务。
5. **Activity 销毁不得断开连接**——必须删除 `MainViewModel.onCleared()` 中的 `client.disconnect()`。
6. **日志与状态中永不出现设备地址/MAC**；`reason` 只能取自固定枚举。
7. **`isPreExisting` 必须来自 eventFlags bit2 (`0x04`)**；**uid 不得当作跨重连去重主键**，代码注释里要写死这条边界。
8. **纯 Kotlin 层不得 import 任何 Android SDK 类**——否则 JVM 单测跑不起来（`BluetoothAdapter` 常量要在纯 Kotlin 侧镜像定义并加注释）。
9. **不得声称"开机后自动恢复"**；验收记录与提交信息里措辞要准确。

---

## Task 1: 状态模型、事件 flags 语义与蓝牙电源状态映射

**Files:**
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/AncsConnectionState.kt`
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/ancs/NotificationSourceEvent.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/BluetoothPowerState.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/bluetooth/AncsConnectionStateTest.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/ancs/NotificationSourceEventTest.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/bluetooth/BluetoothPowerStateTest.kt`

**Interfaces:**
- Modifies: `AncsConnectionState` 新增 `BluetoothOff`（label = 「蓝牙已关闭」）与
  `WaitingToRetry(attempt: Int, delayMillis: Long)`（label = 「重连等待中（第 N 次，Xs 后）」）。
- Produces: `NotificationSourceEvent.isPreExisting: Boolean` —— `(eventFlags and 0x04) != 0`。
- Produces: `enum class BluetoothPowerState { On, TurningOn, Off, TurningOff, Unknown }`。
- Produces: `object BluetoothPowerMapper { fun map(adapterState: Int): BluetoothPowerState }` ——
  纯 Kotlin 侧**镜像定义** `STATE_ON=12 / STATE_TURNING_ON=11 / STATE_OFF=10 / STATE_TURNING_OFF=13`（与 `BluetoothAdapter` 一致，加注释说明），
  **不得** import `android.bluetooth.BluetoothAdapter`（JVM 单测不可用）。

- [ ] 写测试：`isPreExisting` 在 `eventFlags = 0x04` 时为 true；`0x14`（0x04|0x10）为 true；`0x10`（只有 NegativeAction）为 **false**；`0` 为 false；`0x15`（0x01|0x04|0x10）为 true。
- [ ] 写测试：**uid 不参与** `isPreExisting` 判定（换 uid 结果不变）——锁定语义边界。
- [ ] 写测试：`BluetoothPowerMapper.map(12) == On`、`map(11) == TurningOn`、`map(10) == Off`、`map(13) == TurningOff`、`map(99) == Unknown`、`map(-1) == Unknown`。
- [ ] 写测试：`AncsConnectionState.BluetoothOff.label` 精确等于「蓝牙已关闭」；`isTerminal` 的取值符合设计（`BluetoothOff` 不算终态，因为蓝牙开回来还能恢复）。
- [ ] 写测试：`WaitingToRetry(3, 4000).label` 精确等于「重连等待中（第 3 次，4s 后）」。
- [ ] 写测试（回归保护）：P0 已有的 `Idle`/`Connecting`/`Ready`/`Failed`/`Disconnected` label 不变。
- [ ] 运行定向测试，**确认新测试在实现前失败**（RED）。
- [ ] 实现三个文件。`NotificationSourceEvent` 的 KDoc 里写死：*uid 由 iPhone 分配，只在当前 ANCS 会话内唯一；实测每次重连从 0 重新编号，因此 uid 不可作跨重连去重主键*。
- [ ] 运行定向测试，**确认全部通过**（GREEN）。
- [ ] 运行 `powershell -File tools/build-i.ps1 -Task test`，确认全量单测通过。
- [ ] 提交：`feat(p0.5): 新增蓝牙电源状态映射与 pre-existing 事件语义`

---

## Task 2: 退避策略（纯 Kotlin，可注入随机源）

**Files:**
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/ReconnectBackoff.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/bluetooth/ReconnectBackoffTest.kt`

**Interfaces:**
- Produces: `class ReconnectBackoff(baseDelaysMillis: List<Long> = DEFAULT_DELAYS, jitterRatio: Double = 0.20, random: () -> Double = { Math.random() })`
  - `fun nextDelayMillis(): Long` —— **状态方式**：`ReconnectBackoff` **自己**维护 attempt 计数，调用一次推进一次并返回对应延迟；**调用方不得传入 attempt**。
  - `fun reset()` —— attempt 归零（`Ready` 时调用）。
  - `val attempt: Int` —— 只读暴露当前次数（供 `WaitingToRetry(attempt, delay)` 使用），**不是**入参。
- Produces: `companion object { val DEFAULT_DELAYS = listOf(1000L, 2000L, 4000L, 8000L, 16000L, 32000L, 60000L) }`

> **修正（2026-10-27，独立审查 MEDIUM-1 + Codex 决定）**：原设计同时存在「传入 attempt」与「内部 attempt」两个计数源
> （`delayMillisFor(attempt)` + 内部自增），实现者极易产生跳号、重复计数，或让 `WaitingToRetry.attempt` 与实际延迟不一致。
> **统一为单一事实来源：状态方式 `nextDelayMillis()`。**
> `attempt` 只由 `ReconnectBackoff` 持有并推进；`ConnectionRepository` **不得**再维护第二份 attempt，
> 只能读取 `backoff.attempt` 用于渲染状态。

**规则**

| 项 | 值 |
|---|---|
| 基础序列 | `1000, 2000, 4000, 8000, 16000, 32000, 60000` ms |
| 封顶 | 第 7 次及以后恒为 `60000` ms |
| 抖动 | 前 6 项：`floor(delay * (1 + random() * 0.20))`，即 +0–20% |
| **封顶项不加抖动** | 第 7 次起直接返回 `60000`，保证最坏等待恒为 60s |
| `attempt` 语义 | 由 `ReconnectBackoff` 内部持有；每次 `nextDelayMillis()` 推进 +1；`reset()` 归零 |
| 唯一调用方 | **只有 `ConnectionRepository` 可以调用 `nextDelayMillis()`**；其余任何类不得直接驱动退避 |

- [ ] 写测试：`random = { 0.0 }`（无抖动）时，连续调用 7 次依次为 `1000, 2000, 4000, 8000, 16000, 32000, 60000`。
- [ ] 写测试：`random = { 0.0 }` 时，第 8、9、20 次仍为 `60000`（封顶）。
- [ ] 写测试：`random = { 1.0 }`（最大抖动）时，第 1 次为 `1200`（1000 × 1.2），第 2 次为 `2400`，第 6 次为 `38400`。
- [ ] 写测试：`random = { 1.0 }` 时第 7 次**仍为 `60000`**（封顶项不加抖动 —— 本条最容易被实现错，务必覆盖）。
- [ ] 写测试：`random = { 0.5 }` 时第 1 次为 `1100`（1000 × 1.1）。
- [ ] 写测试（单一事实来源）：`attempt` **不作为入参**——`ReconnectBackoff` 的公开 API 中**不存在** `delayMillisFor(attempt)` 之类的重载（可读源码文本断言，防回退）。
- [ ] 写测试：首次调用 `nextDelayMillis()` 前 `attempt == 0`；调用后 `attempt == 1`。
- [ ] 写测试：`reset()` 后 `attempt` 归零，下一次 `nextDelayMillis()` 回到 `1000`。
- [ ] 写测试：抖动结果永远落在 `[delay, delay*1.2]` 区间内（用 100 个随机源值循环验证）。
- [ ] 运行定向测试，**确认它在实现前失败**（RED）。
- [ ] 实现 `ReconnectBackoff.kt`（纯 Kotlin，**不 import Android 类**）。
- [ ] 运行定向测试，**确认全部通过**（GREEN）。
- [ ] 运行 `powershell -File tools/build-i.ps1 -Task test`，确认全量单测通过。
- [ ] 提交：`feat(p0.5): 新增可观测指数退避策略`

---

## Task 3: ConnectionRepository（进程级连接持有者与协调器）

**Files:**
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/AncsGattSession.kt` —— **可替换的传输边界接口**（独立审查 BLOCKER-3）
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/AncsGattClient.kt` —— 实现该接口、**删除 MAC 日志**（独立审查 HIGH-2）
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/ConnectionIntent.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/ConnectionRepository.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/DisconnectReason.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/bluetooth/ConnectionRepositoryTest.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/bluetooth/ConnectionIntentTest.kt`

> **独立审查 BLOCKER-3：必须先抽出可替换的传输边界，否则 Task 3 无法实施。**
> 现状核实：`AncsGattClient` 是 **final 具体类**（`class AncsGattClient(context: Context)`，Kotlin 默认不可继承），
> 内部**私有持有** `BluetoothGatt` / `BluetoothGattCallback` / `MutableStateFlow` / 日志缓冲，
> 且成功、失败、断开三类状态变更**只更新它自己的 StateFlow**，没有任何地方会回调 Repository。
> 后果有两条，都必须在编码前解决：
> 1. 计划里的 `clientFactory: (Context) -> AncsGattClient` **无法注入 fake**（无 mocking 框架、类不可继承），
>    Task 3 要求的「fake 客户端」根本写不出来；
> 2. **真机断链时 Repository 收不到事件** → 不会安排退避 → 单测全绿但真机永不重连（正是 G4 缺陷复现）。
>
> **强制约定：Repository 依赖接口，不依赖具体类；且重连状态机只由 Repository 一家持有。**
> `AncsGattClient` 内部**不得**再自行维护「是否需要重连」一类的策略状态，
> 只负责「一次 GATT 会话」的建立/关闭与**向上抛事件**。

**Interfaces:**
- Produces: `interface AncsGattSession` —— **传输边界**，`ConnectionRepository` 的唯一依赖：
  | 成员 | 语义 |
  |---|---|
  | `val phase: StateFlow<AncsSessionPhase>` | 会话阶段（`Idle`/`Connecting`/`DiscoveringServices`/`Subscribing`/`Active`/`Closed`） |
  | `val events: SharedFlow<AncsSessionEvent>` | **一次性事件流**：`Ready` / `Disconnected(reason)` / `Failed(reason)` / `Notification(event)` |
  | `fun connect(deviceAddress: String)` | 发起一次连接（地址仅走**进程内参数**，不进 Intent、不落盘、不进日志） |
  | `fun close()` | 关闭当前 GATT（幂等） |
  | `fun hasActiveGatt(): Boolean` | 当前是否持有活跃 GATT（供 I1 断言） |
- Produces: `sealed interface AncsSessionEvent` —— `Ready` / `Disconnected(reason: DisconnectReason)` / `Failed(reason: String)` / `Notification(event: NotificationSourceEvent)`
- Produces: `sealed interface AncsSessionPhase`
- Produces: `sealed interface ConnectionIntent { Idle; Connecting(deviceAddress: String); Active(deviceAddress: String); DisconnectedByUser }`
- Produces: `enum class DisconnectReason { UserRequested, RemoteClosed, GattFailed, BluetoothOff, Timeout }` —— **只允许这些枚举名出现在日志里**。
- Produces: `class ConnectionRepository(sessionFactory: () -> AncsGattSession, backoff: ReconnectBackoff, scope: CoroutineScope)`
  - `val state: StateFlow<AncsConnectionState>` —— **唯一对外状态源**（由 `phase` + 重连状态合成）
  - `val logs: StateFlow<List<AncsLogEntry>>`
  - `val intent: StateFlow<ConnectionIntent>`
  - `fun connect(context: Context, deviceAddress: String)`
  - `fun disconnectByUser()`
  - `fun onBluetoothPowerStateChanged(powerState: BluetoothPowerState)`
  - `fun onGattDisconnected(reason: DisconnectReason)`
  - `fun onReady()`
  - `fun onGattFailed(message: String)`
  - **新增**：`fun startSession(address: String)` / `fun stopSession()` —— 内部消费 `session.events`，
    把 `Ready`/`Disconnected`/`Failed` 转发进状态机（`onReady`/`onGattDisconnected`/`onGattFailed` 保留为可直调的测试入口）

**必须固化的不变式（每条都要有对应单测）**

| # | 不变式 |
|---|---|
| I1 | 任意时刻至多一个活跃 GATT；新建前先 `close()` 旧的 |
| I2 | 任意时刻至多一个重试计时器；新计时器取消旧计时器 |
| I3 | `disconnectByUser()` 后 **60 秒内不得**发起任何连接尝试 |
| I4 | `BluetoothOff` 状态下不得发起连接尝试，也不得安排重试 |
| I5 | `onReady()` 时 `backoff.reset()`，且不安排任何重试 |
| I6 | 退避等待期间再次断开 → **不**叠加新计时器，沿用当前计时器 |
| I7 | 日志与状态中永不出现设备地址 |

- [ ] 写测试：`connect(address)` → `intent == Connecting(address)`、`state == Connecting`。
- [ ] 写测试：`onReady()` → `intent == Active(address)`、`state == Ready`、且 `backoff.attempt == 0`。
- [ ] 写测试：`onGattDisconnected(RemoteClosed)` → `state == WaitingToRetry(1, delay)`、`intent` 仍为 `Active`（**意外断开不改变用户意图**）。
- [ ] 写测试：`disconnectByUser()` → `intent == DisconnectedByUser`、**取消计时器**、`state == Disconnected("requested by user")`。
- [ ] 写测试（I3）：`disconnectByUser()` 之后推进 60 秒虚拟时间 → **零次** `connectGatt` 调用。
- [ ] 写测试（I4）：`onBluetoothPowerStateChanged(Off)` → `state == BluetoothOff`、`intent` **保留**（用户意图未变）、**取消**待处理重试。
- [ ] 写测试（I4 续）：`BluetoothOff` 状态下调用 `onGattDisconnected(...)` → **不安排**任何重试。
- [ ] 写测试（恢复路径）：`Off` → `On` 且 `intent` 有效 → 安排**一次**延迟 **1000ms** 的重连（可用注入的时钟/调度器验证）。
- [ ] 写测试（恢复路径 2）：`Off` → `On` 但 `intent == DisconnectedByUser` → **不安排**重连。
- [ ] 写测试（I2）：连续两次 `onGattDisconnected` → 活跃计时器数量始终为 1（用 fake scheduler 统计）。
- [ ] 写测试（I6）：退避等待期间再次 `onGattDisconnected` → 计时器数量仍为 1，且 `attempt` **不**递增到 3。
- [ ] 写测试（I1）：连续两次 `connect()` → 前一个 GATT 被 `close()`，`sessionFactory` 创建的会话被复用而非新建第二个活跃实例（用 `hasActiveGatt()` 断言）。
- [ ] 写测试（I7）：遍历产生的全部日志条目 → **不含** `deviceAddress` 字符串。
- [ ] 写测试（源码级回归，**独立审查 HIGH-2**）：`AncsGattClient.kt` 中**不得**出现 `${device.address}` / `device.address` 形式的日志写入（当前第 36 行 `log("Connecting to ${device.address}")` 直接违反 I7；断言源码文本中不含 `device.address`）。
- [ ] 写测试（**独立审查 BLOCKER-3 核心**）：fake session 发出 `AncsSessionEvent.Disconnected(RemoteClosed)` → Repository **必须**安排退避重连（当前架构下真机断链 Repository 收不到事件，这条不写则 G4 复发）。
- [ ] 写测试（**BLOCKER-3**）：fake session 发出 `AncsSessionEvent.Ready` → Repository 状态转 `Ready` 且 `backoff` 计数归零。
- [ ] 写测试（**BLOCKER-3**）：fake session 发出 `AncsSessionEvent.Failed(...)` → Repository 进入退避重试而非停留在 `Connecting`。
- [ ] 写测试（**BLOCKER-3**）：`AncsGattSession` 是**接口**，`AncsGattClient` 声明为 `: AncsGattSession`（可读源码文本断言，防回退成 final 具体类）。
- [ ] 写测试（**单一事实来源**）：Repository **不得**自行维护第二份 attempt 计数（源码文本断言：Repository 内不出现独立于 `backoff` 的 attempt 变量）。
- [ ] 写测试：`onBluetoothPowerStateChanged(Unknown)` → 视为「不处理」，状态与计时器**均不变**。
- [ ] 运行定向测试，**确认它在实现前失败**（RED）。
- [ ] 实现三个文件。`ConnectionRepository` 需支持注入 **fake 调度器与 fake 客户端**，以便单测断言「无并发多 GATT」「无叠加计时器」。
- [ ] **改 `AncsGattClient.kt`**：① 实现 `AncsGattSession` 接口；② **删除 `log("Connecting to ${device.address}")`** 中的地址（改为不含地址的措辞，如 `"Connecting to selected device"`）；③ 把 `Ready`/`Disconnected`/`Failed`/`Notification` 四类事件**发到 `events` 流**，而不是只更新自身 StateFlow；④ 自身**不再**持有任何重连策略状态。
- [ ] **改 `AncsGattClient.kt` 的日志**：全文件扫描确认无 `${...address}` 形式的日志写入（I7 硬约束）。
- [ ] 运行定向测试，**确认全部通过**（GREEN）。
- [ ] 运行 `powershell -File tools/build-i.ps1 -Task test`，确认全量单测通过。
- [ ] 提交：`feat(p0.5): 新增进程级连接仓库与连接意图状态机`

---

## Task 4: 前台服务与 Manifest 权限

**Files:**
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/service/AncsConnectionService.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/service/ConnectionNotifications.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/service/BluetoothStateReceiver.kt` —— **`ACTION_STATE_CHANGED` 接收器（独立审查 BLOCKER-2）**
- Modify: `app/src/main/AndroidManifest.xml`
- Modify: `app/src/main/res/values/strings.xml`
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/ConnectionRepository.kt`（如需暴露服务用方法）
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/service/ServiceNotificationContentTest.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/service/BluetoothStateReceiverTest.kt`

> **独立审查 BLOCKER-2：原计划里 `ACTION_STATE_CHANGED` 没有落进任何可执行任务。**
> 原 Task 4 只列了「建 Service、建通知、改 Manifest、加权限、调 `startForeground()`」，
> 全文**没有** `registerReceiver` / `unregisterReceiver` / Receiver 生命周期 / `EXTRA_STATE` 读取 / 重复广播去重 / Receiver 销毁后行为。
> 严格照原计划实施，**极可能整体遗漏 Receiver** → 蓝牙关闭后仍卡 `Ready`、蓝牙重开不触发 1 秒恢复 → **G2 与 G4 原故障均未真正修复**。
> 本 Task 已按下方 6 条强制步骤补齐，缺一不可。

**Interfaces:**
- Produces: `class AncsConnectionService : Service` —— `onStartCommand` 返回 **`START_NOT_STICKY`**；
  启动时 `startForeground(...)` 并按 API 版本选择 `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE`（API 29+）。
  **目标设备地址只存于 `ConnectionRepository` 的进程内存，Intent extras 不携带地址**；
  **`ACTION_STATE_CHANGED` 的动态广播接收器必须注册在本 Service 上**（不注册在 Activity 上），
  否则 Activity 销毁后收不到蓝牙开关事件，`STATE_ON` 无法自动恢复（G4 修复失效）。
  **蓝牙关闭时本服务不得 `stopSelf()`**，仅把前台通知文案改为「蓝牙已关闭」；仅用户主动断开才停服务。
- Produces: `class BluetoothStateReceiver : BroadcastReceiver` —— 只处理 `BluetoothAdapter.ACTION_STATE_CHANGED`；
  从 `intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, ...)` 读原始状态 → 映射为纯 Kotlin `BluetoothPowerState` →
  交给 `repository.onBluetoothPowerStateChanged(powerState)`。
  **重复广播（连续 `TURNING_OFF`+`OFF`、或连续 `TURNING_ON`+`ON`）不得产生多个 1 秒重连任务**。
- Produces: `object ConnectionNotifications` —— 构建低打扰渠道（`IMPORTANCE_LOW`）与连接状态通知内容。
- Produces（纯 Kotlin，可单测）: `object ConnectionNotificationContent { fun title(state: AncsConnectionState): String; fun text(state: AncsConnectionState): String }`
  —— **只输出连接状态文案**，不含设备名称、地址、正文、OTP。
- Manifest 新增：`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_CONNECTED_DEVICE`、`POST_NOTIFICATIONS` 权限；
  `<service android:name=".service.AncsConnectionService" android:exported="false" android:foregroundServiceType="connectedDevice" />`。

### Task 4 强制步骤：Receiver 生命周期（BLOCKER-2）

1. `AncsConnectionService.onCreate()` 中 `registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))` —— **只注册一次**。
2. `AncsConnectionService.onDestroy()` 中 `unregisterReceiver(receiver)` —— **对称注销**，不得漏（否则 Receiver 泄漏 + 重启服务后重复注册导致重复回调）。
3. Receiver **只**处理 `ACTION_STATE_CHANGED`；其余 action 直接 `return`。
4. 通过 `EXTRA_STATE` 读取原始 int → 映射到纯 Kotlin `BluetoothPowerState`（`On`/`Off`/`TurningOn`/`TurningOff`/`Unknown`），
   **不在 Android 层做分支判定**（纯 Kotlin 侧才可单测）。
5. **重复广播去重**：`TURNING_OFF` 后又来 `OFF`（或 `TURNING_ON` 后又来 `ON`）→ 只产生**一次**状态迁移与**一次**重连安排。
   建议在 Service 内保存「最后一次已处理的电源状态」做去重，或在 Repository 内做幂等处理（二选一，但必须只有一处做）。
6. **Receiver 在 Activity 销毁后仍有效** —— 真机验收第 4 项专门覆盖（Home 退后台 → 关蓝牙 → 开蓝牙 → 仍能自动恢复）。

### Task 4 强制步骤：FGS 启动前的运行时权限复核（HIGH-1）

> Android 14+（targetSdk 36）对 `connectedDevice` 类型前台服务，**除声明专用 FGS 权限外，还必须满足至少一项运行时前置条件**；
> 本项目对应的是 **`BLUETOOTH_CONNECT` 已授予**。仅在 Manifest 声明权限**不够**，
> 权限被撤销时 `startForeground()` 可能抛 `SecurityException`。
> 现状核实：App 目前只在**选择设备前**申请过一次 `BLUETOOTH_CONNECT`，
> 用户可能在选好设备后撤销权限，**服务启动时权限不一定还在**。

- 每次启动 Service 前**重新检查** `BLUETOOTH_CONNECT` 是否已授予。
- Service 调用**带类型**的 `startForeground()` 前**再做一次**防御性检查。
- 权限缺失时**不得创建 GATT**；状态转为「需要附近设备权限」，**不得崩溃**。
- 真机新增用例：**选好设备后撤销「附近设备」权限，再点「连接」** → 应有明确提示，不得崩溃。

### Task 4 强制步骤：命令入口归属（HIGH-3）

> 原计划只写「Activity 启动前台服务，同时直接调用 `repository.connect(address)`」，**顺序与失败处理未定义**，
> 会留下四个洞：Service 尚未进入前台时 Repository 已开始连接；`startForeground()` 失败时 GATT 仍在跑；
> 进入 `DisconnectedByUser` 后没人负责 `stopSelf()`；没人负责用 Repository 状态更新前台通知。

**采用「Service 是唯一命令入口」方案**（二选一中的第一个，写死不允许实现者自选）：

| 职责 | 归属 |
|---|---|
| 接收「连接 / 断开」命令 | **Service**（`onStartCommand` 分发；命令 Intent **不含地址**，只含动作枚举） |
| 何时调用 `repository.connect()` | **Service**，且**必须在 `startForeground()` 成功之后** |
| 何时调用 `repository.disconnectByUser()` | **Service**（收到断开命令时） |
| 谁 `stopSelf()` | **Service**，且仅在 `intent == DisconnectedByUser` 时 |
| 谁更新前台通知 | **Service**，订阅 `repository.state` 后刷新通知文案 |
| Service 启动失败（权限缺失 / `startForeground` 抛异常） | **Service** 负责关闭 GATT 并把状态转成失败态，**不得**留下悬空 GATT |

> **实现顺序铁律**：`startForeground()` 成功 → 再 `repository.connect()`。
> 反过来会在 `startForeground` 抛 `SecurityException` 时留下一个已建立却无人管理的 GATT 连接。

- [ ] 写测试：`ConnectionNotificationContent.title/text` 对每个状态只含状态语义；
  断言输出中**不包含**任何设备地址样本、**不包含**"iPhone"字样、**不包含**正文样本。
- [ ] 写测试（回归）：`onStartCommand` 返回值为 `START_NOT_STICKY`（可读源码文本断言）；源码中**不出现** `START_REDELIVER_INTENT` 与 `EXTRA_DEVICE_ADDRESS`（断言其**不存在**，防止回退）。
- [ ] 写测试（**BLOCKER-2**）：Receiver 只处理 `ACTION_STATE_CHANGED`（其余 action 不触发 `onBluetoothPowerStateChanged`）。
- [ ] 写测试（**BLOCKER-2**）：`EXTRA_STATE` → `BluetoothPowerState` 的映射正确（`12→On`、`10→Off`、`11→TurningOn`、`13→TurningOff`、未知→`Unknown`）；`Unknown` **不改变**状态与计时器。
- [ ] 写测试（**BLOCKER-2**）：连续投递 `TURNING_OFF` 再 `OFF` → **只**产生一次状态迁移、**只**安排一个重连计时器。
- [ ] 写测试（**BLOCKER-2**）：连续投递 `TURNING_ON` 再 `ON` → **只**安排**一次** 1000ms 延迟重连（不得叠加两个计时器）。
- [ ] 写测试（**BLOCKER-2**）：源码文本断言 `AncsConnectionService` 中同时存在 `registerReceiver` 与 `unregisterReceiver`（对称注销，防回退）。
- [ ] 写测试（**BLOCKER-2**）：源码文本断言 `registerReceiver` 出现在 **Service** 类中，**不得**出现在 Activity/ViewModel 中。
- [ ] 写测试（**HIGH-1**）：源码文本断言存在 `BLUETOOTH_CONNECT` 的**运行时检查**（`checkSelfPermission` / `ContextCompat.checkSelfPermission`），且出现在 `startForeground` 调用**之前**。
- [ ] 写测试（**HIGH-1**）：权限缺失时**不调用** `repository.connect()`（不创建 GATT），状态转为「需要附近设备权限」，**不抛异常**。
- [ ] 写测试（**HIGH-3**）：连接命令的 Intent **不含设备地址**（只有动作枚举）——与「地址不进 Intent」一致。
- [ ] 写测试（**HIGH-3**）：`startForeground` 失败（模拟抛 `SecurityException`）→ **不得**调用 `repository.connect()`，且不留下活跃 GATT。
- [ ] 写测试（回归）：`ACTION_STATE_CHANGED` 接收器注册在 **Service** 上而非 Activity（可读源码文本断言，或断言 Service 存在 `registerReceiver` 调用）。
- [ ] 写测试：`BluetoothOff` 状态的文案明确表达「蓝牙已关闭」；`WaitingToRetry` 表达「等待重连」。
- [ ] 写测试：通知渠道 `IMPORTANCE_LOW`（低打扰，不出声不震动）。
- [ ] 写测试（回归）：`POST_NOTIFICATIONS` 权限出现在 Manifest 中（可读 Manifest 文本断言）。
- [ ] 运行定向测试，**确认它在实现前失败**（RED）。
- [ ] 实现 `AncsConnectionService` 与 `ConnectionNotifications`。
- [ ] 修改 Manifest：加 3 个权限 + 注册 service + `foregroundServiceType="connectedDevice"`。
- [ ] 修改 `strings.xml`：加服务通知文案与「蓝牙已关闭」等字符串资源。
- [ ] 运行定向测试，**确认全部通过**（GREEN）。
- [ ] 运行 `powershell -File tools/build-i.ps1 -Task verify`，确认 test + lint + assembleDebug 全绿。
- [ ] 真机验证：安装后连接 `Ready`，确认**通知栏出现低打扰的前台服务通知**，内容只有连接状态。
- [ ] 真机验证：API 33+ 弹出 `POST_NOTIFICATIONS` 运行时请求 → 允许 → 通知可见；拒绝 → **前台服务仍能运行**（Android 13+ 允许 FGS 通知被拒），记录现象。
- [ ] 提交：`feat(p0.5): 新增前台服务承载连接生命周期并补齐 FGS 与通知权限`

---

## Task 5: Activity / ViewModel 迁移到 ConnectionRepository

**Files:**
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/MainViewModel.kt`
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/MainActivity.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/ShuangqiaoApp.kt`（或复用既有 Application 入口）
- Modify: `app/src/main/AndroidManifest.xml`（`android:name` 指向 Application）
- Modify: `app/src/main/res/values/strings.xml`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/ui/ConnectionIntentUiPolicyTest.kt`

**Interfaces:**
- Modifies: `MainViewModel` —— 改为**只读** `ConnectionRepository` 的 `state`/`logs`/`intent`；
  **删除** `onCleared()` 中的 `client.disconnect()`（Activity 销毁不得断开连接）。
- Modifies: `MainActivity` —— **只发命令，不直接调 Repository**（独立审查 HIGH-3）：
  「连接」= 启动前台服务并发送「连接」命令（命令 Intent **不含地址**，地址在 Service 侧从 `ConnectionRepository` 内存取）；
  「断开」= 发送「断开」命令。**Activity 不得**直接调用 `repository.connect(address)`。
- Produces（纯 Kotlin，可单测）: `object ConnectionIntentUiPolicy { fun primaryAction(state: AncsConnectionState, intent: ConnectionIntent): UiAction }`
  —— `UiAction` 至少区分 `Connect` / `Disconnect` / `RetryNow` / `None`（按钮禁用）。
  **状态策略（独立审查 MEDIUM-2 修正）**：
  | 状态 | 主操作 |
  |---|---|
  | `Idle` / `DisconnectedByUser` | `Connect`（可点「连接」） |
  | `Connecting` / `DiscoveringServices` / `Subscribing` | **禁用**（不得再次发起连接） |
  | `Active` / `Ready` | `Disconnect`（主操作是断开，不给「再连一次」） |
  | `WaitingToRetry` | `RetryNow`（立即重试）或 `Disconnect`；**不得**启动第二个计时器 |
  | `BluetoothOff` | `Connect` 禁用，提示先开启蓝牙 |

> 原计划「`Idle`/`Connecting`/`Active` 都可点连接」会允许用户在**正在连接时再次连接**、**已 Ready 时再次连接**、
> **退避恢复期间重启整个流程**——虽然 I1 保证先关旧 GATT，但仍会造成无意义的断开重建并**干扰退避计数**。本表写死，不允许实现者自选。

- [ ] 写测试：`ConnectionIntentUiPolicy` 在 `DisconnectedByUser` 下提示文案明确包含「不会自动重连」。
- [ ] 写测试（**MEDIUM-2**）：`Connecting` / `DiscoveringServices` / `Subscribing` 状态下主操作**禁用**（不可点「连接」）。
- [ ] 写测试（**MEDIUM-2**）：`Ready` 状态下主操作是 `Disconnect`（**不是** `Connect`）。
- [ ] 写测试（**MEDIUM-2**）：`WaitingToRetry` 状态下主操作是 `RetryNow` 或 `Disconnect`，且**不得**产生第二个计时器。
- [ ] 写测试（**MEDIUM-2**）：`BluetoothOff` 状态下「连接」禁用。
- [ ] 写测试（回归）：`Idle` / `Connecting` / `Active` 三种意图下的可点性符合设计。
- [ ] 写测试（源码级回归）：`MainViewModel` 中**不得**出现 `onCleared` 内调用 `disconnect()` 的代码（可用源码文本断言，防止回归）。
- [ ] 运行定向测试，**确认新测试在实现前失败**（RED）。
- [ ] 实现 `ShuangqiaoApp`（持 `ConnectionRepository` 单例）与 ViewModel/Activity 迁移。
- [ ] 处理 `POST_NOTIFICATIONS` 的 API 33+ 运行时申请（仅在用户点「连接」时申请，避免一进 App 就弹）。
- [ ] 运行定向测试，**确认全部通过**（GREEN）。
- [ ] 运行 `powershell -File tools/build-i.ps1 -Task verify`，确认 test + lint + assembleDebug 全绿。
- [ ] 提交：`feat(p0.5): 迁移 Activity/ViewModel 至连接仓库，Activity 销毁不再断连`

---

## Task 6: 真机验证与验收记录

**Files:**
- Create: `docs/testing/p0-5-connection-reliability-checklist.md`
- Create: `docs/testing/p0-5-connection-reliability-result-<date>.md`
- Modify: `outputs/BUILD_INFO.txt`（追加 P0.5 构建信息）
- Create: `outputs/双桥-p0-5-debug.apk`（从 `app/build/outputs/apk/debug/app-debug.apk` 复制，**保留源产物**）

**Interfaces:**
- Consumes: Task 1–5 的全部产出。
- Produces: 一份逐项 PASS/FAIL 的 P0.5 真机验收记录 + 可安装 APK + 构建信息。

- [ ] 运行 `powershell -File tools/build-i.ps1 -Task verify`，确认 test + lint + assembleDebug 全绿，记录耗时与任务数。
- [ ] 复制 APK 到 `outputs/双桥-p0-5-debug.apk`，用 `sha256sum` 校验与源一致，**不删除源产物**；**记录两个哈希**（若因调试包不可字节复现导致不一致，须如实写明差异原因，见 P0 的先例）。
- [ ] 真机安装：`adb install -r`。
- [ ] 真机验收（逐项记录，**不记录**设备地址、设备名称、MAC、序列号）：
  1. 连接 iPhone → 状态 `Ready`；通知栏出现低打扰前台服务通知，**只显示连接状态**。
  2. `adb shell svc bluetooth disable` → **2 秒内**状态变为「蓝牙已关闭」，**不再是 `Ready`**；连接关闭；日志无后续重试；**前台服务仍在运行**（通知栏仍可见，文案为「蓝牙已关闭」）。
  3. `adb shell svc bluetooth enable` → **无需点击**，**20 秒内**回到 `Ready`；验证点是「蓝牙关闭期间服务未停」——若服务被停掉，本项必然失败（G4 修复依赖服务存活）。
  4. iPhone 侧关/开蓝牙 → 状态正确变化，不崩溃。
  4b. **（BLOCKER-2 第 6 点）Receiver 生命周期**：Home 退后台（Activity 销毁）→ `svc bluetooth disable` → `svc bluetooth enable` → **仍能自动回到 `Ready`**（证明 Receiver 注册在 Service 上、Activity 销毁不影响）。
  4c. **（HIGH-1）权限撤销**：选好设备后，在系统设置撤销「附近设备」权限 → 回 App 点「连接」→ 应有明确提示「需要附近设备权限」，**不得崩溃**、不得留下悬空 GATT。
  5. 制造连续失败（iPhone 远离或临时关 iPhone 蓝牙）→ 日志中重试间隔**递增**（1→2→4→8→16→32→60s，含抖动）；`connect` 与 `close` 严格配对，**无并发多 GATT**。
  6. Home 退后台 / 从最近任务划掉 App → **前台服务仍在**，通知可见，连接保持 `Ready`。
  7. 点「断开」→ 等待 **60 秒** → **零次**自动重连；前台服务停止，通知消失。
  8. 重连后观察事件日志 → pre-existing 事件可被 `isPreExisting` 识别（flags bit2 置位）；**不**在本阶段验证展示。
  9. `POST_NOTIFICATIONS` 允许 / 拒绝两种路径都记录现象。
  10. 检查 App 私有目录与日志 → **无设备地址、无 MAC、无持久化**。
  11. `adb shell am force-stop` 后重开 → **如实记录**：进程被杀，**本阶段不做开机/杀进程后自动恢复**（服务返回 `START_NOT_STICKY`，地址不进 Intent 故无法通过重投恢复），不得宣称"自动恢复成功"。
- [ ] 写验收记录到 `docs/testing/p0-5-connection-reliability-result-<date>.md`，标注未通过项，**不夸大**。
- [ ] 更新 `outputs/BUILD_INFO.txt`：追加 P0.5 分支、提交、命令、APK 路径与 SHA-256，并区分「仓库 HEAD」与「APK 应用源码提交」。
- [ ] 提交：`docs(p0.5): 补充 P0.5 真机验收记录与构建信息`

---

## 完成定义（P0.5 Done 的判据）

1. Task 1–6 全部勾选完成，各自有对应提交。
2. `:app:testDebugUnitTest`、`:app:lintDebug`、`:app:assembleDebug` 全绿。
3. 真机验收 7 条硬指标全部通过：
   - 蓝牙关闭 **2 秒内**显示「蓝牙已关闭」，不再是 `Ready`，且**前台服务仍在**；
   - 蓝牙开启 **20 秒内**自动回到 `Ready`，无需点击；
   - 退避可观测、无并发多 GATT；
   - Activity 退后台 / 被划掉后前台服务仍在、连接保持；
   - 用户主动断开后 **60 秒内**无自动重连；
   - 重连后的 pre-existing 事件可被正确识别；
   - 单测 / lint / assembleDebug 全通过 + 魅族 21 Pro 真机复测完成。
3b. **独立审查 6 项前置修正全部落地**（缺一不得进入真机验收）：
   - [ ] 实施计划的 `START_REDELIVER_INTENT` / 地址 Intent / 蓝牙关闭停服务**全部**改为与设计文档一致；
   - [ ] `ACTION_STATE_CHANGED` 的注册/注销**进入 Task 4 的可执行步骤**（含 6 条强制步骤）；
   - [ ] `AncsGattClient` 抽出可替换传输接口 `AncsGattSession` + Repository 事件桥；
   - [ ] 当前 `log("Connecting to ${device.address}")` 中的 **MAC 日志已删除**；
   - [ ] FGS 启动前的 `BLUETOOTH_CONNECT` **运行时复核**已实现；
   - [ ] 退避 attempt **单一事实来源**（`ReconnectBackoff.nextDelayMillis()`，Repository 不维护第二份）。
4. I1–I7 七条不变式均有对应单测覆盖。
5. 日志与文档中**零**设备地址 / MAC / 序列号。
6. 措辞准确：**不得**声称"开机后自动恢复"（属 P3）；**不得**声称"进程被杀后自动恢复"（P0.5 取隐私优先，服务 `START_NOT_STICKY`、地址不进 Intent）；**不得**声称 P1 的历史通知展示策略已实现。
