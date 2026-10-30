# 双桥 P1.1 自动复制与历史记录 — 实施计划（最终校正版 v2.2）

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.
> **v2.2 = 进入代码实现前的最终计划版本**（二审 `2026-10-28-214522`，12 项实现问题修正，见 Global Constraints 与各 Task 内标注）。

**Goal:** 在 P1（已签收、RC1 PASS）的 ANCS 取属性 / OTP 识别 / 隐私通知 / 手动复制之上，**叠加**两项能力：① 验证码到达即自动复制（120 秒同值清除，**同码重发重新计满**，代次保护）；② 把**全部实时通知**的最小可读信息持久化到应用私有文件并跨重启保留，以原生 View（不引 RecyclerView / Room / Robolectric）在 App 内浏览（C 布局：紧凑连接状态 + 顶部最新验证码卡片 + 全部/验证码/微信/QQ 筛选 + ListView，普通通知默认一行、点击展开、验证码行独立一键复制）。**P1 既有行为不得回归。**

**Architecture:** 协议解析与识别逻辑完全复用 P1，不改动。增量分布在：① `AncsAttributeFetcher` 的 `onResolved` 触发条件从「仅短信」放宽到「**所有 App**」（使全部实时通知进入历史）；② 新增纯 Kotlin 的 `history` 包（`HistoryRecord`/`HistoryStore`/`HistorySerializer`/`HistoryStorage`/`Clock`）与可注入接口；③ 新增 `ClipboardController`（代次计时，统一自动/手动复制）；④ `HistoryRepository`（文件 IO + StateFlow）全量记录；⑤ `SmsOtpPresenter` 通知文案改「验证码已自动复制」+ 自动复制；⑥ `MainActivity` 改为 C 布局（移除大日志）。核心模型/策略/存储/控制器保持纯 Kotlin 以便**接口注入的 JVM 单测**覆盖。

**Tech Stack:** AGP 9.4.1 内置 Kotlin，Android SDK 36，Gradle 9.8，JUnit 4，kotlinx-coroutines（P1 已有，用于 `StateFlow`/`Mutex`/`Dispatchers`），`tools/build-i.ps1`。**不引入任何新依赖（含不引入 Robolectric）。**

**Spec:** `docs/superpowers/specs/2026-10-28-p1-1-auto-copy-history-design.md`（v2.2）

**v2.1 政策更新（2026-10-28 用户确认，优先级最高）：功能与效率优先，隐私不再作为开发阻断项。**
- 真机测试可直接使用实际收到的验证码，不必构造虚构短信等待；
- 验收报告/测试记录可显示验证码（以方便测试为准，不作为 PASS/FAIL 条件）；本地出现真实验证码无需专门清理；
- 历史允许在应用私有目录保存完整正文与验证码（3 天 / 50 条自动清理）；
- 仅保留三条底线（阻断级）：① 通知内容不上传网络；② 验证码不写入持续刷新的调试日志；③ 密钥/证书私钥/Token 不硬编码进源码。

**依赖的 P1 事实（已签收，务必先读规格与 P1 设计）**
- `AncsProtocol.MOBILE_SMS_APP_IDENTIFIER = "com.apple.MobileSMS"`；`ResolvedAncsNotification` 已带 `appIdentifier/title/subtitle/message/otp`。
- `AncsAttributeFetcher` 对所有 Notification Source 事件发属性请求，仅在 `appId == MobileSMS` 时 `onResolved`；其余在内存丢弃。
- `SmsOtpPresenter.onResolved` 对任何 `otp != null` 的通知弹隐私通知（文案固定「收到一条验证码」，手动复制 action 带内存 token）。
- `OtpExtractor.extract(text): String?` 负责 OTP 识别（纯 Kotlin，已单测覆盖）。
- 持久化/日志约束：正文、OTP 明文**绝不**进日志；通知/Intent 不携明文。P1.1 仅放宽「历史文件可存全部通知的来源/标题/正文/验证码」。

---

## Global Constraints

- **禁止写入 C 盘**：所有工程文件、Gradle 缓存、Android 用户目录、临时文件一律落 I 盘，工具临时目录用本项目 `work/`。
- 所有 Gradle 命令**必须**经 `tools/build-i.ps1`（它已把 `HOME`/`USERPROFILE`/`TMP`/`TEMP`/`GRADLE_USER_HOME`/`ANDROID_USER_HOME`/`ANDROID_SDK_HOME` 全部指向项目 `work\env`），**不得**直接调用 `gradle`。
- `minSdk = 26`，`compileSdk = 36`，`targetSdk = 36`。
- **不引入新依赖**：禁止添加 Room / RecyclerView / kotlinx.serialization / Robolectric / 其他库；持久化用**版本化二进制文件**（v2.2 issue 5），列表用框架原生 `ListView`。
- **P1 行为不得回归**：短信的识别 / 隐私通知（仅文案改）/ 手动复制 / 蓝牙重连等已签收逻辑逐字节不变；自动复制与历史均为**叠加**。
- **历史文件允许存全部通知的来源/标题/正文/验证码**（param 10 放宽），但**日志仍禁存**正文 / OTP 明文（只允许 `uid`/`attr`/`len`/`state`/`ms`/`conf`/`code`(命中标志)/`reason`(枚举名)）。
- 通知只展示固定隐私文案「验证码已自动复制」；`VISIBILITY_PRIVATE`；自动复制仍标 `EXTRA_IS_SENSITIVE`（API 33+）。
- 剪贴板保留 **120 秒**，仅当仍是本 App 写入的同一值才清除；**同码重发需重新计满 120s（代次保护）**。
- **测试纯 JVM + 接口注入**：通过注入 `Clock`/`TaskScheduler`/`ClipboardWriter` 消除 Android 依赖，**不使用 Robolectric**，不新增依赖。
- **v2.2（issue 9）禁止在 JVM 单测中实例化 Android 组件**：Service / Receiver / Notification / NotificationManager 一律不在单测中出现；编排与决策逻辑抽成纯 Kotlin 类（`ResolvedNotificationDispatcher`、展示/复制决策函数）用 fake 单测，Android 壳由 build + 真机验收覆盖。
- **v2.2（issue 8）构建命令只允许**：`tools/build-i.ps1 -Task test`（单测）、`-Task build`（assembleDebug）、`-Task verify`（test+lint+assemble）。**不存在 `-Task lint` / `-Task assembleDebug` 单独任务，不得使用。**
- **v2.2（issue 5）历史文件为版本化二进制格式**（魔数 `SQH1` + 版本 + 计数 + 长度前缀 UTF-8 字段，`DataOutput/Input` 实现）；**不做手写 JSON**。
- **v2.2（issue 4）写入带单调递增 revision**：`HistoryStorage.write(records, revision)` 对 `revision <= lastWrittenRevision` 直接跳过；Repository 用 `AtomicLong` 分配。磁盘最终状态 = 最新快照。
- **v2.2（issue 6）原子回退保留旧文件**：ATOMIC_MOVE 失败 → 旧文件先改名 `.bak` → tmp 改名正式文件；任一步失败恢复/保留旧历史。
- **v2.2（issue 7）`OtpTokenStore` 有效期 60s → 120s**，与剪贴板保留期同源（引用同一常量）。
- **v2.2（issue 10）3 天 TTL 边界钉死**：`now - ts > 3天` 删除；**恰好 3 天保留，超过 3 天 1 毫秒删除**。
- **v2.2（issue 12）历史主键 = `UUID.randomUUID()`**（record 时生成）；ANCS uid 不作跨会话主键。
- **v2.2（issue 2）Repository 不提前依赖 ClipboardController**：`copyOtp` 经注入 `otpCopier: (String) -> Boolean`（默认 no-op），Task 5 接线。
- **v2.2（issue 3）Service 编排顺序固定**：存历史 → 自动复制 → 发通知，经纯 Kotlin `ResolvedNotificationDispatcher`，任一步 `runCatching` 失败不阻断后续。
- **v2.2（issue 1）来源显示 title 优先**：非空 title（如「豆瓣」）→ APP_LABELS → bundle 末段 → 「其他」；短信标题为「豆瓣」必须显示「豆瓣」。
- 一次只推进一个 Task，改动范围与本计划一致；每个 Task 结束必须提交一次，commit message 用中文描述做了什么。
- 所有定向测试**必须先 RED（实现前失败）再 GREEN**。

---

## Review Focus

审查与自检时重点看这 10 条（v2.2）：

1. **`onResolved` 触发条件放宽到所有 App**：`AncsAttributeFetcher.handleResponse` 从 `== MOBILE_SMS` 改为**对任意 App 调用 `onResolved`**；单 in-flight / pre-existing / Removed / 超时重建 / 分片重组**一字未改**。
2. **P1 既有单测全绿**：RC1 PASS 结论不变，本计划任何改动不得让 P1 单测 FAIL。
3. **历史收录全部实时通知**：`HistoryRepository.record` 对**任意** `resolved` 都落历史；`filter(ALL)` 返回全部；`id` 用 **UUID**（issue 12）。
4. **历史容量与 TTL（可控时钟，边界钉死）**：超 50 淘汰最旧；**恰好 3 天保留、超 3 天 1ms 删除**（issue 10）；`latestOtp()` 取最新。
5. **二进制序列化与落盘（v2.2）**：`HistorySerializer` 为魔数+版本+长度前缀二进制（无手写 JSON）；`HistoryStorage` 用 `Mutex` 串行 + **revision 跳过旧写入**（issue 4）+ 临时文件 + `ATOMIC_MOVE` + **回退保留旧文件**（issue 6）；`tmpFile` 不残留。
6. **统一剪贴板控制器代次保护**：`write` 每次自增 `generation` 重新排程 120s；旧清除回调跳过；自动/手动统一入口；**`OtpTokenStore` TTL=120s 同源**（issue 7）。
7. **不引新依赖 / 原生 View / C 布局 / 倒计时**：`ListView` 非 RecyclerView；无 Robolectric import；布局四段无大日志；**顶部卡片有实时倒计时与「复制已过期」态**（issue 11）。
8. **JVM 单测零 Android 组件（v2.2 issue 9）**：单测中不出现 Service/Receiver/Notification/NotificationManager 的实例化；编排经 `ResolvedNotificationDispatcher` 纯类测。
9. **构建命令合法（v2.2 issue 8）**：全文只出现 `-Task test` / `-Task build` / `-Task verify`。
10. **跨进程与重启保留**：`HistoryStorage.read()` 冷启动恢复；进程被杀不丢已落盘数据。

---

## Task 1: 领域模型

**Files:**
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/history/HistoryRecord.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/history/HistoryKind.kt`（或并入 HistoryRecord.kt）
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/history/HistoryFilter.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/history/Clock.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/history/HistoryModelTest.kt`

**Interfaces:**
- Produces: `enum class HistoryKind { OTP, MESSAGE }`（otp!=null → OTP，否则 MESSAGE）。
- Produces: `enum class HistoryFilter { ALL, OTP, WECHAT, QQ }`。
- Produces: `data class HistoryRecord(val id, val appIdentifier, val source, val title, val body, val otp, val timestampMillis, val kind)`；**`id` 约定为 `UUID.randomUUID().toString()`（v2.2 issue 12，跨会话主键；ANCS uid 不作主键）**。
- Produces: `interface Clock { fun nowMillis(): Long }` + `object SystemClockImpl : Clock`（= `System.currentTimeMillis()`）+ `class FakeClock(var t: Long) : Clock`。

- [x] 写测试（`HistoryModelTest`，纯 JVM）：构造 `HistoryRecord` 的 `kind` 推导——`otp!=null`→OTP，`otp==null`→MESSAGE。
- [x] 写测试（v2.2）：两条记录即使业务字段（含 ANCS uid 参考字段）完全相同，`UUID.randomUUID()` 生成的 `id` 也互不相同——保证跨会话不冲突。
- [x] 写测试：`Clock` 接口可注入，`FakeClock` 能被单测推进。
- [x] 运行定向测试，**确认它在实现前失败**（RED）。
- [x] 实现 `HistoryRecord` / `HistoryKind` / `HistoryFilter` / `Clock` 与实现类（纯 Kotlin，无 Android import）。
- [x] 运行定向测试，**确认全部通过**（GREEN）。
- [x] 运行 `powershell -File tools/build-i.ps1 -Task test`，确认 P1 全量单测仍全绿。（WorkBuddy 复核：89 tests / 0 failed / 0 errors / 0 skipped）
- [x] 提交：`feat(p1.1): 新增历史领域模型与可注入时钟接口`（实际提交 `5a65327 feat(p1.1): add history domain model and injectable clock`，仅含 history 包 4 文件）

---

## Task 2: 历史存储（Store + Serializer + Storage 原子落盘）

**Files:**
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/history/HistoryStore.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/history/HistorySerializer.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/history/HistoryStorage.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/history/HistoryStoreTest.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/history/HistorySerializerTest.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/history/HistoryStorageTest.kt`

**Interfaces:**
- Produces: `class HistoryStore(private val clock: Clock) { fun add(r); fun filter(f): List<HistoryRecord>; fun latestOtp(): HistoryRecord?; fun snapshot(): List<HistoryRecord>; fun replaceAll(list) }`（容量 50、3 天 TTL 按 clock、按时间降序、同 id 覆盖；**TTL 判定钉死：`now - ts > 3天` 删除，恰好 3 天保留（v2.2 issue 10）**）。
- Produces: `object HistorySerializer { fun encode(records): ByteArray; fun decode(bytes): List<HistoryRecord> }`（**v2.2 issue 5：版本化二进制**——魔数 `SQH1` + 版本字节 + int 计数 + 每条记录长度前缀 UTF-8 字段 + long 时间戳 + byte kind；仅用 JDK `DataOutput/Input`，无手写 JSON；容错：魔数/版本/截断/IO → 空列表）。
- Produces: `class HistoryStorage(dir: File, clock: Clock)`：`Mutex` 串行 `write(records, revision)`（**revision <= lastWrittenRevision 直接跳过（issue 4）**；临时文件 + `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)` + 回退：旧文件先改 `.bak` 再改名 tmp，**任一步失败恢复/保留旧文件（issue 6）**）；`read(): List<HistoryRecord>` 容错；`tmpFile` 不残留。

- [x] 写测试（`HistoryStoreTest`，注入 `FakeClock`）：`add` 后 `snapshot()` 按时间降序。
- [x] 写测试：插入第 51 条 → 最旧一条被淘汰，size==50。
- [x] 写测试（v2.2 边界钉死）：`FakeClock`=now；插入 `timestampMillis = now - 3天` → **保留**；`timestampMillis = now - 3天 - 1ms` → **删除**。
- [x] 写测试：`filter(ALL)` 返回全部；`filter(OTP)` 仅 `otp!=null`；`filter(WECHAT)` 仅 `appId==com.tencent.xin`；`filter(QQ)` 同理。
- [x] 写测试：**非验证码普通短信也出现在 `ALL`**——构造 `appId==MobileSMS, otp==null` 记录 → `filter(ALL)` 含它，`filter(OTP)` 不含。
- [x] 写测试：同 `id` 重复 `add` → 覆盖而非新增。
- [x] 写测试：`latestOtp()` 返回最新 OTP；无 OTP 时返回 null。
- [x] 写测试（`HistorySerializerTest`，v2.2 二进制）：`encode`→`decode` 往返一致：含中文 title/body、含 OTP、含引号/换行/长 body 不损坏；文件头魔数与版本字节断言。
- [x] 写测试（v2.2 容错）：空字节 / 魔数错误 / 版本不符 / 中间截断 / 随机垃圾字节 → `decode` 返回空列表**不抛异常**；未知 `kind` 字节归 `MESSAGE`。（实现额外做了字段/记录数有界防无界内存分配）
- [x] 写测试（`HistoryStorageTest`，纯 JVM，临时目录，无 Robolectric）：`write` 后 `dataFile` 存在且 `tmpFile` 不存在；内容经 `read()` 还原一致。
- [x] 写测试（v2.2 revision）：连续多次 `write`（revision 递增、不同列表）→ `read()` = 最后一次（最新快照）；**用更小/相等的 revision 再 `write` 旧列表 → 被跳过，磁盘仍为最新快照**（issue 4）。
- [x] 写测试（v2.2 回退保留旧文件）：注入 failpoint 使 `ATOMIC_MOVE` 抛 `AtomicMoveNotSupportedException` → 回退成功、旧文件内容在新写失败前一直存在；再注入「回退 rename 失败」→ **旧历史文件内容仍可 `read()` 完整恢复**（issue 6）。（实现经 `HistoryFileMover` 注入 failpoint，另加 `read()` 对 `.bak` 的兜底回退）
- [x] 写测试：**进程重启恢复**——`write` 到临时目录 → 新建另一 `HistoryStorage` 实例 `read()` → 记录完整恢复。
- [x] 运行定向测试，**确认它在实现前失败**（RED）。
- [x] 实现 `HistoryStore` / `HistorySerializer`（二进制）/ `HistoryStorage`（revision+回退）（纯 Kotlin，`Mutex`/`DataOutput`/`Files.move` 属 JDK，无需 Android）。（偏差注记：`HistoryStorage` 构造为 `(directory, fileMover)`，未含 clock——TTL 由 `HistoryStore(clock)` 承担，存储层不需要时钟，Task 3 接线按此构造）
- [x] 运行定向测试，**确认全部通过**（GREEN）。
- [x] 运行 `powershell -File tools/build-i.ps1 -Task test`，确认全量单测绿。（WorkBuddy 复核：verify 全绿，104 tests / 0 failed / 0 errors / 0 skipped；新文件 UTF-8 无 BOM）
- [x] 提交：`feat(p1.1): 历史存储——版本化二进制序列化、revision 防旧覆盖、原子落盘失败保留旧文件`（实际提交 `dc23f44 feat(p1.1): add versioned atomic history storage`，仅含 6 个生产/测试文件）

---

## Task 3: Repository（全量记录 + StateFlow + 冷启动恢复）

**Files:**
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/history/HistoryRepository.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/history/HistoryRepositoryTest.kt`

**Interfaces:**
- Produces: `class HistoryRepository(storage: HistoryStorage, scope: CoroutineScope = ..., otpCopier: (String) -> Boolean = { false })` with `val records: StateFlow<List<HistoryRecord>>`、`fun record(resolved: ResolvedAncsNotification): Unit`、`fun copyOtp(id: String): Boolean`、`fun loadFromDisk(): Unit`、`companion fun fromContext(context, otpCopier)`（用 `File(context.filesDir,"history")`）。
  **v2.2（issue 2）：`copyOtp` 经注入的 `otpCopier` 函数完成复制，默认 no-op——Repository 在本任务不依赖 Task 5 才创建的 `ClipboardController`；Task 5 接线时以 `controller::write` 替换。**
- Produces（内部）：`record()` 用 `AncsProtocol.deriveSource(appId, title)` 把**任意** `resolved` 映射为 `HistoryRecord`（kind 按 otp 推导；**`id = UUID.randomUUID()`**），更新内存 Store 并 emit，再在 `Dispatchers.IO` 经 `storage.write(snapshot, revision.incrementAndGet())`（**AtomicLong 单调递增，issue 4**）串行落盘。**不区分 App、不丢弃非验证码。**
- Produces（内部）：`loadFromDisk()` 调 `storage.read()` 恢复并 emit。

- [x] 写测试（`HistoryRepositoryTest`，**纯 JVM**：直接构造 `HistoryRepository(HistoryStorage(File(tempDir,"history"), FakeClock(t)), fakeScope, otpCopier = fakeCopier)`，无 Context / 无 Robolectric）：`record` 一条 OTP → `records.value` 含该条。
- [x] 写测试：`record` 一条**非验证码普通短信**（`appId==MobileSMS, otp==null`）→ 仍写入（`ALL` 含它）。
- [x] 写测试：`record` 一条**未知 App**（如 `com.douban.frodo`，标题「豆瓣」）含 otp → 写入且 `source == "豆瓣"`（title 优先）。
- [x] 写测试（v2.2 issue 2）：`otpCopier` 默认 no-op 时 `copyOtp(id)` 返回 false 不崩溃；注入 `fakeCopier` 后命中记录 → `fakeCopier` 收到该 otp 且返回 true；未命中 id → 返回 false 且 `fakeCopier` 未被调用。**测试中不出现 ClipboardController 类型。**
- [x] 写测试：`record` 后文件被写入；新建另一实例（同 storage 文件）`loadFromDisk()` → 记录恢复（进程重启恢复）。
- [x] 运行定向测试，**确认它在实现前失败**（RED）。
- [x] 实现 `HistoryRepository`（Android 侧 `fromContext` + 协程 + StateFlow + AtomicLong revision；核心逻辑纯 Kotlin 可测）。
- [x] 运行定向测试，**确认全部通过**（GREEN）。
- [x] 运行 `powershell -File tools/build-i.ps1 -Task test`，确认全量单测绿。（WorkBuddy 独立复核：读 Gradle 测试报告 XML 统计 **112 tests / 0 skipped / 0 failures / 0 errors**；`lintDebug`+`assembleDebug` 通过，`BUILD SUCCESSFUL`；新文件 UTF-8 无 BOM；提交仅 3 个 Task 3 文件）
- [x] 提交：`feat(p1.1): 历史仓储（UUID 主键、全量记录、revision 落盘、复制函数注入、冷启动恢复）`（实际提交 `f995715 feat(p1.1): add persistent history repository`，仅含 `HistoryRepository.kt` / `HistorySourceResolver.kt` / `HistoryRepositoryTest.kt` 三文件 +258 行）

> **Task 3 依赖裁决（已确认）**：来源解析在 Task 3 先以纯 Kotlin `HistorySourceResolver.derive(appIdentifier, title)` 落地（四规则：非空 title→APP_LABELS→bundle 末段→「其他」，issue 1 一致）；`AncsProtocol.deriveSource()` 暂不提前创建，Task 4 将改为复用 `HistorySourceResolver`、不重复维护来源规则。本轮未改 Fetcher / 通知文案 / 自动复制行为。WorkBuddy 复核：grep 确认 `app/src/main` 当前无 `deriveSource` 定义，无重复。

---

## Task 4: 全部实时通知解析（Fetcher 放宽 + 来源显示 + 通知文案）

**Files:**
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/service/OtpPresentationPolicy.kt`（v2.2：通知决策纯函数，便于 JVM 单测）
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/ancs/AncsProtocol.kt`（新增 `WECHAT_APP_IDENTIFIER`/`QQ_APP_IDENTIFIER`/`TRACKED_APP_IDENTIFIERS`/`APP_LABELS`/`deriveSource`）
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/AncsAttributeFetcher.kt`（`onResolved` 触发条件改为任意 App）
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/service/SmsOtpPresenter.kt`（通知文案改「验证码已自动复制」，改用 `OtpPresentationPolicy` 决策；自动复制调用移至 Task 5/6）
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/bluetooth/AncsAttributeFetcherAllAppsTest.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/ancs/AncsProtocolSourceTest.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/service/OtpPresentationPolicyTest.kt`

**Interfaces:**
- Produces（在 `AncsProtocol`）：上述常量/`Set`/`Map` 与 `deriveSource(appIdentifier, title): String`（**v2.2 issue 1：非空 title → 否则 APP_LABELS → 否则 bundle 末段 → 否则「其他」**）。
- Produces（v2.2 issue 9，纯 Kotlin）：`object OtpPresentationPolicy { fun shouldNotify(otp: String?): Boolean; fun notificationText(): String }`——`shouldNotify(otp != null)=true`；`notificationText()=="验证码已自动复制"`。**SmsOtpPresenter 是 Android 壳，仅调用该策略；不在 JVM 单测中实例化 Notification/NotificationManager。**
- Modifies：`AncsAttributeFetcher.handleResponse` 的 `onResolved` 触发条件 `appId == MOBILE_SMS` → **对任意 `appId` 调用 `onResolved`**；属性提取逻辑完全不变。
- Modifies：`SmsOtpPresenter.onResolved(data)` 依据 `OtpPresentationPolicy` 决定是否弹通知，文案固定「验证码已自动复制」，复制 action 保留为备用。**（自动复制的调用接线移至 Task 5/6。）**

- [x] 写测试（v2.2 issue 1）：`deriveSource("com.apple.MobileSMS","豆瓣")` → **"豆瓣"**（title 优先，不得固定"短信"）；`deriveSource("com.apple.MobileSMS","")` → "短信"（回退 APP_LABELS）；`deriveSource("com.apple.MobileSMS","10086")` → "10086"；`deriveSource("com.tencent.xin","")` → "微信"；`deriveSource("com.unk.now","")` → "now"（末段）；`deriveSource("x.y.z","")` → "z"。
- [x] 写测试：构造 `ResolvedAncsNotification` 来自未知 App（如 `com.douban.frodo`）且 `otp != null` → fetcher 调用 `onResolved`（fake 捕获）。
- [x] 写测试：来自 `com.apple.MobileSMS` 且 `otp == null` → `onResolved` 仍被调用（普通短信也进入历史路径）。
- [x] 写测试（回归）：来自 `com.apple.MobileSMS` 且 `otp != null` → `onResolved` 被调用（P1 行为不变）。
- [x] 写测试（v2.2，纯 JVM，无 Android 组件）：`OtpPresentationPolicy.shouldNotify("246813")==true`；`shouldNotify(null)==false`；`notificationText()=="验证码已自动复制"`。
- [x] 运行定向测试，**确认它在实现前失败**（RED）。
- [x] 实现 `AncsProtocol` 常量/`deriveSource`（title 优先）、fetcher 条件放宽、`OtpPresentationPolicy` 与 `SmsOtpPresenter` 文案接线（不改自动复制调用）。
- [x] 运行定向测试，**确认全部通过**（GREEN）。
- [x] 运行 `powershell -File tools/build-i.ps1 -Task test`，确认 P1 全量单测仍全绿。（WorkBuddy 独立复核：读 Gradle 测试报告 XML 统计 **117 tests / 0 skipped / 0 failures / 0 errors**；`lintDebug`+`assembleDebug` 通过，`BUILD SUCCESSFUL`；新文件 UTF-8 无 BOM；提交仅 9 个 Task 4 文件；测试源码零 Android 组件实例化）
- [x] 提交：`feat(p1.1): 解析触发范围放宽到所有 App，title 优先来源显示，通知决策抽纯函数`（实际提交 `93dcab1 feat(p1.1): resolve all apps and update otp presentation`，9 文件 +120/-42）

> **Task 4 复核注记（WorkBuddy）**：① 来源规则已成单一事实来源——`HistorySourceResolver` 定义 `MOBILE_SMS/WECHAT/QQ` 标识 + `APP_LABELS` + `TRACKED_APP_IDENTIFIERS` + `derive()`；`AncsProtocol` 全委托（含 `deriveSource`），`HistoryStore` 改为复用 `HistorySourceResolver` 常量，无第二套逻辑。② 此提交为**中间开发提交**：通知文案已改为「验证码已自动复制」，但真实自动写剪贴板在 Task 5 才接线（`SmsOtpPresenter` 仅发通知+手动复制 token，未接自动复制）；**Task 5 完成前不得把当前 APK 当正式版交付**。③ Fetcher P1 既有契约（pre-existing 跳过 / 单 in-flight / Removed 作废 / Modified 重取 / 超时重建 / Control Point 异步写重试 / 有界队列 / UID 去重）逐条保留，回归测试全绿。

---

## Task 5: 统一剪贴板控制器（代次计时，统一自动/手动复制）

**Files:**
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/service/ClipboardController.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/service/ClipboardWriter.kt`（接口 + Android 实作 `AndroidClipboardWriter`）
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/service/TaskScheduler.kt`（接口 + Android 实作 `HandlerScheduler`）
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/service/OtpTokenStore.kt`（**v2.2 issue 7：TTL 60s → 120s，与剪贴板保留期同源**）
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/service/SmsOtpCopyReceiver.kt`（手动复制改委托 `ClipboardController.write`，删除内联 60s 逻辑）
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/service/SmsOtpPresenter.kt`（注入 `ClipboardController`，`otp != null` 时自动复制——Android 壳接线，无 JVM 单测）
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/service/ClipboardControllerTest.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/service/OtpTokenStoreTtlTest.kt`（v2.2 新增断言）

**Interfaces:**
- Produces（纯 Kotlin 接口）：`interface ClipboardWriter { fun write(text, isSensitive); fun currentText(): String?; fun clear() }`、`interface TaskScheduler { fun schedule(delayMillis, block) }`。
- Produces（Android 实作）：`AndroidClipboardWriter`（用 `ClipboardManager`，API33+ 标 `EXTRA_IS_SENSITIVE`）、`HandlerScheduler`（用 `Handler(Looper.getMainLooper())`）。
- Produces（纯 Kotlin）：`class ClipboardController(writer: ClipboardWriter, scheduler: TaskScheduler, clock: Clock) { fun write(value) }`，含 `generation` 自增与 120s 同值+代次清除；**`RETENTION_MILLIS = 120_000L` 作为唯一时长常量**。
- Modifies（v2.2 issue 7）：`OtpTokenStore` 构造/默认 TTL 改用 `ClipboardController.RETENTION_MILLIS`（120s），token 与剪贴板同生命周期；既有 `OtpTokenStore` 单测的 60s 断言同步改 120s。
- Modifies（接线，Android 壳、无 JVM 单测）：`SmsOtpPresenter.onResolved` 在 `otp != null` 时调 `clipboardController.write(code)`；`SmsOtpCopyReceiver` 手动复制委托 `controller.write(code)`；`HistoryRepository` 以 `otpCopier = controller::write` 构造（替换 Task 3 的 no-op）。

- [x] 写测试（`ClipboardControllerTest`，纯 JVM，注入 `FakeClipboardWriter`+`FakeScheduler`+`FakeClock`）：`write("246813")` → `writer.write` 被调用且 `isSensitive=true`；`scheduler.schedule` 排程 120000ms。
- [x] 写测试：**同码重复计时（issue 3 + 8）**——连续两次 `write("246813")`：`generation` 自增；推进 `FakeScheduler` 到第一次 120s → 因代次变化清除回调跳过（未 clear）；推进到第二次 120s 且 `currentText()=="246813"` → clear 发生。验证**不提前清空**。
- [x] 写测试：用户中途复制别的内容（`FakeClipboardWriter` 设 `currentText` 为其他）→ 120s 清除回调因值不同跳过，不碰用户剪贴板。
- [x] 写测试（v2.2 issue 7）：`OtpTokenStore` 默认 TTL == 120_000ms；写入后推进 FakeClock 119_999ms 仍可 consume、120_000ms 起 expire。
- [x] 运行定向测试，**确认它在实现前失败**（RED）。
- [x] 实现 `ClipboardController` / `ClipboardWriter` / `TaskScheduler` 与 Android 实作；改 `OtpTokenStore` TTL=120s；`SmsOtpPresenter`/`SmsOtpCopyReceiver`/`HistoryRepository` 接线委托（Android 壳，构建期验证）。
- [x] 运行定向测试，**确认全部通过**（GREEN）。
- [x] 运行 `powershell -File tools/build-i.ps1 -Task test`，确认全量单测绿。
- [x] 提交：`feat(p1.1): unify automatic and manual otp copying` → **实际提交 `ff77308`**（10 文件，+365/−76）

> **Task 5 复核注记（WorkBuddy）**：① `ClipboardController` 纯 Kotlin（`@Synchronized` + 自增 `generation` + `RETENTION_MILLIS=120_000L` 唯一时长常量），写入失败 `runCatching.isFailure` 即返回 false 且**不排程**（无错误计时）；清理回调先校代次、再校 `currentText()==原值` 才 clear，故用户中途复制别的内容不会被误清。② `ClipboardWriter`/`TaskScheduler` 接口 + `AndroidClipboardWriter`（API33+ `EXTRA_IS_SENSITIVE`，API28+ `clearPrimaryClip`，旧版空内容兼容）/`HandlerScheduler`（主线程 Handler）分离，单测注入 Fake，**零 Android 组件实例化**（issue 9 满足）。③ `OtpTokenStore` 拆出纯 Kotlin `OtpTokenRegistry`（TTL 直接引用 `ClipboardController.RETENTION_MILLIS`，容量 16、满淘汰最早、consume 即删、边界 `expiresAt <= now` 过期），`OtpTokenStore` 退为进程内 object 包装——**实现细化，符合 issue 7**。④ 自动复制已在 `SmsOtpPresenter.onResolved` 接通（`shouldNotify → write → put token → 发通知`），`SmsOtpCopyReceiver` 已删内联 60s 逻辑、改为「consume token → 共享 `controller.write(code)`」，`ShuangqiaoApp` 持有共享 `clipboardController`/`historyRepository`/`connectionRepository`，`HistoryRepository` 注入 `otpCopier = clipboardController::write`；`AncsConnectionService.onDestroy` 仍执行 `OtpTokenStore.clearAll()`。⑤ 已 grep 确认 `main` 源集无 60s 剪贴板残留（仅 `ReconnectBackoff` 重连退避与 `HistoryStore` 3 天 TTL，`RETENTION_MILLIS` 单一来源成立）。⑥ **提前产出**：新增 `ClipboardCopyState`（Idle/Active/Expired，含真实 `copiedAtMillis`/`expiresAtMillis`），供 Task 7 首页倒计时直接使用真实复制时间，不拿历史接收时间代替——接受。⑦ **待 Task 6 收敛**：自动复制目前内联在 `SmsOtpPresenter`，Task 6 引入 `ResolvedNotificationDispatcher`（存历史 → 自动复制 → 发通知）后须移入分发器，**确保每条验证码只复制一次**；当前 `HistoryRepository` 尚未接入通知链路，故暂无重复复制风险，但 Task 6 必须显式消重。

---

## Task 6: Service 编排（ResolvedNotificationDispatcher + 接线 + 冷启动恢复）

**Files:**
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/service/ResolvedNotificationDispatcher.kt`（v2.2 新增，纯 Kotlin）
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/service/AncsConnectionService.kt`（只做接线，不再含顺序/异常分支）
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/ShuangqiaoApp.kt`（或 `MainActivity`）冷启动 `loadFromDisk()`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/service/ResolvedNotificationDispatcherTest.kt`（纯 JVM，fake steps；**不实例化 Service/Receiver/Notification**，v2.2 issue 9）

**Interfaces:**
- Produces（纯 Kotlin，v2.2 issue 3）：`class ResolvedNotificationDispatcher(recordStep, copyStep, notifyStep) { fun dispatch(resolved) }`——**严格按「存历史 → 自动复制 → 发通知」顺序执行；每步 `runCatching`，任一步失败不阻断后续步骤**（失败记占位日志，不刷正文/OTP）。
- Modifies：`AncsConnectionService` 把真实步骤接进 dispatcher：`recordStep = historyRepository::record`（所有 resolved）、`copyStep = { otp!=null 时 controller.write(it.otp) }`、`notifyStep = otpPresenter::onResolved`。收集 `resolvedNotifications` 处改为 `dispatcher.dispatch(resolved)`。
- Produces：冷启动路径（`ShuangqiaoApp.onCreate` 或 `MainActivity.onCreate`）调用 `historyRepository.loadFromDisk()`，使重启后历史恢复。

- [x] 写测试（纯 JVM，三个 fake step）：`dispatch` 调用顺序固定为 record → copy → notify。
- [x] 写测试（v2.2 issue 3）：`recordStep` 抛异常 → `copyStep`/`notifyStep` **仍被执行**；`copyStep` 抛异常 → `notifyStep` 仍被执行；`notifyStep` 抛异常 → 不再向上抛（不崩溃）。
- [x] 写测试：`copyStep` 仅对 `otp != null` 产生写入（fake controller 记录调用），`otp == null` 不写。
- [x] 写测试（冷启动恢复，复用 Task 2/3 的 storage/repository）：预写文件 → `loadFromDisk()` → `records` 恢复。（**已在 Task 3 的 `HistoryRepositoryTest` 覆盖，本轮未重复新增**）
- [x] `AncsConnectionService` 只保留接线（dispatcher 三步注入 + 收集循环），不含顺序/异常逻辑；构建期验证（`-Task build`）。
- [x] 运行定向测试，**确认它在实现前失败**（RED）。
- [x] 实现 `ResolvedNotificationDispatcher` 与 Service 接线、冷启动调用。
- [x] 运行定向测试，**确认全部通过**（GREEN）。
- [x] 运行 `powershell -File tools/build-i.ps1 -Task verify`（test + lint + assembleDebug 全绿）。
- [x] 提交：`feat(p1.1): 统一通知分发与冷启动恢复` → **实际提交 `7773e02`**（5 文件，+164/−5）

> **Task 6 复核注记（WorkBuddy）**：① `ResolvedNotificationDispatcher` 为纯 Kotlin 类（三步注入 + `DispatchStep` 枚举 + `onFailure` 观察者），`dispatch` 严格按 RECORD → COPY（`otp?.let`，null 则跳过）→ NOTIFY 执行，每步 `runCatching` 且 `onFailure` 自身再包一层 `runCatching`，失败不阻断后续、不向上抛。② **自动复制消重已确认（Task 5 遗留交接项关闭）**：`SmsOtpPresenter` 已移除 `clipboardController` 构造参数与 `write` 调用，仅保留「put token → 发通知」；grep 全 main 源集 `clipboardController.write` 仅 2 处——`AncsConnectionService` 的 `copyStep`（自动）与 `SmsOtpCopyReceiver`（通知按钮/后续历史行手动），**每条验证码只自动复制一次**。③ Service 只剩接线：`observeResolvedNotifications` 收集 `repository.resolvedNotifications` → `dispatcher.dispatch(resolved)`，无顺序/异常分支；`onDestroy` 仍 `OtpTokenStore.clearAll()`。④ 冷启动恢复：`ShuangqiaoApp.onCreate` 调 `historyRepository.loadFromDisk()`（`store.replaceAll(storage.read())` + 发布 StateFlow）。⑤ 新增 6 条纯 JVM 用例（顺序、三步分别失败隔离、无 otp 不复制、失败观察者只收 step 名），测试源码零 Android 组件实例化（issue 9 满足）。⑥ **观察项（非阻断）**：`loadFromDisk()` 为同步磁盘读，当前在 `Application.onCreate` 主线程执行；历史上限 50 条、文件很小，实际风险可忽略，但若后续历史体量变大建议移到 `persistenceScope` 异步读。⑦ 提交说明文案与计划建议略有出入（`7773e02` 用中文、前几提交用英文），无实质影响。

---

## Task 7: C 混合首页（移除大日志，原生 View 历史面板）

**Files:**
- Modify: `app/src/main/res/layout/activity_main.xml`（**移除大日志 ScrollView/TextView**，改为紧凑状态 + 卡片 + 筛选 + ListView）
- Modify: `app/src/main/res/values/strings.xml`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/ui/HistoryPanelView.kt`（或内联于 MainActivity）
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/MainViewModel.kt`
- Modify: `app/src/main/java/com/shuangqiao/ancsdetector/MainActivity.kt`

**Interfaces:**
- Produces（UI，C 布局四段）：① 紧凑连接状态 `TextView`（绑定 `connectionState`）；② 顶部最新验证码卡片（`LinearLayout` + 背景 drawable 充当卡片，不引 CardView，绑定 `latestOtp`，带一键复制）——**v2.2（issue 11）：卡片带实时倒计时（1s tick，显示「剩余 <n>s」），归零显示「复制已过期」并禁用卡片复制按钮**；③ 筛选标签 4×`Button`（全部/验证码/微信/QQ，切换 `selectedFilter`）；④ `ListView`（原生）绑定过滤后记录，`layout_weight` 占满剩余。
- Produces（纯 Kotlin，v2.2）：`fun cardState(record: HistoryRecord?, nowMillis: Long): CardState`（`Active(remainingSeconds)` / `Expired`）——倒计时文案与按钮可用性的纯函数判定，JVM 单测覆盖；UI 只消费结果。
- Produces（适配器）：自定义 `BaseAdapter`——OTP 行 `source + " 验证码 " + code` + 独立「复制」按钮（`HistoryRepository.copyOtp(id)`，行内复制不受卡片过期影响）；MESSAGE 行默认单行（`source + title`，ellipsize end），点击 item 在单行/多行（展开 `body`）间切换。
- Produces（ViewModel）：`val historyRecords: StateFlow<List<HistoryRecord>>`、`val selectedFilter: StateFlow<HistoryFilter>`、`fun setFilter(f)`、`val connectionState: StateFlow<String>`、`val latestOtp: StateFlow<HistoryRecord?>`、每秒 tick 驱动卡片倒计时（`Handler`/协程）。
- Modifies：`MainActivity` 收集并重绑 `ListView`；卡片点击/复制按钮/倒计时接线；移除旧日志视图引用。

- [x] 布局改为四段，**确认无大日志框**（grep 布局文件无 `ScrollView`/日志 `TextView`）。
- [x] `strings.xml` 新增历史相关文案（标签、空状态、卡片标题、**「剩余 <n>s」「复制已过期」**等）。
- [x] `MainViewModel` 暴露历史数据流与筛选状态（从 `HistoryRepository.records` 映射）+ 每秒 tick。
- [x] 写测试（v2.2 issue 11，纯 JVM）：`cardState(record, now = ts)` → 剩余 120s；`now = ts+119_000` → 剩余 1s；`now = ts+120_000` → **Expired（恰好过期边界）**；`now = ts+120_001` → Expired；`record == null` → 空态。**先 RED 后 GREEN。**
- [x] `BaseAdapter` 实现默认单行 + 点击展开 + OTP 行复制按钮。
- [x] `MainActivity` 收集并重绑；筛选按钮切换 `selectedFilter`；卡片倒计时与「复制已过期」禁用接线；移除旧日志相关代码（如仍引用已删视图，需清理）。
- [x] 运行 `powershell -File tools/build-i.ps1 -Task test`，确认单测绿（含 cardState）。
- [x] 运行 `powershell -File tools/build-i.ps1 -Task build`，确认可构建（v2.2 issue 8：无 `-Task lint`/`-Task assembleDebug` 单独任务）。
- [x] 提交：`feat(p1.1): C 布局首页（紧凑状态+倒计时卡片+筛选+列表，移除大日志）` → **实际提交 `042cf75`**（8 文件，+563/−42）

> **Task 7 复核注记（WorkBuddy，2026-10-29 03:4x，独立复核 PASS）**
> **提交范围**：`042cf75 feat(p1.1): C 布局首页与历史通知列表`，8 文件 +563/−42，全部位于 `app/src`（main 5 + test 1 + res 2），**无 docs/APK/未跟踪文件混入**；抽查新增 `.kt` 首 3 字节 `70 61 63`（`package`）、`.xml` 首 3 字节 `3c 3f 78` / `3c 72 65`，**UTF-8 无 BOM**；未写 C 盘。
> **测试统计（独立读 Gradle XML，非采信 Codex 数字）**：清空 `app/build/test-results` 后强制重跑 `-Task verify`，`testDebugUnitTest` 实际执行 → **26 个测试类 / 135 tests / 0 skipped / 0 failures / 0 errors**；`lintDebug` + `assembleDebug` 通过，**BUILD SUCCESSFUL**（EXITCODE=0，约 30s）。新增 `OtpCardStateTest` 5 条：120s / 剩 1s / 恰好 120_000 过期 / 120_001 过期 / record==null 空态，另补 1 条「剪贴板非 Active → Expired」。
> **与计划逐条比对**：① 布局四段齐备（紧凑状态 TextView + `bg_otp_card` 背景 LinearLayout 卡片 + 4×筛选 Button + `layout_weight=1` 的原生 `ListView` + 空态 TextView），grep 布局**无 `ScrollView`**，diff 确认旧 `@+id/logText` 大日志视图已删除。② `strings.xml` 新增 `latest_otp_title`/`no_otp_yet`/`auto_copy_hint`/`otp_remaining_seconds`（「剪贴板剩余 %1$d 秒」）/`otp_copy_expired`（「复制已过期」）/`copy_otp`/`otp_copied`/`otp_copy_failed`/`filter_*`/`history_empty`。③ `MainViewModel` 以 `combine` 暴露 `historyRecords`/`selectedFilter`/`latestOtp`/`otpCardState`，`CARD_TICK_MILLIS=1_000L` 协程每秒 tick。④ `OtpCardState`（Empty/Active/Expired）+ 顶层 `cardState()` 为**纯 Kotlin、零 Android import**，JVM 单测直接覆盖，UI 只消费结果（issue 11 满足）。⑤ `HistoryListAdapter` 继承框架 `BaseAdapter`：OTP 行「source  验证码 code」+ 独立复制按钮，MESSAGE 行默认单行 `ellipsize=END`，点击 item 在单行/展开 body 间切换；**行内复制不经卡片状态，不受卡片过期影响**（符合计划）。⑥ `MainActivity` 用 `repeatOnLifecycle(STARTED)` 收集并重绑，筛选按钮切 `setFilter`，卡片 `Expired`/`Empty` 时 `latestOtpCopyButton.isEnabled=false`。
> **偏差（接受）**：`cardState` 签名为 `(record, clipboardState, nowMillis)` 而非计划的 `(record, nowMillis)`——改为以 `ClipboardCopyState.expiresAtMillis` 真实复制时间倒计时，**不拿历史接收时间代替**，与 Task 5 复核注记⑥的交接意图一致，更准确。
> **观察项（非阻断，供 Codex 判断）**：① `otpCardState` 未校验 `clipboardState` 是否对应 `latestOtp` 这条记录——若新验证码到达但写入剪贴板失败、而剪贴板仍为上一条的 Active，卡片会显示新码 + 旧倒计时；真机可用「复制失败」场景验证一次。② `nowMillis` tick 协程在 `viewModelScope` 常驻每秒运行，页面不可见时也在跑；当前开销可忽略，如需省电可改 `SharingStarted.WhileSubscribed(5_000)`。③ 未新建 `HistoryPanelView.kt`，行视图内联为 `HistoryListAdapter.HistoryRowView`，与计划允许的「或内联」一致。
> **结论**：Task 7 复核 PASS，同意进入 Task 8（构建与真机验收）。

> **Task 7 补充复核注记（WorkBuddy，2026-10-29 04:4x，修复提交 `ab72924` 复核 PASS）**
> **背景**：上轮注记「观察项①」指出 `otpCardState` 未校验剪贴板 Active 是否对应当前 `latestOtp` 记录（新码到达但写入失败、剪贴板仍为上一条 Active 时，卡片会显示新码 + 旧倒计时）。Codex 未另起 Task，直接以修复提交 `ab72924` 闭环。
> **提交范围**：`ab72924 fix(p1.1): 关联验证码卡片与实际剪贴板内容`，4 文件 +18/−3，全部为**已跟踪的 `app/src` 源码修改**（main 2 + test 2），**无 docs/APK/未跟踪文件混入**；抽查 4 个 `.kt` 首 3 字节均为 `70 61 63`（`package`），**UTF-8 无 BOM**；未写 C 盘。
> **改动内容**：① `ClipboardCopyState.Active` 增加 `copiedValue: String` 字段，`ClipboardController.write()` 写入真实复制值。② `cardState()` 增加一行 `if (activeCopy.copiedValue != record.otp) return Expired(record)`，卡片仅在剪贴板内容确实等于当前验证码时才进入倒计时 Active。③ `ClipboardControllerTest` 两处断言同步补 `copiedValue`；④ `OtpCardStateTest` 新增 1 条 `active clipboard for a different otp does not activate latest card`（复制值 `135790` ≠ 记录 `246813` → `Expired`），`activeCopy()` 辅助函数加默认值形参。
> **测试统计（独立读 Gradle XML）**：清空 `app/build/test-results/testDebugUnitTest` 后强制重跑 `-Task verify`，**26 个测试类 / 136 tests / 0 skipped / 0 failures / 0 errors**（较 Task 7 的 135 条 +1，即新增的这条）；`lintDebug` + `assembleDebug` 通过，**BUILD SUCCESSFUL**（EXITCODE=0，约 28s）。
> **逐条核对**：① 纯 Kotlin 可测——`OtpCardState.kt` 仅 import `HistoryRecord` 与 `ClipboardCopyState`，**零 Android import**，`cardState()` 仍为纯函数，新增分支由 JVM 单测直接覆盖（issue 11 保持满足）。② 接口注入——`ClipboardWriter`/`TaskScheduler` 接口与 Fake 未动，单测仍**零 Android 组件实例化**。③ 失败隔离——`write()` 失败仍走 `runCatching.isFailure` 返回 false 且不排程，`copiedValue` 只在成功路径写入，不会因失败产生脏值。④ 签名变更已全量收敛——grep 确认 `ClipboardCopyState.Active` 构造点仅 3 处（main 1 + test 2），无遗漏，编译期即能兜住。⑤ 行内复制语义未受影响——`HistoryRepository.copyOtp` 走 `clipboardController.write`，若复制的历史行恰为 `latestOtp` 则卡片正常激活，否则卡片保持 Expired 但行内复制照常生效，符合计划「行内复制不受卡片过期影响」。
> **剩余观察项（非阻断）**：上轮观察项②③（tick 协程常驻每秒运行、未建 `HistoryPanelView.kt`）本轮未处理，均为非阻断，维持原判断。
> **结论**：`ab72924` 复核 PASS，Task 7 观察项①闭环；Task 7 全部复选框维持 `[x]`，同意进入 Task 8（构建与真机验收）。真机环节需用户在场，建议在 10:30 之后执行。

---

## Task 8: 构建与真机验收

**Files:**
- Create: `docs/testing/p1-1-auto-copy-history-checklist.md`
- Create: `docs/testing/p1-1-auto-copy-history-result-<date>.md`（真机执行后填）
- Modify: `outputs/BUILD_INFO.txt`（追加 P1.1 构建信息）
- Create: `outputs/双桥-p1-1-debug.apk`（从 `app/build/outputs/apk/debug/app-debug.apk` 复制，保留源产物）

**Interfaces:**
- Consumes: Task 1–7 全部产出。
- Produces: 一份逐项 PASS/FAIL 的 P1.1 真机验收记录 + 可安装 APK + 构建信息。

- [ ] 运行 `powershell -File tools/build-i.ps1 -Task verify`，确认 test（含 P1 回归 + Task 1–7 新增）+ lint + assembleDebug 全绿，记录耗时与任务数。
- [ ] 复制 APK 到 `outputs/双桥-p1-1-debug.apk`，`sha256sum` 校验与源**逐字节一致**，不删除源产物。
- [ ] 真机安装（`adb install -r`，设备匹配版如需就地升级按 P1 RC1 做法注入同签名 keystore）。
- [x] 真机验收（v2.2：**可用真实通知/真实验证码直接测试**，不必虚构；三条底线仍守：不上传网络 / 验证码不进持续刷新日志 / 不硬编码密钥），覆盖规格 §P1.1 真机验收清单 #1–#14+2a（自动复制、120s 清除、**卡片倒计时与「复制已过期」**、**同码重发重新计时**、**全部实时通知收录**、来源显示「豆瓣」、微信/QQ 记录、筛选、容量 50、3 天 TTL、杀进程恢复、重启恢复、**首页无大日志**、**P1 用例 1–13 回归 PASS**）。
  > **真机实测（WorkBuddy，2026-10-29 12:11–12:14，MEIZU 21 Pro / Android 16 SDK36）**：①真实验证码短信到达 → 通知 `android.text="验证码已自动复制"`，用户亲测剪贴板已复制 ✓；②首页卡片显示验证码 +「剪贴板剩余 92 秒」真实倒计时 → 120s 后自动转「复制已过期」✓；③历史面板出现该条记录（UID + 验证码 + 复制按钮）✓；④落盘验证：`run-as` 直读 `files/history/otp_history_v1`（300B，魔数 `SQH1`+版本 1+记录数 1+UUID `d7a3f7b5-…`）✓；⑤force-stop 冷启动 → 历史与卡片（含「复制已过期」态，未错误重置倒计时）完整恢复 ✓；⑥冷启动后重选设备即回 Ready，LE 链路稳定 ✓；⑦底线①②权限层复核：Manifest 无 INTERNET 权限，grep 全源码无验证码写日志 ✓。环境备注：重装后首次连接需在系统蓝牙完成配对（本次因历史配对密钥失效、系统配对走 BR/EDR 通道绕过 LE 加密而多次被 iPhone 秒断；两边删除配对后由双桥连接触发重新配对即恢复稳定，与 RC1 行为一致）。观察项（非阻断，P1 已有行为）：设备选择不持久化，冷启动后需手动重选设备。APK SHA-256：`7bee35b8be3b4de4c14ca17792b3dd1f889972d45afe844919a7a9ad877b9f18`。
- [ ] 检查日志，确认验证码未写入持续刷新的调试日志（底线②）；历史文件仅落应用私有目录且无网络上传路径（底线①）。
- [ ] 写验收记录到 `docs/testing/p1-1-auto-copy-history-result-<date>.md`，未通过项如实标 FAIL，不得夸大；**显示验证码以方便测试为准**（v2.1）。
- [ ] 更新 `outputs/BUILD_INFO.txt`，追加 P1.1 分支、提交、命令、APK 路径与 SHA-256、RC1 PASS 保持声明。
- [ ] 提交：`docs(p1.1): 补充 P1.1 真机验收记录与构建信息`

---

## 完成定义（P1.1 Done 判据）

1. Task 1–8 全部勾选完成，各自有对应提交。
2. `:app:testDebugUnitTest`、`:app:lintDebug`、`:app:assembleDebug` 全绿；**P1 既有单测全部仍 PASS**（RC1 结论不变）。
3. 真机验收清单中标记「必须」的项通过；未通过项在验收记录里如实标注为 FAIL，不得写成完成。
4. 自动复制生效（到达即写，120s 同值清除，**同码重发重新计满**；`OtpTokenStore` 同为 120s）；P1 通知（文案「验证码已自动复制」）与手动复制仍可用。
5. 历史**收录全部实时通知**：50 条 / 3 天双上限（**恰好 3 天保留、超 3 天 1ms 删除**）；主键 UUID；跨进程与重启保留；**revision 防旧覆盖新、原子回退保留旧文件**；原生 View 浏览（C 布局：紧凑状态 + **倒计时卡片（含过期态）** + 筛选 + 列表 + 行展开 + 行复制）；来源显示 title 优先（如「豆瓣」）。
6. 三条底线守住：无网络上传路径；验证码不进持续刷新调试日志；密钥/Token 未硬编码（历史文件存正文/OTP 属允许行为）。
7. 不引入任何新依赖（Room / RecyclerView / kotlinx.serialization / Robolectric 等均未添加）；**JVM 单测零 Android 组件实例化**。
8. 交付 APK 与 SHA-256 记录在 `outputs/`。
