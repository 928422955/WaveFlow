package dev.waveflow.offline

import kotlin.test.Test
import kotlin.test.assertEquals

class RecoveryPolicyTest {
    /** 文件写满但尚未完成检查时，不能凭长度升级成可播放状态。 */
    @Test
    fun requiresSyncBeforePublishingPartial() {
        assertEquals(RecoveryAction.RESTART_REQUIRED, recoveryAction(80, null, 80, false, null))
        assertEquals(RecoveryAction.FINALIZE, recoveryAction(80, null, 80, true, null))
        assertEquals(RecoveryAction.RESTART_REQUIRED, recoveryAction(80, null, 81, true, null))
        assertEquals(RecoveryAction.FINALIZE, recoveryAction(80, 9, 80, true, null))
    }

    /** 更名后尚未入库的完整文件可以直接登记；来源不明和截断文件不能。 */
    @Test
    fun registersOnlyCompleteCopies() {
        assertEquals(RecoveryAction.REGISTER, recoveryAction(80, 80, null, true, null))
        assertEquals(RecoveryAction.REGISTER, recoveryAction(80, 80, null, false, null))
        assertEquals(RecoveryAction.RESTART_REQUIRED, recoveryAction(80, 70, null, true, null))
        assertEquals(RecoveryAction.RESTART_REQUIRED, recoveryAction(0, 80, null, false, null))
    }

    /** 排队中的任务保持暂停，无法校验的残片要求显式重下。 */
    @Test
    fun distinguishesQueuedAndUnverifiableCopies() {
        assertEquals(RecoveryAction.PAUSE, recoveryAction(0, null, null, false, null))
        assertEquals(RecoveryAction.PAUSE, recoveryAction(80, null, 11, false, "\"v1\""))
        assertEquals(RecoveryAction.RESTART_REQUIRED, recoveryAction(80, null, 11, false, "W/\"v1\""))
    }
}
