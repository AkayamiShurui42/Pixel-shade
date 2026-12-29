package com.crimson.pixelshade

import org.junit.Assert.assertEquals
import org.junit.Test

class ShadeMotionPolicyTest {
    @Test fun shortDragReturnsToItsStartingAnchor() {
        assertEquals(1, ShadeMotionPolicy.settle(1.12f, 0f, 1))
        assertEquals(2, ShadeMotionPolicy.settle(1.9f, 0f, 2))
        assertEquals(0, ShadeMotionPolicy.settle(.1f, 0f, 0))
    }
    @Test fun directedDragAndFlingUseAdjacentAnchors() {
        assertEquals(2, ShadeMotionPolicy.settle(1.35f, 0f, 1))
        assertEquals(0, ShadeMotionPolicy.settle(.7f, 0f, 1))
        assertEquals(1, ShadeMotionPolicy.settle(1.8f, -1.6f, 2))
        assertEquals(2, ShadeMotionPolicy.settle(1.1f, 1.6f, 1))
        assertEquals(0, ShadeMotionPolicy.settle(-1f, -5f, 0))
        assertEquals(2, ShadeMotionPolicy.settle(5f, 5f, 2))
    }
}
