package com.kramttocs.lubelink.quality

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo

/**
 * The screen tour's one shot list: every screen state worth looking at, with the taps
 * that reach it from the one before. Two renderers draw it: `ScreenshotWalkthroughTest` on the emulator (full CI runs),
 * and `ScreenTour` on the JVM (run locally before a push that changes a screen).
 *
 * Every shot is drawn by both, the Add/Edit dialog included: on the JVM, `JvmDialogWindowShadow` lets a dialog with
 * a text field become idle. [leave] returns to where the next shot starts.
 */
data class TourShot(
    val name: String,
    /** A text or description, matched exactly, in the window the picture must show, on top of every other window. */
    val window: String,
    /** A control in that window that must be wholly on screen (not clipped, scrolled off or under the keyboard). */
    val action: String,
    /** The tabs, filters and options that must be selected: what tells this screen from others showing the same texts. */
    val selected: List<String> = emptyList(),
    /** True when the top window must be a dialog over the app; false when it must be the app's own screen. */
    val dialog: Boolean = false,
    /** Other texts, matched exactly, the top window must show: what tells this state from another with the same
     * controls (the record a details dialog is about, the scope a report covers). */
    val shows: List<String> = emptyList(),
    val reach: TourDriver.() -> Unit,
    val leave: TourDriver.() -> Unit = {}
)

/** The taps a shot may use, the same on the JVM and the emulator. Only emulator-only shots use [back]. */
open class TourDriver(private val compose: ComposeTestRule, private val systemBack: () -> Unit) {
    /** What the renderer sees over the app outside Compose (a keyboard, another app's window), or null. */
    var outsideProblem: () -> String? = { null }
    /** Before every picture: the intended window is the top one and its action is wholly on screen.
     * A picture of anything else is a failed shot, with the reason named. */
    fun assertIntended(shot: TourShot) = assertIntended(shot.window, shot.action, shot.selected, shot.dialog, shot.shows)

    fun assertIntended(window: String, action: String, selected: List<String> = emptyList(), dialog: Boolean = false,
                       shows: List<String> = emptyList()) {
        compose.waitForIdle()
        val roots = compose.onAllNodes(isRoot()).fetchSemanticsNodes()
        check(roots.isNotEmpty()) { "Wrong window: no app window is showing" }
        val top = roots.last()
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        fun texts(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        fun matches(node: SemanticsNode, label: String) = texts(node).any { it == label }
        val topIsDialog = roots.size > 1
        check(topIsDialog == dialog) {
            if (dialog) "Wrong window: no dialog is open over the app" else "Wrong window: a dialog is open over the screen"
        }
        val inTop = descendants(top)
        check(inTop.any { matches(it, window) }) {
            "Wrong window: the top window does not show \"$window\" (it shows ${inTop.flatMap(::texts).take(4)})"
        }
        val missing = shows.filterNot { text -> inTop.any { matches(it, text) } }
        check(missing.isEmpty()) { "Wrong window: the top window does not show $missing" }
        val chosen = roots.flatMap(::descendants).filter { it.config.getOrNull(SemanticsProperties.Selected) == true }
            .flatMap { node -> descendants(node).flatMap(::texts) }.toSet()
        val notChosen = selected.filterNot { it in chosen }
        check(notChosen.isEmpty()) { "Wrong window: $notChosen not selected (selected: $chosen)" }
        val height = top.size.height.toFloat(); val width = top.size.width.toFloat()
        // Wholly on screen: the node's visible (clipped) bounds are its full size, and inside the window.
        check(inTop.any { node -> matches(node, action) && node.boundsInRoot.let { b ->
            b.width > 0f && b.height > 0f && b.top >= 0f && b.left >= 0f && b.bottom <= height && b.right <= width &&
                kotlin.math.abs(b.width - node.size.width) < 1f && kotlin.math.abs(b.height - node.size.height) < 1f } }) {
            "Wrong window: \"$action\" is not wholly on screen in the window showing \"$window\""
        }
        outsideProblem()?.let { error("Wrong window: $it") }
    }
    fun waitFor(text: String, substring: Boolean = false) =
        compose.awaitCondition(20_000) { compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty() }
    fun waitForDescription(description: String) =
        compose.awaitCondition(20_000) { compose.onAllNodes(hasContentDescription(description)).fetchSemanticsNodes().isNotEmpty() }
    fun tap(text: String) { waitFor(text); compose.onAllNodes(hasText(text)).onFirst().performClick(); compose.waitForIdle() }
    fun tapDescription(description: String) {
        waitForDescription(description)
        compose.onAllNodes(hasContentDescription(description)).onFirst().performClick()
        compose.waitForIdle()
    }
    /** Waits until a loading message has gone, so the picture shows the loaded screen. */
    fun waitForGone(text: String) =
        compose.awaitCondition(20_000) { compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isEmpty() }
    /** Like [waitForDescription], but a picture that never arrives (the app keeps its placeholder) is not a failure. */
    fun tryWaitForDescription(description: String) =
        runCatching { compose.awaitCondition(10_000) { compose.onAllNodes(hasContentDescription(description)).fetchSemanticsNodes().isNotEmpty() } }
    fun tapIfPresent(text: String) {
        if (compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()) tap(text)
    }
    /** Scrolls the screen's list until the item described [description] is in view. */
    fun scrollToDescription(description: String) {
        compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasContentDescription(description))
        compose.waitForIdle()
    }
    /** Waits until [text] is in the screen's list and scrolls it into view: a lazy list only builds the rows on
     * screen, and the emulator's screen is shorter than the JVM's (system bars). */
    fun scrollToText(text: String) = compose.awaitCondition(20_000) {
        runCatching { compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText(text)) }.isSuccess
    }
    fun back() { systemBack(); compose.waitForIdle() }
    /** Taps the button or other control showing [text], not a title with the same words. */
    fun tapButton(text: String) {
        waitFor(text)
        val node = compose.onAllNodes(hasText(text) and hasClickAction()).onFirst()
        // A form scrolled below its fold at large text: bring the control into view first (a tap off screen is lost).
        runCatching { node.performScrollTo() }
        node.performClick()
        compose.waitForIdle()
    }
    /** Replaces the text of the editable field now showing [current]. */
    fun replaceText(current: String, text: String) {
        waitFor(current)
        compose.onAllNodes(hasText(current) and hasSetTextAction()).onFirst().performTextReplacement(text)
        compose.waitForIdle()
    }
    /** Taps [text] in the window that also shows [marker], when several open dialogs have the same button (each
     * dialog is its own window, its own semantics root). A button tap, unlike a Back key on the emulator, cannot reach
     * a window that is still closing (shots 11 and 12 once kept the Add record form on top). */
    fun tapInWindowWith(marker: String, text: String) {
        waitFor(marker)
        fun shows(node: SemanticsNode): Boolean =
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == marker } == true || node.children.any(::shows)
        val buttons = compose.onAllNodes(hasText(text))
        val index = buttons.fetchSemanticsNodes().indexOfFirst { node ->
            var top = node
            while (true) top = top.parent ?: break
            shows(top)
        }
        check(index >= 0) { "No \"$text\" in the window showing \"$marker\"" }
        buttons[index].performClick()
        compose.waitForIdle()
    }
    /** What a tap on another app's dialog's Wait could do: no Wait text, a Wait with nothing tappable around it, a tap
     * the system refused, a tap it accepted. */
    enum class WaitTap { NO_WAIT, NOT_TAPPABLE, REFUSED, ACCEPTED }
    companion object {
        /** The renderer's observation of which app's window is on top: [activePackage] is the active window's package,
         * or null when the system could not say. Not knowing is a problem, never "no other window". */
        fun foregroundProblem(activePackage: String?, ownPackage: String): String? = when (activePackage) {
            null -> "the system could not say which window is on top"
            ownPackage -> null
            else -> "a window of $activePackage is on top"
        }
        /** The system's "isn't responding" dialog of another app over the tour (on the CI emulator, the launcher under
         * load): its title when the renderer may close it with the dialog's own Wait, then check again. Anything
         * else is never closed: our own app not responding ([ownLabel]), or any other window on top. */
        fun otherAppNotResponding(activePackage: String?, texts: List<String>, ownLabel: String): String? {
            if (activePackage != "android" || "Wait" !in texts) return null
            val title = texts.firstOrNull { it.endsWith(" isn't responding") } ?: return null
            return title.takeUnless { it.removeSuffix(" isn't responding") == ownLabel }
        }
        /** What became of another app's "isn't responding" dialog, in the words the log uses, and the package on top
         * afterwards. [onTop] reads the top window's package again. Only a dialog that has gone, with the app on top
         * again, is "closed". */
        fun closeOtherAppDialog(title: String, ownPackage: String, tapWait: () -> WaitTap, onTop: () -> String?):
            Pair<String, String?> {
            val tapped = tapWait()
            val top = onTop()
            val outcome = when (tapped) {
                WaitTap.NO_WAIT -> "found \"$title\" with no Wait; not closed"
                WaitTap.NOT_TAPPABLE -> "found \"$title\"; its Wait has nothing tappable; not closed"
                WaitTap.REFUSED -> "tapped Wait on \"$title\"; the tap was refused"
                WaitTap.ACCEPTED -> if (top == ownPackage) "closed \"$title\" with Wait; the app is on top again"
                    else "tapped Wait on \"$title\"; still on top: ${top ?: "a window the system could not name"}"
            }
            return outcome to top
        }
        /** Writes one tour picture: an encoder that reports failure fails the shot instead of leaving a picture that
         * may be empty or partial. */
        fun writePicture(name: String, open: () -> java.io.OutputStream, encode: (java.io.OutputStream) -> Boolean) {
            open().use { out -> check(encode(out)) { "The picture $name could not be encoded" } }
        }
        /** The text size the app's windows are drawn at, against the size the shot list is being drawn for. */
        fun fontScaleProblem(wanted: Float, actual: Float): String? =
            if (kotlin.math.abs(actual - wanted) < 0.001f) null else "the text size is $actual, not $wanted"
    }
    /** Lets loads finish for a screen with no loading message to wait on. */
    fun settle(ms: Long = 2_000) {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) { compose.waitForIdle(); passTime(50) }
    }
}

object ScreenTourShots {
    /** Before a server is connected. */
    val setup = listOf(TourShot("00-setup", window = "Connect", action = "Connect", reach = { waitFor("Connect") }))

    /** Connected to [ScreenshotGarage]'s server. */
    val connected = listOf(
        TourShot("01-garage", window = "2019 Honda CR-V", action = "Garage reports", selected = listOf("Overview"), reach = {
            waitFor("2019 Honda CR-V")
            ScreenshotGarage.cars.forEach { tryWaitForDescription("${it.year} ${it.make} ${it.model} picture") }
        }),
        TourShot("01b-garage-add-vehicle", window = "Add a vehicle", action = "Add a vehicle", selected = listOf("Overview"), reach = { scrollToDescription("Add a vehicle") }),
        // OD-95 and OD-96: LubeLink's Add form; with More details, a machine identified by a custom field on engine
        // hours (Barn is required on Add); then a save whose reply is lost (the tour's server answers no add), and the
        // lock it leaves, unlocked after the check.
        TourShot("01c-add-vehicle", window = "Identified by", action = "Cancel", selected = listOf("License plate", "Gasoline"),
            dialog = true, reach = { tapDescription("Add a vehicle"); waitFor("Identified by") }),
        TourShot("01d-add-vehicle-more", window = "Engine hours instead of odometer", action = "Cancel",
            selected = listOf("Asset Tag", "Diesel"), dialog = true,
            reach = { tapButton("Asset Tag"); tapButton("Diesel"); tapButton("More details")
                tapButton("Engine hours instead of odometer"); waitFor("Barn") }),
        TourShot("01e-add-vehicle-uncertain", window = "Verify vehicle before continuing", action = "Unlock after verification",
            dialog = true,
            reach = { replaceText("Year", "2018"); replaceText("Make", "Kubota"); replaceText("Model", "BX2380")
                replaceText("Asset Tag", "FARM-08"); replaceText("Barn", "South shed")
                tapButton("Add vehicle"); waitFor("Verify vehicle before continuing") },
            leave = { tap("I checked LubeLogger and reconciled this write"); tap("Unlock after verification")
                waitForGone("Verify vehicle before continuing")
                tapInWindowWith("Identified by", "Cancel"); tap("Discard"); waitForGone("Identified by") }),
        TourShot("02-garage-reports", window = "Total recorded expenses", action = "Overview",
            selected = listOf("Expenses", "12 months"), shows = listOf("All vehicles"),
            reach = { tapDescription("Garage reports"); waitFor("Total recorded expenses"); waitForGone("Calculating") },
            leave = { tap("Overview"); waitForGone("Total recorded expenses") }),
        TourShot("03-vehicle", window = "2019 Honda CR-V", action = "Add record", selected = listOf("Overview"), reach = { tap("2019 Honda CR-V"); waitFor("Add record"); settle() }),
        TourShot("03b-vehicle-details", window = "Edit vehicle", action = "Close", selected = listOf("Overview"), dialog = true,
            shows = listOf("Delete vehicle"), reach = { tapDescription("Vehicle details"); waitFor("Edit vehicle") },
            leave = { tap("Close"); waitForGone("Edit vehicle") }),
        // OD-52: a vehicle's Reports, scrolled to its tiles and odometer chart.
        // The scope and period are checked before the scroll, which moves them out of the list at large text (a
        // scroll changes neither).
        TourShot("03c-vehicle-reports", window = "Odometer in this period", action = "Overview",
            reach = { tapDescription("Vehicle reports"); waitFor("Total recorded expenses"); waitForGone("Calculating")
                assertIntended("Total recorded expenses", "Overview", selected = listOf("Expenses", "12 months"),
                    shows = listOf("2019 Honda CR-V"))
                scrollToText("Odometer in this period") },
            leave = { tap("Overview"); waitForGone("Odometer in this period"); waitFor("Add record") }),
        TourShot("04-history", window = "Oil and filter change", action = "Add record", selected = listOf("History", "All"), reach = { tap("History"); waitFor("Oil and filter change") }),
        TourShot("05-record-details", window = "Edit record", action = "Close", selected = listOf("History"), dialog = true,
            shows = listOf("Oil and filter change"), reach = { tap("Oil and filter change"); waitFor("Close") }),
        TourShot("06-delete-confirmation", window = "Delete service record?", action = "Cancel", selected = listOf("History"), dialog = true,
            reach = { tapDescription("More record actions"); tap("Delete record"); waitFor("Cancel"); waitForGone("Checking record") },
            leave = { tapInWindowWith("Delete service record?", "Cancel"); waitForGone("Delete service record?")
                tapIfPresent("Close"); waitForGone("Close") }),
        // OD-75: Edit's Save review, with what it says is kept; leaving discards the change, nothing is sent.
        TourShot("06b-edit-save-review", window = "These changes will replace values in LubeLogger:", action = "Go back", selected = listOf("History"), dialog = true,
            reach = { tap("Oil and filter change"); waitFor("Close"); tap("Edit record"); waitFor("Description")
                replaceText("Oil and filter change", "Oil and filter change, new drain plug gasket")
                tap("Review changes"); waitFor("Other fields and files are kept as LubeLogger had them just before saving.") },
            leave = { tap("Go back"); waitForGone("These changes will replace values in LubeLogger:")
                tapInWindowWith("Description", "Cancel"); tap("Discard"); waitForGone("Description")
                tapIfPresent("Close"); waitForGone("Close") }),
        TourShot("07-add-service", window = "Description", action = "Cancel", selected = listOf("History", "Service"), dialog = true, reach = { tap("Add record"); waitFor("Description") },
            leave = { tapInWindowWith("Description", "Cancel"); waitForGone("Cost (0 if untracked)") }),
        TourShot("08-history-fuel", window = "Add record", action = "Add record", selected = listOf("History", "Fuel"), reach = { tap("Fuel"); waitFor("29.4", substring = true) }),
        TourShot("09-add-fuel", window = "Gas station (optional)", action = "Cancel", selected = listOf("History", "Fuel"), dialog = true, reach = { tap("Add record"); waitFor("Gas station (optional)") }),
        TourShot("10-station-picker", window = "Manual", action = "Cancel", selected = listOf("Saved"), dialog = true,
            reach = { tapDescription("Find or choose gas station"); waitFor("Manual") }),
        // The renderers provide ScreenshotGarage.stationLookups and the List view.
        TourShot("10b-station-nearby", window = "Synthetic Corner Garage", action = "Back to station picker", selected = listOf("List"), dialog = true,
            reach = { tap("Nearby"); waitFor("Synthetic Corner Garage") }),
        // The Map view with the stand-in map (ScreenshotGarage.stationMap): the map's credits under it (OD-86).
        TourShot("10b2-station-map", window = "Synthetic map", action = "© OpenFreeMap", selected = listOf("Map"), dialog = true,
            shows = listOf("© OpenMapTiles", "Powered by Geoapify"),
            reach = { tap("Map"); waitFor("Synthetic map") },
            leave = { tap("List"); waitForGone("Synthetic map"); waitFor("Synthetic Corner Garage") }),
        TourShot("10c-favorite-station", window = "Save favorite station", action = "Cancel", dialog = true,
            reach = { tapDescription("Save as favorite"); waitFor("Save favorite station") },
            // Three dialogs here each have a "Cancel": close each by its own, and wait until it has gone.
            leave = { tapInWindowWith("Save favorite station", "Cancel"); waitForGone("Save favorite station")
                tapDescription("Back to station picker"); waitForGone("Nearby gas stations")
                tapInWindowWith("Manual", "Cancel"); waitForGone("Manual")
                tapInWindowWith("Gas station (optional)", "Cancel"); waitForGone("Gas station (optional)") }),
        TourShot("11-calendar", window = "Previous month", action = "Previous month", selected = listOf("Calendar"), reach = { tap("Calendar"); waitForDescription("Previous month"); waitForGone("Loading") }),
        TourShot("12-reminders", window = "Tire rotation", action = "Reminders", selected = listOf("Reminders"), reach = { tap("Reminders"); waitFor("Tire rotation") }),
        TourShot("13-reminder-details", window = "Tire rotation", action = "Close", selected = listOf("Reminders"), dialog = true, reach = { tap("Tire rotation"); waitFor("Close") }, leave = { tap("Close"); waitForGone("Close") }),
        TourShot("14-settings", window = "Record Fields", action = "Garage & personalization", selected = listOf("Settings"), reach = { tap("Settings"); waitFor("Record Fields") }),
        // OD-53: the corner choice, and the page drawn in Square; leaving restores the default.
        TourShot("15-settings-square-corners", window = "Rounded", action = "Rounded", selected = listOf("Settings", "Square"),
            reach = { tap("Garage & personalization"); scrollToText("Square"); tap("Square"); waitFor("Only the corners change.", substring = true) },
            leave = { tap("Rounded") }),
        // OD-52 and OD-59: the Kubota has no reminders in the tour's garage (ScreenshotGarage.withoutReminders),
        // so its Reminders page suggests common ones; then the switch that turns them off.
        TourShot("16-reminders-suggested", window = "Common reminders to set up", action = "Reminders", selected = listOf("Reminders"), reach = {
            tap("Overview"); tap("Garage"); tap("2012 Kubota L3301"); waitFor("Add record")
            tap("Reminders"); waitFor("Common reminders to set up")
        }),
        // OD-95 and OD-96: Edit for the Kubota (identified by a custom field, on engine hours, with a Number field):
        // fuel, hours, optional odometer, the identifier and the Number field are read-only. Then the two delete steps,
        // each naming the vehicle; Cancel leaves both, nothing is sent.
        TourShot("16b-vehicle-edit", window = "Identified by", action = "Cancel", dialog = true, shows = listOf("Seats"),
            reach = { tap("Overview"); waitFor("Add record"); tapDescription("Vehicle details"); tap("Edit vehicle")
                waitFor("Identified by"); tapButton("More details"); waitFor("Seats") },
            leave = { tapInWindowWith("Identified by", "Cancel"); waitForGone("Identified by") }),
        TourShot("16c-vehicle-delete", window = "Delete vehicle?", action = "Cancel", dialog = true, shows = listOf("Asset Tag: FARM-07"),
            reach = { tapDescription("Vehicle details"); tap("Delete vehicle"); waitFor("Delete vehicle?"); waitForGone("Checking vehicle") }),
        TourShot("16d-vehicle-delete-final", window = "Delete permanently?", action = "Cancel", dialog = true,
            shows = listOf("2012 Kubota L3301"),
            reach = { tapInWindowWith("Delete vehicle?", "Delete vehicle"); waitFor("Delete permanently?") },
            leave = { tapInWindowWith("Delete permanently?", "Cancel"); waitForGone("Delete permanently?") }),
        TourShot("17-settings-suggest-reminders", window = "Suggest common reminders", action = "Suggest common reminders", selected = listOf("Settings"), reach = {
            tap("Settings"); tap("Maintenance notifications"); scrollToText("Suggest common reminders")
        })
    )
}
