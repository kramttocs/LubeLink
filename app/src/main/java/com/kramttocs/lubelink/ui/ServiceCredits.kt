package com.kramttocs.lubelink.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.kramttocs.lubelink.core.StationSearchProvider

/** An outside service's credit: its words, and the page a tap opens in the browser (OD-86). */
data class ServiceCredit(val label: String, val url: String)

/**
 * The credits the gas-station search shows (OD-86): under station results, the source of those results; under the
 * map, the map's sources. OpenStreetMap's link is its copyright page, which states the data's licence (ODbL).
 */
object ServiceCredits {
    val geoapify = ServiceCredit("Powered by Geoapify", "https://www.geoapify.com/")
    val openStreetMap = ServiceCredit("© OpenStreetMap contributors", "https://www.openstreetmap.org/copyright")
    val openFreeMap = ServiceCredit("© OpenFreeMap", "https://openfreemap.org/")
    val openMapTiles = ServiceCredit("© OpenMapTiles", "https://www.openmaptiles.org/")

    /** Station data from Geoapify is OpenStreetMap data served by Geoapify; from Overpass, OpenStreetMap's own. */
    fun forStations(provider: StationSearchProvider): List<ServiceCredit> = when (provider) {
        StationSearchProvider.GEOAPIFY -> listOf(geoapify, openStreetMap)
        StationSearchProvider.OVERPASS -> listOf(openStreetMap)
    }

    val forMap: List<ServiceCredit> = listOf(openFreeMap, openMapTiles, openStreetMap)
}

/** Opens a web page in another app (the browser). False when no installed app can open it. */
fun interface LinkOpener { fun open(context: Context, url: String): Boolean }

/** The phone's browser. A dialog's window provides its own LocalUriHandler, so the app's links go through this one,
 * which tests replace to record the page instead of opening it. */
object DeviceLinkOpener : LinkOpener {
    override fun open(context: Context, url: String): Boolean = try {
        // From an activity (a dialog's context wraps one) the browser opens as usual; from any other context Android
        // needs a new task, or startActivity throws.
        val intent = Intent(Intent.ACTION_VIEW, url.toUri())
        if (!context.hasActivity()) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    private tailrec fun Context.hasActivity(): Boolean = when (this) {
        is android.app.Activity -> true
        is android.content.ContextWrapper -> baseContext.hasActivity()
        else -> false
    }
}

internal val LocalLinkOpener = staticCompositionLocalOf<LinkOpener> { DeviceLinkOpener }

/**
 * A line of credits, each a link TalkBack announces as one. A tap opens the page in the browser (the app makes no
 * network call of its own here); if no app can open it, the line says so.
 */
@Composable
fun CreditLinks(credits: List<ServiceCredit>, modifier: Modifier = Modifier, lead: String? = null) {
    val context = LocalContext.current
    val opener = LocalLinkOpener.current
    var unopened by remember { mutableStateOf(false) }
    val style = MaterialTheme.typography.labelSmall
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val linkStyles = TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline))
    Column(modifier) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            lead?.let { Text(it, style = style, color = color) }
            credits.forEachIndexed { index, credit ->
                if (index > 0) Text("·", style = style, color = color)
                Text(buildAnnotatedString {
                    withLink(LinkAnnotation.Url(credit.url, linkStyles) { unopened = !opener.open(context, credit.url) }) {
                        append(credit.label)
                    }
                }, style = style, color = color)
            }
        }
        if (unopened) Text("No app installed to open this link.", style = style, color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
