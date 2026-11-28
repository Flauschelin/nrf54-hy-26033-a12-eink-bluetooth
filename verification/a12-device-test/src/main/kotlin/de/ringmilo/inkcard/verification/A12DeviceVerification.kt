package de.ringmilo.inkcard.verification

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Instrumentation
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import de.ringmilo.inkcard.InkCardA12
import de.ringmilo.inkcard.InkCardFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Locale

/** Shell-driven Android GATT verification against the assembled release AAR. */
class A12DeviceVerification : Instrumentation() {
    private lateinit var arguments: Bundle

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        this.arguments = arguments ?: Bundle.EMPTY
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            runBlocking { verify(result) }
            finish(Activity.RESULT_OK, result)
        } catch (failure: Exception) {
            result.putString("stream", "\nFAIL: ${failure.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    @SuppressLint("MissingPermission") // The test APK is installed with runtime permissions granted.
    private suspend fun verify(result: Bundle) {
        val address = arguments.getString("address")?.uppercase(Locale.ROOT)
        val replace = arguments.getString("replace") == "true"
        require(address == null || BluetoothAdapter.checkBluetoothAddress(address)) {
            "Invalid Bluetooth address"
        }
        require(!replace || address != null) { "A specific Bluetooth address is required for replacement" }

        val device = findDevice(address, arguments.getString("name") ?: "InkCard-A12")
        val client = InkCardA12(targetContext, device)
        val info = client.readDevice()
        result.putString("address", device.address)
        result.putString("deviceBefore", info.toString())
        if (!replace) {
            result.putString("stream", "\nPASS: read-only A12 check complete. Address: ${device.address}\n$info\n")
            return
        }

        val showMode = arguments.getString("showMode") == "true"
        val order = if (showMode) (100..108).toList() else listOf(3, 8, 5, 2, 7, 1)
        val interval = if (showMode) InkCardA12.MANUAL_ADVANCE else InkCardA12.DEFAULT_INTERVAL_SECONDS
        client.replaceCarousel(order.map(::numberedFrame), interval)
        // Wait until the A12 is responsive after the last physical projection.
        if (showMode) delay(12_000)
        val after = client.readDevice()
        check(after.storedImageCount == order.size) {
            "The A12 reported ${after.storedImageCount} images after the confirmed transfers"
        }
        result.putInt("storedImageCountAfter", after.storedImageCount)
        result.putString("stream", "\nPASS: ${order.size} images acknowledged and counted by the A12. " +
            "Use the physical button to check the order ${order.joinToString()} cyclically.\n")
    }

    private fun numberedFrame(number: Int): InkCardFrame {
        val bitmap = Bitmap.createBitmap(InkCardFrame.WIDTH, InkCardFrame.HEIGHT, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = if (number >= 100) 410f else 480f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText(number.toString(), canvas.width / 2f, 555f, paint)
            return InkCardFrame.fromBitmap(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun findDevice(address: String?, name: String): BluetoothDevice {
        val adapter = targetContext.getSystemService(BluetoothManager::class.java)?.adapter
        val scanner = checkNotNull(adapter?.bluetoothLeScanner) { "Bluetooth LE scanning is unavailable" }
        val filter = ScanFilter.Builder().apply {
            if (address == null) setDeviceName(name) else setDeviceAddress(address)
        }.build()
        val found = CompletableDeferred<BluetoothDevice>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                found.complete(result.device)
            }

            override fun onScanFailed(errorCode: Int) {
                found.completeExceptionally(IllegalStateException("Bluetooth scan failed: $errorCode"))
            }
        }
        scanner.startScan(listOf(filter), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            callback)
        return try {
            withTimeout(20_000) { found.await() }
        } finally {
            scanner.stopScan(callback)
        }
    }
}
