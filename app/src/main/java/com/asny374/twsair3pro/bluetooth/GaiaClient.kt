package com.asny374.twsair3pro.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import com.asny374.twsair3pro.data.PrivacyMask
import com.asny374.twsair3pro.data.RefreshCfg
import com.asny374.twsair3pro.data.UsageTracker
import com.asny374.twsair3pro.widget.TwsWidget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern

/**
 * GAIA 帧客户端（Kotlin + 协程 + StateFlow 重写版）。
 * 帧格式: FF ver flags len vendorBE cmdBE payload；flags 恒 0，不带校验。
 */
@SuppressLint("MissingPermission")
class GaiaClient private constructor(context: Context) {

    companion object {
        val UUID_GAIA: UUID = UUID.fromString("00000837-D102-11E1-9B23-00025B00A5A5")

        private val QUERY_CMDS = setOf(
            514, 515, 516, 517, 519, 521, 523, 525, 533, 539,
            541, 544, 560, 561, 581, 585, 588, 593, 594, 595, 608, 630
        )

        private val HEXC = "0123456789ABCDEF".toCharArray()
        private val FW_PATTERN = Pattern.compile("\"V\"\\s*:\\s*\"([0-9]+(?:\\.[0-9]+)+)")

        /** 计算 GAIA 帧校验和（前 length 字节逐字节异或）。 */
        internal fun xorChecksum(data: ByteArray, offset: Int, length: Int): Int {
            var acc = 0
            for (k in 0 until length) acc = acc xor (data[offset + k].toInt() and 0xFF)
            return acc and 0xFF
        }

        internal data class ParsedFrame(
            val ver: Int,
            val vendor: Int,
            val cmd: Int,
            val payload: ByteArray,
            val raw: ByteArray
        )

        internal data class ExtractResult(
            val frames: List<ParsedFrame>,
            val consumed: Int,
            val droppedBadVersion: Int = 0,
            val droppedBadFlags: Int = 0,
            val droppedBadVendor: Int = 0,
            val droppedBadChecksum: Int = 0,
            val droppedOversize: Int = 0
        )

        /**
         * 纯函数帧提取器（条目 10，供运行期与单测直接调用）：
         * - 严格先验版本(3/4)、flags(仅 bit0 校验和 / bit1 长度扩展)、长度上限(<=1024)、vendor(10/27) 与 vendor=10 指令合法性；
         * - 假帧头立即跳过 1 字节重同步，不堵死后续有效帧；
         * - 若 flags bit0 置位，校验末字节异或校验和，坏校验和丢弃并跳过 1 字节重同步；
         * - 若发现疑似假帧头声明超长载荷导致截断，检查其后是否存在完整合法帧以防假帧头堵死解析。
         */
        internal fun extractFramesDetailed(d: ByteArray): ExtractResult {
            val out = mutableListOf<ParsedFrame>()
            var i = 0
            var badVer = 0
            var badFlags = 0
            var badVendor = 0
            var badChecksum = 0
            var oversize = 0
            while (i < d.size) {
                while (i < d.size && (d[i].toInt() and 0xFF) != 0xFF) i++
                if (d.size - i < 8) break
                val ver = d[i + 1].toInt() and 0xFF
                val flags = d[i + 2].toInt() and 0xFF
                if (ver != 3 && ver != 4) {
                    badVer++
                    i++
                    continue
                }
                if ((flags and 3.inv()) != 0) {
                    badFlags++
                    i++
                    continue
                }
                val len: Int
                val hdr: Int
                if ((flags and 2) != 0) {
                    if (d.size - i < 9) break
                    len = ((d[i + 3].toInt() and 0xFF) shl 8) or (d[i + 4].toInt() and 0xFF)
                    hdr = 9
                } else {
                    len = d[i + 3].toInt() and 0xFF
                    hdr = 8
                }
                if (len > 1024) {
                    oversize++
                    i++
                    continue
                }
                val off = i + (hdr - 4)
                val vendor = ((d[off].toInt() and 0xFF) shl 8) or (d[off + 1].toInt() and 0xFF)
                val cmd = ((d[off + 2].toInt() and 0xFF) shl 8) or (d[off + 3].toInt() and 0xFF)
                if (vendor != 10 && vendor != 27) {
                    badVendor++
                    i++
                    continue
                }
                if (vendor == 10 && (cmd and 0x7FFF) != 768) {
                    badVendor++
                    i++
                    continue
                }
                val hasChecksum = (flags and 1) != 0
                val total = hdr + len + if (hasChecksum) 1 else 0
                if (d.size - i < total) {
                    // 防假帧头堵死：若当前帧未完整但后续字节里已有完整合法帧，说明当前 0xFF 是假帧头，跳过 1 字节继续
                    if (hasCompleteFrameAhead(d, i + 1)) {
                        badVendor++
                        i++
                        continue
                    }
                    break
                }
                if (hasChecksum) {
                    val expected = xorChecksum(d, i, total - 1)
                    val actual = d[i + total - 1].toInt() and 0xFF
                    if (expected != actual) {
                        badChecksum++
                        i++
                        continue
                    }
                }
                val payload = d.copyOfRange(i + hdr, i + hdr + len)
                val frame = d.copyOfRange(i, i + total)
                out.add(ParsedFrame(ver, vendor, cmd, payload, frame))
                i += total
            }
            return ExtractResult(out, i, badVer, badFlags, badVendor, badChecksum, oversize)
        }

        private fun hasCompleteFrameAhead(d: ByteArray, start: Int): Boolean {
            var j = start
            while (j + 8 <= d.size) {
                if ((d[j].toInt() and 0xFF) == 0xFF) {
                    val v = d[j + 1].toInt() and 0xFF
                    val fl = d[j + 2].toInt() and 0xFF
                    if ((v == 3 || v == 4) && (fl and 3.inv()) == 0) {
                        val hdr = if ((fl and 2) != 0) 9 else 8
                        if (j + hdr <= d.size) {
                            val ln = if (hdr == 9) {
                                ((d[j + 3].toInt() and 0xFF) shl 8) or (d[j + 4].toInt() and 0xFF)
                            } else {
                                d[j + 3].toInt() and 0xFF
                            }
                            val off = j + (hdr - 4)
                            val vend = ((d[off].toInt() and 0xFF) shl 8) or (d[off + 1].toInt() and 0xFF)
                            val tot = hdr + ln + if ((fl and 1) != 0) 1 else 0
                            if (ln <= 1024 && (vend == 10 || vend == 27) && j + tot <= d.size) {
                                if ((fl and 1) == 0 || xorChecksum(d, j, tot - 1) == (d[j + tot - 1].toInt() and 0xFF)) {
                                    return true
                                }
                            }
                        }
                    }
                }
                j++
            }
            return false
        }

        internal fun extractFrames(d: ByteArray): Pair<List<ParsedFrame>, Int> {
            val res = extractFramesDetailed(d)
            return res.frames to res.consumed
        }

        @Volatile
        private var instance: GaiaClient? = null

        fun get(c: Context): GaiaClient =
            instance ?: synchronized(this) {
                instance ?: GaiaClient(c.applicationContext).also { instance = it }
            }

        fun peek(): GaiaClient? = instance

        /** 纯函数目标设备过滤（供 AclWakeReceiver / GaiaClient / 单测共用），非目标蓝牙设备一律忽略。 */
        internal fun shouldHandleAclDevice(targetMac: String, lastMac: String, incomingMac: String?): Boolean {
            if (incomingMac.isNullOrBlank()) return false
            val want = targetMac.ifBlank { lastMac }
            return want.isNotBlank() && incomingMac.equals(want, ignoreCase = true)
        }

        fun hex(b: ByteArray): String {
            if (b.isEmpty()) return ""
            val out = CharArray(b.size * 3 - 1)
            for (i in b.indices) {
                val v = b[i].toInt() and 0xFF
                val o = i * 3
                out[o] = HEXC[v ushr 4]
                out[o + 1] = HEXC[v and 15]
                if (o + 2 < out.size) out[o + 2] = ' '
            }
            return String(out)
        }

        fun macStr(p: ByteArray, off: Int): String {
            if (off + 6 > p.size) return "?"
            return (0 until 6).joinToString(":") { i ->
                String.format(Locale.US, "%02X", p[off + i].toInt() and 0xFF)
            }
        }

        fun macBytes(mac: String?): ByteArray? {
            if (mac == null) return null
            val parts = mac.split(":")
            if (parts.size != 6) return null
            val b = ByteArray(6)
            for (i in 0 until 6) {
                if (parts[i].length != 2) return null
                b[i] = parts[i].toIntOrNull(16)?.toByte() ?: return null
            }
            return b
        }

        fun describe(cmd: Int): String = when (cmd) {
            768 -> "握手"
            514 -> "双击手势"
            258 -> "设双击"
            515 -> "入耳开关"
            259 -> "设入耳开关"
            516 -> "麦克风模式"
            517 -> "AOV"
            519 -> "电量"
            521 -> "版本旧"
            630 -> "版本新"
            523 -> "自动播放"
            525 -> "佩戴状态"
            533 -> "SN"
            539 -> "项目/平台"
            541 -> "能力表"
            544 -> "查找状态"
            288 -> "查找响铃"
            548 -> "使用数据"
            560 -> "降噪模式"
            304 -> "设降噪"
            561 -> "长按/三击"
            305 -> "设长按/三击"
            581 -> "快捷语音"
            585 -> "双连设备表"
            330 -> "双连切换"
            587 -> "双连结果"
            588 -> "双连开关"
            332 -> "设双连开关"
            333 -> "删双连设备"
            593 -> "低延迟"
            594 -> "听力保护"
            595 -> "听力提示音"
            608 -> "本机MAC"
            629 -> "耳机事件629"
            325 -> "设快捷语音"
            1289 -> "时间同步"
            16387 -> "事件通知"
            else -> "cmd$cmd"
        }
    }

    private val ctx: Context = context.applicationContext
    private val prefs: SharedPreferences = ctx.getSharedPreferences("tws", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<GaiaState> = _state.asStateFlow()
    val st: GaiaState get() = _state.value

    private val _responses = MutableSharedFlow<GaiaResponse>(extraBufferCapacity = 64)
    val responses: SharedFlow<GaiaResponse> = _responses.asSharedFlow()

    private val _sendFailures = MutableSharedFlow<GaiaSendFailure>(extraBufferCapacity = 32)
    val sendFailures: SharedFlow<GaiaSendFailure> = _sendFailures.asSharedFlow()

    private val _logEvents = MutableSharedFlow<String>(extraBufferCapacity = 128)
    val logEvents: SharedFlow<String> = _logEvents.asSharedFlow()

    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var connectingSocket: BluetoothSocket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var running = false

    private val logLines = ArrayDeque<String>()
    private val logFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    @Volatile private var logEnabled: Boolean = prefs.getBoolean("logEnabled", false)

    private var lastDevice: BluetoothDevice? = null
    private val pendingQuery = ConcurrentHashMap<String, Long>()
    private val lastRespAt = ConcurrentHashMap<Int, Long>()
    @Volatile private var manualDisconnect = false
    private val reconnectGen = AtomicInteger(0)

    private data class OutFrame(
        val gen: Int,
        val out: OutputStream,
        val frame: ByteArray,
        val vendor: Int,
        val cmd: Int,
        val ver: Int,
        val onWritten: ((Boolean, String?) -> Unit)? = null
    )

    private val writeQueue = LinkedBlockingQueue<OutFrame>(64)
    @Volatile private var writerThread: Thread? = null
    @Volatile private var writeInProgressSince = 0L
    @Volatile private var connectTimeoutGen = -1

    private val budgetEngine = ReconnectBudgetEngine(
        initialAttempt = prefs.getInt("reconnectAttempt", 0),
        initialExhaustedAt = prefs.getLong("budgetExhaustedAt", 0L)
    )
    private val heartbeatPolicy = HeartbeatBackoffPolicy()
    private val versionNegotiator = GaiaVersionNegotiator(object : GaiaVersionNegotiator.Store {
        override fun getInt(key: String, def: Int): Int = prefs.getInt(key, def)
        override fun putInt(key: String, value: Int) { prefs.edit().putInt(key, value).apply() }
    })
    private var handshakeTimeoutJob: Job? = null

    @Volatile private var appForeground = true
    @Volatile private var lastAclAt = 0L
    private var lastAclEventKey = ""
    private var lastAclEventAt = 0L
    @Volatile private var targetMac = prefs.getString("lastMac", "").orEmpty()
    @Volatile private var aclConnected = false
    @Volatile private var lastConfirmedNoiseMode = -1
    @Volatile private var lastConfirmedAncLevel = -1
    @Volatile private var lastSavedCacheSig = ""

    private var batPollJob: Job? = null
    private var heartbeatJob: Job? = null
    private var batchJob: Job? = null
    private var aclReconnectJob: Job? = null

    init {
        try {
            val f = IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            }
            val recv = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) = handleAclIntent(i)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(recv, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(recv, f)
            }
        } catch (e: Exception) {
            log("GaiaClient ACL 接收器注册失败: $e")
        }
    }

    private fun loadInitialState(): GaiaState {
        val batL = prefs.getInt("cacheBatL", -1)
        val batR = prefs.getInt("cacheBatR", -1)
        return GaiaState(
            reconnectAttempt = prefs.getInt("reconnectAttempt", 0).coerceIn(0, 5),
            batL = batL,
            batR = batR,
            batCase = prefs.getInt("cacheBatCase", -1),
            batCaseAt = prefs.getLong("cacheBatCaseAt", 0L),
            batCaseLive = false,
            cachedBat = batL >= 0 || batR >= 0,
            noiseMode = prefs.getInt("cacheNoiseMode", -1),
            ancLevel = prefs.getInt("cacheAncLevel", -1),
            fw521 = prefs.getString("cacheFw521", "").orEmpty(),
            fwVerStr = prefs.getString("cacheFwVer", "").orEmpty(),
            deviceName = prefs.getString("cacheDevName", "").orEmpty()
        )
    }

    fun gen(): Int = reconnectGen.get()
    fun usable(): Boolean = st.usable
    fun logEnabled(): Boolean = logEnabled
    fun setLogEnabled(b: Boolean) {
        logEnabled = b
        prefs.edit().putBoolean("logEnabled", b).apply()
    }

    fun framePolicy(): Int = prefs.getInt("framePolicy", 0)
    fun setFramePolicy(p: Int) = prefs.edit().putInt("framePolicy", p).apply()
    fun fgService(): Boolean = prefs.getBoolean("fgService", true)
    fun setFgService(b: Boolean) = prefs.edit().putBoolean("fgService", b).apply()
    fun lastMac(): String = prefs.getString("lastMac", "").orEmpty()
    fun devMode(): Boolean = prefs.getBoolean("devMode", false)

    fun setDevMode(b: Boolean) {
        prefs.edit().putBoolean("devMode", b).apply()
        if (!b) clearLog()
    }

    fun isManualDisconnect(): Boolean =
        manualDisconnect || prefs.getBoolean("manualDisconnect", false)

    private fun setManualDisconnect(b: Boolean) {
        manualDisconnect = b
        prefs.edit().putBoolean("manualDisconnect", b).commit()
    }

    fun markFgFailed() {
        _state.update { it.copy(fgFailed = true) }
        notifyWidget()
    }

    fun clearFgFailed() {
        if (st.fgFailed) _state.update { it.copy(fgFailed = false) }
    }

    /** 乐观更新降噪（不修改 lastConfirmedNoiseMode/Level，避免未确认值被 519 落盘污染缓存）。 */
    fun setOptimisticNoise(mode: Int, level: Int) {
        _state.update { it.copy(noiseMode = mode, ancLevel = level) }
        notifyWidget()
    }

    fun restoreNoise(mode: Int, level: Int) {
        _state.update { it.copy(noiseMode = mode, ancLevel = level) }
        notifyWidget()
    }

    private fun notifyWidget() {
        TwsWidget.refreshThrottled(ctx)
    }

    fun log(s: String) {
        if (!logEnabled || !devMode()) return
        val line: String
        synchronized(logLines) {
            line = "${logFmt.format(Date())} $s"
            logLines.addLast(line)
            while (logLines.size > 800) logLines.pollFirst()
        }
        _logEvents.tryEmit(line)
    }

    fun logText(): String = synchronized(logLines) {
        logLines.joinToString("\n") + if (logLines.isEmpty()) "" else "\n"
    }

    fun clearLog() {
        synchronized(logLines) { logLines.clear() }
    }

    private fun persistBudgetLocked() {
        _state.update { it.copy(reconnectAttempt = budgetEngine.attempt) }
        prefs.edit()
            .putInt("reconnectAttempt", budgetEngine.attempt)
            .putLong("budgetExhaustedAt", budgetEngine.exhaustedAt)
            .apply()
    }

    private fun resetBudgetLocked(why: String, byUser: Boolean): Boolean {
        val now = System.currentTimeMillis()
        if (!budgetEngine.reset(now, byUser)) {
            log("重连预算重置被限频（$why，距上次重置不足10分钟）")
            return false
        }
        persistBudgetLocked()
        return true
    }

    /** 进程重建后若 lastDevice 为 null，从持久化 lastMac 恢复设备实例（条目 3）。 */
    private fun resolveLastDeviceLocked(): BluetoothDevice? {
        lastDevice?.let { return it }
        val mac = targetMac.ifEmpty { lastMac() }
        if (mac.isEmpty()) return null
        val dev = try {
            ctx.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(mac)
        } catch (_: Exception) {
            null
        } ?: return null
        try {
            if (dev.bondState != BluetoothDevice.BOND_BONDED) return null
        } catch (_: SecurityException) {
            return null
        }
        lastDevice = dev
        targetMac = mac
        return dev
    }

    fun ensureForegroundService(why: String): Boolean {
        if (!fgService() || isManualDisconnect()) return false
        return try {
            ctx.startForegroundService(Intent(ctx, ConnService::class.java))
            clearFgFailed()
            true
        } catch (e: Exception) {
            log("前台服务启动被系统拒绝（$why）: ${e.javaClass.simpleName}")
            markFgFailed()
            false
        }
    }

    fun stopForegroundService() {
        try {
            ctx.stopService(Intent(ctx, ConnService::class.java))
        } catch (_: Exception) {
        }
    }

    private fun isBluetoothEnabled(): Boolean = try {
        ctx.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
    } catch (_: Exception) {
        false
    }

    fun hasBtConnectPermission(): Boolean =
        ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** 权限在运行中被系统设置撤销时立即收敛状态，停前台服务且不消耗重连预算（条目 12）。 */
    fun onPermissionRevoked() {
        val wasActive: Boolean
        synchronized(this) {
            wasActive = st.connected || st.connecting || st.reconnecting
            reconnectGen.incrementAndGet()
            closeSocketsLocked()
            _state.update {
                it.copy(
                    connected = false,
                    connecting = false,
                    reconnecting = false,
                    handshakeOk = false,
                    linkAlive = false,
                    batCaseLive = false,
                    chargeBits = 0,
                    findState = -1,
                    wearRaw = -1,
                    ancConfirmedAt = 0L,
                    cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                    statusText = "缺少蓝牙权限，请重新授权"
                )
            }
        }
        if (wasActive) UsageTracker.onDisconnect(ctx, "蓝牙权限被撤销")
        stopForegroundService()
        log("检测到蓝牙权限被撤销，已安全停止连接与保活服务")
        notifyWidget()
    }

    fun restoreAfterProcessRestart(why: String): Boolean {
        if (!hasBtConnectPermission()) {
            onPermissionRevoked()
            return false
        }
        if (!isBluetoothEnabled() || isManualDisconnect() || st.connected || st.connecting || st.reconnecting) return false
        val dev: BluetoothDevice
        synchronized(this) {
            val now = System.currentTimeMillis()
            if (budgetEngine.isBudgetExhausted()) {
                log("进程恢复（$why）：重连预算已耗尽，停止自动重连")
                _state.update { it.copy(statusText = "重连次数用完，请点连接重试") }
                return false
            }
            if (budgetEngine.isRateLimitReached(now)) {
                log("进程恢复（$why）：1小时重连次数达上限，暂停自动重连")
                _state.update { it.copy(statusText = "重连太频繁，已暂停自动重连") }
                return false
            }
            dev = resolveLastDeviceLocked() ?: return false
        }
        log("进程恢复（$why）：重建上次耳机连接")
        connect(dev, byUser = false)
        return true
    }

    fun setForeground(fg: Boolean) {
        val was = appForeground
        appForeground = fg
        if (fg && !was) onForegroundResume()
    }

    fun onForegroundResume() {
        if (!hasBtConnectPermission()) {
            onPermissionRevoked()
            return
        }
        if (!isBluetoothEnabled()) return
        val dev: BluetoothDevice
        synchronized(this) {
            if (st.connected || st.connecting || st.reconnecting || isManualDisconnect()) return
            dev = resolveLastDeviceLocked() ?: return
            val now = System.currentTimeMillis()
            if (budgetEngine.isBudgetExhausted()) {
                if (!budgetEngine.tryReleaseOneAfterCooldown(now)) {
                    log("回前台：重连预算耗尽冷却中，不自动连（点连接可立即连）")
                    _state.update { it.copy(statusText = "重连次数用完，请点连接重试") }
                    return
                }
                persistBudgetLocked()
                log("回前台：预算冷却已满，放行一次试探重连")
            }
            if (budgetEngine.isRateLimitReached(now)) {
                log("回前台：1小时重连次数达上限，不自动连")
                _state.update { it.copy(statusText = "重连太频繁，已暂停自动重连") }
                return
            }
        }
        log("回前台，补排重连")
        connect(dev, byUser = false)
    }

    private fun screenOn(): Boolean = try {
        val pm = ctx.getSystemService(PowerManager::class.java)
        pm == null || pm.isInteractive
    } catch (_: Exception) {
        true
    }

    fun handleAclIntent(i: Intent) {
        if (BluetoothAdapter.ACTION_STATE_CHANGED == i.action) {
            val state = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                val wasActive: Boolean
                synchronized(this) {
                    wasActive = st.connected || st.connecting || st.reconnecting
                    reconnectGen.incrementAndGet()
                    closeSocketsLocked()
                    aclConnected = false
                    _state.update {
                        it.copy(
                            connected = false,
                            connecting = false,
                            reconnecting = false,
                            handshakeOk = false,
                            linkAlive = false,
                            batCaseLive = false,
                            chargeBits = 0,
                            findState = -1,
                            wearRaw = -1,
                            ancConfirmedAt = 0L,
                            cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                            statusText = "蓝牙已关闭"
                        )
                    }
                }
                if (wasActive) UsageTracker.onDisconnect(ctx, "蓝牙已关闭")
                stopForegroundService()
                log("系统蓝牙已关闭，暂停连接且不消耗重连预算")
                notifyWidget()
            } else if (state == BluetoothAdapter.STATE_ON) {
                synchronized(this) {
                    if (!st.connected && !st.connecting && !st.reconnecting && st.statusText == "蓝牙已关闭") {
                        _state.update { it.copy(statusText = "未连接") }
                    }
                }
                notifyWidget()
            }
            return
        }
        val d: BluetoothDevice = if (Build.VERSION.SDK_INT >= 33) {
            i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        } ?: return
        val mac = d.address
        synchronized(this) {
            val key = "${i.action}|$mac"
            val nowMs = System.currentTimeMillis()
            if (key == lastAclEventKey && nowMs - lastAclEventAt < 1500L) return
            lastAclEventKey = key
            lastAclEventAt = nowMs
        }
        if (BluetoothDevice.ACTION_BOND_STATE_CHANGED == i.action) {
            val bs = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
            if (bs == BluetoothDevice.BOND_NONE &&
                (mac.equals(lastMac(), true) || mac.equals(targetMac, true))
            ) {
                synchronized(this) {
                    reconnectGen.incrementAndGet()
                    closeSocketsLocked()
                    lastDevice = null
                    targetMac = ""
                    aclConnected = false
                    _state.update {
                        it.copy(
                            connected = false,
                            connecting = false,
                            reconnecting = false,
                            handshakeOk = false,
                            linkAlive = false,
                            batCaseLive = false,
                            chargeBits = 0,
                            findState = -1,
                            wearRaw = -1,
                            ancConfirmedAt = 0L,
                            cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                            statusText = "配对已删除"
                        )
                    }
                    resetBudgetLocked("配对已删除", true)
                }
                prefs.edit().remove("lastMac").remove("cacheMac").apply()
                stopForegroundService()
                log("配对已删除，清除上次耳机记录")
                notifyWidget()
            }
            return
        }
        if (!shouldHandleAclDevice(targetMac, lastMac(), mac)) return
        if (!hasBtConnectPermission()) {
            onPermissionRevoked()
            return
        }
        if (BluetoothDevice.ACTION_ACL_CONNECTED == i.action) {
            aclConnected = true
            val now = System.currentTimeMillis()
            if (now - lastAclAt < 2000L) return
            lastAclAt = now
            if (isManualDisconnect() || st.connected || st.connecting) return
            val background = !appForeground || !screenOn()
            val decision = synchronized(this) {
                val dec = budgetEngine.requestAclConnect(now, background)
                persistBudgetLocked()
                dec
            }
            when (decision) {
                is ReconnectBudgetEngine.Decision.Stop -> {
                    synchronized(this) {
                        aclReconnectJob?.cancel()
                        _state.update {
                            it.copy(
                                reconnecting = false,
                                connecting = false,
                                statusText = decision.uiStatus
                            )
                        }
                    }
                    stopForegroundService()
                    log(decision.reason)
                    notifyWidget()
                }
                is ReconnectBudgetEngine.Decision.Proceed -> {
                    if (decision.delayMs <= 0L) {
                        ensureForegroundService("ACL连接")
                        log("ACL 已连接，耳机回来，立即发起连接（attempt=${decision.attempt}/${ReconnectBudgetEngine.MAX_ATTEMPTS}）")
                        connect(d, byUser = false)
                    } else {
                        log("ACL 抖动退避：${decision.delayMs / 1000}s 后发起第 ${decision.attempt} 次重连")
                        deferAclConnect(d, decision.delayMs, decision.attempt)
                    }
                }
            }
        } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED == i.action) {
            aclConnected = false
            val now = System.currentTimeMillis()
            val wasShortOrConnecting = st.connecting || (st.connected && now - st.handshakeAt < 30_000L)
            val consumedFlap = synchronized(this) {
                val c = budgetEngine.onAclDisconnect(now, wasShortOrConnecting)
                if (c) persistBudgetLocked()
                c
            }
            if (consumedFlap) {
                log("ACL 频繁断开已计入重连预算（attempt=${budgetEngine.attempt}/${ReconnectBudgetEngine.MAX_ATTEMPTS}）")
            } else {
                log("ACL 已断开（入盒/离开）")
            }
            if (isManualDisconnect()) {
                stopForegroundService()
                notifyWidget()
                return
            }
            if (st.connected || st.connecting) {
                onLinkDead("ACL 已断开", reconnectGen.get())
                return
            }
            synchronized(this) {
                reconnectGen.incrementAndGet()
                aclReconnectJob?.cancel()
                closeSocketsLocked()
                val nextStatus = if (budgetEngine.isBudgetExhausted()) {
                    "重连次数用完，请点连接重试"
                } else {
                    "等待耳机回来"
                }
                _state.update {
                    it.copy(
                        reconnecting = false,
                        connecting = false,
                        linkAlive = false,
                        batCaseLive = false,
                        chargeBits = 0,
                        findState = -1,
                        wearRaw = -1,
                        ancConfirmedAt = 0L,
                        cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                        statusText = nextStatus
                    )
                }
            }
            stopForegroundService()
            notifyWidget()
        }
    }

    private fun deferAclConnect(d: BluetoothDevice, delayMs: Long, attempt: Int) {
        val gen = reconnectGen.get()
        aclReconnectJob?.cancel()
        _state.update {
            it.copy(
                reconnecting = true,
                statusText = "重连中…（${delayMs / 1000}s 后第 $attempt 次）"
            )
        }
        notifyWidget()
        aclReconnectJob = scope.launch {
            delay(delayMs.coerceAtLeast(500L))
            if (gen != reconnectGen.get() || !aclConnected || isManualDisconnect() ||
                st.connected || st.connecting
            ) {
                synchronized(this@GaiaClient) {
                    if (!st.connected && !st.connecting) {
                        _state.update { it.copy(reconnecting = false) }
                        stopForegroundService()
                    }
                }
                return@launch
            }
            try {
                if (d.bondState != BluetoothDevice.BOND_BONDED) {
                    _state.update { it.copy(reconnecting = false, statusText = "配对已删除") }
                    stopForegroundService()
                    return@launch
                }
            } catch (_: SecurityException) {
            }
            ensureForegroundService("ACL退避补连")
            connect(d, byUser = false)
        }
    }

    private fun saveCache(s: GaiaState) {
        // 条目 10：握手未完成前严禁落盘，防止握手前查询/脏数据污染本地缓存
        if (!s.handshakeOk) return
        val saveMode = if (lastConfirmedNoiseMode >= 0) lastConfirmedNoiseMode else prefs.getInt("cacheNoiseMode", -1)
        val saveLevel = if (lastConfirmedAncLevel >= 0) lastConfirmedAncLevel else prefs.getInt("cacheAncLevel", -1)
        val saveCase = if (s.batCaseLive) s.batCase else prefs.getInt("cacheBatCase", -1)
        val saveCaseAt = if (s.batCaseLive) s.batCaseAt else prefs.getLong("cacheBatCaseAt", 0L)
        val sig = "${s.batL}|${s.batR}|$saveCase|$saveMode|$saveLevel|${s.fw521}|${s.fwVerStr}|${s.deviceName}"
        if (sig == lastSavedCacheSig) return // 数据未变化时不重复落盘
        lastSavedCacheSig = sig
        prefs.edit()
            .putInt("cacheBatL", s.batL)
            .putInt("cacheBatR", s.batR)
            .putInt("cacheBatCase", saveCase)
            .putLong("cacheBatCaseAt", saveCaseAt)
            .putInt("cacheNoiseMode", saveMode)
            .putInt("cacheAncLevel", saveLevel)
            .putString("cacheFw521", s.fw521)
            .putString("cacheFwVer", s.fwVerStr)
            .putString("cacheDevName", s.deviceName)
            .apply()
    }

    fun refreshBatPoll() = startBatPoll(reconnectGen.get())

    private fun startBatPoll(gen: Int) {
        batPollJob?.cancel()
        if (RefreshCfg.batPollSec(ctx) <= 0) return
        batPollJob = scope.launch {
            while (isActive && gen == reconnectGen.get() && usable() && !isManualDisconnect()) {
                val sec = RefreshCfg.batPollSec(ctx)
                if (sec <= 0) return@launch
                delay(sec * 1000L)
                if (gen != reconnectGen.get() || !usable()) return@launch
                send(27, 519, ByteArray(0))
            }
        }
    }

    /** 自适应退避心跳（条目 2）：不 5s 硬唤醒；探活失败按 30s->60s->120s（后台 60s->120s->240s）退避并记录日志，连续3次失败判死。 */
    private fun startHeartbeat(gen: Int) {
        heartbeatJob?.cancel()
        heartbeatPolicy.onValidRx()
        heartbeatJob = scope.launch {
            while (isActive && gen == reconnectGen.get() && st.connected && st.handshakeOk && !isManualDisconnect()) {
                val background = !appForeground || !screenOn()
                val now = System.currentTimeMillis()
                if (writeInProgressSince > 0L && now - writeInProgressSince > 10_000L) {
                    log("发送阻塞超过10s，判定链路卡死")
                    onLinkDead("发送阻塞超时", gen)
                    return@launch
                }
                val action = synchronized(this@GaiaClient) {
                    heartbeatPolicy.evaluate(now, st.lastRxAt, background)
                }
                when (action) {
                    is HeartbeatBackoffPolicy.Action.Sleep -> {
                        delay(action.delayMs)
                    }
                    is HeartbeatBackoffPolicy.Action.SendProbe -> {
                        _state.update { it.copy(lastProbeAt = now) }
                        log("心跳探活第 ${action.failCount} 次（${(now - st.lastRxAt) / 1000}s 无收包，失败将退避至 ${action.nextBackoffMs / 1000}s）")
                        sendForce(519)
                        delay(HeartbeatBackoffPolicy.PROBE_ACK_WINDOW_MS)
                    }
                    is HeartbeatBackoffPolicy.Action.MarkUnresponsive -> {
                        _state.update { it.copy(linkAlive = false) }
                        log("心跳探活无响应（第 ${action.failCount} 次失败），退避 ${action.nextBackoffMs / 1000}s 后再探")
                        notifyWidget()
                        delay(action.nextBackoffMs)
                    }
                    is HeartbeatBackoffPolicy.Action.DeclareDead -> {
                        _state.update { it.copy(linkAlive = false) }
                        log("心跳判死：${action.reason}")
                        onLinkDead(action.reason, gen)
                        return@launch
                    }
                }
            }
        }
    }

    private fun versionFor(cmd: Int): Int =
        versionNegotiator.versionFor(cmd, framePolicy())

    fun connect(dev: BluetoothDevice, byUser: Boolean = true) {
        if (!hasBtConnectPermission()) {
            onPermissionRevoked()
            return
        }
        val gen: Int
        val switchedDevice: Boolean
        synchronized(this) {
            if (byUser) setManualDisconnect(false) else if (isManualDisconnect()) return
            // 仅当同设备链路确实存活或正在连接时去重；假死连接允许用户点连接重建
            if (((st.connected && st.linkAlive) || st.connecting) && dev.address.equals(st.deviceMac, true)) return
            switchedDevice = !dev.address.equals(prefs.getString("cacheMac", ""), true)
            if (byUser) resetBudgetLocked("主人点连接", true)
            gen = reconnectGen.incrementAndGet()
            closeSocketsLocked()
            lastDevice = dev
            targetMac = dev.address
            lastConfirmedNoiseMode = -1
            lastConfirmedAncLevel = -1
            val devName = try {
                dev.name.orEmpty()
            } catch (_: SecurityException) {
                ""
            }
            _state.update { cur ->
                val base = if (switchedDevice) GaiaState(reconnectAttempt = cur.reconnectAttempt) else cur
                base.copy(
                    batCaseLive = false,
                    chargeBits = 0,
                    linkAlive = false,
                    connecting = true,
                    connected = false,
                    handshakeOk = false,
                    statusText = if (cur.reconnecting) "重连中…" else "连接中…",
                    deviceName = devName.ifEmpty { base.deviceName },
                    deviceMac = dev.address
                )
            }
        }
        if (switchedDevice) UsageTracker.onDisconnect(ctx, "切换设备")
        notifyWidget()
        ensureForegroundService(if (byUser) "主人点连接" else "自动/ACL连接")

        Thread({
            var s: BluetoothSocket? = null
            try {
                val t0 = System.currentTimeMillis()
                s = dev.createRfcommSocketToServiceRecord(UUID_GAIA)
                synchronized(this) {
                    if (gen != reconnectGen.get()) {
                        closeQuiet(s)
                        return@Thread
                    }
                    connectingSocket = s
                }
                // 12s 看门狗只负责 RFCOMM connect() 阶段（连接成功后 connectingSocket 已置 null）
                val fs0 = s
                scope.launch {
                    delay(12_000L)
                    var kill = false
                    synchronized(this@GaiaClient) {
                        if (gen == reconnectGen.get() && connectingSocket === fs0) {
                            connectTimeoutGen = gen
                            kill = true
                        }
                    }
                    if (kill) {
                        log("RFCOMM 连接超时12s，看门狗关闭套接字自恢复")
                        closeQuiet(fs0)
                    }
                }
                s.connect()
                var cancelled = false
                var timedOut = false
                synchronized(this) {
                    when {
                        gen != reconnectGen.get() || isManualDisconnect() -> cancelled = true
                        gen == connectTimeoutGen -> {
                            timedOut = true
                            _state.update { it.copy(connecting = false) }
                            if (connectingSocket === s) connectingSocket = null
                        }
                        else -> {
                            socket = s
                            connectingSocket = null
                            out = s.outputStream
                            running = true
                            _state.update {
                                it.copy(
                                    connected = false,
                                    connecting = true,
                                    reconnecting = false,
                                    statusText = "已连接，握手中…",
                                    lastRxAt = System.currentTimeMillis()
                                )
                            }
                        }
                    }
                }
                if (cancelled) {
                    closeQuiet(s)
                    log("连接已被取消（手动断开或新连接），关闭刚连上的套接字")
                    return@Thread
                }
                if (timedOut) {
                    closeQuiet(s)
                    log("连接在看门狗判超时后才返回，按超时处理")
                    scheduleReconnectOrFail("连接超时，可点连接重连", gen)
                    return@Thread
                }
                log("RFCOMM 已连上 ${st.deviceMac}，耗时 ${System.currentTimeMillis() - t0}ms，开始协议版本协商")
                notifyWidget()
                val fs = s
                Thread({ readLoop(gen, fs) }, "gaia-reader").start()
                val hsVer = versionNegotiator.beginSession(dev.address, framePolicy())
                log("发起握手 768（按 MAC 协商版本 v$hsVer）")
                send(10, 768, ByteArray(0))
                scheduleHandshakeTimeout(gen, hsVer)
            } catch (e: Exception) {
                closeQuiet(s)
                var timeout: Boolean
                synchronized(this) {
                    if (gen != reconnectGen.get() || isManualDisconnect()) return@Thread
                    timeout = gen == connectTimeoutGen
                    if (connectingSocket === s) connectingSocket = null
                    _state.update { it.copy(connecting = false, connected = false, linkAlive = false) }
                }
                log(if (timeout) "连接超时（看门狗已关套接字）" else "连接失败 $e")
                scheduleReconnectOrFail(
                    if (timeout) "连接超时，可点连接重连" else "连接失败：${e.message}",
                    gen
                )
            }
        }, "gaia-connect").start()
    }

    fun reconnect(): Boolean {
        if ((st.connected && st.linkAlive) || st.connecting) return true
        val dev = synchronized(this) { resolveLastDeviceLocked() } ?: return false
        synchronized(this) { resetBudgetLocked("主人点连接上次耳机", true) }
        connect(dev, byUser = true)
        return true
    }

    private fun closeQuiet(s: BluetoothSocket?) {
        try {
            s?.close()
        } catch (_: Exception) {
        }
    }

    private fun scheduleHandshakeTimeout(gen: Int, tryingVer: Int) {
        handshakeTimeoutJob?.cancel()
        handshakeTimeoutJob = scope.launch {
            delay(2500L)
            if (gen != reconnectGen.get() || !st.connecting || st.handshakeOk) return@launch
            when (val step = versionNegotiator.onHandshakeFailure("v$tryingVer 握手超时")) {
                is GaiaVersionNegotiator.DowngradeResult.TryVersion -> {
                    log(step.reason)
                    send(10, 768, ByteArray(0))
                    scheduleHandshakeTimeout(gen, step.ver)
                }
                is GaiaVersionNegotiator.DowngradeResult.Failed -> {
                    log(step.reason)
                    _state.update { it.copy(statusText = "协议版本协商失败") }
                    onLinkDead(step.reason, gen)
                }
            }
        }
    }

    private fun closeSocketsLocked() {
        running = false
        batPollJob?.cancel()
        heartbeatJob?.cancel()
        batchJob?.cancel()
        aclReconnectJob?.cancel()
        handshakeTimeoutJob?.cancel()
        closeQuiet(socket)
        socket = null
        closeQuiet(connectingSocket)
        connectingSocket = null
        out = null
        val dropped = ArrayList<OutFrame>()
        writeQueue.drainTo(dropped)
        for (f in dropped) {
            notifyFrameDrop(f, "连接已关闭，帧未写出")
        }
        pendingQuery.clear()
    }

    private fun notifyFrameDrop(f: OutFrame, reason: String) {
        log("丢帧上报 cmd=${f.cmd}（$reason）")
        f.onWritten?.invoke(false, reason)
        _sendFailures.tryEmit(GaiaSendFailure(f.cmd, f.gen, reason))
    }

    fun disconnectManual(): Boolean {
        val was: Boolean
        synchronized(this) {
            was = st.connected || st.connecting || st.reconnecting
            setManualDisconnect(true)
            reconnectGen.incrementAndGet()
            resetBudgetLocked("手动断开", true)
            closeSocketsLocked()
            _state.update {
                it.copy(
                    connected = false,
                    connecting = false,
                    reconnecting = false,
                    handshakeOk = false,
                    linkAlive = false,
                    batCaseLive = false,
                    chargeBits = 0,
                    findState = -1,
                    wearRaw = -1,
                    ancConfirmedAt = 0L,
                    cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                    statusText = "已断开"
                )
            }
        }
        UsageTracker.onDisconnect(ctx, "手动断开")
        stopForegroundService()
        log("手动断开，自动重连已取消")
        notifyWidget()
        return was
    }

    /** 静默释放连接（如未开保活时正常退出 App）：断开链路但不写入手动断开锁，下次打开仍可自动连接。 */
    fun disconnectQuiet(reason: String = "应用退出") {
        val was: Boolean
        synchronized(this) {
            was = st.connected || st.connecting || st.reconnecting
            reconnectGen.incrementAndGet()
            closeSocketsLocked()
            _state.update {
                it.copy(
                    connected = false,
                    connecting = false,
                    reconnecting = false,
                    handshakeOk = false,
                    linkAlive = false,
                    batCaseLive = false,
                    chargeBits = 0,
                    findState = -1,
                    wearRaw = -1,
                    ancConfirmedAt = 0L,
                    cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                    statusText = "未连接"
                )
            }
        }
        if (was) UsageTracker.onDisconnect(ctx, reason)
        stopForegroundService()
        log("静默释放连接（$reason），保留下次自动重连")
        notifyWidget()
    }

    private fun scheduleReconnectOrFail(failText: String, expectGen: Int) {
        val gen: Int
        val delayMs: Long
        val attempt: Int
        synchronized(this) {
            if (expectGen != reconnectGen.get()) return
            if (st.connected || st.connecting) return
            val targetDev = resolveLastDeviceLocked()
            if (isManualDisconnect() || targetDev == null) {
                _state.update { it.copy(reconnecting = false, statusText = failText) }
                stopForegroundService()
                notifyWidget()
                return
            }
            if (!aclConnected && st.disconnectReason.contains("ACL")) {
                val nextStatus = if (budgetEngine.isBudgetExhausted()) {
                    "重连次数用完，请点连接重试"
                } else {
                    "等待耳机回来"
                }
                _state.update { it.copy(reconnecting = false, statusText = nextStatus) }
                stopForegroundService()
                notifyWidget()
                return
            }
            val background = !appForeground || !screenOn()
            if (background && !aclConnected) {
                _state.update { it.copy(reconnecting = false, statusText = "等待耳机回来") }
                stopForegroundService()
                notifyWidget()
                log("后台/息屏且 ACL 不在，停前台服务并等 ACL 事件")
                return
            }
            val now = System.currentTimeMillis()
            val decision = budgetEngine.requestScheduledReconnect(now, background)
            persistBudgetLocked()
            when (decision) {
                is ReconnectBudgetEngine.Decision.Stop -> {
                    _state.update { it.copy(reconnecting = false, statusText = decision.uiStatus) }
                    stopForegroundService()
                    notifyWidget()
                    log(decision.reason)
                    return
                }
                is ReconnectBudgetEngine.Decision.Proceed -> {
                    attempt = decision.attempt
                    delayMs = decision.delayMs
                    gen = reconnectGen.get()
                    _state.update {
                        it.copy(
                            reconnecting = true,
                            statusText = "重连中…（${delayMs / 1000}s 后第 $attempt 次）"
                        )
                    }
                }
            }
        }
        notifyWidget()
        scope.launch {
            delay(delayMs)
            val dev = synchronized(this@GaiaClient) {
                if (isManualDisconnect() || gen != reconnectGen.get() || st.connected) return@launch
                if ((!appForeground || !screenOn()) && !aclConnected) {
                    _state.update { it.copy(reconnecting = false, statusText = "等待耳机回来") }
                    stopForegroundService()
                    notifyWidget()
                    return@launch
                }
                resolveLastDeviceLocked()
            } ?: run {
                _state.update { it.copy(reconnecting = false, statusText = failText) }
                stopForegroundService()
                notifyWidget()
                return@launch
            }
            log("自动重连第 $attempt 次")
            connect(dev, byUser = false)
        }
    }

    private fun ensureWriter() {
        val t = writerThread
        if (t != null && t.isAlive) return
        synchronized(this) {
            val t2 = writerThread
            if (t2 != null && t2.isAlive) return
            writerThread = Thread({
                while (true) {
                    val f = try {
                        writeQueue.take()
                    } catch (_: InterruptedException) {
                        continue
                    }
                    if (f.gen != reconnectGen.get() || f.out !== out) {
                        notifyFrameDrop(f, "连接状态已变更，帧被丢弃")
                        continue
                    }
                    writeInProgressSince = System.currentTimeMillis()
                    try {
                        f.out.write(f.frame)
                        f.out.flush()
                    } catch (e: Exception) {
                        writeInProgressSince = 0L
                        val reason = "发送失败：${classify(e)}"
                        log("发送失败 cmd=${f.cmd} ${e.message}")
                        f.onWritten?.invoke(false, reason)
                        _sendFailures.tryEmit(GaiaSendFailure(f.cmd, f.gen, reason))
                        onLinkDead(reason, f.gen)
                        continue
                    }
                    writeInProgressSince = 0L
                    f.onWritten?.invoke(true, null)
                    if (logEnabled && devMode()) {
                        log("→ v${f.ver} vendor=${f.vendor} cmd=${f.cmd} (${describe(f.cmd)}) ${hex(f.frame)}")
                    }
                }
            }, "gaia-writer").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun isHandshakePhaseAllowed(vendor: Int, cmd: Int): Boolean {
        if (cmd == 768) return true
        if (vendor == 27 && cmd in QUERY_CMDS) return true
        return cmd == 548 || cmd == 1289 || cmd == (16387 or 0x8000)
    }

    fun sendForce(cmd: Int): Boolean = sendInternal(27, cmd, ByteArray(0), forceQuery = true, onWritten = null)

    fun send(vendor: Int, cmd: Int, payload: ByteArray): Boolean =
        sendInternal(vendor, cmd, payload, forceQuery = false, onWritten = null)

    fun send(cmd: Int, vararg payload: Int): Boolean {
        val p = ByteArray(payload.size)
        for (i in payload.indices) {
            if (payload[i] !in 0..255) {
                log("payload 值越界拒绝发送 cmd=$cmd")
                return false
            }
            p[i] = payload[i].toByte()
        }
        return send(27, cmd, p)
    }

    /** 真正等待 writer 线程写出并 flush 才返回成功；丢帧/写失败返回 Result.failure（条目 5）。 */
    suspend fun sendAwaitWrite(vendor: Int, cmd: Int, payload: ByteArray, forceQuery: Boolean = false): Result<Unit> {
        val deferred = CompletableDeferred<Result<Unit>>()
        val queued = sendInternal(vendor, cmd, payload, forceQuery = forceQuery) { ok, err ->
            if (!deferred.isCompleted) {
                deferred.complete(if (ok) Result.success(Unit) else Result.failure(IllegalStateException(err ?: "发送失败")))
            }
        }
        if (!queued) {
            return Result.failure(IllegalStateException(if (!st.usable) "未连接或链路无响应，未发送" else "发送队列忙或被拒绝"))
        }
        return deferred.await()
    }

    suspend fun sendAwaitWrite(cmd: Int, vararg payload: Int): Result<Unit> {
        val p = ByteArray(payload.size)
        for (i in payload.indices) {
            if (payload[i] !in 0..255) {
                return Result.failure(IllegalArgumentException("参数越界 cmd=$cmd"))
            }
            p[i] = payload[i].toByte()
        }
        return sendAwaitWrite(27, cmd, p, forceQuery = false)
    }

    suspend fun sendForceAwaitWrite(cmd: Int): Result<Unit> =
        sendAwaitWrite(27, cmd, ByteArray(0), forceQuery = true)

    private fun sendInternal(
        vendor: Int,
        cmd: Int,
        payload: ByteArray,
        forceQuery: Boolean,
        onWritten: ((Boolean, String?) -> Unit)?
    ): Boolean {
        if (payload.size > 255) {
            log("payload 超过255拒绝发送 cmd=$cmd")
            return false
        }
        val gen = reconnectGen.get()
        val o = out
        if (o == null || (!st.connected && !st.connecting)) {
            log("未连接，丢弃 cmd=$cmd")
            return false
        }
        if (!st.handshakeOk && !isHandshakePhaseAllowed(vendor, cmd)) {
            log("握手未完成，拒绝设置命令 cmd=$cmd")
            return false
        }
        if (st.handshakeOk && !st.linkAlive && !(vendor == 27 && cmd == 519)) {
            log("链路无响应，拒绝发送 cmd=$cmd")
            return false
        }
        var qkey: String? = null
        val sentAt = System.currentTimeMillis()
        if (vendor == 27 && cmd in QUERY_CMDS) {
            qkey = "$gen:$cmd:${hex(payload)}"
            val prev = pendingQuery[qkey]
            if (!forceQuery && prev != null && sentAt - prev < 2000L) {
                log("查询去重未发送 cmd=$cmd")
                return false
            }
            pendingQuery[qkey] = sentAt
        }
        val ver = versionFor(cmd)
        val f = ByteArrayOutputStream().apply {
            write(0xFF)
            write(ver)
            write(0)
            write(payload.size and 0xFF)
            write((vendor shr 8) and 0xFF)
            write(vendor and 0xFF)
            write((cmd shr 8) and 0xFF)
            write(cmd and 0xFF)
            write(payload)
        }.toByteArray()
        ensureWriter()
        if (!writeQueue.offer(OutFrame(gen, o, f, vendor, cmd, ver, onWritten))) {
            if (qkey != null) pendingQuery.remove(qkey)
            log("发送队列满（写阻塞？），丢弃 cmd=$cmd")
            _sendFailures.tryEmit(GaiaSendFailure(cmd, gen, "发送队列满"))
            return false
        }
        if (qkey != null) watchTimeout(cmd, sentAt, gen)
        return true
    }

    private fun watchTimeout(cmd: Int, sentAt: Long, gen: Int) {
        if (cmd != 581 && cmd != 630 && cmd != 521) return
        scope.launch {
            delay(1500L)
            if (gen != reconnectGen.get()) return@launch
            val r = lastRespAt[cmd]
            if (r != null && r >= sentAt) return@launch
            if (!st.connected && !st.connecting) return@launch
            log("cmd=$cmd (${describe(cmd)}) 查询超时，1.5s 无回包")
            _state.update {
                it.copy(
                    qvNoResp = it.qvNoResp || cmd == 581,
                    verNoResp = it.verNoResp || cmd == 521
                )
            }
            notifyWidget()
        }
    }

    private fun classify(e: Exception): String {
        val m = e.message.orEmpty().lowercase(Locale.US)
        return when {
            m.contains("socket closed") || m.contains("closed") -> "套接字被关闭（耳机断开/入盒/超距）"
            m.contains("read return: -1") || m.contains("eof") -> "对端关闭连接（EOF）"
            m.contains("timeout") || m.contains("timed out") -> "超时"
            m.contains("permission") || m.contains("security") -> "权限问题"
            else -> "${e.javaClass.simpleName}: ${e.message}"
        }
    }

    private fun onLinkDead(reason: String, gen: Int) {
        val newGen: Int
        synchronized(this) {
            if (gen != reconnectGen.get() || isManualDisconnect()) return
            if (!st.connected && !st.connecting) return
            newGen = reconnectGen.incrementAndGet()
            _state.update {
                it.copy(
                    connected = false,
                    handshakeOk = false,
                    connecting = false,
                    linkAlive = false,
                    batCaseLive = false,
                    chargeBits = 0,
                    findState = -1,
                    wearRaw = -1,
                    ancConfirmedAt = 0L,
                    cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                    disconnectReason = reason
                )
            }
            closeSocketsLocked()
        }
        UsageTracker.onDisconnect(ctx, reason)
        log("链路断开，原因分类：$reason")
        scheduleReconnectOrFail("连接已断开，可点连接重连", newGen)
    }

    private fun readLoop(gen: Int, sock: BluetoothSocket) {
        try {
            val input = sock.inputStream
            val buf = ByteArrayOutputStream()
            val tmp = ByteArray(1024)
            while (running && gen == reconnectGen.get()) {
                val n = input.read(tmp)
                if (n < 0) {
                    if (running && gen == reconnectGen.get()) {
                        onLinkDead("对端关闭连接（EOF，read=-1）", gen)
                    }
                    break
                }
                buf.write(tmp, 0, n)
                parse(buf, gen)
            }
        } catch (e: Exception) {
            if (running && gen == reconnectGen.get() && !isManualDisconnect()) {
                log("读取结束 ${e.message}")
                onLinkDead(classify(e), gen)
            }
        }
    }

    private fun parse(buf: ByteArrayOutputStream, gen: Int) {
        if (buf.size() > 16384) {
            log("接收缓冲过大，丢弃异常数据")
            buf.reset()
            return
        }
        val d = buf.toByteArray()
        val res = extractFramesDetailed(d)
        if (res.droppedBadChecksum > 0 || res.droppedBadVersion > 0 || res.droppedBadFlags > 0 || res.droppedBadVendor > 0 || res.droppedOversize > 0) {
            log(
                "入站帧过滤：坏校验=${res.droppedBadChecksum} 坏版本=${res.droppedBadVersion} " +
                    "坏标志=${res.droppedBadFlags} 假帧头=${res.droppedBadVendor} 超长=${res.droppedOversize}（已丢弃，不刷新心跳）"
            )
        }
        for (f in res.frames) {
            if (gen != reconnectGen.get()) return
            try {
                handle(gen, f.ver, f.vendor, f.cmd, f.payload, f.raw)
            } catch (e: Exception) {
                log("帧处理异常已隔离 cmd=${f.cmd} $e")
            }
        }
        buf.reset()
        if (res.consumed < d.size) buf.write(d, res.consumed, d.size - res.consumed)
    }

    private fun u(p: ByteArray, idx: Int): Int = if (idx < p.size) p[idx].toInt() and 0xFF else -1
    private fun bin(p: ByteArray, idx: Int): Int = u(p, idx).let { if (it == 0 || it == 1) it else -1 }
    private fun range(p: ByteArray, idx: Int, max: Int): Int = u(p, idx).let { if (it in 0..max) it else -1 }

    private fun handle(gen: Int, ver: Int, vendor: Int, rawCmd: Int, p: ByteArray, frame: ByteArray) {
        var deadReason: String? = null
        var shouldNotifyWidget = false
        var respEvent: GaiaResponse? = null
        var firstHandshake = false

        synchronized(this) {
            if (gen != reconnectGen.get()) return
            val now = System.currentTimeMillis()
            val resp = (rawCmd and 0x8000) != 0
            val cmd = rawCmd and 0x7FFF

            // 条目 10：先走入站门禁，未通过校验的坏帧/截断帧/握手前非法帧直接丢弃，不刷新心跳、不清待答、不落盘
            val verdict = GaiaInboundGate.validate(ver, vendor, rawCmd, p, st.handshakeOk)
            if (verdict is GaiaInboundGate.Verdict.Reject) {
                log("丢弃入站帧（${verdict.reason}），不刷新心跳")
                return
            }

            val failed = resp && p.isNotEmpty() && p[0].toInt() != 0 && cmd != 548
            if (logEnabled && devMode()) {
                log("← v$ver vendor=$vendor cmd=$rawCmd${if (resp) " 响应" else " 通知"} (${describe(cmd)}) ${hex(frame)}")
            }
            if (rawCmd == 0x8509 && vendor == 27) {
                heartbeatPolicy.onValidRx()
                _state.update { it.copy(lastRxAt = now, linkAlive = true) }
                sendTime()
                return
            }
            if (cmd == 16387 && vendor == 27) {
                heartbeatPolicy.onValidRx()
                _state.update { it.copy(lastRxAt = now, linkAlive = true, lastEvent = "事件码 ${u(p, 0)}") }
                send(27, 16387 or 0x8000, byteArrayOf(0))
                shouldNotifyWidget = true
            } else if (vendor == 10 && cmd == 768) {
                val gaiaVer = u(p, 1)
                if (u(p, 0) != 0) {
                    val status = u(p, 0)
                    // 握手失败走版本降级路径（例如 v4 -> v3）
                    when (val step = versionNegotiator.onHandshakeFailure("状态字 $status")) {
                        is GaiaVersionNegotiator.DowngradeResult.TryVersion -> {
                            log(step.reason)
                            send(10, 768, ByteArray(0))
                            scheduleHandshakeTimeout(gen, step.ver)
                        }
                        is GaiaVersionNegotiator.DowngradeResult.Failed -> {
                            handshakeTimeoutJob?.cancel()
                            _state.update {
                                it.copy(
                                    gaiaVer = gaiaVer,
                                    handshakeOk = false,
                                    linkAlive = false,
                                    statusText = "握手状态异常 $status"
                                )
                            }
                            log("${step.reason}，按链路断开处理")
                            shouldNotifyWidget = true
                            deadReason = "握手状态异常 $status"
                        }
                    }
                } else {
                    handshakeTimeoutJob?.cancel()
                    versionNegotiator.onHandshakeSuccess(targetMac, ver, framePolicy())
                    heartbeatPolicy.onValidRx()
                    lastRespAt[cmd] = now
                    pendingQuery.keys.removeAll { it.startsWith("$gen:$cmd:") }
                    firstHandshake = !st.handshakeOk
                    _state.update {
                        it.copy(
                            gaiaVer = gaiaVer,
                            handshakeOk = true,
                            handshakeAt = now,
                            connected = true,
                            connecting = false,
                            reconnecting = false,
                            linkAlive = true,
                            lastRxAt = now,
                            statusText = "已连接"
                        )
                    }
                    if (firstHandshake) {
                        if (targetMac.isNotEmpty()) {
                            prefs.edit().putString("lastMac", targetMac).putString("cacheMac", targetMac).apply()
                        }
                        UsageTracker.onConnect(ctx)
                        startBatPoll(gen)
                        startHeartbeat(gen)
                        // 握手通过后再发首屏查询批，彻底消除握手前状态污染
                        batchJob?.cancel()
                        batchJob = scope.launch {
                            val batchMs = RefreshCfg.batchMs(ctx)
                            val batch = if (devMode()) {
                                intArrayOf(514, 515, 516, 517, 519, 521, 630, 525, 560, 593)
                            } else {
                                intArrayOf(514, 515, 516, 517, 519, 521, 525, 560, 593)
                            }
                            for (c in batch) {
                                if (gen != reconnectGen.get() || !usable() || isManualDisconnect()) break
                                send(27, c, ByteArray(0))
                                if (batchMs > 0) delay(batchMs.toLong())
                            }
                        }
                        scope.launch {
                            delay(300_000L)
                            synchronized(this@GaiaClient) {
                                if (gen == reconnectGen.get() && usable()) {
                                    resetBudgetLocked("稳定连接5分钟", false)
                                }
                            }
                        }
                    }
                    shouldNotifyWidget = true
                }
            } else if (vendor == 27) {
                if (failed) {
                    pendingQuery.keys.removeAll { it.startsWith("$gen:$cmd:") }
                    val status = p[0].toInt() and 0xFF
                    log("  状态字=$status（失败，不解析覆盖状态、不刷新健康心跳）")
                    if (cmd in 514..519 && versionNegotiator.onVendor27V4Rejected(targetMac)) {
                        log("协议版本协商：cmd=$cmd v4 返回异常状态 $status，按 MAC 降级为统一 v3 并重查")
                        sendForce(cmd)
                    }
                    val mappedCmd = if (cmd == 305 && (u(p, 1) == 5 || u(p, 1) == 6)) 3050 + u(p, 1) else cmd
                    respEvent = GaiaResponse(mappedCmd, resp, status, gen, now)
                    shouldNotifyWidget = true
                } else {
                    heartbeatPolicy.onValidRx()
                    _state.update { it.copy(lastRxAt = now, linkAlive = true) }
                    lastRespAt[cmd] = now
                    pendingQuery.keys.removeAll { it.startsWith("$gen:$cmd:") }
                    if (cmd == 581 || cmd == 521) {
                        _state.update {
                            it.copy(
                                qvNoResp = if (cmd == 581) false else it.qvNoResp,
                                verNoResp = if (cmd == 521) false else it.verNoResp
                            )
                        }
                    }
                    applyVendor27FrameLocked(cmd, p, now)
                    val mappedCmd = if (cmd == 305 && (u(p, 1) == 5 || u(p, 1) == 6)) 3050 + u(p, 1) else cmd
                    respEvent = GaiaResponse(mappedCmd, resp, if (p.isNotEmpty()) p[0].toInt() and 0xFF else -1, gen, now)
                    shouldNotifyWidget = true
                }
            }
        }

        // 所有外部回调/小部件 IPC/FGS 均在释放锁后执行，避免阻塞蓝牙读线程
        if (firstHandshake) ensureForegroundService("握手完成")
        if (respEvent != null) _responses.tryEmit(respEvent!!)
        if (shouldNotifyWidget) notifyWidget()
        if (deadReason != null) onLinkDead(deadReason!!, gen)
    }

    private fun applyVendor27FrameLocked(cmd: Int, p: ByteArray, now: Long) {
        when (cmd) {
            519 -> if (p.size >= 4) {
                val l = u(p, 1)
                val r = u(p, 2)
                val c = u(p, 3)
                val caseLive = c <= 100 // 硬件仅在至少一只耳机在盒内时上报盒电量与充电状态
                val rawBits = u(p, 4).coerceAtLeast(0)
                val bits = if (caseLive) rawBits else (rawBits and 3)
                val next = _state.value.let { cur ->
                    cur.copy(
                        batL = if (l <= 100) l else -1,
                        batR = if (r <= 100) r else -1,
                        batCase = if (caseLive) c else cur.batCase,
                        batCaseLive = caseLive,
                        batCaseAt = if (caseLive) now else cur.batCaseAt,
                        chargeBits = bits,
                        cachedBat = if (l <= 100 || r <= 100) false else cur.cachedBat
                    )
                }
                _state.value = next
                saveCache(next)
                UsageTracker.onBattery(
                    ctx, next.batL, next.batR,
                    if (caseLive) next.batCase else -1,
                    caseLive, next.chargeBits, next.noiseMode
                )
            }
            525 -> if (p.size >= 2) {
                val w = u(p, 1)
                if (w != st.wearRaw) {
                    _state.update { it.copy(wearRaw = w) }
                    sendForce(519) // 佩戴/入盒状态变化强制查电量，不被 2s 去重吞掉
                }
            }
            521, 630 -> parseVersionLocked(cmd, p)
            539 -> parseProjectLocked(p)
            533 -> if (p.size >= 19) {
                val sn = String(p, 1, 18, StandardCharsets.US_ASCII).trim()
                _state.update { it.copy(sn = sn) }
            }
            541 -> {
                val sb = StringBuilder()
                var idx = 1
                while (idx + 1 < p.size) {
                    sb.append(u(p, idx)).append('=').append(u(p, idx + 1)).append(' ')
                    idx += 2
                }
                _state.update { it.copy(caps = sb.toString().trim()) }
            }
            560 -> if (p.size >= 4) {
                val newMode = range(p, 1, 2)
                val newLevel = range(p, 2, 4)
                val newSub = u(p, 3)
                val prevConfirmed = lastConfirmedNoiseMode
                val next = _state.value.copy(
                    noiseMode = newMode,
                    ancLevel = newLevel,
                    transSub = newSub,
                    ancConfirmedAt = now
                )
                _state.value = next
                if (newMode >= 0) {
                    lastConfirmedAncLevel = newLevel
                    if (newMode != prevConfirmed) {
                        lastConfirmedNoiseMode = newMode
                        UsageTracker.onAnc(ctx, newMode)
                    }
                }
                saveCache(next)
            }
            304 -> {
                // 条目 6：304 只是写 ACK，不落盘、不刷新 ancConfirmedAt，立刻发 560 读回确认
                sendForce(560)
            }
            629 -> if (p.size >= 2) {
                _state.update { it.copy(earEvent629 = u(p, 1)) }
                val g0 = reconnectGen.get()
                sendForce(519) // 开/合盒或入/出盒事件立即强制查盒电量
                scope.launch {
                    delay(500L)
                    if (g0 == reconnectGen.get() && usable()) sendForce(519)
                }
            }
            514 -> if (p.size >= 3) {
                _state.update { it.copy(doubleL = u(p, 1), doubleR = u(p, 2)) }
            }
            258 -> sendForce(514)
            561 -> if (p.size >= 4) {
                when (u(p, 1)) {
                    5 -> _state.update { it.copy(longL = u(p, 2), longR = u(p, 3)) }
                    6 -> _state.update { it.copy(tripleL = u(p, 2), tripleR = u(p, 3)) }
                }
            }
            305 -> if (p.size >= 2) {
                val sub = u(p, 1)
                if (sub == 5 || sub == 6) send(561, sub)
            }
            515 -> if (p.size >= 2) _state.update { it.copy(wearMonitor = bin(p, 1)) }
            259 -> sendForce(515)
            523 -> if (p.size >= 2) _state.update { it.copy(autoPlay = bin(p, 1)) }
            267 -> sendForce(523)
            593 -> if (p.size >= 2) _state.update { it.copy(lowLatency = bin(p, 1)) }
            337 -> sendForce(593)
            594 -> if (p.size >= 2) _state.update { it.copy(hearing = bin(p, 1)) }
            338 -> sendForce(594)
            595 -> if (p.size >= 2) _state.update { it.copy(hearingTone = bin(p, 1)) }
            339 -> sendForce(595)
            581 -> _state.update { it.copy(quickVoice = u(p, 1)) }
            325 -> sendForce(581)
            516 -> if (p.size >= 2) _state.update { it.copy(micMode = range(p, 1, 2)) }
            260 -> sendForce(516)
            517 -> if (p.size >= 2) _state.update { it.copy(aov = bin(p, 1)) }
            261 -> sendForce(517)
            544 -> if (p.size >= 2) _state.update { it.copy(findState = range(p, 1, 5)) }
            288 -> sendForce(544)
            588 -> if (p.size >= 2) _state.update { it.copy(dualSwitch = bin(p, 1)) }
            332 -> sendForce(588)
            585 -> parseDualLocked(p)
            587 -> {
                val mac = PrivacyMask.maskMac(macStr(p, 1))
                val ok = u(p, 7)
                _state.update {
                    it.copy(lastEvent = "双连接结果 $mac ${if (ok == 1) "成功" else "失败/状态$ok"}")
                }
                send(27, 585, ByteArray(0))
            }
            608 -> {
                val plausible = p.size >= 7 && !(p[1].toInt() == 0 && p[2].toInt() == 0 && p[3].toInt() == 0)
                _state.update { it.copy(localMac = if (plausible) macStr(p, 1) else "") }
                if (!plausible) log("  本机MAC 回包不完整（前段全零），视为未获取")
            }
            548 -> {
                try {
                    if (p.size > 3) {
                        val declared = (u(p, 1) shl 8) or u(p, 2)
                        val avail = p.size - 3
                        val len = minOf(declared, avail)
                        val json = String(p, 3, len, StandardCharsets.UTF_8)
                        val truncated = declared > avail || !json.trim().endsWith("}")
                        log("  548 JSON${if (truncated) "（截断/分片，容错丢弃不完整部分）" else ""}: $json")
                        val m = FW_PATTERN.matcher(json)
                        if (m.find()) {
                            val fw = m.group(1).orEmpty()
                            _state.update { it.copy(fwVerStr = fw) }
                        }
                    }
                } catch (e: Exception) {
                    log("  548 解析失败已丢弃: ${e.message}")
                }
                send(27, 548, byteArrayOf(0))
            }
        }
    }

    private fun parseVersionLocked(cmd: Int, p: ByteArray) {
        if (p.size < 10) return
        val swL = (u(p, 1) shl 8) or u(p, 2)
        val hwL = u(p, 3)
        val swR = (u(p, 4) shl 8) or u(p, 5)
        val hwR = u(p, 6)
        val next = if (cmd == 630 && p.size >= 12) {
            _state.value.copy(
                swL = swL, hwL = hwL, swR = swR, hwR = hwR,
                model = u(p, 7) or (u(p, 8) shl 8),
                swCase = u(p, 9), hwCase = u(p, 10), primary = u(p, 11)
            )
        } else {
            val fw521 = if (cmd == 521) "左SW$swL/右SW$swR/盒SW${u(p, 8)}" else _state.value.fw521
            _state.value.copy(
                fw521 = fw521,
                swL = swL, hwL = hwL, swR = swR, hwR = hwR,
                model = u(p, 7), swCase = u(p, 8), hwCase = u(p, 9), primary = u(p, 10)
            )
        }
        _state.value = next
        if (cmd == 521) saveCache(next)
    }

    private fun parseProjectLocked(p: ByteArray) {
        try {
            var i = 1
            val l1 = u(p, i++)
            var proj = st.project
            var plat = st.platform
            if (l1 > 0 && i + l1 <= p.size) {
                proj = String(p, i, l1, StandardCharsets.UTF_8)
                i += l1
            }
            val l2 = u(p, i++)
            if (l2 > 0 && i + l2 <= p.size) {
                plat = String(p, i, l2, StandardCharsets.UTF_8)
            }
            _state.update { it.copy(project = proj, platform = plat) }
        } catch (_: Exception) {
        }
    }

    private fun parseDualLocked(p: ByteArray) {
        val list = mutableListOf<DualDevice>()
        try {
            val count = u(p, 1)
            var i = 2
            for (k in 0 until count) {
                if (i + 11 > p.size) return
                val mb = p.copyOfRange(i, i + 6)
                val mac = macStr(p, i)
                val state = u(p, i + 9)
                val nl = u(p, i + 10)
                if (nl < 0 || i + 11 + nl > p.size) return
                val name = if (nl > 0) String(p, i + 11, nl, StandardCharsets.UTF_8) else mac
                list.add(DualDevice(mac, name, state, mb))
                i += 11 + nl
            }
            if (count < 0 || list.size != count) return
        } catch (_: Exception) {
            return
        }
        _state.update { it.copy(dualDevices = list) }
    }

    private fun sendTime() {
        val c = Calendar.getInstance()
        val y = c.get(Calendar.YEAR)
        send(
            27, 1289,
            byteArrayOf(
                (y / 100).toByte(),
                (y % 100).toByte(),
                (c.get(Calendar.MONTH) + 1).toByte(),
                c.get(Calendar.DAY_OF_MONTH).toByte(),
                c.get(Calendar.HOUR_OF_DAY).toByte(),
                c.get(Calendar.MINUTE).toByte(),
                c.get(Calendar.SECOND).toByte()
            )
        )
    }
}
