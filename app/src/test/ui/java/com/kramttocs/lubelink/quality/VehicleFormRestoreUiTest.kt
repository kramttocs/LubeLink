package com.kramttocs.lubelink.quality

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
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
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kramttocs.lubelink.core.ConfiguredVehicleField
import com.kramttocs.lubelink.core.EditOutcome
import com.kramttocs.lubelink.core.StoredFormat
import com.kramttocs.lubelink.core.Vehicle
import com.kramttocs.lubelink.core.VehicleCleanup
import com.kramttocs.lubelink.core.VehicleDraft
import com.kramttocs.lubelink.core.VehicleEditorGateway
import com.kramttocs.lubelink.core.VehicleExtraField
import com.kramttocs.lubelink.core.VehicleId
import com.kramttocs.lubelink.core.VehicleWriteSnapshot
import com.kramttocs.lubelink.ui.FormTextSaver
import com.kramttocs.lubelink.ui.LinkOpener
import com.kramttocs.lubelink.ui.LocalLinkOpener
import com.kramttocs.lubelink.ui.LubeTheme
import com.kramttocs.lubelink.ui.VehicleDraftSaving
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
 * The vehicle form across a restore (Android closing the app with the form open) and its links: the restored baseline, the saved state's size, values typed into fields LubeLogger no longer offers, the year, a
 * custom field named like the plate identifier, and a link no app can open. Real dialog and write lock, fake client,
 * synthetic data; runs on the JVM and the emulator.
 */
@RunWith(AndroidJUnit4::class)
class VehicleFormRestoreUiTest {
    @get:Rule val compose = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val loaderCar = Vehicle(VehicleId(5), 2020, "Synthetic", "Loader", "", useHours = true)
    private val loader = VehicleWriteSnapshot(VehicleId(5), 2020, "Synthetic", "Loader", "Asset Tag", "", isDiesel = true,
        isElectric = false, useHours = true, odometerOptional = true, tags = listOf("synthetic-farm"),
        extraFields = listOf(VehicleExtraField("Asset Tag", "DEMO-07", 0, false), VehicleExtraField("Barn", "North", 0, false),
            VehicleExtraField("Seats", "23", 1, false)), webOnly = "web")

    private class Fake(var snapshot: VehicleWriteSnapshot? = null) : VehicleEditorGateway {
        val added = CopyOnWriteArrayList<VehicleDraft>()
        val updated = CopyOnWriteArrayList<VehicleDraft>()
        var fields = listOf(ConfiguredVehicleField("Asset Tag", true, false), ConfiguredVehicleField("Barn", true, false),
            ConfiguredVehicleField("Seats", false, false))
        override suspend fun loadVehicleFields() = fields
        override suspend fun addVehicle(draft: VehicleDraft, configured: List<ConfiguredVehicleField>): VehicleId {
            added += draft; return VehicleId(9) }
        override suspend fun loadEditableVehicle(vehicle: Vehicle): VehicleWriteSnapshot = snapshot!!
        override suspend fun updateVehicle(original: VehicleWriteSnapshot, draft: VehicleDraft): EditOutcome {
            updated += draft; return EditOutcome.SAVED }
    }
    private val forget = VehicleCleanup.of { true }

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
    private fun tap(text: String) {
        val node = compose.onNode(hasText(text) and hasClickAction())
        runCatching { node.performScrollTo() }
        node.performClick()
    }
    private fun shows(text: String, substring: Boolean = true) =
        compose.awaitCondition(5_000) { runCatching { compose.onNodeWithText(text, substring = substring).assertExists() }.isSuccess }
    private fun saveEnabled() =
        compose.awaitCondition(5_000) { runCatching { compose.onNode(hasText("Save") and hasClickAction()).assertIsEnabled() }.isSuccess }
    private fun editIn(restoration: StateRestorationTester, fake: Fake) = restoration.setContent {
        LubeTheme { VehicleFormDialog(loaderCar, loaderCar.displayName, "https://lubelogger.invalid", "synthetic-editor",
            forget, onDismiss = {}, gateway = fake) }
    }
    private fun addIn(restoration: StateRestorationTester, fake: Fake) = restoration.setContent {
        LubeTheme { VehicleFormDialog(null, null, "https://lubelogger.invalid", "synthetic-editor", forget, onDismiss = {}, gateway = fake) }
    }

    // An earlier baseline was the snapshot's display string, the same for these two.
    @Test fun aRestoredEditOverAVehicleWhoseOldBaselineTextMatchedSavesNothing() {
        val before = loader.copy(make = "A, model=B", model = "C")
        val fake = Fake(before)
        val restoration = StateRestorationTester(compose)
        editIn(restoration, fake)
        saveEnabled()
        type("License plate (optional)", "TEST-PLT")
        fake.snapshot = before.copy(make = "A", model = "B, model=C")
        restoration.emulateSavedInstanceStateRestore()
        shows("changed in LubeLogger since you opened it")
        compose.onNode(hasText("Save") and hasClickAction()).assertIsNotEnabled()
        assertEquals(0, fake.updated.size)
    }

    // The form's saved state stays small, whatever is typed, and says what it did not keep.
    @Test fun theEditFormsSavedStateStaysSmallWhateverIsTyped() {
        val fake = Fake(loader)
        val registry = SaveableStateRegistry(null) { true }
        val huge = "M".repeat(200_000)
        compose.setContent {
            CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                LubeTheme { VehicleFormDialog(loaderCar, loaderCar.displayName, "https://lubelogger.invalid",
                    "synthetic-editor", forget, onDismiss = {}, gateway = fake) }
            }
        }
        saveEnabled()
        type("Model", huge)
        tap("More details")
        type("Barn (optional)", "B".repeat(150_000))
        val saved = compose.runOnIdle { registry.performSave() }
        fun chars(value: Any?): Int = when (value) {
            is String -> value.length
            is Iterable<*> -> value.sumOf { chars(it) }
            is Array<*> -> value.sumOf { chars(it) }
            is androidx.compose.runtime.MutableState<*> -> chars(value.value)
            else -> 0
        }
        val total = saved.values.sumOf { chars(it) }
        assertTrue("saved state holds $total characters", total < 20_000)
    }

    @Test fun aRestoredEditSaysWhichTypedValueWasTooLongToKeep() {
        val huge = "M".repeat(200_000)
        val restoration = StateRestorationTester(compose)
        editIn(restoration, Fake(loader))
        saveEnabled()
        type("Model", huge)
        restoration.emulateSavedInstanceStateRestore()
        shows("Your changes to Model were too long to keep, so it shows the value in LubeLogger")
        compose.onNodeWithText("Loader", substring = false).assertExists()
        // Android may close the app again before the note is read: it is still there.
        restoration.emulateSavedInstanceStateRestore()
        saveEnabled()
        shows("Your changes to Model were too long to keep, so it shows the value in LubeLogger")
    }

    // Over the whole budget, values unchanged from LubeLogger are given up first: an edit is kept when that is enough.
    @Test fun overTheDraftBudgetUnchangedValuesGoFirst() {
        val stored = VehicleDraft.of(loader).copy(fieldValues = (1..18).associate { "F$it" to "S".repeat(900) })
        val edited = stored.copy(fieldValues = stored.fieldValues + ("F1" to "E".repeat(950)))
        val saved = VehicleDraftSaving.save(edited, stored)
        assertTrue("saved ${saved.sumOf { it.length }} characters", saved.sumOf { it.length } < VehicleDraftSaving.DRAFT_KEPT_MAX + 1_000)
        val restored = VehicleDraftSaving.saver { stored }.restore(saved)!!
        val (resolved, lost) = VehicleDraftSaving.resolve(restored, stored)
        assertEquals(emptyList<String>(), lost)
        assertEquals("E".repeat(950), resolved.fieldValues["F1"])
        assertEquals(edited, resolved)
    }

    // The whole saved form stays bounded, names and markers included: an unusually large field setup (very long names,
    // very many fields) is not kept at all, and the form reopens from LubeLogger with the not-kept note.
    @Test fun theWholeSavedFormStaysBoundedWhateverTheFieldSetup() {
        val longName = "N".repeat(300_000)
        val stored = VehicleDraft.of(loader).copy(identifier = longName, fieldValues = mapOf(longName to "DEMO-07"))
        val saved = VehicleDraftSaving.save(stored.copy(model = "Loader II"), stored)
        assertTrue("saved ${saved.sumOf { it.length }} characters", saved.sumOf { it.length } <= VehicleDraftSaving.SAVED_MAX)
        val (resolved, lost) = VehicleDraftSaving.resolve(VehicleDraftSaving.saver { stored }.restore(saved)!!, stored)
        assertEquals(listOf(VehicleDraftSaving.WHOLE_FORM), lost)
        assertEquals(stored, resolved)
        val many = VehicleDraft.of(loader).copy(fieldValues = (1..1_000).associate { "Field $it" to "V".repeat(900) })
        val savedMany = VehicleDraftSaving.save(many.copy(model = "Loader II"), many)
        assertTrue("saved ${savedMany.sumOf { it.length }} characters", savedMany.sumOf { it.length } <= VehicleDraftSaving.SAVED_MAX)
        // An ordinary form is still kept as typed.
        val ordinary = VehicleDraftSaving.save(VehicleDraft.of(loader).copy(model = "Loader II"), VehicleDraft.of(loader))
        assertEquals(VehicleDraft.of(loader).copy(model = "Loader II"),
            VehicleDraftSaving.resolve(VehicleDraftSaving.saver { null }.restore(ordinary)!!, VehicleDraft.of(loader)).first)
    }

    // Saving again a restored form that has not reloaded yet (its values are still the saver's markers), on Add and on
    // Edit, finishes, stays bounded and restores as the first save did; so does a form whose LubeLogger values happen
    // to be the saver's own marker text.
    @Test fun savingARestoredFormAgainBeforeItReloadsFinishes() {
        // 40-character values become markers on the first save; 20-character ones (shorter than a marker) stay as text.
        for (length in listOf(40, 20)) {
            val stored = VehicleDraft.of(loader).copy(fieldValues = (1..1_000).associate { "Field $it" to "V".repeat(length) })
            for ((kind, source) in listOf("Add" to null, "Edit" to stored)) {
                val label = "$kind, $length-character values"
                val first = VehicleDraftSaving.save(stored.copy(model = "Loader II"), source)
                val restored = VehicleDraftSaving.saver { null }.restore(first)!!
                val second = finishes("$label, saved again before it reloads") { VehicleDraftSaving.save(restored, null) }
                assertTrue("$label: saved ${second.sumOf { it.length }} characters", second.sumOf { it.length } <= VehicleDraftSaving.SAVED_MAX)
                assertEquals(label, VehicleDraftSaving.resolve(VehicleDraftSaving.saver { null }.restore(first)!!, source),
                    VehicleDraftSaving.resolve(VehicleDraftSaving.saver { null }.restore(second)!!, source))
            }
        }
        val markerText = VehicleDraft.of(loader).copy(fieldValues = (1..800).associate { "Field $it" to FormTextSaver.SAME_AS_SOURCE })
        val saved = finishes("values that are the marker's text") { VehicleDraftSaving.save(markerText.copy(model = "Loader II"), markerText) }
        assertTrue("saved ${saved.sumOf { it.length }} characters", saved.sumOf { it.length } <= VehicleDraftSaving.SAVED_MAX)
    }

    /** [block]'s result, failing the test when it has not finished within ten seconds (a loop that never ends). */
    private fun <T> finishes(what: String, block: () -> T): T {
        var result: Result<T>? = null
        val worker = Thread { result = runCatching(block) }.apply { isDaemon = true; start() }
        worker.join(10_000)
        assertTrue("$what: did not finish within 10 seconds", !worker.isAlive)
        return result!!.getOrThrow()
    }

    // The not-kept note's field names are kept across a restore only while short; longer, it names the whole form.
    @Test fun theNotKeptNoteSavesShortNamesAndBoundsLongOnes() {
        val saver = VehicleDraftSaving.noteSaver
        with(saver) {
            val scope = androidx.compose.runtime.saveable.SaverScope { true }
            assertEquals(arrayListOf("Model", "Barn"), scope.save(listOf("Model", "Barn")))
            assertEquals(arrayListOf(VehicleDraftSaving.WHOLE_FORM), scope.save(listOf("N".repeat(5_000), "Model")))
        }
    }

    // An Add whose chosen custom identifier LubeLogger no longer offers shows the choices again, so another can be chosen.
    @Test fun aRestoredAddWhoseIdentifierWasRemovedCanChooseAnother() {
        val fake = Fake()
        val restoration = StateRestorationTester(compose)
        addIn(restoration, fake)
        shows("Year", substring = false)
        type("Year", "2022"); type("Make", "Synthetic"); type("Model", "Hatch")
        tap("Asset Tag")
        type("Asset Tag", "DEMO-09")
        fake.fields = listOf(ConfiguredVehicleField("Seats", false, false)) // only the plate is left to identify by
        restoration.emulateSavedInstanceStateRestore()
        shows("Identified by", substring = false)
        tap("License plate")
        type("License plate", "TEST-ADD")
        tap("More details")
        type("Asset Tag (no longer a text field in LubeLogger)", "")
        tap("Add vehicle")
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Success }
        assertEquals("LicensePlate", fake.added.single().identifier)
    }

    // Add never offers a text custom field named like the plate identifier, whatever identifier is chosen.
    @Test fun addNeverOffersACustomFieldNamedLicensePlate() {
        val fake = Fake().apply { fields = fields + ConfiguredVehicleField("LicensePlate", true, false) }
        compose.setContent { LubeTheme { VehicleFormDialog(null, null, "https://lubelogger.invalid", "synthetic-editor",
            forget, onDismiss = {}, gateway = fake) } }
        shows("Year", substring = false)
        tap("Asset Tag")
        tap("More details")
        shows("Barn (optional)")
        assertEquals(0, compose.onAllNodes(hasText("LicensePlate (optional)")).fetchSemanticsNodes().size)
    }

    // A value typed into a field LubeLogger no longer has is kept in view and refused
    // until it is cleared, never dropped silently.
    @Test fun aRestoredAddKeepsAValueTypedIntoARemovedFieldAndRefusesItUntilCleared() {
        val fake = Fake()
        val restoration = StateRestorationTester(compose)
        addIn(restoration, fake)
        shows("Year", substring = false)
        type("Year", "2022"); type("Make", "Synthetic"); type("Model", "Hatch"); type("License plate", "TEST-ADD")
        tap("More details")
        type("Barn (optional)", "North")
        fake.fields = fake.fields.filter { it.name != "Barn" }
        restoration.emulateSavedInstanceStateRestore()
        shows("Barn (no longer a text field in LubeLogger)")
        compose.onNodeWithText("North", substring = false).assertExists()
        tap("Add vehicle")
        shows("\"Barn\" is no longer a text field in LubeLogger")
        assertEquals(0, fake.added.size)
        type("Barn (no longer a text field in LubeLogger)", "")
        tap("Add vehicle")
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Success }
        assertEquals(1, fake.added.size)
    }

    // The year is kept as typed, never cut to four characters.
    @Test fun theYearIsKeptAsTyped() {
        val fake = Fake()
        compose.setContent { LubeTheme { VehicleFormDialog(null, null, "https://lubelogger.invalid", "synthetic-editor",
            forget, onDismiss = {}, gateway = fake) } }
        shows("Year", substring = false)
        type("Year", "20245")
        compose.onNodeWithText("20245", substring = false).assertExists()
    }

    // A text custom field named "LicensePlate" is a field of its own on Edit, beside the built-in plate.
    @Test fun aCustomFieldNamedLicensePlateIsEditableBesideThePlate() {
        val car = loader.copy(identifier = "LicensePlate", licensePlate = "TEST-001",
            extraFields = listOf(VehicleExtraField("LicensePlate", "CUSTOM-1", 0, false)))
        val fake = Fake(car)
        compose.setContent { LubeTheme { VehicleFormDialog(loaderCar, loaderCar.displayName, "https://lubelogger.invalid",
            "synthetic-editor", forget, onDismiss = {}, gateway = fake) } }
        saveEnabled()
        tap("More details")
        shows("LicensePlate (optional)")
        type("LicensePlate (optional)", "CUSTOM-2")
        tap("Save")
        compose.awaitCondition(10_000) { WriteSafety.state is WriteSafety.State.Success }
        val sent = fake.updated.single()
        assertEquals("CUSTOM-2", sent.fieldValues["LicensePlate"])
        assertEquals("TEST-001", sent.licensePlate)
    }

    // "Open in LubeLogger" with no app to open it says so instead of failing.
    @Test fun openInLubeLoggerWithNoBrowserSaysSo() {
        val opened = CopyOnWriteArrayList<String>()
        val noBrowser = LinkOpener { _, url -> opened += url; false }
        compose.setContent {
            CompositionLocalProvider(LocalLinkOpener provides noBrowser) {
                LubeTheme { VehicleFormDialog(loaderCar, loaderCar.displayName, "https://lubelogger.invalid",
                    "synthetic-editor", forget, onDismiss = {}, gateway = Fake(loader)) }
            }
        }
        saveEnabled()
        tap("Open in LubeLogger")
        shows("No app installed to open this link.")
        assertEquals(listOf("https://lubelogger.invalid/Vehicle/Index?vehicleId=5"), opened.toList())
    }
}
