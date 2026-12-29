package com.asny374.twsair3pro.bluetooth

import java.util.concurrent.ConcurrentHashMap

/**
 * 只接受本轮查询的真实响应。核心项必须全部成功，扩展项明确区分设备拒绝、未返回和本地写出失败。
 */
internal class RefreshTracker(
    val requiredTokens: Set<Int>,
    // 已写完的整批指令可以传入统一时间。逐帧发送时省略，逐个调用 onWritten。
    private val startedAt: Long? = null,
    val optionalTokens: Set<Int> = emptySet()
) {
    sealed class Outcome {
        object Complete : Outcome()
        data class ExtensionsMissing(
            val rejected: Set<Int>,
            val unanswered: Set<Int>,
            val failedWrites: Set<Int>
        ) : Outcome()
        data class Incomplete(
            val received: Set<Int>,
            val missing: Set<Int>,
            val failedWrites: Set<Int>,
            val rejected: Set<Int>
        ) : Outcome()
    }

    val tokens = requiredTokens + optionalTokens
    private val writtenAt = ConcurrentHashMap<Int, Long>()
    private val received = LinkedHashSet<Int>()
    private val rejected = LinkedHashSet<Int>()
    private val failedWrites = LinkedHashSet<Int>()
    private var extensionsDeadline: Long? = null

    val writesFinished: Boolean get() = extensionsDeadline != null

    /** 单写线程逐帧标记，避免上一轮响应在排队期间冒充本次读回。 */
    fun onWritten(token: Int, at: Long) {
        writtenAt[token] = at
    }

    fun onWritesFinished(elapsedMs: Long) {
        // 扩展项沿用版本查询 1.5s 的无响应窗口。核心项保留完整读回超时。
        extensionsDeadline = elapsedMs + 1_500L
    }

    /** null 保留已有超时，0 立即结算。后续响应不能延长扩展项等待窗口。 */
    fun settleDelayMs(elapsedMs: Long): Long? {
        val deadline = extensionsDeadline ?: return null
        fun answered(token: Int) = token in received || token in rejected || token in failedWrites
        if (!requiredTokens.all(::answered)) return null
        // 核心查询已确定失败时，静默的可选指令不会再改变结果。
        if (!coreReady() || optionalTokens.all(::answered)) return 0L
        return (deadline - elapsedMs).coerceAtLeast(0L)
    }

    fun markWriteFailed(token: Int) {
        if (token !in tokens) return
        received.remove(token)
        rejected.remove(token)
        failedWrites.add(token)
    }

    fun onResponse(cmd: Int, subCmd: Int, isResp: Boolean, status: Int, receivedAt: Long): Boolean {
        if (!isResp) return false
        val token = tokenFor(cmd, subCmd)
        if (token !in tokens || token in failedWrites) return false
        val sentAt = writtenAt[token] ?: startedAt ?: return false
        if (receivedAt < sentAt) return false
        if (status == 0) {
            received.add(token)
            rejected.remove(token)
        } else if (token !in received) {
            rejected.add(token)
        }
        return isComplete()
    }

    private fun coreReady(): Boolean = requiredTokens.isNotEmpty() && received.containsAll(requiredTokens)

    fun isComplete(): Boolean = coreReady() && received.containsAll(optionalTokens)

    fun evaluateTimeout(): Outcome {
        if (isComplete()) return Outcome.Complete
        if (coreReady()) {
            return Outcome.ExtensionsMissing(
                rejected = rejected.toSet(),
                unanswered = optionalTokens - received - rejected - failedWrites,
                failedWrites = failedWrites.toSet()
            )
        }
        val missing = requiredTokens - received
        return Outcome.Incomplete(
            received = requiredTokens.intersect(received),
            missing = missing,
            failedWrites = failedWrites.intersect(missing),
            rejected = rejected.intersect(missing)
        )
    }

    companion object {
        fun commandFor(token: Int): Int = if (token == 5615 || token == 5616) 561 else token

        fun tokenFor(cmd: Int, subCmd: Int = -1): Int =
            if (cmd == 561 && (subCmd == 5 || subCmd == 6)) 5610 + subCmd else cmd
    }
}

/**
 * 纯函数 / 可单测的同 key 并发操作身份表（条目 7）：
 * 按 opId 精确匹配 remove/succeed/fail，防止旧 op 迟到回调误杀同 key 新重试。
 */
internal class OpIdentityRegistry<T> {
    private var nextId = 1L
    private val active = mutableMapOf<String, Pair<Long, T>>()

    fun register(key: String, payload: T): Long {
        val id = nextId++
        active[key] = id to payload
        return id
    }

    fun contains(key: String): Boolean = active.containsKey(key)

    fun get(key: String): Pair<Long, T>? = active[key]

    fun keys(): Set<String> = active.keys.toSet()

    fun entries(): List<Triple<String, Long, T>> = active.map { (k, v) -> Triple(k, v.first, v.second) }

    /** 仅当当前活跃 opId 与传入 id 完全一致时才移除并返回，否则返回 null（保护新重试）。 */
    fun removeIfMatches(key: String, expectedId: Long): T? {
        val cur = active[key] ?: return null
        if (cur.first != expectedId) return null
        active.remove(key)
        return cur.second
    }

    fun removeAny(key: String): T? = active.remove(key)?.second

    fun clearAll(): List<T> {
        val all = active.values.map { it.second }
        active.clear()
        return all
    }
}
