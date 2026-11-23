# AGENTS.md — 双桥（ShuangQiao）

本目录是 **双桥** 项目：把 iPhone 的短信/验证码通知与指定 App 通知，通过**本地蓝牙 ANCS** 转发到 Android，并支持验证码一键复制。

## 接手前必读

1. **先读 `PROJECT_HANDOFF.md`**（同目录），它包含产品定位、技术架构、模块拆分、阶段计划、验收标准与风险。
2. 再读 `docs/superpowers/specs/` 与 `docs/superpowers/plans/` 下的最新设计和实施计划。
3. 然后检查仓库状态（`git log` / `git status`），列出分阶段计划，再动代码。

## 硬性约束

- **第一版只做 iPhone ANCS 通知 → Android**：短信/验证码一键复制、微信/QQ 等指定 App 通知转发。
- **不做**：电话音频、文件互传、云同步、iOS App。
- **禁止写入 C 盘**：所有工程文件、Gradle 缓存、Android 用户目录、临时文件一律落在 I 盘。工具需要临时目录时改用本项目 `work/`。
- **产物落位**：新的交付产物写入本项目 `outputs/`；临时文件写入本项目 `work/`。不要散落到根目录。
- **分工**：纯代码开发、代码修改与测试由 **Codex** 完成；文档/表格/图表等本机落地继续交给 **WorkBuddy**（经 codex-bridge 通道）。
- **敏感信息**：不得硬编码、写入文档或提交 Git —— 通知正文、验证码、联系人、共享密钥、证书私钥、Token、IP。
- **验收纪律**：每阶段必须真机验证；**不得把未真机验证的功能称为已完成**。
- **最小改动**：一次只推进一个计划任务，改动范围与计划保持一致。

## 当前状态

- 里程碑：**P0 ANCS 连接探测器已真机验证通过**（2026-10-27，Codex 独立复核后正式签收）。
- 分支：`codex/ancs-detector`。
- **仓库当前 HEAD：`dbc7198`**（`build: add I-drive verification script`，仅新增构建脚本，未改应用源码）。
- **APK 应用源码提交：`c0520bc`**（`feat: add bonded device detector UI`）。
  两者不同：`dbc7198` 只增加 `tools/build-i.ps1`，**不改变 APK 内容**，APK 哈希保持 `63720b6a…a6cd`。
- 自动化检查通过：`:app:testDebugUnitTest`、`:app:lintDebug`、`:app:assembleDebug`
  （推荐统一走 `.\tools\build-i.ps1 -Task verify`）。
- 产物：`outputs/双桥-ancs-detector-debug.apk`（SHA-256 见 `outputs/BUILD_INFO.txt`）。
- 真机结论：状态可依次迁移到 `Ready`；iPhone 通知能产生原始 ANCS 事件；断开可重连；
  无内容持久化；无崩溃、无 GATT 133。
- **未完成（属 P1/P2/P3，不得称为已完成）**：
  - P0 阶段仍待用户配合的探索项：短信/微信/QQ 具体来源确认（E1/E4/E6）。
  - P1：Control Point 取属性、Data Source 分片重组、OTP 识别、一键复制、通知展示。
  - 连接可靠性：蓝牙关闭感知、自动重连退避、最小前台服务（P1 Task 4）。
  - P2/P3：App 白名单与过滤、通知历史、前台服务完整形态、开机自启。
- P1 设计与计划已就绪：`docs/superpowers/specs/2026-10-27-p1-sms-otp-design.md`、
  `docs/superpowers/plans/2026-10-27-p1-sms-otp.md`。**动手前先读这两份**，
  其中已按 Apple ANCS Specification 纠正旧交接文档的三处协议错误。
