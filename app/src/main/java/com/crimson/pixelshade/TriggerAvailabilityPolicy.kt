package com.crimson.pixelshade

/** Keep the system shade available whenever the replacement cannot safely open. */
internal object TriggerAvailabilityPolicy {
    fun canPresent(enabled: Boolean, interactive: Boolean, locked: Boolean,
                   landscape: Boolean, hideInLandscape: Boolean): Boolean =
        enabled && interactive && !locked && !(landscape && hideInLandscape)
}
