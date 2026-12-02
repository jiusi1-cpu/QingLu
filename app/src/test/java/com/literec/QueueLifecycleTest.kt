package com.literec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class QueueLifecycleTest {
    @Test(timeout = 10_000) fun encodedQueueWrapsWhileProducerAndWriterReuseSlots() {
        val samples = 80_000
        val slots = 17
        val pool = EncodedSamplePool(4096, slots)
        val reused = IdentityHashMap<EncodedSamplePool.Sample, Unit>()
        val failure = AtomicReference<Throwable>()
        val producer = Thread {
            try {
                val source = ByteBuffer.allocateDirect(133)
                for (sequence in 0 until samples) {
                    val size = 5 + sequence % 123
                    source.clear()
                    source.putInt(3, sequence)
                    source.put(3 + size - 1, (sequence xor size).toByte())
                    while (!pool.offer(source, 3, size, sequence.toLong(), sequence and 1)) {
                        if (Thread.currentThread().isInterrupted) return@Thread
                        Thread.yield()
                    }
                }
            } catch (e: Throwable) { failure.set(e) }
        }.apply { isDaemon = true }
        producer.start()
        try {
            var arena: ByteBuffer? = null
            for (sequence in 0 until samples) {
                var next = pool.peek()
                while (next == null) {
                    failure.get()?.let { throw AssertionError(it) }
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    Thread.yield()
                    next = pool.peek()
                }
                reused[next] = Unit
                val buffer = pool.buffer(next)
                if (arena == null) arena = buffer else assertSame(arena, buffer)
                assertEquals(sequence, buffer.getInt(buffer.position()))
                assertEquals((sequence xor next.size).toByte(), buffer.get(buffer.limit() - 1))
                assertEquals(sequence.toLong(), next.ptsUs)
                assertEquals(sequence and 1, next.flags)
                pool.recycle(next)
            }
        } finally {
            producer.interrupt()
            producer.join(2000L)
        }
        assertEquals(slots, reused.size)
        assertFalse(producer.isAlive)
    }

    @Test(timeout = 10_000) fun microphoneRingDropsOldChunksAndDoesNotMixConcurrentWrites() {
        val queue = RecordingAudio.MicQueue()
        val block = ShortArray(RecordingAudio.CHUNK)
        val out = ShortArray(block.size)
        for (sequence in 1..6) {
            block.fill(sequence.toShort())
            queue.put(block, block.size)
        }
        for (sequence in 3..6) {
            queue.take(out, out.size)
            assertTrue(out.all { it == sequence.toShort() })
        }
        queue.take(out, out.size)
        assertTrue(out.all { it == 0.toShort() })

        val producer = Thread {
            for (sequence in 1..12_000) {
                block.fill(sequence.toShort())
                queue.put(block, block.size)
            }
        }.apply { isDaemon = true }
        producer.start()
        for (sequence in 1..12_000) {
            queue.take(out, out.size)
            val first = out[0]
            assertTrue(out.all { it == first })
        }
        producer.join(3000L)
        assertFalse(producer.isAlive)
    }

    @Test fun libraryCancelsQueuedDurationAndDropsAlreadyPostedOldGeneration() {
        val results = LinkedBlockingQueue<Runnable>()
        val jobs = DurationJobs { results.add(it) }
        val running = CountDownLatch(1)
        val release = CountDownLatch(1)
        val queuedRan = AtomicBoolean()
        val applied = ArrayList<Long>()
        try {
            jobs.submit("same-uri", { 77L }) { applied.add(it) }
            val stale = checkNotNull(results.poll(5L, TimeUnit.SECONDS))
            jobs.submit("running", { running.countDown(); release.await(); 1L }) { applied.add(it) }
            assertTrue(running.await(5L, TimeUnit.SECONDS))
            jobs.submit("waiting", { queuedRan.set(true); 2L }) { applied.add(it) }
            jobs.cancelPending()
            release.countDown()
            jobs.submit("same-uri", { 88L }) { applied.add(it) }
            stale.run()
            checkNotNull(results.poll(5L, TimeUnit.SECONDS)).run()
            assertEquals(listOf(88L), applied)
            assertFalse(queuedRan.get())
        } finally {
            release.countDown()
            jobs.close()
        }
    }
}
