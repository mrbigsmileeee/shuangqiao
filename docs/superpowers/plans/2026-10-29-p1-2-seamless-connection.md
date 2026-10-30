# 双桥 P1.2 无感连接 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 首次选择并配对 iPhone 后，双桥在后续打开时自动恢复设备并连接；正常路径不再要求选择设备或点击连接。

**Architecture:** 用应用私有配置保存 `SavedDevice`；Android 层把 bonded 设备转换成纯 Kotlin 快照，`StartupCoordinator` 只返回动作。`ConnectionRepository` 继续独占连接状态机，并增加幂等启动、24 次失败暂停及明确重试入口；设备配对失效属于独立 `DeviceSetupState`，不混入 GATT 状态。

**Tech Stack:** Kotlin、Android 原生 View、StateFlow、SharedPreferences、JUnit 4、现有 `tools/build-i.ps1`；零新依赖、零 Robolectric。

**Spec:** `docs/superpowers/specs/2026-10-29-p1-2-seamless-connection-design.md`

## Global Constraints

- P1.1 自动复制、120 秒倒计时、历史二进制格式和通知业务语义不得改变。
- `StartupCoordinator`、`StartupAction`、`DeviceSetupState`、`BondedDeviceSnapshot` 必须零 Android import。
- 正常已配置路径不得显示或依赖“连接”按钮。
- `POST_NOTIFICATIONS` 不得阻断 BLE/前台服务连接；`BLUETOOTH_CONNECT` 是硬门。
- 退避序列保持 `1/2/4/8/16/32/60` 秒；第 24 次失败暂停，不宣称配对丢失。
- 不新增 INTERNET、位置权限、通知监听权限；不做开机自启、后台复活或自动 removeBond。
- 所有构建命令使用 `tools/build-i.ps1`，环境和临时目录留在 I 盘。
- 每个任务严格 RED → 验证失败 → GREEN → 全量相关测试 → 精确提交。

## Review Focus

1. **重复生命周期回调：** onCreate/onResume 连续触发时只能启动一条连接；Task 2/3/4 分别用决策和 Repository 幂等测试固定。
2. **权限快照不可用：** 未授权时不能把空 bonded 列表误判为配对失效；Task 2 要先返回权限动作。
3. **主动断开与进程重建：** 同进程 `DisconnectedByUser` 必须 NoOp，新进程初始 Idle 才自动恢复；Task 2 测试两种输入。
4. **24 次边界：** 第 23 次仍排程，第 24 次不得创建新计时器；Task 3 精确断言调度次数和状态。
5. **通知权限拒绝：** Service 已启动、连接继续，且不反复启动第二条连接；Task 4 用纯策略测试和源码接线审查覆盖。

---

## File Map

**Create**
- `app/src/main/java/com/shuangqiao/ancsdetector/device/SavedDevice.kt` — 保存设备领域模型。
- `app/src/main/java/com/shuangqiao/ancsdetector/device/LastDeviceStore.kt` — 存储接口。
- `app/src/main/java/com/shuangqiao/ancsdetector/device/StringPreferences.kt` — 可测试的最小键值接口。
- `app/src/main/java/com/shuangqiao/ancsdetector/device/PreferencesLastDeviceStore.kt` — 纯 Kotlin 存储实现。
- `app/src/main/java/com/shuangqiao/ancsdetector/device/AndroidStringPreferences.kt` — SharedPreferences 薄适配器。
- `app/src/main/java/com/shuangqiao/ancsdetector/startup/StartupCoordinator.kt` — 纯决策模型与动作。
- `app/src/test/java/com/shuangqiao/ancsdetector/device/PreferencesLastDeviceStoreTest.kt`
- `app/src/test/java/com/shuangqiao/ancsdetector/startup/StartupCoordinatorTest.kt`

**Modify**
- `app/src/main/java/com/shuangqiao/ancsdetector/ShuangqiaoApp.kt` — 装配设备存储。
- `app/src/main/java/com/shuangqiao/ancsdetector/MainViewModel.kt` — 生成 bonded 快照、设备设置状态和启动动作。
- `app/src/main/java/com/shuangqiao/ancsdetector/MainActivity.kt` — 执行动作、即选即连、权限顺序和 UI 入口。
- `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/AncsConnectionState.kt` — 中文标签和 `ReconnectPaused`。
- `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/ConnectionRepository.kt` — 幂等、失败上限和显式重试。
- `app/src/main/java/com/shuangqiao/ancsdetector/ui/ConnectionUiPolicy.kt` — 消费设备设置态与连接态。
- `app/src/main/res/layout/activity_main.xml` — 正常隐藏连接按钮，保留动态主/辅助动作。
- `app/src/main/res/values/strings.xml` — 傻瓜式中文文案。
- `app/build.gradle.kts` — 内部 RC 版本号 `0.9.0` / `2`。
- Existing tests for Repository/UI/permission policies.

---

### Task 1: 上次设备存储

**Files:** Create `device/*` 五个文件与 `PreferencesLastDeviceStoreTest.kt`; Modify `ShuangqiaoApp.kt` only for store assembly after tests pass.

**Interfaces:**
- Produces: `data class SavedDevice(val address: String, val label: String?)`
- Produces: `interface LastDeviceStore { fun read(): SavedDevice?; fun save(device: SavedDevice); fun clear() }`
- Produces: `interface StringPreferences { fun getString(key: String): String?; fun putString(key: String, value: String?); fun remove(vararg keys: String) }`
- Produces: `class PreferencesLastDeviceStore(preferences: StringPreferences) : LastDeviceStore`

- [ ] Write RED tests: save/read round trip; clear removes both keys; blank/missing address returns null; blank label normalizes to null; no timestamp key exists.
- [ ] Run `./tools/build-i.ps1 -Task test` and verify failures are missing production types.
- [ ] Implement the pure Kotlin model, interfaces and store with keys `last_device_address` / `last_device_label`.
- [ ] Implement `AndroidStringPreferences` as the only file importing SharedPreferences; add `ShuangqiaoApp.lastDeviceStore` using private preference name `shuangqiao_last_device`.
- [ ] Re-run `./tools/build-i.ps1 -Task test`; expected all tests PASS.
- [ ] Commit only Task 1 app files: `feat(p1.2): persist last paired device`.

### Task 2: 纯 Kotlin 启动决策

**Files:** Create `startup/StartupCoordinator.kt` and test.

**Interfaces:**
- Produces: `data class BondedDeviceSnapshot(val address: String, val label: String)`
- Produces: `sealed interface DeviceSetupState { Unconfigured; data class Configured(...); data class NeedsRepair(...) }`
- Produces: `sealed interface StartupAction { ShowSetup; RequestBluetoothPermission; RequestBluetoothEnable; data class RestoreAndConnect(val device: SavedDevice); data class ShowNeedsRepair(val stale: SavedDevice); NoOp }`
- Produces: `fun StartupCoordinator.resolve(savedDevice, bondedDevices, hasBluetoothPermission, isBluetoothEnabled, connectionIntent, connectionState): StartupAction`

- [ ] Write RED tests for: no saved device; missing permission before bonded validation; Bluetooth off; valid saved address restores current system label; stale address needs repair; Connecting/Active/Ready/Waiting return NoOp; `DisconnectedByUser` returns NoOp; new-process-equivalent Idle restores.
- [ ] Run targeted test and verify missing coordinator failure.
- [ ] Implement ordering: active/user-disconnected guard → no saved device → permission → Bluetooth power → bonded match → restore/repair.
- [ ] Verify coordinator source has no `android.` imports and all tests pass.
- [ ] Commit Task 2 files: `feat(p1.2): decide seamless startup actions`.

### Task 3: Repository 幂等与 24 次暂停

**Files:** Modify `AncsConnectionState.kt`, `ConnectionRepository.kt`, `ConnectionRepositoryTest.kt`, related state tests.

**Interfaces:**
- Produces: `AncsConnectionState.ReconnectPaused`
- Produces: idempotent `beginConnection()`
- Produces: `fun retryAfterPause()`
- Maintains: current `ReconnectBackoff` sequence unchanged.

- [ ] Write RED test: repeated `beginConnection()` in Connecting/Discovering/Subscribing/Ready/Waiting does not add transport connects or close active transport.
- [ ] Write RED boundary test: failure 23 schedules retry; failure 24 yields `ReconnectPaused` and does not schedule another handle.
- [ ] Write RED reset tests: Ready, `retryAfterPause`, Bluetooth OFF→ON clear failure count/backoff; user disconnect never increments.
- [ ] Run targeted repository tests and verify expected failures.
- [ ] Implement minimal state/counter/idempotency changes without touching ANCS attribute/OTP/history code.
- [ ] Localize remaining state labels; keep technical details only in internal logs.
- [ ] Run repository tests, then full `./tools/build-i.ps1 -Task test`.
- [ ] Commit Task 3 files: `feat(p1.2): pause repeated reconnect failures`.

### Task 4: Android 自动接线与傻瓜式 UI

**Files:** Modify `ShuangqiaoApp.kt`, `MainViewModel.kt`, `MainActivity.kt`, `ConnectionUiPolicy.kt`, layout, strings, and UI policy tests.

**Interfaces:**
- Consumes: Tasks 1–3 outputs.
- Produces: `MainViewModel.resolveStartupAction(hasBluetoothPermission: Boolean): StartupAction`
- Produces: `StateFlow<DeviceSetupState>` and UI control model with primary/secondary actions.

- [ ] Write RED pure tests for UI policy across Unconfigured, Configured+Idle, active connection, ReconnectPaused and NeedsRepair.
- [ ] Write RED source-level policy test asserting `startConnectionService()` occurs before notification permission launch and `connectButton` normal path is gone/hidden.
- [ ] Implement ViewModel conversion from `bondedDevices()` to `BondedDeviceSnapshot`; stale saved device clears store and publishes NeedsRepair only after coordinator action.
- [ ] Make onCreate/onResume call one `applyStartupAction`; repository state prevents duplicate connection.
- [ ] Change picker selection to save then immediately connect.
- [ ] Start foreground service before separately requesting POST_NOTIFICATIONS; denial leaves connection running.
- [ ] Implement dynamic actions: 设置 iPhone / 重新尝试 / 重新配对; re-pair opens system Bluetooth settings and never calls removeBond.
- [ ] Hide old connect button in normal paths; preserve explicit disconnect.
- [ ] Run UI/policy tests and full `./tools/build-i.ps1 -Task test`.
- [ ] Commit Task 4 files: `feat(p1.2): auto connect remembered iphone`.

### Task 5: RC 构建、回归和交付准备

**Files:** Modify `app/build.gradle.kts`; do not modify P1.1 business modules.

- [ ] Write/update build configuration assertion for `versionName=0.9.0`, `versionCode=2` if an existing source assertion pattern is available; otherwise verify with `aapt dump badging` after build.
- [ ] Run `./tools/build-i.ps1 -Task verify`; require all tests, lint and assemble PASS.
- [ ] Compare `git diff --name-only ab72924..HEAD` plus working diff to ensure no OTP/history serializer/dispatcher semantic changes.
- [ ] Build internal Debug RC only; do not call it public Release and do not distribute externally.
- [ ] Hand each commit and final diff to WorkBuddy for independent review.
- [ ] After review PASS, copy APK to `outputs/双桥-p1-2-rc-debug.apk`, compute SHA-256 and prepare true-device checklist.
- [ ] True-device gates: force-stop/open auto Ready; no picker/click; Bluetooth OFF→ON; permission restore onResume; stale bond repair UI; ReconnectPaused retry; P1.1 OTP/history regression.

## Completion Definition

- Normal repeated use requires zero device-selection and zero connect-button taps.
- JVM tests cover all startup actions and exact 24-failure boundary.
- Existing P1.1 tests and Bluetooth recovery tests remain green.
- Internal RC APK builds with I-drive environment; no public distribution before P1.3 Release signing gate.
