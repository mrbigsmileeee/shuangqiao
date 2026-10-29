# P1.1 自动复制与历史记录 — 真机验收结果（2026-10-29）

- 任务号：2026-10-29-122208（文档收尾）；真机验收执行于 2026-10-29 12:11–12:14
- 执行方：WorkBuddy（真机操作与取证）；编码与单测：Codex（Task 1–8，提交 5a65327 → dc23f44 → f995715 → 93dcab1 → ff77308 → 7773e02 → 042cf75 → ab72924）
- 设备：魅族 21 Pro（Android 16 / SDK 36），iPhone 侧为真实个人设备，验收使用**真实验证码短信**（v2.2 授权：真实验证码可直接测试；显示验证码以方便测试为准）
- 结果文档口径：如实区分 PASS / 单测 PASS（真机未注入）/ 未触发，不夸大。

## 一、构建与产物

| 项 | 值 |
|---|---|
| 构建命令 | `tools\build-i.ps1 -Task verify`（GRADLE_USER_HOME 重定向 work\env，离线缓存，不落 C 盘） |
| 构建结果 | BUILD SUCCESSFUL；136 tests / 0 failed / 0 errors / 0 skipped；lintDebug 通过；assembleDebug 通过 |
| 源码 HEAD | ab72924（feat: 卡片关联剪贴板内容修复） |
| APK 副本 | `outputs\双桥-p1-1-debug.apk`（3,062,031 字节） |
| APK SHA-256 | `7bee35b8be3b4de4c14ca17792b3dd1f889972d45afe844919a7a9ad877b9f18` |
| 一致性校验 | 源产物 / 副本 / 设备端 base.apk（adb pull）三方 SHA-256 完全一致（cmp 逐字节 IDENTICAL） |
| 签名证书 SHA-256 | `93ffd6217193656802b2a551aeca433d65c9d15bdd2fdf3c3dafa3b510c8c54f`（keystore：`work\env\.android\debug.keystore`，与 P0.5/RC1 同签名 → install -r 可就地升级） |
| 版本元数据 | applicationId=com.shuangqiao.ancsdetector，versionCode=1，versionName=0.1.0，minSdk=26，targetSdk=36 |

## 二、真机 PASS 项（实测证据）

1. **自动复制**：另一台手机向 iPhone 发送真实验证码短信（本记录记为 7706）→ ANCS 转发 → 魅族自动写入剪贴板。证据：用户亲测复制成功；`dumpsys notification` 直读通知 `android.text="验证码已自动复制"`。
2. **卡片倒计时与过期态**：首页卡片显示验证码与「剪贴板剩余 92 秒」（真实复制时间起点，非接收时间）；约 120 秒后自动转为「复制已过期」。
3. **历史记录收录**：历史面板出现该条记录（ANCS UID + 验证码 + 行复制按钮）。
4. **历史落盘**：`run-as com.shuangqiao.ancsdetector` 直读 `files/history/otp_history_v1`（300 字节）：魔数 `SQH1` + 版本 1 + 记录数 1 + 长度前缀 + UUID 主键（`d7a3f7b5-c3c3-448e-9f1a-8e22d356cac7`），与 Task 2 序列化设计一致；仅存于应用私有目录。
5. **force-stop 杀进程恢复**：force-stop → 重启 → 历史记录与卡片完整恢复；卡片正确保持「复制已过期」态，未以当前时间错误重置倒计时。
6. **Ready 与 LE 链路稳定**：UI 显示 Ready；`dumpsys bluetooth_manager` ACL 记录 `transport:BT_TRANSPORT_LE` 且持续存活。
7. **三条底线**：
   - ①不上传网络：`AndroidManifest.xml` 无 INTERNET 权限（网络上传路径在权限层不存在）；
   - ②验证码不进持续刷新日志：全源码 grep 无验证码写入 Log；本记录中的验证码为测试时数值，非持续日志；
   - ③密钥/Token 不硬编码：无硬编码密钥（代码审查贯穿 Task 1–8 复核）。

## 三、单测 PASS、真机未单独故障注入/等待

- **同码重发重新计满 120s**：单测钉死（generation 1→2、旧回调 clearCount=0、仅最新回调可清理）；真机本轮未注入第二次同码。
- **50 条容量 / 3 天 TTL 边界**：单测覆盖（恰好 3 天保留、超 1ms 删除）；真机未等待 3 天。
- **复制失败不启动计时**等异常场景：单测覆盖；真机未注入失败。

## 四、本轮未单独真实触发

- **微信 / QQ 通知收录与筛选**：筛选 UI 存在（全部/验证码/微信/QQ），来源解析逻辑（`HistorySourceResolver` 四规则）有单测；本轮未收到真实的微信/QQ 通知进行端到端验证。后续使用中自然覆盖，若需专项验证另行安排。

## 五、环境备注与观察项

- **连接排障**：重装 APK 后首连出现「连上即被 iPhone 秒断」（约 1.5 小时排查）。根因：RC1 后系统蓝牙配对密钥失效，且在系统蓝牙手动重配对走 BR/EDR 通道、LE 加密未建立，iPhone 对未加密的 ANCS 订阅直接断开。两边删除配对后，由双桥 app 连接触发重新配对（BLE 通道）即恢复稳定。**非代码缺陷**。经验：iPhone↔魅族 ANCS 场景必须由 app 连接触发 BLE 配对，系统蓝牙手动配对无效。
- **观察项（非阻断，P1 已有行为）**：设备选择不持久化，冷启动后需手动重选设备并点连接。可列入后续版本优化。

## 六、结论

**P1.1 真机验收 PASS**（自动复制、120s 倒计时与过期、历史收录与落盘、杀进程恢复、Ready 稳定、三条底线全部通过；单测覆盖项全绿；微信/QQ 端到端未单独触发，如实记录）。P1.1 八个 Task 全部完成，建议据此对 P1.1 正式签收。
