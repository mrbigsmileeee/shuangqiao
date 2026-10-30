# 双桥 P1.3 #3 首次使用向导 — 设计（返工版 V2.2）

> **本文为设计草案，主返工任务 `2026-10-30-003336`，builder-check 约束 `2026-10-30-003707`，**
> **V2.1 一致性返工 `2026-10-30-014922`，V2.2 最后两处契约修正 `2026-10-30-104938`。**
> **本文不涉及任何源码修改，仅供 Codex 技术审查。审查通过后再进入实现。**

## 0. 范围与边界

**首次向导只服务一种状态**：

```text
DeviceSetupState.Unconfigured
```

以下情况**不进入完整首次向导**，继续走已验收的 P1.2 恢复链路：

- 已配置用户权限被撤销；
- 已配置用户蓝牙关闭；
- 系统配对失效（`NeedsRepair`）；
- 临时连接失败。

**明确不做**（防止向导变成第二套连接状态机）：

- 不处理 `NeedsRepair`——继续由 `StartupCoordinator` + `ConnectionUiPolicy` 负责；
- 不新增 Activity；
- 不新增权限；不申请位置、通知监听、网络权限；
- 不为低端设备增加专用分支；
- 不做双安卓互传相关引导；
- 不引入新第三方依赖与 Compose。

## 1. 锁定契约（来自 Codex，设计必须遵守）

1. 目标用户只能写成：**一部 iPhone + 一部近年中高端 Android 的双持用户**。
2. 当前版本不支持双安卓互传。
3. Android 12+（API 31+）中高端设备为主要优化与验收范围。
4. Android 8–11（API 26–30）保留可安装能力，属尽力支持，不作为主要质量基准。
5. 不为特别低端设备增加大量专用分支。
6. `BLUETOOTH_CONNECT` 与 `POST_NOTIFICATIONS` 才是运行时权限。
7. `FOREGROUND_SERVICE_CONNECTED_DEVICE` 是 Manifest 权限及服务类型要求，**非用户点击授权项**。
8. 不申请位置权限。9. 不申请通知监听权限。10. 不申请网络权限。
11. 向导使用**可恢复状态机**，每次 `onResume` 自动重新判断。
12. 已配置用户不再显示向导；用户只需首次授权、设置 iPhone、选择设备一次；后续打开自动连接。

## 2. 二审裁决（V2 相对 V1 的变更，逐条锁定）

| 项 | 裁决 | 对设计的约束 |
|---|---|---|
| **Q1 载体** | 同一个 `MainActivity` 内使用**全屏向导容器** | 不新增 Activity；向导显示时**隐藏验证码卡片、筛选器、历史列表**；完成配置后恢复正常首页 |
| **Q2 iPhone 说明** | 与设备选择**同页** | 顶部三条说明（iPhone 蓝牙开启 / 共享系统通知 / 显示预览始终）+ 下方已配对设备列表；点选即保存并自动连接。**不增加「我知道了」按钮，不单独确认步骤**。首页保留小的「iPhone 设置帮助」入口 |
| **Q3 完成态** | **不保存 `onboarding_completed`** | 完成状态由真实数据决定（`LastDeviceStore` / `DeviceSetupState` / 系统配对列表 / 权限与蓝牙状态）。但**单独持久化两个权限请求历史**：蓝牙权限是否曾请求、通知权限是否曾请求（非向导步数，仅用于避免系统弹窗反复无效出现） |
| **Q4 通知权限时机** | **保持 P1.2 已验收顺序，通知权限不得阻断连接** | 选 iPhone → 保存设备 → 启动连接服务并开始连接 → **再**请求 `POST_NOTIFICATIONS`。拒绝后 BLE 连接继续、自动复制继续、应用内历史继续，仅不展示 Android 系统通知；页面提供「开启通知」入口；**不反复自动弹系统权限框**。现有「服务先启动，再请求通知权限」测试契约必须保留 |
| **Q5 可跳过性** | `BLUETOOTH_CONNECT` / 开蓝牙 / 选设备**不可跳过**；`POST_NOTIFICATIONS` **可暂时跳过**；iPhone 说明**直接展示不要求确认**；**删除独立 Welcome 页** | 第一屏直接显示当前需要用户完成的第一件事，顶部带一句「把 iPhone 通知搬到安卓」 |
| **设备候选** | 不得只用 `bondedDeviceCount` | 耳机等也会让计数 > 0。须用**列表本身**：空则显示「去蓝牙设置配对」；非空则**列出所有候选设备由用户选择**；始终提供「找不到 iPhone？去蓝牙设置」；**不声称软件已自动识别出哪台是 iPhone** |

## 3. 状态机（V2 收口版）

### 3.1 核心原则

- **不保存"第几步"**：每次 `onResume` 与权限/蓝牙结果回调都用真实状态重新推导。
- **向导不参与连接状态判断**：只解决"未配置时如何完成第一次配置"，配置一旦写入即交还 P1.2 链路。

### 3.2 类型定义（包名 `com.shuangqiao.ancsdetector.onboarding`）

```kotlin
sealed interface OnboardingStep {
    /** 非 Unconfigured（含 Configured / NeedsRepair）→ 不显示向导，交回 P1.2 恢复链路 */
    data object NotRequired : OnboardingStep
    /** 无蓝牙适配器，终态 */
    data object BluetoothUnavailable : OnboardingStep
    data object GrantBluetoothPermission : OnboardingStep
    data object BluetoothPermissionPermanentlyDenied : OnboardingStep
    data object EnableBluetooth : OnboardingStep
    /** 系统配对列表为空 */
    data object PairIphoneInSystemSettings : OnboardingStep
    /** 列出所有候选设备，顶部带 iPhone 侧设置说明；点选即保存并连接 */
    data class SelectIphoneDevice(val candidates: List<BondedDeviceItem>) : OnboardingStep
}

/**
 * 蓝牙权限三态（V2.1 新增，取代 V2 的 bluetoothConnectGranted: Boolean）。
 * 单个布尔无法区分「还能再申请」与「已被永久拒绝」，故必须由 Android 层判定后传入。
 */
enum class BluetoothPermissionDisposition {
    /** 已授予 */
    Granted,

    /** 尚未授予，但仍可再次向系统申请（首次、或用户未勾选"不再询问"） */
    CanRequest,

    /** 已被永久拒绝（不再询问），只能引导去系统设置 */
    MustOpenSettings,
}

data class OnboardingInputs(
    val setupState: DeviceSetupState,
    val bluetoothAdapterPresent: Boolean,
    val bluetoothPermission: BluetoothPermissionDisposition, // 三态，不是布尔
    val bluetoothEnabled: Boolean,
    val bondedDevices: List<BondedDeviceItem>, // 列表本身，不是 count
)
```

> V1 中的 `Welcome`、`Ready`、`RepairGuide`、`iphoneSideHintAcknowledged` **已全部删除**（不可达 / 重复 / 多余状态）。

### 3.3 判定顺序（纯 Kotlin `OnboardingCoordinator.resolve(inputs)`）

命中即返回：

1. `!bluetoothAdapterPresent` → `BluetoothUnavailable`（终态，优先于一切）
2. `setupState !is Unconfigured` → `NotRequired`（`Configured` 与 `NeedsRepair` 均交回 P1.2）
3. `bluetoothPermission == MustOpenSettings` → `BluetoothPermissionPermanentlyDenied`
4. `bluetoothPermission == CanRequest` → `GrantBluetoothPermission`
5. `!bluetoothEnabled` → `EnableBluetooth`
6. `bondedDevices.isEmpty()` → `PairIphoneInSystemSettings`
7. 否则 → `SelectIphoneDevice(candidates = bondedDevices)`

`POST_NOTIFICATIONS` **不是向导步骤**（Q4）：在设备保存、服务启动、连接开始之后才请求，且不阻断。

### 3.3.1 三态由纯 Kotlin Resolver 计算（V2.2：计算过程必须可测）

**`MainActivity` 不再自己计算三态**，只负责采集 Android 状态，交给纯 Kotlin 的 `BluetoothPermissionDispositionResolver`：

```kotlin
/** MainActivity 采集的原始事实，不含任何判定逻辑 */
data class BluetoothPermissionFacts(
    val permissionApplicable: Boolean, // API >= 31 才需要 BLUETOOTH_CONNECT
    val granted: Boolean,              // checkSelfPermission == GRANTED
    val requestedBefore: Boolean,      // PermissionRequestHistory.wasBluetoothPermissionRequested()
    val canShowRationale: Boolean,     // shouldShowRequestPermissionRationale()
)

object BluetoothPermissionDispositionResolver {
    fun resolve(facts: BluetoothPermissionFacts): BluetoothPermissionDisposition
}
```

判定规则（顺序命中即返回）：

1. `!permissionApplicable`（API < 31，无此权限概念）→ `Granted`
2. `granted` → `Granted`
3. `requestedBefore && !canShowRationale` → `MustOpenSettings`
4. `requestedBefore && canShowRationale` → `CanRequest`
5. `!requestedBefore`（从未请求过）→ `CanRequest`

> 关键：`shouldShowRequestPermissionRationale()` 在"从未请求过"与"已永久拒绝"两种情况下**都返回 false**，
> 因此必须结合 `PermissionRequestHistory` 才能区分——这正是单布尔无法判定、必须引入三态的原因，
> 也是必须把计算抽成 Resolver 的原因（否则这段最容易出错的逻辑无法被单测覆盖）。

`MainActivity` 的采集职责仅限：

- `checkSelfPermission(BLUETOOTH_CONNECT)` → `granted`
- `PermissionRequestHistory.wasBluetoothPermissionRequested()` → `requestedBefore`
- `shouldShowRequestPermissionRationale(...)` → `canShowRationale`
- `BluetoothPermissionPolicy.runtimePermissions().isNotEmpty()` → `permissionApplicable`

采集后调用 `resolve()`，结果传入 `OnboardingInputs.bluetoothPermission`。**判定逻辑不得写在 Activity 内。**

### 3.3.2 设备显示名（不得向用户展示 MAC）

现有 `BondedDeviceItem.label` 拼接了 `名称 + 换行 + 蓝牙地址`，**首次向导禁止使用该字段渲染**。

新增纯 Kotlin 映射（便于单测）：

```kotlin
fun BondedDeviceItem.onboardingDisplayName(): String =
    name.takeIf { it.isNotBlank() } ?: "未命名设备"
```

- 列表项**只显示设备名称**；名称为空/空白 → 显示「未命名设备」；
- `address` 仅作为**内部选择键**传给 `rememberAndPrepareConnection()`，绝不渲染、不出现在截图与日志中；
- 现有首页/其他界面若仍使用 `label`，不在本项改动范围内。

### 3.4 权限请求历史（Q3，唯一新增持久化）

```kotlin
interface PermissionRequestHistory {
    fun wasBluetoothPermissionRequested(): Boolean
    fun markBluetoothPermissionRequested()
    fun wasNotificationPermissionRequested(): Boolean
    fun markNotificationPermissionRequested()
}
```

- 复用现有 `StringPreferences` / `AndroidStringPreferences` 风格实现，落到私有 `SharedPreferences`；
- **仅用于避免系统权限弹窗反复无效出现**，不参与步骤推导（`resolve()` 不读这两个值）；
- 取代 `MainActivity` 中现有的内存态 `notificationPermissionRequested` / `bluetoothPermissionDenied` 的进程内失效问题。

### 3.5 首页元素显隐策略（纯 Kotlin，供 UI 回归门禁单测）

Activity 只负责 apply，判定下沉为纯函数：

```kotlin
data class OnboardingChrome(
    val wizard: Boolean,   // 全屏向导容器
    val otpCard: Boolean,  // 验证码卡片
    val filters: Boolean,  // 筛选器
    val history: Boolean,  // 历史列表
) {
    companion object {
        fun forStep(step: OnboardingStep): OnboardingChrome
    }
}
```

| 步骤 | wizard | otpCard | filters | history |
|---|---|---|---|---|
| `NotRequired` | false | true | true | true |
| `BluetoothUnavailable` | true | false | false | false |
| 其余向导步骤 | true | false | false | false |

即：**只要进入向导，验证码卡片与历史列表一律隐藏**；`NotRequired` 时首页完整恢复。

### 3.6 选设备后的连接动作（V2.2：与真实源码对齐，删除不存在的 `BeginConnect`）

```kotlin
sealed interface OnboardingConnectStep {
    /** 对应 MainViewModel.rememberAndPrepareConnection()：已同时完成"保存设备"与 repository.prepareConnection() */
    data object RememberAndPrepareConnection : OnboardingConnectStep
    /** 对应 MainActivity.startConnectionService() */
    data object StartConnectionService : OnboardingConnectStep
    /** 对应 MainActivity.requestNotificationPermissionIfNeeded() */
    data object RequestNotificationPermission : OnboardingConnectStep
}

object OnboardingConnectPlan {
    fun steps(notificationPermissionNeeded: Boolean): List<OnboardingConnectStep>
}
```

固定顺序（Q4 + V2.2，不得变更）：

```text
RememberAndPrepareConnection → StartConnectionService → [可选] RequestNotificationPermission
```

**与真实源码的对应关系（已核对 HEAD `a608c00`）**：

| 文档动作 | 真实源码 | 位置 |
|---|---|---|
| `RememberAndPrepareConnection` | `rememberAndPrepareConnection()` 内部已做 `lastDeviceStore.save()` + 更新 `DeviceSetupState.Configured` + `repository.prepareConnection(address)` | `MainViewModel.kt:145-151` |
| `StartConnectionService` | `startConnectionService()` | `MainActivity.kt:294-300` |
| `RequestNotificationPermission` | `requestNotificationPermissionIfNeeded()` | `MainActivity.kt:284-292` |
| （**不存在**）~~BeginConnect~~ | 现有 `startPreparedConnection()` 只含"启动服务 + 请求通知权限"两步 | `MainActivity.kt:279-282` |

契约：

- **不存在独立的「开始连接」步骤**：保存与 prepare 已由 `rememberAndPrepareConnection()` 一次完成。
  **禁止**为实现本设计新增独立的连接入口，否则会产生重复连接入口。
- **前一步失败即停止**：任一步失败（现有 `Result.onSuccess/onFailure` 语义）立即中断后续动作，
  **不得继续执行、不得显示假成功**；失败走 `showConnectionFailure()`。
- `notificationPermissionNeeded = false`（已授予 / API < 33 / 已请求过）→ 序列只有前两项。
- `RequestNotificationPermission` **永远在最后**，其成败**不影响**前两步（拒绝后连接继续、自动复制继续、历史继续）。
- 门禁：序列内容、顺序、"通知权限在最后"、"失败即停"必须有单测锁定。

## 4. UI 与文案

### 4.1 全屏容器（Q1）

`activity_main.xml` 新增全屏向导容器 `onboardingContainer`：

- 显示向导时：`otpCard`、`filterRow`、`historyListView` 设为 `GONE`；
- `NotRequired` 时：容器 `GONE`，首页元素恢复。

顶部固定一句话：**「把 iPhone 通知搬到安卓」**（取代被删除的 Welcome 页）。

### 4.2 各步骤

| 步骤 | 内容要点 | 操作 |
|---|---|---|
| `GrantBluetoothPermission` | 需要「蓝牙连接」权限。**只申请蓝牙，不申请位置、不申请网络** | 授权蓝牙 |
| `BluetoothPermissionPermanentlyDenied` | 已被永久拒绝，需在系统设置开启 | 去设置开启 |
| `EnableBluetooth` | 请打开安卓蓝牙 | 打开蓝牙 |
| `PairIphoneInSystemSettings` | 还没在系统蓝牙里与 iPhone 配对；配对后回来继续 | 去配对 iPhone |
| `SelectIphoneDevice` | **顶部三条说明**：① iPhone 蓝牙开启；② 开启「共享系统通知」；③ 通知「显示预览」设为「始终」（否则锁屏下可能只拿到标题）。**下方列出全部已配对设备**（含耳机等，由用户判断哪台是 iPhone），**每项只显示设备名称，不显示蓝牙地址**；名称为空显示「未命名设备」。**底部常驻**「找不到 iPhone？去蓝牙设置」 | 点选设备 → 立即保存并自动连接 |

选设备后的固定顺序（Q4，不得变更）：

```text
点选设备 → rememberAndPrepareConnection() → startConnectionService()
        → 开始连接 → 最后请求 POST_NOTIFICATIONS
```

`POST_NOTIFICATIONS` 被拒绝时：连接继续、自动复制继续、历史继续；首页或状态区提供「开启通知」入口；不反复自动弹系统框。

首页（配置完成后）保留一个小的「iPhone 设置帮助」入口，重复展示 §4.2 的三条说明。

### 4.3 文案禁令

禁止出现：位置权限、通知监听权限、网络权限、"已开源"、双安卓互传、以及**任何"自动识别 iPhone"的暗示**。
界面上**禁止展示蓝牙 MAC 地址**（仅内部作为选择键使用）。

## 5. 与现有代码的挂接

| 现有组件 | 关系 |
|---|---|
| `StartupCoordinator.resolve()` | **不改**。仍产出 `ShowSetup` / `ShowNeedsRepair` / `RestoreAndConnect` 等；向导仅在 `Unconfigured` 时接管 UI |
| `ConnectionUiPolicy` | **不改**。已配置/NeedsRepair 的按钮语义保持 P1.2 验收状态 |
| `MainActivity.applyStartupAction()` | 最小改动：`resolve()` 返回 `NotRequired` 时走现有链路，否则渲染全屏向导容器 |
| `MainActivity.onResume()` | 已调 `applyStartupAction()`，天然满足契约 11 |
| `MainViewModel.bondedDevices()` | 提供 `List<BondedDeviceItem>`（现状返回列表，直接用，不要降维成 count） |
| `BluetoothPermissionPolicy.runtimePermissions()` | API < 31 返回空 → 自动跳过权限步（Android 8–11 尽力支持） |
| `PreferencesLastDeviceStore` / `rememberAndPrepareConnection` | 选设备后复用，写入逻辑不变 |
| `MainActivity.requestNotificationPermissionIfNeeded()` | **保留"服务先启动，再请求通知权限"顺序与既有测试契约**；仅把一次性内存标记改为 `PermissionRequestHistory` |

## 6. 边界与异常

| 情况 | 处理 |
|---|---|
| API 26–30 | 无 `BLUETOOTH_CONNECT`、无 `POST_NOTIFICATIONS` → 自动跳过相应步骤 |
| 权限永久拒绝 | `BluetoothPermissionPermanentlyDenied`，跳系统设置，不反复弹框 |
| 通知权限被拒 | 不阻断：连接/复制/历史照常，仅无系统通知；提供「开启通知」入口 |
| 中途返回 / 切后台 | `onResume` 重判，落在真实当前步 |
| 已配对列表为空 | `PairIphoneInSystemSettings`；从系统蓝牙返回后重新读取列表 |
| 已配对列表含耳机等非 iPhone 设备 | 全部列出由用户选；不做 iPhone 过滤，不声称已识别 |
| `Configured` / `NeedsRepair` | `NotRequired`，交回 P1.2（不进首次向导） |
| 低端设备 | 不加专用分支，行为与标准流程一致 |

## 7. TDD 拆分（纯 JVM 单测，先测后实现）

**门禁原则：不能只测 `OnboardingCoordinator`。** 三态**计算过程**、UI 显隐、连接动作、权限幂等必须各自有单测锁定。
所有新增测试位于 `app/src/test/java/com/shuangqiao/ancsdetector/onboarding/`，**不依赖 Robolectric**
（相关行为已下沉为 §3.3.1 / §3.5 / §3.6 的纯 Kotlin 策略，Activity 只做采集与 apply）。

### 7.1 `OnboardingCoordinatorTest`（15）

| # | 用例 | 期望 |
|---|---|---|
| 1 | `Unconfigured` + `CanRequest` | `GrantBluetoothPermission` |
| 2 | `Unconfigured` + `MustOpenSettings` | `BluetoothPermissionPermanentlyDenied` |
| 3 | `Unconfigured` + `Granted` + 蓝牙关 | `EnableBluetooth` |
| 4 | 授权后重判（三态由 `CanRequest` 变 `Granted`） | 前进到 `EnableBluetooth`（可恢复，不卡原步） |
| 5 | 有权限 + 蓝牙开 + 配对列表为空 | `PairIphoneInSystemSettings` |
| 6 | 有权限 + 蓝牙开 + 列表含 iPhone 与耳机 | `SelectIphoneDevice`，`candidates` 包含**全部**设备 |
| 7 | `Configured` | `NotRequired` |
| 8 | `NeedsRepair` | `NotRequired`（不得进向导，交 P1.2） |
| 9 | 无蓝牙适配器 | `BluetoothUnavailable`（优先于其他判定） |
| 10 | 同一输入连续 resolve 两次 | 结果一致（幂等） |
| 11 | 用户自行在系统设置开蓝牙后重判 | 前进，不回到权限步 |
| 12 | 未授予通知权限 | **不产生**通知权限向导步骤（Q4） |
| 13 | API < 31（权限列表为空 → 视为 `Granted`） | 跳过蓝牙权限步 |
| 14 | `CanRequest` 与 `MustOpenSettings` 输入不同、结果必须不同 | 证明三态确实被区分（防回归为布尔） |
| 15 | `MustOpenSettings` 优先于蓝牙关闭 | 先解决权限，不先提示开蓝牙 |

### 7.2 `OnboardingChromeTest`（4）— UI 回归门禁

| # | 用例 | 期望 |
|---|---|---|
| 1 | `NotRequired` | wizard=false，验证码卡片 / 筛选器 / 历史列表**均可见** |
| 2 | `SelectIphoneDevice` | wizard=true，验证码卡片与历史列表**隐藏** |
| 3 | `PairIphoneInSystemSettings` | wizard=true，首页元素隐藏 |
| 4 | `BluetoothUnavailable` | wizard=true，首页元素隐藏 |

### 7.3 `OnboardingConnectPlanTest`（5）— 连接动作门禁

| # | 用例 | 期望 |
|---|---|---|
| 1 | `notificationPermissionNeeded = true` | 顺序严格为 `RememberAndPrepareConnection → StartConnectionService → RequestNotificationPermission` |
| 2 | `notificationPermissionNeeded = false` | 序列仅前两项，**不含**通知权限 |
| 3 | 通知权限被拒绝 | 前两项**不受影响**（不产生回滚/中断步骤） |
| 4 | 顺序回归 | `RequestNotificationPermission` 的索引**必须等于**序列最后一项 |
| 5 | 序列内容回归 | 序列中**不得出现**任何独立的 BeginConnect / SaveDevice 步骤（`RememberAndPrepareConnection` 已含保存与 prepare） |

### 7.3.1 失败即停（同一测试类内）

| # | 用例 | 期望 |
|---|---|---|
| 6 | `RememberAndPrepareConnection` 失败 | 序列在该步**终止**，不含后续任何步骤，且不产生"成功"状态 |
| 7 | `StartConnectionService` 失败 | 终止于该步，不请求通知权限 |

### 7.4 `PermissionRequestHistoryTest`（3）— 防反复弹框门禁

| # | 用例 | 期望 |
|---|---|---|
| 1 | 初始状态 | 两个标记均为 false |
| 2 | 标记后读取 | 变 true，且跨实例（新对象读取）仍为 true |
| 3 | 模拟多次 `onResume` | 已请求过则**不再**触发系统权限弹窗 |

### 7.5 `OnboardingDisplayNameTest`（3）— MAC 不外泄门禁

| # | 用例 | 期望 |
|---|---|---|
| 1 | 设备有名称 | 返回名称本身 |
| 2 | 名称为空 / 纯空白 | 返回「未命名设备」 |
| 3 | 任意设备 | 返回值**不得包含** `address`（断言不含 MAC 子串） |

### 7.6 `BluetoothPermissionDispositionResolverTest`（4）— 三态计算门禁

计算过程本身必须有单测（V2.2 新增，防止三态判定只被间接覆盖）：

| # | 用例 | 期望 |
|---|---|---|
| 1 | 从未请求（`requestedBefore=false`，`canShowRationale=false`） | `CanRequest` |
| 2 | 曾请求且仍可解释（`requestedBefore=true`，`canShowRationale=true`） | `CanRequest` |
| 3 | 曾请求且不可再弹（`requestedBefore=true`，`canShowRationale=false`） | `MustOpenSettings` |
| 4 | 从系统设置授权回来（`granted=true`） | `Granted`（优先于 `requestedBefore` / `canShowRationale`） |

补充边界用例（同文件）：

| # | 用例 | 期望 |
|---|---|---|
| 5 | API < 31（`permissionApplicable=false`） | `Granted`（等同放行，不进权限步） |
| 6 | 用例 1 与用例 3 输入仅 `requestedBefore` 不同 | 结果必须不同（证明"从未请求"与"永久拒绝"被区分） |

### 7.7 门禁命令与基线

```powershell
.\tools\build-i.ps1 -Task test      # :app:testDebugUnitTest
.\tools\build-i.ps1 -Task verify    # 单测 + lintDebug + assembleDebug
.\tools\build-i.ps1 -Task release   # :app:assembleRelease
```

约束：`StartupCoordinatorTest`（13）与 `ConnectionUiPolicyTest`（8）**不得修改或削弱**；
全量基线 **168** 必须保持 0 failures / 0 errors / 0 skipped，本项只增不减（新增约 38 条 → 约 **206**）。

| 测试类 | 条数 |
|---|---:|
| `OnboardingCoordinatorTest` | 15 |
| `OnboardingChromeTest` | 4 |
| `OnboardingConnectPlanTest`（含失败即停） | 7 |
| `BluetoothPermissionDispositionResolverTest` | 6 |
| `PermissionRequestHistoryTest` | 3 |
| `OnboardingDisplayNameTest` | 3 |
| **新增合计** | **38** |

## 8. 真机验收（P1.3 #3）

设备：魅族 21 Pro（Android 16）+ 已配对 iPhone；Android 8–11 用真机或模拟器验证跳过逻辑（尽力支持，非阻断）。

| # | 场景 | 期望 |
|---|---|---|
| 1 | 干净安装首次打开 | 直接显示当前第一件事；顶部有「把 iPhone 通知搬到安卓」；**无独立欢迎页** |
| 2 | 向导显示时 | 验证码卡片、筛选器、历史列表**不可见** |
| 3 | 授权蓝牙 → 开蓝牙 | 自动前进，无需返回重来 |
| 4 | 系统无配对设备 | 显示「去配对 iPhone」；配对后返回继续 |
| 5 | 设备选择页 | 顶部三条 iPhone 说明 + 下方列出**全部**已配对设备；底部有「找不到 iPhone？去蓝牙设置」 |
| 6 | 点选 iPhone | 立即保存并自动连接成功 |
| 7 | 通知权限 | 在**连接开始之后**才请求；拒绝后连接与复制仍工作，页面有「开启通知」入口且不反复弹框 |
| 8 | 中途按 Home 再回来 | 落在真实当前步，不回到第一步 |
| 9 | 已配置用户冷启动 | **不显示向导**，直接自动连接 |
| 10 | 系统配对失效 | 走 P1.2 `NeedsRepair` 链路，**不进入首次向导** |
| 11 | 覆盖升级 | 已配置用户不显示向导，设备记忆与历史保留 |

## 9. 与 Public Beta 的关系

Public Beta 前置（Codex 口径）：

- [x] README / 发布记录事实修正（任务 `2026-10-30-001304`，已完成，待复核）
- [ ] 首次向导设计与实现（本项）
- [ ] 干净新用户安装验收（§8）
- [ ] 安装说明与已知限制文档
- [ ] Release APK、SHA-256 与版本记录定稿
- [ ] Release 密钥离线备份（用户侧唯一动作）

## 10. 返工记录（2026-10-30，二审 6 项阻断）

| 来源 | 处置 |
|---|---|
| builder-check：向导不得成为第二套连接状态机 | 向导只服务 `Unconfigured`；删除 `RepairGuide`，`NeedsRepair` 交回 `StartupCoordinator` + `ConnectionUiPolicy` |
| 删除不可达状态 | 删除 `Welcome`（Q5）、`Ready`、`iphoneSideHintAcknowledged` |
| 设备候选不得用 `bondedDeviceCount` | 改用 `List<BondedDeviceItem>`；耳机等不影响判定；不声称自动识别 iPhone |
| 通知权限不得阻断连接 | Q4：移到连接开始之后；拒绝后功能降级但连接继续 |
| 全屏承载而非底部小卡片 | Q1：`MainActivity` 内全屏容器，隐藏首页无关元素 |
| iPhone 说明不单独成步 | Q2：与设备选择同页，无「我知道了」按钮 |

### 10.1 V2.1 一致性返工（任务 `2026-10-30-014922`，3 个技术阻断）

| 阻断 | 处置 |
|---|---|
| 单布尔无法区分"可再申请"与"已永久拒绝" | 新增 `BluetoothPermissionDisposition` 三态（`Granted` / `CanRequest` / `MustOpenSettings`），取代 `bluetoothConnectGranted: Boolean`；新增 §3.3.1 明确 Android 层计算规则（须结合 `PermissionRequestHistory` 才能区分"从未请求"与"永久拒绝"，因 `shouldShowRequestPermissionRationale()` 两者都返回 false） |
| 计划缺 UI 与连接顺序回归测试 | 新增 §3.5 `OnboardingChrome`（显隐策略）与 §3.6 `OnboardingConnectPlan`（连接顺序）两个纯 Kotlin 策略，使 UI 显隐与顺序可单测；§7 测试从 1 个类扩为 5 组门禁（15+4+4+3+3 ≈ 29 条） |
| 设备列表向用户暴露 MAC | §3.3.2 新增 `onboardingDisplayName()`：只显示设备名称，空则「未命名设备」；`address` 仅作内部选择键；**禁止**使用现成的 `BondedDeviceItem.label`（它拼接了地址）；§7.5 加断言"返回值不得包含 address" |

附带修正：构建命令统一为 `build-i.ps1 -Task test / verify / release`（§7.7），不再直接执行 `gradle :app:*`。

### 10.2 V2.2 最后两处契约修正（任务 `2026-10-30-104938`）

| 阻断 | 处置 |
|---|---|
| 三态"计算过程"不可测试（计划让 Activity 直接算） | 新增 §3.3.1 的 `BluetoothPermissionDispositionResolver`：`MainActivity` 只采集 `BluetoothPermissionFacts`（`permissionApplicable` / `granted` / `requestedBefore` / `canShowRationale`），判定全在纯 Kotlin 内；新增 §7.6 共 6 条单测直接覆盖四种路径（从未请求 / 曾请求可解释 / 曾请求不可再弹 / 已授予）与两条边界（API < 31、用例 1 vs 用例 3 必须结果不同） |
| 连接动作模型与真实源码不一致（存在不存在的 `BeginConnect`） | §3.6 改为 `RememberAndPrepareConnection → StartConnectionService → [可选] RequestNotificationPermission`；**删除** `SaveDevice` 与 `BeginConnect`。依据（已核对 `a608c00`）：`rememberAndPrepareConnection()` 内部已含 `lastDeviceStore.save()` + `repository.prepareConnection()`（`MainViewModel.kt:145-151`），`startPreparedConnection()` 只含启动服务 + 请求通知权限（`MainActivity.kt:279-282`）。并规定**禁止**新增独立连接入口、**前一步失败即停止且不显示假成功**；§7.3 增补用例 5（序列不得出现独立 BeginConnect/SaveDevice）与用例 6-7（失败即停） |

测试规模：新增约 **38** 条（V2.1 为 29 条），全量基线 168 → 约 **206**。
