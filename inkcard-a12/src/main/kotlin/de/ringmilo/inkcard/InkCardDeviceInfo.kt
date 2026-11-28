package de.ringmilo.inkcard

/** Identity and current state reported by the display over BLE. */
data class InkCardDeviceInfo(
    val model: String,
    val hardwareVersion: String,
    val firmwareVersion: String,
    val batteryPercent: Int?,
    val storedImageCount: Int
)
