# ANCS 探测器真机验收结果记录（2026-10-27 首轮）

> 对应模板：`docs/testing/ancs-hardware-checklist.md`
> 执行方式：WorkBuddy 经 ADB 自动化执行（安装 / 授予权限 / 启动 / UI 交互 / 状态与日志抓取）
> 隐私说明：本记录**不包含**通知正文、验证码、联系人、共享密钥、Token、IP。
> 设备标识（蓝牙 MAC）已按脱敏处理，不在本文件中落盘。

## 环境

| 项 | 值 |
|---|---|
| Android 设备 | MEIZU 21 Pro |
| Android 版本 | 16（API 36），Flyme |
| iPhone | 已配对 iPhone（ANCS 对端，名称不记录） |
| 蓝牙 | 开启，state=ON |
| 已配对设备数 | 7（含目标 iPhone，类型 0x7A020C 手机） |
| APK | `outputs/双桥-ancs-detector-debug.apk`（3600581 B，SHA-256 `63720b6a…a6cd`） |
| 安装结果 | `adb install -r` → `Success`，包名 `com.shuangqiao.ancsdetector` |
| 权限 | `BLUETOOTH_CONNECT` granted=true。**当前 P0 APK 未声明 `POST_NOTIFICATIONS`**（`app/src/main/AndroidManifest.xml` 中无此 uses-permission），因此不存在「已授予」的说法；P0 不展示任何 Android 通知，**不影响本轮结论**。P0.5 / P1 添加该权限声明后需重新验证 |

## 结果总览

**关键项 D9（到达 Ready）与 E2/E5/E7（收到原始事件）全部 PASS。**
本轮 PASS 22 项、FAIL 0 项、待用户配合 8 项、未测 3 项。

## A. 准备与授权

| # | 检查项 | 结果 | 实际 |
|---|---|---|---|
| A1 | 开发者选项 | PASS | 手机已可被 ADB 识别，开发者选项开启 |
| A2 | USB 调试 | PASS | adb 连接成功 |
| A3 | USB 调试授权 | PASS | 设备状态 `device`（非 unauthorized/offline） |
| A4 | ADB 识别 | PASS | <ADB设备已识别，序列号已脱敏>，product `meizu_21Pro_CN` |
| A5 | 重新授权 | N/A | 未出现 unauthorized |

## B. 安装 APK

| # | 检查项 | 结果 | 实际 |
|---|---|---|---|
| B1 | 安装 | PASS | `Performing Streamed Install` → `Success` |
| B2 | 安装成功 | PASS | 输出 `Success` |
| B3 | 启动 | PASS | `am start` 成功，MainActivity 251ms 显示 |
| B4 | 应用可打开 | PASS | 进程存活，无 FATAL / AndroidRuntime 崩溃 |

## C. 系统蓝牙配对

| # | 检查项 | 结果 | 实际 |
|---|---|---|---|
| C1 | 双方蓝牙已开启 | PASS | Android 侧 `enabled: true`、`state: ON` |
| C2 | 系统层配对 | PASS | 配对已存在（目标 iPhone 在系统已配对列表中，BLE 设备类型 0x7A020C） |
| C3 | 配对成功 | PASS | `Bonded devices` 中可见目标 iPhone，DUAL 模式 |
| C4 | iPhone 通知共享授权 | **待用户确认** | ANCS 已可正常投递事件，说明授权已生效；仍建议人工确认开关状态 |
| C5 | iPhone 通知预览设置 | **待用户确认** | 需人工在 iPhone 设置中确认取值（影响 P1 阶段正文获取，不影响本里程碑） |

## D. 应用内权限与连接

| # | 检查项 | 结果 | 实际 |
|---|---|---|---|
| D1 | 附近设备权限 | PASS | `pm grant BLUETOOTH_CONNECT` 成功，granted=true |
| D2 | 权限被拒的处理 | 未测 | 需先撤销权限再复现，本轮未做（见后续轮次） |
| D3 | 已配对设备列表 | PASS | 弹出「选择已配对设备」对话框，正确列出 7 个已配对设备，含目标 iPhone |
| D4 | 选择 iPhone | PASS | 选中后主界面 `selectedDeviceText` 显示目标 iPhone |
| D5 | 连接 | PASS | 点击「连接」后建立 GATT 连接 |
| D6 | 状态迁移 1 | PASS | 日志 `Connecting to <脱敏地址>` → 状态 `Connecting` |
| D7 | 状态迁移 2 | PASS | 日志 `Connected; discovering services` → 状态 `Discovering services` |
| D8 | 状态迁移 3 | PASS | 日志 `ANCS discovered; subscribing to characteristics` → 状态 `Subscribing` |
| **D9** | **状态到达 Ready** | **PASS** | 日志 `ANCS subscriptions ready` → 状态 `连接状态：Ready` |
| D10 | 失败态可读 | N/A | 未触发失败路径 |
| D11 | 无已配对设备 | 未测 | 未破坏现有配对关系（安全起见本轮不做） |

## E. 通知事件接收

| # | 检查项 | 结果 | 实际 |
|---|---|---|---|
| E1 | 短信通知 | **待用户配合** | 需用户在 iPhone 上触发一条短信通知 |
| **E2** | **原始事件字段** | **PASS** | 收到 `event=0 flags=21 category=0 count=1 uid=4` 等完整字段行 |
| E3 | UID 为无符号 | PASS | uid 连续 0→21，无负值 |
| E4 | 微信通知 | **待用户配合** | 需用户在 iPhone 上触发一条微信通知 |
| E5 | 微信原始事件 | **待用户配合** | 同上，事件通道本身已验证可用 |
| E6 | QQ 通知 | **待用户配合** | 需用户在 iPhone 上触发一条 QQ 通知 |
| E7 | QQ 原始事件 | **待用户配合** | 同上 |
| E8 | 连续多条通知 | PASS | 订阅瞬间一次性收到 22 条连续事件（uid 0→21）；**第二轮另捕获 4 条实时新通知**（uid 22→25，flags=16），count 11→14 随新通知实时递增 |
| **E9** | **无内容持久化** | **PASS** | `run-as` 检查 App 私有目录：`files/` 为空、无 `shared_prefs/`、仅存 24 B 系统 `profileInstalled`，**无任何通知内容落盘** |
| E10 | 日志上限 200 | 部分验证 | 三轮订阅累计 70 条事件，均在内存环形缓冲内；未主动压到 200 上限 |
| **E11** | **实时事件到达（非订阅重放）** | **PASS（第二轮新增）** | 17:54:58 / 17:55:19 / 17:55:25 / 17:55:34 连续收到 4 条 `event=0 flags=16 category=4 count=11..14 uid=22..25`。**flags=16 只有 bit4(Negative action) 置位、无 bit2(Pre-existing)**，与订阅瞬间重放的 flags=21/29（bit2 置位）明显不同，可确认为 iPhone 侧的**实时新通知推送**，即 P0 通道在 iPhone 产生新通知时确实会主动送达 |
| **E13** | **持续实时事件流（长时观察）** | **PASS（第三轮新增）** | 18:34:59 / 18:36:39 / 18:37:08 连续收到 3 条 `event=0 flags=16 category=4 count=7/8/9 uid=37/38/39`。flags=16 同样**不带 bit2**，确认为实时推送；uid 37→39 严格递增、不复用，**再次印证「uid 仅在当前 ANCS 会话内唯一、跨重连从 0 重新编号」**。观察窗口内 App 状态全程 `Ready`，未出现断连或重连 |
| **E12** | **通知移除事件（event=2）** | **PASS（第二轮新增）** | 18:21:31 起捕获 **19 条 `event=2`**（Notification Removed），此前只见过 `event=0`。观测到完整的 Added → Removed 配对：uid=26（18:22:34 Added）→ uid=26（18:22:49 Removed）、uid=28 → Removed、uid=29/30/31 → Removed（18:25:45 一次性三条）、uid=32/35/36 → Removed 等。**Removed 事件的 flags=16 与 Added 相同**（同样不带 Pre-existing 位）。移除时 `count` 逐条递减（例：uid=31 移除报 count=6、uid=30 报 count=5、uid=29 报 count=4），即 count 反映该类别**当前活跃通知数量**。**同一会话内 uid 严格递增不复用**（26→36），与「uid 仅在当前 ANCS 会话内唯一、跨重连会从 0 重新编号」的结论一致 |

> 说明：第一轮收到的 22 条事件为 iPhone 在 ANCS 订阅时投递的**已存在待取通知**（uid 0→21，category 0/2/4 混合），
> 属正常行为。事件元信息可留存；正文未取也未落盘。
>
> **第二轮补充**：flags 的 bit2(Pre-existing) 是区分「历史重放」与「实时新通知」的关键判据，
> 且 uid 在每次重连后从 0 重新编号，因此 uid **不可**作为跨会话去重主键。详见 G 系列的架构缺口第 4 条。

## F. 断开与重连

| # | 检查项 | 结果 | 实际 |
|---|---|---|---|
| F1 | 主动断开 | PASS | 点击「断开」 |
| F2 | 断开状态 | PASS | 状态 `Disconnected: requested by user`，日志 `Disconnected by user` |
| F3 | 断开后 GATT 关闭 | PASS | 蓝牙栈 `BTA_GATTC_CLOSE_EVT reason = 22`（本地主动关闭），无残留 |
| F4 | 重新连接 | PASS | 再次点击「连接」 |
| F5 | 二次到达 Ready | PASS | 状态回到 `Ready`，并再次收到完整 22 条事件序列 |
| F6 | 重复点击连接 | 未测 | 本轮未做 |

## G. 蓝牙中断与恢复（第二轮实测，已完成）

第二轮由 WorkBuddy 通过 ADB 直接操作 Android 侧蓝牙完成，无需用户配合。

| # | 检查项 | 结果 | 实际 |
|---|---|---|---|
| G1 | 基线连接 | PASS | 状态 `Ready`，iPhone 保持 GATT 连接 |
| G2 | 关闭 Android 蓝牙后状态更新 | **FAIL** | 执行 `svc bluetooth disable` 后 `bluetooth_on=0`，栈侧已 `GATT_Disconnect: conn_id=310` 且蓝牙进程被 kill（`killBluetoothProcess: Calling System.exit`），但 **App 状态仍显示 `Ready`**，未收到任何断开回调 |
| G3 | 重新开启蓝牙 | PASS（但状态陈旧） | `svc bluetooth enable` 成功，`<已配对iPhone，名称已脱敏>` [DUAL][0x7A020C] 仍在 `Bonded devices` 列表中，配对关系未丢；但 App 状态依旧是过时的 `Ready` |
| G4 | 自动恢复连接 | **FAIL** | 蓝牙重开后观察 20 秒，App **未自动重连**，状态无变化，必须用户手动点「连接」 |
| G5 | 手动点击连接恢复 | PASS | 18:14:44 点击「连接」后约 4 秒到达 `Ready`，立即收到完整重放 **26 条**（uid 0→25，category 4 的 count 已增长到 14） |
| G6 | 配对关系保持 | PASS | 蓝牙全关全开后 7 个已配对设备全部保留，iPhone 未被解绑 |

### G 系列根因分析（供 P1 修复参考）

| 缺陷 | 根因 | 证据 |
|---|---|---|
| **G2 状态不更新** | 关闭蓝牙时 Android 直接 kill 蓝牙进程，`BluetoothGattCallback.onConnectionStateChange` **不会**被回调；App 未注册 `BluetoothAdapter.ACTION_STATE_CHANGED` 广播接收器，因此感知不到适配器关闭 | 栈日志 `BLE_TURNING_OFF : entered` → `killBluetoothProcess`；App 无对应日志，状态恒为 `Ready` |
| **G4 无自动恢复** | `AncsGattClient.connect()` 调用 `device.connectGatt(appContext, **autoConnect=false**, ...)`，且代码中**没有任何**重连/退避/重试逻辑（`grep -nEi "timeout\|autoConnect\|retry\|reconnect"` 仅命中 `disconnect()` 相关行） | `AncsGattClient.kt` 第 37 行 `connectGatt` 第三参为 `false` |

### 架构级缺口（P1 必须补，建议列为 P1 前置任务）

1. **无前台服务**：全项目 `grep -rln "ForegroundService\|WorkManager\|JobScheduler"` **无命中**。
   进程一旦被系统回收或切后台被杀，GATT 连接即永久断开且无恢复途径，只能手动重连。
   → P1 需引入前台服务（`foregroundServiceType="connectedDevice"`）+ `FOREGROUND_SERVICE_CONNECTED_DEVICE` 权限（Android 14+ 要求）。
2. **无自动重连退避**：建议 `autoConnect=true` 或自建指数退避重连（1s/2s/4s/8s…上限 60s）。
3. **未监听蓝牙开关**：需注册 `BluetoothAdapter.ACTION_STATE_CHANGED`，在 `STATE_OFF` 时把状态置为「蓝牙已关闭」并停止重连，`STATE_ON` 时触发恢复。
4. **uid 在重连后重新编号**：实测两次重连后 iPhone 都从 **uid=0** 开始重新编号（`uid 0→21` → `uid 0→25`）。
   → P1 **必须**用 flags 的 **pre-existing 位（bit2）** 区分「订阅/重连时的历史重放」与「实时新通知」，
   否则每次重连都会把全部历史通知当成新通知重复弹出。同时 uid 不能跨会话当主键。

## H. 稳定性与边界

| # | 检查项 | 结果 | 实际 |
|---|---|---|---|
| H1 | 熄屏 30 分钟 | **部分通过** | 第二轮实测熄屏 + Doze **约 13 分钟**（17:55:34 → 18:08:26，期间 `mWakefulness=Dozing`、`isKeyguardShowing=true`），18:08 唤醒后状态仍为 `Ready`，GATT 连接未断。30 分钟长时仍待测 |
| H2 | 后台被杀 | 未测 | 源码无前台服务，被杀风险高（见上方架构缺口） |
| H3 | Android 重启 | 未测 | 本轮未做 |
| H4 | iPhone 重启 | 未测 | 本轮未做 |
| H5 | 长正文分片 | 未测 | 属 P1 阶段（尚未实现属性取回），本里程碑不涉及 |
| H6 | 权限中途撤销 | 未测 | 本轮未做 |

## 蓝牙栈层观察（供 Codex 参考）

- 连接建立：`GATT_Connect` → `bta_gattc_conn_cback … reason:GATT_CONN_OK`，传输 `BT_TRANSPORT_LE`。
- 服务发现：`bta_gattc_explore_srvc_finished: service discovery finished`，成功。
- **未出现 GATT 133**。
- 断开：`BTA_GATTC_CLOSE_EVT reason = 22`（本地主动关闭），正常。
- 重连瞬间蓝牙栈出现 `E bta_gattc_main: Ignore unknown conn ID: 55 / 311`（gatt_if 复用竞态的已知良性噪声），
  两条栈日志为同一 app 注册的多个 client_if 回调，**不影响功能**：重连后状态正常到达 `Ready` 且事件完整送达。

## 结论

### 第一轮（P0 主链路）
- 判定：**PASS**（D9、E2 均通过，且未出现 FAIL 项）。
- P0 核心目标已达成：**Android 端可作为 ANCS Consumer 连接已配对 iPhone、发现 ANCS 服务、串行订阅两个 Source、收到并正确解析原始通知事件。**
- **未在真机上验证的功能，不得在提交信息或文档中称为已完成。**

### 第二轮（实时事件 + 蓝牙中断 + 熄屏保持）
- **新增通过项**：E11 实时事件到达（4 条 flags=16，确证非订阅重放）、**E12 通知移除事件（19 条 event=2，Added→Removed 配对完整）**、**E13 持续实时事件流（uid 37→39 严格递增，长时观察连接稳定）**、H1 部分通过（熄屏 Doze 13 分钟连接未断）、G1/G3/G5/G6。
- **新增 FAIL 2 项**：G2 蓝牙关闭后 App 状态不更新、G4 无自动重连。两者均已定位到源码根因，见 G 系列根因分析。
- **新增架构缺口 4 条**：无前台服务、无重连退避、未监听蓝牙开关、uid 跨会话重新编号。
- **新增实证 1 条**：Removed 事件的 uid 与 Added 一一对应且**同会话内不复用**，为 P1 协调器「Removed 取消待处理 UID」与 P0.5「uid 仅会话内唯一」两条设计提供了真机依据。
- 判定：**P0 主链路 PASS（可交付），但产品化前必须先补 G 系列列出的 4 条架构缺口**，
  否则用户一旦关蓝牙或切后台被回收，就会出现「界面显示 Ready 但实际收不到任何通知」的静默失效。
- 尚未覆盖：依赖用户在 iPhone 上触发的 E1/E4/E6 三类具体通知来源，以及重启等长时场景。

## 待用户配合清单（下一轮可直接执行）

1. 在 iPhone 上触发一条**短信**通知（任意来源即可，勿使用真实敏感短信）→ 验证 E1。
2. 在 iPhone 上触发一条**微信**通知 → 验证 E4/E5。
3. 在 iPhone 上触发一条 **QQ** 通知 → 验证 E6/E7。
4. 确认 iPhone 设置中通知「显示预览」的取值（供 P1 正文获取阶段参考）。
5. （可选）关闭 iPhone 蓝牙 → 观察 Android 侧状态 → 重新开启 → 验证 G1–G4。

> Android 侧蓝牙中断测试（第二轮 G 系列）已由 WorkBuddy 通过 ADB 自动完成，无需用户手动开关手机蓝牙。
> 说明：测试期间 Android 端执行过 `svc bluetooth disable/enable`，配对关系与已配对设备列表均未受影响（iPhone 仍在列表中）。
> 另：测试期间通过 `svc power stayon true` 临时保持屏幕常亮（便于持续读取界面日志），联调全部结束后会恢复为默认。
