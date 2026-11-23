package com.shuangqiao.ancsdetector.selfcheck

/** 内部错误分类：仅代码使用，界面一律映射为用户语言。 */
enum class GattFailureKind {
    /** GATT_CONN_TERMINATE_PEER_USER（status 19）：iPhone 主动断开；仅凭此状态不能断言绑定/认证失效。 */
    PeerUser,

    /** 超时类失败。 */
    Timeout,

    /** 本机/本地类失败。 */
    Local,

    /** 未知原因。 */
    Unknown,
}