package com.literec

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class RecordingStorageTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun verifiedStageSurvivesFailedPublication() {
        val stage = temp.newFile("recording.part")
        val original = byteArrayOf(3, 1, 4, 1, 5)
        stage.writeBytes(original)
        val failure = assertThrows(Output.PublicationFailure::class.java) {
            Outputs.completeStagedOutput(stage, ok = true, keepOriginal = true) { throw IOException("provider failed") }
        }
        assertEquals(stage.absolutePath, failure.recoveryLocation)
        assertArrayEquals(original, stage.readBytes())
    }

    @Test fun publishedAndInvalidStagesCleanUp() {
        val published = temp.newFile("published.part")
        val result = Outputs.completeStagedOutput(published, ok = true, keepOriginal = true) {
            Output.Published("recording.mp4", null)
        }
        assertEquals("recording.mp4", result?.name)
        assertFalse(published.exists())
        val invalid = temp.newFile("invalid.part")
        Outputs.completeStagedOutput(invalid, ok = false, keepOriginal = true) { error("should not publish") }
        assertFalse(invalid.exists())
    }

    @Test fun copyContinuesFromLastSuccessfulOffsetAfterPartialAndZeroTransfer() {
        assertFallback { from, offset, count, target ->
            if (offset == 0L) from.transferTo(offset, minOf(771, count), target) else 0L
        }
    }

    @Test fun failedTransferCanAdvanceTargetWithoutMakingCopyRepeatOrSkipBytes() {
        assertFallback { from, offset, count, target ->
            if (offset == 0L) from.transferTo(offset, minOf(889, count), target)
            else {
                from.transferTo(offset, minOf(403, count), target)
                throw IOException("driver reported failure after writing")
            }
        }
    }

    private fun assertFallback(transfer: RecordingCopy.Transfer) {
        val source = temp.newFile()
        val destination = temp.newFile()
        val data = ByteArray(3 * RecordingCopy.BUFFER_SIZE + 19) { (it * 41).toByte() }
        source.writeBytes(data)
        source.inputStream().use { input ->
            destination.outputStream().use { output ->
                val copied = RecordingCopy.betweenChannels(input.channel, output.channel, transfer)
                assertEquals(data.size.toLong(), copied)
            }
        }
        assertArrayEquals(data, source.readBytes())
        assertArrayEquals(data, destination.readBytes())
    }
}
