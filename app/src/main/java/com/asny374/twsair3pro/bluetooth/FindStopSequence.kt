package com.asny374.twsair3pro.bluetooth

import kotlinx.coroutines.delay

/** 一次停铃。以 writer 的最后一次 flush 为界，避免主线程排队时错过快速 544 或误收旧状态。 */
internal class FindStopSequence {
    @Volatile private var flushedAt: Long? = null

    suspend fun write(
        canSend: () -> Boolean,
        send: suspend (code: Int, onFlushed: (() -> Unit)?) -> Result<Unit>
    ): Result<Unit> {
        var failure: Throwable? = null
        for (code in intArrayOf(3, 5, 0)) {
            if (code != 3) delay(250L)
            if (!canSend()) return Result.failure(IllegalStateException("连接或查找操作已变更"))
            val onFlushed: (() -> Unit)? = if (code == 0 && failure == null) {
                { flushedAt = System.currentTimeMillis() }
            } else null
            // 单耳指令发送失败时仍尽力发完双停指令，但不能报告三段均已写出。
            val result = send(code, onFlushed)
            if (failure == null) failure = result.exceptionOrNull()
        }
        return if (failure == null) Result.success(Unit) else Result.failure(failure)
    }

    fun confirms(resp: GaiaResponse): Boolean {
        val writtenAt = flushedAt ?: return false
        return resp.receivedAt >= writtenAt && resp.cmd == 544 && resp.subCmd == 0 &&
            (!resp.isResp || resp.status == 0)
    }
}
