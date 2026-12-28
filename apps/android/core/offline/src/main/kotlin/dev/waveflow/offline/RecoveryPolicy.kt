package dev.waveflow.offline

enum class RecoveryAction {
    REGISTER,
    FINALIZE,
    PAUSE,
    RESTART_REQUIRED,
}

/** 只有同步写盘完成的临时文件才能更名；仅长度相同不代表响应已读完。 */
fun recoveryAction(
    total: Long,
    stored: Long?,
    partial: Long?,
    synced: Boolean,
    entityTag: String?,
): RecoveryAction {
    if (synced && total > 0 && partial == total) {
        return RecoveryAction.FINALIZE
    }
    if (stored != null) {
        if (total > 0 && stored == total && partial == null) {
            return RecoveryAction.REGISTER
        }
        return RecoveryAction.RESTART_REQUIRED
    }
    if (partial == null || partial == 0L) {
        return RecoveryAction.PAUSE
    }
    if (partial >= total || !isStrongTag(entityTag)) {
        return RecoveryAction.RESTART_REQUIRED
    }
    return RecoveryAction.PAUSE
}
