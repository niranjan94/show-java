package com.njlabs.showjava.inspection

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.CAMERA
import android.Manifest.permission.INTERNET
import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.RECORD_AUDIO
import android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CurrentPermissionsTest {
    @Test
    fun pairsRequestedRuntimeFactsWithGrantsAndSeparatesLocationScope() {
        val facts = listOf(
            request(ACCESS_COARSE_LOCATION), request(ACCESS_FINE_LOCATION), request(ACCESS_BACKGROUND_LOCATION),
            request(CAMERA), request(CAMERA), request(INTERNET, FactBadge.INSTALL_TIME),
            request(RECORD_AUDIO).copy(title = "Declared permission"),
        )
        val names = arrayOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION, ACCESS_BACKGROUND_LOCATION, RECORD_AUDIO)
        val grants = permissionGrants("test.fixture", facts, names, intArrayOf(REQUESTED_PERMISSION_GRANTED, 0, 0, 0))

        assertEquals(mapOf(
            ACCESS_COARSE_LOCATION to PermissionGrant.GRANTED,
            ACCESS_FINE_LOCATION to PermissionGrant.NOT_GRANTED,
            ACCESS_BACKGROUND_LOCATION to PermissionGrant.NOT_GRANTED,
            CAMERA to PermissionGrant.NOT_REQUESTED,
        ), grants.requested)
        assertEquals(LocationGrants(ForegroundLocationGrant.APPROXIMATE, PermissionGrant.NOT_GRANTED), grants.location)

        val all = IntArray(names.size) { REQUESTED_PERMISSION_GRANTED }
        assertEquals(LocationGrants(ForegroundLocationGrant.PRECISE, PermissionGrant.GRANTED),
            permissionGrants("test.fixture", facts, names, all).location)
    }

    @Test
    fun reportsMissingFlagsAsUnknownAndShowsSystemAddedLocationScope() {
        val facts = listOf(request(ACCESS_COARSE_LOCATION).copy(badge = null))
        val names = arrayOf(ACCESS_COARSE_LOCATION, ACCESS_BACKGROUND_LOCATION)
        val unknown = permissionGrants("test.fixture", facts, names, null)
        assertEquals(PermissionGrant.UNKNOWN, unknown.requested.getValue(ACCESS_COARSE_LOCATION))
        assertEquals(LocationGrants(ForegroundLocationGrant.UNKNOWN, PermissionGrant.UNKNOWN), unknown.location)

        val granted = permissionGrants("test.fixture", facts, names, IntArray(2) { REQUESTED_PERMISSION_GRANTED })
        assertEquals(setOf(ACCESS_COARSE_LOCATION), granted.requested.keys)
        assertEquals(LocationGrants(ForegroundLocationGrant.APPROXIMATE, PermissionGrant.GRANTED), granted.location)
        assertNull(permissionGrants("test.fixture", listOf(request(CAMERA)), names, null).location)
    }

    @Test
    fun usesCurrentProtectionLevelsAndLeavesRedactedPermissionGrantsUnknown() {
        val custom = "test.fixture.AKIA0000000000000000"
        val redacted = redactInspectionText(custom)
        val facts = listOf(request(POST_NOTIFICATIONS).copy(badge = null), request(redacted), request(CAMERA))
        val grants = permissionGrants("test.fixture", facts, arrayOf(POST_NOTIFICATIONS, custom),
            IntArray(2) { REQUESTED_PERMISSION_GRANTED }) { name ->
            when (name) {
                POST_NOTIFICATIONS -> true
                CAMERA -> false
                else -> error("Unexpected permission lookup: $name")
            }
        }

        assertEquals(mapOf(POST_NOTIFICATIONS to PermissionGrant.GRANTED, redacted to PermissionGrant.UNKNOWN), grants.requested)
    }

    private fun request(name: String, badge: FactBadge = FactBadge.RUNTIME) =
        InspectionFact(name, InspectionArea.PERMISSIONS, "Requested permission", name, kind = FactKind.PERMISSION, badge = badge)
}
