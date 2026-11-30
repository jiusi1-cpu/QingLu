package com.literec

import java.nio.ByteBuffer

/** A single-producer/single-consumer queue backed by a fixed arena and reusable descriptors. */
internal class EncodedSamplePool(private val capacity: Int, slots: Int) {
    internal class Sample {
        var offset = 0
        var size = 0
        var ptsUs = 0L
        var flags = 0
        var end = 0L
    }

    private val samples = Array(slots) { Sample() }
    private val output = ByteBuffer.allocateDirect(capacity)
    private val input = output.duplicate()
    @Volatile private var read = 0L
    @Volatile private var written = 0L
    @Volatile private var recycledBytes = 0L

    // Owned by the producer. Absolute offsets make wrapped ranges unambiguous.
    private var writeBytes = 0L
    private var emptyBase = 0L

    fun offer(source: ByteBuffer, offset: Int, size: Int, ptsUs: Long, flags: Int): Boolean {
        if (size <= 0 || size > capacity || offset < 0 || size > source.capacity() - offset) return false
        val sequence = written
        val tail = read
        if (sequence - tail >= samples.size) return false

        val position = (writeBytes % capacity).toInt()
        val start = if (size > capacity - position) writeBytes + capacity - position else writeBytes
        val end = start + size
        if (sequence == tail) emptyBase = start
        if (end - maxOf(recycledBytes, emptyBase) > capacity) return false

        val sample = samples[(sequence % samples.size).toInt()]
        sample.offset = (start % capacity).toInt()
        sample.size = size
        sample.ptsUs = ptsUs
        sample.flags = flags
        sample.end = end
        source.limit(offset + size)
        source.position(offset)
        input.clear()
        input.position(sample.offset)
        input.put(source)
        writeBytes = end
        written = sequence + 1
        return true
    }

    fun peek(): Sample? {
        val sequence = read
        return if (sequence == written) null else samples[(sequence % samples.size).toInt()]
    }

    fun buffer(sample: Sample): ByteBuffer {
        output.clear()
        output.limit(sample.offset + sample.size)
        output.position(sample.offset)
        return output
    }

    fun recycle(sample: Sample) {
        recycledBytes = sample.end
        read++
    }
}
