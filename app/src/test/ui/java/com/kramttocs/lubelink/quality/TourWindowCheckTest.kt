package com.kramttocs.lubelink.quality

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The tour's check before every picture: a picture of another window, or of a screen whose action is
 * off screen, fails the shot with the reason named; the intended window passes. */
@RunWith(AndroidJUnit4::class)
class TourWindowCheckTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val driver = TourDriver(compose) {}

    private fun failure(window: String, action: String, selected: List<String> = emptyList(), dialog: Boolean = false,
                        shows: List<String> = emptyList()): String? =
        runCatching { driver.assertIntended(window, action, selected, dialog, shows) }.exceptionOrNull()?.message

    @Test fun aDialogLeftOverTheScreenFailsTheScreensShot() {
        compose.setContent {
            Column { Text("Synthetic screen"); TextButton(onClick = {}) { Text("Screen action") } }
            AlertDialog(onDismissRequest = {}, title = { Text("Stale dialog") },
                confirmButton = { TextButton(onClick = {}) { Text("Dialog action") } })
        }
        val wrong = failure("Synthetic screen", "Screen action")
        assertTrue("the screen's shot must fail under a dialog, got $wrong", wrong?.startsWith("Wrong window") == true)
        assertTrue("the dialog's own shot passes", failure("Stale dialog", "Dialog action", dialog = true) == null)
    }

    /** The same texts on another tab: the selected tab tells the screens apart, and texts match exactly. */
    @Test fun theRightTextsOnTheWrongTabFailTheShot() {
        compose.setContent {
            Column {
                Text("Oil and filter change, new gasket"); TextButton(onClick = {}) { Text("Add record") }
                androidx.compose.foundation.layout.Row {
                    androidx.compose.material3.FilterChip(selected = true, onClick = {}, label = { Text("Overview") })
                    androidx.compose.material3.FilterChip(selected = false, onClick = {}, label = { Text("History") })
                }
            }
        }
        val wrongTab = failure("Add record", "Add record", selected = listOf("History"))
        assertTrue("another tab must fail the shot, got $wrongTab", wrongTab?.contains("not selected") == true)
        val partText = failure("Oil and filter change", "Add record")
        assertTrue("part of a longer text must not identify the window, got $partText", partText?.startsWith("Wrong window") == true)
        assertTrue("the intended tab passes", failure("Add record", "Add record", selected = listOf("Overview")) == null)
        val noDialog = failure("Add record", "Add record", selected = listOf("Overview"), dialog = true)
        assertTrue("a shot that expects a dialog fails without one, got $noDialog", noDialog?.contains("no dialog") == true)
    }

    /** An action half hidden under a bar is not wholly on screen. */
    @Test fun anActionHalfUnderABarFailsTheShot() {
        compose.setContent {
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
                val room = maxHeight
                Column(Modifier.fillMaxSize()) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        Text("Synthetic clipped screen")
                        Spacer(Modifier.height(room - 250.dp))
                        TextButton(onClick = {}, modifier = Modifier.height(100.dp)) { Text("Hidden action") }
                    }
                    Spacer(Modifier.height(200.dp))
                }
            }
        }
        val half = failure("Synthetic clipped screen", "Hidden action")
        assertTrue("a half-hidden action must fail the shot, got $half", half?.contains("not wholly on screen") == true)
    }

    /** The observations made outside Compose. A window the system cannot name is not taken as the app's,
     * and a text size other than the one asked for fails the shot; both reach the shot through outsideProblem. */
    @Test fun anUnknownTopWindowOrTheWrongTextSizeFailsTheShot() {
        assertTrue(TourDriver.foregroundProblem(null, "com.example.app")?.contains("could not say") == true)
        assertTrue(TourDriver.foregroundProblem("com.example.other", "com.example.app")?.contains("com.example.other") == true)
        assertTrue(TourDriver.foregroundProblem("com.example.app", "com.example.app") == null)
        assertTrue(TourDriver.fontScaleProblem(2f, 1f)?.contains("not 2.0") == true)
        assertTrue(TourDriver.fontScaleProblem(2f, 2f) == null)
        compose.setContent { Column { Text("Synthetic observed screen"); TextButton(onClick = {}) { Text("Observed action") } } }
        assertTrue("the shot passes with nothing outside", failure("Synthetic observed screen", "Observed action") == null)
        driver.outsideProblem = { TourDriver.foregroundProblem(null, "com.example.app") }
        val unknown = failure("Synthetic observed screen", "Observed action")
        assertTrue("an unnamed top window must fail the shot, got $unknown", unknown?.startsWith("Wrong window: the system") == true)
        driver.outsideProblem = { TourDriver.fontScaleProblem(2f, 1f) }
        val size = failure("Synthetic observed screen", "Observed action")
        assertTrue("the wrong text size must fail the shot, got $size", size?.contains("text size") == true)
    }

    /** Only another app's "isn't responding" dialog may be closed before a picture; our own app's, or any other
     * window on top, never is (the shot then fails). */
    @Test fun onlyAnotherAppsNotRespondingDialogMayBeClosed() {
        val anr = listOf("Pixel Launcher isn't responding", "Close app", "Wait")
        assertTrue(TourDriver.otherAppNotResponding("android", anr, "LubeLink Review") == "Pixel Launcher isn't responding")
        assertTrue("our own app not responding is never closed",
            TourDriver.otherAppNotResponding("android", listOf("LubeLink Review isn't responding", "Close app", "Wait"), "LubeLink Review") == null)
        assertTrue("another package's window is never closed",
            TourDriver.otherAppNotResponding("com.example.other", anr, "LubeLink Review") == null)
        assertTrue("a system window that is not that dialog is never closed",
            TourDriver.otherAppNotResponding("android", listOf("Pixel Launcher keeps stopping", "Close app"), "LubeLink Review") == null)
        assertTrue("the app itself is not a dialog to close",
            TourDriver.otherAppNotResponding("com.kramttocs.lubelink.review", anr, "LubeLink Review") == null)
    }

    /** What the log says about another app's dialog matches what happened: no Wait, a refused tap, the dialog
     * gone with the app on top, or still covered. */
    @Test fun theDialogLogSaysWhatHappened() {
        val own = "com.example.app"
        fun outcome(tap: TourDriver.WaitTap, top: String?) =
            TourDriver.closeOtherAppDialog("Pixel Launcher isn't responding", own, { tap }, { top })
        assertTrue(outcome(TourDriver.WaitTap.NO_WAIT, "android").first.contains("with no Wait; not closed"))
        assertTrue(outcome(TourDriver.WaitTap.NOT_TAPPABLE, "android").first.contains("nothing tappable; not closed"))
        assertTrue(outcome(TourDriver.WaitTap.REFUSED, "android").first.contains("the tap was refused"))
        assertTrue(outcome(TourDriver.WaitTap.ACCEPTED, own).first.startsWith("closed"))
        assertTrue(outcome(TourDriver.WaitTap.ACCEPTED, "android").let { it.first.contains("still on top: android") && it.second == "android" })
        assertTrue(outcome(TourDriver.WaitTap.ACCEPTED, null).first.contains("could not name"))
        assertTrue("only a dialog gone with the app on top is called closed",
            listOf(TourDriver.WaitTap.NO_WAIT, TourDriver.WaitTap.NOT_TAPPABLE, TourDriver.WaitTap.REFUSED)
                .map { outcome(it, own) }.plus(outcome(TourDriver.WaitTap.ACCEPTED, "android")).none { it.first.startsWith("closed") })
    }

    /** An encoder that reports failure fails the picture; one that succeeds writes it. */
    @Test fun aPictureTheEncoderCannotWriteFailsTheShot() {
        val out = java.io.ByteArrayOutputStream()
        val failed = runCatching { TourDriver.writePicture("synthetic.png", { out }) { false } }.exceptionOrNull()
        assertTrue("a false encoder must fail, got $failed", failed?.message?.contains("synthetic.png could not be encoded") == true)
        assertTrue(runCatching { TourDriver.writePicture("synthetic.png", { out }) { it.write(1); true } }.isSuccess)
    }

    /** A dialog with the right controls about another record fails a shot that names its record. */
    @Test fun theRightControlsForAnotherRecordFailTheShot() {
        compose.setContent {
            AlertDialog(onDismissRequest = {}, title = { Text("Tire rotation and balance") },
                dismissButton = { TextButton(onClick = {}) { Text("Edit record") } },
                confirmButton = { TextButton(onClick = {}) { Text("Close") } })
        }
        val other = failure("Edit record", "Close", dialog = true, shows = listOf("Oil and filter change"))
        assertTrue("another record's details must fail the shot, got $other", other?.contains("does not show [Oil and filter change]") == true)
        assertTrue("its own record passes", failure("Edit record", "Close", dialog = true, shows = listOf("Tire rotation and balance")) == null)
    }

    @Test fun anActionOffTheScreenFailsTheShot() {
        compose.setContent {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                Text("Synthetic long screen"); TextButton(onClick = {}) { Text("Top action") }
                Spacer(Modifier.height(4000.dp)); TextButton(onClick = {}) { Text("Far action") }
            }
        }
        val wrong = failure("Synthetic long screen", "Far action")
        assertTrue("an action below the screen must fail the shot, got $wrong", wrong?.contains("not wholly on screen") == true)
        assertTrue("an action on screen passes", failure("Synthetic long screen", "Top action") == null)
    }
}
