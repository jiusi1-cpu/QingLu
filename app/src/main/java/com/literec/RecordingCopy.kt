package com.literec

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

internal object RecordingCopy {
    fun interface Transfer {
        fun move(from: FileChannel, offset: Long, count: Long, to: FileChannel): Long
    }

    const val BUFFER_SIZE = 64 * 1024
    private val systemTransfer = Transfer { from, offset, count, to -> from.transferTo(offset, count, to) }

    fun toFile(source: File, sink: FileOutputStream): Long = source.inputStream().use {
        betweenChannels(it.channel, sink.channel)
    }

    fun betweenChannels(from: FileChannel, to: FileChannel, transfer: Transfer = systemTransfer): Long {
        val total = from.size()
        to.truncate(0)
        to.position(0)
        var copied = 0L
        try {
            while (copied < total) {
                val n = transfer.move(from, copied, total - copied, to)
                if (n == 0L) break
                copied += n
            }
        } catch (_: UnsupportedOperationException) {
            // Providers can expose a seekable proxy that doesn't support kernel transfers.
        } catch (_: IOException) {
            // The channel's position can advance before the transfer reports a failure.
        }

        if (copied < total) {
            from.position(copied)
            to.truncate(copied)
            to.position(copied)
            val bytes = ByteBuffer.allocate(BUFFER_SIZE)
            while (copied < total) {
                bytes.clear()
                bytes.limit(minOf(bytes.capacity().toLong(), total - copied).toInt())
                if (from.read(bytes) <= 0) throw IOException("Staged source ended during copy")
                bytes.flip()
                while (bytes.hasRemaining()) {
                    val written = to.write(bytes)
                    if (written <= 0) throw IOException("Destination stopped accepting copied bytes")
                    copied += written
                }
            }
        }
        if (copied != total || to.size() != total) throw IOException("Staged copy is incomplete")
        return copied
    }
}
