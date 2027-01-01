package com.asny374.twsair3pro.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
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
import kotlinx.coroutines.CancellationException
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
         * - 严格先验版本(3/4)、flags(仅 bit0 校验和 / bit1 长度扩展)、长度上限(<=1024)、vendor(10/27)、已知指令及每指令合理载荷上限；
         * - 假帧头（非法 vendor、未知指令或超出该指令合理载荷上限）立即跳过 1 字节重同步，不堵死后续有效帧；
         * - 合法长载荷分片帧（如 548/585/533）未收齐时耐心等待下一批字节，绝不扫描其载荷误杀真帧头；
         * - 若 flags bit0 置位，校验末字节异或校验和，坏校验和丢弃并跳过 1 字节重同步。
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
                val maxPlausible = GaiaInboundGate.maxPlausiblePayloadLen(vendor, cmd)
                if (maxPlausible < 0 || len > maxPlausible) {
                    badVendor++
                    i++
                    continue
                }
                val hasChecksum = (flags and 1) != 0
                val total = hdr + len + if (hasChecksum) 1 else 0
                if (d.size - i < total) {
                    // 合法已知指令且长度在合理上限内的分片帧，直接等待后续 RFCOMM 字节，绝不扫描载荷误杀真帧头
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

        /** 通过受保护反射查询设备底层 ACL 连接状态（不可用时返回 null，绝不崩溃）。 */
        internal fun probeDeviceAclConnected(dev: BluetoothDevice): Boolean? = try {
            val m = dev.javaClass.getMethod("isConnected")
            m.invoke(dev) as? Boolean
        } catch (_: Exception) {
            null
        }

        internal fun extractFrames(d: ByteArray): Pair<List<ParsedFrame>, Int> {
            val res = extractFramesDetailed(d)
            return res.frames to res.consumed
        }

        @Volatile
        private var instance: GaiaClient? = null

        fun get(c: Context): GaiaClient =
            instance ?: synchronized(this) {
                instance ?: GaiaClient(c.applicationContext).also {
                    instance = it
                    it.notifyWidget()
                }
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

    // Activity 销毁后仍需等待停铃写出，再关闭当前连接。
    internal fun launchDisconnect(block: suspend () -> Unit): Job =
        scope.launch(Dispatchers.Main.immediate) { block() }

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
    private val pendingQuery = PendingQueries()
    private val lastRespAt = ConcurrentHashMap<Int, Long>()
    @Volatile private var manualDisconnect = false
    private val reconnectGen = AtomicInteger(0)

    private enum class EnqueueStatus { ENQUEUED, DEDUPED, FAILED }

    private data class OutFrame(
        val gen: Int,
        val frame: ByteArray,
        val vendor: Int,
        val cmd: Int,
        val ver: Int,
        val query: PendingQueries.Entry? = null,
        val onWritten: ((Boolean, String?) -> Unit)? = null,
        @Volatile var cancelled: Boolean = false
    )

    private val writeDispatcher: GaiaWriteDispatcher<OutFrame> = GaiaWriteDispatcher(
        capacity = 64,
        writeTimeoutMs = 5_000L,
        currentGen = { reconnectGen.get() },
        currentOut = { out },
        onWrittenSuccess = { f ->
            if (!f.cancelled) {
                f.onWritten?.invoke(true, null)
            }
            if (logEnabled && devMode()) {
                log("→ v${f.ver} vendor=${f.vendor} cmd=${f.cmd} (${describe(f.cmd)}) ${hex(f.frame)}")
            }
        },
        onFrameDrop = { f, reason -> notifyFrameDrop(f, reason) },
        onWriteException = { f, e ->
            f.query?.let(pendingQuery::drop)
            val reason = "发送失败：${classify(e)}"
            log("发送失败 cmd=${f.cmd} ${e.message}")
            if (!f.cancelled) {
                f.onWritten?.invoke(false, reason)
                _sendFailures.tryEmit(GaiaSendFailure(f.cmd, f.gen, reason))
            }
            onLinkDead(reason, f.gen)
        },
        onStall = { stalledGen, reason ->
            log("独立写看门狗触发：$reason")
            closeQuiet(socket)
            onLinkDead(reason, stalledGen)
        }
    )
    @Volatile private var readerThread: Thread? = null
    @Volatile private var connectTimeoutGen = -1

    private val budgetEngine = ReconnectBudgetEngine(
        initialAttempt = prefs.getInt("reconnectAttempt", 0),
        initialExhaustedAt = prefs.getLong("budgetExhaustedAt", 0L),
        initialHistory = loadReconnectHistory()
    )
    private val heartbeatPolicy = HeartbeatBackoffPolicy()
    private val versionNegotiator = GaiaVersionNegotiator(object : GaiaVersionNegotiator.Store {
        override fun getInt(key: String, def: Int): Int = prefs.getInt(key, def)
        override fun putInt(key: String, value: Int) { prefs.edit().putInt(key, value).apply() }
        override fun getLong(key: String, def: Long): Long = prefs.getLong(key, def)
        override fun putLong(key: String, value: Long) { prefs.edit().putLong(key, value).apply() }
        override fun remove(key: String) { prefs.edit().remove(key).apply() }
    })
    private var handshakeTimeoutJob: Job? = null
    private var handshakeSeq = 0
    private var widgetAncJob: Job? = null

    private val ACL_UNKNOWN = 0
    private val ACL_CONNECTED = 1
    private val ACL_DISCONNECTED = 2

    @Volatile private var appForeground = false
    @Volatile private var lastAclAt = 0L
    private var lastAclEventKey = ""
    private var lastAclEventAt = 0L
    @Volatile private var targetMac = prefs.getString("targetMac", "").orEmpty()
        .ifBlank { prefs.getString("lastMac", "").orEmpty() }
    @Volatile private var aclState = ACL_UNKNOWN
    @Volatile private var lastConfirmedNoiseMode = -1
    @Volatile private var lastConfirmedAncLevel = -1
    @Volatile private var lastSavedCacheSig = ""
    @Volatile private var lastStandbyFlag = false
    @Volatile private var lastWakeSyncAt = 0L
    @Volatile private var lastWidgetPollAt = 0L

    private val seenDeviceNames = LinkedHashSet<String>()
    private val seenMacs = LinkedHashSet<String>()
    private val seenSns = LinkedHashSet<String>()

    private var batPollJob: Job? = null
    private var heartbeatJob: Job? = null
    private var batchJob: Job? = null
    private var aclReconnectJob: Job? = null
    private var stableBudgetJob: Job? = null

    init {
        prefs.getString("cacheDevName", "").orEmpty().takeIf { it.isNotBlank() }?.let { recordSensitiveName(it) }
        targetMac.takeIf { it.isNotBlank() }?.let { recordSensitiveMac(it) }
        try {
            // 进程存活期间由单一动态接收器毫秒级响应 ACL + A2DP/HFP 已连接事件；
            // AclWakeReceiver 在 GaiaClient.peek() != null 时直接退出，保持绝对互斥无重复触发
            val f = IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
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
            log("GaiaClient 动态蓝牙接收器注册失败: $e")
        }
        try {
            val pf = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            }
            val pRecv = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) = handlePowerIntent(i)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(pRecv, pf, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(pRecv, pf)
            }
        } catch (e: Exception) {
            log("GaiaClient 亮屏/省电接收器注册失败: $e")
        }
    }

    private fun loadReconnectHistory(): List<Long> {
        val raw = prefs.getString("reconnectHistory", "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split(",").mapNotNull { it.trim().toLongOrNull() }
    }

    private fun recordSensitiveName(name: String) {
        if (name.isBlank()) return
        synchronized(seenDeviceNames) {
            if (seenDeviceNames.size >= 32 && name !in seenDeviceNames) {
                seenDeviceNames.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
            }
            seenDeviceNames.add(name)
        }
    }

    private fun recordSensitiveMac(mac: String) {
        if (mac.isBlank()) return
        synchronized(seenMacs) {
            if (seenMacs.size >= 32 && mac !in seenMacs) {
                seenMacs.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
            }
            seenMacs.add(mac)
        }
    }

    private fun recordSensitiveSn(sn: String) {
        if (sn.isBlank()) return
        synchronized(seenSns) {
            if (seenSns.size >= 16 && sn !in seenSns) {
                seenSns.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
            }
            seenSns.add(sn)
        }
    }

    fun knownSensitiveNames(): List<String> = synchronized(seenDeviceNames) { seenDeviceNames.toList() }
    fun knownSensitiveMacs(): List<String> = synchronized(seenMacs) { seenMacs.toList() }
    fun knownSensitiveSns(): List<String> = synchronized(seenSns) { seenSns.toList() }

    fun isAppForeground(): Boolean = appForeground
    fun currentTargetMac(): String = targetMac

    fun resetProtocolNegotiation() {
        val macs = listOf(targetMac, lastMac(), st.deviceMac).filter { it.isNotBlank() }.distinct()
        for (m in macs) versionNegotiator.clearProfile(m)
        log("已清除设备协议协商缓存，下次连接将重新探测 v4/v3")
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
    fun autoPowerSave(): Boolean = prefs.getBoolean("autoPowerSave", true)

    fun setAutoPowerSave(b: Boolean) {
        prefs.edit().putBoolean("autoPowerSave", b).apply()
        onPowerConditionsChanged(if (b) "开启后台自动省电" else "关闭后台自动省电")
    }

    fun isSystemPowerSave(): Boolean = try {
        ctx.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
    } catch (_: Exception) {
        false
    }

    internal fun currentPowerDecision(
        hasWidgets: Boolean = TwsWidget.hasActiveWidgets(ctx)
    ): BackgroundPowerPolicy.Decision {
        val s = st
        val standby = UsageTracker.evaluateStandby(
            usable = s.usable,
            batL = s.batL,
            batR = s.batR,
            chargeBits = s.chargeBits,
            wearRaw = s.wearRaw,
            wearMonitor = s.wearMonitor
        ).first
        return BackgroundPowerPolicy.evaluate(
            BackgroundPowerPolicy.Input(
                connected = s.connected,
                usable = s.usable,
                appForeground = appForeground,
                screenOn = screenOn(),
                hasWidgets = hasWidgets,
                autoPowerSave = autoPowerSave(),
                systemPowerSave = isSystemPowerSave(),
                earbudStandby = standby,
                devCustomWidgetMs = RefreshCfg.customWidgetMs(ctx)
            )
        )
    }

    fun isDeepPowerSave(): Boolean = currentPowerDecision().heartbeatDeepSleep

    fun widgetSyncIntervalMs(hasWidgets: Boolean = true): Long =
        currentPowerDecision(hasWidgets = hasWidgets).widgetSyncIntervalMs

    /** 按到期时间（max(lastRxAt, lastWidgetPollAt) + 当前档位周期）返回下一次小部件同步延迟（ms），0 表示不调度。 */
    fun widgetNextSyncDelayMs(now: Long = System.currentTimeMillis(), hasWidgets: Boolean = true): Long {
        val intervalMs = widgetSyncIntervalMs(hasWidgets = hasWidgets)
        if (intervalMs <= 0L) return 0L
        val anchor = maxOf(st.lastRxAt, lastWidgetPollAt)
        return BackgroundPowerPolicy.nextWidgetSyncDelayMs(now, anchor, intervalMs)
    }

    fun powerPolicySummary(): String = currentPowerDecision().label()

    private fun handlePowerIntent(i: Intent) {
        when (i.action) {
            Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> onScreenWake(i.action.orEmpty())
            Intent.ACTION_SCREEN_OFF -> onPowerConditionsChanged("息屏")
            PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> onPowerConditionsChanged("系统省电模式变更")
        }
    }

    private fun onScreenWake(source: String) {
        if (!hasBtConnectPermission() || !isBluetoothEnabled()) {
            TwsWidget.refreshImmediate(ctx)
            return
        }
        val now = System.currentTimeMillis()
        val s = st
        if (s.usable) {
            val gen = reconnectGen.get()
            startHeartbeat(gen, resetFails = false)
            startBatPoll(gen)
            val shouldSync = BackgroundPowerPolicy.shouldImmediateSyncOnWake(
                now = now,
                usable = true,
                lastRxAt = s.lastRxAt,
                ancConfirmedAt = s.ancConfirmedAt
            )
            // 解锁（USER_PRESENT）若锁屏亮屏触发的那次同步尚未收到回包，允许立即补发一次，确保桌面秒刷最新状态
            val allowUnlockRetry = source == Intent.ACTION_USER_PRESENT && s.lastRxAt < lastWakeSyncAt
            if (shouldSync && (now - lastWakeSyncAt >= 1_500L || allowUnlockRetry)) {
                lastWakeSyncAt = now
                log("亮屏/解锁即时同步状态（$source）")
                sendForce(519)
                sendForce(560)
                if (s.wearMonitor != 0) send(27, 525, ByteArray(0))
            }
            TwsWidget.refreshImmediate(ctx)
            return
        }
        // R2-1（P0）：息屏深度省电降级为 linkAlive=false（connected && handshakeOk && !usable）时，亮屏必须立即发 519 唤醒探活
        if (s.connected && s.handshakeOk) {
            val gen = reconnectGen.get()
            startHeartbeat(gen, resetFails = false)
            if (now - lastWakeSyncAt >= 1_500L || source == Intent.ACTION_USER_PRESENT) {
                lastWakeSyncAt = now
                log("亮屏/解锁唤醒探测陈旧链路（$source）")
                sendForce(519)
            }
            TwsWidget.refreshImmediate(ctx)
            return
        }
        if (!s.connected && !s.connecting && !isManualDisconnect() && fgService()) {
            val online = synchronized(this) {
                resolveLastDeviceLocked()?.let { probeDeviceAclConnected(it) == true } == true
            }
            if (online) {
                requestAutoConnect("亮屏/小部件自动同步", allowCooldownRelease = true, interruptBackoff = true)
            }
        }
        TwsWidget.refreshImmediate(ctx)
    }

    /** 电源/屏幕/待机/前后台状态变化时动态切换省电档位：息屏即停小部件轮询与高频心跳，亮屏立即恢复。 */
    private fun onPowerConditionsChanged(why: String) {
        val dec = currentPowerDecision()
        log("后台省电策略更新（$why）：${dec.label()}")
        val gen = reconnectGen.get()
        if (st.connected && st.handshakeOk && !isManualDisconnect()) {
            startHeartbeat(gen, resetFails = false)
            startBatPoll(gen)
        } else {
            batPollJob?.cancel()
        }
        if (dec.widgetSyncIntervalMs <= 0L) {
            TwsWidget.pausePeriodicRefresh()
        } else {
            TwsWidget.refreshImmediate(ctx)
        }
    }

    /** 小部件亮屏周期刷新回调：按到期时间（lastRxAt + 当前档位周期）判断是否需要主动拉取最新电量与降噪。 */
    fun onWidgetPeriodicSync(): Boolean {
        val dec = currentPowerDecision(hasWidgets = true)
        val intervalMs = dec.widgetSyncIntervalMs
        if (intervalMs <= 0L) return false
        val s = st
        val now = System.currentTimeMillis()
        if (BackgroundPowerPolicy.shouldPollHardwareOnTick(now, s.usable, s.lastRxAt, intervalMs)) {
            if (send(27, 519, ByteArray(0))) {
                lastWidgetPollAt = now
            }
            if (s.ancConfirmedAt <= 0L || now - s.ancConfirmedAt >= intervalMs) {
                send(27, 560, ByteArray(0))
            }
        }
        return true
    }

    /** 小部件主动可见/更新（如刚添加到桌面或调整尺寸）时立刻同步硬件状态。 */
    fun onWidgetVisibleSync() {
        val s = st
        val now = System.currentTimeMillis()
        if (s.usable) {
            if (BackgroundPowerPolicy.shouldImmediateSyncOnWake(now, true, s.lastRxAt, s.ancConfirmedAt)) {
                sendForce(519)
                sendForce(560)
            }
        } else if (s.connected && s.handshakeOk) {
            // R2-1：链路处于 stale/无响应态时立刻发 519 探活恢复
            sendForce(519)
        } else if (!s.connected && !s.connecting && !isManualDisconnect() &&
            fgService() && hasBtConnectPermission() && isBluetoothEnabled()
        ) {
            val online = synchronized(this) {
                resolveLastDeviceLocked()?.let { probeDeviceAclConnected(it) == true } == true
            }
            if (online) {
                requestAutoConnect("小部件刷新同步", allowCooldownRelease = true, interruptBackoff = true)
            }
        }
    }

    /** 主动探活当前连接（供控制页链路无响应卡片或手动唤醒调用）。 */
    fun probeLinkNow(): Boolean {
        val s = st
        if (!s.connected || !s.handshakeOk) return false
        val ok = sendForce(519)
        if (s.usable) sendForce(560)
        return ok
    }

    /** 清空统计或重新开启统计后，立即将当前设备的待机态与已确认降噪档位同步进 UsageTracker。 */
    fun syncUsageStateNow() {
        val s = st
        if (!s.connected) return
        if (s.noiseMode in 0..2 && s.ancConfirmedAt >= s.handshakeAt && s.ancConfirmedAt > 0L) {
            UsageTracker.onAnc(ctx, s.noiseMode)
        }
        syncUsageStandby(s)
    }

    fun lastMac(): String = prefs.getString("lastMac", "").orEmpty()
    fun devMode(): Boolean = prefs.getBoolean("devMode", false)

    fun setDevMode(b: Boolean) {
        prefs.edit().putBoolean("devMode", b).apply()
        if (!b) clearLog()
    }

    fun isManualDisconnect(): Boolean =
        manualDisconnect || prefs.getBoolean("manualDisconnect", false)

    /** 停铃期间若写出失败，不允许 onLinkDead 抢先换代并重连。关闭套接字时再持久化。 */
    @Synchronized
    internal fun prepareManualDisconnect(expectedGen: Int): Boolean {
        if (expectedGen != gen()) return false
        manualDisconnect = true
        return true
    }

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

    private fun notifyWidget(immediate: Boolean = false) {
        if (immediate) TwsWidget.refreshImmediate(ctx) else TwsWidget.refreshThrottled(ctx)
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
        val now = System.currentTimeMillis()
        val hist = budgetEngine.exportHistory(now).joinToString(",")
        _state.update { it.copy(reconnectAttempt = budgetEngine.attempt) }
        prefs.edit()
            .putInt("reconnectAttempt", budgetEngine.attempt)
            .putLong("budgetExhaustedAt", budgetEngine.exhaustedAt)
            .putString("reconnectHistory", hist)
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

    /** 进程重建后若 lastDevice 为 null，从持久化 targetMac/lastMac 恢复设备实例（条目 3）。 */
    private fun resolveLastDeviceLocked(): BluetoothDevice? {
        lastDevice?.let { return it }
        val mac = targetMac.ifBlank { prefs.getString("targetMac", "").orEmpty() }.ifBlank { lastMac() }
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
                    wearMonitorConfirmedAt = 0L,
                    lowLatencyConfirmedAt = 0L,
                    widgetAncHint = "",
                    cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                    statusText = "缺少蓝牙权限，请重新授权"
                )
            }
            if (wasActive) UsageTracker.onDisconnect(ctx, "蓝牙权限被撤销")
        }
        stopForegroundService()
        log("检测到蓝牙权限被撤销，已安全停止连接与保活服务")
        notifyWidget()
    }

    /**
     * 统一的自动连接入口（条目 1、3）：冷启动 autoConnectLast、回前台、蓝牙重开均必须走此入口，
     * 严格受重连预算与 1 小时频控约束并持久化计数，彻底消除绕过预算的漏洞。
     * 当 interruptBackoff=true（如用户切回前台）时，打断正在休眠的长后台退避定时器立即发起连接。
     */
    fun requestAutoConnect(
        why: String,
        allowCooldownRelease: Boolean = true,
        interruptBackoff: Boolean = false
    ): Boolean {
        if (!hasBtConnectPermission()) return false
        if (!isBluetoothEnabled() || isManualDisconnect() || st.connected || st.connecting) {
            return false
        }
        if (st.reconnecting && !interruptBackoff) {
            return false
        }
        val dev: BluetoothDevice
        synchronized(this) {
            if (st.connected || st.connecting || isManualDisconnect()) return false
            if (st.reconnecting && !interruptBackoff) return false
            dev = resolveLastDeviceLocked() ?: return false
            val onlineInOs = probeDeviceAclConnected(dev) == true
            if (onlineInOs) aclState = ACL_CONNECTED
            val now = System.currentTimeMillis()
            val decision = budgetEngine.requestAutoConnect(
                now = now,
                allowCooldownRelease = allowCooldownRelease,
                deviceOnlineInOs = onlineInOs,
                mac = dev.address
            )
            persistBudgetLocked()
            when (decision) {
                is ReconnectBudgetEngine.Decision.Stop -> {
                    log("自动连接（$why）：${decision.reason}")
                    _state.update { it.copy(statusText = decision.uiStatus) }
                    return false
                }
                is ReconnectBudgetEngine.Decision.Proceed -> {
                    if (st.reconnecting) {
                        aclReconnectJob?.cancel()
                        _state.update { it.copy(reconnecting = false) }
                    }
                    log("自动连接（$why${if (onlineInOs) "·蓝牙已在线" else ""}）：允许发起（attempt=${decision.attempt}/${ReconnectBudgetEngine.MAX_ATTEMPTS}）")
                }
            }
        }
        connect(dev, byUser = false, budgetAccounted = true)
        return true
    }

    fun restoreAfterProcessRestart(why: String): Boolean {
        if (!fgService()) {
            log("进程恢复（$why）：前台保活开关已关闭，不自动重连")
            return false
        }
        if (!hasBtConnectPermission()) {
            onPermissionRevoked()
            return false
        }
        if (!isBluetoothEnabled()) {
            _state.update { it.copy(statusText = "蓝牙已关闭") }
            notifyWidget()
            return false
        }
        if (isManualDisconnect() || st.connected || st.connecting || st.reconnecting) return false
        val dev: BluetoothDevice
        synchronized(this) {
            val resolved = resolveLastDeviceLocked()
            if (resolved == null) {
                val hadTarget = targetMac.isNotBlank() || lastMac().isNotBlank()
                if (hadTarget) {
                    _state.update { it.copy(statusText = "配对已删除") }
                    notifyWidget()
                }
                log("进程恢复（$why）：未能找到已配对目标耳机")
                return false
            }
            dev = resolved
            aclState = when (probeDeviceAclConnected(dev)) {
                true -> ACL_CONNECTED
                false -> ACL_DISCONNECTED
                null -> ACL_UNKNOWN
            }
            val now = System.currentTimeMillis()
            val decision = budgetEngine.requestAutoConnect(now, allowCooldownRelease = true)
            persistBudgetLocked()
            when (decision) {
                is ReconnectBudgetEngine.Decision.Stop -> {
                    log("进程恢复（$why）：${decision.reason}")
                    _state.update { it.copy(statusText = decision.uiStatus) }
                    notifyWidget()
                    return false
                }
                is ReconnectBudgetEngine.Decision.Proceed -> {
                    log("进程恢复（$why）：重建上次耳机连接（attempt=${decision.attempt}/${ReconnectBudgetEngine.MAX_ATTEMPTS}）")
                }
            }
        }
        connect(dev, byUser = false, budgetAccounted = true)
        return true
    }

    fun setForeground(fg: Boolean) {
        val was = appForeground
        appForeground = fg
        if (fg && !was) {
            onForegroundResume()
        } else if (!fg && was) {
            onPowerConditionsChanged("退至后台")
        }
    }

    fun onForegroundResume() {
        if (!hasBtConnectPermission()) return
        if (!isBluetoothEnabled()) return
        // 条目 8：已连接状态回到前台时，若超过 15s 未收到帧，立即触发一次 519 探活，避免沿用后台长退避装活
        synchronized(this) {
            if (st.connected && st.handshakeOk) {
                val now = System.currentTimeMillis()
                if (now - st.lastRxAt >= 15_000L && heartbeatPolicy.requestImmediateProbe(now)) {
                    _state.update { it.copy(lastProbeAt = now) }
                    log("回前台检测链路新鲜度，立即发 519 探活")
                    if (!sendForce(519)) {
                        _state.update { it.copy(linkAlive = false) }
                        notifyWidget()
                    }
                }
                // 即使刚有收包也要恢复前台检查周期，避免继续睡后台 60s 周期。
                startHeartbeat(reconnectGen.get(), resetFails = false)
                return
            }
        }
        requestAutoConnect("回前台", allowCooldownRelease = true, interruptBackoff = true)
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
                    aclState = ACL_DISCONNECTED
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
                            wearMonitorConfirmedAt = 0L,
                            lowLatencyConfirmedAt = 0L,
                            widgetAncHint = "",
                            cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                            statusText = "蓝牙已关闭"
                        )
                    }
                    if (wasActive) UsageTracker.onDisconnect(ctx, "蓝牙已关闭")
                }
                stopForegroundService()
                log("系统蓝牙已关闭，暂停连接且不消耗重连预算")
                notifyWidget(immediate = true)
            } else if (state == BluetoothAdapter.STATE_ON) {
                synchronized(this) {
                    if (!st.connected && !st.connecting && !st.reconnecting && st.statusText == "蓝牙已关闭") {
                        _state.update { it.copy(statusText = "未连接") }
                    }
                }
                notifyWidget()
                // 系统蓝牙重新打开后稍等 1.5s 尝试自动回连（若耳机已自动连上 A2DP/ACL）
                if (!isManualDisconnect() && (appForeground || fgService())) {
                    val gen = reconnectGen.get()
                    scope.launch {
                        delay(1_500L)
                        if (gen == reconnectGen.get() && !st.connected && !st.connecting && !isManualDisconnect()) {
                            requestAutoConnect("蓝牙重新开启", allowCooldownRelease = true)
                        }
                    }
                }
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
        val isProfileAction = BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED == i.action ||
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED == i.action
        val profileState = if (isProfileAction) {
            i.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
        } else -1
        // 音频 Profile 仅响应 STATE_CONNECTED，避免前置 STATE_CONNECTING 触发 1500ms 去重吞掉真正的已连接事件
        if (isProfileAction && profileState != BluetoothProfile.STATE_CONNECTED) return

        synchronized(this) {
            val key = "${i.action}|$mac|$profileState"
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
                    UsageTracker.onDisconnect(ctx, "配对已删除")
                    lastDevice = null
                    targetMac = ""
                    aclState = ACL_DISCONNECTED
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
                            wearMonitorConfirmedAt = 0L,
                            lowLatencyConfirmedAt = 0L,
                            widgetAncHint = "",
                            cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                            statusText = "配对已删除"
                        )
                    }
                    resetBudgetLocked("配对已删除", true)
                }
                prefs.edit().remove("lastMac").remove("targetMac").remove("cacheMac").apply()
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
        val isProfileConnected = (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED == i.action ||
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED == i.action) &&
            i.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED) ==
            BluetoothProfile.STATE_CONNECTED

        if (BluetoothDevice.ACTION_ACL_CONNECTED == i.action || isProfileConnected) {
            aclState = ACL_CONNECTED
            val now = System.currentTimeMillis()
            val background = !appForeground || !screenOn()
            if (!fgService() && background) {
                log("蓝牙设备已连接但保活开关已关闭且处于后台，跳过自动连接")
                return
            }
            if (isManualDisconnect() || st.connected || st.connecting) return
            // A2DP/HFP 已连接说明耳机音频与 GAIA 服务已完全就绪：可打断 800ms 缓冲或长退避立即直连
            if (!isProfileConnected && now - lastAclAt < 2000L) return
            lastAclAt = now
            val decision = synchronized(this) {
                if (isManualDisconnect() || st.connected || st.connecting) return
                val dec = if (isProfileConnected) {
                    budgetEngine.requestAutoConnect(now, allowCooldownRelease = true, deviceOnlineInOs = true, mac = mac)
                } else {
                    budgetEngine.requestAclConnect(now, background, mac)
                }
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
                    if (isProfileConnected) {
                        aclReconnectJob?.cancel()
                        log("音频通道（A2DP/HFP）已连上，立即发起 GAIA 连接（attempt=${decision.attempt}/${ReconnectBudgetEngine.MAX_ATTEMPTS}）")
                        connect(d, byUser = false, budgetAccounted = true)
                    } else if (decision.delayMs <= 0L) {
                        // 原始 ACL 刚连上时耳机 GAIA SPP 通道常需 ~800ms 初始化，微等 800ms 大幅提高首连成功率（若 A2DP 先到会提前触发）
                        log("ACL 已连接，800ms 后发起首连（等待耳机 GAIA 通道就绪，attempt=${decision.attempt}/${ReconnectBudgetEngine.MAX_ATTEMPTS}）")
                        deferAclConnect(d, 800L, decision.attempt, settleOnly = true)
                    } else {
                        log("ACL 抖动退避：${decision.delayMs / 1000}s 后发起第 ${decision.attempt} 次重连")
                        deferAclConnect(d, decision.delayMs, decision.attempt, settleOnly = false)
                    }
                }
            }
        } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED == i.action) {
            aclState = ACL_DISCONNECTED
            val now = System.currentTimeMillis()
            val wasShortOrConnecting = st.connecting || (st.connected && now - st.handshakeAt < 30_000L)
            val consumedFlap = synchronized(this) {
                val c = budgetEngine.onAclDisconnect(now, wasShortOrConnecting)
                if (c) persistBudgetLocked()
                c
            }
            if (consumedFlap) {
                log("ACL 频繁断开已记录抖动（下次将执行退避，attempt=${budgetEngine.attempt}/${ReconnectBudgetEngine.MAX_ATTEMPTS}）")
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
                        wearMonitorConfirmedAt = 0L,
                        lowLatencyConfirmedAt = 0L,
                        widgetAncHint = "",
                        cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                        statusText = nextStatus
                    )
                }
            }
            stopForegroundService()
            notifyWidget()
        }
    }

    private fun deferAclConnect(d: BluetoothDevice, delayMs: Long, attempt: Int, settleOnly: Boolean = false) {
        val gen = reconnectGen.get()
        aclReconnectJob?.cancel()
        _state.update {
            it.copy(
                reconnecting = true,
                statusText = if (settleOnly) "正在连接…" else "重连中…（${delayMs / 1000}s 后第 $attempt 次）"
            )
        }
        notifyWidget()
        // 与系统广播在主线程串行交接，避免 800ms 到期时和 Profile 同时启动首连。
        aclReconnectJob = scope.launch(Dispatchers.Main.immediate) {
            delay(delayMs.coerceAtLeast(300L))
            synchronized(this@GaiaClient) {
                if (gen != reconnectGen.get()) return@launch
                budgetEngine.cancelAclSettle()
            }
            if (aclState == ACL_DISCONNECTED || isManualDisconnect() ||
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
            connect(d, byUser = false, budgetAccounted = true)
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
        if (!currentPowerDecision().allowBatPoll) return
        batPollJob = scope.launch {
            while (isActive && gen == reconnectGen.get() && usable() && !isManualDisconnect()) {
                val sec = RefreshCfg.batPollSec(ctx)
                if (sec <= 0 || !currentPowerDecision().allowBatPoll) return@launch
                delay(sec * 1000L)
                if (gen != reconnectGen.get() || !usable() || !currentPowerDecision().allowBatPoll) return@launch
                send(27, 519, ByteArray(0))
            }
        }
    }

    /** 自适应退避心跳（条目 2 + 1.2 防长假活）：深度省电档空闲 180s 探活、≤6 分钟判死；超新鲜度窗口自动降级 linkAlive。 */
    private fun startHeartbeat(gen: Int, resetFails: Boolean = true) {
        heartbeatJob?.cancel()
        if (resetFails) heartbeatPolicy.onValidRx()
        heartbeatJob = scope.launch {
            while (isActive && gen == reconnectGen.get() && st.connected && st.handshakeOk && !isManualDisconnect()) {
                val background = !appForeground || !screenOn()
                val deepPowerSave = currentPowerDecision().heartbeatDeepSleep
                val now = System.currentTimeMillis()
                // 1.2：超过新鲜度窗口仍无收包时先降级 linkAlive，避免小部件/首页在判死前长时间假活显示实时态
                if (st.linkAlive && !st.isRxFresh(now, background, deepPowerSave)) {
                    _state.update { it.copy(linkAlive = false) }
                    syncUsageStandby(_state.value)
                    notifyWidget(immediate = true)
                }
                val action = synchronized(this@GaiaClient) {
                    if (!isActive || gen != reconnectGen.get()) return@launch
                    heartbeatPolicy.evaluate(now, st.lastRxAt, background, deepPowerSave)
                }
                when (action) {
                    is HeartbeatBackoffPolicy.Action.Sleep -> {
                        delay(action.delayMs)
                    }
                    is HeartbeatBackoffPolicy.Action.SendProbe -> {
                        _state.update { it.copy(lastProbeAt = now) }
                        log("心跳探活第 ${action.failCount} 次（${(now - st.lastRxAt) / 1000}s 无收包，失败将退避至 ${action.nextBackoffMs / 1000}s）")
                        val sent = sendForce(519)
                        if (!sent) {
                            val failAction = synchronized(this@GaiaClient) {
                                heartbeatPolicy.onProbeSendFailed(System.currentTimeMillis(), background, deepPowerSave)
                            }
                            when (failAction) {
                                is HeartbeatBackoffPolicy.Action.MarkUnresponsive -> {
                                    _state.update { it.copy(linkAlive = false) }
                                    log("心跳探活发送失败（第 ${failAction.failCount} 次），退避 ${failAction.nextBackoffMs / 1000}s 后再探")
                                    notifyWidget(immediate = true)
                                    delay(failAction.nextBackoffMs)
                                }
                                is HeartbeatBackoffPolicy.Action.DeclareDead -> {
                                    _state.update { it.copy(linkAlive = false) }
                                    log("心跳判死：${failAction.reason}")
                                    onLinkDead(failAction.reason, gen)
                                    return@launch
                                }
                                else -> delay(HeartbeatBackoffPolicy.PROBE_ACK_WINDOW_MS)
                            }
                        } else {
                            delay(HeartbeatBackoffPolicy.PROBE_ACK_WINDOW_MS)
                        }
                    }
                    is HeartbeatBackoffPolicy.Action.MarkUnresponsive -> {
                        _state.update { it.copy(linkAlive = false) }
                        syncUsageStandby(_state.value)
                        log("心跳探活无响应（第 ${action.failCount} 次失败），退避 ${action.nextBackoffMs / 1000}s 后再探")
                        notifyWidget(immediate = true)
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
        versionNegotiator.versionFor(cmd)

    fun connect(dev: BluetoothDevice, byUser: Boolean = true, budgetAccounted: Boolean = false) {
        if (!hasBtConnectPermission()) {
            onPermissionRevoked()
            return
        }
        val gen: Int
        synchronized(this) {
            if (byUser) setManualDisconnect(false) else if (isManualDisconnect()) return
            // 仅当同设备链路确实存活或正在连接时去重；假死连接允许用户点连接重建
            if (((st.connected && st.linkAlive) || st.connecting) && dev.address.equals(st.deviceMac, true)) return
            if (!byUser && !budgetAccounted) {
                val now = System.currentTimeMillis()
                val decision = budgetEngine.requestAutoConnect(now, allowCooldownRelease = appForeground)
                persistBudgetLocked()
                if (decision is ReconnectBudgetEngine.Decision.Stop) {
                    _state.update { it.copy(reconnecting = false, statusText = decision.uiStatus) }
                    log("自动连接被预算拦截：${decision.reason}")
                    return
                }
            }
            val previousMac = st.deviceMac.ifBlank { prefs.getString("cacheMac", "").orEmpty() }
            val switchedDevice = !dev.address.equals(previousMac, true)
            if (byUser) {
                resetBudgetLocked("主人点连接", true)
                // 条目 3/4：切新耳机时立即持久化 targetMac，未完成首次握手前也能正确过滤 ACL 与恢复目标耳机
                prefs.edit().putString("targetMac", dev.address).apply()
            }
            gen = reconnectGen.incrementAndGet()
            closeSocketsLocked()
            if (switchedDevice) UsageTracker.onDisconnect(ctx, "切换设备")
            lastDevice = dev
            targetMac = dev.address
            recordSensitiveMac(dev.address)
            aclState = when (probeDeviceAclConnected(dev)) {
                true -> ACL_CONNECTED
                false -> ACL_DISCONNECTED
                null -> ACL_UNKNOWN
            }
            lastConfirmedNoiseMode = -1
            lastConfirmedAncLevel = -1
            val devName = try {
                dev.name.orEmpty()
            } catch (_: SecurityException) {
                ""
            }
            if (devName.isNotBlank()) recordSensitiveName(devName)
            _state.update { cur ->
                val base = if (switchedDevice) GaiaState(reconnectAttempt = cur.reconnectAttempt) else cur
                base.copy(
                    cachedBat = base.batL >= 0 || base.batR >= 0 || base.batCase >= 0,
                    batCaseLive = false,
                    chargeBits = 0,
                    lastProbeAt = 0L,
                    ancConfirmedAt = 0L,
                    linkAlive = false,
                    connecting = true,
                    connected = false,
                    handshakeOk = false,
                    wearMonitorConfirmedAt = 0L,
                    lowLatencyConfirmedAt = 0L,
                    widgetAncHint = "",
                    statusText = if (cur.reconnecting) "重连中…" else "连接中…",
                    deviceName = devName.ifEmpty { base.deviceName },
                    deviceMac = dev.address
                )
            }
        }
        notifyWidget(immediate = true)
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
                var hsVer = 4
                var hsSeq = 0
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
                            aclState = ACL_CONNECTED
                            hsVer = versionNegotiator.beginSession(dev.address, framePolicy())
                            hsSeq = ++handshakeSeq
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
                log("RFCOMM 已连上 ${PrivacyMask.maskMac(st.deviceMac)}，耗时 ${System.currentTimeMillis() - t0}ms，开始协议版本协商")
                notifyWidget()
                val fs = s
                val rt = Thread({ readLoop(gen, fs) }, "gaia-reader")
                readerThread = rt
                rt.start()
                log("发起握手 768（按 MAC 协商版本 v$hsVer）")
                if (!send(10, 768, ByteArray(0))) {
                    log("握手帧 768 发送失败（非版本不兼容），停止本次握手")
                    onLinkDead("握手帧发送失败", gen)
                    return@Thread
                }
                scheduleHandshakeTimeout(gen, hsVer, hsSeq)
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

    private fun closeQuiet(s: BluetoothSocket?): Boolean = try {
        s?.close()
        true
    } catch (_: Exception) {
        false
    }

    private fun scheduleHandshakeTimeout(gen: Int, tryingVer: Int, seq: Int) {
        handshakeTimeoutJob?.cancel()
        handshakeTimeoutJob = scope.launch {
            delay(2500L)
            var nextVer: Int? = null
            var nextSeq = 0
            var deadMsg: String? = null
            synchronized(this@GaiaClient) {
                if (gen != reconnectGen.get() || seq != handshakeSeq || !st.connecting || st.handshakeOk) return@launch
                when (val step = versionNegotiator.onHandshakeFailure("v$tryingVer 握手超时")) {
                    is GaiaVersionNegotiator.DowngradeResult.TryVersion -> {
                        log(step.reason)
                        nextVer = step.ver
                        nextSeq = ++handshakeSeq
                    }
                    is GaiaVersionNegotiator.DowngradeResult.Failed -> {
                        log(step.reason)
                        _state.update { it.copy(statusText = "协议版本协商失败") }
                        deadMsg = step.reason
                    }
                }
            }
            if (deadMsg != null) {
                onLinkDead(deadMsg!!, gen)
                return@launch
            }
            val nv = nextVer ?: return@launch
            if (!send(10, 768, ByteArray(0))) {
                log("降级握手帧 768（v$nv）发送失败")
                onLinkDead("握手帧发送失败", gen)
                return@launch
            }
            scheduleHandshakeTimeout(gen, nv, nextSeq)
        }
    }

    private fun closeSocketsLocked(): Boolean {
        running = false
        lastWidgetPollAt = 0L
        budgetEngine.cancelAclSettle()
        batPollJob?.cancel()
        heartbeatJob?.cancel()
        batchJob?.cancel()
        aclReconnectJob?.cancel()
        stableBudgetJob?.cancel()
        handshakeTimeoutJob?.cancel()
        widgetAncJob?.cancel()
        val c1 = closeQuiet(socket)
        socket = null
        val c2 = closeQuiet(connectingSocket)
        connectingSocket = null
        out = null
        writeDispatcher.drainAndReset("连接已关闭，帧未写出")
        pendingQuery.clear()
        return c1 && c2
    }

    private fun notifyFrameDrop(f: OutFrame, reason: String) {
        f.query?.let(pendingQuery::drop)
        log("丢帧上报 cmd=${f.cmd}（$reason）")
        if (!f.cancelled) {
            f.onWritten?.invoke(false, reason)
            _sendFailures.tryEmit(GaiaSendFailure(f.cmd, f.gen, reason))
        }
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
                    wearMonitorConfirmedAt = 0L,
                    lowLatencyConfirmedAt = 0L,
                    widgetAncHint = "",
                    cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                    statusText = "已断开"
                )
            }
            UsageTracker.onDisconnect(ctx, "手动断开")
        }
        stopForegroundService()
        log("手动断开，自动重连已取消")
        notifyWidget(immediate = true)
        return was
    }

    /** 真正等待底层 RFCOMM 套接字关闭与读线程退出后再确认断开（条目 7，杜绝同步置态后自查的同义反复）。 */
    suspend fun disconnectManualAwait(
        timeoutMs: Long = 1_500L,
        expectedGen: Int = gen()
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val rt: Thread?
        val closeOk: Boolean
        synchronized(this@GaiaClient) {
            if (expectedGen != reconnectGen.get()) {
                return@withContext Result.failure(IllegalStateException("连接已变更"))
            }
            rt = readerThread
            setManualDisconnect(true)
            reconnectGen.incrementAndGet()
            resetBudgetLocked("手动断开", true)
            closeOk = closeSocketsLocked()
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
                    wearMonitorConfirmedAt = 0L,
                    lowLatencyConfirmedAt = 0L,
                    widgetAncHint = "",
                    cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                    statusText = "已断开"
                )
            }
            UsageTracker.onDisconnect(ctx, "手动断开")
        }
        stopForegroundService()
        if (rt != null && rt.isAlive) {
            try {
                rt.join(timeoutMs)
            } catch (_: InterruptedException) {
            }
        }
        val clean = closeOk && socket == null && connectingSocket == null && (rt == null || !rt.isAlive)
        log(if (clean) "手动断开已确认（套接字与读线程已退出）" else "手动断开未完全确认（套接字或读线程退出超时）")
        notifyWidget(immediate = true)
        if (clean) Result.success(Unit)
        else Result.failure(IllegalStateException("底层蓝牙连接未完全释放"))
    }

    /** 静默释放连接（如未开保活时正常退出 App）：断开链路但不写入手动断开锁，下次打开仍可自动连接。 */
    fun disconnectQuiet(reason: String = "应用退出", expectedGen: Int = gen()) {
        val was: Boolean
        synchronized(this) {
            if (expectedGen != reconnectGen.get()) return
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
                    wearMonitorConfirmedAt = 0L,
                    lowLatencyConfirmedAt = 0L,
                    widgetAncHint = "",
                    cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                    statusText = "未连接"
                )
            }
            if (was) UsageTracker.onDisconnect(ctx, reason)
        }
        stopForegroundService()
        log("静默释放连接（$reason），保留下次自动重连")
        notifyWidget(immediate = true)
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
            if (aclState == ACL_DISCONNECTED && st.disconnectReason.contains("ACL")) {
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
            if (background && !fgService()) {
                _state.update { it.copy(reconnecting = false, statusText = "未连接") }
                stopForegroundService()
                notifyWidget()
                log("保活开关已关闭且处于后台，停止自动重连")
                return
            }
            // 条目 3：仅当明确确认 ACL 已断开（ACL_DISCONNECTED）时才放弃后台重试；进程重建后 ACL 状态未知（ACL_UNKNOWN）仍允许按预算重试
            if (background && aclState == ACL_DISCONNECTED) {
                _state.update { it.copy(reconnecting = false, statusText = "等待耳机回来") }
                stopForegroundService()
                notifyWidget()
                log("后台/息屏且 ACL 已断开，停前台服务并等 ACL 事件")
                return
            }
            val now = System.currentTimeMillis()
            val fastFirstRetry = aclState == ACL_CONNECTED && lastAclAt > 0L && (now - lastAclAt < 6_000L)
            val decision = budgetEngine.requestScheduledReconnect(now, background, fastFirstRetry = fastFirstRetry)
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
                if ((!appForeground || !screenOn()) && (aclState == ACL_DISCONNECTED || !fgService())) {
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
            connect(dev, byUser = false, budgetAccounted = true)
        }
    }

    private fun isHandshakePhaseAllowed(vendor: Int, cmd: Int): Boolean {
        if (cmd == 768) return true
        if (vendor == 27 && cmd in QUERY_CMDS) return true
        return cmd == 548 || cmd == 1289 || cmd == (16387 or 0x8000)
    }

    fun sendForce(cmd: Int): Boolean =
        sendInternal(27, cmd, ByteArray(0), forceQuery = true, onWritten = null).first == EnqueueStatus.ENQUEUED

    fun send(vendor: Int, cmd: Int, payload: ByteArray): Boolean =
        sendInternal(vendor, cmd, payload, forceQuery = false, onWritten = null).first != EnqueueStatus.FAILED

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

    /**
     * 真正等待 writer 线程写出并 flush 才返回成功；带写出超时保护，杜绝 writer 卡死导致断开/操作永挂（条目 5）。
     * 查询去重（DEDUPED）不再误判为发送失败。
     */
    suspend fun sendAwaitWrite(
        vendor: Int,
        cmd: Int,
        payload: ByteArray,
        forceQuery: Boolean = false,
        timeoutMs: Long = 3_000L,
        expectedGen: Int? = null,
        onFlushed: (() -> Unit)? = null
    ): Result<Unit> {
        val deferred = CompletableDeferred<Result<Unit>>()
        val (status, entry) = sendInternal(vendor, cmd, payload, forceQuery, expectedGen) { ok, err ->
            if (!deferred.isCompleted) {
                val result = if (ok) {
                    runCatching<Unit> { onFlushed?.invoke() }
                } else {
                    Result.failure(IllegalStateException(err ?: "发送失败"))
                }
                deferred.complete(result)
            }
        }
        return when (status) {
            EnqueueStatus.DEDUPED -> Result.success(Unit)
            EnqueueStatus.FAILED -> Result.failure(
                IllegalStateException(if (!st.usable) "未连接或链路无响应，未发送" else "发送队列忙或链路已卡死")
            )
            EnqueueStatus.ENQUEUED -> {
                fun cancelWrite() {
                    entry?.cancelled = true
                    entry?.meta?.cancelled = true
                    entry?.meta?.query?.let(pendingQuery::drop)
                }
                val res = try {
                    withTimeoutOrNull(timeoutMs) { deferred.await() }
                } catch (e: CancellationException) {
                    cancelWrite()
                    throw e
                }
                if (res == null) {
                    cancelWrite()
                    log("sendAwaitWrite 写出超时(${timeoutMs}ms) cmd=$cmd")
                    Result.failure(IllegalStateException("发送写出超时（链路可能阻塞）"))
                } else {
                    res
                }
            }
        }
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

    suspend fun sendForceAwaitWrite(cmd: Int, vararg payload: Int): Result<Unit> {
        val p = ByteArray(payload.size)
        for (i in payload.indices) {
            if (payload[i] !in 0..255) {
                return Result.failure(IllegalArgumentException("参数越界 cmd=$cmd"))
            }
            p[i] = payload[i].toByte()
        }
        return sendAwaitWrite(27, cmd, p, forceQuery = true)
    }

    /** 小部件发起的降噪切换（条目 6 + 实时响应）：支持 goAsync 挂起等待，直接订阅 StateFlow 零轮询延迟确认。 */
    fun requestWidgetAncSwitch(mode: Int) {
        if (mode !in 0..2) return
        widgetAncJob?.cancel()
        widgetAncJob = scope.launch { executeWidgetAncSwitch(mode) }
    }

    suspend fun requestWidgetAncSwitchAwait(mode: Int) {
        if (mode !in 0..2) return
        widgetAncJob?.cancel()
        val job = scope.launch { executeWidgetAncSwitch(mode) }
        widgetAncJob = job
        job.join()
    }

    private suspend fun executeWidgetAncSwitch(mode: Int) {
        val gen = reconnectGen.get()
        // 若连接存在但刚进入 stale/无响应态，先立刻发 519 唤醒探测一次，避免点击无反应
        if (st.connected && st.handshakeOk && !st.linkAlive) {
            _state.update { it.copy(widgetAncHint = "同步中…") }
            notifyWidget(immediate = true)
            sendForce(519)
            val recovered = withTimeoutOrNull(1_200L) {
                state.first { it.usable || !it.connected || gen != reconnectGen.get() }
            }
            if (recovered == null || !recovered.usable || gen != reconnectGen.get()) {
                if (gen == reconnectGen.get()) {
                    _state.update { it.copy(widgetAncHint = "链路无响应") }
                    notifyWidget(immediate = true)
                    delay(2_000L)
                    if (gen == reconnectGen.get() && st.widgetAncHint == "链路无响应") {
                        _state.update { it.copy(widgetAncHint = "") }
                        notifyWidget(immediate = true)
                    }
                }
                return
            }
        }
        val cur = st
        if (!cur.usable) return
        val level = if (cur.ancLevel == 1 || cur.ancLevel == 4) cur.ancLevel else 4
        val prevConfirmedAt = cur.ancConfirmedAt
        _state.update { it.copy(widgetAncHint = "切换中…") }
        notifyWidget(immediate = true)

        val writeRes = sendAwaitWrite(27, 304, byteArrayOf(mode.toByte(), level.toByte(), 0), forceQuery = false)
        if (writeRes.isFailure) {
            if (gen == reconnectGen.get()) {
                _state.update { it.copy(widgetAncHint = "切换失败") }
                notifyWidget(immediate = true)
                delay(2_500L)
                if (gen == reconnectGen.get() && st.widgetAncHint == "切换失败") {
                    _state.update { it.copy(widgetAncHint = "") }
                    notifyWidget(immediate = true)
                }
            }
            return
        }

        // 兜底补查 560（若 304 ACK 未在 600ms 内带回 560）
        val fallbackProbe = scope.launch {
            delay(600L)
            if (gen == reconnectGen.get() && usable()) sendForce(560)
        }
        val confirmedState = try {
            withTimeoutOrNull(2_800L) {
                state.first { s ->
                    gen != reconnectGen.get() || !s.usable ||
                        (s.ancConfirmedAt > prevConfirmedAt &&
                            s.noiseMode == mode &&
                            (mode != 0 || s.ancLevel == level))
                }
            }
        } finally {
            fallbackProbe.cancel()
        }

        val ok = confirmedState != null &&
            gen == reconnectGen.get() &&
            confirmedState.usable &&
            confirmedState.ancConfirmedAt > prevConfirmedAt &&
            confirmedState.noiseMode == mode &&
            (mode != 0 || confirmedState.ancLevel == level)

        if (ok) {
            _state.update { it.copy(widgetAncHint = "") }
            notifyWidget(immediate = true)
            return
        }
        if (gen == reconnectGen.get()) {
            if (usable()) sendForce(560)
            _state.update { it.copy(widgetAncHint = "切换失败") }
            notifyWidget(immediate = true)
            delay(2_500L)
            if (gen == reconnectGen.get() && st.widgetAncHint == "切换失败") {
                _state.update { it.copy(widgetAncHint = "") }
                notifyWidget(immediate = true)
            }
        }
    }

    // 与入站处理共用客户端锁，确保待答队列顺序和实际写队列顺序一致。
    @Synchronized
    private fun sendInternal(
        vendor: Int,
        cmd: Int,
        payload: ByteArray,
        forceQuery: Boolean,
        expectedGen: Int? = null,
        onWritten: ((Boolean, String?) -> Unit)?
    ): Pair<EnqueueStatus, GaiaWriteDispatcher.Entry<OutFrame>?> {
        if (payload.size > 255) {
            log("payload 超过255拒绝发送 cmd=$cmd")
            return EnqueueStatus.FAILED to null
        }
        val gen = reconnectGen.get()
        // 在持锁取出输出流时再次核对连接，防止停铃或刷新指令发给刚切换的耳机。
        if (expectedGen != null && expectedGen != gen) return EnqueueStatus.FAILED to null
        if (writeDispatcher.isStalled(gen)) {
            log("链路已判发送卡死，立即拒绝 cmd=$cmd")
            _sendFailures.tryEmit(GaiaSendFailure(cmd, gen, "链路已判定卡死"))
            return EnqueueStatus.FAILED to null
        }
        val o = out
        if (o == null || (!st.connected && !st.connecting)) {
            log("未连接，丢弃 cmd=$cmd")
            return EnqueueStatus.FAILED to null
        }
        if (!st.handshakeOk && !isHandshakePhaseAllowed(vendor, cmd)) {
            log("握手未完成，拒绝设置命令 cmd=$cmd")
            return EnqueueStatus.FAILED to null
        }
        if (st.handshakeOk && !st.linkAlive && !(vendor == 27 && cmd == 519)) {
            log("链路无响应，拒绝发送 cmd=$cmd")
            return EnqueueStatus.FAILED to null
        }
        val ver = versionFor(cmd)
        val sentAt = System.currentTimeMillis()
        val query = if (vendor == 27 && cmd in QUERY_CMDS) {
            val qkey = "$gen:$cmd:${hex(payload)}"
            pendingQuery.enqueue(qkey, sentAt, ver, forceQuery) ?: run {
                log("查询去重跳过重复发包 cmd=$cmd")
                return EnqueueStatus.DEDUPED to null
            }
        } else null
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
        val outFrame = OutFrame(gen, f, vendor, cmd, ver, query, onWritten)
        val entry = writeDispatcher.offer(gen, o, f, outFrame)
        if (entry == null) {
            if (query != null) pendingQuery.drop(query)
            log("发送队列满或已卡死，丢弃 cmd=$cmd")
            _sendFailures.tryEmit(GaiaSendFailure(cmd, gen, "发送队列满或已卡死"))
            return EnqueueStatus.FAILED to null
        }
        if (query != null) watchTimeout(cmd, sentAt, gen)
        return EnqueueStatus.ENQUEUED to entry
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
                    wearMonitorConfirmedAt = 0L,
                    lowLatencyConfirmedAt = 0L,
                    widgetAncHint = "",
                    cachedBat = it.batL >= 0 || it.batR >= 0 || it.batCase >= 0,
                    disconnectReason = reason
                )
            }
            closeSocketsLocked()
            UsageTracker.onDisconnect(ctx, reason)
        }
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
        var immediateWidget = false
        var respEvent: GaiaResponse? = null
        var firstHandshake = false
        var standbyChanged = false

        synchronized(this) {
            if (gen != reconnectGen.get()) return
            val now = System.currentTimeMillis()
            val resp = (rawCmd and 0x8000) != 0
            val cmd = rawCmd and 0x7FFF

            // 条目 10：先走入站门禁（含协商帧版本、已知指令、最小载荷校验），未通过直接丢弃，不刷新心跳、不清待答、不落盘
            val allowedVers = versionNegotiator.allowedInboundVersions(st.handshakeOk)
            val verdict = GaiaInboundGate.validate(ver, vendor, rawCmd, p, st.handshakeOk, allowedVers)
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
                shouldNotifyWidget = true
            } else if (cmd == 16387 && vendor == 27) {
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
                            val nextSeq = ++handshakeSeq
                            if (!send(10, 768, ByteArray(0))) {
                                log("降级握手帧 768（v${step.ver}）发送失败")
                                deadReason = "握手帧发送失败"
                            } else {
                                scheduleHandshakeTimeout(gen, step.ver, nextSeq)
                            }
                        }
                        is GaiaVersionNegotiator.DowngradeResult.Failed -> {
                            handshakeTimeoutJob?.cancel()
                            handshakeSeq++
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
                    if (!versionNegotiator.onHandshakeSuccess(targetMac, ver, now = now)) {
                        log("忽略与当前握手尝试不匹配的迟到 768 响应 v$ver")
                        return
                    }
                    handshakeTimeoutJob?.cancel()
                    handshakeSeq++
                    heartbeatPolicy.onValidRx()
                    lastRespAt[cmd] = now
                    firstHandshake = !st.handshakeOk
                    // 握手失败时保留上次设备的统计归属。迁移旧记录必须早于覆盖 lastMac。
                    if (firstHandshake) {
                        UsageTracker.selectDevice(ctx, targetMac)
                        UsageTracker.onConnect(ctx)
                    }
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
                            val editor = prefs.edit()
                            if (!targetMac.equals(prefs.getString("cacheMac", ""), ignoreCase = true)) {
                                // 新设备还没上报盒电量或降噪状态时，不能把上台设备的缓存写到新地址下。
                                lastSavedCacheSig = ""
                                editor.remove("cacheBatL").remove("cacheBatR")
                                    .remove("cacheBatCase").remove("cacheBatCaseAt")
                                    .remove("cacheNoiseMode").remove("cacheAncLevel")
                                    .remove("cacheFw521").remove("cacheFwVer").remove("cacheDevName")
                            }
                            editor
                                .putString("lastMac", targetMac)
                                .putString("targetMac", targetMac)
                                .putString("cacheMac", targetMac)
                                .apply()
                        }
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
                        stableBudgetJob?.cancel()
                        stableBudgetJob = scope.launch {
                            delay(ReconnectBudgetEngine.SHORT_STABLE_DECAY_MS)
                            synchronized(this@GaiaClient) {
                                if (gen != reconnectGen.get() || !usable()) return@launch
                                val t1 = System.currentTimeMillis()
                                val dur1 = (t1 - st.handshakeAt).coerceAtLeast(ReconnectBudgetEngine.SHORT_STABLE_DECAY_MS)
                                budgetEngine.onStableConnected(t1, dur1)
                                persistBudgetLocked()
                                log("稳定连接 15s，失败重连计数已衰减（attempt=${budgetEngine.attempt}/${ReconnectBudgetEngine.MAX_ATTEMPTS}）")
                            }
                            delay(ReconnectBudgetEngine.FULL_STABLE_RESET_MS - ReconnectBudgetEngine.SHORT_STABLE_DECAY_MS)
                            synchronized(this@GaiaClient) {
                                if (gen != reconnectGen.get() || !usable()) return@launch
                                val t2 = System.currentTimeMillis()
                                val dur2 = (t2 - st.handshakeAt).coerceAtLeast(ReconnectBudgetEngine.FULL_STABLE_RESET_MS)
                                budgetEngine.onStableConnected(t2, dur2)
                                persistBudgetLocked()
                                log("稳定连接满 5 分钟，已清零失败重连计数（保留 1 小时频控）")
                            }
                        }
                    }
                    shouldNotifyWidget = true
                    immediateWidget = true
                }
            } else if (vendor == 27) {
                // 有效的错误响应也代表链路存活，不能稍后再报「无回包」。
                heartbeatPolicy.onValidRx()
                val wasUnresponsive = !st.linkAlive
                _state.update { it.copy(lastRxAt = now, linkAlive = true) }
                if (wasUnresponsive) {
                    standbyChanged = syncUsageStandby(_state.value) || standbyChanged
                    immediateWidget = true
                }
                if (resp) {
                    lastRespAt[cmd] = now
                    if (cmd == 581 || cmd == 521) {
                        _state.update {
                            it.copy(
                                qvNoResp = if (cmd == 581) false else it.qvNoResp,
                                verNoResp = if (cmd == 521) false else it.verNoResp
                            )
                        }
                    }
                }
                // 514..519 的空载荷查询可发 v4 回 v3。只按同一连接的待答请求计数，通知不消费请求。
                val sentVersion = if (resp && cmd in QUERY_CMDS) {
                    val payloadKey = if (cmd == 561 && p.size > 1) hex(byteArrayOf(p[1])) else ""
                    pendingQuery.takeVersion("$gen:$cmd:$payloadKey")
                } else null
                val retryV3 = versionNegotiator.onQueryResponse(cmd, sentVersion, failed)
                val mappedCmd = if (cmd == 305 && (u(p, 1) == 5 || u(p, 1) == 6)) 3050 + u(p, 1) else cmd
                val sub = when (cmd) {
                    561, 544 -> u(p, 1)
                    587 -> u(p, 7) // R2-5：透传双连接业务结果字节（1=成功，其余=失败），避免失败干等 4 秒超时
                    else -> -1
                }
                val status = u(p, 0)
                if (failed) {
                    log("  状态字=$status（失败，不解析覆盖状态）")
                    if (retryV3) log("协议版本协商：v4 查询连续失败，按设备降级到 v3 后重查 cmd=$cmd")
                } else {
                    if (applyVendor27FrameLocked(cmd, p, now)) {
                        standbyChanged = true
                    }
                    // 电量(519)、降噪(560)、佩戴(525)、盒事件(629) 均属于桌面小部件即时可见核心状态，零延迟推送
                    if (cmd == 519 || cmd == 560 || cmd == 525 || cmd == 629) {
                        immediateWidget = true
                    }
                }
                if (!retryV3 || !sendForce(cmd)) {
                    respEvent = GaiaResponse(mappedCmd, resp, status, gen, now, subCmd = sub)
                }
                shouldNotifyWidget = true
            }
        }

        // 所有外部回调/小部件 IPC/FGS 均在释放锁后执行，避免阻塞蓝牙读线程
        if (firstHandshake) ensureForegroundService("握手完成")
        if (respEvent != null) _responses.tryEmit(respEvent!!)
        if (standbyChanged) onPowerConditionsChanged("耳机待机状态变化")
        if (shouldNotifyWidget) notifyWidget(immediate = immediateWidget || standbyChanged)
        if (deadReason != null) onLinkDead(deadReason!!, gen)
    }

    private fun syncUsageStandby(s: GaiaState): Boolean {
        val (standby, reason) = UsageTracker.evaluateStandby(
            usable = s.usable,
            batL = s.batL,
            batR = s.batR,
            chargeBits = s.chargeBits,
            wearRaw = s.wearRaw,
            wearMonitor = s.wearMonitor
        )
        UsageTracker.onStandbyChanged(ctx, standby, reason)
        val changed = standby != lastStandbyFlag
        lastStandbyFlag = standby
        return changed
    }

    private fun applyVendor27FrameLocked(cmd: Int, p: ByteArray, now: Long): Boolean {
        var standbyChanged = false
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
                standbyChanged = syncUsageStandby(next)
                UsageTracker.onBattery(
                    ctx, next.batL, next.batR,
                    if (caseLive) next.batCase else -1,
                    caseLive, next.chargeBits, next.noiseMode
                )
            }
            525 -> if (p.size >= 2) {
                val w = u(p, 1)
                if (w != st.wearRaw) {
                    val next = _state.value.copy(wearRaw = w)
                    _state.value = next
                    standbyChanged = syncUsageStandby(next)
                    sendForce(519) // 佩戴/入盒状态变化强制查电量，不被 2s 去重吞掉
                }
            }
            521, 630 -> parseVersionLocked(cmd, p)
            539 -> parseProjectLocked(p)
            533 -> if (p.size >= 19) {
                val sn = String(p, 1, 18, StandardCharsets.US_ASCII).trim()
                recordSensitiveSn(sn)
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
                if (sub == 5 || sub == 6) sendInternal(27, 561, byteArrayOf(sub.toByte()), forceQuery = true, onWritten = null)
            }
            515 -> if (p.size >= 2) {
                val next = _state.value.copy(wearMonitor = bin(p, 1), wearMonitorConfirmedAt = now)
                _state.value = next
                standbyChanged = syncUsageStandby(next)
            }
            259 -> sendForce(515)
            523 -> if (p.size >= 2) _state.update { it.copy(autoPlay = bin(p, 1)) }
            267 -> sendForce(523)
            593 -> if (p.size >= 2) _state.update { it.copy(lowLatency = bin(p, 1), lowLatencyConfirmedAt = now) }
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
                val mac = if (plausible) macStr(p, 1) else ""
                if (mac.isNotEmpty()) recordSensitiveMac(mac)
                _state.update { it.copy(localMac = mac) }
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
                            if (fw.isNotEmpty() && fw != _state.value.fwVerStr) {
                                val next = _state.value.copy(fwVerStr = fw)
                                _state.value = next
                                saveCache(next)
                            }
                        }
                    }
                } catch (e: Exception) {
                    log("  548 解析失败已丢弃: ${e.message}")
                }
                send(27, 548, byteArrayOf(0))
            }
        }
        return standbyChanged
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
                recordSensitiveMac(mac)
                if (nl > 0) recordSensitiveName(name)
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
