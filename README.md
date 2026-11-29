[中文](README.md) | [English](README.en.md)

# 双桥 ShuangQiao

> ## 让 iPhone 的通知，自动同步到你的第二台手机
>
> iPhone 收到的短信验证码与 App 通知，会实时出现在你的第二台手机（Android）上，验证码支持一键复制。
> 实现方式是 **本地蓝牙 ANCS 直连**：直接使用 iOS 系统自带的 Apple Notification Center Service，
> iPhone 端**无需安装任何 App**、无需越狱；数据**不出本机**——不经服务器、不经互联网、不上云。

---

## 名称说明

| 名称 | 出现位置 | 含义 |
|---|---|---|
| **双桥 / ShuangQiao** | 项目名（GitHub 仓库 `mrbigsmileeee/shuangqiao`） | 在 iPhone 与第二台手机之间架起一座「通知之桥」：iPhone 是通知来源，Android 是接收端 |
| **双机验证码** | Android App 显示名（`app_name`） | 用户在桌面与应用列表看到的名字，突出「双机场景 + 验证码处理」的核心用途 |
| **Dual Phone OTP** | 英文语言包（`values-en`）中的显示名 | 英文系统下的同名应用 |

三者指同一个项目：项目名是「双桥」，装到手机上叫「双机验证码」，英文界面显示为「Dual Phone OTP」。

## 核心特性

- **实时同步**：iPhone 的短信验证码，以及微信、QQ 等 App 的通知，通过本地蓝牙 ANCS 实时转发到 Android。
- **验证码一键复制**：自动识别验证码、点按即复制，Android 13+ 标记为敏感剪贴板。
- **iPhone 零安装**：完全依赖 iOS 系统自带 ANCS，无需在 iPhone 上安装任何 App。
- **数据不出本机**：不经服务器、不经互联网、不写云；应用**无 INTERNET 权限**。
- **隐私底线**：不硬编码、不入库任何密钥或 Token。

## 当前状态

**v0.9.4**（最终交付版本，分支 `codex/ancs-detector`）。

| 项目 | 结果 |
|---|---|
| 单元测试 | 132 套件 / 1145 项通过，0 失败 |
| Lint | 0 Error |
| Release 包 | 正式签名包已完成 |
| 真机验证 | 三星真机完成连接、解绑、重连全链路验证 |

历史发布记录见 [`docs/releases/v0.9.0-rc.md`](docs/releases/v0.9.0-rc.md)。当前交付的真实状态与说明另见项目根目录的交付文档；无 INTERNET 权限、不上传、不硬编码密钥三条隐私底线保持不变。

## 已交付能力

| 能力 | 阶段 | 说明 |
|---|---|---|
| 短信验证码自动复制 + 历史记录 | P1 / P1.1 | 识别验证码、点按复制（Android 13+ 标记为敏感剪贴板）、自动复制、可折叠历史列表、120 秒倒计时过期 |
| 通知转发与验证码处理 | P1 | 微信、QQ 等 App 的实时通知进入**应用内历史列表**；含验证码的通知自动提取并**一键复制**。**当前版本没有 App 白名单设置页面**，无法按 App 开关转发 |
| 无缝连接 / 无感自动连接 | P1.2 | 冷启动记住已配对 iPhone 并自动连接；权限被撤销后重授自动继续；Android 蓝牙关开自动恢复；用户主动断开后同进程不擅自重连；配对失效仅显示「重新配对」 |
| 连接可靠性 | P0.5 | 前台服务保活、蓝牙关闭诚实提示、指数退避重连（封顶 60s）；服务正常路径返回 `START_STICKY`，进程被系统回收后由系统重建 |

**真机验收**：Android 真机（Android 16）逐项通过；iPhone 需将通知「显示预览」设为「始终」才能取到完整正文。

> **规划中（未包含在 v0.9 RC）**：App 通知开关 / 白名单设置页面、更丰富的通知呈现、长时间稳定性与多品牌矩阵、多品牌兼容。

## 目标用户与设备要求

双桥为**双持场景**设计：

- **一部 iPhone + 一部近年中高端 Android 的双持用户**：iPhone 作为通知来源，Android 作为接收与验证码处理端。

> **当前版本仅支持 iPhone → Android 单向转发，不支持双安卓互传。**

产品设计**不专门针对特别低端机型做专项优化**。在低端设备上可能出现蓝牙不稳定、后台保活弱、转发延迟等情况，属预期边界，不在 v0.9 的质量保证范围内。开发与真机验收以**中高端安卓真机**（如本次验收所用的 Android 16 旗舰）为基准。

| 端 | 要求 |
|---|---|
| Android 最低可装 | Android 8.0（`minSdk 26`，API 26） |
| 官方推荐 / 优化聚焦 | 近年中高端安卓（Android 12+，BLE 稳定、后台保活能力强） |
| iPhone 侧 | 依赖 iOS 系统自带 ANCS，无需越狱、无需安装 App |

## 隐私与安全

- 仅通过 iOS 系统自带的 **ANCS（Apple Notification Center Service）** 接收通知，iPhone 端零 App。
- 数据不出本机：不经服务器、不经互联网、不写云。
- **历史记录**保存在应用私有目录，含完整通知正文与验证码，最多 **50 条**、最长保留 **3 天**，仅本机可见、**绝不上传网络**；当前版本**没有「关闭历史记录」的设置开关**。
- 为实现自动回连，应用会在本机保存**已配对 iPhone 的蓝牙地址（MAC）**，仅存本机、不上传。
- 不硬编码 / 不入库任何密钥、Token；不申请位置权限、通知监听权限与网络权限。

## 权限说明

- **iPhone 侧**：在「设置 → 蓝牙」中开启已配对设备的「共享系统通知」类开关；并将通知「显示预览」设为「始终」，否则锁屏下 ANCS 可能只推标题、拿不到正文。
- **Android 侧**：首次打开双桥需授予的**运行时权限只有两项**：

| 权限 | 用途 |
|---|---|
| `BLUETOOTH_CONNECT` | 连接已配对设备 |
| `POST_NOTIFICATIONS` | 展示通知 |

`FOREGROUND_SERVICE_CONNECTED_DEVICE` 属 Manifest 声明与前台服务类型要求，**不是需要用户点击授予的权限**。应用不申请位置权限、通知监听权限与网络权限。

## 快速开始

### 前提

- 一台 Android 手机（Android 8.0+，即 `minSdk 26`；**推荐近年中高端安卓机型**以获得稳定 BLE 与后台保活），已与 iPhone 在**系统蓝牙**中完成配对与「共享系统通知」授权。
- 本机已安装 **JDK 17+** 与 **Android SDK**（`compileSdk = 36`、`targetSdk = 36`）。
- （可选）Gradle 9.8；或直接使用项目内置脚本 / Android Studio。

### 构建

```powershell
# 1) 打包（默认 debug 签名，便于 -r 就地升级）
.\tools\build-i.ps1 -Task build

# 2) 生成可发布包（release 签名，见下方「发布签名」）
.\tools\build-i.ps1 -Task release
#   产物：app\build\outputs\apk\release\app-release.apk
```

`tools/build-i.ps1` 会把 `HOME` / `USERPROFILE` / `TMP` / `TEMP` / `GRADLE_USER_HOME` / `ANDROID_USER_HOME` 等重定向到项目内的 `work\env`，避免污染系统盘；如需自定义 JDK / SDK / Gradle 路径，设置环境变量 **`JAVA_HOME`** / **`ANDROID_HOME`** / **`GRADLE_HOME`** 即可覆盖默认值（默认指向 `I:\Android\...`，仅本机有效）。

> 没有 PowerShell 时，也可在已配置 `JAVA_HOME` / `ANDROID_HOME` 的环境直接运行 `gradle :app:assembleDebug` 或 `assembleRelease`，或导入 Android Studio 构建。建议为仓库生成 `gradle wrapper`，以便他人开箱即构建。

### 发布签名

Release 构建使用独立签名密钥，**不入库**：

1. 生成密钥（RSA 2048，有效期建议 ≥ 25 年）：

   ```bash
   keytool -genkeypair -v -keystore release.keystore -alias shuangqiao_release \
     -keyalg RSA -keysize 2048 -validity 9125 -storetype PKCS12
   ```

2. 在仓库根目录的 **`local.properties`**（已被 `.gitignore` 忽略）中写入：

   ```
   RELEASE_STORE_FILE=/绝对路径/release.keystore
   RELEASE_KEY_ALIAS=shuangqiao_release
   RELEASE_STORE_PASSWORD=********
   RELEASE_KEY_PASSWORD=********
   ```

3. 执行 `.\tools\build-i.ps1 -Task release`（等价 `gradle :app:assembleRelease`），即产出已签名、已 zipalign 的 APK。

> **发布签名参数（文件 / 别名 / 两个口令）必须完整**，缺失或错误时 Release 构建立即失败（fail closed），不会回退到 Debug 签名。

## 目录结构

```
双桥/
├─ app/                      Android 应用（Kotlin）
│  └─ src/main/java/com/shuangqiao/ancsdetector/
│     ├─ ancs/               ANCS 协议层（纯 Kotlin，可单测）
│     ├─ bluetooth/          BLE GATT 传输层
│     ├─ ui/                 权限策略与界面
│     └─ MainActivity.kt / MainViewModel.kt
├─ docs/                     设计与计划、测试清单；docs/releases/ 为对外版本记录
│                            （AGENTS.md / PROJECT_HANDOFF.md 为内部开发文档）
├─ tools/build-i.ps1         构建/验证脚本（首选构建入口）
├─ outputs/                  本地交付产物（APK 等，不进仓库）
└─ work/                     临时文件、Gradle 缓存、构建环境（git 忽略）
```

## 许可证

本项目当前为 **源码可见（Source Available）**，采用 **Business Source License 1.1（BUSL-1.1）**：

- 在 **Change Date 2029-10-29**（或各版本首次公开发布后第四年，以较早者为准）之前，**仅允许非商业用途**（含个人使用）。
- 此后对应版本自动转换为 **Apache License 2.0**。

> **注意：BUSL-1.1 不是 OSI 开源许可证。** 在 Change Date 之前，本项目应称为「源码可见 / Source Available」，不能称为「开源」。BUSL 允许公开源码、修改与再分发，但商业用途受当前 Additional Use Grant 约束，需联系作者获取商业许可。

详见 [`LICENSE`](LICENSE)。

## 贡献

欢迎 Issue 与 PR。开发规则与阶段计划见 [`AGENTS.md`](AGENTS.md) 与 [`PROJECT_HANDOFF.md`](PROJECT_HANDOFF.md)；每阶段功能须真机验收，未真机验证的功能不得称为「已完成」。
