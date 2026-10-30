# 双桥 P1.1：验证码自动复制与历史记录 — 设计（最终校正版 v2.2）

> 状态：v2.2 为进入代码实现前的**最终计划版本**（二审 `2026-10-28-214522` 返工）｜ 里程碑：P1.1（验证码到达即自动复制 + 本地历史记录 + 原生 View 浏览）
> 依据：Apple Notification Center Service (ANCS) Specification；P1 设计 `2026-10-27-p1-sms-otp-design.md`
> 上游：P1（取回属性 → 识别 OTP → 隐私通知 → 一键复制）已真机签收，RC1 三审通过、真机验收 PASS。
> **本里程碑硬性前提：P1 RC1 的最终 PASS 结论保持不变，P1.1 不得回归 P1 已签收行为。**
> **版本说明：v2 为第一轮计划审查后的返工版，逐条落实 8 项修正（见 §修正对照表）。**
> **v2.1 政策更新（2026-10-28 用户确认）：双桥按「功能与效率优先」执行，隐私问题不再作为开发阻断项。**
> 真机测试可直接使用实际收到的验证码；验收材料/报告可显示验证码（以方便测试为准）；
> 本地出现真实验证码无需专门清理。仅保留三条底线：
> ① 不把通知内容主动上传到网络；② 不把验证码写入持续刷新的调试日志；③ 不把密钥/证书私钥/Token 硬编码进源码。
> 外传或密钥泄漏才是真正的阻断问题。

---

## 修正对照表（v1 → v2）

| # | 第一轮审查提出的问题 | v2 落点 |
|---|---|---|
| 1 | 历史范围被错误缩窄（只存验证码/微信/QQ，其他丢弃） | §历史记录范围：改为**收录全部实时通知**，"全部"= 所有，`onResolved` 触发范围扩到**所有 App** |
| 2 | 无法显示「豆瓣 验证码……」 | §来源显示：来源名优先 APP_LABELS，否则取通知 `title`（如「豆瓣」），否则 bundle 末段，否则「其他」 |
| 3 | 连续相同验证码提前清空 | §统一剪贴板控制器：引入**复制代次编号 `generation`**，每次写入重启完整 120s 计时 |
| 4 | 历史文件乱序覆盖 | §历史存储：单 `Mutex` 串行写 + 临时文件 + 原子替换（`Files.move(ATOMIC_MOVE)`） |
| 5 | 计划误引 Robolectric | §测试策略：全部改为**接口注入的普通 JVM 单测**，引入 `Clock`/`TaskScheduler`/`ClipboardWriter` 可注入接口，**不引入任何新依赖** |
| 6 | 首页保留大调试日志 | §C 混合首页：移除大日志框，改为紧凑连接状态 + 最新验证码卡片 + 筛选 + 长列表 |
| 7 | 通知文案未改 | §隐私通知：统一为「验证码已自动复制」，复制按钮仅作备用 |
| 8 | 3 天/50 条/倒计时测试不全 | §测试清单：补齐可控制时钟、同码重复计时、3 天边界、第 51 条淘汰、进程重启恢复等用例 |

## 修正对照表（v2 → v2.2，二审 2026-10-28-214522，仅实现问题、不涉隐私）

| # | 二审提出的问题 | v2.2 落点 |
|---|---|---|
| 1 | 短信标题为「豆瓣」时被固定显示「短信」 | §来源显示：`deriveSource` 改为 **title 优先**（非空 title → 如「豆瓣」），APP_LABELS 仅作 title 为空时的回退 |
| 2 | Repository 提前依赖 Task 5 才创建的剪贴板控制器 | §HistoryRepository：`copyOtp` 改为**注入式复制函数** `otpCopier: (String) -> Boolean`（默认 no-op），Task 5 才接线真实控制器 |
| 3 | Service 执行顺序与失败隔离未定义 | §统一分发器：新增**纯 Kotlin `ResolvedNotificationDispatcher`**，严格按「存历史 → 自动复制 → 发通知」执行，**任一步 `runCatching` 失败不阻断后续步骤** |
| 4 | 连续到达时磁盘可能被旧异步写入覆盖 | §HistoryStorage：写入带**单调递增 revision**，storage 记录 `lastWrittenRevision`，**revision 更小的写入直接跳过**，磁盘最终=最新快照 |
| 5 | 手写 JSON 解析器脆弱 | §HistorySerializer：改**版本化二进制格式**（`DataOutputStream`，魔数+版本+计数+长度前缀 UTF-8 字段），JDK 标准读写，容错保留 |
| 6 | 原子写失败可能丢旧历史 | §HistoryStorage 回退策略：ATOMIC_MOVE 失败 → 旧文件先改名 `*.bak` → tmp 改名为正式文件；**任一步失败都恢复/保留旧文件** |
| 7 | `OtpTokenStore` 仍为 60s | §剪贴板：`OtpTokenStore` 有效期同步改 **120s**（与剪贴板保留期一致） |
| 8 | 计划引用了脚本不支持的构建任务 | §构建命令：`tools/build-i.ps1` **只支持 `test` / `build` / `verify`**，所有命令已修正 |
| 9 | 试图用 JVM 单测直接实例化 Android Service/Receiver/Notification | §测试策略：Service/Receiver/Notification 的 Android 壳**不做 JVM 实例化**，编排逻辑抽成纯 Kotlin 类用 fake 单测；Android 壳由 build + 真机验收覆盖 |
| 10 | 3 天边界未固定 | §TTL：**恰好 3 天保留，超过 3 天 1 毫秒删除**（判定：`now - ts > 3天` 删除，`== 3天` 保留），测试钉死该边界 |
| 11 | 顶部卡片缺少倒计时与过期状态 | §C 布局：最新验证码卡片**每秒刷新剩余秒数**（120s → 0），过期后显示「复制已过期」并禁用卡片复制按钮 |
| 12 | ANCS UID 被当跨会话主键 | §HistoryRecord：`id` 用 **`UUID.randomUUID()`** 在 record 时生成；ANCS uid 仅作内部参考字段，不参与持久化主键 |

---

## Intent

P1 证明了 Android 端能作为 ANCS Consumer 取回 iPhone 通知属性、识别短信验证码、以隐私通知展示并支持**手动**一键复制，但有两个体验缺口：

1. 用户必须**手动点击**通知上的「复制验证码」才能拿到码——验证码到达后仍需解锁、下拉、点按，步骤多、易错过。
2. 通知一闪而过（且 `setAutoCancel`），**没有任何历史留存**，用户事后想回看"之前推送过来的信息"无从下手。

P1.1 在 P1 协议与识别能力**完全复用**的基础上，补两件事：
- **验证码到达即自动复制**到剪贴板（无需点按），并保留 120 秒（同值才清空，且同码重发重新计满 120s）；
- 把**所有实时通知**（无论 App、无论是否含码）的最小可读信息持久化到**应用私有文件**，跨进程与重启保留，并以**原生 View**（不引入 RecyclerView / Room 等新依赖）在 App 内浏览：顶部最新验证码卡片 + 全部/验证码/微信/QQ 筛选 + 列表（普通通知默认一行、点击展开全文、每条验证码独立一键复制）。

## Goal

1. 任意 App 解析出 OTP 时，**自动**把验证码写入剪贴板（不再依赖手动点通知）；剪贴板保留 120 秒，仅当内容仍是本 App 写入的同一值才清除，且**同码再次到达会重新计满 120 秒**（代次保护）。
2. 把**全部实时通知**写入历史：OTP 记录存验证码本身；其余记录存来源名/标题与正文。历史上限 **50 条**、**保留 3 天**。
3. 历史在**进程被杀与手机重启后仍存在**（从私有文件冷加载，串行+原子写保证不损坏）。
4. App 内以原生 View 提供浏览（**C 布局**：紧凑连接状态 + 顶部「最新验证码卡片」+ 筛选标签 + 长列表），**移除大调试日志框**。
5. 全程**不引入 Room、RecyclerView、kotlinx.serialization、Robolectric 等新依赖**；持久化用原生文件 + 手写轻量序列化；核心模型/策略/存储/控制器为纯 Kotlin 以便**接口注入的 JVM 单测**覆盖。
6. **放宽** P1 的「正文绝不持久化」限制（历史文件可存全部通知的来源/标题/正文/验证码），但**仍禁止**把正文、验证码写入日志（log）；通知、Intent 的隐私约束维持 P1 不变。
7. 隐私通知文案统一为「验证码已自动复制」，其中的复制按钮仅作备用。

## Non-goals（P1.1 明确不做）

- ❌ 自动填入验证码到其他 App 输入框（需无障碍，后置）
- ❌ 云端、账号体系、跨设备同步（P3）
- ❌ 历史的编辑 / 删除 / 搜索 / 导出（P1.1 只做写入与浏览；清理仅靠 3 天 TTL 与 50 条上限）
- ❌ 修改 P1 的 ANCS 协议解析、OTP 识别算法、蓝牙重连等已签收逻辑（仅在其上叠加，必要的最小改动见 §架构总览）
- ❌ 改变 `com.apple.MobileSMS` 的识别与通知行为（P1 已签收，保持原样）

---

## 与 P1 的关系（增量，不是重写）

| 维度 | P1 现状 | P1.1 增量（v2） |
|---|---|---|
| 取属性范围 | Fetch 所有 app 的属性，但只 `onResolved` 短信 | **扩展为对所有已取属性的 App 调用 `onResolved`**（其余 App 不再在内存丢弃，统一进入历史） |
| 验证码复制 | 仅手动点通知「复制验证码」 | **新增自动复制**（到达即写剪贴板，代次计时 120s）；手动复制改为经统一控制器，作为备用 |
| 剪贴板保留 | 60 秒，同值才清 | **120 秒**，同值才清 + **代次编号防同码提前清空** |
| 通知 | 隐私通知「收到一条验证码」+ 手动复制 action | **文案改为「验证码已自动复制」**（P1 对所有 OTP 弹）；复制按钮保留为备用 |
| 持久化 | 零落盘 | **新增** 应用私有文件历史（**全部实时通知**） |
| UI | 连接状态 + 事件日志（大日志框） | **移除大日志框**，改为 C 布局：紧凑状态 + 最新验证码卡片 + 筛选 + 列表 |
| 依赖 | 无新依赖 | **无新依赖**（含不引入 Robolectric，单测走接口注入） |

> 关键：`AncsAttributeFetcher` 当前对所有 Notification Source 事件都发属性请求（P1 行为），P1.1 **不改这一抓取范围**，只把「被 `onResolved` 处理」的 App 集合从 {短信} 扩到**所有 App**，使所有实时通知都能进入历史。短信在 P1 里的识别/通知/手动复制路径**逐字节不变**，只是触发范围放宽。

---

## 关键设计决策（锁定参数 → 设计映射）

| # | 锁定参数 | 设计落点 |
|---|---|---|
| 1 | 验证码到达后立即自动复制 | `SmsOtpPresenter.onResolved` 在 `otp != null` 时**额外**调用统一剪贴板控制器 `write(code)`；与现有隐私通知并行 |
| 2 | 剪贴板保留 120 秒，同值才清空，同码重发重新计时 | `ClipboardController`：`RETENTION_MILLIS=120_000` + **代次编号 `generation`**，每次 `write` 自增代次并重启计时；清除回调仅当 `generation` 仍为本次且剪贴板值相等才清 |
| 3 | **历史收录全部实时通知** | `AncsAttributeFetcher.onResolved` 对所有 App 触发；`HistoryRepository.record(resolved)` 对任何 `resolved` 都落历史，"全部"= 所有 |
| 4 | 顶部最新验证码卡片 | UI 顶部固定卡片，绑定 `HistoryStore.latestOtp()`（最近一条 `otp != null`），带一键复制 |
| 5 | 筛选：全部 / 验证码 / 微信 / QQ | `HistoryFilter` 四态谓词；`ALL`=全部记录，`OTP`=`otp != null`，`WECHAT`=`appId==com.tencent.xin`，`QQ`=`appId==com.tencent.mqq` |
| 6 | 每条验证码记录独立一键复制 | 验证码行（ListView item）带独立复制按钮；点击调 `ClipboardController.write(record.otp)` |
| 7 | 普通通知默认一行，点击展开全文 | 非 OTP 记录默认单行（来源 + 标题，ellipsize）；点击 item 在单行/多行间切换 |
| 8 | 历史跨进程和重启保留 | `HistoryStorage` 在每次写入后**串行 + 临时文件 + 原子替换**落盘 `files/otp_history_v1`；冷启动 `loadFromDisk()` 读取恢复 |
| 9 | 原生 View + 私有文件，不引新依赖 | 列表用 `ListView`（框架原生，非 RecyclerView）；持久化**版本化二进制文件**（v2.2）；核心纯 Kotlin 以便 JVM 单测 |
| 10 | 放宽正文持久化，但禁写日志 | 历史文件可存全部通知的来源/标题/正文/验证码；**日志仍只记录** `uid`/`attr`/`len`/`state`/`ms`/`conf`/`code`(命中标志)/`reason`，**绝不**记录属性值、正文、验证码明文 |
| 11 | RC1 PASS 不变 | 所有 P1 单测回归保留；新增测试只覆盖 P1.1 增量；自动复制/历史均为**叠加**，不改变 P1 已签收的短信路径 |
| 12 | 来源显示优先服务名/标题 | `deriveSource(appId, title)`（v2.2 **title 优先**）：非空 `title`（如「豆瓣」）→ 否则 `APP_LABELS[appId]` → 否则 bundle 末段 → 否则「其他」 |
| 13 | 通知文案「验证码已自动复制」 | `SmsOtpPresenter` 隐私通知 `content` 固定为「验证码已自动复制」；复制 action 保留为备用 |
| 14 | 落盘串行 + 原子替换 | `HistoryStorage` 用 `Mutex` 串行化写；先写 `*.tmp` 再 `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)`；读取容错 |
| 15 | 接口注入纯 JVM 单测（无 Robolectric） | 引入 `Clock`/`TaskScheduler`/`ClipboardWriter` 可注入接口；`HistoryStorage`/`HistoryStore`/`ClipboardController` 不依赖 Android Context，可在 JVM 直测 |

### 历史记录范围（v2：全部实时通知）

**v1 误将范围缩窄为"仅验证码/微信/QQ"，v2 修正为：收录全部实时通知。**

`HistoryRepository.record(resolved)` 对**任意** `ResolvedAncsNotification`（无论 App、无论 `otp` 是否为 null）都生成一条 `HistoryRecord` 并落历史。理由：用户要求"全部"必须真正包含所有"之前推送过来的信息"，即 App 看到的所有实时通知都应可回看。

- **验证码记录（kind = OTP）**：`otp != null`（可来自短信 / 微信 / QQ / 豆瓣 等任意 App）。出现在「验证码」筛选，也按来源出现在「微信」/「QQ」筛选（若来源属二者）。
- **消息记录（kind = MESSAGE）**：`otp == null` 的任意通知（短信、微信、QQ、豆瓣、系统 App 等）。出现在「全部」与各自来源筛选。
- **"全部"筛选 = 所有历史记录**（不再丢弃任何实时通知）。

容量与 TTL 双上限（50 条 / 3 天）自然约束总量；如需更细的"仅存含码"开关属后续，不在 P1.1。

---

## ANCS 协议事实（复用 P1，仅补充触发范围）

P1 已纠正的三处协议错误（CommandID=0x00、无 SMS CategoryID、无结束标志）全部继续适用，本设计不再重复。

### 被追踪 App 的 iOS Bundle Identifier（仅用于筛选标签，需真机确认取值）

| App | 预期 Bundle ID（常量，可配置） | 备注 |
|---|---|---|
| Apple 信息（短信） | `com.apple.MobileSMS` | P1 已锁定，大小写敏感 |
| 微信 | `com.tencent.xin` | iOS 微信标准 bundle id；**R5 类风险**：需真机抓一次属性确认 |
| QQ | `com.tencent.mqq` | iOS QQ 标准 bundle id；同上需真机确认 |

> 三者放入 `AncsProtocol.TRACKED_APP_IDENTIFIERS: Set<String>` 与 `APP_LABELS` 映射（展示用「短信 / 微信 / QQ」）。**其余 App 不再被丢弃**，只是其展示来源名由 `deriveSource` 回退到标题/末段。

---

## 架构总览

```
┌───────────────────────── iPhone ─────────────────────────┐
│  任意 App 通知（短信 / 微信 / QQ / 豆瓣 / 系统 …）           │
└───────────────┬──────────────────────────────────────────┘
                │ ANCS（Notification Source + Control Point + Data Source，P1 已实现）
┌───────────────▼──────────────────────────────────────────┐
│ Android 端（P1 复用，灰色=不变，彩色=P1.1 增量）            │
│                                                          │
│  AncsAttributeFetcher (P1)                                │
│     · 对所有事件发属性请求（不变）                          │
│     · handleResponse: appId 任意 → onResolved             │ ← 扩到所有 App
│        │ onResolved(ResolvedAncsNotification)             │
│        ▼                                                  │
│  ┌────────────────────────────────────────────┐          │
│  │ repository.resolvedNotifications (Flow)     │ (P1 不变) │
│  └───────┬───────────────────────┬────────────┘          │
│          │ (service 收集)         │                       │
│          ▼                       ▼                       │
│  ┌──────────────────┐   ┌─────────────────────────────┐  │
│  │SmsOtpPresenter   │   │ HistoryRepository (P1.1 新增) │  │
│  │(P1，扩展)        │   │  · record(resolved) 全量落盘 │  │
│  │ · 通知"验证码已  │   │  · HistoryStorage(串行+原子) │  │
│  │   自动复制"(改)  │   │  · StateFlow<List<Record>>   │  │
│  │ · 自动复制(新增) │   │  · loadFromDisk()           │  │
│  │   → ClipboardCtrl│   └──────────────┬──────────────┘  │
│  └────────┬─────────┘                  │ records         │
│           │ write(code)                ▼                │
│  ┌────────▼──────────────────┐  ┌──────────────────────┐ │
│  │ ClipboardController(P1.1) │  │ MainActivity C 布局   │ │
│  │  · generation 代次计时    │  │  紧凑状态+最新卡片    │ │
│  │  · 120s 同值+代次清除     │  │  +筛选+ListView(无日志)│ │
│  │  · 统一自动/手动复制      │  └──────────────────────┘ │
│  └──────────────────────────┘                           │
└──────────────────────────────────────────────────────────┘
```

### 模块职责边界（P1.1 新增/修改，纯 Kotlin 与 Android 分离）

| 模块 | 包 | 纯度 | 职责 |
|---|---|---|---|
| `HistoryRecord` | `history` | 纯 Kotlin | 一条历史记录（`id`=UUID/`appIdentifier`/`source`/`title`/`body`/`otp`/`timestampMillis`/`kind`） |
| `HistoryKind` / `HistoryFilter` | `history` | 纯 Kotlin | 枚举 |
| `HistoryStore` | `history` | 纯 Kotlin | 内存集合：add（容量 50 + 3 天 TTL：**恰好 3 天保留、超 3 天 1ms 删除** + 降序）、filter、`latestOtp()`、**注入 `Clock`** |
| `HistorySerializer` | `history` | 纯 Kotlin | **版本化二进制编解码**（`DataOutput/Input`，魔数+版本+计数+长度前缀 UTF-8），容错，JVM 可测 |
| `HistoryStorage` | `history` | 纯 Kotlin | **`Mutex` 串行 + revision 防旧覆盖新** + 临时文件 + 原子替换（**失败保留旧文件**）+ 读取容错；持有 `HistoryStore`+`Clock`+`File dir` |
| `Clock` | `history` | 纯 Kotlin | 可注入时钟接口（`SystemClockImpl` / `FakeClock`），供 TTL 与测试 |
| `HistoryRepository` | `history` + Android | Android | 持有 `HistoryStorage` + `StateFlow` + **`AtomicLong` revision**；`record()`（id=UUID）、`copyOtp()` 经**注入 `otpCopier`**（默认 no-op，Task 5 接线）、`loadFromDisk()` |
| `ResolvedNotificationDispatcher` | `service` | 纯 Kotlin | **统一分发器（v2.2）**：存历史→自动复制→发通知，任一步 `runCatching` 失败不阻断后续；Service 只做接线 |
| `ClipboardController` | `service` | 纯 Kotlin | **代次计时**自动/手动统一复制；持有 `ClipboardWriter`+`TaskScheduler`+`Clock` |
| `ClipboardWriter` | `service` | 纯 Kotlin 接口 | 剪贴板写抽象（Android 实作设 `EXTRA_IS_SENSITIVE`；测试用 Fake） |
| `TaskScheduler` | `service` | 纯 Kotlin 接口 | 延时任务抽象（Android 用 `Handler(Looper.main)`；测试用可推进 Fake） |
| `SmsOtpPresenter`（扩展） | `service` | Android | `otp != null` 时：通知文案改「验证码已自动复制」+ 调 `ClipboardController.write(code)` |
| `SmsOtpCopyReceiver`（改） | `service` | Android | 手动复制改为委托 `ClipboardController.write(code)`（不再内联 60s 逻辑） |
| `HistoryPanelView` / 适配器 | `ui` | Android | 原生 View 历史面板（卡片 + 筛选 + ListView + 行展开 + 行复制），**无大日志** |
| `AncsProtocol`（扩展） | `ancs` | 纯 Kotlin | 新增 `TRACKED_APP_IDENTIFIERS`、`APP_LABELS`、`deriveSource()` |
| `AncsAttributeFetcher`（小改） | `bluetooth` | Android | `handleResponse` 的 `onResolved` 触发条件从 `== MobileSMS` 改为**任意 App** |

> **分包原则（继承 P1）**：所有模型、策略、存储、控制器、可注入接口放在不依赖 Android SDK 的包，JVM 单测覆盖；Android 侧只做文件 IO、剪贴板、UI 绑定、Handler 调度。

---

## 模块设计

### 1. 全部实时通知解析与来源显示（Task 4 主逻辑）

```kotlin
// AncsProtocol.kt 增量
const val WECHAT_APP_IDENTIFIER = "com.tencent.xin"
const val QQ_APP_IDENTIFIER = "com.tencent.mqq"
val TRACKED_APP_IDENTIFIERS: Set<String> =
    setOf(MOBILE_SMS_APP_IDENTIFIER, WECHAT_APP_IDENTIFIER, QQ_APP_IDENTIFIER)
val APP_LABELS: Map<String, String> = mapOf(
    MOBILE_SMS_APP_IDENTIFIER to "短信",
    WECHAT_APP_IDENTIFIER to "微信",
    QQ_APP_IDENTIFIER to "QQ",
)

// 来源显示（v2.2：title 优先——短信标题为"豆瓣"时必须显示"豆瓣"，不能固定"短信"）
// 顺序：非空 title → APP_LABELS[appId] → bundle 末段 → "其他"
fun deriveSource(appIdentifier: String, title: String?): String =
    title?.takeIf { it.isNotBlank() }
        ?: APP_LABELS[appIdentifier]
        ?: appIdentifier.substringAfterLast('.').takeIf { it.isNotBlank() }
        ?: "其他"
```

`AncsAttributeFetcher.handleResponse` 现有分支：

```kotlin
val appId = response.appIdentifier()
if (appId == AncsProtocol.MOBILE_SMS_APP_IDENTIFIER) { /* ...onResolved... */ }
```

改为（**对所有 App 触发，使全部实时通知进入历史**）：

```kotlin
val appId = response.appIdentifier()
// P1：仅短信；P1.1：所有已取属性的 App 都 onResolved（来源显示由 deriveSource 回退）
onResolved(ResolvedAncsNotification(...))   // 属性提取逻辑完全不变
```

**保持**：单 in-flight、pre-existing 过滤、Removed 作废、超时重建、分片重组全部不变；只把「被 `onResolved`」的 App 集合放宽到全部。`onResolved` 现在会收到任意 App 的解析结果，`SmsOtpPresenter` 仅对 `otp != null` 弹通知+自动复制，`HistoryRepository.record` 对全部落历史。

`SmsOtpPresenter.onResolved` 扩展（通知文案统一 + 自动复制）：

```kotlin
fun onResolved(data: ResolvedAncsNotification) {
    val otp = data.otp ?: return
    // 1) 隐私通知（P1 文案改为）："验证码已自动复制"，复制 action 作为备用
    postCopyNotification(...)
    // 2) 自动复制（P1.1 新增，经统一控制器，代次计时）
    clipboardController.write(otp)
}
```

### 2. 历史模型、存储与原子落盘（纯 Kotlin，Task 1 + 2）

```kotlin
enum class HistoryKind { OTP, MESSAGE }          // otp!=null → OTP，否则 MESSAGE
enum class HistoryFilter { ALL, OTP, WECHAT, QQ }

data class HistoryRecord(
    val id: String,              // v2.2：UUID.randomUUID() 在 record 时生成（跨会话主键）；ANCS uid 不作主键
    val appIdentifier: String,   // 原始 bundle id（仅内存/落盘，UI 不展示原文）
    val source: String,          // 展示名：deriveSource 结果（豆瓣/短信/微信/QQ/其他）
    val title: String,           // 原始标题（可为空）
    val body: String,            // 原始正文（展开全文用）
    val otp: String?,            // 验证码（OTP 记录非 null）
    val timestampMillis: Long,
    val kind: HistoryKind,
)

interface Clock { fun nowMillis(): Long }
// SystemClockImpl() = System.currentTimeMillis()；FakeClock(var t) 用于测试

class HistoryStore(private val clock: Clock) {
    fun add(r: HistoryRecord): Unit        // 降序；同 id 覆盖；>50 淘汰最旧；TTL 在 filter/snapshot 时按 clock 剔除
    fun filter(f: HistoryFilter): List<HistoryRecord>
    fun latestOtp(): HistoryRecord?
    fun snapshot(): List<HistoryRecord>
}
```

`HistoryStore.filter` 谓词（v2 修正，`ALL` = 全量）：

- `ALL` → 全部记录（**不再丢弃任何实时通知**）；
- `OTP` → `otp != null`；
- `WECHAT` → `appIdentifier == WECHAT_APP_IDENTIFIER`；
- `QQ` → `appIdentifier == QQ_APP_IDENTIFIER`。

`HistorySerializer`（v2.2：**版本化二进制格式**，替代手写 JSON；纯 Kotlin，仅用 JDK `DataOutputStream/DataInputStream`，JVM 可测）：

```
文件布局（otp_history_v1）：
[magic: 4 bytes "SQH1"] [version: 1 byte = 1] [count: int]
重复 count 次：
  [idLen: short][id UTF-8] [appIdLen: short][appId UTF-8] [sourceLen: short][source UTF-8]
  [titleLen: short][title UTF-8] [bodyLen: int][body UTF-8]
  [hasOtp: byte][otpLen: short][otp UTF-8（hasOpt=0 时无）]
  [timestampMillis: long] [kind: byte(0=OTP,1=MESSAGE)]
```

- `encode(records): ByteArray` / `decode(bytes): List<HistoryRecord>`。
- 长度前缀 + `writeUTF` 语义自管转义，**不存在手写 JSON 转义脆弱性**；字符串统一 UTF-8。
- 容错：魔数/版本不符、文件截断、IO 异常 → 返回空列表（**绝不抛未捕获异常**导致启动崩溃）；未知 `kind` 归 `MESSAGE`。
- 读取层 `HistoryStorage.read()` 对 `decode` 失败同样 `runCatching` 兜底。

`HistoryStorage`（v2.2：**串行 + revision 防旧覆盖新 + 临时文件 + 原子替换 + 失败保留旧文件**）：

```kotlin
class HistoryStorage(dir: File, private val clock: Clock) {
    private val dataFile = File(dir, "otp_history_v1")
    private val tmpFile  = File(dir, "otp_history_v1.tmp")
    private val bakFile  = File(dir, "otp_history_v1.bak")
    private val mutex = Mutex()                 // 串行化写入
    private val store = HistoryStore(clock)
    @Volatile private var lastWrittenRevision = 0L

    /** revision 必须单调递增（由 Repository 的 AtomicLong 生成） */
    suspend fun write(records: List<HistoryRecord>, revision: Long) = mutex.withLock {
        if (revision <= lastWrittenRevision) return@withLock   // 旧异步任务：直接跳过，绝不覆盖新快照
        val payload = HistorySerializer.encode(records)
        tmpFile.writeBytes(payload)                            // 1) 先写临时文件（完整快照）
        try {
            Files.move(tmpFile.toPath(), dataFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            // 2) 回退（保证旧文件不丢）：
            //    2a) 若旧文件存在 → 先 rename 旧文件为 .bak（旧内容完整保留在 bak）
            //    2b) tmp.renameTo(dataFile)
            //    2c) 若 2b 失败 → 把 .bak 改名回 dataFile（恢复旧历史），再抛出/记录失败
            //    2d) 2b 成功 → 删除 .bak
            val hadOld = dataFile.exists()
            if (hadOld) dataFile.renameTo(bakFile)
            if (!tmpFile.renameTo(dataFile)) {
                if (hadOld) bakFile.renameTo(dataFile)         // 恢复旧文件
                throw IOException("fallback rename failed; old history preserved")
            }
            if (bakFile.exists()) bakFile.delete()
        }
        lastWrittenRevision = revision                         // 3) 仅成功后推进
        store.replaceAll(records)                              // 4) 内存同步
    }

    fun read(): List<HistoryRecord> =
        if (!dataFile.exists()) emptyList()
        else runCatching { HistorySerializer.decode(dataFile.readBytes()) }.getOrDefault(emptyList())
}
```

- **串行**：`Mutex` 保证同一时刻仅一个写任务执行。
- **revision 防旧覆盖新（issue 4）**：连续多条通知到达时，Repository 为每次写入分配单调递增 revision；即使旧写入因调度延迟后执行，`revision <= lastWrittenRevision` 会直接跳过——**磁盘最终状态 = 最新快照**。
- **原子替换 + 失败保留旧文件（issue 6）**：ATOMIC_MOVE 失败时经 `.bak` 中转，任何一步失败都恢复/保留旧历史文件，不出现"删了旧的、新的没写上"。
- **冷启动恢复**：新建实例 `read()` 即恢复已落盘记录。

### 3. HistoryRepository（Android 文件 IO + StateFlow，Task 3）

```kotlin
class HistoryRepository(
    storage: HistoryStorage,                 // 由 fromContext 注入 filesDir 下的 storage
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
    // v2.2（issue 2）：不直接依赖 Task 5 才创建的 ClipboardController；
    // 复制能力以函数注入，默认 no-op，Task 5 接线时替换为 controller::write
    private val otpCopier: (String) -> Boolean = { false },
) {
    val records: StateFlow<List<HistoryRecord>>   // UI 收集
    private val revision = AtomicLong(0)          // v2.2（issue 4）：单调递增写序号
    fun record(resolved: ResolvedAncsNotification): Unit  // 全量落历史（任意 App；id 用 UUID）
    fun copyOtp(id: String): Boolean              // 行复制：取记录 otp 经注入的 otpCopier
    fun loadFromDisk(): Unit                      // 冷启动调用，read() → emit
    companion object {
        fun fromContext(
            context: Context,
            otpCopier: (String) -> Boolean = { false },
        ): HistoryRepository =
            HistoryRepository(
                HistoryStorage(File(context.filesDir, "history"), SystemClockImpl()),
                otpCopier = otpCopier,
            )
    }
}
```

- `record()`：把 `ResolvedAncsNotification` 经 `deriveSource` 映射为 `HistoryRecord`（**任何 App 都映射**；`id = UUID.randomUUID()`，**ANCS uid 不作跨会话主键**），更新内存 Store 并 `emit`，再在 `Dispatchers.IO` 经 `storage.write(snapshot, revision.incrementAndGet())` 串行落盘（revision 防旧覆盖新）。
- `copyOtp(id)`：从内存记录取 `otp`，调用注入的 `otpCopier(otp)`；**Task 3 阶段为 no-op 默认实现，Task 5 接线后由 `ClipboardController::write` 提供真实复制**——Repository 不提前依赖后续任务的类。
- 文件位置：`context.filesDir / "history"` 目录（应用私有）。
- **不写持续刷新的调试日志**（底线②）：落盘/编排日志只记 `history=record kind=…` 之类占位，不逐条刷新正文/OTP。
- **测试用构造**：直接传 `HistoryStorage(File(tempDir, "history"), FakeClock(...))` 与任意 `otpCopier` lambda，**无需 Context、无需 Robolectric**。

### 4. 统一剪贴板控制器（代次计时，Task 5）

```kotlin
interface ClipboardWriter { fun write(text: String, isSensitive: Boolean); fun currentText(): String?; fun clear() }
interface TaskScheduler { fun schedule(delayMillis: Long, block: () -> Unit) }

class ClipboardController(
    private val writer: ClipboardWriter,
    private val scheduler: TaskScheduler,
    private val clock: Clock,
) {
    private var generation = 0
    private var writtenValue: String? = null
    private val retention = 120_000L

    fun write(value: String) {
        generation += 1
        val myGen = generation
        writtenValue = value
        writer.write(value, isSensitive = true)
        scheduler.schedule(retention) {
            // 仅当仍是本次代次、且剪贴板仍是我们写入的同一值，才清除
            if (generation == myGen && writer.currentText() == writtenValue) writer.clear()
        }
    }
}
```

- **代次保护（issue 3）**：连续收到相同验证码时，第二次 `write` 使 `generation` 自增并重新排程 120s；第一次的清除回调触发时 `generation != myGen` → 跳过，避免提前清空新复制的值。
- **`OtpTokenStore` 有效期同步改 120s（v2.2 issue 7）**：手动复制 action 的内存 token TTL 由 60s 改为 120s，与剪贴板保留期一致；TTL 常量收敛到一处（`ClipboardController.RETENTION_MILLIS`），`OtpTokenStore` 构造参数引用同一常量，避免两处计时漂移。
- 自动复制（`SmsOtpPresenter`）与手动复制（`SmsOtpCopyReceiver`）**统一走 `ClipboardController.write`**，清除语义一致。
- **测试用**：`FakeClipboardWriter` + `FakeScheduler`（可手动推进触发）+ `FakeClock`，纯 JVM。

### 4.1 统一分发器 ResolvedNotificationDispatcher（v2.2 新增，issue 3，纯 Kotlin）

Service 的编排顺序与失败隔离抽成纯 Kotlin 类（**不在 JVM 单测里实例化 Android Service**）：

```kotlin
/** 严格按 存历史 → 自动复制 → 发通知 执行；任一步失败 runCatching 吞掉并记占位日志，不阻断后续步骤 */
class ResolvedNotificationDispatcher(
    private val recordStep: (ResolvedAncsNotification) -> Unit,   // HistoryRepository::record
    private val copyStep: (ResolvedAncsNotification) -> Unit,     // otp!=null 时 controller::write，否则空操作
    private val notifyStep: (ResolvedAncsNotification) -> Unit,   // SmsOtpPresenter::onResolved
) {
    fun dispatch(resolved: ResolvedAncsNotification) {
        runCatching { recordStep(resolved) }      // 1) 存历史（任何 App、含非验证码）
        runCatching { copyStep(resolved) }        // 2) 自动复制（仅 otp != null）
        runCatching { notifyStep(resolved) }      // 3) 发通知（文案「验证码已自动复制」）
    }
}
```

- `AncsConnectionService` 只负责把三个真实步骤接进 dispatcher（Task 6），自身逻辑不再含顺序/异常分支。
- 单测用三个 fake step 验证：① 调用顺序固定；② record 抛异常时 copy/notify 仍执行；③ copy 抛异常时 notify 仍执行。
- 注意步骤语义：`record` 对**所有** resolved 执行；`copy` 与 `notify` 仅在 `otp != null` 时产生实际效果（由步骤内部自行判断，dispatcher 不关心）。

### 5. C 混合首页（无大日志，Task 7）

`activity_main.xml` 移除原有大日志 `ScrollView`/`TextView`，改为 C 布局自上而下：

1. **紧凑连接状态**：单行 `TextView`（如「已连接 · iPhone」/「蓝牙已关闭」），绑定 `MainViewModel.connectionState`。
2. **最新验证码卡片**：`LinearLayout`（背景 drawable 充当卡片，不引 CardView）绑定 `HistoryRepository.latestOtp()`；展示「最新验证码：<code>」+ 一键复制按钮。**v2.2（issue 11）实时倒计时**：卡片上以 1s 周期刷新「剩余 <n>s」（基于记录 `timestampMillis + 120_000` 与注入时钟），倒计时归零后显示「复制已过期」并**禁用卡片复制按钮**；新验证码到达重置倒计时。倒计时由 `MainViewModel` 用 `Handler`/协程 tick 驱动，纯计算函数（剩余毫秒 → 文案/过期态）抽成纯 Kotlin 便于单测。
3. **筛选标签**：一行 `Button` × 4（全部 / 验证码 / 微信 / QQ），点击切换 `MainViewModel.selectedFilter`。
4. **长列表**：`ListView`（框架原生，非 RecyclerView）绑定过滤后记录，`layout_weight` 占满剩余空间。自定义 `BaseAdapter`：
   - OTP 行：`source + " 验证码 " + code` 主文案 + 独立「复制」按钮（`HistoryRepository.copyOtp(id)`）。
   - MESSAGE 行：默认单行（`source + title`，ellipsize end）；点击 item 在单行/多行间切换（展开 `body`）。
- 数据绑定：`MainViewModel` 暴露 `historyRecords: StateFlow<List<HistoryRecord>>` 与 `selectedFilter: StateFlow<HistoryFilter>`，`MainActivity` 收集后 `adapter.notifyDataSetChanged()`。

> 屏幕尺寸有限：列表占满纵向剩余空间并自身滚动；连接状态与卡片紧凑置顶，不再有独立日志区。

### 6. 隐私边界（P1.1 更新）

| 规则 | 说明 |
|---|---|
| 通知最小化（P1 不变 + 文案改） | OTP 通知仍只显示固定文案「验证码已自动复制」；不显示发送方/正文/原文 |
| 剪贴板不越界（P1 不变 + 代次） | 120s 仅清「本 App 写入且仍是当前值」的内容，且代次保护防同码提前清；不碰用户其他剪贴板 |
| **历史文件允许存全部通知的来源/标题/正文/验证码**（param 10 放宽） | 应用私有文件，外部不可读；UI 仅展示脱敏来源标签与用户内容本身 |
| **日志仍禁存正文/验证码**（param 10 保留） | 日志只允许 `uid`/`attr`/`len`/`state`/`ms`/`conf`/`code`(命中标志)/`reason`(枚举)；绝不记录属性值、正文、OTP 明文 |
| 不写 C 盘 | 工程/缓存/临时文件落 I 盘（继承 P1 全局约束） |
| 不引新依赖 | 无 Room / RecyclerView / kotlinx.serialization / Robolectric / 其他 |

---

## 数据流时序（一次豆瓣验证码 + 一次短信验证码 + 一次微信无码消息）

```
iPhone                Android
  │ 豆瓣通知(含验证码)   │
  │──ANCS Added──────▶│ fetcher: onResolved(豆瓣, otp=X)
  │                     │  HistoryRepository.record → 存 OTP 记录(source="豆瓣") + 落盘
  │                     │  SmsOtpPresenter → 通知"验证码已自动复制" + ClipboardController.write(X)
  │                     │  UI: 顶部卡片= X；"全部""验证码"可见 X（来源显示"豆瓣"）
  │ 短信(验证码 Y)       │
  │──ANCS Added──────▶│ fetcher → onResolved(SMS, otp=Y)
  │                     │  record → OTP 记录(source="短信")
  │                     │  ClipboardController.write(Y)（代次+1，Y 重新计满 120s）
  │                     │  UI: 顶部卡片= Y（最新）
  │ 微信(无码消息 Z)     │
  │──ANCS Added──────▶│ fetcher → onResolved(WeChat, otp=null)
  │                     │  record → MESSAGE 记录(source="微信", title/body=Z)
  │                     │  UI: "全部""微信"可见 Z（"验证码"不可见）
```

---

## 安全与隐私边界（汇总）

- 历史文件是**唯一**被允许持久化来源/正文/验证码的位置；日志、通知、Intent、SharedPreferences 一概不存。
- 历史文件位于 `files/history/`，非 root 设备外部不可读；不通过任何渠道（日志/通知/网络/备份）外泄。
- UI 只展示脱敏来源标签（短信/微信/QQ/标题派生/其他）与用户内容本身（用户主动在 App 内查看），不展示 bundle id、不展示设备标识。
- 自动复制与手动复制均遵守「敏感剪贴板」标记（API 33+ `EXTRA_IS_SENSITIVE`）。

## 异常处理矩阵（P1.1 新增/修改）

| 场景 | 处理 | 用户可见 |
|---|---|---|
| 历史文件损坏 / 缺失 | `HistorySerializer.decode` 容错返回空列表（魔数/版本/截断/IO 全兜底），App 正常启动、历史为空 | 历史为空，新记录继续累积 |
| **并发/乱序写入** | `HistoryStorage` 用 `Mutex` 串行 + **revision 单调递增、旧写入跳过** + 临时文件 + 原子替换，**磁盘最终=最新快照**，旧异步任务绝不覆盖新数据 | 无 |
| 落盘 IO 失败（含回退 rename 失败） | **旧历史文件经 `.bak` 恢复/保留**；内存 Store 仍更新（UI 正常），失败仅记占位日志，不崩溃 | 本次重启前历史在内存；磁盘保持旧版本 |
| 微信/QQ bundle id 与预期不符（真机差异） | `deriveSource` 缺省为标题/末段/「其他」；OTP 仍能被识别记录，仅标签不准 | 标签显示「其他/标题」，功能不受影响（R5 风险） |
| **连续相同验证码** | `ClipboardController` 代次自增，重新计满 120s，旧清除回调跳过 | 不会提前清空新复制的值 |
| 自动复制后用户手动复制了别的内容 | 120s 清除时值不同 → 不动用户剪贴板 | 用户剪贴板不受影响 |
| 进程被杀 | 内存 Store 丢失；下次启动从文件冷加载（已落盘部分保留） | 重启后历史从文件恢复 |
| ListView 超多条目（接近 50） | 容量上限淘汰最旧；列表滚动正常 | 无感知 |

## 风险与开放问题

| # | 风险 / 问题 | 处置 |
|---|---|---|
| R1 | 微信/QQ 在 iPhone 上的真实 bundle id 是否为 `com.tencent.xin` / `com.tencent.mqq` | 需真机抓一次属性响应确认（同 P1 R5）；已做成常量+可配置，一处修正 |
| R2 | 微信/QQ 通知是否带 `Message` 属性（部分 App 仅 Title） | 解析按 P1 的 `stringOf` 容错（空则空）；历史 body 可能为空，UI 单行展示标题 |
| R3 | 自动复制可能「误复制」：消息里误识别的伪验证码 | 复用 P1 OTP 识别器；若误判，仅该条被自动复制，用户可忽略 |
| R4 | 历史随全部通知增长（每条 iPhone 通知都存） | 50 条 + 3 天 TTL 双上限约束；按用户明确要求"全部"收录，不做裁剪 |
| R5 | `ListView` 在超长 body 展开时的滚动/性能 | 单条 body 受 P1 `MAX_MESSAGE_LENGTH=2048` 截断；50 条上限保证可控 |
| R6 | 屏幕空间：连接状态 + 卡片 + 筛选 + 列表（无日志） | C 布局已明确：紧凑状态置顶、卡片次之、筛选、列表占满剩余；无独立日志区 |

## 测试策略（v2：接口注入纯 JVM 单测，无 Robolectric）

全部单测为**普通 JVM 单元测试**，通过**接口注入**消除对 Android 框架的依赖，新增可注入接口：`Clock`、`TaskScheduler`、`ClipboardWriter`。不引入 Robolectric，不新增任何依赖。

**必须覆盖（v2.2 更新，全部普通 JVM 单测、接口注入、无 Robolectric；**不实例化任何 Android Service/Receiver/Notification**）：**

- **容量与 TTL（可控制时钟，边界钉死）**：`HistoryStore` 注入 `FakeClock`；插入第 51 条 → 最旧被淘汰，size==50；**恰好 `now-3天` 保留、`now-3天-1ms` 删除**（判定：`now - ts > 3天` 删除）。
- **筛选谓词**：`ALL`=全部；`OTP`=`otp!=null`；`WECHAT`/`QQ` 按 appId；非验证码普通短信也出现在 `ALL`。
- **主键**：两条同 ANCS uid 的记录 `id` 均为 UUID（互不相同、跨会话稳定不冲突）。
- **同码重复计时（代次）**：`ClipboardController` 注入 `FakeClock`+`FakeScheduler`+`FakeClipboardWriter`；连续两次 `write("123")` → 第一次清除回调因代次变化跳过，第二次满 120s 后才清除。
- **`OtpTokenStore` 120s**：TTL 断言为 120_000ms。
- **二进制序列化**：`encode`→`decode` 往返一致（中文/引号/换行/OTP/长 body）；魔数或版本不符 / 截断 / 空字节 / 随机垃圾 → 空列表不抛异常；未知 `kind` 归 `MESSAGE`。
- **落盘串行、revision 与原子回退**：连续多次 `write`（不同列表、revision 递增）→ 最终内容=最后一次（最新快照）；**用旧 revision 补写 → 被跳过，磁盘不被覆盖**；`tmpFile` 用后清理；模拟 ATOMIC_MOVE 失败（临时目录换不支持文件系统的路径或注入 failpoint）→ 回退成功、旧文件保留；回退 rename 失败 → 旧文件恢复。
- **进程重启恢复**：`write` 后新建另一实例 `read()` → 完整恢复。
- **统一分发器**：三个 fake step → ① 顺序固定「record→copy→notify」；② record 抛异常 → copy/notify 仍执行；③ copy 抛异常 → notify 仍执行。
- **解析范围**：fetcher 对任意 App（含未知）调用 `onResolved`；P1 短信行为回归不变。
- **来源显示**：`deriveSource("com.apple.MobileSMS","豆瓣")` → **"豆瓣"**（title 优先）；`deriveSource("com.apple.MobileSMS","")` → "短信"；`deriveSource("com.tencent.xin","")` → "微信"；`deriveSource("com.unk.now","")` → "now"。
- **倒计时（纯函数）**：`remaining = ts + 120_000 - now`；`now = ts+120_000` → 恰好过期边界（剩余 0s，显示"复制已过期"）；`now = ts+120_001` → 过期；复制按钮状态随之切换。
- **通知文案（决策逻辑抽纯函数后测）**：`otp != null` → 应弹通知且文案「验证码已自动复制」；`otp == null` → 不弹。Notification 的实际构造（Android 壳）不做 JVM 单测。

## P1.1 真机验收清单（v2.1：可用真实通知/真实验证码直接测试，不再要求虚构；仅守三条底线）

**前置**：P1 RC1 已 PASS；iPhone「显示预览 = 始终」。

| # | 步骤 | 期望 |
|---|---|---|
| 1 | iPhone 收测试短信 `【双桥测试】验证码 246813，5 分钟内有效` | 剪贴板被自动写入 `246813`（无需点通知）；同时弹通知「验证码已自动复制」 |
| 2 | 等 60s、120s | 120s 内剪贴板保持；>120s 且未被用户改动 → 自动清除 |
| 2a | 观察顶部卡片 | 卡片显示剩余秒数并每秒递减；归零后显示「复制已过期」，卡片复制按钮禁用（v2.2） |
| 3 | 点通知「复制验证码」（手动备用） | 剪贴板=该码；与自动复制并存不冲突 |
| 4 | 连续两条相同验证码短信 `246813` | 第二次到达后剪贴板仍=246813，且清除计时重置为满 120s（不提前清空） |
| 5 | 微信发一条含码消息 `验证码 135790` | 自动复制 `135790`；历史「全部」「验证码」「微信」可见；来源显示「微信」；顶部卡片更新 |
| 6 | 微信发一条普通消息（无码） | 历史「全部」「微信」可见（单行）；「验证码」筛选不可见；点击展开见全文 |
| 7 | 豆瓣等其它 App 发含码通知 | 历史「全部」「验证码」可见；来源显示「豆瓣」（非固定"短信"） |
| 8 | 检查历史容量：连续制造 >50 条 | 仅保留最近 50 条，最旧被淘汰 |
| 9 | 检查 3 天 TTL：注入一条过期记录 | 读取/展示时被剔除 |
| 10 | 杀进程 → 重新打开 App | 历史从文件恢复（不丢已落盘记录）；顶部卡片恢复 |
| 11 | 重启手机 → 打开 App | 历史从文件恢复 |
| 12 | 检查私有目录与日志 | 历史仅落 `files/history/`；验证码未写入**持续刷新的调试日志**（底线②）；无网络上传路径（底线①） |
| 13 | 首页布局 | 无大日志框；紧凑状态 + 最新卡片 + 筛选 + 列表四段齐备 |
| 14 | 回归：P1 用例 1–13 全 PASS | RC1 行为未被破坏 |

> 验收记录写入 `docs/testing/p1-1-auto-copy-history-result-<date>.md`；**显示验证码以方便测试为准，不作为 PASS/FAIL 条件**（v2.1）。仍禁记：设备地址/MAC/序列号等硬件标识、密钥/Token。

---

## 完成定义（P1.1 Done 判据）

1. 8 个任务全部勾选，各自有对应提交。
2. `:app:testDebugUnitTest`、`:app:lintDebug`、`:app:assembleDebug` 全绿；**P1 既有单测全部仍 PASS**（RC1 结论不变）。
3. 真机验收清单中标记「必须」的项通过；未通过项如实标注 FAIL。
4. 自动复制生效（到达即写，120s 同值清除，同码重发重新计满）；P1 隐私通知与手动复制仍可用（文案「验证码已自动复制」）。
5. 历史**收录全部实时通知**：50 条 / 3 天双上限；跨进程与重启保留；原生 View 浏览（C 布局：紧凑状态 + 卡片 + 筛选 + 列表 + 行展开 + 行复制）；来源显示优先服务名/标题。
6. 三条底线守住：无网络上传路径；验证码不进持续刷新调试日志；密钥/Token 未硬编码（历史文件存正文/OTP 属允许行为，不算问题）。
7. 不引入任何新依赖（Room / RecyclerView / kotlinx.serialization / Robolectric 等均未添加）。
8. 交付 APK 与 SHA-256 记录在 `outputs/`。
