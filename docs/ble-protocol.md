# Observed A12 BLE protocol

Observed on the HY-26033 A12 with firmware V1.1.0. The Bluetooth transport uses the Nordic UART Service (NUS). Enable notifications on the TX characteristic before sending a command.

| GATT role | UUID |
| --- | --- |
| Service | `6e400001-b5a3-f393-e0a9-e50e24dcca9e` |
| Write to display | `6e400002-b5a3-f393-e0a9-e50e24dcca9e` |
| Notifications from display | `6e400003-b5a3-f393-e0a9-e50e24dcca9e` |

| Action | Hex payload or format |
| --- | --- |
| Read device identity | `AC FF CA` |
| Read transfer parameters | `AC 20 CA 04 <mode BE16> <index BE16>` |
| Clear stored images | `AC 21 CA` |
| Set carousel interval | `AC 22 CA 03 <seconds BE24>` |
| Start an upload | `AC 2F CA`; wait for `AC 2F CA 00` |
| Send a packet | `AC 02 <index BE16> <416 image bytes>` |
| Image confirmation | `91 02 00 19` |

Control packets use GATT writes with response; image packets use writes without response. Transfer mode `0000` projects one image and mode `0002` stores a carousel image. A frame consists of 384 image packets, numbered 0 through 383, carrying 159,744 image bytes. The 420-byte writes require an ATT MTU of at least 423.

Each image byte packs four 2-bit indices, starting with bits 7–6. The palette is black, white, yellow and red in that order. The frame starts at the bottom right and proceeds right to left, bottom row to top row.

For manual advance with multiple images, the library stores frames 2 through N first, sets the interval to zero, then sends frame 1 in projection mode. In the hardware test the first image appeared immediately after refresh and the first button press advanced to the next image. The physical test showed nine images cycling. An additional positively acknowledged upload at capacity did not appear in that cycle. Compatibility beyond the tested model and firmware remains unverified.
