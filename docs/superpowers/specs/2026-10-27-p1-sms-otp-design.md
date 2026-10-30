# 双桥 P1：短信验证码识别与一键复制 — 设计

> 状态：待 Codex 验收 ｜ 里程碑：P1（取回通知属性 → 识别 OTP → 只展示验证码 → 一键复制）
> 依据：Apple Notification Center Service (ANCS) Specification
> 上游：P0 里程碑已真机签收（连接 / 服务发现 / 串行订阅 / 接收原始事件 / 断开重连全部 PASS）

---

## Intent

P0 证明了 Android 端能作为 ANCS Consumer **收到通知的元信息**（事件类型、flags、category、count、UID），
但拿不到通知的**内容**。P1 要跨过这条线：向 iPhone 主动索取指定通知的属性，把属性在**内存中**解析、
识别出短信验证码，只把**验证码本身**以 Android 通知的形式展示出来，并提供一键复制。

本阶段同时把 P0 真机联调暴露出的两个连接可靠性缺陷（蓝牙关闭后状态不更新、无自动重连）纳入 P1 前置修复，
因为「属性请求要往返多个 GATT 往返」对连接稳定性比 P0 严苛得多，连接不稳会让 P1 联调反复失败。

## Goal

1. 对 iPhone 上 **Apple Messages（`com.apple.MobileSMS`）** 的通知，能够通过 ANCS Control Point 正确取回
   `AppIdentifier` / `Title` / `Subtitle` / `Message` 四个属性。
2. 在纯 Kotlin 中从 `Title`/`Subtitle`/`Message` 组合文本中识别出短信验证码，输出一个带置信度的候选。
3. 只对「来源是 Apple Messages **且** 识别出 OTP」的通知生成 Android 通知；
   **通知内容只有验证码本身**，不含短信正文、不含发送方、不含时间戳以外的原文。
4. 用户点击通知上的「复制」动作后，验证码进入剪贴板并被标记为敏感；60 秒后尽力清理。
5. 全链路**不落盘**：不写数据库、不写通知历史、不写 SharedPreferences、不写文件、不上云。
6. 补齐 P0 暴露的连接可靠性缺陷：蓝牙关闭感知 + 自动重连退避。

## Non-goals（P1 明确不做，属于 P2 / P3）

- ❌ 微信 / QQ / 其他 App 的通知过滤与转发（P2）
- ❌ 通知历史、数据库、Room、DataStore（P2）
- ❌ 云端服务、账号体系、跨设备同步（P3）
- ❌ 前台常驻服务与开机自启的完整形态（P1 只做「连接存活 + 前台服务占位」的最小可用版本，
  详见 §「P1 前置修复」中的范围裁剪）
- ❌ 通话音频、文件互传、iOS App（项目级永久非目标）
- ❌ 自动填入验证码到其他 App 的输入框（需要无障碍服务，风险与审核成本高，后置）
- ❌ 短信自动回复（ANCS Action 需要 iPhone 侧 App 支持，本项目零 iOS App 原则不适用）

---

## 纠正旧交接文档的三处协议错误

`PROJECT_HANDOFF.md` 早期版本（由 WorkBuddy 于 2026-10-27 产出）在 P1 落地前存在三处协议级错误。
Codex 于 P0 签收时独立复核发现。**本设计以 Apple ANCS Specification 为准，并在此显式纠正**，
旧文档相应章节以本节为准。

| # | 旧文档错误 | 正确事实 | 后果 |
|---|---|---|---|
| 1 | `GetNotificationAttributes` 的 CommandID 写成 `0x01` | **`0x00`** = Get Notification Attributes；`0x01` = **Get App Attributes**（请求体是 AppIdentifier，不是 NotificationUID） | 用 `0x01` 发请求，iPhone 不会返回通知属性，P1 表现为「请求没有响应」 |
| 2 | 声称存在「SMS CategoryID」，打算靠 category 识别短信 | **ANCS CategoryID 没有 SMS**。CategoryID 只有 Other(0) / Social(1) / Scheduling(2) / Email(3) / News(4) / Healthcare & Fitness(5) / Business & Finance(6) / Location(7) / Entertainment(8) | 靠 category 判断短信永远不成立；必须用属性 `AppIdentifier == "com.apple.MobileSMS"`（**大小写敏感**）识别 Apple Messages |
| 3 | 打算用「属性结束标志」判断 Data Source 响应结束 | **协议没有结束标志**。响应是 `CommandID + NotificationUID + (AttributeID + AttributeLength + AttributeValue)*`，**完成判据是「本次请求的所有属性元组都被完整解析」** | 等一个永远不来的结束标志 → 永久挂起；且 BLE 分片可发生在任意字节边界（含头部、长度字段中间、值中间），必须做增量重组 |

> 这三处已同步写回 `PROJECT_HANDOFF.md` 的对应章节，避免下一位接手者被旧描述误导。

---

## ANCS 协议事实（P1 实现依据）

### 服务与特征（P0 已实现，见 `AncsUuids.kt`）

| 名称 | UUID |
|---|---|
| ANCS Service | `7905f431-b5ce-4e99-a40f-4b1e122d00d0` |
| Notification Source | `9fbf120d-6301-42d9-8c58-25e699a21dbd` |
| Control Point | `69d1d8f3-45e1-49a8-9821-9bbdfdaad9d9` |
| Data Source | `22eac6e9-24d6-4bb5-be44-b36ace7c7bfb` |
| CCCD | `00002902-0000-1000-8000-00805f9b34fb` |

P0 已订阅 Notification Source 与 Data Source 两个特征。**P1 新增的动作是向 Control Point 写入请求**，
Control Point 在 P0 中**尚未被订阅**（写操作要求该特征可写 + 订阅其 CCCD 以接收 Response 通知）。

### Command ID（Control Point 请求 / Data Source 响应共用）

| CommandID | 名称 | 请求体 | P1 是否使用 |
|---|---|---|---|
| `0x00` | Get Notification Attributes | `NotificationUID` (uint32, LE) | ✅ **P1 主力** |
| `0x01` | Get App Attributes | `AppIdentifier` (字符串，NUL 结尾) | ❌ P1 不用 |
| `0x02` | Get Notification Attributes (with EmailAddress) | `NotificationUID` + `EmailAddress` | ❌ P1 不用 |

### Attribute ID

| AttributeID | 名称 | 类型 | P1 请求的固定上限 |
|---|---|---|---|
| `0x00` | App Identifier | UTF-8 字符串，NUL 结尾 | 64 bytes |
| `0x01` | Title | UTF-8 字符串 | **128 bytes** |
| `0x02` | Subtitle | UTF-8 字符串 | **128 bytes** |
| `0x03` | Message | UTF-8 字符串 | **2048 bytes** |
| `0x04` | Message Size | uint32 LE | 不请求 |
| `0x05` | Date | uint64 LE（秒，纳秒用 Date+10000×fraction） | 不请求 |
| `0x06` / `0x07` | Positive / Negative Action Label | UTF-8 字符串 | 不请求 |
| `0x08` | Action Identifier | 8 bytes | 不请求 |
| `0x09` | Icon Identifier | UTF-8 字符串 | 不请求 |
| `0x0A` | Image Size | uint32 LE | 不请求 |

> **长度上限是「请求方期望的缓冲区大小」**：iPhone 会把属性内容按该上限截断。
> 因此 Title 截断到 128 bytes、Message 截断到 2048 bytes 是**有意为之**的裁剪，
> 同时也是防止超长正文把内存/通知撑爆的保护。

### Event ID / Event Flags / Category ID（Notification Source）

| EventID | 名称 | P1 行为 |
|---|---|---|
| `0x00` | Notification Added | 触发属性请求 |
| `0x01` | Notification Modified | 触发属性请求（重新取，覆盖旧结果） |
| `0x02` | Notification Removed | 取消该 UID 的待处理请求；若已发出请求则作废其响应 |

| EventFlags 位 | 名称 | 含义 |
|---|---|---|
| `0x01` | Silent | 静默通知 |
| `0x02` | Important | 重要通知 |
| **`0x04`** | **Pre-existing** | **该通知在订阅前就存在**（iPhone 侧的历史重放） |
| `0x08` | Positive Action | 有正向操作按钮 |
| `0x10` | Negative Action | 有负向操作按钮 |

> **关键判据**：P0 真机实测中，订阅/重连瞬间的批量重放 flags=21（`0x01|0x04|0x10`），
> 而实时新通知 flags=16（`0x10`）。**bit2 (`0x04`) 是区分「历史重放」与「实时新通知」的唯一可靠依据**。
> P1 的属性请求队列**必须**用这个位过滤，否则每次重连都会把 iPhone 上积压的全部历史通知
> 重新取回并重新弹一遍验证码通知（uid 每次重连还会从 0 重新编号，uid 不能当跨会话主键）。

| CategoryID | 名称 |
|---|---|
| 0 | Other |
| 1 | Social |
| 2 | Scheduling |
| 3 | Email |
| 4 | News |
| 5 | Healthcare & Fitness |
| 6 | Business & Finance |
| 7 | Location |
| 8 | Entertainment |

### Control Point 请求格式（写入 Control Point 特征）

```
+--------+--------+--------+--------+
| CmdID  |          NotificationUID           |   5 bytes
| 0x00   |      uint32, little-endian        |
+--------+--------+--------+--------+
```

### Data Source 响应格式

```
+--------+--------+--------+--------+--------+--------+
| CmdID  |          NotificationUID           |   5 bytes
| 0x00   |      uint32, little-endian        |
+--------+--------+--------+--------+--------+--------+
| AttrID |        AttributeLength            |   3 bytes
+--------+--------+--------+--------+
|                  AttributeValue            |   AttributeLength bytes
+----------------------------------------------+
| AttrID |        AttributeLength            |   重复
+--------+--------+--------+--------+
|                  ...                       |
+----------------------------------------------+
```

- **没有结束标志**。响应完成判据 = 本次请求的 4 个属性（AppIdentifier / Title / Subtitle / Message）
  的元组全部被完整解析。
- **BLE 分片可发生在任意字节边界**：头部中间、`AttributeLength` 字段中间、`AttributeValue` 中间都可能被切开。
  解析器必须是**增量式**的：喂入任意切分的字节流，输出 0 个或 1 个完整响应。
- Apple 明确说明响应可能按 MTU 拆分后重组，**不应假设一次 `onCharacteristicChanged` 回调就是一个完整响应**。
- 单条响应总长度上限 **8192 bytes**；超过即判定为畸形，丢弃整个响应。

---

## 架构总览

```
┌───────────────────────── iPhone ─────────────────────────┐
│  Apple Messages 通知（正文含验证码）                        │
└───────────────┬──────────────────────────────────────────┘
                │ ANCS
┌───────────────▼──────────────────────────────────────────┐
│ Android 端                                                │
│                                                          │
│  NotificationSource (已订阅, P0)                          │
│        │ event=Added/Modified/Removed + UID              │
│        ▼                                                 │
│  ┌──────────────────────────────────────────┐            │
│  │ NotificationAttributeCoordinator          │  ← P1 新增 │
│  │  · 单请求 in-flight 队列                   │            │
│  │  · pre-existing 位过滤                    │            │
│  │  · 有界去重 + 移除取消                    │            │
│  └────────┬─────────────────────┬───────────┘            │
│           │ 构造请求             │ 解析响应                │
│           ▼                     ▲                         │
│  ┌────────────────┐   ┌──────────────────────────┐        │
│  │ControlPoint    │   │AncsAttributeStreamParser │ ← P1 新增│
│  │CommandBuilder  │←新│ (增量分片重组)            │        │
│  └────────────────┘   └──────────────────────────┘        │
│           │                     ▲                         │
│           │ writeCharacteristic│ onCharacteristicChanged  │
│           ▼                     │                         │
│  ┌──────────────────────────────────────────┐            │
│  │ AncsGattClient (扩展 P0)                  │            │
│  │  + Control Point 订阅                     │            │
│  │  + 蓝牙开关监听 / 自动重连退避             │            │
│  └──────────────────────────────────────────┘            │
│           │                                              │
│           ▼                                              │
│  ┌──────────────────────────┐                            │
│  │ OtpDetector (纯 Kotlin)  │ ← P1 新增                   │
│  │  · 4–8 位候选提取        │                            │
│  │  · 关键词加权            │                            │
│  │  · 误判抑制              │                            │
│  └──────────┬───────────────┘                            │
│             │ 只对 com.apple.MobileSMS 且命中 OTP          │
│             ▼                                             │
│  ┌──────────────────────────┐                            │
│  │ OtpNotificationPresenter │ ← P1 新增                   │
│  │  · 只展示 OTP            │                            │
│  │  · VISIBILITY_PRIVATE     │                            │
│  │  · 复制 action (token)   │                            │
│  │  · ClipboardGuard 60s    │                            │
│  └──────────────────────────┘                            │
└──────────────────────────────────────────────────────────┘
```

### 模块职责边界

| 模块 | 包 | 纯度 | 职责 |
|---|---|---|---|
| `ControlPointCommandBuilder` | `ancs` | 纯 Kotlin | CommandID + UID → 字节数组。无 Android 依赖，可单测 |
| `AncsAttributeStreamParser` | `ancs` | 纯 Kotlin | 字节流增量 → 完整属性响应。无 Android 依赖，可单测 |
| `NotificationAttributeCoordinator` | `ancs` | 纯 Kotlin | 事件流 → 有序请求计划 / UID 取消 / 完成判据。无 Android 依赖，可单测 |
| `OtpDetector` | `otp` | 纯 Kotlin | 文本 → OTP 候选 + 置信度。无 Android 依赖，可单测 |
| `AncsGattClient`（扩展） | `bluetooth` | Android | Control Point 写入、Data Source 回调分发、重连 |
| `OtpNotificationPresenter` | `notify` | Android | 发 Android 通知、复制 action、剪贴板守卫 |

> **分包原则**：所有协议判定与识别逻辑放在**不依赖 Android SDK** 的包里，
> 这样 `:app:testDebugUnitTest`（JVM 单测）就能覆盖绝大多数分支，不需要真机。

---

## 模块设计

### 1. Control Point 命令构造

```kotlin
object AncsCommandId {
    const val GET_NOTIFICATION_ATTRIBUTES = 0x00
    const val GET_APP_ATTRIBUTES = 0x01
    const val GET_NOTIFICATION_ATTRIBUTES_BY_EMAIL = 0x02
}

object AncsAttributeId {
    const val APP_IDENTIFIER = 0x00
    const val TITLE = 0x01
    const val SUBTITLE = 0x02
    const val MESSAGE = 0x03
}

object ControlPointCommandBuilder {
    fun getNotificationAttributes(uid: Long): ByteArray  // 5 bytes
    fun getNotificationAttributesByEmail(uid: Long, email: String): ByteArray  // P1 不用
}
```

- `uid` 必须落在 `0..0xFFFFFFFF`，越界抛 `IllegalArgumentException`（P0 的 UID 是 `Long` 但协议是 uint32）。
- 输出固定 5 bytes：`[0x00, uid&0xFF, (uid>>8)&0xFF, (uid>>16)&0xFF, (uid>>24)&0xFF]`。
- **不提供 `0x01` 的构造入口**，避免误用；`GET_APP_ATTRIBUTES` 常量保留仅供文档与断言引用。

### 2. Data Source 增量分片解析器

```kotlin
data class AncsAttributeResponse(
    val notificationUid: Long,
    val attributes: Map<Int, ByteArray>,   // AttributeID -> 原始字节
)

class AncsAttributeStreamParser {
    fun accept(chunk: ByteArray): ParseOutcome
}
```

`ParseOutcome` 三态：

| 状态 | 含义 | 协调器动作 |
|---|---|---|
| `Incomplete` | 字节还不够，继续等 | 什么都不做 |
| `Complete(response)` | 解析出一整条响应 | 交给协调器匹配 UID |
| `Malformed(reason)` | 长度非法 / 未知 CommandID / 超出总长上限 | **丢弃当前响应**，缓冲重置，脱敏日志 |

**增量解析状态机**（必须能扛住任意切分）：

```
状态：IDLE → CMD → UID → (ATTR_ID → ATTR_LEN → VALUE) → 下一组 / DONE
```

| 阶段 | 需要的字节 | 缺失时 |
|---|---|---|
| CMD | 1 | 缓冲等待 |
| UID | 4 | 缓冲等待 |
| ATTR_ID | 1 | 缓冲等待 |
| ATTR_LEN | 2 | 缓冲等待 |
| VALUE | `AttributeLength` | 缓冲等待，**必须等满 length 字节** |

关键约束：

1. **VALUE 阶段按 length 精确截取**，不能「有多少读多少」——否则分片边界落在 VALUE 中间就会读串。
2. `AttributeLength` 是 uint16 LE，上限 `0xFFFF`；但**单条响应总长上限 8192 bytes**，
   累计字节数超过即判 `Malformed`。
3. `AttributeLength` 为 0 是合法的（空字符串），必须能正确处理并产出空值。
4. 未知 CommandID（≠ `0x00`）→ `Malformed`，丢弃。
5. **解析出响应后，若该 UID 不是当前 in-flight 的 UID** → 协调器丢弃（UID 不匹配），
   解析器本身不报错（协议允许乱序到达，但本实现里应视为异常）。
6. 收到本请求未请求的 AttributeID → 记录脱敏日志后**忽略该元组**（不报错，便于向前兼容）。
7. 解析器**只解析一条响应**：一条响应解析完成后立刻回到 `IDLE`，
   多余字节留在缓冲区等待下一条（iPhone 不会一次发两条，但保持健壮）。

### 3. 单请求队列与协调器

**硬约束：同一时刻只允许一个 Control Point 属性请求处于 in-flight。**

理由：ANCS 的 Data Source 响应不带「响应的是哪个请求」的显式序号之外的保证，
且 iPhone 对并发 Control Point 写入的行为未定义。串行化是唯一稳妥的做法。

```kotlin
class NotificationAttributeCoordinator(
    private val maxQueueSize: Int = 32,
    private val requestTimeoutMs: Long = 10_000L,
) {
    fun onEvent(event: NotificationSourceEvent): CoordinatorAction
    fun onResponse(response: AncsAttributeResponse): CoordinatorAction
    fun onTimeout(): CoordinatorAction
}
```

`CoordinatorAction`：

| Action | 含义 |
|---|---|
| `RequestAttributes(uid: Long)` | 该向 Control Point 写请求了 |
| `None` | 什么都不做 |

规则：

1. **pre-existing 过滤**：`eventFlags` 的 `0x04` 位置位 → **不入队**。
   理由：这是订阅/重连时 iPhone 重放的历史通知，不是新通知。
   P1 不做历史回看，只处理实时新通知。
2. **事件类型分派**：
   - `Added(0x00)` / `Modified(0x01)` → 入队（Modified 走同一队列，重复 UID 需去重）
   - `Removed(0x02)` → **从队列中移除该 UID**；若该 UID 正在 in-flight，则把它标记为「作废」，
     当前请求照常等响应，但响应回来后直接丢弃，不再触发 OTP 处理。
3. **有界去重队列**：
   - 容量上限 `maxQueueSize = 32`，超出时**丢弃最旧**的待处理 UID（新的优先，保证时效性）。
   - 队列内 UID 去重：同一 UID 已在队列中时不重复入队（Modified 只更新其「是否需要重取」的标记）。
4. **串行推进**：
   - 队列非空且当前无 in-flight → 取队首 UID，发 `RequestAttributes(uid)`。
   - 收到 `Complete(response)` 且 UID 匹配 in-flight → **按 UID 累积属性**，判定是否达成完成条件
     （见下条「响应完成判据」）。达成则处理该响应、清空 in-flight、**再推进下一个**；
     未达成则**继续等待同一 UID** 的后续响应（不推进）。
   - 收到响应但 UID 不匹配 → 丢弃响应，**不清空 in-flight**（继续等当前 UID 的超时）。
   - 超时（`requestTimeoutMs = 10s`）→ 放弃当前 UID，记脱敏日志，清空 in-flight，**继续推进下一个**。
5. **响应完成判据（无结束标志的应对方式）**：
   - **解析器**负责的是「把一条完整的 Data Source 响应报文解析出来」，判据是
     `CommandID + NotificationUID + 至少一个完整属性元组` 都已到齐。它**不知道**本次请求了哪些属性。
   - **协调器**负责的是「本次请求的属性是否收齐了」。本实现固定请求 4 个属性
     （AppIdentifier / Title / Subtitle / Message），因此：
     **当这 4 个 AttributeID 全部出现在已累积的属性集合中时，才判定该 UID 完成。**
   - 兼容两种 iOS 行为：一条响应里打包全部 4 个属性（一次到位），
     或一条响应只带 1 个属性（需要 4 次响应才收齐）。两种都正确。
   - 若超时仍未收齐 → 视为**不完整响应**，记脱敏日志并放弃该 UID（**不**用部分属性去识别 OTP，
     避免半截正文产生误判）。

> **设计取舍说明**：Apple 的响应是「一条通知的一批属性」还是「一条通知的一个属性」，
> 实际实现中 iPhone 会把请求的属性**打包在一条响应里**返回，但分片后可能跨多次回调。
> 为了对两种行为都健壮，本设计采用**属性集合收敛判据**：收到属性就累积，
> 集齐 4 个即完成；收不齐则靠超时兜底。同时解析器支持一条响应含多个属性元组。

### 4. GATT 写入与回调集成

在 `AncsGattClient` 上扩展：

1. **订阅 Control Point**：在现有串行订阅序列后追加 Control Point。
   Control Point 需要**可写**属性（`PROPERTY_WRITE` / `WRITE_TYPE_DEFAULT`）
   与 `PROPERTY_NOTIFY`（用于接收 Response 通知）。
2. **写请求**：`gatt.writeCharacteristic(controlPoint, command)`，
   必须在 `onCharacteristicWrite` 回调里再发下一个，**不可并发写**。
3. **Data Source 回调**：P0 已订阅 Data Source，P1 在其 `onCharacteristicChanged` 里把字节喂给
   `AncsAttributeStreamParser`，把结果交给协调器。
4. **通知回调处理**：Control Point 自身的 notification（iPhone 对写请求的 ack）只用于日志，不做业务。

**P1 前置修复（来自 P0 真机联调 FAIL）**：

| 缺陷 | 修复方式 |
|---|---|
| G2 蓝牙关闭后 App 状态不更新 | 注册 `BluetoothAdapter.ACTION_STATE_CHANGED` 广播接收器；`STATE_OFF` → 状态置 `BluetoothDisabled`、停止重连、清空 in-flight；`STATE_ON` → 触发重连 |
| G4 无自动重连 | `connectGatt(autoConnect = false)` 保留（autoConnect 在部分 ROM 上不可靠），**改为自建指数退避重连**：`1s → 2s → 4s → 8s → 16s → 30s → 60s`（上限 60s），成功后重置退避 |
| 无前台服务 | P1 引入**最小前台服务**：`foregroundServiceType="connectedDevice"`，通知通道为最低优先级、不打扰用户。目的是让 App 在后台/息屏时不被回收。**P1 不做开机自启、不做多设备、不做常驻提醒** |

> **范围裁剪说明**：完整的「前台服务 + 开机自启 + 电池优化白名单」属于 P2。
> P1 只做到「连接期间有前台服务保活 + 蓝牙开关感知 + 退避重连」，
> 目的是让 P1 的真机验收（尤其「息屏 30 分钟」与「后台被杀」）可重复通过。
> 若时间紧张，**允许把前台服务推迟到 P1 的 Task 4**，但**必须在 Task 7 真机验收前落地**。

### 5. OTP 识别器

```kotlin
data class OtpCandidate(
    val value: String,        // 例如 "246813"
    val confidence: Int,      // 0..100
    val startIndex: Int,      // 在组合文本中的位置
    val source: OtpSource,    // TITLE / SUBTITLE / MESSAGE
)

object OtpDetector {
    fun detect(texts: List<OtpSourceText>): OtpCandidate?
}
```

**候选提取规则**

| 类型 | 规则 |
|---|---|
| 主候选 | 纯数字，长度 **4–8** |
| 次候选 | 大写字母 + 数字混合，长度 **4–8**，**必须至少含 1 个数字** |

- 混合候选的字母必须是**大写**（小写字母串在英文正文里太常见，误判率高）。
- 数字串超过 8 位 → 直接丢弃（见抑制规则）。
- 候选必须从文本中**按出现顺序**枚举，保证「同置信度取最靠前」可实现。

**置信度评分**（满分 100）

| 因素 | 分值 |
|---|---|
| 基础分（纯数字 4–8 位） | 50 |
| 基础分（字母数字混合，含数字） | 35 |
| 关键词命中（上下文 12 字内） | +30 |
| 长度加分（6 位 +5，8 位 +5） | 0 / +5 / +5 |
| 位于句首或紧跟分隔符（`:` `：` `-` `空格` `,` `，`） | +10 |
| 混合候选且含数字但字母部分 ≥3 | −10 |
| 命中抑制规则 | **直接剔除**，不参与评分 |

**关键词表**（中英双语，命中任一即 +30）：

```
验证码 / 校验码 / 动态码 / 短信码 / 驗證碼 / 动态密码 / 登录码 / 激活码 / 一次性密码
verification code / verify code / security code / one-time password / otp / passcode / confirm code
```

**抑制规则**（命中即剔除该候选）

| 规则 | 判据 | 例子 |
|---|---|---|
| 订单号 | 前文 10 字内含 `订单`/`order`/`单号`/`no.`/`编号` | `订单号 12345678` |
| 金额 | 前文 10 字内含 `金额`/`余额`/`支付`/`支付金额`/`￥`/`¥`/`元`/`RMB`/`CNY`/`USD` | `支付金额 5000` |
| 日期 | 前文 10 字内含 `日期`/`时间`/`到期`/`year`/`month`/`date` | `有效期至 20260931` |
| 手机号 | 候选前后 2 字内含 `手机`/`电话`/`phone`/`tel`/`手机号` | `手机号 13800138000` |
| 长数字串 | 候选长度 > 8 | 11 位手机号、订单长号 |
| 连续数字被截断 | 候选紧邻更长数字串的一部分（如 `13500135000` 中的 `13500`） | 已被「长数字串」覆盖，但需单独防止部分匹配 |
| 重复字符 | 同一字符连续 ≥4 次（`1111`、`aaaa`） | `验证码 1111` → 剔除 |
| 纯年份 | 4 位且落在 2000–2099 且上下文有日期词 | 与「日期」规则重叠 |
| 卡号 | 前文含 `卡号`/`卡尾号`/`尾号`/`card` | `尾号 1234` |

**多候选取舍**

1. 取 `confidence` 最高者；
2. 置信度相同 → 取 `startIndex` **最靠前**者；
3. 再相同 → 取长度更短者（更可能是验证码而非编号）；
4. 最终置信度 `< 40` → 视为**未识别出 OTP**，不生成通知。

**默认不自动复制**：识别出 OTP 也不自动写入剪贴板，必须用户点击通知上的「复制」动作。

### 6. Android 通知 + 复制 + 剪贴板守卫

**通知内容**

| 项 | 值 |
|---|---|
| 标题 | `验证码`（固定文案，**不含发送方、不含正文**） |
| 正文 | **只有验证码本身**，例如 `246813` |
| 大图标 / 小图标 | App 自绘的固定图标，**不使用** iPhone 的图标（避免泄露来源 App 信息） |
| `setVisibility(VISIBILITY_PRIVATE)` | 锁屏时不显示正文 |
| `setPublicVersion(...)` | 锁屏公开版只显示 `收到一条验证码` |
| 分组 / ID | `notificationId = 验证码内容的稳定哈希`（同码覆盖，不同码并存），**不存**到磁盘 |
| 点击行为 | 点击通知本身 → 打开 App 并聚焦该验证码（可选）；**不做自动填入** |

**复制 action 的密钥处理**

- 通知的 `PendingIntent` **不携带 OTP 明文**。
- 携带的是：**UID + 一个内存中的 token**。token ↔ OTP 的映射保存在
  `OtpNotificationPresenter` 的**进程内内存 Map**（`token → OtpCandidate`）。
- 进程被杀后 token 失效 → 复制动作失效（此时通知本身也会随进程被杀消失，可接受）。
- `PendingIntent` 使用 `FLAG_IMMUTABLE`（API 23+）避免被篡改。

**剪贴板处理**

1. 点击「复制」→ 写入剪贴板：
   - API 33+：`ClipboardManager.setPrimaryClip()` 写入后，系统会标记为**敏感**（`ClipDescription.EXTRA_IS_SENSITIVE`），
     Android 13+ 会对敏感剪贴板做自动清除（系统侧行为，App 不依赖它）。
   - API < 33：手动 `ClipDescription` 无法直接标记，改用 `PersistableBundle` + `EXTRA_IS_SENSITIVE`（API 33+ 才支持），
     因此低版本**只能尽力而为**，并在 P1 文档中标注该限制。
2. **60 秒后清理**：`ClipboardGuard` 在 60 秒后读取剪贴板，
   **仅当当前剪贴板内容仍然等于本 App 写入的同一个值**时才清除（`clearPrimaryClip()`）。
   若用户已复制了别的内容，**不动**用户的剪贴板。
3. 清理用 `Handler.postDelayed` / `WorkManager` 不引入（P1 用进程内 `Handler` 即可，进程死了就不用清了）。

### 数据流时序（一次成功的 OTP 通知）

```
iPhone                Android
  │                     │
  │──ANCS Notification Added (event=0, flags=0x10, uid=N)──▶│
  │                     │  coordinator: flags 无 0x04 → 入队
  │                     │  coordinator: 无 in-flight → RequestAttributes(N)
  │◀──Control Point write [0x00, N LE]────────────────────│
  │                     │  in-flight = N
  │──Data Source resp (fragment 1)──▶│  parser: Incomplete
  │──Data Source resp (fragment 2)──▶│  parser: Complete(uid=N, attrs{AppIdentifier,Title,Subtitle,Message})
  │                     │  UID 匹配 → 处理
  │                     │  AppIdentifier == "com.apple.MobileSMS" ?
  │                     │  OtpDetector.detect(...) → 命中?
  │                     │  是 → 生成通知（只含 OTP）
  │                     │  用户点「复制」→ token → 内存 Map 取回 OTP → 写剪贴板
  │                     │  60s 后 ClipboardGuard：剪贴板仍是同一值 → 清除
```

---

## 安全与隐私边界（P1 强约束）

| 规则 | 说明 |
|---|---|
| 正文不落盘 | `Message`/`Title`/`Subtitle` 的原始字节只在内存中存活，处理完即丢弃；**不写** SharedPreferences / Room / 文件 / 日志文件 |
| 不写日志正文 | 所有日志只记录：UID、AttributeID、字节长度、状态码、耗时。**绝不记录**属性值内容 |
| 不记录 OTP | 即使是识别出的验证码，也**不写进日志**。日志里只写 `otp=hit confidence=85 len=6`（长度可以，长度不是敏感信息；如仍存疑可只写 `otp=hit`） |
| 不硬编码 | 不在代码、文档、Git 中写任何真实验证码、联系人、手机号、设备地址、MAC、序列号 |
| 不上云 | P1 无任何网络请求 |
| 通知最小化 | 通知只显示验证码；不显示发送方、不显示正文、不显示原文 |
| 剪贴板不越界 | 清理时只清除「本 App 写入且仍是当前值」的内容，不碰用户其他剪贴板内容 |
| 剪贴板不自动写 | 不自动复制，必须用户主动点击 |

## 异常处理矩阵

| 场景 | 处理 | 用户可见结果 |
|---|---|---|
| Control Point 写入失败（`onCharacteristicWrite` status≠SUCCESS） | 记脱敏日志、清空 in-flight、退避后重试该 UID（最多 2 次），再失败则丢弃 | 无通知 |
| 请求超时（10s 无响应） | 丢弃该 UID，继续下一个 | 无通知 |
| Data Source 响应 UID 不匹配 | 丢弃响应，**不**清空 in-flight | 无通知（继续等当前 UID） |
| 响应 CommandID ≠ 0x00 | 解析器判 `Malformed`，缓冲重置 | 无通知 |
| 属性长度非法 / 响应总长 > 8192 | 解析器判 `Malformed`，缓冲重置 | 无通知 |
| 只收到部分属性就超时 | 丢弃 | 无通知 |
| iPhone 端通知正文为空 | 无候选 → 不生成通知 | 无通知 |
| 蓝牙被关闭 | 状态置「蓝牙已关闭」，停止重连，清空队列 | UI 显示明确提示 |
| 息屏 / 后台 | 前台服务保活；连接断开则退避重连 | 恢复后自动继续 |
| 剪贴板被其他 App 覆盖 | 60s 清理时检测到值不同 → 不动 | 用户剪贴板不受影响 |
| 进程被杀 | 内存 Map 丢失，token 失效 | 通知随进程消失 |

## 错误码与日志规范（脱敏）

统一日志格式：`[<LEVEL>] <component> <event> [k=v ...]`，**禁止**任何自由文本里的正文。

允许的 key：`uid`、`attr`、`len`、`state`、`ms`、`conf`、`code`、`reason`（枚举名，非自由文本）。
`reason` 只允许取自固定枚举（例如 `TIMEOUT`、`UID_MISMATCH`、`MALFORMED_LENGTH`、`UNKNOWN_COMMAND`）。

示例（合法）：
```
[I] attr.coord RequestAttributes uid=42
[I] attr.parser Complete uid=42 attrs=4 total=128
[W] attr.coord Timeout uid=42
[W] attr.parser Malformed reason=MALFORMED_LENGTH
[I] otp.detect Hit conf=85 len=6
```

示例（**非法**）：
```
[I] attr.parser Complete uid=42 message="双桥测试验证码 246813"   ← 含正文，禁止
[I] otp.detect Hit value=246813                                  ← 含 OTP，禁止
```

## P1 真机验收清单

**前置**
1. iPhone：设置 → 通知 → 显示预览 → **始终**（否则正文取不回）。
2. Android：App 已连接，状态 `Ready`。

**用例（全部使用虚构内容，禁止真实验证码 / 联系人 / 私人内容）**

| # | 步骤 | 期望 |
|---|---|---|
| 1 | iPhone 收到一条测试短信：`【双桥测试】验证码 246813，5 分钟内有效` | Android 弹出通知，**只显示** `246813`，不显示正文 |
| 2 | 检查通知 | 标题为「验证码」；锁屏公开版显示「收到一条验证码」；`VISIBILITY_PRIVATE` 生效 |
| 3 | 点「复制」 | 剪贴板内容为 `246813`；Android 13+ 该剪贴板项被标记为敏感 |
| 4 | 等待 60 秒 | 剪贴板被清空（若期间未复制其他内容） |
| 5 | 点复制后立刻手动复制别的文本，等 60 秒 | 用户的剪贴板内容**不被**清除 |
| 6 | iPhone 收到一条**不含**验证码的测试短信：`【双桥测试】今天天气不错` | Android **不弹**通知 |
| 7 | iPhone 收到一条含订单号的短信：`【双桥测试】订单号 12345678 已发货` | Android **不弹**通知（订单号被抑制） |
| 8 | 收到一条金额短信：`【双桥测试】支付金额 5000 元` | **不弹**（金额被抑制） |
| 9 | 断开连接 → 重连 | 状态回到 `Ready`；再发一条测试验证码短信 → 仍能弹出通知 |
| 10 | 关闭手机蓝牙 | UI 状态变为「蓝牙已关闭」（**不再停留在 Ready**） |
| 11 | 重新打开手机蓝牙 | **自动**重连回 `Ready`（无需手动点击） |
| 12 | 息屏 30 分钟后触发一条测试验证码 | 仍能弹出通知 |
| 13 | 检查 App 私有目录 | `files/`、`shared_prefs/`、数据库目录均**无**正文或 OTP 落盘 |

> 验收记录写入 `docs/testing/p1-sms-otp-checklist-result-<date>.md`，
> **不记录**正文、验证码、联系人、设备地址、MAC、序列号。

## 风险与开放问题

| # | 风险 / 问题 | 处置 |
|---|---|---|
| R1 | iPhone「显示预览」设为「解锁时」时，正文取不到，P1 功能实际不可用 | 需用户确认；设计降级为「无法取正文 → 不弹通知」，并在 UI 上提示 |
| R2 | iOS 版本差异可能导致响应分包形态不同 | 解析器按「属性集合收敛」判据实现，同时兼容「一条响应一属性」与「一条响应多属性」 |
| R3 | 前台服务在国产 ROM 上可能被额外限制 | 魅族 Flyme 已实测可后台保活（本次 P0 联调 App 在后台存活）；仍需在 Task 4 验证 |
| R4 | 短时连续多条验证码通知会触发多次通知 | 本阶段按 UID 去重 + 每码一条通知；若用户反馈打扰，再在 P2 加「冷却窗口」合并 |
| R5 | `com.apple.MobileSMS` 在 iOS 16+ 的实际取值 | 需真机抓一次属性响应确认（Task 2/4 联调时验证）；设计中把该值做成**常量且可配置**，便于一处修正 |
| R6 | 若 iOS 返回的 AppIdentifier 含 NUL 终止符 | 解析时统一去除尾部 NUL，且比较时**大小写敏感**全等 |
