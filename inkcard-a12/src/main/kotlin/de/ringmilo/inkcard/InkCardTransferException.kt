package de.ringmilo.inkcard

import java.io.IOException

/** A device or transport failure. A carousel failure can leave only some images on the A12. */
class InkCardTransferException internal constructor(
    val stage: Stage,
    message: String,
    cause: Throwable? = null,
    val confirmedImages: Int = 0,
    val previousImagesMayHaveBeenCleared: Boolean = false
) : IOException(message, cause) {
    enum class Stage {
        CONNECT, DEVICE_INFO, TRANSFER_PARAMETERS, CLEAR_CAROUSEL, START_IMAGE,
        IMAGE_DATA, DISPLAY_CONFIRMATION, SET_CAROUSEL_INTERVAL
    }
}
