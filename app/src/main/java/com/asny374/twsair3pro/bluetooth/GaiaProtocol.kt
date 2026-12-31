package com.asny374.twsair3pro.bluetooth

import java.util.Locale

/** 同一指令可被用户刷新、事件和探活连续强制查询。按发包顺序匹配，同代次同指令保留单独的版本。 */
internal class PendingQueries {
    class Entry(val key: String, val sentAt: Long, val version: Int)
    private val queues = mutableMapOf<String, ArrayDeque<Entry>>()

    @Synchronized
    fun enqueue(key: String, now: Long, version: Int, force: Boolean): Entry? {
        val queue = queues.getOrPut(key) { ArrayDeque() }
        // 与查询去重窗口一致。过期未答的请求不能一直占用下次响应。
        while (queue.isNotEmpty() && now - queue.first().sentAt >= 2_000L) queue.removeFirst()
        if (!force && queue.isNotEmpty()) return null
        return Entry(key, now, version).also { queue.addLast(it) }
    }

    @Synchronized
    fun takeVersion(key: String): Int? {
        val queue = queues[key] ?: return null
        val sent = queue.removeFirst()
        if (queue.isEmpty()) queues.remove(key)
        return sent.version
    }

    @Synchronized
    fun drop(entry: Entry) {
        val queue = queues[entry.key] ?: return
        queue.remove(entry)
        if (queue.isEmpty()) queues.remove(entry.key)
    }

    @Synchronized
    fun clear() = queues.clear()
}

/**
 * 按设备 MAC 协商与持久化 GAIA 帧版本，并提供可控降级与过期重探路径（条目 9）。
 * - 首次连接优先尝试 v4 握手，若失败或超时自动降级至 v3 并按 MAC 保存；
 * - 握手成功后记录协商结果，后续重连直接复用该设备已保存的版本；
 * - 手动帧策略在 beginSession 时快照，整个连接周期内不变（真正符合“重新连接生效”）；
 * - 运行期 514..519 v4 异常需连续/累计达到阈值才降级，且持久化带 7 天 TTL，支持自动重探与手动清除缓存。
 */
internal class GaiaVersionNegotiator(private val store: Store) {

    interface Store {
        fun getInt(key: String, def: Int): Int
        fun putInt(key: String, value: Int)
        fun getLong(key: String, def: Long): Long = def
        fun putLong(key: String, value: Long) {}
        fun remove(key: String) {}
    }

    companion object {
        const val V4_REJECT_THRESHOLD = 2
        const val DOWNGRADE_TTL_MS = 7L * 24 * 3600_000L
        /** 握手降级 v3 的重探周期（与查询分层降级一致采用 7 天，避免纯 v3 耳机频繁等 2.5s 超时，同时防止偶发超时永久锁死）。 */
        const val HANDSHAKE_DOWNGRADE_TTL_MS = DOWNGRADE_TTL_MS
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
    private var consecutiveV4Rejects = 0
    @Volatile var activeMac: String = ""
        private set
    @Volatile var activeHandshakeVer: Int = 4
        private set
    @Volatile var activeLayeredQueries: Boolean = true
        private set
    @Volatile var sessionManualPolicy: Int = 0
        private set
    private var sessionStartedAt: Long = 0L

    private fun normMac(mac: String): String = mac.trim().uppercase(Locale.US)
    private fun hsKey(mac: String): String = "protoHsVer_${normMac(mac)}"
    private fun hsAtKey(mac: String): String = "protoHsVerAt_${normMac(mac)}"
    private fun layeredKey(mac: String): String = "protoLayered_${normMac(mac)}"
    private fun layeredAtKey(mac: String): String = "protoLayeredAt_${normMac(mac)}"

    /** 无时间戳、已满 TTL，或时间戳晚于当前时间（系统时间被回拨）都视为过期，避免降级记录长期不失效。 */
    private fun isExpired(since: Long, now: Long, ttlMs: Long): Boolean =
        since <= 0L || now < since || now - since >= ttlMs

    fun loadProfile(mac: String, now: Long = System.currentTimeMillis(), manualPolicy: Int = 0): Profile {
        val m = normMac(mac)
        if (m.isEmpty()) return Profile(handshakeVer = 4, layeredV4Queries = true)
        val savedHs = store.getInt(hsKey(m), -1)
        val hsDowngradedAt = store.getLong(hsAtKey(m), 0L)
        val savedLayered = store.getInt(layeredKey(m), -1)
        val downgradedAt = store.getLong(layeredAtKey(m), 0L)
        val hs = when (savedHs) {
            3 -> {
                // 2.2：手动强制 v3 策略不受 TTL 重探影响；否则无时间戳旧记录或超过 7 天 TTL 后自动重探 v4 一次
                val expired = isExpired(hsDowngradedAt, now, HANDSHAKE_DOWNGRADE_TTL_MS)
                if (manualPolicy == 1 || !expired) 3 else 4
            }
            4 -> 4
            else -> 4
        }
        val layered = when (savedLayered) {
            0 -> {
                // 降级记录超过 TTL（或跟随握手重探恢复 v4）后放开重探，避免一次偶发异常导致永久棘轮降级
                hs == 4 && isExpired(downgradedAt, now, DOWNGRADE_TTL_MS)
            }
            1 -> hs == 4
            else -> hs == 4
        }
        return Profile(handshakeVer = hs, layeredV4Queries = layered)
    }

    /** 开始一次新连接的版本协商，快照手动策略并返回本次握手应使用的版本。 */
    @Synchronized
    fun beginSession(mac: String, manualPolicy: Int, now: Long = System.currentTimeMillis()): Int {
        activeMac = normMac(mac)
        sessionManualPolicy = manualPolicy
        sessionStartedAt = now
        triedHandshakeVers.clear()
        consecutiveV4Rejects = 0
        val profile = loadProfile(activeMac, now, manualPolicy)
        activeHandshakeVer = profile.handshakeVer
        activeLayeredQueries = if (sessionManualPolicy == 1) false else profile.layeredV4Queries
        triedHandshakeVers.add(activeHandshakeVer)
        return activeHandshakeVer
    }

    /**
     * 握手成功：按 MAC 保存协商确认的发包版本与分层标志。
     * 实机协议特征（iQOO TWS Air3 Pro）：手机以 v4 发 768 握手时，耳机正常接受并以 v3 帧头回包（FF 03 ... 83 00 00 03 ...），
     * 属于合法的协议向下协商，必须放行并保留本次成功的发包版本（activeHandshakeVer）。
     * 2.2：降级至 v3 成功时记录降级时间戳（7 天后自动重探 v4）；v4 成功时清除降级记录。
     * 直接沿用已存 v3 的连接没有试过 v4，不刷新时间戳，否则经常连接的耳机永远等不到重探。
     */
    @Synchronized
    fun onHandshakeSuccess(
        mac: String,
        responseFrameVer: Int,
        manualPolicy: Int = sessionManualPolicy,
        now: Long = sessionStartedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
    ): Boolean {
        if (responseFrameVer != 3 && responseFrameVer != 4) return false
        val accepted = responseFrameVer in triedHandshakeVers ||
            (responseFrameVer == 3 && 4 in triedHandshakeVers)
        if (!accepted) return false
        val m = normMac(mac.ifEmpty { activeMac })
        // 保留实际被耳机接受的出站握手版本（例如发 v4 回 v3 时，下次仍发 v4；若是超时降级到 v3 后才通，则保存 v3）
        val confirmedSendVer = activeHandshakeVer
        activeLayeredQueries = if (sessionManualPolicy == 1 || confirmedSendVer == 3) false else activeLayeredQueries
        if (m.isNotEmpty()) {
            store.putInt(hsKey(m), confirmedSendVer)
            if (confirmedSendVer == 3) {
                if (4 in triedHandshakeVers) store.putLong(hsAtKey(m), now)
            } else {
                store.remove(hsAtKey(m))
            }
            store.putInt(layeredKey(m), if (activeLayeredQueries) 1 else 0)
            if (activeLayeredQueries) store.remove(layeredAtKey(m))
        }
        return true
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

    /** 只统计确实以 v4 发出的查询。返回 true 表示应立即用 v3 重查。 */
    @Synchronized
    fun onQueryResponse(cmd: Int, sentVersion: Int?, failed: Boolean): Boolean {
        if (cmd !in 514..519 || sentVersion != 4) return false
        // 首屏批量查询可能在降级前就已全部发出，后到的 v4 拒绝也要各补查一次。
        if (failed) return !activeLayeredQueries || onVendor27V4Rejected(activeMac)
        onVendor27V4Success()
        return false
    }

    /** 收到任意成功的 v4 查询回包时清零连续拒绝计数。 */
    @Synchronized
    fun onVendor27V4Success() {
        consecutiveV4Rejects = 0
    }

    /**
     * 运行期 v4 查询失败（514..519 返回错误状态）：
     * 需连续拒绝达到阈值（V4_REJECT_THRESHOLD=2）才按 MAC 降级为统一 v3 并记录时间戳（7天 TTL 自动重探），
     * 避免单次偶发忙碌报错把设备永久锁死在 v3。
     */
    @Synchronized
    fun onVendor27V4Rejected(mac: String, now: Long = System.currentTimeMillis()): Boolean {
        if (!activeLayeredQueries || sessionManualPolicy == 1) return false
        consecutiveV4Rejects++
        if (consecutiveV4Rejects < V4_REJECT_THRESHOLD) return false
        activeLayeredQueries = false
        val m = normMac(mac.ifEmpty { activeMac })
        if (m.isNotEmpty()) {
            store.putInt(layeredKey(m), 0)
            store.putLong(layeredAtKey(m), now)
        }
        return true
    }

    /** 清除指定 MAC 的版本协商持久化缓存，下次连接重新探测 v4。 */
    @Synchronized
    fun clearProfile(mac: String) {
        val m = normMac(mac.ifEmpty { activeMac })
        if (m.isEmpty()) return
        store.remove(hsKey(m))
        store.remove(hsAtKey(m))
        store.remove(layeredKey(m))
        store.remove(layeredAtKey(m))
    }

    /** 返回当前连接允许接收的入站帧版本集合（条目 10：校验协商版本而非仅校验 3/4 范围）。 */
    @Synchronized
    fun allowedInboundVersions(handshakeOk: Boolean): Set<Int> {
        if (!handshakeOk) return setOf(3, 4)
        return if (activeHandshakeVer == 3 && (!activeLayeredQueries || sessionManualPolicy == 1)) {
            setOf(3)
        } else {
            setOf(3, 4)
        }
    }

    /** 解析某条指令应发出的帧版本（使用本轮会话快照的手动策略，保证改策略在重连后生效）。 */
    @Synchronized
    fun versionFor(cmd: Int): Int {
        if (cmd == 768) return activeHandshakeVer
        if (sessionManualPolicy == 1) return 3
        if (activeLayeredQueries && cmd in 514..519) return 4
        return 3
    }
}

/**
 * 入站帧严检门禁（条目 10）：
 * - 先验协商帧版本、vendor、已知命令、握手门禁、载荷最小长度，再决定是否允许刷新心跳与更新状态；
 * - 握手完成前，除 vendor=10 cmd=768 以外的所有帧一律拒绝，绝不污染状态或落盘；
 * - 所有响应帧至少要求 1 字节状态载荷，杜绝空载荷响应刷新心跳。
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

    fun isKnownCmd(vendor: Int, rawCmd: Int): Boolean {
        val cmd = rawCmd and 0x7FFF
        return when (vendor) {
            10 -> cmd == 768
            27 -> cmd in KNOWN_VENDOR27_CMDS
            else -> false
        }
    }

    /** 返回命令的合理最大载荷长度，用于识别假帧头而不误杀真实长载荷分片帧（如 548/585/533）。 */
    fun maxPlausiblePayloadLen(vendor: Int, rawCmd: Int): Int {
        val cmd = rawCmd and 0x7FFF
        if (vendor == 10) return if (cmd == 768) 32 else -1
        if (vendor != 27 || cmd !in KNOWN_VENDOR27_CMDS) return -1
        return when (cmd) {
            548 -> 1024
            585 -> 512
            541 -> 256
            539 -> 128
            533 -> 64
            else -> 32
        }
    }

    fun minPayloadLen(vendor: Int, rawCmd: Int): Int {
        val isResp = (rawCmd and 0x8000) != 0
        val cmd = rawCmd and 0x7FFF
        if (vendor == 10) return if (cmd == 768) 2 else -1
        if (vendor != 27 || cmd !in KNOWN_VENDOR27_CMDS) return -1
        return when (cmd) {
            519, 560, 561 -> 4
            514 -> 3
            521, 630 -> 10
            533 -> 19
            608 -> 7
            548 -> 3
            539 -> 3
            587 -> 8
            525, 515, 523, 593, 594, 595, 516, 517, 544, 581, 585, 588, 629 -> 2
            541, 16387 -> 1
            1289 -> 0 // 耳机主动请求时间同步（0x8509）可为 0 字节载荷
            else -> if (isResp) 1 else 1
        }
    }

    fun validate(
        ver: Int,
        vendor: Int,
        rawCmd: Int,
        payload: ByteArray,
        handshakeOk: Boolean,
        allowedVersions: Set<Int> = setOf(3, 4)
    ): Verdict {
        if (ver != 3 && ver != 4) {
            return Verdict.Reject("非法帧版本 v$ver")
        }
        if (ver !in allowedVersions) {
            return Verdict.Reject("帧版本 v$ver 与协商结果 $allowedVersions 不一致")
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
            return Verdict.Accept
        }
        val minLen = minPayloadLen(vendor, rawCmd)
        if (minLen > 0 && payload.size < minLen) {
            return Verdict.Reject("cmd=$cmd 载荷被截断（实收 ${payload.size} < 需 $minLen）")
        }
        return Verdict.Accept
    }
}
