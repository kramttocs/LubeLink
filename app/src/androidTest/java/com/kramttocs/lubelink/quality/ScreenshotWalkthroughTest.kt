package com.kramttocs.lubelink.quality

import android.content.Context
import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import com.kramttocs.lubelink.core.SecureConfig
import com.kramttocs.lubelink.core.StoredFormat
import com.kramttocs.lubelink.ui.LocalStationLookups
import com.kramttocs.lubelink.ui.LubeLinkApp
import com.kramttocs.lubelink.ui.LubeTheme
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The screen tour on the emulator: every shot in [ScreenTourShots], the whole app against
 * [ScreenshotGarage] served from the emulator itself, at normal text and at Android's largest (font scale 2.0). Each
 * shot is a full-screen PNG (dialogs included) through the test storage service; CI uploads them as the
 * "screenshots" artifact. A shot that cannot be reached is still photographed, named "FAILED", and fails the test.
 */
@RunWith(AndroidJUnit4::class)
class ScreenshotWalkthroughTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val settings = SecureConfig(context)
    private var server: ScreenshotServer? = null
    private val failures = mutableListOf<String>()
    private val ownLabel = context.applicationInfo.loadLabel(context.packageManager).toString()
    private fun texts(node: android.view.accessibility.AccessibilityNodeInfo): List<String> =
        listOfNotNull(node.text?.toString()) + (0 until node.childCount).flatMap { i -> node.getChild(i)?.let(::texts).orEmpty() }
    /** The text size this shot list is drawn at; every picture checks the app's windows still have it. */
    private var wantedFontScale = 1f
    private val driver = TourDriver(compose) {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    }.apply { outsideProblem = {
        // Over the app, outside Compose: the keyboard (it hides actions), another app's window on top, or a text size
        // other than the one asked for. A window the system cannot name is asked again, then fails the shot.
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val keyboard = automation.executeShellCommand("dumpsys input_method").let { fd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() } }
        fun activePackage(): String? {
            var active: String? = null
            val deadline = System.currentTimeMillis() + 3_000
            while (active == null && System.currentTimeMillis() < deadline) {
                active = automation.rootInActiveWindow?.packageName?.toString()
                if (active == null) Thread.sleep(100)
            }
            return active
        }
        var active = activePackage()
        // Another app's "isn't responding" dialog (seen on the CI emulator: the launcher under load) is closed with
        // its own Wait and logged; then the window is checked again, so anything still on top fails the shot.
        val root = automation.rootInActiveWindow
        val texts = root?.let(::texts).orEmpty()
        TourDriver.otherAppNotResponding(active, texts, ownLabel)?.let { title ->
            val (outcome, top) = TourDriver.closeOtherAppDialog(title, context.packageName,
                tapWait = {
                    val wait = root?.findAccessibilityNodeInfosByText("Wait")?.firstOrNull { it.text?.toString() == "Wait" }
                    val target = generateSequence(wait) { it.parent }.firstOrNull { it.isClickable }
                    when {
                        wait == null -> TourDriver.WaitTap.NO_WAIT
                        target == null -> TourDriver.WaitTap.NOT_TAPPABLE
                        target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) -> TourDriver.WaitTap.ACCEPTED
                        else -> TourDriver.WaitTap.REFUSED
                    }
                },
                onTop = { Thread.sleep(1_000); activePackage() })
            android.util.Log.w("TourSystemDialog", "before a picture: $outcome")
            active = top
        }
        when {
            keyboard.contains("mInputShown=true") -> "the keyboard is showing over the app"
            else -> TourDriver.foregroundProblem(active, context.packageName)
                ?: TourDriver.fontScaleProblem(wantedFontScale, compose.activity.resources.configuration.fontScale)
        }
    } }

    /** Sets the phone's text size and waits until the app's configuration has it; false if it never arrives. */
    private fun setSystemFontScale(scale: Float): Boolean {
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("settings put system font_scale $scale").close()
        val deadline = System.currentTimeMillis() + 5_000
        while (context.resources.configuration.fontScale != scale && System.currentTimeMillis() < deadline) Thread.sleep(50)
        return context.resources.configuration.fontScale == scale
    }

    @After fun cleanUp() {
        setSystemFontScale(1f)
        ScreenshotGarage.withoutReminders = emptySet()
        settings.disconnect()
        settings.removeManagerKey()
        server?.close()
        context.getSharedPreferences(StoredFormat.UNCONFIRMED_WRITE.fileName, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun setupScreenAtNormalText() = tour(1f, "normal", ScreenTourShots.setup, connect = false)
    @Test fun setupScreenAtLargestText() = tour(2f, "largest", ScreenTourShots.setup, connect = false)
    @Test fun walkthroughAtNormalText() = tour(1f, "normal", ScreenTourShots.connected, connect = true)
    @Test fun walkthroughAtLargestText() = tour(2f, "largest", ScreenTourShots.connected, connect = true)

    private fun tour(fontScale: Float, size: String, shots: List<TourShot>, connect: Boolean) {
        ScreenshotGarage.startFresh(context)
        if (connect) {
            ScreenshotGarage.withoutReminders = setOf(4)   // the Kubota: the suggested reminders (shot 16)
            val running = ScreenshotServer().also { server = it }
            settings.baseUrl = running.baseUrl
            ScreenshotGarage.preferNearbyList(context, running.baseUrl)
            settings.saveApiKey(ScreenshotGarage.EDITOR_KEY)
            settings.saveManagerKey(ScreenshotGarage.MANAGER_KEY)
        }
        // The system font scale, as the phone's text-size setting sets it: dialogs are their own windows, so a scale
        // set only inside the composition would leave them at normal size.
        wantedFontScale = fontScale
        check(setSystemFontScale(fontScale)) { "The system text size did not become $fontScale within 5 seconds" }
        compose.activityRule.scenario.recreate()
        compose.setContent {
            LubeTheme {
                Surface(Modifier.fillMaxSize()) {
                    CompositionLocalProvider(LocalStationLookups provides ScreenshotGarage.stationLookups,
                        com.kramttocs.lubelink.ui.LocalStationMapView provides ScreenshotGarage.stationMap) { LubeLinkApp(settings) }
                }
            }
        }
        // After the recreate, the app's own windows have the size asked for, before any picture is taken.
        TourDriver.fontScaleProblem(fontScale, compose.activity.resources.configuration.fontScale)?.let { error(it) }
        for (shot in shots) {
            val ok = runCatching { shot.reach(driver); compose.waitForIdle(); Thread.sleep(700)
                driver.assertIntended(shot) }
                .onFailure { failures += "$size/${shot.name}: ${it.message}" }.isSuccess
            val picture: Bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            val file = "screenshots/$size/${shot.name}${if (ok) "" else "-FAILED"}.png"
            runCatching {
                TourDriver.writePicture(file, { TestStorage().openOutputFile(file) }) { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }.onFailure { failures += "$size/${shot.name} (picture): ${it.message}" }
            if (ok) runCatching { shot.leave(driver) }.onFailure { failures += "$size/${shot.name} (leaving): ${it.message}" }
        }
        assertTrue("Screens that could not be reached:\n" + failures.joinToString("\n"), failures.isEmpty())
    }
}
