package com.kramttocs.lubelink.quality

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kramttocs.lubelink.core.ConfiguredVehicleField
import com.kramttocs.lubelink.core.EditOutcome
import com.kramttocs.lubelink.core.Vehicle
import com.kramttocs.lubelink.core.VehicleDeleteGateway
import com.kramttocs.lubelink.core.VehicleDeletePlan
import com.kramttocs.lubelink.core.VehicleCleanup
import com.kramttocs.lubelink.core.VehicleDraft
import com.kramttocs.lubelink.core.VehicleEditorGateway
import com.kramttocs.lubelink.core.VehicleId
import com.kramttocs.lubelink.core.VehicleWriteSnapshot
import com.kramttocs.lubelink.ui.DeleteVehicleDialog
import com.kramttocs.lubelink.ui.LubeTheme
import com.kramttocs.lubelink.ui.VehicleFormDialog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The vehicle dialogs at the largest text (font scale 2), as the emulator's tour pictures showed them in checkpoint run
 * 46675373990: no choice label broken mid-word, and no button drawn over another. Nothing is sent (fakes that fail if
 * asked to write). Synthetic data; runs on the JVM and the emulator (the phone-width dialog is where the button row
 * broke).
 */
@RunWith(AndroidJUnit4::class)
class VehicleLargeTextUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var originalScale: Float? = null
    private val wagon = Vehicle(VehicleId(1), 2012, "Kubota", "L3301", "", useHours = true)

    private val fake = object : VehicleEditorGateway, VehicleDeleteGateway {
        override suspend fun loadVehicleFields() = listOf(ConfiguredVehicleField("Asset Tag", true, false))
        override suspend fun addVehicle(draft: VehicleDraft, configured: List<ConfiguredVehicleField>): VehicleId = error("not sent here")
        override suspend fun loadEditableVehicle(vehicle: Vehicle): VehicleWriteSnapshot = error("not used")
        override suspend fun updateVehicle(original: VehicleWriteSnapshot, draft: VehicleDraft): EditOutcome = error("not sent here")
        override suspend fun prepareVehicleDelete(vehicle: Vehicle) = VehicleDeletePlan(vehicle, "signature", "Asset Tag: FARM-07")
        override suspend fun deleteVehicle(plan: VehicleDeletePlan) = error("not sent here")
    }

    /** The activity's own font scale: dialogs are separate windows and take their text size from the configuration. */
    private fun setFontScale(scale: Float) = compose.runOnUiThread {
        val resources = compose.activity.resources
        originalScale = originalScale ?: resources.configuration.fontScale
        @Suppress("DEPRECATION")
        resources.updateConfiguration(Configuration(resources.configuration).apply { fontScale = scale },
            resources.displayMetrics)
    }

    @After fun restoreFontScale() { originalScale?.let { setFontScale(it) } }

    private fun lines(text: String): TextLayoutResult {
        val node = compose.onNode(hasText(text), useUnmergedTree = true)
        runCatching { node.performScrollTo() }
        val layout = mutableListOf<TextLayoutResult>()
        node.fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layout)
        return layout.single()
    }

    @Test fun atTheLargestTextTheFuelChoicesKeepTheirWordsWhole() {
        setFontScale(2f)
        compose.setContent { LubeTheme { VehicleFormDialog(null, null, "https://lubelogger.invalid", "synthetic-editor",
            VehicleCleanup.of { true }, onDismiss = {}, gateway = fake) } }
        compose.awaitCondition(5_000) { compose.onAllNodes(hasText("Gasoline"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        for (label in listOf("Gasoline", "Diesel", "Electric")) {
            val layout = lines(label)
            assertEquals("\"$label\" is broken over lines", 1, layout.lineCount)
            assertFalse("\"$label\" is cut short", layout.multiParagraph.didExceedMaxLines)
        }
    }

    private fun bounds(text: String): Rect =
        compose.onNode(hasText(text) and hasClickAction()).fetchSemanticsNode().boundsInRoot

    @Test fun atTheLargestTextTheDeleteButtonsNeverOverlap() {
        setFontScale(2f)
        compose.setContent { LubeTheme { DeleteVehicleDialog(wagon, null, "https://lubelogger.invalid", "synthetic-manager",
            VehicleCleanup.of { true }, onDismiss = {}, gateway = fake) } }
        compose.awaitCondition(5_000) {
            runCatching { compose.onNode(hasText("Delete vehicle") and hasClickAction()).assertIsEnabled() }.isSuccess }
        for ((step, action) in listOf("first" to "Delete vehicle", "second" to "Delete permanently")) {
            if (step == "second") {
                compose.onNode(hasText("Delete vehicle") and hasClickAction()).performClick()
                compose.waitForIdle()
            }
            val cancel = bounds("Cancel")
            val act = bounds(action)
            assertFalse("$step step: \"Cancel\" $cancel overlaps \"$action\" $act", cancel.overlaps(act))
        }
    }
}
