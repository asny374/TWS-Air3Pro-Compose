package com.asny374.twsair3pro.bluetooth

import com.asny374.twsair3pro.data.ExportValidator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第二批（条目 5-8）失败路径验收测试：
 * - usable 必须校验 linkAlive，不允许僵尸连接装活 60 秒；
 * - 导出/复制/分享遇到空内容、null、超过 Binder 体积上限时必须明确失败，绝不假装成功。
 */
class FalseSuccessGuardTest {

    @Test
    fun usableRequiresConnectedHandshakeAndLiveLink() {
        val alive = GaiaState(connected = true, handshakeOk = true, linkAlive = true)
        assertTrue(alive.usable)

        val zombie = GaiaState(connected = true, handshakeOk = true, linkAlive = false)
        assertFalse(zombie.usable)

        val preHandshake = GaiaState(connected = true, handshakeOk = false, linkAlive = true)
        assertFalse(preHandshake.usable)

        val disconnected = GaiaState(connected = false, handshakeOk = true, linkAlive = true)
        assertFalse(disconnected.usable)
    }

    @Test
    fun exportValidatorFailsOnEmptyNullAndBinderOverflow() {
        // 空或 null 内容必须失败
        assertTrue(ExportValidator.validateForClipboard(null) is ExportValidator.CheckResult.Fail)
        assertTrue(ExportValidator.validateForClipboard("   ") is ExportValidator.CheckResult.Fail)
        assertTrue(ExportValidator.validateForShare("") is ExportValidator.CheckResult.Fail)
        assertTrue(ExportValidator.validateForFile("") is ExportValidator.CheckResult.Fail)

        // 超过剪贴板安全限制（150KB）必须明确报失败
        val hugeClip = "A".repeat(ExportValidator.MAX_CLIPBOARD_BYTES + 10)
        val clipRes = ExportValidator.validateForClipboard(hugeClip)
        assertTrue(clipRes is ExportValidator.CheckResult.Fail)
        assertTrue((clipRes as ExportValidator.CheckResult.Fail).message.contains("复制失败"))

        // 超过 Binder EXTRA_TEXT 分享限制（60000 字符）必须明确报失败而非静默截断报成功
        val hugeShare = "B".repeat(ExportValidator.MAX_SHARE_CHARS + 1)
        val shareRes = ExportValidator.validateForShare(hugeShare)
        assertTrue(shareRes is ExportValidator.CheckResult.Fail)
        assertTrue((shareRes as ExportValidator.CheckResult.Fail).message.contains("分享失败"))

        // 正常内容通过
        assertTrue(ExportValidator.validateForClipboard("ok-log") is ExportValidator.CheckResult.Ok)
        assertTrue(ExportValidator.validateForShare("ok-share") is ExportValidator.CheckResult.Ok)
        assertTrue(ExportValidator.validateForFile("ok-file") is ExportValidator.CheckResult.Ok)
    }
}
