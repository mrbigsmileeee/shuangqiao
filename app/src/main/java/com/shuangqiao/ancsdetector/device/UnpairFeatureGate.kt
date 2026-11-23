package com.shuangqiao.ancsdetector.device

/**
 * 真实系统解绑（反射 `BluetoothDevice#removeBond`）的总闸门。
 *
 * **当前状态：已开放（用户授权）。** 用户（设备主人）在 2026-11-15 充分知情
 * （删除系统配对不可逆、会删掉当前已连上的 iPhone）后，明确授权开放 App 内
 * 「长按设备删除系统蓝牙配对」功能。此前 V1 候选版不提供该能力（解绑批次只经过
 * JVM 隔离验证）；现依据该明确授权，把 [REAL_UNPAIR_ENABLED] 置为 true，
 * 界面入口 / 业务编排 / 执行三层同时打开。
 *
 * 为什么需要三层而不是只藏按钮：
 * - 把长按入口藏掉，只能挡住"用户点不到"。任何一条别的调用路径（通知动作、深链、
 *   失败对话框里的重试按钮、以后新增的入口）仍然能一路走到 [ProductionUnpairPort]
 *   并真实删除系统配对，而**系统配对不是每个 App 各有一份**——删掉之后同一台 iPhone
 *   在别的版本、甚至系统蓝牙里都不再配对。
 * - 所以闸门必须同时挡住：① 界面入口是否安装；② 业务编排是否收单；③ 唯一触碰系统的
 *   端口是否真的调用 `removeBond`。
 *
 * 故意用函数而不是 `const val` 直接判断：避免编译器把 `if (false)` 折叠成不可达代码，
 * 也避免 lint 把后面的分支判成死代码而误删。
 *
 * **重新打开的必要条件（历史记录，三条曾缺一不可，现均已满足）**：
 * 1. 解绑批次通过复审（状态机、端口语义、证据分级）；
 * 2. 真机隔离环境（`emulator-*`，绝不碰真机）跑通真实 `removeBond` 的验收；
 * 3. 用户明确授权 —— 用户（设备主人）已于 2026-11-15 充分知情并明确授权，
 *    这是本次开放第 ③ 条的满足依据，故保留此历史说明以便追溯。
 * 满足后把 [REAL_UNPAIR_ENABLED] 改为 true 即可，不需要改任何调用点；现已执行。
 */
object UnpairFeatureGate {
    /** 是否允许真实系统解绑。经用户 2026-11-15 明确授权，现为 true。 */
    const val REAL_UNPAIR_ENABLED: Boolean = true

    /** ① 界面层：设备行的「长按删除配对」入口是否安装。 */
    fun entryVisible(): Boolean = REAL_UNPAIR_ENABLED

    /** ② 业务层 / ③ 执行层：是否允许受理并真正提交解绑请求。 */
    fun executionAllowed(): Boolean = REAL_UNPAIR_ENABLED
}
