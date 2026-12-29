package com.crimson.pixelshade

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TriggerAvailabilityPolicyTest {
    @Test fun permitsOnlyAnEnabledInteractiveUnlockedDevice() {
        assertTrue(TriggerAvailabilityPolicy.canPresent(true, true, false, false, false))
        assertFalse(TriggerAvailabilityPolicy.canPresent(false, true, false, false, false))
        assertFalse(TriggerAvailabilityPolicy.canPresent(true, false, false, false, false))
        assertFalse(TriggerAvailabilityPolicy.canPresent(true, true, true, false, false))
    }

    @Test fun honorsLandscapePreference() {
        assertTrue(TriggerAvailabilityPolicy.canPresent(true, true, false, true, false))
        assertFalse(TriggerAvailabilityPolicy.canPresent(true, true, false, true, true))
        assertTrue(TriggerAvailabilityPolicy.canPresent(true, true, false, false, true))
    }
}
