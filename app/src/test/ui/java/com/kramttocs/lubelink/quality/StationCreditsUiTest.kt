package com.kramttocs.lubelink.quality

import android.content.Context
import android.location.Location
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kramttocs.lubelink.core.FuelStation
import com.kramttocs.lubelink.core.FuelStationLookup
import com.kramttocs.lubelink.core.StationBounds
import com.kramttocs.lubelink.core.StationLookups
import com.kramttocs.lubelink.core.StationSearchProvider
import com.kramttocs.lubelink.ui.CreditLinks
import com.kramttocs.lubelink.ui.FuelStationPickerDialog
import com.kramttocs.lubelink.ui.LinkOpener
import com.kramttocs.lubelink.ui.LocalLinkOpener
import com.kramttocs.lubelink.ui.LocalStationLookups
import com.kramttocs.lubelink.ui.LocalStationMapView
import com.kramttocs.lubelink.ui.StationMapView
import com.kramttocs.lubelink.ui.StationMapViewport
import com.kramttocs.lubelink.ui.LubeTheme
import com.kramttocs.lubelink.ui.ServiceCredits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * OD-86: the gas-station search credits its sources with links. In the List view, results from Geoapify
 * credit Geoapify and OpenStreetMap, results from Overpass credit OpenStreetMap, and the map's credits are not shown
 * (there is no map). Each credit is tapped and must open its own page; the Map view, with a stand-in for MapLibre
 * (not on the JVM), shows the map's three credits under the map, and List drops them. A page that cannot be opened (no browser)
 * says so. Synthetic stations; the pages are recorded, never opened. Runs on the JVM and the emulator.
 */
@RunWith(AndroidJUnit4::class)
class StationCreditsUiTest {
    @get:Rule val compose = createComposeRule()
    private val opened = mutableListOf<String>()
    private companion object { const val BASE_URL = "https://lubelogger.invalid" }
    private val recording = LinkOpener { _, url -> opened += url; true }

    private class Lookups(val provider: StationSearchProvider) : StationLookups {
        override fun hasLocationPermission(context: Context) = true
        override fun recentLocation(context: Context): Location? = null
        override suspend fun freshLocation(context: Context): Location? = null
        override suspend fun currentLocation(context: Context) =
            Location("synthetic").apply { latitude = 0.5; longitude = 0.5; time = 1 }
        override suspend fun addressAt(context: Context, position: Location) = "1 Synthetic Way"
        override suspend fun suggestedStationAddress(key: String, station: FuelStation) = "2 Synthetic Way"
        override suspend fun nearbyWithProvider(position: Location, forceRefresh: Boolean, geoapifyKey: String?,
                                                bounds: StationBounds?) =
            FuelStationLookup.SearchResult(listOf(FuelStation("Synthetic Credit Stop", "3 Synthetic Road",
                latitude = 0.51, longitude = 0.5)), provider)
    }

    /** Stands in for MapLibre, whose native library is not on the JVM: the dialog's Map view draws this instead. */
    private val fakeMap = object : StationMapView {
        @Composable
        override fun Show(stations: List<FuelStation>, onSelect: (FuelStation) -> Unit, viewport: StationMapViewport?,
                          cameraRevision: Int, onUserMoved: (StationMapViewport, StationBounds) -> Unit,
                          onMapFailure: () -> Unit, modifier: Modifier) {
            Box(modifier) { Text("Synthetic map") }
        }
    }

    private fun top(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top
    private fun bottom(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.bottom

    private fun shows(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    private fun nearbyList(provider: StationSearchProvider) {
        // Nearby opens on its List view (stored for this synthetic account first): the map cannot be drawn on the JVM.
        ScreenshotGarage.preferNearbyList(ApplicationProvider.getApplicationContext(), BASE_URL)
        compose.setContent {
            LubeTheme {
                CompositionLocalProvider(LocalStationLookups provides Lookups(provider), LocalLinkOpener provides recording,
                    LocalStationMapView provides fakeMap) {
                    FuelStationPickerDialog("", "", baseUrl = BASE_URL, editorKey = ScreenshotGarage.EDITOR_KEY,
                        onChoose = {}, onDismiss = {})
                }
            }
        }
        compose.onNodeWithText("Nearby").performClick()
        compose.awaitCondition { shows("Synthetic Credit Stop") }
    }

    private fun tapOpens(label: String, url: String) {
        opened.clear()
        compose.onNodeWithText(label).performClick()
        compose.waitForIdle()
        assertEquals("tapping \"$label\" opens its page", listOf(url), opened)
    }

    @Test fun geoapifyResultsCreditGeoapifyAndOpenStreetMapWithLinks() {
        nearbyList(StationSearchProvider.GEOAPIFY)
        assertTrue("the credit is under the results", top("Powered by Geoapify") >= bottom("Synthetic Credit Stop"))
        tapOpens("Powered by Geoapify", "https://www.geoapify.com/")
        tapOpens("© OpenStreetMap contributors", "https://www.openstreetmap.org/copyright")
        assertFalse("no map, no map credits", shows("© OpenFreeMap") || shows("© OpenMapTiles"))
    }

    @Test fun overpassResultsCreditOpenStreetMapOnly() {
        nearbyList(StationSearchProvider.OVERPASS)
        tapOpens("© OpenStreetMap contributors", "https://www.openstreetmap.org/copyright")
        assertFalse("Overpass results do not credit Geoapify", shows("Powered by Geoapify"))
        assertFalse("no map, no map credits", shows("© OpenFreeMap") || shows("© OpenMapTiles"))
    }

    /** The Map view, in the dialog, with the stand-in map: its three credits under it, each opening its page, and
     * the results' credits still shown; back to List, the map's credits go with the map. */
    @Test fun theMapViewCreditsTheMapUnderItAndListDropsThem() {
        nearbyList(StationSearchProvider.GEOAPIFY)
        compose.onNodeWithText("Map").performClick()
        compose.awaitCondition { shows("Synthetic map") }
        assertTrue("the map's credits are under the map", top("© OpenFreeMap") >= bottom("Synthetic map"))
        tapOpens("© OpenFreeMap", "https://openfreemap.org/")
        tapOpens("© OpenMapTiles", "https://www.openmaptiles.org/")
        assertEquals("OpenStreetMap is credited under the map and for the results", 2,
            compose.onAllNodes(hasText("© OpenStreetMap contributors")).fetchSemanticsNodes().size)
        // The map row's own OpenStreetMap link, not the results' one.
        opened.clear()
        compose.onNode(hasText("© OpenStreetMap contributors") and hasAnyAncestor(hasTestTag("map-credits"))).performClick()
        compose.waitForIdle()
        assertEquals("the map's OpenStreetMap link opens the copyright page", listOf("https://www.openstreetmap.org/copyright"), opened)
        assertTrue("the results' source is still credited", shows("Powered by Geoapify"))
        compose.onNodeWithText("List").performClick()
        compose.awaitCondition { !shows("Synthetic map") }
        assertFalse("no map, no map credits", shows("© OpenFreeMap") || shows("© OpenMapTiles"))
    }

    @Test fun aPageNoAppCanOpenSaysSo() {
        compose.setContent {
            LubeTheme { CompositionLocalProvider(LocalLinkOpener provides LinkOpener { _, _ -> false }) { CreditLinks(ServiceCredits.forMap) } }
        }
        assertFalse(shows("No app installed to open this link."))
        compose.onNodeWithText("© OpenFreeMap").performClick()
        compose.waitForIdle()
        assertTrue("a link no app opens says so", shows("No app installed to open this link."))
        assertTrue("the credits are still shown", shows("© OpenFreeMap"))
    }
}
