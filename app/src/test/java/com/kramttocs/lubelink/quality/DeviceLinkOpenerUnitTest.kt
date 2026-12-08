package com.kramttocs.lubelink.quality

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kramttocs.lubelink.ui.DeviceLinkOpener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * OD-86: the real link opener, on the JVM only (on a device it would open the browser). It asks Android to view the
 * page and reports success, from the application's context too (a new task, else Android refuses); when no installed
 * app can view it, it reports false instead of crashing, which the credit line shows as "No app installed to open
 * this link." (StationCreditsUiTest).
 */
@RunWith(AndroidJUnit4::class)
class DeviceLinkOpenerUnitTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun aLinkIsOpenedAsAViewOfThePage() {
        assertTrue(DeviceLinkOpener.open(app, "https://www.openstreetmap.org/copyright"))
        val started = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals("https://www.openstreetmap.org/copyright", started.dataString)
        assertTrue("outside an activity, a new task", started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test fun noAppToOpenTheLinkReportsFalse() {
        shadowOf(app).checkActivities(true)   // with no app registered for the page, Android refuses as on a phone
        try {
            assertFalse(DeviceLinkOpener.open(app, "https://www.geoapify.com/"))
        } finally {
            shadowOf(app).checkActivities(false)
        }
    }
}
