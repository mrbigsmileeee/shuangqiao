# 双桥 P1.3 #3 首次使用向导 Implementation Plan（返工版 V2.2）

> 主返工任务 `2026-10-30-003336`；builder-check 约束 `2026-10-30-003707`；
> V2.1 一致性返工 `2026-10-30-014922`；V2.2 最后两处契约修正 `2026-10-30-104938`。
> 配合设计文档 `docs/superpowers/specs/2026-10-30-p1-3-onboarding-wizard-design.md`（V2.2）。
> **未经 Codex 技术审查前不得进入实现。**

## Global Constraints

- 首次向导**只服务 `DeviceSetupState.Unconfigured`**；`Configured` / `NeedsRepair` 一律交回 P1.2 已验收链路。
- 不得修改或削弱 `StartupCoordinatorTest`（13）与 `ConnectionUiPolicyTest`（8）。
- 全量单测基线 **168 / 0 failures / 0 errors / 0 skipped** 必须保持，只能增加。
- 连接动作模型必须与真实源码一致：`RememberAndPrepareConnection → StartConnectionService → [可选] RequestNotificationPermission`。
  **禁止新增独立的 BeginConnect / SaveDevice 步骤**——`rememberAndPrepareConnection()` 已同时完成保存与
  `repository.prepareConnection()`（`MainViewModel.kt:145-151`），新增独立连接入口会造成重复连接。
- **前一步失败即停止**，不得继续执行后续动作、不得显示假成功（沿用现有 `Result.onSuccess/onFailure` 语义）。
- 「服务先启动 → 再请求 `POST_NOTIFICATIONS`」的既有顺序与测试契约**必须保留**。
- **权限状态必须使用三态** `BluetoothPermissionDisposition`（`Granted` / `CanRequest` / `MustOpenSettings`），
  不得退化为 `Boolean`；且**判定必须由纯 Kotlin 的 `BluetoothPermissionDispositionResolver` 完成**，
  `MainActivity` 只采集 `BluetoothPermissionFacts`，判定逻辑不得写在 Activity 内。
- **界面禁止展示蓝牙 MAC**：列表只显示设备名称，空则「未命名设备」；`address` 仅作内部选择键。
- **UI 显隐与连接顺序必须有单测锁定**，不能只测 `OnboardingCoordinator`。
- 构建命令统一使用 `.\tools\build-i.ps1 -Task test / verify / release`，**不得直接执行 `gradle :app:*`**。
- 不新增 Activity、不新增权限、不新增第三方依赖、不引入 Compose、不引入 Robolectric。
- 不使用 `bondedDeviceCount` 作为候选判定；必须使用 `List<BondedDeviceItem>`。
- 不引入 `onboarding_completed` 状态位。
- 目标用户口径固定为「一部 iPhone + 一部近年中高端 Android」；不得出现双安卓互传表述。
- Android 8–11 尽力支持，不加低端设备专用分支。

## Review Focus（请 Codex 优先审查）

1. `OnboardingCoordinator.resolve()` 判定顺序（§3.3）与 `StartupCoordinator` 语义是否冲突。
2. §3.3.1 三态计算规则（含 `shouldShowRequestPermissionRationale()` 与 `PermissionRequestHistory` 的组合）是否正确。
3. `PermissionRequestHistory` 的落点：新增接口 + `AndroidStringPreferences` 风格实现，是否可接受。
4. §3.5 `OnboardingChrome` 显隐策略切换是否会影响 P1.1 验证码卡片 / 历史列表的既有行为。
5. `SelectIphoneDevice` 列出全部已配对设备（含耳机）且只显示名称、不显示 MAC 的取舍是否确认。

## File Map

| 文件 | 动作 | 说明 |
|---|---|---|
| `app/src/main/java/.../onboarding/OnboardingStep.kt` | 新增 | 6 个步骤（V1 的 `Welcome`/`Ready`/`RepairGuide` 已删除） |
| `app/src/main/java/.../onboarding/BluetoothPermissionDisposition.kt` | 新增 | **三态枚举**：`Granted` / `CanRequest` / `MustOpenSettings` |
| `app/src/main/java/.../onboarding/OnboardingInputs.kt` | 新增 | 决策输入，含 `bluetoothPermission: BluetoothPermissionDisposition` 与 `bondedDevices: List<BondedDeviceItem>` |
| `app/src/main/java/.../onboarding/OnboardingCoordinator.kt` | 新增 | 纯 Kotlin 决策，无 Android 依赖 |
| `app/src/main/java/.../onboarding/BluetoothPermissionDispositionResolver.kt` | 新增 | 三态**计算**（纯 Kotlin）；含 `BluetoothPermissionFacts` 数据类 |
| `app/src/main/java/.../onboarding/OnboardingChrome.kt` | 新增 | 首页元素显隐策略（纯 Kotlin，供 UI 回归门禁） |
| `app/src/main/java/.../onboarding/OnboardingConnectPlan.kt` | 新增 | 选设备后动作序列（纯 Kotlin，供动作门禁）；**只含 3 个动作**，无 `BeginConnect` |
| `app/src/main/java/.../onboarding/OnboardingDisplayName.kt` | 新增 | `BondedDeviceItem.onboardingDisplayName()`，只出名称、不出 MAC |
| `app/src/main/java/.../onboarding/PermissionRequestHistory.kt` | 新增 | 蓝牙 / 通知权限"是否曾请求"两个布尔，持久化 |
| `app/src/test/java/.../onboarding/OnboardingCoordinatorTest.kt` | 新增 | 15 个用例（设计 §7.1） |
| `app/src/test/java/.../onboarding/OnboardingChromeTest.kt` | 新增 | 4 个用例（设计 §7.2，UI 显隐门禁） |
| `app/src/test/java/.../onboarding/OnboardingConnectPlanTest.kt` | 新增 | 7 个用例（设计 §7.3 + §7.3.1，连接动作门禁与失败即停） |
| `app/src/test/java/.../onboarding/BluetoothPermissionDispositionResolverTest.kt` | 新增 | 6 个用例（设计 §7.6，三态计算门禁） |
| `app/src/test/java/.../onboarding/PermissionRequestHistoryTest.kt` | 新增 | 3 个用例（设计 §7.4，防反复弹框） |
| `app/src/test/java/.../onboarding/OnboardingDisplayNameTest.kt` | 新增 | 3 个用例（设计 §7.5，MAC 不外泄） |
| `MainActivity.kt` | 最小改动 | `applyStartupAction()` 增加向导分支；一次性内存权限标记改接 `PermissionRequestHistory` |
| `res/layout/activity_main.xml` | 最小改动 | 新增全屏向导容器；向导显示时隐藏验证码卡片 / 筛选器 / 历史列表 |
| `res/values/strings.xml` | 新增 | 向导文案（设计 §4），含 iPhone 侧三条说明与「找不到 iPhone？去蓝牙设置」 |

## 实施顺序（先测后实现）

### Task 1: 纯 Kotlin 决策层 + 单测（含三态）

- 先写 `BluetoothPermissionDisposition` / `OnboardingStep` / `OnboardingInputs` / `OnboardingCoordinator` 骨架；
- 同步写 `OnboardingCoordinatorTest` 的 15 个用例（含三态区分用例 #14、#15），先让测试失败；
- 实现 `resolve()` 直至全绿；
- 门禁：`.\tools\build-i.ps1 -Task test`

### Task 2: 三态 Resolver + 权限请求历史

- 实现 `BluetoothPermissionDispositionResolver.resolve(facts)`（纯 Kotlin，无 Android 依赖）；
- `MainActivity` **只采集** `BluetoothPermissionFacts`：`granted` = `checkSelfPermission`、
  `requestedBefore` = `PermissionRequestHistory`、`canShowRationale` = `shouldShowRequestPermissionRationale()`、
  `permissionApplicable` = `runtimePermissions().isNotEmpty()`；**判定逻辑不得写在 Activity 内**；
- 定义 `PermissionRequestHistory` 接口与 `SharedPreferences` 实现，复用现有 `StringPreferences` 抽象；
- 单测：`BluetoothPermissionDispositionResolverTest` 6 条（四种路径 + API<31 + "从未请求 vs 永久拒绝"必须不同）、
  `PermissionRequestHistoryTest` 3 条（默认 false / 写入后跨实例 true / 多次 `onResume` 不再弹框）；
- 替换 `MainActivity` 中 `notificationPermissionRequested` / `bluetoothPermissionDenied` 的内存态用法；
- **不得**改变"服务先启动 → 再请求通知权限"的顺序。

### Task 2.5: UI 显隐与连接动作策略（纯 Kotlin + 单测）

- 实现 `OnboardingChrome.forStep()` 与 `OnboardingConnectPlan.steps()`；
- `OnboardingConnectPlan` **只含 3 个动作**：`RememberAndPrepareConnection → StartConnectionService → [可选] RequestNotificationPermission`；
  **不得**引入独立的 BeginConnect / SaveDevice 步骤（保存与 prepare 已由 `rememberAndPrepareConnection()` 一次完成）；
- 失败即停：任一步失败立即中断，不执行后续、不显示假成功；
- 单测：`OnboardingChromeTest` 4 条、`OnboardingConnectPlanTest` 7 条（含"序列不得出现独立 BeginConnect"与 2 条失败即停）；
- Activity 只负责 apply 结果，判定逻辑不得写在 Activity 内（否则无法单测）。

### Task 2.6: 设备显示名（MAC 不外泄）

- 实现 `BondedDeviceItem.onboardingDisplayName()`；
- 单测：`OnboardingDisplayNameTest` 3 条，含"返回值不得包含 address"断言；
- 列表渲染**只绑定该显示名**，禁止使用 `BondedDeviceItem.label`（它拼接了蓝牙地址）。

### Task 3: 全屏向导容器与设备选择页

- `activity_main.xml` 增加全屏容器与显隐切换；
- `SelectIphoneDevice` 页：顶部三条 iPhone 说明 + 下方**全部**已配对设备列表 + 底部「找不到 iPhone？去蓝牙设置」；
- 点选设备 → `rememberAndPrepareConnection()` → 启动服务 → 开始连接 → 最后请求通知权限；
- 配置写入后容器 `GONE`，首页元素恢复，并保留「iPhone 设置帮助」入口。

### Task 4: 文案与资源

- 落 `strings.xml`，逐条核对不出现：位置权限 / 通知监听 / 网络 / 已开源 / 双安卓互传 / 自动识别 iPhone。

### Task 5: 回归与真机验收

- `.\tools\build-i.ps1 -Task verify`（单测 + `lintDebug` + `assembleDebug`）全通过；
- `.\tools\build-i.ps1 -Task release`（`assembleRelease`）全通过；
- 设计 §8 的 11 项真机验收逐条执行；
- 覆盖升级验收：v0.9 RC → 新包，已配置用户不显示向导、设备记忆与历史保留。

## Completion Definition

- **约 206 个单测全绿**（基线 168 + 新增约 38），Lint / Debug / Release 构建通过；
- 六组门禁全部落测试：三态**计算过程**、协调器三态消费、UI 显隐、
  连接动作（含失败即停）、防反复弹框、MAC 不外泄；
- 连接动作与真实源码一致，未新增独立的连接入口；
- 设计 §8 的 11 项真机验收全部 PASS；
- `NeedsRepair` 场景确认不进入首次向导；
- 通知权限被拒绝时连接、自动复制、历史均继续工作且不反复弹框；
- 权限被永久拒绝时引导去系统设置，不再反复弹系统框；
- README 与 `docs/releases/v0.9.0-rc.md` 同步「首次使用」说明（WorkBuddy 负责）。
