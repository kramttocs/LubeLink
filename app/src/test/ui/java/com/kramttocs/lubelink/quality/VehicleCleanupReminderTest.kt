package com.kramttocs.lubelink.quality

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import com.kramttocs.lubelink.core.ReminderAlertChanges
import com.kramttocs.lubelink.core.ReminderAlertLock
import com.kramttocs.lubelink.core.ReminderNotificationScheduler
import com.kramttocs.lubelink.core.ReminderNotificationSettings
import com.kramttocs.lubelink.core.ReminderNotificationWorker
import com.kramttocs.lubelink.core.SecureConfig
import com.kramttocs.lubelink.core.StoredFormat
import com.kramttocs.lubelink.core.StoredFormats
import com.kramttocs.lubelink.core.VehicleId
import com.kramttocs.lubelink.core.forgetVehicleOnDevice
import com.kramttocs.lubelink.core.vehicleWriteOnDevice
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What a confirmed vehicle add or delete clears on this device, and the reminder check around it: a stored
 * key that cannot be decrypted is not "no account", a check whose read overlapped a vehicle write or its cleanup records
 * nothing, the cleanup clears the account read before the write, and its disk writes run outside the lock a settings
 * tap takes. Real settings files and worker, synthetic server;
 * runs on the JVM and the emulator.
 */
@RunWith(AndroidJUnit4::class)
class VehicleCleanupReminderTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val settings = SecureConfig(context)
    private val alerts = ReminderNotificationSettings(context)
    private val reminderReads = AtomicInteger()
    @Volatile private var duringRead: (() -> Unit)? = null
    private val server = ScreenshotServer(override = { path ->
        if (path.startsWith("/api/vehicle/reminders/all")) {
            reminderReads.incrementAndGet()
            duringRead?.also { duringRead = null }?.invoke()
        }
        null
    })
    private val car = VehicleId(ScreenshotGarage.cars.first().id)

    @Before fun connect() {
        ScreenshotGarage.startFresh(context)
        settings.baseUrl = server.baseUrl
        settings.saveApiKey(ScreenshotGarage.EDITOR_KEY)
    }

    @After fun cleanUp() {
        alerts.accountScope(settings)?.let { alerts.setEnabled(it, false) }
        settings.disconnect()
        server.close()
    }

    /** The stored key's bytes replaced by ones the Keystore key cannot decrypt, as after a Keystore failure, with the
     * credential epoch moved on so nothing read before counts (as in a freshly started app). */
    private fun damageStoredKey() {
        StoredFormats.prefs(context, StoredFormat.SETTINGS).edit()
            .putString("encrypted_key", "AAAAAAAAAAAAAAAA:AAAAAAAAAAAAAAAAAAAAAAAA")
            .putLong("credential_epoch", settings.credentialEpoch + 1).commit()
    }

    // An unreadable key cannot show that the alert settings were cleared.
    @Test fun aKeyThatCannotBeDecryptedIsNotACompletedCleanup() {
        damageStoredKey()
        assertEquals(ReminderNotificationSettings.AccountScope.Unreadable, alerts.readAccountScope(settings))
        assertFalse("cleanup reported complete with the alert settings' account unknown",
            forgetVehicleOnDevice(context, settings, car, alerts.readAccountScope(settings)))
        // Not cached: the account is read again, so a passing Keystore failure does not stick.
        settings.saveApiKey(ScreenshotGarage.EDITOR_KEY)
        assertTrue(alerts.readAccountScope(settings) is ReminderNotificationSettings.AccountScope.Of)
        assertTrue(forgetVehicleOnDevice(context, settings, car, alerts.readAccountScope(settings)))
    }

    // A key that cannot be decrypted when the app starts leaves the background check scheduled, never cancelled.
    @Test fun anUnreadableKeyLeavesTheBackgroundCheckScheduled() {
        alerts.setEnabled(alerts.accountScope(settings)!!, true)
        ReminderNotificationScheduler.synchronize(context, settings)
        fun scheduled() = androidx.work.WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork("lubelink_reminder_background_checks").get()
            .any { !it.state.isFinished }
        assertTrue("the check was scheduled", scheduled())
        damageStoredKey()
        ReminderNotificationScheduler.synchronize(context, settings)
        assertTrue("an unreadable key cancelled the background check", scheduled())
        settings.disconnect()
        ReminderNotificationScheduler.synchronize(context, settings)
        assertFalse("with no account the check is cancelled", scheduled())
    }

    // A stored key of the wrong type (a damaged settings file) is unreadable too, never "no account".
    @Test fun aStoredKeyOfTheWrongTypeIsUnreadableNotAbsent() {
        val scope = alerts.accountScope(settings)!!
        alerts.setEnabled(scope, true)
        ReminderNotificationScheduler.synchronize(context, settings)
        StoredFormats.prefs(context, StoredFormat.SETTINGS).edit()
            .remove("encrypted_key").putInt("encrypted_key", 7)
            .putLong("credential_epoch", settings.credentialEpoch + 1).commit()
        assertEquals(ReminderNotificationSettings.AccountScope.Unreadable, alerts.readAccountScope(settings))
        assertFalse(forgetVehicleOnDevice(context, settings, car, alerts.readAccountScope(settings)))
        ReminderNotificationScheduler.synchronize(context, settings)
        assertTrue("a wrong-type key cancelled the background check", androidx.work.WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork("lubelink_reminder_background_checks").get().any { !it.state.isFinished })
        val result = runBlocking { TestListenableWorkerBuilder<ReminderNotificationWorker>(context).setRunAttemptCount(0).build().doWork() }
        assertEquals(Result.retry(), result)
    }

    // A stored server address of the wrong type (a damaged settings file) is unreadable too, never "no account".
    @Test fun aStoredServerOfTheWrongTypeIsUnreadableNotAbsent() {
        val scope = alerts.accountScope(settings)!!
        alerts.setEnabled(scope, true)
        StoredFormats.prefs(context, StoredFormat.SETTINGS).edit()
            .remove("server").putInt("server", 7)
            .putLong("credential_epoch", settings.credentialEpoch + 1).commit()
        assertEquals(ReminderNotificationSettings.AccountScope.Unreadable, alerts.readAccountScope(settings))
        // As the write operations run it: a cleanup that throws is not done either.
        assertFalse(runCatching { forgetVehicleOnDevice(context, settings, car, alerts.readAccountScope(settings)) }.getOrDefault(false))
        val result = runBlocking { TestListenableWorkerBuilder<ReminderNotificationWorker>(context).setRunAttemptCount(0).build().doWork() }
        assertEquals(Result.retry(), result)
    }

    // A stored server address that is text but not an HTTPS address (a damaged settings file) is unreadable too, never
    // "no account": the cleanup is not done, the background check stays scheduled, the worker retries.
    @Test fun aStoredServerThatIsNotAnAddressIsUnreadableNotAbsent() {
        val scope = alerts.accountScope(settings)!!
        alerts.setEnabled(scope, true)
        ReminderNotificationScheduler.synchronize(context, settings)
        StoredFormats.prefs(context, StoredFormat.SETTINGS).edit().putString("server", "not a server").commit()
        assertEquals(ReminderNotificationSettings.AccountScope.Unreadable, alerts.readAccountScope(settings))
        assertFalse(runCatching { forgetVehicleOnDevice(context, settings, car, alerts.readAccountScope(settings)) }.getOrDefault(false))
        ReminderNotificationScheduler.synchronize(context, settings)
        assertTrue("an unusable address cancelled the background check", androidx.work.WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork("lubelink_reminder_background_checks").get().any { !it.state.isFinished })
        val result = runBlocking { TestListenableWorkerBuilder<ReminderNotificationWorker>(context).setRunAttemptCount(0).build().doWork() }
        assertEquals(Result.retry(), result)
    }

    @Test fun noAccountIsACompletedCleanup() {
        settings.disconnect()
        assertEquals(ReminderNotificationSettings.AccountScope.None, alerts.readAccountScope(settings))
        assertTrue(forgetVehicleOnDevice(context, settings, car, ReminderNotificationSettings.AccountScope.None))
    }

    // The reminder check with an unreadable key has not happened; it is not a success.
    @Test fun theReminderCheckWithAnUnreadableKeyIsRetriedNotASuccess() {
        alerts.setEnabled(alerts.accountScope(settings)!!, true)
        damageStoredKey()
        val result = runBlocking { TestListenableWorkerBuilder<ReminderNotificationWorker>(context).setRunAttemptCount(0).build().doWork() }
        assertEquals(Result.retry(), result)
        val last = runBlocking { TestListenableWorkerBuilder<ReminderNotificationWorker>(context).setRunAttemptCount(3).build().doWork() }
        assertEquals(Result.failure(), last)
        assertEquals("no read was made", 0, reminderReads.get())
    }

    private fun check(): Result = runBlocking { TestListenableWorkerBuilder<ReminderNotificationWorker>(context).build().doWork() }

    // A cleanup that finishes while the check is reading makes it record nothing: it never decides from a read that may
    // still name the vehicle (the next check decides). One read, within the check's budget.
    @Test fun aCheckWhoseReadOverlappedAVehicleCleanupRecordsNothing() {
        val scope = alerts.accountScope(settings)!!
        alerts.setEnabled(scope, true)
        duringRead = { assertTrue(forgetVehicleOnDevice(context, settings, car, alerts.readAccountScope(settings))) }
        assertEquals(Result.success(), check())
        assertEquals(1, reminderReads.get())
        assertEquals("a check that read before the cleanup recorded a result", 0L, alerts.lastSuccess(scope))
    }

    // A vehicle add or delete under way (LubeLogger may have applied it, the cleanup not yet run): no check decides.
    @Test fun aCheckWhileAVehicleWriteIsUnderWayRecordsNothing() {
        val scope = alerts.accountScope(settings)!!
        alerts.setEnabled(scope, true)
        synchronized(ReminderAlertLock) { ReminderAlertChanges.vehicleWriteStarted() }
        try {
            assertEquals(Result.success(), check())
            assertEquals("a check decided during a vehicle write", 0L, alerts.lastSuccess(scope))
        } finally { synchronized(ReminderAlertLock) { ReminderAlertChanges.vehicleWriteEnded() } }
        assertEquals(Result.success(), check())
        assertTrue("after the write the check decides again", alerts.lastSuccess(scope) > 0L)
    }

    // The cleanup clears the alert settings of the account read before the write, even if the key changes meanwhile.
    @Test fun theCleanupClearsTheAccountReadBeforeTheWrite() {
        val scope = alerts.accountScope(settings)!!
        alerts.setVehicleEnabled(scope, car, false)
        runBlocking {
            vehicleWriteOnDevice(context, settings) { forget ->
                settings.disconnect()
                assertTrue(forget(car))
            }
        }
        settings.saveApiKey(ScreenshotGarage.EDITOR_KEY)
        assertEquals(scope, alerts.accountScope(settings))
        assertTrue("the old account's alert switch for the vehicle was left", alerts.vehicleEnabled(scope, car, hiddenByDefault = false))
        assertEquals(0, ReminderAlertChanges.vehicleWrites)
    }

    @Test fun aCheckWithNoVehicleWriteRecordsItsResult() {
        val scope = alerts.accountScope(settings)!!
        alerts.setEnabled(scope, true)
        assertEquals(Result.success(), check())
        assertEquals(1, reminderReads.get())
        assertTrue(alerts.lastSuccess(scope) > 0L)
    }

    // The cleanup's disk writes never run while it holds the lock a settings tap on the main thread takes.
    @Test fun theCleanupWritesToDiskOutsideTheAlertLock() {
        val scope = alerts.accountScope(settings)!!
        settings.saveNickname(car, "Synthetic nickname")
        settings.lastVehicleId = car
        alerts.setVehicleEnabled(scope, car, false)
        val heldDuringWrite = CopyOnWriteArrayList<Boolean>()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> heldDuringWrite += Thread.holdsLock(ReminderAlertLock) }
        val files = listOf(StoredFormats.prefs(context, StoredFormat.SETTINGS), StoredFormats.prefs(context, StoredFormat.REMINDER_ALERTS))
        files.forEach { it.registerOnSharedPreferenceChangeListener(listener) }
        try {
            // On the main thread, SharedPreferences tells its listeners inside commit(), on the committing thread.
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                assertTrue(forgetVehicleOnDevice(context, settings, car, ReminderNotificationSettings.AccountScope.Of(scope)))
            }
        } finally { files.forEach { it.unregisterOnSharedPreferenceChangeListener(listener) } }
        assertTrue("both files were written", heldDuringWrite.size >= 2)
        assertEquals("a write ran under the alert lock", emptyList<Boolean>(), heldDuringWrite.filter { it })
        assertEquals("", settings.nicknameFor(car))
    }
}
