package com.kramttocs.lubelink.quality

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kramttocs.lubelink.core.SecureConfig
import com.kramttocs.lubelink.core.StoredFormat
import com.kramttocs.lubelink.core.StoredFormats
import com.kramttocs.lubelink.ui.LubeLinkApp
import com.kramttocs.lubelink.ui.LubeTheme
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A saved key with a saved server address the app cannot use (a damaged settings file) opens Setup, where the
 * connection can be entered again, never a crash. Runs on the JVM and the emulator.
 */
@RunWith(AndroidJUnit4::class)
class StartupConnectionUiTest {
    @get:Rule val compose = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val settings = SecureConfig(context)

    @After fun cleanUp() {
        settings.disconnect()
        StoredFormats.prefs(context, StoredFormat.SETTINGS).edit().remove("server").commit()
    }

    private fun launchWithSavedServer(server: SharedPreferences.Editor.() -> Unit) {
        settings.saveApiKey("synthetic-editor-key")
        StoredFormats.prefs(context, StoredFormat.SETTINGS).edit().remove("server").apply(server).commit()
        compose.setContent { LubeTheme { Surface(Modifier.fillMaxSize()) { LubeLinkApp(settings) } } }
        compose.waitForIdle()
        compose.onNodeWithText("Connect to your LubeLogger server").assertExists()
        compose.onNodeWithText("Editor API key").assertExists()
    }

    @Test fun aSavedServerOfTheWrongTypeOpensSetup() = launchWithSavedServer { putInt("server", 7) }

    @Test fun aSavedServerThatIsNotAnHttpsAddressOpensSetup() = launchWithSavedServer { putString("server", "not a server") }

    @Test fun aSavedPlainHttpServerOpensSetup() = launchWithSavedServer { putString("server", "http://example.invalid") }
}
