package com.kramttocs.lubelink.quality

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kramttocs.lubelink.core.SecureConfig
import com.kramttocs.lubelink.ui.LubeLinkApp
import com.kramttocs.lubelink.ui.LubeTheme
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The tour's own shot definitions, checked against the whole app and the synthetic garage in a state that
 * shows the same controls as the shot but is not it. Shot 05 is the Honda's oil change: its other service record
 * (the tire rotation) has the same Edit record and Close and must fail. Shot 02 is the Garage report for 12 months:
 * the same report for All time must fail. Each wrong state is followed by the right one, which must pass. Runs on
 * the JVM and the emulator.
 */
@RunWith(AndroidJUnit4::class)
class TourStateIdentityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val settings = SecureConfig(context)
    private var server: ScreenshotServer? = null
    private val driver = TourDriver(compose) {}

    @After fun cleanUp() {
        settings.removeManagerKey()
        settings.disconnect()
        server?.close()
    }

    private fun open() {
        server = ScreenshotServer()
        ScreenshotGarage.startFresh(context)
        settings.baseUrl = server!!.baseUrl
        settings.saveApiKey(ScreenshotGarage.EDITOR_KEY)
        compose.setContent { LubeTheme { Surface(Modifier.fillMaxSize()) { LubeLinkApp(settings) } } }
        driver.waitFor("2019 Honda CR-V")
    }

    private fun shot(name: String) = ScreenTourShots.connected.single { it.name == name }
    private fun failure(shot: TourShot) = runCatching { driver.assertIntended(shot) }.exceptionOrNull()?.message

    @Test fun anotherRecordsDetailsFailTheRecordDetailsShot() {
        open()
        driver.tap("2019 Honda CR-V"); driver.waitFor("Add record")
        driver.tap("History"); driver.waitFor("Oil and filter change")
        driver.scrollToText("Tire rotation and balance")   // four months back: below the screen's first rows
        driver.tap("Tire rotation and balance"); driver.waitFor("Close")
        val other = failure(shot("05-record-details"))
        assertTrue("the tire rotation's details must fail shot 05, got $other",
            other?.contains("does not show [Oil and filter change]") == true)
        driver.tap("Close"); driver.waitForGone("Edit record")
        driver.scrollToText("Oil and filter change")
        driver.tap("Oil and filter change"); driver.waitFor("Close")
        val own = failure(shot("05-record-details"))
        assertTrue("the oil change's details pass shot 05, got $own", own == null)
    }

    @Test fun anotherPeriodFailsTheGarageReportShot() {
        open()
        driver.tapDescription("Garage reports"); driver.waitFor("Total recorded expenses"); driver.waitForGone("Calculating")
        driver.tap("All time"); driver.waitForGone("Calculating")
        val wrong = failure(shot("02-garage-reports"))
        assertTrue("All time must fail shot 02, got $wrong", wrong?.contains("[12 months] not selected") == true)
        driver.tap("12 months"); driver.waitForGone("Calculating")
        val right = failure(shot("02-garage-reports"))
        assertTrue("12 months passes shot 02, got $right", right == null)
    }
}
