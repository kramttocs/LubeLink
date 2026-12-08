package com.kramttocs.lubelink.quality

import android.content.Context
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kramttocs.lubelink.core.NotificationRules
import com.kramttocs.lubelink.core.ReminderId
import com.kramttocs.lubelink.core.ReminderNotificationSettings
import com.kramttocs.lubelink.core.SecureConfig
import com.kramttocs.lubelink.core.StoredFormat
import com.kramttocs.lubelink.core.VehicleId
import com.kramttocs.lubelink.ui.LubeLinkApp
import com.kramttocs.lubelink.ui.LubeTheme
import com.kramttocs.lubelink.ui.VehicleFormState
import com.kramttocs.lubelink.ui.WriteSafety
import com.kramttocs.lubelink.ui.rememberVehicleForm
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The vehicle form's session at app level: a restored Edit stays an Edit, an Edit whose vehicle is gone closes and
 * never becomes an Add, and a confirmed delete through the whole app clears this device's settings for that vehicle
 * only (the app's own cleanup, not a fake). Synthetic server; runs on the JVM and the emulator.
 */
@RunWith(AndroidJUnit4::class)
class VehicleAppStateUiTest {
    @get:Rule val compose = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val settings = SecureConfig(context)
    @Volatile private var kubotaListed = true
    private val kubota = VehicleId(4)
    private val server: ScreenshotServer = ScreenshotServer(override = { path ->
        // Gone when a test says so, or once this stand-in has had a DELETE (LubeLogger then no longer lists it).
        if (path.substringBefore('?') == "/api/vehicles" && (!kubotaListed || server.deletes.get() > 0))
            JSONArray(ScreenshotGarage.answer(path)).let { all ->
                JSONArray().also { kept -> for (i in 0 until all.length()) all.getJSONObject(i).takeIf { it.getInt("id") != 4 }?.let(kept::put) }
            }.toString()
        else null
    })

    @After fun cleanUp() {
        compose.awaitCondition(10_000) { WriteSafety.state !is WriteSafety.State.Pending }
        compose.runOnIdle { if (WriteSafety.state !is WriteSafety.State.Idle) WriteSafety.acknowledge(context, checkedServer = true) }
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Idle }
        context.getSharedPreferences(StoredFormat.UNCONFIRMED_WRITE.fileName, Context.MODE_PRIVATE).edit().clear().commit()
        settings.disconnect()
        server.close()
    }

    private fun connect() {
        ScreenshotGarage.startFresh(context)
        settings.baseUrl = server.baseUrl
        settings.saveApiKey(ScreenshotGarage.EDITOR_KEY)
        settings.saveManagerKey(ScreenshotGarage.MANAGER_KEY)
    }
    private fun shows(text: String, substring: Boolean = false) =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(text: String) = compose.awaitCondition(20_000) { shows(text) }
    private fun tap(text: String) { waitFor(text); compose.onAllNodes(hasText(text)).onFirst().performClick(); compose.waitForIdle() }
    private fun tapButton(text: String) {
        waitFor(text)
        compose.onAllNodes(hasText(text) and hasClickAction()).onFirst().performClick()
        compose.waitForIdle()
    }
    private fun openKubotaDetails(name: String = "2012 Kubota L3301") {
        tap(name); waitFor("Add record")
        compose.awaitCondition(20_000) { compose.onAllNodes(hasContentDescription("Vehicle details")).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(hasContentDescription("Vehicle details")).onFirst().performClick()
        compose.waitForIdle()
    }

    @Test fun theFormStateKeepsAnEditAsAnEditAndRejectsAClosedSession() {
        var form: VehicleFormState? = null
        val restoration = StateRestorationTester(compose)
        restoration.setContent { form = rememberVehicleForm() }
        compose.runOnIdle { form!!.beginEdit(kubota) }
        val opened = form!!.session
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertTrue(form!!.isOpen)
            assertEquals("restored as an Edit of the same vehicle", kubota, form!!.editId)
            assertEquals(opened, form!!.session)
            form!!.beginAdd()
            assertNull("a new Add is not an Edit", form!!.editId)
            assertFalse("a callback from the earlier form is rejected", form!!.closeIfCurrent(opened))
            assertTrue(form!!.isOpen)
            assertTrue(form!!.closeIfCurrent(form!!.session))
            assertFalse(form!!.isOpen)
        }
    }

    @Test fun aRestoredEditWhoseVehicleIsGoneClosesAndNeverBecomesAnAdd() {
        connect()
        val restoration = StateRestorationTester(compose)
        restoration.setContent { LubeTheme { Surface(Modifier.fillMaxSize()) { LubeLinkApp(settings) } } }
        openKubotaDetails()
        tap("Edit vehicle")
        waitFor("Identified by")
        assertTrue(shows("Edit vehicle"))
        kubotaListed = false
        restoration.emulateSavedInstanceStateRestore()
        waitFor("2019 Honda CR-V")
        compose.awaitCondition(20_000) { !shows("Identified by") }
        compose.waitForIdle()
        assertFalse("no Add form appeared", shows("Add vehicle"))
        assertFalse(shows("Identified by"))
    }

    @Test fun aRestoredEditWhoseVehicleIsStillThereStaysAnEdit() {
        connect()
        val restoration = StateRestorationTester(compose)
        restoration.setContent { LubeTheme { Surface(Modifier.fillMaxSize()) { LubeLinkApp(settings) } } }
        openKubotaDetails()
        tap("Edit vehicle")
        waitFor("Identified by")
        restoration.emulateSavedInstanceStateRestore()
        waitFor("Identified by")
        assertTrue(shows("Edit vehicle"))
        assertFalse(shows("Add vehicle"))
    }

    @Test fun aConfirmedDeleteThroughTheAppClearsThatVehiclesSettingsOnly() {
        connect()
        settings.saveNickname(kubota, "Farm tractor")
        settings.saveNickname(VehicleId(1), "Family car")
        settings.lastVehicleId = kubota
        settings.favoriteVehicleId = VehicleId(1)
        val alerts = ReminderNotificationSettings(context)
        val scope = alerts.accountScope(settings)!!
        alerts.recordRank(scope, NotificationRules.eventKey(kubota, ReminderId(7)), 2)
        alerts.recordRank(scope, NotificationRules.eventKey(VehicleId(1), ReminderId(7)), 2)
        compose.setContent { LubeTheme { Surface(Modifier.fillMaxSize()) { LubeLinkApp(settings) } } }
        openKubotaDetails("Farm tractor")
        tap("Delete vehicle")
        compose.awaitCondition(20_000) {
            runCatching { compose.onNode(hasText("Delete vehicle") and hasClickAction()).assertIsEnabled() }.isSuccess }
        tapButton("Delete vehicle")
        waitFor("Delete permanently?")
        Thread.sleep(com.kramttocs.lubelink.ui.FINAL_STEP_ARM_MS + 100)
        tapButton("Delete permanently")
        compose.awaitCondition(20_000) { WriteSafety.state is WriteSafety.State.Idle && server.deletes.get() == 1 && !shows("Farm tractor") }
        waitFor("2019 Honda CR-V")
        assertEquals(1, server.deletes.get())
        assertEquals("", settings.nicknameFor(kubota))
        assertNull(settings.lastVehicleId)
        assertNull(alerts.previousRank(scope, NotificationRules.eventKey(kubota, ReminderId(7))))
        assertEquals("Family car", settings.nicknameFor(VehicleId(1)))
        assertEquals(VehicleId(1), settings.favoriteVehicleId)
        assertEquals(2, alerts.previousRank(scope, NotificationRules.eventKey(VehicleId(1), ReminderId(7))))
    }
}
