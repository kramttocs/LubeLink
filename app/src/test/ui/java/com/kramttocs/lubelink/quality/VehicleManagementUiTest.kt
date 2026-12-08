package com.kramttocs.lubelink.quality

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kramttocs.lubelink.core.ConfiguredVehicleField
import com.kramttocs.lubelink.core.EditOutcome
import com.kramttocs.lubelink.core.StoredFormat
import com.kramttocs.lubelink.core.Vehicle
import com.kramttocs.lubelink.core.VehicleDeleteGateway
import com.kramttocs.lubelink.core.VehicleDeletePlan
import com.kramttocs.lubelink.core.VehicleCleanup
import com.kramttocs.lubelink.core.VehicleDraft
import com.kramttocs.lubelink.core.VehicleEditorGateway
import com.kramttocs.lubelink.core.VehicleExtraField
import com.kramttocs.lubelink.core.VehicleFuel
import com.kramttocs.lubelink.core.VehicleId
import com.kramttocs.lubelink.core.VehicleNotEditableException
import com.kramttocs.lubelink.core.VehicleWriteSnapshot
import com.kramttocs.lubelink.core.VehicleWriteUncertainException
import com.kramttocs.lubelink.ui.DeleteVehicleDialog
import com.kramttocs.lubelink.ui.LubeTheme
import com.kramttocs.lubelink.ui.VehicleDetailsDialog
import com.kramttocs.lubelink.ui.VehicleFormDialog
import com.kramttocs.lubelink.ui.WriteSafety
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The real vehicle Add, Edit and two-step Delete dialogs and the real write lock, with fake LubeLogger clients: what
 * each tap sends is checked at the fake, not only what the screen shows. Synthetic data; runs on the JVM and the
 * emulator.
 */
@RunWith(AndroidJUnit4::class)
class VehicleManagementUiTest {
    @get:Rule val compose = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val wagon = Vehicle(VehicleId(1), 2015, "Synthetic", "Wagon", "", useHours = false)
    private val loaderCar = Vehicle(VehicleId(5), 2020, "Synthetic", "Loader", "", useHours = true)
    private val configured = listOf(ConfiguredVehicleField("Asset Tag", true, false),
        ConfiguredVehicleField("Barn", true, true), ConfiguredVehicleField("Seats", false, false))
    private val loader = VehicleWriteSnapshot(VehicleId(5), 2020, "Synthetic", "Loader", "Asset Tag", "", isDiesel = true,
        isElectric = false, useHours = true, odometerOptional = true, tags = listOf("synthetic-farm"),
        extraFields = listOf(VehicleExtraField("Asset Tag", "DEMO-07", 0, false), VehicleExtraField("Barn", "North", 0, false),
            VehicleExtraField("Seats", "23", 1, false)), webOnly = "web")

    private class Fake(var snapshot: VehicleWriteSnapshot? = null) : VehicleEditorGateway, VehicleDeleteGateway {
        val added = CopyOnWriteArrayList<VehicleDraft>()
        val updated = CopyOnWriteArrayList<VehicleDraft>()
        val deleted = CopyOnWriteArrayList<VehicleId>()
        var failure: Exception? = null
        var notEditable: String? = null
        override suspend fun loadVehicleFields() = listOf(ConfiguredVehicleField("Asset Tag", true, false),
            ConfiguredVehicleField("Barn", true, true), ConfiguredVehicleField("Seats", false, false))
        override suspend fun addVehicle(draft: VehicleDraft, configured: List<ConfiguredVehicleField>): VehicleId {
            added += draft; failure?.let { throw it }; return VehicleId(9) }
        override suspend fun loadEditableVehicle(vehicle: Vehicle): VehicleWriteSnapshot {
            notEditable?.let { throw VehicleNotEditableException(it) }; return snapshot!! }
        override suspend fun updateVehicle(original: VehicleWriteSnapshot, draft: VehicleDraft): EditOutcome {
            updated += draft; failure?.let { throw it }; return EditOutcome.SAVED }
        override suspend fun prepareVehicleDelete(vehicle: Vehicle) = VehicleDeletePlan(vehicle, "signature", "TEST-001")
        override suspend fun deleteVehicle(plan: VehicleDeletePlan) { deleted += plan.vehicle.id; failure?.let { throw it } }
    }
    private val forgotten = CopyOnWriteArrayList<VehicleId>()
    private val forget = VehicleCleanup.of { id -> forgotten += id; true }

    @Before fun idle() {
        assertTrue("Run with no pending write", WriteSafety.unresolved(context) == null && WriteSafety.state is WriteSafety.State.Idle)
    }

    @After fun unlock() {
        compose.awaitCondition(10_000) { WriteSafety.state !is WriteSafety.State.Pending }
        compose.runOnIdle { if (WriteSafety.state !is WriteSafety.State.Idle) WriteSafety.acknowledge(context, checkedServer = true) }
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Idle }
        context.getSharedPreferences(StoredFormat.UNCONFIRMED_WRITE.fileName, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun type(label: String, text: String) =
        compose.onAllNodes(hasText(label) and hasSetTextAction()).onFirst().performScrollTo().performTextReplacement(text)
    /** Taps the control showing [text] (a dialog title with the same words is not one), scrolling to it inside the
     * form when it is there. */
    private fun tap(text: String) {
        val node = compose.onNode(hasText(text) and hasClickAction())
        runCatching { node.performScrollTo() }
        node.performClick()
    }

    private fun showForm(fake: Fake, editing: Vehicle?, dismissed: () -> Unit = {}) = compose.setContent {
        LubeTheme { VehicleFormDialog(editing, editing?.displayName, "https://lubelogger.invalid", "synthetic-editor",
            forget, onDismiss = dismissed, gateway = fake) }
    }

    @Test fun addingAPlateCarSendsOneAddAndClearsLocalSettingsForTheNewId() {
        val fake = Fake()
        showForm(fake, null)
        compose.awaitCondition(5_000) { runCatching { compose.onNodeWithText("Year").assertExists() }.isSuccess }
        type("Year", "2022"); type("Make", "Synthetic"); type("Model", "Hatch"); type("License plate", "TEST-ADD")
        tap("More details")
        type("Barn", "North") // Barn is required on Add: its label has no "(optional)"
        repeat(3) { runCatching { tap("Add vehicle") } }
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Success }
        assertEquals(1, fake.added.size)
        val sent = fake.added.single()
        assertEquals(listOf("2022", "Synthetic", "Hatch", "LicensePlate", "TEST-ADD"),
            listOf(sent.year, sent.make, sent.model, sent.identifier, sent.licensePlate))
        assertEquals(VehicleFuel.GASOLINE, sent.fuel)
        assertEquals(listOf(VehicleId(9)), forgotten.toList())
    }

    @Test fun addRefusesMissingValuesLocallyAndSendsNothing() {
        val fake = Fake()
        showForm(fake, null)
        compose.awaitCondition(5_000) { runCatching { compose.onNodeWithText("Year").assertExists() }.isSuccess }
        tap("Add vehicle")
        compose.onNodeWithText("Enter the year as a whole number.").assertExists()
        type("Year", "2022"); type("Make", "Synthetic"); type("Model", "Hatch")
        tap("Add vehicle")
        compose.onNodeWithText("Enter the license plate.").assertExists()
        type("License plate", "TEST-ADD")
        tap("Add vehicle")
        compose.onNodeWithText("Enter Barn.").assertExists()
        assertEquals(0, fake.added.size)
    }

    @Test fun aCustomIdentifierNeedsItsValue() {
        val fake = Fake()
        showForm(fake, null)
        compose.awaitCondition(5_000) { runCatching { compose.onNodeWithText("Asset Tag").assertExists() }.isSuccess }
        type("Year", "2020"); type("Make", "Synthetic"); type("Model", "Loader")
        tap("Asset Tag")
        tap("Add vehicle")
        compose.onNodeWithText("Enter Asset Tag.").assertExists()
        assertEquals(0, fake.added.size)
    }

    @Test fun editShowsReadOnlyFieldsAndSendsOnlyTheChange() {
        val fake = Fake(loader)
        showForm(fake, loaderCar)
        compose.awaitCondition(5_000) { runCatching { compose.onNodeWithText("Identified by").assertExists() }.isSuccess }
        assertTrue("the identifier, read-only", compose.onAllNodes(hasText("Asset Tag")).fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithText("Diesel").assertExists()    // fuel, read-only
        compose.onAllNodes(hasText("Fuel") and hasSetTextAction()).fetchSemanticsNodes().let { assertEquals(0, it.size) }
        tap("More details")
        compose.onNodeWithText("Seats").assertExists()     // a Number field: shown, not editable
        assertEquals(0, compose.onAllNodes(hasText("Seats") and hasSetTextAction()).fetchSemanticsNodes().size)
        type("Model", "Loader II")
        tap("Save")
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Success }
        assertEquals(listOf(VehicleDraft.of(loader).copy(model = "Loader II")), fake.updated.toList())
    }

    @Test fun anEditWithNoChangeSendsNothing() {
        val fake = Fake(loader)
        showForm(fake, loaderCar)
        compose.awaitCondition(5_000) { runCatching { compose.onNode(hasText("Save") and hasClickAction()).assertIsEnabled() }.isSuccess }
        tap("Save")
        compose.onNodeWithText("No changes to save.").assertExists()
        assertEquals(0, fake.updated.size)
    }

    @Test fun aVehicleLubeLinkCannotEditPointsToLubeLogger() {
        val fake = Fake(loader).apply { notEditable = "A tag on this vehicle contains a space. Edit this vehicle in LubeLogger." }
        showForm(fake, loaderCar)
        compose.awaitCondition(5_000) { runCatching { compose.onNode(hasText("Open in LubeLogger") and hasClickAction()).assertExists() }.isSuccess }
        compose.onNode(hasText("Save") and hasClickAction()).assertIsNotEnabled()
    }

    @Test fun aLostReplyIsUncertainAndLocksFurtherWrites() {
        val fake = Fake(loader).apply { failure = VehicleWriteUncertainException("LubeLink didn't get LubeLogger's confirmation.", VehicleId(5)) }
        showForm(fake, loaderCar)
        compose.awaitCondition(5_000) { runCatching { compose.onNode(hasText("Save") and hasClickAction()).assertIsEnabled() }.isSuccess }
        type("Model", "Loader II")
        tap("Save")
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Uncertain }
        assertTrue("the lock stays", WriteSafety.unresolved(context) != null)
        tap("Save")
        compose.onNodeWithText("Resolve the previous change before saving.").assertExists()
        assertEquals(1, fake.updated.size)
        assertEquals("nothing is cleared for an unconfirmed write", 0, forgotten.size)
    }

    @Test fun aRestoredEditKeepsItsValuesAndStaysAnEdit() {
        val fake = Fake(loader)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { LubeTheme { VehicleFormDialog(loaderCar, loaderCar.displayName, "https://lubelogger.invalid",
            "synthetic-editor", forget, onDismiss = {}, gateway = fake) } }
        compose.awaitCondition(5_000) { runCatching { compose.onNode(hasText("Save") and hasClickAction()).assertIsEnabled() }.isSuccess }
        type("Model", "Loader II")
        restoration.emulateSavedInstanceStateRestore()
        compose.awaitCondition(5_000) { runCatching { compose.onNode(hasText("Save") and hasClickAction()).assertIsEnabled() }.isSuccess }
        compose.onNodeWithText("Edit vehicle").assertExists()
        compose.onNodeWithText("Loader II").assertExists()
        tap("Save")
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Success }
        assertEquals(listOf(VehicleDraft.of(loader).copy(model = "Loader II")), fake.updated.toList())
    }

    @Test fun aRestoredEditOverAVehicleChangedInLubeLoggerSavesNothing() {
        val fake = Fake(loader)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { LubeTheme { VehicleFormDialog(loaderCar, loaderCar.displayName, "https://lubelogger.invalid",
            "synthetic-editor", forget, onDismiss = {}, gateway = fake) } }
        compose.awaitCondition(5_000) { runCatching { compose.onNode(hasText("Save") and hasClickAction()).assertIsEnabled() }.isSuccess }
        type("Model", "Loader II")
        fake.snapshot = loader.copy(tags = listOf("synthetic-farm", "synthetic-new"))
        restoration.emulateSavedInstanceStateRestore()
        compose.awaitCondition(5_000) {
            runCatching { compose.onNodeWithText("changed in LubeLogger since you opened it", substring = true).assertExists() }.isSuccess }
        compose.onNode(hasText("Save") and hasClickAction()).assertIsNotEnabled()
        assertEquals(0, fake.updated.size)
    }

    private fun showDelete(fake: Fake, dismissed: () -> Unit = {}, clock: () -> Long = { System.nanoTime() }) =
        compose.setContent {
            LubeTheme { DeleteVehicleDialog(wagon, "Family car", "https://lubelogger.invalid", "synthetic-manager", forget,
                onDismiss = dismissed, gateway = fake, clock = clock) }
        }

    @Test fun deleteTakesTwoStepsAndCancelAtEitherSendsNothing() {
        val fake = Fake()
        var dismissed = 0
        showDelete(fake, dismissed = { dismissed++ })
        compose.awaitCondition(5_000) { runCatching { compose.onNode(hasText("Delete vehicle") and hasClickAction()).assertIsEnabled() }.isSuccess }
        compose.onNodeWithText("Delete vehicle?").assertExists()
        compose.onNodeWithText("Family car").assertExists()
        compose.onNodeWithText("2015 Synthetic Wagon").assertExists()
        compose.onNodeWithText("TEST-001").assertExists()
        compose.onNodeWithText("Deleting this vehicle removes all its records from LubeLogger. This cannot be undone.").assertExists()
        tap("Cancel")
        assertEquals(1, dismissed)
        tap("Delete vehicle")
        compose.onNodeWithText("Delete permanently?").assertExists()
        compose.onNodeWithText("Family car").assertExists()
        assertEquals("the first step sends nothing", 0, fake.deleted.size)
        tap("Cancel")
        assertEquals(2, dismissed)
        assertEquals(0, fake.deleted.size)
    }

    @Test fun onlyTheSecondStepDeletesOnceAndClearsThatVehiclesSettings() {
        val fake = Fake()
        showDelete(fake)
        compose.awaitCondition(5_000) { runCatching { compose.onNode(hasText("Delete vehicle") and hasClickAction()).assertIsEnabled() }.isSuccess }
        tap("Delete vehicle")
        Thread.sleep(com.kramttocs.lubelink.ui.FINAL_STEP_ARM_MS + 100)
        repeat(3) { runCatching { tap("Delete permanently") } }
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Success }
        assertEquals(listOf(wagon.id), fake.deleted.toList())
        assertEquals(listOf(wagon.id), forgotten.toList())
    }

    @Test fun aDoubleTapOnDeleteVehicleNeverReachesTheSecondStep() {
        val fake = Fake()
        // The dialog's clock, moved by the test: the gap between the taps is the one a double tap has (150 ms), however
        // long the device takes to settle between them (on the emulator, more than 700 ms: CI run 46546170598).
        var now = 0L
        showDelete(fake, clock = { now })
        compose.awaitCondition(5_000) { runCatching { compose.onNode(hasText("Delete vehicle") and hasClickAction()).assertIsEnabled() }.isSuccess }
        compose.onNode(hasText("Delete vehicle") and hasClickAction()).performClick()
        now += 150_000_000L
        // The second tap of the double tap lands where the button is: now "Delete permanently".
        compose.onNode(hasText("Delete permanently") and hasClickAction()).performClick()
        compose.waitForIdle()
        assertEquals("a double tap deleted", 0, fake.deleted.size)
        assertTrue(WriteSafety.state is WriteSafety.State.Idle)
        now += (com.kramttocs.lubelink.ui.FINAL_STEP_ARM_MS + 100) * 1_000_000
        tap("Delete permanently")
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Success }
        assertEquals(listOf(wagon.id), fake.deleted.toList())
    }

    private fun fillPlateCar() {
        compose.awaitCondition(5_000) { runCatching { compose.onNodeWithText("Year").assertExists() }.isSuccess }
        type("Year", "2022"); type("Make", "Synthetic"); type("Model", "Hatch"); type("License plate", "TEST-ADD")
        tap("More details"); type("Barn", "North")
    }

    @Test fun anAddWhoseOutcomeIsUnknownIsNeverSentAgainFromTheSameForm() {
        val fake = Fake().apply { failure = VehicleWriteUncertainException("LubeLink didn't get LubeLogger's confirmation.") }
        showForm(fake, null)
        fillPlateCar()
        tap("Add vehicle")
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Uncertain }
        compose.runOnIdle { WriteSafety.acknowledge(context, checkedServer = true) } // the user checked and unlocked
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Idle }
        compose.onNode(hasText("Add vehicle") and hasClickAction()).assertIsNotEnabled()
        compose.onNodeWithText("LubeLink can't tell whether this vehicle was added", substring = true).assertExists()
        runCatching { tap("Add vehicle") }
        assertEquals("one add from this form", 1, fake.added.size)
    }

    @Test fun anAddLubeLoggerRefusedCanBeCorrectedAndSentAgain() {
        val fake = Fake().apply { failure = com.kramttocs.lubelink.core.VehicleRefusedException("LubeLogger didn't accept these details.", 400) }
        showForm(fake, null)
        fillPlateCar()
        tap("Add vehicle")
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Failed }
        compose.runOnIdle { WriteSafety.acknowledge(context, checkedServer = false) }
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Idle }
        fake.failure = null
        compose.awaitCondition(5_000) { runCatching { compose.onNode(hasText("Add vehicle") and hasClickAction()).assertIsEnabled() }.isSuccess }
        tap("Add vehicle")
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Success }
        assertEquals(2, fake.added.size)
    }

    @Test fun aLongStoredValueIsSentWholeWhenItIsCorrected() {
        val long = "North shed by the old orchard gate, second bay from the left, behind the hay wagon and the spare tire rack"
        assertTrue(long.length > 100)
        val fake = Fake(loader.copy(extraFields = loader.extraFields.map { if (it.name == "Barn") it.copy(value = long) else it },
            tags = listOf("synthetic-farm") + (1..60).map { "synthetic-tag-$it" }))
        showForm(fake, loaderCar)
        compose.awaitCondition(5_000) { runCatching { compose.onNode(hasText("Save") and hasClickAction()).assertIsEnabled() }.isSuccess }
        tap("More details")
        type(long, "$long.")
        tap("Save")
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Success }
        val sent = fake.updated.single()
        assertEquals("$long.", sent.fieldValues["Barn"])
        assertEquals("every stored tag kept", 61, sent.tags.split(' ').size)
    }

    @Test fun theDetailsDialogOffersEditAndDeleteOnlyWithTheirKeys() {
        var edits = 0
        var deletes = 0
        var withKeys by androidx.compose.runtime.mutableStateOf(true)
        compose.setContent { LubeTheme { VehicleDetailsDialog(wagon, "2015 Synthetic Wagon",
            onEdit = if (withKeys) ({ edits++ }) else null, onDelete = if (withKeys) ({ deletes++ }) else null) {} } }
        tap("Edit vehicle")
        tap("Delete vehicle")
        assertEquals(1 to 1, edits to deletes)
        withKeys = false
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(hasText("Edit vehicle")).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodes(hasText("Delete vehicle")).fetchSemanticsNodes().size)
    }
}
