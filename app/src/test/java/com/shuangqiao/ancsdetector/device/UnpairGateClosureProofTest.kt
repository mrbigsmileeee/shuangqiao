package com.shuangqiao.ancsdetector.device

import com.shuangqiao.ancsdetector.bluetooth.AncsTransport
import com.shuangqiao.ancsdetector.bluetooth.AncsTransportEvent
import com.shuangqiao.ancsdetector.bluetooth.ConnectionRepository
import com.shuangqiao.ancsdetector.bluetooth.ReconnectBackoff
import com.shuangqiao.ancsdetector.bluetooth.RetryHandle
import com.shuangqiao.ancsdetector.bluetooth.RetryScheduler
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「解绑执行闸门已按用户授权打开，四层过闸结构仍完整」的**可复算证明**（源码策略 + JVM 行为）。
 *
 * 背景：闸门曾关闭，本文件原为"证明闸门值与所有执行路径都关闭"。用户（设备主人）已于
 * 2026-11-15 在充分知情（删除系统配对不可逆、会删掉当前已连上的 iPhone）后明确授权开放，
 * 闸门据此置为 true。本文件同步改为证明"开放态下端口按真实契约执行、四层闸门结构仍在"，
 * 防止开放时顺手删掉闸门结构或把多态返回值合并成布尔。
 *
 * 本文件能证明什么：
 *  - 运行时：[UnpairFeatureGate] 常量与两个函数都返回 true；
 *  - 运行时：闸门打开后 [ProductionUnpairPort] 三个副作用入口按真实契约执行——取不到适配器时
 *    requestRemoval 返回 [RemovalRequestOutcome.NOT_CALLED]（JVM 假依赖，无真实适配器，
 *    不走 removeBond）；复核通过时 forgetDevice 真正清记忆/停服务并返回 [ForgetOutcome.FORGOTTEN]；
 *    无当前目标时 restoreConnection 返回 [RestoreOutcome.SKIPPED_NEWER_WISH]；注入探针如实计数；
 *  - 源码策略：界面 / Activity / ViewModel / 端口四层入口的闸门都在任何系统动作之前；
 *  - 源码策略：生产 main 中没有绕过闸门直达 [com.shuangqiao.ancsdetector.bluetooth.BondRemover]
 *    的 `removeBond` 调用点（唯一的调用与唯一的反射都在受控文件内）。
 *
 * **本文件不能证明什么（必须连同取证报告一起读）**：
 *  1. 源码文本断言只针对**当前工作树源码**，且只剥离整行注释、不解析 Kotlin 语法；
 *     不覆盖动态加载、JNI、生成代码、注解处理器产物，也不覆盖编译期之外的任何改写。
 *  2. 它**不证明已装 APK 的运行时**：已装 APK（身份固定的 demo 包）需要另行用 dex/dexdump
 *     静态核对，见报告中的【已装 APK 静态能证明】一栏；二者之间还隔着「工作树源码与 APK
 *     是否同源」的问题，本文件不声称同源。
 *  3. JVM 单测注入的是假依赖（`bluetoothManager = null`、假传输/假调度/假存储），
 *     **不证明真机 Framework 的 `BluetoothDevice#removeBond` 反射行为**，也不证明真机运行时
 *     所有执行路径已被验证；这些一律标为「无法证明/未验证」，不得外推。
 *
 * 边界自检：本文件不读验证码/通知正文、不碰设备、不构包、不改生产源码。
 */
class UnpairGateClosureProofTest {

    // ---------------------------------------------------------------- 1. 闸门值（运行时）

    /**
     * 与 [UnpairFeatureGateTest] 同义；作为本证明链的运行时前提重新钉一次，
     * 不重复造等价测试类：绊线测试负责"谁把它改回 false 就变红"，这里负责"整份证明从 true 出发"。
     */
    @Test
    fun gateConstantAndBothFunctionsAreTrueAtRuntime() {
        assertTrue("REAL_UNPAIR_ENABLED 必须为 true（用户已授权开放）", UnpairFeatureGate.REAL_UNPAIR_ENABLED)
        assertTrue("entryVisible() 必须为 true", UnpairFeatureGate.entryVisible())
        assertTrue("executionAllowed() 必须为 true", UnpairFeatureGate.executionAllowed())
    }

    // ---------------------------------------------------------------- 2. 四层入口（源码策略）

    /**
     * 四个层级入口的闸门分支都位于任何系统动作之前（源码结构断言，与开关当前值无关：
     * 开放后闸门分支仍在，只是不再提前 return）。
     *
     * 层级 ①②③ 及「端口里 executionAllowed() 正好 3 处」已由
     * `MainActivitySourcePolicyTest.real unpair is authorized and gated across entry orchestration and execution layers`
     * 用源码策略覆盖（:277-323），此处不重复造同样的断言，只补它没覆盖的一点：
     * 三个副作用入口的**闸门分支都位于各自方法体最前、且立即 return**，
     * 而不是先做副作用再检查、也不是「检查完继续往下走」。
     */
    @Test
    fun allFourLayerEntriesAreGuardedBeforeAnySystemTouch() {
        val activity = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()
        val viewModel = sourceFile("java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()
        val port = sourceFile("java/com/shuangqiao/ancsdetector/device/ProductionUnpairPort.kt").readText()

        // ① 界面层：长按入口整体装在 entryVisible() 内；闸门值决定它是否安装（现为打开）。
        val entryGate = activity.indexOf("if (UnpairFeatureGate.entryVisible())")
        val longPress = activity.indexOf("row.setOnLongClickListener {")
        assertTrue("必须存在 entryVisible() 闸门", entryGate >= 0)
        assertTrue("长按入口必须紧跟在 entryVisible() 闸门内",
            longPress > entryGate && longPress - entryGate < 200)

        // ② Activity 层：performRemoveBond 在发请求前过闸（失败对话框重试会绕过本层，
        //    但会被 ③ 的 requestUnpair 闸门接住，这正是多层冗余的意义）。
        val perform = methodBody(activity, "private fun performRemoveBond", "private fun renderUnpairResult")
        val performGate = perform.indexOf("UnpairFeatureGate.executionAllowed()")
        val request = perform.indexOf("viewModel.requestUnpair(")
        assertTrue("performRemoveBond 必须过闸", performGate >= 0)
        assertTrue("performRemoveBond 闸门必须先于 requestUnpair", request > performGate)

        // ③ 业务层：requestUnpair 拒收早于 tryEnter；unpairDevice 在碰 coordinator 之前返回 REFUSED。
        val reqStart = viewModel.indexOf("fun requestUnpair(address: String)")
        val reqGate = viewModel.indexOf("UnpairFeatureGate.executionAllowed()", reqStart)
        val tryEnter = viewModel.indexOf("unpairGate.tryEnter()", reqStart)
        assertTrue("requestUnpair 必须过闸且早于并发门闩", reqGate > reqStart && tryEnter > reqGate)
        val unpairStart = viewModel.indexOf("suspend fun unpairDevice")
        val orchestrationGate = viewModel.indexOf("UnpairFeatureGate.executionAllowed()", unpairStart)
        // 复审 201645：编排抽到共享 UnpairDriver，MainViewModel 构造 driver 并调 run。
        val driverRun = viewModel.indexOf("driver.run(", unpairStart)
        assertTrue("unpairDevice 必须过闸且早于共享 driver 编排",
            orchestrationGate > unpairStart && driverRun > orchestrationGate)
        assertTrue("闸门关闭分支内 unpairDevice 直接给 REFUSED（不写恢复依据、不碰系统；结构断言，与当前开关值无关）",
            viewModel.substring(orchestrationGate, driverRun).contains("UnpairRunOutcome.REFUSED"))

        // ④ 执行层：三个副作用入口各自在方法体最前过闸并立即 return（结构断言）。
        assertGateFirstInBody(
            methodBody(port, "override fun requestRemoval", "override fun readBond"),
            "requestRemoval",
        )
        assertGateFirstInBody(
            methodBody(port, "override fun forgetDevice", "override fun restoreConnection"),
            "forgetDevice",
        )
        assertGateFirstInBody(
            methodBody(port, "override fun restoreConnection", null),
            "restoreConnection",
        )
        // readBond 是唯一不过闸的入口：只读配对状态，不产生系统副作用，刻意不套闸门，
        // 如实标注，不要把它当漏洞「修」成过闸（见 readBondIsReadOnlyAndIntentionallyUngated）。
        assertEquals("端口内 executionAllowed() 必须正好 3 处",
            3, Regex("UnpairFeatureGate\\.executionAllowed\\(\\)").findAll(port).count())
    }

    // ---------------------------------------------------------------- 3. 端口返回值与副作用（运行时行为）

    /**
     * 真正实例化 [ProductionUnpairPort] 并注入副作用探针，验证闸门按用户授权打开后端口按真实契约执行：
     *  - requestRemoval：闸门放行，但本 JVM 测试注入 `bluetoothManager = null`（无适配器），
     *    因此仍返回 [RemovalRequestOutcome.NOT_CALLED]。注意这与闸门关闭时的 NOT_CALLED 来源不同：
     *    现在是"取不到适配器"，不是"闸门拦下"。四态返回值仍是四态，不合并成布尔。
     *  - forgetDevice：闸门放行，重新核对目标/意愿通过后，真正执行清记忆 / 停服务 / 停连接，
     *    返回 [ForgetOutcome.FORGOTTEN]，注入探针如实计数（不再断言"零副作用"）。
     *  - restoreConnection：闸门放行，但当前无活动连接目标，按契约返回
     *    [RestoreOutcome.SKIPPED_NEWER_WISH]，不发起连接。
     *
     * 诚实边界：这里注入的是假依赖（`bluetoothManager = null`、假传输/假调度/假存储），
     * 不证明真机 Framework 的 `BluetoothDevice#removeBond` 反射行为；removeBond 在 JVM 里
     * 因没有真实适配器而根本不会走到，真机执行与时序一律标为「无法证明/未验证」。
     */
    @Test
    fun productionPortExecutesRealContractWhenGateOpened() {
        val probe = SideEffectProbe()
        val port = productionPort(probe)
        val address = "AA:BB:CC:DD:EE:FF"

        val removal = port.requestRemoval(address, 1L)
        val forget = port.forgetDevice(address, 1L, 0L)
        val restore = port.restoreConnection(address, 1L, 0L)

        // 闸门已放行；这里 NOT_CALLED 只因无适配器（假依赖），不是闸门拦下，也不是谎称"没执行"。
        assertEquals("无适配器时 requestRemoval 必须报 NOT_CALLED（系统一次都没被调用）",
            RemovalRequestOutcome.NOT_CALLED, removal)
        assertTrue("requestRemoval 不得用 UNKNOWN/ACCEPTED 冒充『可能已提交/已被接受』",
            removal != RemovalRequestOutcome.UNKNOWN && removal != RemovalRequestOutcome.ACCEPTED)

        // 闸门放行 + 目标/意愿复核通过 → 真正执行副作用并返回 FORGOTTEN（五态如实，不合并布尔）。
        assertEquals("复核通过时 forgetDevice 必须报 FORGOTTEN", ForgetOutcome.FORGOTTEN, forget)
        assertTrue("FORGOTTEN 是真实执行结果，不得与 SKIPPED_*/FAILED/ABSENT 混为一谈",
            forget != ForgetOutcome.SKIPPED_TARGET_CHANGED &&
                forget != ForgetOutcome.SKIPPED_WISH_CHANGED &&
                forget != ForgetOutcome.FAILED &&
                forget != ForgetOutcome.ABSENT)

        // 闸门放行 + 当前无活动连接目标 → SKIPPED_NEWER_WISH（不是"已连接/已接管"）。
        assertEquals("无当前连接目标时 restoreConnection 必须报 SKIPPED_NEWER_WISH",
            RestoreOutcome.SKIPPED_NEWER_WISH, restore)
        assertTrue("restoreConnection 不得用 ALREADY_CONNECTED/TAKEN_OVER 冒充已处理",
            restore != RestoreOutcome.ALREADY_CONNECTED &&
                restore != RestoreOutcome.TAKEN_OVER &&
                restore != RestoreOutcome.FAILED)

        // forgetDevice 真实副作用：清设备记忆、停前台服务、停连接尝试（transport.close）各一次。
        assertEquals("清设备记忆必须真实发生一次", 1, probe.storeClearCalls)
        assertEquals("停前台服务必须真实发生一次", 1, probe.stopServiceCalls)
        assertEquals("停连接尝试（transport.close）必须真实发生一次", 1, probe.transportCloseCalls)
        assertEquals("不得写设备记忆", 0, probe.storeSaveCalls)
        assertEquals("无连接目标时不得发起连接", 0, probe.transportConnectCalls)
        assertEquals("不得排重连调度", 0, probe.schedulerCalls)
    }

    // ---------------------------------------------------------------- 4. 无绕过调用点（源码策略）

    /**
     * 生产 main 中没有绕过 [UnpairFeatureGate] 直达 `removeBond` 的调用点。
     *
     * **断言的局限（Codex 21:03）**：这只是对「当前工作树源码文本」的扫描，
     * 只剥离整行 `//` 与以星号开头的 KDoc 行、不解析 Kotlin 语法，不覆盖动态加载、JNI、
     * 注解处理器/代码生成产物，也**不能证明已装 APK 运行时**（dex 里的方法调用与
     * Framework 反射行为须另证）。若工作树与交付 APK 不同源，本断言对交付包不成立。
     */
    @Test
    fun noProductionSourceBypassesTheGateToCallRemoveBond() {
        val main = mainSourceRoot()
        val ktFiles = main.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
        assertTrue("必须能扫描到生产源码目录", ktFiles.size > 10)

        val callers = ktFiles.filter { codeOnly(it.readText()).contains("BondRemover.removeBond(") }
        assertEquals("生产 main 中只有 ProductionUnpairPort.kt 能调用 BondRemover.removeBond",
            listOf("ProductionUnpairPort.kt"), callers.map { it.name })

        val reflectors = ktFiles.filter { codeOnly(it.readText()).contains("getMethod(\"removeBond\")") }
        assertEquals("生产 main 中只有 BondRemover.kt 能反射 removeBond",
            listOf("BondRemover.kt"), reflectors.map { it.name })

        for (f in ktFiles) {
            if (f.name == "BondRemover.kt") continue
            val code = codeOnly(f.readText())
            assertFalse("${f.name} 不得出现反射调用 removeBond",
                code.contains("getMethod(\"removeBond\")"))
            assertFalse("${f.name} 不得出现动态类装载", code.contains("Class.forName"))
        }
    }

    // ---------------------------------------------------------------- 5. 只读入口（如实标注）

    /** [ProductionUnpairPort.readBond] 是只读、刻意不过闸；如实钉住，不要误当漏洞修复。 */
    @Test
    fun readBondIsReadOnlyAndIntentionallyUngated() {
        val port = sourceFile("java/com/shuangqiao/ancsdetector/device/ProductionUnpairPort.kt").readText()
        val body = methodBody(port, "override fun readBond", "override fun forgetDevice")
        assertTrue("readBond 只读单设备 bondState", body.contains("adapter.getRemoteDevice"))
        assertTrue("readBond 读配对状态", body.contains("bondState"))
        assertFalse("readBond 不产生系统副作用，刻意不套闸门", body.contains("executionAllowed()"))
        assertFalse("readBond 绝不调用真实解绑", body.contains("BondRemover.removeBond"))
    }

    // ---------------------------------------------------------------- 辅助

    /** 记录所有可注入副作用；构造期由 ConnectionRepository.init 调用的 setEventListener 不计数。 */
    private class SideEffectProbe {
        var transportConnectCalls = 0
        var transportCloseCalls = 0
        var schedulerCalls = 0
        var storeClearCalls = 0
        var storeSaveCalls = 0
        var stopServiceCalls = 0
    }

    private fun productionPort(probe: SideEffectProbe): ProductionUnpairPort {
        val repository = ConnectionRepository(
            transport = object : AncsTransport {
                override fun setEventListener(listener: (AncsTransportEvent) -> Unit) {
                    // ConnectionRepository.init 会在构造期调用一次；这是构造行为，不是解绑副作用。
                }
                override fun connect(deviceAddress: String): Result<Unit> {
                    probe.transportConnectCalls++
                    return Result.success(Unit)
                }
                override fun close() {
                    probe.transportCloseCalls++
                }
            },
            backoff = ReconnectBackoff(),
            retryScheduler = RetryScheduler { _, _ ->
                probe.schedulerCalls++
                object : RetryHandle {
                    override fun cancel() = Unit
                }
            },
        )
        return ProductionUnpairPort(
            bluetoothManager = null,
            repository = repository,
            lastDeviceStore = object : LastDeviceStore {
                override fun read(): SavedDevice? = null
                override fun save(device: SavedDevice) {
                    probe.storeSaveCalls++
                }
                override fun clear() {
                    probe.storeClearCalls++
                }
            },
            stopConnectionService = { probe.stopServiceCalls++ },
        )
    }

    private fun sourceFile(relativePath: String): File {
        val moduleRelative = File("src/main/$relativePath")
        return if (moduleRelative.exists()) moduleRelative else File("app/src/main/$relativePath")
    }

    private fun mainSourceRoot(): File =
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    /** 取两个标记之间的方法体；endMarker 为 null 时取到文件末尾。 */
    private fun methodBody(src: String, startMarker: String, endMarker: String?): String {
        val start = src.indexOf(startMarker)
        assertTrue("必须能找到 $startMarker", start >= 0)
        val end = endMarker?.let { src.indexOf(it, start) }?.takeIf { it > start } ?: src.length
        return src.substring(start, end)
    }

    private fun assertGateFirstInBody(body: String, label: String) {
        val gate = body.indexOf("UnpairFeatureGate.executionAllowed()")
        assertTrue("$label 必须过闸", gate >= 0)
        assertTrue("$label 闸门必须位于方法体最前", gate < 500)
        assertTrue("$label 闸门分支必须立即 return，而不是继续往下走（结构断言）",
            body.substring(gate, minOf(body.length, gate + 200)).contains("return"))
    }

    /** 剥离整行注释；文本扫描不解析 Kotlin 语法，局限见类 KDoc 与各测试注释。 */
    private fun codeOnly(src: String): String = src.lines().filterNot {
        val t = it.trimStart()
        t.startsWith("//") || t.startsWith("/*") || t.startsWith("*")
    }.joinToString("\n")
}
