package com.shuangqiao.ancsdetector.device

/**
 * 待核对解绑记录 [PendingBondRemoval] 的持久化。
 *
 * 为什么必须落盘：记录只存在内存里时，进程被系统回收（低内存、长时间熄屏、用户划掉任务）
 * 就会连同「窗口内欠下的那次重连」一起消失。之后系统配对状态再变化也没有任何入口去处理，
 * 表现为：设备其实还配对着，App 却永远不再自动连上；或设备已解绑，设备记忆却清不掉。
 *
 * 只持久化「地址 + 欠账标记 + 不确定成因 + 进入不确定的时刻」。
 * 进程内的连接意愿代次（`wishVersion` / `debtWishVersion`）不可持久化，
 * 恢复时必须由仓库用当前代次重新锚定，绝不能复用已失效的旧代次去覆盖新意愿。
 */
interface PendingBondRemovalStore {
    fun read(): List<PendingBondRemoval>

    /**
     * @return 是否确实写成功。写失败时调用方必须把它当成「恢复依据不存在」，
     * 不能静默继续（fix9 P1-4）。
     */
    fun write(records: List<PendingBondRemoval>): Boolean
}
