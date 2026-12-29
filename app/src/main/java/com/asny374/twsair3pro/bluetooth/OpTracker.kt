package com.asny374.twsair3pro.bluetooth

/**
 * 纯函数 / 可单测的操作身份守卫与多指令刷新确认跟踪器（条目 6、7）：
 * - 每次操作分配唯一 opId，确保迟到的旧失败回调绝不会误杀同 key 的新重试并错误回滚；
 * - 刷新操作必须收到所有必需指令的真实响应（isResp == true 且 status == 0），拒绝自发通知冒充确认，
 *   且任意子项失败/超时均明确报部分或全部失败，绝不“任一帧到即全成功”。
 */
internal class RefreshTracker(
    val requiredTokens: Set<Int>,
    val startedAt: Long
) {
    sealed class Outcome {
        object Complete : Outcome()
        data class Incomplete(val received: Set<Int>, val missing: Set<Int>, val failedWrites: Set<Int>) : Outcome()
    }

    private val received = LinkedHashSet<Int>()
    private val failedWrites = LinkedHashSet<Int>()

    fun markWriteFailed(token: Int) {
        if (token in requiredTokens) failedWrites.add(token)
    }

    /** 仅接受发包之后的真实查询响应（isResp == true 且 status == 0），拒绝自发通知冒充确认。 */
    fun onResponse(cmd: Int, subCmd: Int, isResp: Boolean, status: Int, receivedAt: Long): Boolean {
        if (!isResp || status != 0 || receivedAt < startedAt) return false
        val token = tokenFor(cmd, subCmd)
        if (token !in requiredTokens) return false
        received.add(token)
        failedWrites.remove(token)
        return isComplete()
    }

    fun isComplete(): Boolean = requiredTokens.isNotEmpty() && received.containsAll(requiredTokens)

    fun evaluateTimeout(): Outcome {
        if (isComplete()) return Outcome.Complete
        val missing = requiredTokens - received
        return Outcome.Incomplete(
            received = received.toSet(),
            missing = missing,
            failedWrites = failedWrites.toSet()
        )
    }

    companion object {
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
