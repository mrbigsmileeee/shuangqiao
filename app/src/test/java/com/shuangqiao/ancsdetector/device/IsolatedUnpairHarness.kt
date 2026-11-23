package com.shuangqiao.ancsdetector.device

/**
 * 隔离测试的**强制假端口注入边界**（Codex v9 隔离集成批复核·测试基础设施决定）。
 *
 * Codex 指出：仅靠源码搜索"没有调用 removeBond"不足以证明未来所有测试配置都不会
 * 走到真实路径。因此这里把约束做成**编译期类型封闭**：
 * - [fakePort] 的声明类型是具体类 [FakeUnpairEffectPort]，不是 [UnpairEffectPort] 接口；
 * - 构造函数不提供任何接受 [UnpairEffectPort] 的重载，反射断言会检查这一点；
 * - 编排器一律经 [coordinator] / [coordinatorOver] 创建，端口永远是这个假实现。
 *
 * 于是任何未来测试若想把真实端口塞进隔离配置，必须先改这个夹具的类型签名，
 * 而 [assertInjectionBoundary] 会立即失败；不是"碰巧没有搜到 removeBond"。
 *
 * **证据边界（Codex 本轮明确，不得夸大）**：
 * 本夹具只能证明「**经它构造的** JVM 测试」采用假端口；不能仅凭它证明未来所有
 * Android 测试配置都绝不可能触及旧的真实路径。生产旧路径
 * `MainViewModel.unpairDevice → BondRemover.removeBond` 目前仍在、尚未接线。
 * instrumentation 侧必须另行建立同等强制边界，见 `I:\WorkBuddy\android-isolation\PLAN.txt`。
 * 源码扫描在本批只作为补充证据，不作为唯一证明。
 */
class IsolatedUnpairHarness(
    val fakePort: FakeUnpairEffectPort = FakeUnpairEffectPort(),
) {
    val backend: FailingStringPreferences = FailingStringPreferences()

    fun store(): UnpairStateStore = PreferencesUnpairStateStore(backend)

    fun coordinator(): UnpairTransactionCoordinator =
        UnpairTransactionCoordinator(store(), fakePort)

    fun coordinatorOver(store: UnpairStateStore): UnpairTransactionCoordinator =
        UnpairTransactionCoordinator(store, fakePort)

    /** 重建：新的 Store 实例与编排器实例，端口仍是同一个强制注入的假实现。 */
    fun rebuiltCoordinator(): UnpairTransactionCoordinator =
        UnpairTransactionCoordinator(PreferencesUnpairStateStore(backend), fakePort)

    fun legacyGate(): RecoveryRecordGate =
        RecoveryRecordGate(PreferencesPendingBondRemovalStore(backend), fakePort)

    /**
     * 类型级不变量：所有公开构造入口的参数里都不许出现可注入任意实现的
     * [UnpairEffectPort] 接口；端口参数只能是具体假实现。
     */
    fun assertInjectionBoundary() {
        val declared = IsolatedUnpairHarness::class.java.declaredConstructors
            .flatMap { it.parameterTypes.asSequence() }
            .toSet()
        check(!declared.contains(UnpairEffectPort::class.java)) {
            "isolated harness must not accept the UnpairEffectPort interface"
        }
        check(declared.contains(FakeUnpairEffectPort::class.java)) {
            "isolated harness must accept only the concrete FakeUnpairEffectPort"
        }
        check(UnpairEffectPort::class.java.isAssignableFrom(FakeUnpairEffectPort::class.java)) {
            "fake port must implement the port interface"
        }
    }
}
