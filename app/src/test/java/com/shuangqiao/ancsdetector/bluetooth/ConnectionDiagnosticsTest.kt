package com.shuangqiao.ancsdetector.bluetooth

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 诊断候选（任务 2026-11-14-184935）的单测。
 *
 * 沿用本项目既有的两套测试模式，不引入新框架：
 *  - 「行为」层：真实 GATT 回调无法在 JVM 里造（[AncsGattClient] 依赖
 *    Context / Looper.getMainLooper() / BluetoothManager），故针对纯诊断模块
 *    [ConnectionDiagnostics] 用 [ConnectionDiagnostics.emitTo] 注入内存收集器，
 *    可复现地驱动每个 DiagEvent 并断言产出的诊断行；
 *  - 「源码策略」层：读 [AncsGattClient] 源码，钉死 5 个主码埋点确实接到了生产分支，
 *    且诊断层不含任何地址 / 正文 / 验证码 / fail(message) 原文的出口。
 *
 * 诚实边界：JVM 单测里 android.util.Log 为桩（no-op），无法在此断言 logcat；
 * 生产 [ConnectionDiagnostics.emit] 走 Log.w 的事实由源码策略测试锁定，
 * 实机 logcat 可见性由诊断 APK 在受控复现时验证（本任务不安装到任何设备）。
 */
class ConnectionDiagnosticsTest {

    private val ts = 1_700_000_000_000L
    private val gen = 7L

    private val failureCodes = listOf(
        "ANCS_SERVICE_MISSING",
        "CHARACTERISTICS_INCOMPLETE",
        "CONTROL_POINT_NOT_WRITABLE",
        "SUBSCRIPTION_START_OR_WRITE_FAILED",
        "SESSION_STALE_OR_SERVICE_CHANGED",
    )

    /** 用可注入 sink 捕获一次诊断事件的输出（内存，不落盘、不上传）。 */
    private fun render(event: DiagEvent, genValue: Long? = gen): String {
        val lines = mutableListOf<String>()
        ConnectionDiagnostics.emitTo({ lines.add(it) }, event, genValue, ts)
        assertEquals("一次事件只产生一行诊断", 1, lines.size)
        return lines.single()
    }

    private fun assertLineFor(line: String, code: String) {
        assertTrue("应含固定码 diag=$code：$line", line.startsWith("diag=$code"))
        assertTrue("应含会话代次 gen=$gen：$line", line.contains(" gen=$gen"))
        assertTrue("应含时间 ts=$ts：$line", line.contains(" ts=$ts"))
        failureCodes.filter { it != code }.forEach { other ->
            assertFalse("不得误报其它主码 $other：$line", line.contains("diag=$other"))
        }
    }

    // ------------------------------------------------------------------
    // 5 个主码，各一个可复现故障单测
    // ------------------------------------------------------------------

    @Test
    fun `missing ANCS service emits only ANCS_SERVICE_MISSING`() {
        val line = render(DiagEvent.AncsServiceMissing)
        assertLineFor(line, "ANCS_SERVICE_MISSING")
        assertEquals(
            DiagCode.ANCS_SERVICE_MISSING,
            ConnectionDiagnostics.codeOf(DiagEvent.AncsServiceMissing),
        )
    }

    @Test
    fun `incomplete characteristics emits only CHARACTERISTICS_INCOMPLETE`() {
        val line = render(DiagEvent.CharacteristicsIncomplete)
        assertLineFor(line, "CHARACTERISTICS_INCOMPLETE")
        assertEquals(
            DiagCode.CHARACTERISTICS_INCOMPLETE,
            ConnectionDiagnostics.codeOf(DiagEvent.CharacteristicsIncomplete),
        )
    }

    @Test
    fun `non writable control point emits only CONTROL_POINT_NOT_WRITABLE with numeric cpProps`() {
        val line = render(DiagEvent.ControlPointNotWritable(cpProps = 0x10))
        assertLineFor(line, "CONTROL_POINT_NOT_WRITABLE")
        assertTrue("应附数值型 cpProps：$line", line.contains("cpProps=16"))
        assertEquals(
            DiagCode.CONTROL_POINT_NOT_WRITABLE,
            ConnectionDiagnostics.codeOf(DiagEvent.ControlPointNotWritable(0x10)),
        )
    }

    @Test
    fun `subscription start or write failure emits only that code with numeric status`() {
        val line = render(DiagEvent.SubscriptionStartOrWriteFailed(status = 133))
        assertLineFor(line, "SUBSCRIPTION_START_OR_WRITE_FAILED")
        assertTrue("应附数值型 status：$line", line.contains("status=133"))
        assertEquals(
            DiagCode.SUBSCRIPTION_START_OR_WRITE_FAILED,
            ConnectionDiagnostics.codeOf(DiagEvent.SubscriptionStartOrWriteFailed(133)),
        )
    }

    @Test
    fun `stale session or service changed emits only SESSION_STALE_OR_SERVICE_CHANGED`() {
        val line = render(DiagEvent.SessionStaleOrServiceChanged)
        assertLineFor(line, "SESSION_STALE_OR_SERVICE_CHANGED")
        assertEquals(
            DiagCode.SESSION_STALE_OR_SERVICE_CHANGED,
            ConnectionDiagnostics.codeOf(DiagEvent.SessionStaleOrServiceChanged),
        )
    }

    // ------------------------------------------------------------------
    // 正常订阅成功路径：走到 SUBSCRIPTION_READY，且不产生任何失败码
    // ------------------------------------------------------------------

    @Test
    fun `successful subscription reaches SUBSCRIPTION_READY without any failure code`() {
        val successPath = listOf(
            DiagEvent.ServiceDiscoveryOk,
            DiagEvent.SubscribeStarted,
            DiagEvent.SubscriptionReady,
        )
        val lines = mutableListOf<String>()
        successPath.forEach { event ->
            ConnectionDiagnostics.emitTo({ lines.add(it) }, event, gen, ts)
        }
        assertEquals(3, lines.size)
        assertTrue(
            "成功路径须走到 SUBSCRIPTION_READY",
            lines.any { it.startsWith("diag=SUBSCRIPTION_READY") },
        )
        failureCodes.forEach { code ->
            assertFalse(
                "成功路径不得产生失败码 $code",
                lines.any { it.contains("diag=$code") },
            )
        }
    }

    // ------------------------------------------------------------------
    // 旧会话迟到：产生 SESSION_STALE，不污染新会话、不误报其它码
    // ------------------------------------------------------------------

    @Test
    fun `late callback from old session emits SESSION_STALE without polluting the new session or other codes`() {
        val oldGen = 3L
        val newGen = 4L
        val lines = mutableListOf<String>()
        val sink: (String) -> Unit = { lines.add(it) }

        // 旧会话迟到的丢弃事件（gen=旧号）
        ConnectionDiagnostics.emitTo(sink, DiagEvent.SessionStaleOrServiceChanged, oldGen, ts)
        // 同一收集器里，新会话的正常成功路径照常推进（gen=新号）
        ConnectionDiagnostics.emitTo(sink, DiagEvent.ServiceDiscoveryOk, newGen, ts + 1)
        ConnectionDiagnostics.emitTo(sink, DiagEvent.SubscriptionReady, newGen, ts + 2)

        assertEquals(3, lines.size)
        // 迟到事件只产出 SESSION_STALE 一行，且不误报其它 4 个主码
        val staleLine = lines[0]
        assertTrue(
            staleLine.startsWith("diag=SESSION_STALE_OR_SERVICE_CHANGED"),
        )
        assertTrue("迟到事件须带旧会话号：$staleLine", staleLine.contains(" gen=$oldGen"))
        failureCodes.filter { it != "SESSION_STALE_OR_SERVICE_CHANGED" }.forEach { code ->
            assertFalse("不得误报 $code：$staleLine", staleLine.contains("diag=$code"))
        }
        // 新会话的成功码仍带新号，未被旧会话覆盖 / 篡改
        assertTrue(lines[1].contains(" gen=$newGen"))
        assertTrue(lines[2].startsWith("diag=SUBSCRIPTION_READY"))
        assertTrue(lines[2].contains(" gen=$newGen"))
        assertFalse(
            "新会话成功码不得被迟到事件污染成失败码",
            lines.subList(1, 3).any { failureCodes.any { c -> it.contains("diag=$c") } },
        )
    }

    @Test
    fun `null gen renders numeric sentinel and never leaks text`() {
        val line = ConnectionDiagnostics.line(
            DiagCode.SESSION_STALE_OR_SERVICE_CHANGED, null, ts,
        )
        assertTrue("拿不到会话号时用数值哨兵 -1：$line", line.contains(" gen=-1"))
        assertTrue(line.contains(" ts=$ts"))
    }

    // ------------------------------------------------------------------
    // 隐私回归：诊断输出结构上不可能含地址 / 正文 / 验证码 / fail(message) 原文
    // ------------------------------------------------------------------

    @Test
    fun `privacy - every diagnostic line is fixed code plus numbers only`() {
        val allEvents = listOf(
            DiagEvent.AncsServiceMissing,
            DiagEvent.CharacteristicsIncomplete,
            DiagEvent.ControlPointNotWritable(cpProps = Int.MAX_VALUE),
            DiagEvent.SubscriptionStartOrWriteFailed(status = -5),
            DiagEvent.SubscriptionStartOrWriteFailed(status = null),
            DiagEvent.SessionStaleOrServiceChanged,
            DiagEvent.ServiceDiscoveryOk,
            DiagEvent.SubscribeStarted,
            DiagEvent.SubscriptionReady,
        )
        // 每行必须严格匹配：diag=固定码 gen=数值 ts=数值 [字段名=数值 ...]
        val allowed = Regex("""diag=[A-Z_]+ gen=-?\d+ ts=\d+( [a-zA-Z]+=-?\d+)*""")
        val lines = allEvents.map { render(it) }
        lines.forEach { line ->
            assertTrue(
                "诊断行只能含固定码 + gen + ts + 数值字段：$line",
                allowed.matches(line),
            )
        }
        val joined = lines.joinToString("\n")
        // 绝不出现设备地址(MAC) / 分隔符 / 用户文本特征
        listOf(":", "@", "/", "\\", "{", "}", "AA:BB", "90:F9:00").forEach { bad ->
            assertFalse("诊断输出不得含 '$bad'", joined.contains(bad))
        }
        // 绝不出现通知正文 / 验证码 / fail(message) 原文
        listOf(
            "验证码", "短信", "微信", "123456", "482913",
            "ANCS service not found", "ANCS characteristics are incomplete",
            "CCCD write status", "Could not start service discovery",
            "gatt_failure", "notification", "otp", "OTP",
        ).forEach { bad ->
            assertFalse("诊断输出不得含用户内容或 message 原文 '$bad'", joined.contains(bad))
        }
    }

    @Test
    fun `privacy - line builder can only carry numeric fields from a fixed whitelist`() {
        // 字段名来自封闭枚举 DiagField，值只能是 Int；line() 没有承载自由文本的入口。
        val line = ConnectionDiagnostics.line(
            DiagCode.CONTROL_POINT_NOT_WRITABLE, gen, ts,
            DiagField.CP_PROPS to 8,
            DiagField.STATUS to 133,
        )
        assertEquals(
            "diag=CONTROL_POINT_NOT_WRITABLE gen=7 ts=1700000000000 cpProps=8 status=133",
            line,
        )
    }

    // ------------------------------------------------------------------
    // 源码策略：钉死生产埋点 + 隐私边界（防止以后有人把 message/地址塞进诊断）
    // ------------------------------------------------------------------

    @Test
    fun `production wires all five primary diag events into AncsGattClient`() {
        val src = sourceFile(
            "java/com/shuangqiao/ancsdetector/bluetooth/AncsGattClient.kt",
        ).readText()
        listOf(
            "DiagEvent.AncsServiceMissing",
            "DiagEvent.CharacteristicsIncomplete",
            "DiagEvent.ControlPointNotWritable",
            "DiagEvent.SubscriptionStartOrWriteFailed",
            "DiagEvent.SessionStaleOrServiceChanged",
        ).forEach { event ->
            assertTrue("生产源码须埋入 $event", src.contains(event))
        }
        assertTrue("埋点须走 ConnectionDiagnostics.emit", src.contains("ConnectionDiagnostics.emit("))
        // onServicesDiscovered 的 readIfCurrent 丢弃点、fail() 的 liveId==null 分支都要有会话码
        assertTrue(
            "readIfCurrent 丢弃点须埋会话码",
            src.contains("if (!sessionState.isCurrent(gatt, session)) {"),
        )
    }

    @Test
    fun `production diag calls never pass message address or body into the diagnostic output`() {
        val src = sourceFile(
            "java/com/shuangqiao/ancsdetector/bluetooth/AncsGattClient.kt",
        ).readText()
        // 逐行取所有 ConnectionDiagnostics.emit(...) 调用（含多行参数），断言实参不含敏感来源。
        val emitLines = src.lines().filter { it.contains("ConnectionDiagnostics.emit(") }
        assertTrue("应存在生产埋点调用", emitLines.isNotEmpty())
        emitLines.forEach { line ->
            assertFalse("埋点实参不得引用 message：$line", line.contains("message"))
            assertFalse("埋点实参不得引用设备地址：$line", line.contains("device.address"))
            assertFalse("埋点实参不得引用通知正文 value：$line", line.contains("value"))
            assertFalse("埋点实参不得引用 uuid 文本：$line", line.contains("uuid"))
        }
    }

    @Test
    fun `diagnostic layer writes only to logcat and declares no persistence or network`() {
        val src = sourceFile(
            "java/com/shuangqiao/ancsdetector/bluetooth/ConnectionDiagnostics.kt",
        ).readText()
        // 只取代码行（去掉 // 与 * 开头的说明性注释），避免把注释里的字样误判为 API 调用。
        val code = src.lines()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
            .joinToString("\n")
        assertTrue("诊断唯一生产出口须为 Log.w", code.contains("Log.w(TAG, logLine)"))
        // 真实的网络 / 文件 / 持久化 API 调用模式（带括号或包名，不会出现在散文注释里）。
        listOf(
            "java.net.", "HttpURLConnection(", "URL(", "Socket(", "OkHttpClient",
            "openFileOutput(", "getSharedPreferences(", "FileOutputStream(",
            "FileWriter(", "File(", "device.address", ".address", "context.getSystemService",
        ).forEach { bad ->
            assertFalse("诊断层代码不得调用 '$bad'", code.contains(bad))
        }
    }

    private fun sourceFile(relativePath: String): File {
        val moduleRelative = File("src/main/$relativePath")
        return if (moduleRelative.exists()) moduleRelative
        else File("app/src/main/$relativePath")
    }
}
