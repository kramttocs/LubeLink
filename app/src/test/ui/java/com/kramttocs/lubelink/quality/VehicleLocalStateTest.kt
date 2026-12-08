package com.kramttocs.lubelink.quality

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kramttocs.lubelink.core.NotificationRules
import com.kramttocs.lubelink.core.RecordWriteIntent
import com.kramttocs.lubelink.core.ReminderAlertChanges
import com.kramttocs.lubelink.core.ReminderId
import com.kramttocs.lubelink.core.ReminderNotificationSettings
import com.kramttocs.lubelink.core.SecureConfig
import com.kramttocs.lubelink.core.StoredFormat
import com.kramttocs.lubelink.core.StoredFormats
import com.kramttocs.lubelink.core.VehicleId
import com.kramttocs.lubelink.core.WriteAction
import com.kramttocs.lubelink.core.WriteMarkerKeys
import com.kramttocs.lubelink.ui.WriteSafety
import com.kramttocs.lubelink.ui.WriteSafetyHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What this device keeps per vehicle ID is cleared for that ID only, and on disk, when LubeLogger confirms a vehicle
 * deleted or gives a new vehicle an ID (it reuses IDs after a restart). And a write lock left by a vehicle write is
 * worded for a vehicle after a restart, while one this build cannot name is worded for any change. Synthetic values;
 * runs on the JVM and the emulator.
 */
@RunWith(AndroidJUnit4::class)
class VehicleLocalStateTest {
    @get:Rule val compose = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val marker get() = context.getSharedPreferences(StoredFormat.UNCONFIRMED_WRITE.fileName, Context.MODE_PRIVATE)

    @Before fun fresh() {
        StoredFormats.forgetCheckedForTest()
        listOf(StoredFormat.SETTINGS, StoredFormat.REMINDER_ALERTS, StoredFormat.UNCONFIRMED_WRITE)
            .forEach { context.getSharedPreferences(it.fileName, Context.MODE_PRIVATE).edit().clear().commit() }
    }

    @After fun cleanUp() = fresh()

    @Test fun forgettingAVehicleClearsOnlyThatVehiclesSettingsAndAlerts() {
        val config = SecureConfig(context).apply { baseUrl = "https://lubelogger.example.invalid" }
        val alerts = ReminderNotificationSettings(context)
        val scope = "synthetic-scope"
        val gone = VehicleId(4)
        val kept = VehicleId(40) // its alert keys start with "v40_r", which "v4_r" must not match
        for (id in listOf(gone, kept)) {
            config.saveNickname(id, "Synthetic nickname $id")
            config.setVehicleHidden(id, true)
            alerts.setVehicleEnabled(scope, id, false)
            alerts.recordRank(scope, NotificationRules.eventKey(id, ReminderId(1)), 2)
            alerts.recordRank(scope, NotificationRules.eventKey(id, ReminderId(12)), 1)
        }
        alerts.recordRank("other-scope", NotificationRules.eventKey(gone, ReminderId(1)), 2)
        config.lastVehicleId = gone
        config.favoriteVehicleId = kept
        val changesBefore = ReminderAlertChanges.count

        assertTrue(config.forgetVehicle(gone))
        assertTrue(alerts.forgetVehicle(scope, gone))

        assertEquals("", config.nicknameFor(gone))
        assertFalse(config.isVehicleHidden(gone))
        assertNull(config.lastVehicleId)
        assertTrue("an alert switch set off reads on again", alerts.vehicleEnabled(scope, gone, hiddenByDefault = false))
        assertNull(alerts.previousRank(scope, NotificationRules.eventKey(gone, ReminderId(1))))
        assertNull(alerts.previousRank(scope, NotificationRules.eventKey(gone, ReminderId(12))))
        assertTrue("a running reminder check sees the change", ReminderAlertChanges.count >= changesBefore + 2)
        // Everything else stays.
        assertEquals("Synthetic nickname $kept", config.nicknameFor(kept))
        assertTrue(config.isVehicleHidden(kept))
        assertEquals(kept, config.favoriteVehicleId)
        assertFalse(alerts.vehicleEnabled(scope, kept, hiddenByDefault = false))
        assertEquals(2, alerts.previousRank(scope, NotificationRules.eventKey(kept, ReminderId(1))))
        assertEquals(1, alerts.previousRank(scope, NotificationRules.eventKey(kept, ReminderId(12))))
        assertEquals("another account's alerts are its own", 2,
            alerts.previousRank("other-scope", NotificationRules.eventKey(gone, ReminderId(1))))
        // Forgetting again changes nothing and still succeeds.
        assertTrue(config.forgetVehicle(gone) && alerts.forgetVehicle(scope, gone))
        assertEquals(kept, config.favoriteVehicleId)
    }

    private fun restoredLock(intentCode: String?) {
        marker.edit().putInt(StoredFormats.VERSION_KEY, StoredFormat.UNCONFIRMED_WRITE.version)
            .putString(WriteMarkerKeys.ACTIVE, "Delete Synthetic Wagon")
            .apply { if (intentCode != null) putString(WriteMarkerKeys.INTENT, intentCode) }.commit()
        compose.setContent { WriteSafetyHost(context) { _, _ -> } }
    }

    @Test fun aRestoredVehicleDeleteLockIsWordedForTheVehicleAndKept() {
        restoredLock(RecordWriteIntent.vehicle(WriteAction.DELETE, VehicleId(7)).persistedCode())
        compose.onNodeWithText("Verify vehicle before continuing").assertExists()
        compose.onNodeWithText("Check this vehicle in the LubeLogger web interface", substring = true).assertExists()
        compose.onNodeWithText("I checked LubeLogger and reconciled this deletion").assertExists()
        assertEquals("Delete Synthetic Wagon", WriteSafety.unresolved(context))
    }

    private fun unnamedLockIsWordedForAnyChange(code: String?) {
        restoredLock(code)
        compose.onNodeWithText("Check LubeLogger before continuing").assertExists()
        compose.onNodeWithText("Check the LubeLogger web interface before retrying", substring = true).assertExists()
        assertEquals("the lock is kept for $code", "Delete Synthetic Wagon", WriteSafety.unresolved(context))
    }

    @Test fun aLockWithAnUnknownKindIsWordedForAnyChangeAndKept() = unnamedLockIsWordedForAnyChange("ADD:BOAT")
    @Test fun aLockWithADamagedVehicleCodeIsWordedForAnyChangeAndKept() = unnamedLockIsWordedForAnyChange("DELETE:VEHICLE:x")
    @Test fun aLockWithNoCodeIsWordedForAnyChangeAndKept() = unnamedLockIsWordedForAnyChange(null)
}
