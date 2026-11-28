package de.ringmilo.inkcard

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Android client for the HolyIOT InkCard A12 (HY-26033).
 *
 * The host app selects a BLE device and obtains BLUETOOTH_CONNECT on Android 12 and later.
 * Operations open and close their own GATT connection and are serialized per device in this process.
 */
class InkCardA12(context: Context, private val device: BluetoothDevice) {
    private val context = context.applicationContext

    companion object {
        const val MAX_CAROUSEL_IMAGES = 9
        const val DEFAULT_INTERVAL_SECONDS = 300
        const val MANUAL_ADVANCE = 0

        private val deviceLocks = Array(32) { Mutex() }
    }

    /** Reads identity, battery level and stored image count without changing the image list. */
    suspend fun readDevice(): InkCardDeviceInfo = useDevice { readDevice() }

    /** Sends a single image using the device's normal projection mode. */
    suspend fun display(frame: InkCardFrame) = useDevice { display(frame) }

    /**
     * Replaces the previous images with 1–9 frames, in the exact order of [frames].
     * The device confirms each frame and, for multiple images, the interval.
     * Pass [MANUAL_ADVANCE] to show the first frame and request button-only advancement.
     * This operation is not atomic.
     * After a failure or cancellation the previous images may be gone and only part of the new
     * list may be present. Keep the source frames in the host app if the user needs to retry.
     */
    suspend fun replaceCarousel(
        frames: List<InkCardFrame>,
        intervalSeconds: Int = DEFAULT_INTERVAL_SECONDS
    ) {
        val ordered = frames.toList()
        A12Protocol.validateCarousel(ordered.size, intervalSeconds)
        useDevice { replaceCarousel(ordered, intervalSeconds) }
    }

    @SuppressLint("MissingPermission")
    private suspend fun <T> useDevice(block: suspend A12Protocol.() -> T): T {
        if (Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            throw InkCardTransferException(InkCardTransferException.Stage.CONNECT,
                "Android BLUETOOTH_CONNECT permission is required")
        }
        val lock = deviceLocks[(device.hashCode() and Int.MAX_VALUE) % deviceLocks.size]
        return lock.withLock {
            openConnection().use { transport -> A12Protocol(transport).block() }
        }
    }

    private suspend fun openConnection(): AndroidA12Transport {
        try {
            return connectOnce()
        } catch (failure: SecurityException) {
            throw connectionFailure(failure)
        } catch (_: IOException) {
            // Reconnect once while no device command has been sent. Writes are never replayed.
            delay(350)
        }
        return try {
            connectOnce()
        } catch (failure: IOException) {
            throw connectionFailure(failure)
        } catch (failure: SecurityException) {
            throw connectionFailure(failure)
        }
    }

    private suspend fun connectOnce(): AndroidA12Transport {
        val transport = AndroidA12Transport()
        var connected = false
        try {
            transport.connect(context, device)
            connected = true
            return transport
        } finally {
            if (!connected) transport.close()
        }
    }

    private fun connectionFailure(cause: Exception) = InkCardTransferException(
        InkCardTransferException.Stage.CONNECT, cause.message ?: "Bluetooth connection failed", cause
    )
}
