package de.ringmilo.inkcard

import de.ringmilo.inkcard.InkCardTransferException.Stage
import java.io.IOException
import java.util.ArrayDeque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class A12ProtocolTest {
    private val identityRequest = tx("acffca")
    private val identityResponse = rx("acffca26c2f1f2f3f4f501413132202001010048592d32363033333230323631303136686f6c79696f74")
    private val parameters = tx("ac20ca0400000000")
    private val deviceState = rx("ac20ca1001020340030001a05f01000200090000")

    @Test fun replaysSingleImageTransferWithSyntheticPixels() = runBlocking {
        val capture = capture("a12-single.tsv")
        val transport = ScriptedTransport(listOf(identityRequest, identityResponse) + capture)
        A12Protocol(transport).display(frameFromTrace(capture.writesWithoutResponse()))
        transport.assertConsumed()
    }

    @Test fun replaysTwoImageCarouselWithSyntheticPixelsInCallerOrder() = runBlocking {
        val capture = capture("a12-carousel.tsv")
        val frames = capture.writesWithoutResponse().chunked(384).map(::frameFromTrace)
        val transport = ScriptedTransport(listOf(identityRequest, identityResponse, parameters, deviceState) + capture)
        A12Protocol(transport).replaceCarousel(frames, 300)
        transport.assertConsumed()
    }

    @Test fun storesTheFollowingImagesFirstAndProjectsTheInitialImageLast() = runBlocking {
        val transport = SimulatedA12()
        val order = listOf(3, 8, 5, 2, 7, 1, 4, 9, 6)
        val frames = order.map { pattern(it) }

        A12Protocol(transport).replaceCarousel(frames, InkCardA12.MANUAL_ADVANCE)

        assertEquals(order.drop(1) + order.first(), transport.acceptedFrames.map { it.first().toInt() and 0xFF })
        assertEquals((0..7).map { slot -> "ac20ca040002000$slot" },
            transport.commandHex.filter { it.startsWith("ac20ca040002") })
        assertEquals(listOf("ac22ca03000000", "ac20ca0400000000", "ac2fca"),
            transport.commandHex.takeLast(3))
        assertEquals(1, transport.commandHex.count { it == "ac21ca" })
    }

    @Test fun singleImageReplacementUsesProjectionAfterClearing() = runBlocking {
        val transport = SimulatedA12()
        A12Protocol(transport).replaceCarousel(listOf(pattern(3)), InkCardA12.MANUAL_ADVANCE)
        assertEquals(listOf("acffca", "ac20ca0400000000", "ac21ca", "ac20ca0400000000", "ac2fca"),
            transport.commandHex)
        assertEquals(1, transport.acceptedFrames.size)
    }

    @Test fun readDeviceReportsIdentityAndStoredCountWithoutAWriteThatChangesImages() = runBlocking {
        val transport = ScriptedTransport(listOf(identityRequest, identityResponse, parameters, deviceState))
        val info = A12Protocol(transport).readDevice()
        assertEquals(InkCardDeviceInfo("A12", "HY-26033", "V1.1.0", 95, 2), info)
        transport.assertConsumed()
    }

    @Test fun incompatibleMtuFailsBeforeClearingExistingPictures() = runBlocking {
        val transport = ScriptedTransport(listOf(identityRequest, identityResponse, parameters, deviceState), 419)
        val failure = transferFailure { A12Protocol(transport).replaceCarousel(List(2) { pattern(1) }, 300) }

        assertEquals(Stage.TRANSFER_PARAMETERS, failure.stage)
        assertFalse(failure.previousImagesMayHaveBeenCleared)
        transport.assertConsumed()
    }

    @Test fun wrongDeviceFailsBeforeRequestingTransferParameters() = runBlocking {
        val wrong = identityResponse.copy(payload = identityResponse.payload.copyOf().also { it[13] = 0x33 })
        val transport = ScriptedTransport(listOf(identityRequest, wrong))
        val failure = transferFailure { A12Protocol(transport).display(pattern(1)) }
        assertEquals(Stage.DEVICE_INFO, failure.stage)
        transport.assertConsumed()
    }

    @Test fun reportsPartialCarouselAndDoesNotRetryDestructiveCommands() = runBlocking {
        val transport = SimulatedA12(failAtSlot = 1)
        val failure = transferFailure { A12Protocol(transport).replaceCarousel(List(3) { pattern(1) }, 300) }

        assertEquals(Stage.DISPLAY_CONFIRMATION, failure.stage)
        assertEquals(1, failure.confirmedImages)
        assertTrue(failure.previousImagesMayHaveBeenCleared)
        assertEquals(1, transport.commandHex.count { it == "ac21ca" })
        assertFalse(transport.commandHex.any { it.startsWith("ac22") })
    }

    @Test fun rejectsMalformedStartReplyBeforeSendingPixels() = runBlocking {
        val transport = ScriptedTransport(listOf(identityRequest, identityResponse, parameters, deviceState,
            tx("ac2fca"), rx("ac2fca01")))
        val failure = transferFailure { A12Protocol(transport).display(pattern(1)) }
        assertEquals(Stage.START_IMAGE, failure.stage)
        transport.assertConsumed()
    }

    @Test fun propagatesCancellationAndStopsAfterThePendingWrite() = runBlocking {
        val transport = SimulatedA12(cancelAtPacket = 7)
        try {
            A12Protocol(transport).replaceCarousel(List(2) { pattern(1) }, 300)
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            assertEquals(7, transport.currentPackets)
            assertTrue(transport.acceptedFrames.isEmpty())
            assertFalse(transport.commandHex.any { it.startsWith("ac22") })
        }
    }

    @Test fun malformedCarouselFailsBeforeDeviceAccess() = runBlocking {
        val transport = ScriptedTransport(emptyList())
        val protocol = A12Protocol(transport)
        invalid { protocol.replaceCarousel(emptyList(), 300) }
        invalid { protocol.replaceCarousel(List(10) { pattern(1) }, 300) }
        invalid { protocol.replaceCarousel(List(2) { pattern(1) }, -1) }
        invalid { protocol.replaceCarousel(List(2) { pattern(1) }, 0x1000000) }
        transport.assertConsumed()
    }

    @Test fun packsFromBottomRightWithMostSignificantColorFirst() {
        val pixels = IntArray(InkCardFrame.WIDTH * InkCardFrame.HEIGHT) { 0xFFFFFFFF.toInt() }
        pixels[pixels.lastIndex] = 0xFF000000.toInt()
        pixels[pixels.lastIndex - 1] = 0xFFFFFF00.toInt()
        pixels[pixels.lastIndex - 2] = 0xFFFF0000.toInt()
        pixels[pixels.lastIndex - 3] = 0x00121212
        pixels[0] = 0xFFFF0000.toInt()
        val frame = InkCardFrame.fromArgb(pixels)
        val begin = ByteArray(2)
        val end = ByteArray(2)
        frame.copyRange(0, 2, begin, 0)
        frame.copyRange(InkCardFrame.SIZE - 2, 2, end, 0)
        assertArrayEquals(byteArrayOf(0x2D, 0x55), begin)
        assertArrayEquals(byteArrayOf(0x55, 0x57), end)
    }

    private fun pattern(firstPackedByte: Int): InkCardFrame {
        val indices = ByteArray(InkCardFrame.WIDTH * InkCardFrame.HEIGHT)
        for (i in 0..3) indices[indices.lastIndex - i] = ((firstPackedByte ushr (6 - i * 2)) and 3).toByte()
        return InkCardFrame.fromPaletteIndices(indices)
    }

    private fun frameFromTrace(packets: List<ByteArray>): InkCardFrame {
        val indices = ByteArray(InkCardFrame.WIDTH * InkCardFrame.HEIGHT)
        var position = indices.lastIndex
        packets.forEach { packet ->
            for (i in 4 until packet.size) {
                val value = packet[i].toInt() and 255
                for (shift in 6 downTo 0 step 2) indices[position--] = ((value ushr shift) and 3).toByte()
            }
        }
        assertEquals(-1, position)
        return InkCardFrame.fromPaletteIndices(indices)
    }

    private suspend fun transferFailure(block: suspend () -> Unit): InkCardTransferException {
        try {
            block()
        } catch (failure: InkCardTransferException) {
            return failure
        }
        throw AssertionError("Expected an InkCardTransferException")
    }

    private suspend fun invalid(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected input validation to fail")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }

    private class SimulatedA12(private val failAtSlot: Int = -1, private val cancelAtPacket: Int = -1) : A12Transport {
        override val maxWriteSize = 505
        val commandHex = mutableListOf<String>()
        val acceptedFrames = mutableListOf<ByteArray>()
        private val replies = ArrayDeque<ByteArray>()
        private val buffer = ByteArray(InkCardFrame.SIZE)
        var currentPackets = 0
            private set
        private var slot = 0

        override suspend fun write(bytes: ByteArray, withResponse: Boolean) {
            if (withResponse) {
                val hex = bytes.hex()
                commandHex.add(hex)
                val answer = when (hex.substring(0, 6)) {
                    "acffca" -> "acffca26c2f1f2f3f4f501413132202001010048592d32363033333230323631303136686f6c79696f74"
                    "ac20ca" -> {
                        assertTrue("Unsupported transfer mode: $hex", hex.startsWith("ac20ca040002") ||
                            hex == "ac20ca0400000000")
                        slot = (bytes[6].toInt() and 255) * 256 + (bytes[7].toInt() and 255)
                        "ac20ca1001020340030001a05f0100%02x00090000".format(acceptedFrames.size)
                    }
                    "ac21ca" -> {
                        acceptedFrames.clear()
                        "ac21ca00"
                    }
                    "ac2fca" -> {
                        currentPackets = 0
                        "ac2fca00"
                    }
                    "ac22ca" -> "ac22ca00"
                    else -> throw AssertionError("Unexpected command $hex")
                }
                replies.add(answer.bytes())
            } else {
                if (currentPackets == cancelAtPacket) throw CancellationException("test cancellation")
                assertEquals(420, bytes.size)
                assertArrayEquals(byteArrayOf(0xAC.toByte(), 2, (currentPackets ushr 8).toByte(),
                    currentPackets.toByte()), bytes.copyOf(4))
                bytes.copyInto(buffer, currentPackets * 416, 4)
                currentPackets++
                if (currentPackets == 384) {
                    if (slot == failAtSlot) {
                        replies.add("91020119".bytes())
                    } else {
                        acceptedFrames.add(buffer.copyOf())
                        replies.add("91020019".bytes())
                    }
                }
            }
        }

        override suspend fun notification(): ByteArray = replies.poll() ?: throw IOException("No simulated reply")
    }

    private data class Event(val type: String, val payload: ByteArray)

    private class ScriptedTransport(events: List<Event>, override val maxWriteSize: Int = 505) : A12Transport {
        private val events = ArrayDeque(events)
        private val notifications = ArrayDeque<ByteArray>()

        override suspend fun write(bytes: ByteArray, withResponse: Boolean) {
            val expected = events.remove()
            assertEquals(if (withResponse) "write-request" else "write-command", expected.type)
            assertArrayEquals(expected.payload, bytes)
            while (events.peek()?.type == "notification") notifications.add(events.remove().payload)
        }

        override suspend fun notification(): ByteArray = notifications.remove()

        fun assertConsumed() {
            assertTrue("${events.size} unconsumed writes", events.isEmpty())
            assertTrue("${notifications.size} unconsumed notifications", notifications.isEmpty())
        }
    }

    private fun capture(name: String): List<Event> =
        requireNotNull(javaClass.getResourceAsStream("/gatt/$name")).bufferedReader().useLines { lines ->
            lines.drop(1).map { line ->
                val columns = line.split('\t')
                Event(columns[0], columns[1].bytes())
            }.toList()
        }

    private fun List<Event>.writesWithoutResponse() = filter { it.type == "write-command" }.map { it.payload }
    private fun rx(hex: String) = Event("notification", hex.bytes())
    private fun tx(hex: String) = Event("write-request", hex.bytes())

    private companion object {
        fun String.bytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
