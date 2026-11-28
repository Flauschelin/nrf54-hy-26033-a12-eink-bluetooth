# nRF54 HY-26033 A12 E-Ink Bluetooth Library

Independent Kotlin/Android library for sending images to the **nRF54 HY-26033 A12** E-Ink (e-paper) display over **Bluetooth Low Energy (BLE)**. Tested with the **832 × 768**, four-color A12 on firmware **V1.1.0**. The project is community-developed and unaffiliated with the device manufacturer.

**Internal testing only.** This publicly viewable repository is reserved for non-production testing by the project owner and authorized testers. See the [usage terms](LICENSE).

| Capability | Support |
| --- | --- |
| Device information | Read model, hardware, firmware, battery level and stored image count |
| Direct image | Send a single 832 × 768 bitmap |
| Image carousel | Replace the image collection with 1–9 frames, with a timed interval or manual button advance |
| Pixel palette | Black, white, yellow and red |
| Android | API 23 or later; Bluetooth runtime permission handling belongs to the host app |

The A12 uses the Nordic UART Service over GATT. The image and carousel commands are device-specific. See the [observed BLE protocol](docs/ble-protocol.md) for details and test limitations.

## How the protocol was determined

The library’s device-specific code was written from scratch. The protocol was inferred entirely from captured Bluetooth Low Energy (BLE) traffic between the companion app and the display, then verified with independent transfers on physical hardware.

## Build

Use JDK 17 or 21 and Android SDK 35.

```sh
./gradlew :inkcard-a12:testDebugUnitTest :inkcard-a12:lintRelease :inkcard-a12:assembleRelease
```

The release AAR is written to `inkcard-a12/build/outputs/aar/inkcard-a12-release.aar`. You can also copy the `inkcard-a12` module into a Gradle project, include it in settings, and declare `implementation(project(":inkcard-a12"))`. If you use the standalone AAR, add the Kotlin standard library and `org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0` to the host app.

## Android example

Supply a `BluetoothDevice` selected by your app. On Android 12 and later the app needs runtime `BLUETOOTH_CONNECT` permission; scanning requires its own BLE permissions. Call these suspending functions from a coroutine.

```kotlin
import de.ringmilo.inkcard.InkCardA12
import de.ringmilo.inkcard.InkCardFrame

val display = InkCardA12(context, bluetoothDevice)
val info = display.readDevice()
val first = InkCardFrame.fromBitmap(firstBitmap)   // 832 × 768 pixels
val next = InkCardFrame.fromBitmap(secondBitmap)  // 832 × 768 pixels

display.display(first)

// Replaces all images currently stored on the display.
display.replaceCarousel(listOf(first, next), InkCardA12.MANUAL_ADVANCE)
```

`fromBitmap` and `fromArgb` map pixels to the supported palette and flatten transparency onto white. For exact control, `fromPaletteIndices` accepts the indices 0 (black), 1 (white), 2 (yellow) and 3 (red).

`replaceCarousel` clears the previous image collection before sending. A failure or cancellation can leave a partial collection. `InkCardTransferException` supplies the failed phase, number of confirmed frames and whether the previous images may have been cleared. Keep the original frames if you want to retry.

The library tests use synthetic pixels with recorded command sequences. To build the optional Android hardware verification app, run `./gradlew :a12-device-test:assembleDebug`. Its instrumentation defaults to a read-only device check; replacing pictures requires a device address and `replace=true`.
