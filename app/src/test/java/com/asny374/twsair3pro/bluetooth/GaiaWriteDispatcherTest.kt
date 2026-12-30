package com.asny374.twsair3pro.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class GaiaWriteDispatcherTest {

    @Test
    fun stalledWriteTriggersIndependentWatchdogDrainsQueueAndRejectsNewFrames() {
        val gen = AtomicInteger(1)
        val writeEntered = CountDownLatch(1)
        val socketClosed = CountDownLatch(1)
        val stallNotified = CountDownLatch(1)
        val dropped = Collections.synchronizedList(mutableListOf<Pair<Int, String>>())
        val succeeded = Collections.synchronizedList(mutableListOf<Int>())

        // 模拟对端不读导致的永久阻塞 OutputStream，直到外部关闭 socket 才抛 IOException
        val blockingOut = object : OutputStream() {
            private val closed = AtomicBoolean(false)
            override fun write(b: Int) = blockUntilClosed()
            override fun write(b: ByteArray) = blockUntilClosed()
            override fun close() {
                closed.set(true)
                socketClosed.countDown()
            }
            private fun blockUntilClosed() {
                writeEntered.countDown()
                socketClosed.await(5, TimeUnit.SECONDS)
                if (closed.get()) throw IOException("Socket closed by watchdog")
            }
        }

        val dispatcher = GaiaWriteDispatcher<Int>(
            capacity = 8,
            writeTimeoutMs = 200L,
            currentGen = { gen.get() },
            currentOut = { blockingOut },
            onWrittenSuccess = { cmd -> succeeded.add(cmd) },
            onFrameDrop = { cmd, reason -> dropped.add(cmd to reason) },
            onWriteException = { cmd, e -> dropped.add(cmd to (e.message ?: "err")) },
            onStall = { _, _ ->
                blockingOut.close()
                stallNotified.countDown()
            }
        )

        try {
            // 第 1 帧进入阻塞写，随后第 2/3/4 帧排队
            assertNotNull(dispatcher.offer(1, blockingOut, byteArrayOf(1), 519))
            assertTrue(writeEntered.await(2, TimeUnit.SECONDS))
            assertNotNull(dispatcher.offer(1, blockingOut, byteArrayOf(2), 560))
            assertNotNull(dispatcher.offer(1, blockingOut, byteArrayOf(3), 304))
            assertNotNull(dispatcher.offer(1, blockingOut, byteArrayOf(4), 525))

            // 独立看门狗在超时后立即判死并关闭 socket，无需等待任何心跳周期
            assertTrue(stallNotified.await(2, TimeUnit.SECONDS))
            assertTrue(dispatcher.isStalled(1))
            assertTrue(succeeded.isEmpty())

            // 所有在途 + 排队帧（4 帧）均明确收到失败回调，不静默丢弃、不重复回调
            val droppedCmds = dropped.map { it.first }.toSet()
            assertEquals(setOf(519, 560, 304, 525), droppedCmds)
            assertEquals(4, dropped.size)

            // 判卡死后新帧直接拒绝，不继续排队等超时
            assertNull(dispatcher.offer(1, blockingOut, byteArrayOf(5), 514))
        } finally {
            dispatcher.shutdown()
        }
    }

    @Test
    fun normalWritesCompleteCleanlyWithoutTriggeringWatchdog() {
        val out = ByteArrayOutputStream()
        val done = CountDownLatch(3)
        val stallHit = AtomicBoolean(false)
        val written = Collections.synchronizedList(mutableListOf<Int>())

        val dispatcher = GaiaWriteDispatcher<Int>(
            capacity = 8,
            writeTimeoutMs = 500L,
            currentGen = { 1 },
            currentOut = { out },
            onWrittenSuccess = { cmd ->
                written.add(cmd)
                done.countDown()
            },
            onFrameDrop = { _, _ -> stallHit.set(true) },
            onWriteException = { _, _ -> stallHit.set(true) },
            onStall = { _, _ -> stallHit.set(true) }
        )

        try {
            assertNotNull(dispatcher.offer(1, out, byteArrayOf(0x01), 519))
            assertNotNull(dispatcher.offer(1, out, byteArrayOf(0x02), 560))
            assertNotNull(dispatcher.offer(1, out, byteArrayOf(0x03), 304))
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(519, 560, 304), written)
            assertEquals(3, out.size())
            assertTrue(!stallHit.get())
        } finally {
            dispatcher.shutdown()
        }
    }
}
