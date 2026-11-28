package de.ringmilo.inkcard

import de.ringmilo.inkcard.InkCardTransferException.Stage
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal interface A12Transport {
    val maxWriteSize: Int

    suspend fun write(bytes: ByteArray, withResponse: Boolean)
    suspend fun notification(): ByteArray
}

internal class A12Protocol(private val transport: A12Transport) {
    companion object {
        private const val PREFIX = 0xAC
        private const val SUFFIX = 0xCA
        private const val INFO = 0xFF
        private const val PARAMETERS = 0x20
        private const val PROJECTION_MODE = 0
        private const val CAROUSEL_MODE = 2
        private const val CLEAR = 0x21
        private const val INTERVAL = 0x22
        private const val START = 0x2F
        private const val IMAGE_CHUNK_SIZE = 416
        private const val PACKET_HEADER_SIZE = 4
        private const val RESPONSE_TIMEOUT_MS = 10_000L
        private const val IMAGE_TIMEOUT_MS = 45_000L
        private val imageConfirmation = bytes(0x91, 0x02, 0x00, 0x19)

        fun validateCarousel(frameCount: Int, intervalSeconds: Int) {
            require(frameCount in 1..InkCardA12.MAX_CAROUSEL_IMAGES) { "The display requires 1–9 frames" }
            require(intervalSeconds in 0..0xFFFFFF) { "Carousel interval must be an unsigned 24-bit value" }
        }

        private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
        private fun ByteArray.unsigned(at: Int) = this[at].toInt() and 0xFF
        private fun ByteArray.u16(at: Int) = (unsigned(at) shl 8) or unsigned(at + 1)
        private fun ByteArray.startsWith(prefix: ByteArray) =
            size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
    }

    suspend fun readDevice(): InkCardDeviceInfo {
        val identity = readIdentity()
        val parameters = readParameters(PROJECTION_MODE, 0)
        return InkCardDeviceInfo(identity.model, identity.hardware, identity.firmware,
            parameters.batteryPercent, parameters.storedImages)
    }

    suspend fun display(frame: InkCardFrame) {
        readIdentity()
        val parameters = readParameters(PROJECTION_MODE, 0)
        checkWriteSize(parameters)
        sendImage(frame, parameters)
    }

    suspend fun replaceCarousel(frames: List<InkCardFrame>, seconds: Int) {
        validateCarousel(frames.size, seconds)
        readIdentity()
        checkWriteSize(readParameters(PROJECTION_MODE, 0))

        val showFirstImmediately = seconds == InkCardA12.MANUAL_ADVANCE && frames.size > 1
        // The button starts at the oldest stored image. Append and project the initial
        // image last so the first short press shows the second image in the caller's list.
        val storedOrder = if (showFirstImmediately) frames.drop(1) + frames.first() else frames
        var confirmed = 0
        try {
            acknowledge(Stage.CLEAR_CAROUSEL, CLEAR)
            storedOrder.forEachIndexed { slot, frame ->
                val isInitialProjection = showFirstImmediately && slot == storedOrder.lastIndex
                // The A12 can stop responding while a direct projection is refreshing.
                if (isInitialProjection) setCarouselInterval(seconds)
                val mode = if (frames.size == 1 || isInitialProjection) PROJECTION_MODE else CAROUSEL_MODE
                val parameters = readParameters(mode, if (mode == PROJECTION_MODE) 0 else slot)
                if (showFirstImmediately && parameters.storedImages != slot) {
                    throw failure(Stage.TRANSFER_PARAMETERS,
                        "The A12 reports ${parameters.storedImages} stored images; expected $slot")
                }
                checkWriteSize(parameters)
                sendImage(frame, parameters)
                confirmed++
            }
            if (frames.size > 1 && !showFirstImmediately) setCarouselInterval(seconds)
        } catch (failure: InkCardTransferException) {
            throw InkCardTransferException(
                failure.stage, "Carousel update failed after $confirmed confirmed image(s): ${failure.message}",
                failure, confirmedImages = confirmed, previousImagesMayHaveBeenCleared = true
            )
        }
    }

    private suspend fun setCarouselInterval(seconds: Int) {
        acknowledge(Stage.SET_CAROUSEL_INTERVAL, INTERVAL, 3, seconds ushr 16, seconds ushr 8, seconds)
    }

    private data class Identity(val model: String, val hardware: String, val firmware: String)
    private data class Parameters(val chunkSize: Int, val batteryPercent: Int?, val storedImages: Int)

    private suspend fun readIdentity(): Identity = at(Stage.DEVICE_INFO) {
        val reply = command(INFO, stage = Stage.DEVICE_INFO)
        val length = reply.getOrNull(3)?.toInt()?.and(0xFF)
        if (reply.size < 27 || length != reply.size - 4) {
            throw failure(Stage.DEVICE_INFO, "Invalid device identity response")
        }
        val model = String(reply, 11, 5, Charsets.US_ASCII).trim()
        val hardware = String(reply, 19, 8, Charsets.US_ASCII).trim()
        if (model != "A12" || hardware != "HY-26033") {
            throw failure(Stage.DEVICE_INFO, "Unsupported InkCard model or hardware: $model / $hardware")
        }
        val firmware = (16..18).joinToString(".", prefix = "V") { reply.unsigned(it).toString() }
        Identity(model, hardware, firmware)
    }

    private suspend fun readParameters(mode: Int, slot: Int): Parameters = at(Stage.TRANSFER_PARAMETERS) {
        val stage = Stage.TRANSFER_PARAMETERS
        val reply = command(PARAMETERS, 4, mode ushr 8, mode, slot ushr 8, slot, stage = stage)
        if (reply.size < 16 || reply.unsigned(3) != reply.size - 4) {
            throw failure(stage, "Invalid transfer parameter response")
        }
        val width = reply.u16(6)
        val height = reply.u16(8)
        val chunkSize = reply.u16(10)
        if (width != InkCardFrame.WIDTH || height != InkCardFrame.HEIGHT || chunkSize != IMAGE_CHUNK_SIZE) {
            throw failure(stage, "Unsupported A12 transfer format: ${width}x$height, $chunkSize data bytes per packet")
        }
        Parameters(chunkSize, reply.unsigned(12).takeIf { it <= 100 }, reply.unsigned(15))
    }

    private fun checkWriteSize(parameters: Parameters) {
        val required = parameters.chunkSize + PACKET_HEADER_SIZE
        if (transport.maxWriteSize < required) {
            throw failure(Stage.TRANSFER_PARAMETERS,
                "The BLE connection accepts ${transport.maxWriteSize} bytes per write. The A12 requires $required.")
        }
    }

    private suspend fun sendImage(frame: InkCardFrame, parameters: Parameters) {
        acknowledge(Stage.START_IMAGE, START)
        at(Stage.IMAGE_DATA) {
            val sent = withTimeoutOrNull(IMAGE_TIMEOUT_MS) {
                val chunk = parameters.chunkSize
                for (index in 0 until InkCardFrame.SIZE / chunk) {
                    currentCoroutineContext().ensureActive()
                    val packet = ByteArray(PACKET_HEADER_SIZE + chunk)
                    packet[0] = PREFIX.toByte()
                    packet[1] = 2
                    packet[2] = (index ushr 8).toByte()
                    packet[3] = index.toByte()
                    frame.copyRange(index * chunk, chunk, packet, PACKET_HEADER_SIZE)
                    transport.write(packet, withResponse = false)
                }
                true
            }
            if (sent != true) throw failure(Stage.IMAGE_DATA, "Timed out sending an image")
        }
        at(Stage.DISPLAY_CONFIRMATION) {
            val reply = await(bytes(0x91, 0x02), Stage.DISPLAY_CONFIRMATION)
            if (!reply.contentEquals(imageConfirmation)) {
                throw failure(Stage.DISPLAY_CONFIRMATION, "The A12 did not confirm the image: ${reply.hex()}")
            }
        }
    }

    private suspend fun acknowledge(stage: Stage, code: Int, vararg payload: Int) = at(stage) {
        val reply = command(code, *payload, stage = stage)
        if (reply.size != 4 || reply.unsigned(3) != 0) {
            throw failure(stage, "The A12 rejected the command: ${reply.hex()}")
        }
    }

    private suspend fun command(code: Int, vararg payload: Int, stage: Stage): ByteArray {
        currentCoroutineContext().ensureActive()
        val prefix = bytes(PREFIX, code, SUFFIX)
        transport.write(prefix + bytes(*payload), withResponse = true)
        return await(prefix, stage)
    }

    private suspend fun await(prefix: ByteArray, stage: Stage): ByteArray =
        withTimeoutOrNull(RESPONSE_TIMEOUT_MS) {
            var reply = transport.notification()
            while (!reply.startsWith(prefix)) reply = transport.notification()
            reply
        } ?: throw failure(stage, "No A12 reply for ${prefix.hex()}")

    private suspend inline fun <T> at(stage: Stage, block: () -> T): T = try {
        block()
    } catch (failure: InkCardTransferException) {
        throw failure
    } catch (failure: IOException) {
        throw InkCardTransferException(stage, failure.message ?: "Bluetooth I/O failed", failure)
    } catch (failure: SecurityException) {
        throw InkCardTransferException(stage, "Android Bluetooth access is unavailable", failure)
    }

    private fun failure(stage: Stage, message: String) = InkCardTransferException(stage, message)

    private fun ByteArray.hex() = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
