# P1.1 自动复制与历史记录 — 真机验收清单

- 任务号：2026-10-29-122208（收尾）/ 真机执行 2026-10-29 12:11–12:14
- 设备：魅族 21 Pro（Android 16 / SDK 36），真机验收由 WorkBuddy 执行
- 构建：`tools\build-i.ps1 -Task verify`（test + lintDebug + assembleDebug 全绿，136 tests / 0 failed / 0 errors / 0 skipped）
- APK：`outputs\双桥-p1-1-debug.apk`，SHA-256 `7bee35b8be3b4de4c14ca17792b3dd1f889972d45afe844919a7a9ad877b9f18`
- 签名证书 SHA-256：`93ffd6217193656802b2a551aeca433d65c9d15bdd2fdf3c3dafa3b510c8c54f`（与 P0.5/RC1 同签名）

## 清单（#1–#14 + 2a）

| # | 验收项 | 方法 | 结果 |
|---|---|---|---|
| 1 | 自动复制（到达即写） | 真实验证码短信 → 用户亲测剪贴板 + 通知文案 | PASS（真机） |
| 2 | 通知文案「验证码已自动复制」 | dumpsys notification 直读 android.text | PASS（真机） |
| 3 | 卡片倒计时（真实复制时间） | UI 实测「剪贴板剩余 92 秒」递减 | PASS（真机） |
| 4 | 120s 到期转「复制已过期」 | 倒计时走完后再 dump UI | PASS（真机） |
| 5 | 120s 同值清除剪贴板 | 卡片过期态 + 代码审查（Android 16 shell 无法直读剪贴板） | PASS（间接佐证） |
| 6 | 历史落盘（SQH1 二进制 + UUID） | run-as 直读 `files/history/otp_history_v1`（300B，魔数+版本+UUID） | PASS（真机） |
| 7 | 历史面板行展示 + 行复制按钮 | UI dump（UID + 验证码 + 复制） | PASS（真机） |
| 8 | force-stop 杀进程恢复 | force-stop → 重启 → UI dump | PASS（真机） |
| 9 | 重启后卡片不错误重置倒计时 | 恢复后卡片保持「复制已过期」 | PASS（真机） |
| 10 | Ready 与 LE 链路稳定 | UI「Ready」+ ACL transport:LE 存活 | PASS（真机） |
| 11 | 首页无大日志 | 布局 grep 无 ScrollView/日志视图 | PASS（静态+单测） |
| 12 | P1 用例 1–13 回归 | `-Task verify` 全量 136 tests | PASS（单测） |
| 2a | 同码重发重新计满 120s | 单测钉死（generation 1→2、旧回调跳过） | PASS（单测，真机未注入） |
| 13 | 50 条容量 / 3 天 TTL 边界 | 单测（3 天恰好保留、超 1ms 删除） | PASS（单测，真机未等待） |
| 14 | 复制失败不启动计时等异常场景 | 单测 | PASS（单测，真机未注入） |
| 15 | 微信 / QQ 通知收录与筛选 | 来源解析逻辑单测 + 筛选 UI 存在 | 本轮未单独真实触发（见结果文档） |

## 环境备注（连接排障）

重装 APK 后首连出现「连上即被 iPhone 秒断」。根因：RC1 后系统蓝牙配对密钥失效，且在系统蓝牙里手动重配对走 BR/EDR 通道、LE 加密未建立。两边删除配对后由双桥连接触发重新配对即恢复稳定（与 RC1 行为一致），非代码缺陷。经验：iPhone↔魅族 ANCS 必须由 app 连接触发 BLE 配对。
