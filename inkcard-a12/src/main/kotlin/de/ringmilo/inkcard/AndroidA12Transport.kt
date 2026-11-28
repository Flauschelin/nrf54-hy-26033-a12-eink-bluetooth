package de.ringmilo.inkcard

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Single GATT connection. Each Android GATT operation is allowed to finish before the next starts. */
@SuppressLint("MissingPermission") // The public client checks the host app's runtime permission.
internal class AndroidA12Transport : BluetoothGattCallback(), A12Transport, Closeable {
    private companion object {
        val SERVICE = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val WRITE = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val NOTIFY = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val ATT_HEADER_SIZE = 3
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val OPERATION_TIMEOUT_MS = 8_000L
        const val MAX_REQUESTED_MTU = 517
        const val BUSY_ATTEMPTS = 4
    }

    private enum class Operation { CONNECT, DISCOVER, MTU, SUBSCRIBE, WRITE }
    private data class Result(val operation: Operation, val status: Int, val mtu: Int = 0)

    private val operations = Channel<Result>(Channel.UNLIMITED)
    private val notifications = Channel<ByteArray>(64)
    private var link: BluetoothGatt? = null
    private lateinit var writer: BluetoothGattCharacteristic
    override var maxWriteSize: Int = 20
        private set

    suspend fun connect(context: Context, device: BluetoothDevice) {
        val gatt = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException("Android could not open a BLE connection")
        link = gatt
        await(Operation.CONNECT, CONNECT_TIMEOUT_MS)
        requireStarted(gatt.discoverServices(), "discover services")
        await(Operation.DISCOVER)
        val service = gatt.getService(SERVICE) ?: throw IOException("Nordic UART Service is missing")
        writer = service.getCharacteristic(WRITE) ?: throw IOException("A12 write characteristic is missing")
        val reader = service.getCharacteristic(NOTIFY) ?: throw IOException("A12 notify characteristic is missing")
        val writeModes = BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        if ((writer.properties and writeModes) != writeModes ||
            (reader.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0) {
            throw IOException("A12 GATT characteristics do not support the expected operations")
        }
        val descriptor = reader.getDescriptor(CCCD) ?: throw IOException("A12 notification descriptor is missing")
        requireStarted(gatt.requestMtu(MAX_REQUESTED_MTU), "request an ATT MTU")
        maxWriteSize = minOf(await(Operation.MTU).mtu - ATT_HEADER_SIZE, 512)
        requireStarted(gatt.setCharacteristicNotification(reader, true), "enable A12 notifications")
        subscribe(gatt, descriptor)
        await(Operation.SUBSCRIBE)
    }

    override suspend fun write(bytes: ByteArray, withResponse: Boolean) {
        val gatt = checkNotNull(link)
        val writeType = if (withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        if (Build.VERSION.SDK_INT < 33) {
            writeLegacy(gatt, bytes, writeType)
            await(Operation.WRITE)
            return
        }
        for (attempt in 0 until BUSY_ATTEMPTS) {
            val result = gatt.writeCharacteristic(writer, bytes, writeType)
            if (result == BluetoothStatusCodes.SUCCESS) {
                await(Operation.WRITE)
                return
            }
            if (result != BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY || attempt == BUSY_ATTEMPTS - 1) {
                throw IOException("Android refused a BLE write (status $result)")
            }
            // A busy return means Android never accepted this packet for transmission.
            delay(20L * (attempt + 1))
        }
    }

    override suspend fun notification(): ByteArray = notifications.receive()

    override fun close() {
        val gatt = link
        link = null
        end(IOException("BLE connection was closed"))
        // Permissions can be revoked during a transfer. Cleanup must not mask the original error.
        if (gatt != null) {
            try {
                gatt.disconnect()
            } catch (_: SecurityException) {
                // Close the local GATT client even if disconnect no longer has permission.
            } finally {
                try {
                    gatt.close()
                } catch (_: SecurityException) {
                    // The app no longer has access to Bluetooth.
                }
            }
        }
    }

    private fun end(reason: IOException) {
        operations.close(reason)
        notifications.close(reason)
    }

    private fun requireStarted(result: Boolean, operation: String) {
        if (!result) throw IOException("Android could not $operation")
    }

    private suspend fun await(operation: Operation, timeout: Long = OPERATION_TIMEOUT_MS): Result {
        val result = withTimeoutOrNull(timeout) {
            var candidate = operations.receive()
            while (candidate.operation != operation) candidate = operations.receive()
            candidate
        } ?: throw IOException("Timed out waiting for BLE ${operation.name.lowercase()}")
        if (result.status != BluetoothGatt.GATT_SUCCESS) {
            throw IOException("BLE ${operation.name.lowercase()} failed (status ${result.status})")
        }
        return result
    }

    @Suppress("DEPRECATION")
    private fun subscribe(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor) {
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val started = if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            descriptor.value = value
            gatt.writeDescriptor(descriptor)
        }
        requireStarted(started, "subscribe to A12 notifications")
    }

    @Suppress("DEPRECATION")
    private fun writeLegacy(gatt: BluetoothGatt, bytes: ByteArray, writeType: Int) {
        writer.writeType = writeType
        writer.value = bytes
        requireStarted(gatt.writeCharacteristic(writer), "write A12 data")
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
            end(IOException("The A12 Bluetooth connection ended (status $status)"))
        } else if (newState == BluetoothProfile.STATE_CONNECTED) {
            operations.trySend(Result(Operation.CONNECT, status))
        }
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        operations.trySend(Result(Operation.DISCOVER, status))
    }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        operations.trySend(Result(Operation.MTU, status, mtu))
    }

    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        if (descriptor.uuid == CCCD && descriptor.characteristic.uuid == NOTIFY) {
            operations.trySend(Result(Operation.SUBSCRIBE, status))
        }
    }

    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        if (characteristic.uuid == WRITE) operations.trySend(Result(Operation.WRITE, status))
    }

    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ) {
        if (characteristic.uuid == NOTIFY) queueNotification(value)
    }

    @Suppress("DEPRECATION")
    @Deprecated("For Android 12 and earlier only")
    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        // Android 13 can dispatch the legacy callback as well as the value callback.
        if (Build.VERSION.SDK_INT < 33 && characteristic.uuid == NOTIFY) {
            characteristic.value?.let(::queueNotification)
        }
    }

    private fun queueNotification(value: ByteArray) {
        val result = notifications.trySend(value.copyOf())
        if (result.isFailure && !result.isClosed) end(IOException("Too many queued A12 notifications"))
    }
}
