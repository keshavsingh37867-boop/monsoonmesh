package com.monsoonmesh.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class LocationHelperTest {

    @Test
    fun `haversine distance and bearing match known coordinates`() {
        // ~1.11 km due north from Mumbai center
        val distNorth = LocationHelper.distanceMeters(19.0760, 72.8777, 19.0860, 72.8777)
        val bearingNorth = LocationHelper.bearingDegrees(19.0760, 72.8777, 19.0860, 72.8777)
        assertTrue("Expected ~1112m, got $distNorth", abs(distNorth - 1112f) < 25f)
        assertEquals(0f, bearingNorth, 1.5f)

        // Due east ~1.05 km
        val distEast = LocationHelper.distanceMeters(19.0760, 72.8777, 19.0760, 72.8877)
        val bearingEast = LocationHelper.bearingDegrees(19.0760, 72.8777, 19.0760, 72.8877)
        assertTrue("Expected ~1050m, got $distEast", abs(distEast - 1052f) < 25f)
        assertEquals(90f, bearingEast, 1.5f)
    }
}
