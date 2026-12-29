package com.asny374.twsair3pro.bluetooth

import java.util.Locale

/**
 * 按设备 MAC 协商与持久化 GAIA 帧版本，并提供明确降级路径（条目 9）。
 * - 首次连接优先尝试 v4 握手，若失败或超时自动降级至 v3 并按 MAC 保存；
 * - 握手成功后记录协商结果，后续重连直接复用该设备已保存的版本；
 * - 若分层的 v4 vendor=27 查询（514..519）失败，支持自动降级为该 MAC 统一 v3。
 */
internal class GaiaVersionNegotiator(private val store: Store) {

    interface Store {
        fun getInt(key: String, def: Int): Int
        fun putInt(key: String, value: Int)
    }

    data class Profile(
        val handshakeVer: Int, // 3 或 4
        val layeredV4Queries: Boolean
    )

    sealed class DowngradeResult {
        data class TryVersion(val ver: Int, val reason: String) : DowngradeResult()
        data class Failed(val reason: String) : DowngradeResult()
    }

    private val triedHandshakeVers = mutableSetOf<Int>()
    @Volatile var activeMac: String = ""
        private set
    @Volatile var activeHandshakeVer: Int = 4
        private set
    @Volatile var activeLayeredQueries: Boolean = true
        private set

    private fun normMac(mac: String): String = mac.trim().uppercase(Locale.US)
    private fun hsKey(mac: String): String = "protoHsVer_${normMac(mac)}"
    private fun layeredKey(mac: String): String = "protoLayered_${normMac(mac)}"

    fun loadProfile(mac: String): Profile {
        val m = normMac(mac)
        if (m.isEmpty()) return Profile(handshakeVer = 4, layeredV4Queries = true)
        val savedHs = store.getInt(hsKey(m), -1)
        val savedLayered = store.getInt(layeredKey(m), -1)
        val hs = if (savedHs == 3 || savedHs == 4) savedHs else 4
        val layered = when (savedLayered) {
            0 -> false
            1 -> true
            else -> hs == 4
        }
        return Profile(handshakeVer = hs, layeredV4Queries = layered)
    }

    /** 开始一次新连接的版本协商，返回本次握手应使用的版本。 */
    @Synchronized
    fun beginSession(mac: String, manualPolicy: Int): Int {
        activeMac = normMac(mac)
        triedHandshakeVers.clear()
        val profile = loadProfile(activeMac)
        activeHandshakeVer = profile.handshakeVer
        activeLayeredQueries = if (manualPolicy == 1) false else profile.layeredV4Queries
        triedHandshakeVers.add(activeHandshakeVer)
        return activeHandshakeVer
    }

    /** 握手成功：按 MAC 保存协商确认的帧版本与分层标志。 */
    @Synchronized
    fun onHandshakeSuccess(mac: String, responseFrameVer: Int, manualPolicy: Int) {
        val m = normMac(mac.ifEmpty { activeMac })
        val confirmedVer = if (responseFrameVer == 3 || responseFrameVer == 4) responseFrameVer else activeHandshakeVer
        activeHandshakeVer = confirmedVer
        activeLayeredQueries = if (manualPolicy == 1 || confirmedVer == 3) false else activeLayeredQueries
        if (m.isNotEmpty()) {
            store.putInt(hsKey(m), confirmedVer)
            store.putInt(layeredKey(m), if (activeLayeredQueries) 1 else 0)
        }
    }

    /** 握手超时或返回异常状态时触发降级路径（v4 -> v3，或已存 v3 失败时回退试 v4；两者皆败返回 Failed）。 */
    @Synchronized
    fun onHandshakeFailure(reason: String): DowngradeResult {
        val next = if (activeHandshakeVer == 4) 3 else 4
        if (next in triedHandshakeVers) {
            return DowngradeResult.Failed("协议版本协商失败（v4/v3 均失败：$reason）")
        }
        triedHandshakeVers.add(next)
        activeHandshakeVer = next
        if (next == 3) activeLayeredQueries = false
        return DowngradeResult.TryVersion(
            ver = next,
            reason = "协议版本协商：v${if (next == 3) 4 else 3} 握手失败（$reason），降级尝试 v$next"
        )
    }

    /** 运行期 v4 查询失败（514..519 返回错误状态）时，按 MAC 降级为统一 v3。 */
    @Synchronized
    fun onVendor27V4Rejected(mac: String): Boolean {
        if (!activeLayeredQueries) return false
        activeLayeredQueries = false
        val m = normMac(mac.ifEmpty { activeMac })
        if (m.isNotEmpty()) {
            store.putInt(layeredKey(m), 0)
        }
        return true
    }

    /** 解析某条指令应发出的帧版本（不再全设备硬编码）。 */
    @Synchronized
    fun versionFor(cmd: Int, manualPolicy: Int): Int {
        if (cmd == 768) return activeHandshakeVer
        if (manualPolicy == 1) return 3
        if (activeLayeredQueries && cmd in 514..519) return 4
        return 3
    }
}

/**
 * 入站帧严检门禁（条目 10）：
 * - 先验版本、vendor、握手门禁、载荷最小长度，再决定是否允许刷新心跳与更新状态；
 * - 握手完成前，除 vendor=10 cmd=768 以外的所有帧一律拒绝，绝不污染状态或落盘。
 */
internal object GaiaInboundGate {

    sealed class Verdict {
        object Accept : Verdict()
        data class Reject(val reason: String) : Verdict()
    }

    private val KNOWN_VENDOR27_CMDS = setOf(
        258, 259, 260, 261, 267, 288, 304, 305, 325, 330, 332, 333, 337, 338, 339,
        514, 515, 516, 517, 519, 521, 523, 525, 533, 539, 541, 544, 548, 560, 561,
        581, 585, 587, 588, 593, 594, 595, 608, 629, 630, 1289, 16387
    )

    fun validate(
        ver: Int,
        vendor: Int,
        rawCmd: Int,
        payload: ByteArray,
        handshakeOk: Boolean
    ): Verdict {
        if (ver != 3 && ver != 4) {
            return Verdict.Reject("非法帧版本 v$ver")
        }
        if (vendor != 10 && vendor != 27) {
            return Verdict.Reject("非法 vendor=$vendor")
        }
        val isResp = (rawCmd and 0x8000) != 0
        val cmd = rawCmd and 0x7FFF

        if (!handshakeOk) {
            // 握手完成前，仅放行 vendor=10 cmd=768，所有其他查询/通知帧直接拒绝，不刷新心跳不落盘
            if (vendor == 10 && cmd == 768) {
                if (payload.size < 2) return Verdict.Reject("握手帧载荷过短 len=${payload.size}")
                return Verdict.Accept
            }
            return Verdict.Reject("握手未完成，丢弃 vendor=$vendor cmd=$cmd")
        }

        if (vendor == 10) {
            return if (cmd == 768 && payload.size >= 2) Verdict.Accept
            else Verdict.Reject("非法 vendor=10 帧 cmd=$cmd len=${payload.size}")
        }

        // vendor == 27
        if (cmd !in KNOWN_VENDOR27_CMDS) {
            return Verdict.Reject("未知 vendor=27 指令 cmd=$cmd，不刷新心跳")
        }
        val isErrorResp = isResp && payload.isNotEmpty() && payload[0].toInt() != 0 && cmd != 548
        if (isErrorResp) {
            // 错误应答交给上层立即失败 pendingOp，但绝不当作健康心跳或污染状态
            return Verdict.Accept
        }
        val minLen = when (cmd) {
            519, 560, 561 -> 4
            514 -> 3
            521, 630 -> 10
            533 -> 19
            608 -> 7
            548 -> 3
            525, 515, 523, 593, 594, 595, 516, 517, 544, 588, 629 -> 2
            else -> 0
        }
        if (minLen > 0 && payload.size < minLen) {
            return Verdict.Reject("cmd=$cmd 载荷被截断（实收 ${payload.size} < 需 $minLen）")
        }
        return Verdict.Accept
    }
}
