package com.asny374.twsair3pro.bluetooth

import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 带独立单帧写出看门狗的蓝牙发送调度器（3.1）：
 * - 单帧写出超过 writeTimeoutMs（默认 5s）未返回时，独立看门狗立即判定当前连接代次卡死，不依赖心跳周期；
 * - 立即标记 stalledGen 拒绝新帧继续入队、清空所有排队帧并逐帧回调失败（同步清 pendingQuery）、回调关闭底层 socket 解除阻塞；
 * - 每帧通过 notified 原子位确保只回调一次结果（成功或失败），绝不静默丢帧也不重复回调。
 */
internal class GaiaWriteDispatcher<T>(
    private val capacity: Int = 64,
    private val writeTimeoutMs: Long = 5_000L,
    private val currentGen: () -> Int,
    private val currentOut: () -> OutputStream?,
    private val onWrittenSuccess: (T) -> Unit,
    private val onFrameDrop: (T, String) -> Unit,
    private val onWriteException: (T, Exception) -> Unit,
    private val onStall: (gen: Int, reason: String) -> Unit
) {
    internal class Entry<T>(
        val gen: Int,
        val out: OutputStream,
        val bytes: ByteArray,
        val meta: T,
        @Volatile var cancelled: Boolean = false
    ) {
        val settled = AtomicBoolean(false)
    }

    private val queue = LinkedBlockingQueue<Entry<T>>(capacity)
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "gaia-write-watchdog").apply { isDaemon = true }
    }

    @Volatile private var writerThread: Thread? = null
    @Volatile private var stalledGen: Int = -1
    @Volatile private var activeEntry: Entry<T>? = null
    @Volatile private var activeTimeout: ScheduledFuture<*>? = null

    fun isStalled(gen: Int): Boolean = stalledGen == gen

    fun offer(gen: Int, out: OutputStream, bytes: ByteArray, meta: T): Entry<T>? {
        if (stalledGen == gen) return null
        ensureWriter()
        val entry = Entry(gen, out, bytes, meta)
        if (!queue.offer(entry)) return null
        // 二次检查：入队瞬间若恰好被看门狗判卡死，立刻撤回避免滞留队列
        if (stalledGen == gen && queue.remove(entry)) return null
        return entry
    }

    fun drainAndReset(reason: String) {
        cancelActiveWatchdog()
        val dropped = ArrayList<Entry<T>>()
        queue.drainTo(dropped)
        for (e in dropped) {
            if (e.settled.compareAndSet(false, true)) {
                onFrameDrop(e.meta, reason)
            }
        }
    }

    fun shutdown() {
        cancelActiveWatchdog()
        watchdog.shutdownNow()
        writerThread?.interrupt()
    }

    private fun cancelActiveWatchdog() {
        activeTimeout?.cancel(false)
        activeTimeout = null
    }

    private fun ensureWriter() {
        val t = writerThread
        if (t != null && t.isAlive) return
        synchronized(this) {
            val t2 = writerThread
            if (t2 != null && t2.isAlive) return
            writerThread = Thread({ runWriterLoop() }, "gaia-writer").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun runWriterLoop() {
        while (!Thread.currentThread().isInterrupted) {
            val entry = try {
                queue.take()
            } catch (_: InterruptedException) {
                break
            }
            if (entry.cancelled) {
                entry.settled.set(true)
                continue
            }
            if (entry.gen != currentGen() || entry.out !== currentOut() || stalledGen == entry.gen) {
                if (entry.settled.compareAndSet(false, true)) {
                    onFrameDrop(entry.meta, "连接状态已变更或链路已卡死，帧未写出")
                }
                continue
            }

            activeEntry = entry
            val future = watchdog.schedule({
                triggerStall(entry)
            }, writeTimeoutMs, TimeUnit.MILLISECONDS)
            activeTimeout = future

            try {
                entry.out.write(entry.bytes)
                entry.out.flush()
            } catch (e: Exception) {
                future.cancel(false)
                if (activeEntry === entry) activeEntry = null
                if (entry.settled.compareAndSet(false, true)) {
                    onWriteException(entry.meta, e)
                }
                continue
            } finally {
                future.cancel(false)
                if (activeEntry === entry) activeEntry = null
            }

            if (entry.settled.compareAndSet(false, true)) {
                if (!entry.cancelled) {
                    onWrittenSuccess(entry.meta)
                }
            }
        }
    }

    private fun triggerStall(entry: Entry<T>) {
        if (activeEntry !== entry) return
        if (entry.gen != currentGen()) return
        stalledGen = entry.gen
        val reason = "发送阻塞超时（>${writeTimeoutMs / 1000}s），链路已判定卡死"
        if (entry.settled.compareAndSet(false, true)) {
            onFrameDrop(entry.meta, reason)
        }
        val dropped = ArrayList<Entry<T>>()
        queue.drainTo(dropped)
        for (q in dropped) {
            if (q.settled.compareAndSet(false, true)) {
                onFrameDrop(q.meta, reason)
            }
        }
        // 回调上层立即关闭 socket 逼出阻塞写并走 onLinkDead 既有清理路径
        onStall(entry.gen, reason)
    }
}
