# 双桥（ShuangQiao）项目交接文档

> 版本：v1.0 ｜ 生成时间：2026-10-27 ｜ 编码：UTF-8
> 本文档面向**新接手的 Codex 开发会话**，读完即可独立推进后续阶段。

---

## 给新 Codex 的执行指令（先读这段）

1. **先读本文**，再读 `AGENTS.md`，再读 `docs/superpowers/specs/` 与 `docs/superpowers/plans/` 下的最新设计/计划。
2. **检查工作区**：`git log` / `git status` / 现有测试，确认当前进度与本文描述一致。
3. **列计划再改代码**：把下一阶段拆成可独立验证的小任务，一次只推进一个，勾选式跟踪。
4. **最小改动**：不重构无关代码，不引入新依赖而不先说明理由，不动已通过测试的行为。
5. **每阶段必须真机验收**：单测通过 ≠ 功能完成。未在真机上验证过的功能，**不得**在提交信息、文档或汇报里称为"已完成"。
6. **严禁声称未验证功能已完成**。汇报用词区分"已实现并真机验证" / "已实现未真机验证" / "计划中"。
7. **禁止写入 C 盘**：工程文件、Gradle 缓存、Android 用户目录、临时文件全部落 I 盘；需要临时目录时用本项目 `work/`。
8. **禁止记录敏感信息**：通知正文、验证码、联系人、共享密钥、证书私钥、Token、IP 一律不得写进代码、文档、测试夹具或 Git 历史。
9. **本机文档/表格/图表落地交给 WorkBuddy**（通过 codex-bridge 通道下达），你负责纯代码开发、代码修改与测试。
10. **不确定就标注**：技术选型自己拍板并写明理由；只有真正需要用户决定的产品问题才回退给用户，不要把普通技术选择退回给用户。

---

## 1. 产品定位

双桥是一个 **iPhone → Android 的本地通知桥接 App**。核心价值只有两件事：

- **验证码不再手抄**：iPhone 收到的短信验证码通知，自动出现在 Android 上，可一键复制。
- **关键通知不漏看**：iPhone 上的微信、QQ 以及用户自己指定 App 的通知，实时转发到 Android。

### 1.1 目标用户

- 同时携带 iPhone 和 Android 两台设备的用户，主机是 iPhone，但大量操作、输入、支付确认在 Android 端完成。
- 典型场景：iPhone 收到银行/平台验证码短信，人在用 Android 手机；在 Android 上收到消息通知却要在 iPhone 上翻找。
- 不是"双机用户都要看全部通知"——只解决**关键通知的跨端可达性**。

### 1.2 核心使用流程

```
iPhone 收到通知
   → iOS 系统 ANCS 服务（无需安装任何 iPhone App）
   → BLE GATT 广播
   → Android（双桥 App，作为 ANCS Consumer）
   → 解析事件 → 取回属性（AppIdentifier/Title/Subtitle/Message/Date）
   → 标准化 → OTP 识别 → Android 通知栏展示 + 识别到验证码时提供「复制」动作
```

### 1.3 第一版范围（已确定）

| 能力 | 说明 |
|---|---|
| 连接方式 | **仅本地蓝牙 ANCS**。不做中继服务器、不做云端、不做 Wi-Fi 直连 |
| 短信/验证码 | 接收 iPhone 短信通知，识别验证码，支持一键复制 |
| 指定 App 通知 | iPhone 的微信、QQ 及用户勾选的其他 App 通知转发到 Android |
| 平台 | Android 接收端 + iPhone 系统 ANCS 服务端（iPhone 侧零 App） |

### 1.4 明确的非目标（本版一律不做）

- ❌ 电话音频 / 通话（iPhone 通话在 Android 上响起或接听）
- ❌ 文件互传（照片、文档等）
- ❌ 云同步 / 服务器中继 / 任何形式的上传
- ❌ iPhone 端 App（不是"暂缓"，是**架构上不需要**）
- ❌ 通知历史长期存储、通知统计报表
- ❌ 平板 / 折叠屏专项适配
- ❌ Android 端作为**通知发送源**（那是旧项目 DualBridge 的方向，见 §10）

---

## 2. 核心架构

### 2.1 为什么 iPhone 端不需要 App

iOS 的沙盒模型禁止普通 App 读取其他 App 的通知，**也不存在官方的"读系统通知"API**。一个 iPhone App 无法主动抓取微信/QQ/短信的通知内容。

但 **ANCS（Apple Notification Center Service）** 是 iOS 系统自带的一项蓝牙服务：只要 iPhone 与某台设备在系统蓝牙里完成配对，该设备就可以作为 **ANCS Consumer** 订阅 iPhone 的通知事件，**在用户授权的前提下**收到通知的属性（标题、副标题、正文、日期）。这正是本项目的技术基础：

- 通知数据**由 iOS 系统主动推送**，不需要 iPhone 上装任何东西；
- 需要用户**主动配对**并**授权**（设置里"共享系统通知"类开关，名称随 iOS 版本略有差异）；
- 传输完全在**本地蓝牙**，不经服务器、不经互联网。

### 2.2 与 vivo/OPPO 配套 App 的差别

市面上的跨端 App（如 vivo/OPPO 的"互联"）多走 **厂商私有方案**：同账号登录后由厂商云端中转，或在同厂设备间走私有协议。差别：

| 维度 | 厂商互联 | 双桥（本项目） |
|---|---|---|
| 中转链路 | 厂商云服务器 | **无服务器，纯本地 BLE** |
| 跨品牌 | 基本限同厂生态 | iPhone ↔ 任意 Android，**不限品牌** |
| 数据留存 | 过云 | **不过网** |
| 权限成本 | 登录厂商账号 | 一次系统蓝牙配对 + 授权 |
| 能做什么 | 互联投屏、文件、音频 | **只做通知**（本版） |
| 前提 | 同厂生态 | iPhone 与 Android 跨厂配对 |

**结论**：双桥不与厂商互联竞争"多设备协同"，只做一件厂商方案覆盖不到的跨厂场景——iPhone 通知到 Android，且不经过任何服务器。

### 2.3 Android 侧 ANCS 技术架构

```
┌─────────────────────────────────────────────────────────┐
│  UI 层（Jetpack Compose / 原生 View 择一，MVP 用原生）  │
│  连接状态 · 设备选择 · 通知列表 · 设置 · 白名单          │
└───────────────┬─────────────────────────────────────────┘
                │ StateFlow / Flow
┌───────────────▼─────────────────────────────────────────┐
│  ViewModel 层：状态持有、生命周期安全、一次性事件         │
└───────────────┬─────────────────────────────────────────┘
                │
┌───────────────▼─────────────────────────────────────────┐
│  领域层（纯 Kotlin，可单测，不依赖 Android 框架）         │
│  · 通知标准化模型  · OTP 识别器  · App 过滤/白名单判定  │
│  · 存储模型（仅内存 + 可选短期历史）                    │
└───────────────┬─────────────────────────────────────────┘
                │
┌───────────────▼─────────────────────────────────────────┐
│  协议层：ANCS 协议实现                                    │
│  · UUID 常量  · Notification Source 事件解析             │
│  · Data Source 分片重组  · Control Point 请求构造         │
│  · 事件 ID / 类别 / UID 无符号与小端处理                 │
└───────────────┬─────────────────────────────────────────┘
                │
┌───────────────▼─────────────────────────────────────────┐
│  传输层：BLE GATT 客户端                                 │
│  · 连接  · 服务发现  · 特征订阅（串行）· 断线重连        │
│  · CCCD 写入  · 前台服务保活  · 权限门控                 │
└─────────────────────────────────────────────────────────┘
```

**分层原则（已由探测器阶段验证）**：协议解析层必须是**纯 Kotlin**，不引用任何 `android.*` 类型，这样通知源事件解析、OTP 识别等核心逻辑可脱离设备做单元测试。

---

## 3. BLE / ANCS 服务发现与订阅流程

### 3.1 关键 UUID（Apple 规范值，已在探测器中实现）

| 名称 | UUID | 用途 |
|---|---|---|
| ANCS Service | `7905f431-b5ce-4e99-a40f-4b1e122d00d0` | 苹果通知中心服务 |
| Notification Source | `9fbf120d-6301-42d9-8c58-25e699a21dbd` | 通知事件通知特征（Notify） |
| Data Source | `22eac6e9-24d6-4bb5-be44-b36ace7c7bfb` | 通知属性内容特征（Notify） |
| Control Point | `69d1d8f3-45e1-49a8-9821-9bbdfdaad9d9` | 属性请求特征（Write） |
| CCCD | `00002902-0000-1000-8000-00805f9b34fb` | 客户端配置描述符 |

### 3.2 订阅时序（必须串行，不可并发）

```
connectGatt(TRANSPORT_LE)
   │  onConnectionStateChange(STATE_CONNECTED)
   ▼
discoverServices()
   │  onServicesDiscovered
   ├─ 找不到 ANCS Service            → Failed("ANCS service not found")
   ├─ 三个特征缺任一                 → Failed("ANCS characteristics are incomplete")
   ▼
订阅 Notification Source
   ├─ setCharacteristicNotification(true)
   ├─ 写 CCCD = ENABLE_NOTIFICATION_VALUE
   │  onDescriptorWrite(GATT_SUCCESS)
   ▼
订阅 Data Source（同样两步）
   │  onDescriptorWrite(GATT_SUCCESS)
   ▼
状态 = Ready
```

> **串行是硬要求**：Android 的 GATT 写操作队列在多数机型上只允许一个 outstanding 操作，同时写两个 CCCD 会导致第二个回调错乱或超时。探测器阶段已用 `AncsSubscriptionPlan` 把这一顺序固化为可单测的显式状态机。

### 3.3 事件与属性获取两段式

ANCS 是**两段式**协议，务必理解清楚，否则实现会走偏：

1. **Notification Source** 推来 8 字节事件包，只含**元信息**，不含正文：
   ```
   byte 0      eventID        事件 ID：0=Added / 1=Modified / 2=Removed
   byte 1      eventFlags     事件标志位域：bit0=Silent / bit1=Important /
                               bit2=PreExisting / bit3=PositiveAction / bit4=NegativeAction
   byte 2      categoryID     类别（Other/Social/Scheduling/Email/News/…）
   byte 3      categoryCount  该类别下**当前活跃通知**的数量
   byte 4..7   notificationUID 通知 UID（小端 uint32）
   ```
   > `Added/Modified/Removed` 是 **EventID（byte 0）** 的取值，**不是 EventFlags**。
   > `categoryCount` 只描述**该类别当前活跃通知的数量**，不是"待取事件数"，也不是"事件队列长度"。
2. 收到事件后，**主动用 UID 去 Data Source 取属性**：向 Control Point 写 `GetNotificationAttributes` 命令（**`commandID=0x00`** + UID，小端 uint32），iPhone 通过 Data Source 特征回送属性数据（AppIdentifier / Title / Subtitle / Message / Date / 以及 Action 标识）。

> ⚠️ **协议勘误（2026-10-27，Codex P0 复核发现，本节已按 Apple ANCS Specification 修正）**
>
> 1. `GetNotificationAttributes` 的 CommandID 是 **`0x00`**，**不是 `0x01`**；`0x01` 是 **Get App Attributes**（请求体是 AppIdentifier，不是 NotificationUID）。
> 2. ANCS **没有 SMS 类别**。CategoryID 只有 Other(0) / Social(1) / Scheduling(2) / Email(3) / News(4) / Healthcare & Fitness(5) / Business & Finance(6) / Location(7) / Entertainment(8)。**短信必须靠属性 `AppIdentifier == "com.apple.MobileSMS"`（大小写敏感）识别**。
> 3. Data Source 响应**没有「属性结束标志」**。响应格式为 `CommandID(0x00) + NotificationUID(uint32 LE) + (AttributeID + AttributeLength(uint16 LE) + AttributeValue)*`；**完成判据是「本次请求的属性元组全部被完整解析」**。BLE 分片可发生在任意字节边界（含头部、长度字段中间、值中间），必须做增量重组。
>
> 上述三条以 `docs/superpowers/specs/2026-10-27-p1-sms-otp-design.md` 为准；旧版本描述已被本勘误取代。

**关键点**：**必须先订阅 Data Source，才能取到正文**。只订阅 Notification Source 只能知道"有通知来了"，拿不到任何内容。

### 3.4 探测器阶段已实现 / 未实现

| 能力 | 状态 |
|---|---|
| 8 字节 Notification Source 解析（无符号 + 小端 UID） | ✅ 已实现 + 有单测 + **已真机验证**（2026-10-27 魅族 21 Pro） |
| GATT 连接、服务发现、串行订阅、失败态清理 | ✅ 代码已实现、通过编译与 Lint；纯 Kotlin 的**状态标签与订阅顺序模型有单测**；Android `BluetoothGatt` 回调链**未做直接单测**，但**已于 2026-10-27 在真机上验证通过**（到 `Ready`、断开重连成功） |
| Data Source 订阅（CCCD 写入） | ✅ 已实现 + **已真机验证**（2026-10-27 订阅成功，P1 尚未取回属性） |
| Control Point 请求属性 + Data Source 重组 | ❌ **未实现**，下一阶段任务 |
| 通知正文展示 | ❌ 未实现 |

> 当前日志里的 `event=/flags=/category=/count=/uid=` 就是第 1 段元信息；拿到正文是下一阶段的事。

---

## 4. 通知解析与标准化

### 4.1 原始属性 → 标准通知模型

Data Source 回送的是**属性片段流**，不是一次性完整报文。必须实现分片重组：

- 每个片段带**命令 ID + 属性 ID**；
- 同一属性可能跨多个片段（短信正文尤其长）；
- 协议**没有「结束标志」**：必须按 `AttributeID + AttributeLength(uint16 LE) + AttributeValue` 逐元组解析，
  **本次请求的属性全部解析完整才算响应完成**（属性集合收敛判据）；
- BLE 分片可发生在**任意字节边界**（含头部、长度字段中间、值中间），必须增量重组；
- **必须限制单条通知的最大字节数**（推荐 4KB～8KB，P1 取 8192），防止异常/恶意长度导致内存膨胀；
- 所有字符串按 UTF-8 解码，**保留原始大小写与全角字符**（验证码对大小写敏感）。

### 4.2 标准化通知模型（建议字段）

```kotlin
data class NormalizedNotification(
    val uid: Long,                 // ANCS notificationUID
    val appIdentifier: String,     // com.tencent.mm 等
    val title: String,
    val subtitle: String,
    val message: String,
    val dateMillis: Long,
    val categoryId: Int,           // ANCS 原始类别
    val actionIds: List<String>,    // iPhone 上可用的操作（复制/回复等）
)
```

### 4.3 解析层硬性要求

- 协议解析保持**纯 Kotlin**，可脱离 Android 单测（探测器阶段已确立此模式）。
- 任何**长度异常、未知属性 ID、非法命令**都必须**降级忽略并记日志**，绝不能崩溃、绝不能产生半截正文。
- 事件 ID 与 UID 都要用**无符号**语义处理；UID 是小端 uint32，超过 `Int.MAX_VALUE` 时不能变负数（探测器阶段已用 `Long` 承载）。

---

## 5. 验证码（OTP）识别与一键复制

### 5.1 候选提取规则（建议默认值）

- **长度**：4–8 位纯数字，或 4–8 位数字/大写字母混合。
- **上下文关键词**（命中则提升置信度）：`验证码`、`校验码`、`动态码`、`口令`、`安全码`、`一次性密码`、`OTP`、`code`、`passcode`、`verification`。
- **优先级**：含关键词的候选 > 短信正文里独立的短数字串。
- **误判抑制（重要）**：
  - 排除**订单号、流水号、金额、日期、卡号后四位、金额小数**等场景；
  - 排除紧邻货币符号或"元/¥/$"的数字；
  - 排除明显长于 8 位或纯重复字符（`11111`、`00000`）的串；
  - 排除手机号片段（11 位、1 开头）。
- **可识别多个候选**：正文含多个 4–8 位数字串时，展示**最靠前 + 置信度最高**的一个，其余不展示，避免误复制。

### 5.2 复制策略（默认，已确定）

- **默认不自动复制**。验证码落到剪贴板必须由用户**显式点击**通知上的「复制」动作。
  - 理由：自动复制会覆盖用户剪贴板里其他内容，且无法确认用户当下确实要这个验证码。
- Android 13+ 写入剪贴板时标记为**敏感**（`ClipDescription.EXTRA_IS_SENSITIVE`），避免在剪贴板建议里明文展示。
- 复制后**尽力 60 秒后清理**剪贴板：仅当剪贴板内容仍等于我们写入的验证码时才清空（避免误删用户后来复制的内容）。低版本系统上尽力而为，不承诺强保证。

### 5.3 交互建议

- 通知栏用 `RemoteInput`/自定义 action 提供「复制」按钮，点击即可完成复制并给出轻提示。
- 识别到验证码时，在通知标题或摘要中**只显示验证码本身**（不显示正文），避免在锁屏上泄露完整内容。
- 锁屏可见性默认设为**不显示正文**（`VISIBILITY_PRIVATE` + 不含敏感内容），由用户设置决定。

---

## 6. 微信 / QQ / 指定 App 通知过滤

### 6.1 过滤维度

| 维度 | 依据 | 说明 |
|---|---|---|
| App 标识 | ANCS `AppIdentifier` | 形如 `com.tencent.mm`、`com.tencent.mobileqq` |
| 类别 | ANCS `categoryID` | Other(0) / Social(1) / Scheduling(2) / Email(3) / News(4) / Healthcare & Fitness(5) / Business & Finance(6) / Location(7) / Entertainment(8) —— **没有 SMS 类别** |
| **短信识别** | ANCS `AppIdentifier` 属性 | **`"com.apple.MobileSMS"`（大小写敏感全等）** —— 这是识别 Apple Messages 的唯一可靠依据 |
| 标题关键词 | 通知标题 | 兜底规则 |

### 6.2 默认策略（建议默认值）

- **默认不转发全部 App 通知**：转发范围由**用户显式启用**决定，默认只保留 Apple Messages 的验证码通道。
  设置页提供**App 白名单**：可预置常用候选项（微信、QQ、日历、邮件、短信验证码类 App）供一键勾选，
  但**候选项默认不全部勾选**，需用户明确启用。
- 白名单为空时，**仅转发 Apple Messages**（`AppIdentifier == "com.apple.MobileSMS"`，保证验证码场景永远可用），并在 UI 上明确提示"当前仅转发短信"。
- 类别过滤：按 `categoryID` 做粗筛（Social / Scheduling / Email / News 等默认开，`Other` 默认开但可一键关闭）；**短信不走 categoryID 判定**，一律走 `AppIdentifier`。
- 支持按**标题关键词**追加自定义规则（高级用法，非必需）。

### 6.3 白名单数据

- 只存 `AppIdentifier` 字符串（如 `com.tencent.mm`），**不存设备标识、不存用户账号**。
- 使用 `SharedPreferences` 或 DataStore 持久化，属于**非敏感**用户偏好，可安全落盘。
- 通知正文的**内容**永远不进白名单配置、不进任何持久化存储。

---

## 7. 权限与前后台运行策略

### 7.1 权限矩阵

| 权限 | 用途 | 申请时机 |
|---|---|---|
| `BLUETOOTH_CONNECT`（API 31+） | 连接已配对设备 | App 首次打开或点击连接时 |
| `BLUETOOTH_SCAN`（API 31+） | 后续版本若支持扫描选设备 | 本版不需要（只列已配对设备），暂不申请 |
| `BLUETOOTH` / `BLUETOOTH_ADMIN`（≤ API 30） | 旧版本兼容 | 声明时带 `maxSdkVersion="30"` |
| `POST_NOTIFICATIONS`（API 33+） | 展示转发出来的通知 | App 首次打开时 |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_CONNECTED_DEVICE`（API 34+） | 前台服务保活 | 启动前台服务前 |

> 探测器阶段已实现 `BluetoothPermissionPolicy`（API 31+ 只申请 `BLUETOOTH_CONNECT`），该结构可保留扩展。

### 7.2 前后台策略（建议默认值）

- **前台**：Activity 可见时，连接由 ViewModel 持有，随生命周期收敛。
- **后台**：需要持续接收时启用**前台服务**（`foregroundServiceType="connectedDevice"`），常驻一条低优先级、不打扰的通知（"双桥正在监听 iPhone 通知"），可折叠。
  - Android 8+ 必须用前台服务，否则后台连接会被回收。
  - Android 14+ 前台服务类型必须声明并通过 `FOREGROUND_SERVICE_CONNECTED_DEVICE` 权限。
  - Android 15+ 对 `connectedDevice` 类型有额外限制（需满足 Bluetooth 条件），需实测。
- **厂商保活**：小米/华为/OPPO/vivo 会额外杀后台。缓解手段（按性价比排序）：
  1. 引导用户给 App 加电池优化白名单/自启动权限（设置页提供跳转按钮）；
  2. 前台服务常驻通知；
  3. 依赖系统 `BluetoothGatt` 自身的重连机制。
- **重连策略**：指数退避重连（建议 1s → 2s → 5s → 10s → 30s 封顶），连接失败或断开后自动重试；用户主动断开则停止重连。

---

## 8. 隐私与安全要求

> 这是本项目的**最高优先级约束**，任何实现不得违反。

- **通知内容仅在本地内存处理**：只在 Android 设备上处理，不上传、不经过任何服务器、不经过云。
- **默认不保存正文**：通知正文默认仅驻留内存，用于展示与复制。
- **可选短期历史**：默认关闭；若用户开启，仅保存**脱敏摘要**（App 名 + 收到时间），正文不落盘；保留上限与自动过期（建议 24 小时）由用户设置。
- **日志脱敏**：日志只记录 `AppIdentifier`、类别、事件 ID、长度等**元信息**；**禁止**打印标题/正文/验证码。探测器阶段已只记 `event/flags/category/count/uid`，符合此要求。
- **不持久化通知内容**：探测器阶段内存日志上限 200 条且不落盘，后续版本沿用此原则。
- **用户主动授权**：配对与"共享系统通知"授权都由用户在系统层完成，App 不绕过。
- **说明 iPhone「显示预览」的影响**：iPhone 通知设置里的"显示预览"若设为"解锁时"，锁屏状态下 ANCS 可能拿不到正文（只有标题或空正文）。必须在 App 的帮助文案里讲清楚：**想收到完整正文，iPhone 需将通知预览设为"始终"**，同时在 Android 侧对空正文做友好提示。
- **密钥与设备标识**：共享密钥、证书私钥、Token、设备 MAC/BLE ID 一律不得硬编码、不得写入文档、不得提交 Git。
- **不越权访问**：只读取 ANCS 推送的通知，不读取 iPhone 其他数据。

---

## 9. 异常处理、日志策略与测试矩阵

### 9.1 异常处理清单

| 异常 | 期望行为 |
|---|---|
| 权限被拒绝 | 明确提示并给出跳转系统设置的入口；**不发起连接** |
| 蓝牙关闭 | 提示开启蓝牙；不发起连接 |
| 适配器不存在 | 提示设备不支持 BLE |
| 无已配对设备 | 空状态提示"请先在系统设置中与 iPhone 配对" |
| 找不到 ANCS 服务 | 状态置 `Failed("ANCS service not found")` 并干净关闭 GATT |
| 特征不完整 | 状态置 `Failed("ANCS characteristics are incomplete")` 并关闭 GATT |
| GATT 状态码非 SUCCESS | 置 `Failed`，关闭 GATT，展示可读原因 |
| 重复点连接 | **先关闭旧 GATT** 再建新连接（探测器已实现 `closeActiveGatt()`） |
| 远端断开 | 置 `Disconnected("remote device closed")`，按退避策略重连 |
| 分片长度异常 | 丢弃该属性片段、记日志、不崩溃 |
| 未知事件/属性 ID | 忽略并记日志 |
| 应用被系统杀死 | 前台服务保住连接；否则重开后自动恢复 |

> **P0.5 实现口径更正（2026-10-27，Codex 复核后）**：上表末行的「应用被系统杀死 → 前台服务保住连接」在 **P0.5 阶段不成立**。
> 因为「设备地址永不落盘 / 不进 Intent」与「重投 Intent 恢复连接」无法同时严格成立，**P0.5 取隐私优先**：
> 前台服务返回 `START_NOT_STICKY`、启动 Intent **不携带设备地址**，进程被系统回收后**不自动恢复**，需用户重新打开 App 发起连接。
> 同理，**蓝牙关闭时前台服务不停**（`ACTION_STATE_CHANGED` 接收器必须注册在 Service 上，否则蓝牙重开后无法自动重连，G4 修复会失效）；
> 前台通知改为「蓝牙已关闭」，仅**用户主动断开**才停服务。
> 详见 `docs/superpowers/specs/2026-10-27-p0-5-connection-reliability-design.md`。

### 9.2 日志策略

- 分层：协议层日志（原始事件元信息）、连接层日志（状态迁移）、业务层日志（过滤判定、OTP 识别结果）。
- 敏感信息一律不落日志（见 §8）。
- 内存环形缓冲，默认上限 200 条；可配置。
- 崩溃/异常日志**不含通知内容**。

### 9.3 测试矩阵

**单元测试（纯 JVM，不需设备）**
- 通知源事件：合法 8 字节包 / 超长 / 短包 / 全 0xFF 无符号边界 / 小端 UID 超过 `Int.MAX_VALUE`
- 状态机：各状态 label、终态判定、串行订阅顺序推进
- 权限策略：不同 API 等级返回的权限集合
- 分片重组：单片 / 多片 / **任意字节边界切分** / **协议无结束标志（按属性集合收敛判完成）** / 超长保护
- OTP 识别：纯数字 / 字母数字 / 带关键词 / 订单号误判 / 金额误判 / 手机号误判 / 多候选
- 白名单：默认只转 Apple Messages、其他 App 由用户显式启用、App 匹配

**真机测试（必做，逐台记录）**
- 配对与授权 / ANCS 服务发现 / 订阅到达 Ready / 短信事件 / 微信事件 / QQ 事件 / 分片长正文 / 断开重连 / 熄屏 30 分钟 / 离开范围 / 重启恢复 / 厂商杀进程后恢复 / 多通知连续

**多品牌矩阵**
Pixel、三星、小米、OPPO、vivo、一加、realme、荣耀、魅族、XREAL Beam Pro。

### 9.4 主要风险

| 风险 | 影响 | 应对 |
|---|---|---|
| iPhone 通知预览设为"解锁时" | 拿不到正文 | 文档与 UI 明确引导设为"始终"；空正文时给出提示 |
| iPhone 专注模式 / 免打扰 | 通知不推送 | 文档说明；无法绕过系统设计 |
| 蓝牙断开、距离过远 | 漏收 | 退避重连 + 前台服务 + UI 状态可见 |
| GATT 133 错误 | 连接失败 | 已知 GATT 栈错误；退避重连 + 失败原因可见化 |
| 数据分片 | 正文截断/乱序 | 完整分片重组 + 长度上限 + 单测 |
| 重复通知 | 同一通知显示多次 | 以 UID 去重（UID 唯一标识） |
| 后台被杀 | 静默漏收 | 前台服务 + 厂商白名单引导 |
| iPhone 重启 / Android 重启 | 连接丢失 | 启动即自动重连 |
| 连续多条通知 | 事件堆积 | 类别计数 `categoryCount` 提示待取事件数，串行取属性 |
| 厂商定制 ANCS 差异 | 部分机型行为不同 | 以多品牌真机矩阵逐台验证，不做"100% 兼容"承诺 |

---

## 10. 旧项目 DualBridge 的相关状态

只记录与本项目相关的部分：

- 旧项目 `DualBridge` 位于同级的 `outputs/DualBridge/`，方向是 **Android → iPhone**（Android 读取通知 → 加密 → 中继 → iPhone 接收），已验证该方向链路可用。
- **本项目方向相反**：**iPhone → Android**，走 ANCS 本地蓝牙，与旧项目的中继服务器方案**不共用代码、不共用密钥、不共用协议**。
- 旧项目遗留的**共享密钥、证书、IP、Token、账号等敏感数据一律不迁移、不写入本项目文档、不提交 Git**。
- 旧项目可作为"跨端通知产品形态"的参考实现，但**技术路径不可复用**；仅在需要参考交互设计时查阅。

---

## 11. 技术调研基线（开工前先审计，别盲目从零写）

- 优先**审计/参考**采用 **Apache-2.0** 许可的开源实现：
  - **NotiSync ANCS Bridge**（ANCS 消费端实现参考）
  - **ANCSReader**
- 审计要点：订阅时序是否串行、Control Point 命令构造是否正确、分片重组是否完整、UID 是否按无符号+小端处理、是否处理了 `categoryCount`。
- **保留许可证声明**：若复用代码片段或移植实现，需在仓库内保留原项目的 LICENSE 与 NOTICE，并在来源处注明出处。
- 审计结论先形成短文档，再决定复用范围（全部自研 / 局部借鉴 / 直接复用）。
- 现有 `DualBridge` 协议文档 `outputs/DualBridge/protocol/envelope-v2.md` **不适用于**本项目（方向与链路均不同），不要照抄。

---

## 12. 阶段计划与验收标准

| 阶段 | 内容 | 可观测验收标准 |
|---|---|---|
| **P0 连接/配对**（进行中） | Android ANCS 连接探测器：配对、授权、服务发现、特征订阅、原始事件 | 状态依次到 `Connecting → Discovering services → Subscribing → Ready`；iPhone 触发通知后日志出现 `event=/flags=/category=/count=/uid=`；断开后能重连 |
| **P1 短信与验证码** | Control Point 取属性 + Data Source 重组 + OTP 识别 + 一键复制 | iPhone 收到含验证码的短信 → Android 通知展示验证码 → 点「复制」成功 → 剪贴板内容正确（Android 13+ 标记敏感） |
| **P2 微信/QQ 正文** | 完整正文解析 + App 白名单 + 通知展示 | 微信/QQ 通知到达 Android 并显示完整标题/正文；非白名单 App 按规则不展示；锁屏不泄露正文 |
| **P3 稳定性** | 前台服务、重连、熄屏/离开/重启恢复 | 熄屏 30 分钟仍能收到；离开范围再回来自动重连；Android 重启后自动恢复；厂商杀进程后能恢复 |
| **P4 多品牌** | Pixel/三星/小米/OPPO/vivo/一加/realme/荣耀/魅族/XREAL 逐台验证 | 每台一份通过/失败记录 + 设备型号 + Android 版本 + 失败原因（不含敏感信息） |

**验收纪律**：每阶段需在**真机**上完成并留下可复核记录；单元测试通过不能替代真机验收。

---

## 13. 当前进度快照（2026-10-27）

- 分支 `codex/ancs-detector`，HEAD `c0520bc`。
- 提交：`d8e1269`（ANCS 通知源解析器）、`da5af09`（GATT 连接与订阅）、`c0520bc`（已配对设备选择与探测器界面）。
- 已通过：`:app:testDebugUnitTest`、`:app:lintDebug`、`:app:assembleDebug`。
- 产物：`outputs/双桥-ancs-detector-debug.apk`（SHA-256 见 `outputs/BUILD_INFO.txt`）。
- 源码结构：`ancs/`（协议）+ `bluetooth/`（传输）+ `ui/`（权限策略）+ `MainActivity`/`MainViewModel`（界面）。
- **未完成（关键）**：真机联调。ADB 已就绪但无已授权 Android 设备，因此"能否到 Ready""iPhone 通知能否产生原始事件"**尚未验证**。
- 真机验收步骤见 `docs/testing/ancs-hardware-checklist.md`。

---

## 14. 已知风险与待确认事项

### 14.1 已由工程判断拍板（不需问用户）

| 事项 | 决定 | 理由 |
|---|---|---|
| 第一版连接方式 | 仅本地蓝牙 ANCS | 用户已确定；且不需服务器、无隐私风险 |
| iPhone 端是否装 App | 不装 | iOS 不开放读通知 API，ANCS 是唯一可行路径 |
| OTP 是否自动复制 | 不自动，需用户点击 | 避免覆盖剪贴板、避免误操作 |
| 白名单为空时的行为 | 仅转发 Apple Messages（`com.apple.MobileSMS`） | 保证验证码场景永远可用；**不能靠 categoryID 判短信** |
| 历史存储 | 默认关闭，可选脱敏摘要 | 隐私优先 |
| 技术栈 | Kotlin + 原生 View（起步） | 探测器阶段**已真机验证**可用，UI 复杂度上来再评估 Compose |
| 包名 | `com.shuangqiao.ancsdetector` | 已定，后续沿用 |
| 最低系统 | minSdk 26（Android 8.0） | 探测器已定；`targetSdk` 随版本推进 |
| 兼容承诺口径 | "支持 Android 10+ 大部分主流安卓"，**不承诺任意安卓 100%** | 厂商差异客观存在，夸大承诺会误导用户 |
| 密钥/设备标识 | 不硬编码、不入库 | 安全底线 |

### 14.2 需用户决定的问题（少量，建议在 P1 之后一次性确认）

1. **支持的最低 Android 版本**：本项目内部最低 8.0，但对外宣传是否直接定 "Android 10+"（P4 多品牌测试范围）？
2. **是否需要"回复"能力**：iPhone 通知上的"回复"动作能否在 Android 侧触发？涉及 ANCS Action 支持，工作量差异较大（本版默认**不做**）。
3. **历史保留策略**：是否需要保留最近的通知摘要列表？保留多久？
4. **多设备**：是否需要同时监听多台 iPhone？本版默认**单设备**。
5. **通知样式**：Android 端是否需要保留 iPhone 原始图标/应用名样式，还是统一使用双桥自己的样式（本版默认统一样式，实现简单）。

---

## 15. 下一步任务清单

**立即（阻塞项）**
1. [ ] **接入 Android 真机**：开启开发者选项 + USB 调试，USB 连接电脑并授权调试，确认 `adb devices` 可见设备。
2. [ ] 按 `docs/testing/ancs-hardware-checklist.md` 逐项执行 P0 验收，记录状态迁移与原始事件字段。

**P0 收尾**
3. [ ] 真机联调发现的问题逐条修复（重点关注：订阅是否真到 `Ready`、iPhone 通知是否产生事件、GATT 133）。
4. [ ] 修复后重跑 `:app:testDebugUnitTest` / `:app:lintDebug` / `:app:assembleDebug`，更新 `outputs/BUILD_INFO.txt`。

**P1（短信与验证码）**
5. [ ] 实现 Control Point `GetNotificationAttributes` 命令构造（**commandID=0x00**）与写入。
6. [ ] 实现 Data Source 分片重组（任意字节边界增量解析、属性长度精确截取、总长 8192 上限、UTF-8、**按属性集合收敛判完成、无结束标志**）。
7. [ ] 实现 OTP 识别器 + 单元测试（含订单号/金额/手机号误判用例）。
8. [ ] 实现 Android 通知展示 + 「复制」action + 敏感剪贴板标记 + 60 秒尽力清理。

**P2（微信/QQ 与过滤）**
9. [ ] 实现 App 白名单（SharedPreferences/DataStore）+ 默认策略。
10. [ ] 实现通知正文展示、锁屏可见性控制、帮助文案（iPhone 预览设置引导）。

**P3（稳定性）**
11. [ ] 前台服务（`connectedDevice`）+ 常驻通知 + 开机自启。
12. [ ] 指数退避重连 + 厂商保活引导页。
13. [ ] 熄屏/离开/重启/杀进程场景真机验证。

**P4（多品牌）**
14. [ ] 逐台真机验证并产出矩阵记录。

---

> 交接完成。有疑问先查本文 §4.2 默认决定表与 §14，仍不确定再问用户，不要把普通技术选型退回给用户。
