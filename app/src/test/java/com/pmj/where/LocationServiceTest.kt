package com.pmj.where

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocationServiceTest {

    @Test
    fun selectLocationLabel_prefersLocalityWhenPresent() {
        val result = LocationService.selectLocationLabel(
            locality = "Kochi",
            subLocality = "Edappally",
            subAdminArea = "Ernakulam",
            adminArea = "Kerala"
        )
        assertEquals("Kochi", result)
    }

    @Test
    fun selectLocationLabel_fallsBackToSubLocalityWhenLocalityMissing() {
        val result = LocationService.selectLocationLabel(
            locality = null,
            subLocality = "Edappally",
            subAdminArea = "Ernakulam",
            adminArea = "Kerala"
        )
        assertEquals("Edappally", result)
    }

    @Test
    fun selectLocationLabel_fallsBackThroughBlankValuesAndTrims() {
        val result = LocationService.selectLocationLabel(
            locality = "   ",
            subLocality = "",
            subAdminArea = "  Ernakulam  ",
            adminArea = "Kerala"
        )
        assertEquals("Ernakulam", result)
    }

    @Test
    fun selectLocationLabel_fallsBackToAdminAreaWhenOnlyAdminAreaPresent() {
        val result = LocationService.selectLocationLabel(
            locality = null,
            subLocality = null,
            subAdminArea = " ",
            adminArea = "Kerala"
        )
        assertEquals("Kerala", result)
    }

    @Test
    fun selectLocationLabel_returnsNullWhenAllFieldsMissingOrBlank() {
        assertNull(
            LocationService.selectLocationLabel(
                locality = null,
                subLocality = "",
                subAdminArea = "   ",
                adminArea = null
            )
        )
    }
}
