package com.kramttocs.lubelink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.kramttocs.lubelink.core.ConfiguredVehicleField
import com.kramttocs.lubelink.core.EditOutcome
import com.kramttocs.lubelink.core.FormSessionRules
import com.kramttocs.lubelink.core.LubeLoggerEditorApi
import com.kramttocs.lubelink.core.LubeLoggerManagerApi
import com.kramttocs.lubelink.core.MaintenanceRules
import com.kramttocs.lubelink.core.RecordWriteIntent
import com.kramttocs.lubelink.core.Vehicle
import com.kramttocs.lubelink.core.VehicleDeleteGateway
import com.kramttocs.lubelink.core.VehicleDeletePlan
import com.kramttocs.lubelink.core.VehicleCleanup
import com.kramttocs.lubelink.core.VehicleDraft
import com.kramttocs.lubelink.core.VehicleEditorGateway
import com.kramttocs.lubelink.core.VehicleFieldsChangedException
import com.kramttocs.lubelink.core.VehicleFuel
import com.kramttocs.lubelink.core.VehicleId
import com.kramttocs.lubelink.core.VehicleNotEditableException
import com.kramttocs.lubelink.core.VehicleWriteOperations
import com.kramttocs.lubelink.core.VehicleWriteRules
import com.kramttocs.lubelink.core.VehicleWriteSnapshot
import com.kramttocs.lubelink.core.WriteAction
import kotlinx.coroutines.CancellationException

/**
 * Which vehicle form or delete confirmation is open. Each opened form gets a new [session]; a callback from a closed
 * form is rejected ([closeIfCurrent]). The open form survives rotation and process death: the open flag, the session
 * and, for an Edit, the vehicle ID are saved together, so an Edit can never come back as an Add. Delete is not
 * restored.
 */
internal class VehicleFormState(openState: MutableState<Boolean>, sessionState: MutableIntState,
                                editState: MutableState<VehicleId?>) {
    var isOpen by openState
        private set
    var session by sessionState
        private set
    /** The vehicle an Edit targets; null for Add. */
    var editId by editState
        private set
    var deleteTarget by mutableStateOf<VehicleId?>(null)

    fun beginAdd() { editId = null; session++; isOpen = true }
    fun beginEdit(vehicleId: VehicleId) { editId = vehicleId; session++; isOpen = true }
    fun close() { isOpen = false; editId = null }
    /** Close only if [openedSession] is still the current, open form. */
    fun closeIfCurrent(openedSession: Int): Boolean {
        if (!FormSessionRules.accepts(session, openedSession, isOpen)) return false
        close()
        return true
    }
}

@Composable
internal fun rememberVehicleForm(): VehicleFormState {
    val open = rememberSaveable { mutableStateOf(false) }
    val session = rememberSaveable { mutableIntStateOf(0) }
    val edit = rememberSaveable(stateSaver = OptionalVehicleIdSaver) { mutableStateOf<VehicleId?>(null) }
    return remember { VehicleFormState(open, session, edit) }
}

/**
 * A form's values across rotation and process death, as a flat list of text, bounded so the saved state stays small:
 * a value longer than [VALUE_KEPT_MAX], or the longest values while the whole is over [DRAFT_KEPT_MAX], is saved as a
 * marker ([FormTextSaver.SAME_AS_SOURCE] when it equals [source]'s value, else [FormTextSaver.NOT_KEPT]) and put back by
 * [resolve] once the vehicle (Edit) or the field setup (Add) has loaded. Values equal to [source]'s are given up first,
 * as nothing is lost. The whole saved list, names and markers included, stays within [SAVED_MAX]: a form whose names
 * alone would exceed it (an unusually large field setup) is saved as [FORM_NOT_KEPT] and reopens from LubeLogger (Edit)
 * or empty (Add), with the not-kept note.
 */
internal object VehicleDraftSaving {
    const val VALUE_KEPT_MAX = 1_000
    const val DRAFT_KEPT_MAX = 16_000
    const val SAVED_MAX = 32_000
    private val MARKER_MAX = maxOf(FormTextSaver.SAME_AS_SOURCE.length, FormTextSaver.NOT_KEPT.length)
    const val FORM_NOT_KEPT = "\u0000lubelink:form-not-kept"
    /** What the not-kept note names for a form not kept at all. */
    const val WHOLE_FORM = "this form"

    /** The not-kept note's field names across a restore: up to [VALUE_KEPT_MAX] characters, else "this form" (field
     * names come from LubeLogger's setup). */
    val noteSaver: Saver<List<String>, ArrayList<String>> = Saver(
        save = { ArrayList(if (it.sumOf { name -> name.length } > VALUE_KEPT_MAX) listOf(WHOLE_FORM) else it) },
        restore = { it })

    fun saver(source: () -> VehicleDraft?): Saver<VehicleDraft?, List<String>> = Saver(
        save = { d -> d?.let { save(it, source()) } ?: emptyList() },
        restore = { s -> if (s == listOf(FORM_NOT_KEPT)) VehicleDraft.empty().copy(year = FORM_NOT_KEPT)
            else if (s.size < 9 || (s.size - 9) % 2 != 0) null else runCatching {
            VehicleDraft(s[0], s[1], s[2], s[3], s[4], VehicleFuel.valueOf(s[5]), s[6] == "true", s[7] == "true", s[8],
                s.drop(9).chunked(2).associate { it[0] to it[1] })
        }.getOrNull() }
    )

    fun save(d: VehicleDraft, source: VehicleDraft?): List<String> {
        val keys = d.fieldValues.keys.toList()
        val values = (listOf(d.year, d.make, d.model, d.licensePlate, d.tags) + keys.map { d.fieldValues.getValue(it) }).toMutableList()
        val sources = listOf(source?.year, source?.make, source?.model, source?.licensePlate, source?.tags) +
            keys.map { source?.fieldValues?.get(it) }
        fun marker(i: Int) = if (values[i] == sources[i]) FormTextSaver.SAME_AS_SOURCE else FormTextSaver.NOT_KEPT
        // Each value is replaced at most once. A value that already is a marker (a restored form saved again before it
        // reloads) is left as it is, so an unchanged value is never turned into a lost one.
        val done = BooleanArray(values.size) { values[it] == FormTextSaver.SAME_AS_SOURCE || values[it] == FormTextSaver.NOT_KEPT }
        values.indices.filter { !done[it] && values[it].length > VALUE_KEPT_MAX }.forEach { values[it] = marker(it); done[it] = true }
        // Over the whole budget, values unchanged from [source] go first (nothing is lost), longest first; then
        // edited ones; only values longer than every marker, so what is replaced does not depend on whether [source]
        // has loaded. Names are not counted: they come from LubeLogger's setup.
        while (values.sumOf { it.length } > DRAFT_KEPT_MAX) {
            val open = values.indices.filter { !done[it] && values[it].length > MARKER_MAX }
            val next = open.filter { values[it] == sources[it] }.maxByOrNull { values[it].length }
                ?: open.maxByOrNull { values[it].length } ?: break
            values[next] = marker(next)
            done[next] = true
        }
        val saved = listOf(values[0], values[1], values[2], d.identifier, values[3], d.fuel.name, d.useHours.toString(),
            d.odometerOptional.toString(), values[4]) + keys.flatMapIndexed { i, k -> listOf(k, values[5 + i]) }
        return if (saved.sumOf { it.length } > SAVED_MAX) listOf(FORM_NOT_KEPT) else saved
    }

    /** [d] with its markers replaced from [source] (null on Add), and the fields whose typed text was not kept. */
    fun resolve(d: VehicleDraft, source: VehicleDraft?): Pair<VehicleDraft, List<String>> {
        if (d.year == FORM_NOT_KEPT) return (source ?: VehicleDraft.empty()) to listOf(WHOLE_FORM)
        val lost = mutableListOf<String>()
        fun text(name: String, value: String, from: String?): String =
            FormTextSaver.resolveSavedText(value, from)?.also { if (it.lost) lost += name }?.text ?: value
        val resolved = d.copy(year = text("Year", d.year, source?.year), make = text("Make", d.make, source?.make),
            model = text("Model", d.model, source?.model),
            licensePlate = text("License plate", d.licensePlate, source?.licensePlate), tags = text("Tags", d.tags, source?.tags),
            fieldValues = d.fieldValues.mapValues { (k, v) -> text(k, v, source?.fieldValues?.get(k)) })
        return resolved to lost
    }
}

/** LubeLogger's page for a vehicle, where the fields LubeLink leaves read-only are changed. */
internal fun vehiclePageUrl(baseUrl: String, vehicleId: VehicleId?): String =
    baseUrl.trimEnd('/') + if (vehicleId == null) "/" else "/Vehicle/Index?vehicleId=$vehicleId"

private fun fuelLabel(snapshot: VehicleWriteSnapshot): String = when (snapshot.fuel) {
    null -> "Diesel and electric"
    VehicleFuel.GASOLINE -> "Gasoline"
    VehicleFuel.DIESEL -> "Diesel"
    VehicleFuel.ELECTRIC -> "Electric"
}

private fun identifierLabel(identifier: String) =
    if (identifier == VehicleWriteRules.PLATE_IDENTIFIER) "License plate" else identifier

/**
 * Add a vehicle (when [editing] is null) or edit one (OD-96: year, make, model, plate, tags and text
 * custom fields change here; fuel, engine hours, optional odometer, the identifier and other custom fields are shown
 * read-only and changed in LubeLogger). The write runs under [WriteSafety]; [cleanup] clears this device's settings for
 * the vehicle ID once LubeLogger confirmed it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VehicleFormDialog(
    editing: Vehicle?,
    vehicleLabel: String?,
    baseUrl: String,
    editorKey: String,
    cleanup: VehicleCleanup,
    onDismiss: () -> Unit,
    gateway: VehicleEditorGateway = remember(baseUrl, editorKey) { LubeLoggerEditorApi(baseUrl, editorKey) }
) {
    val context = LocalContext.current
    val opener = LocalLinkOpener.current
    var unopened by remember { mutableStateOf(false) }
    fun openPage() { unopened = !opener.open(context, vehiclePageUrl(baseUrl, editing?.id)) }
    val editId = editing?.id
    var configured by remember(editId) { mutableStateOf<List<ConfiguredVehicleField>?>(null) }
    var original by remember(editId) { mutableStateOf<VehicleWriteSnapshot?>(null) }
    var loadError by remember(editId) { mutableStateOf<String?>(null) }
    var notEditable by remember(editId) { mutableStateOf<String?>(null) }
    var loadGeneration by remember(editId) { mutableIntStateOf(0) }
    // Saved with the form, so a restore keeps what was typed; the baseline says which stored vehicle it was typed over.
    var draft by rememberSaveable(editId, stateSaver = VehicleDraftSaving.saver { original?.let(VehicleDraft::of) }) {
        mutableStateOf<VehicleDraft?>(null)
    }
    // Restored typed text too long to keep (VehicleDraftSaving): the fields named here show LubeLogger's value or none.
    // Field names come from LubeLogger's setup: a list too long to keep is saved as the whole form's note.
    var notKept by rememberSaveable(editId, stateSaver = VehicleDraftSaving.noteSaver) {
        mutableStateOf(emptyList())
    }
    var baseline by rememberSaveable(editId) { mutableStateOf<String?>(null) }
    var more by rememberSaveable(editId) { mutableStateOf(false) }
    var changedOnServer by remember(editId) { mutableStateOf(false) }
    var error by remember(editId) { mutableStateOf<String?>(null) }
    var discardPrompt by remember { mutableStateOf(false) }
    val saving = WriteSafety.state is WriteSafety.State.Pending
    // An add this form sent: a second POST would add a second vehicle, so once sent, this form adds nothing more
    // unless LubeLogger refused it (Failed: nothing was added). Saved with the form, so a restore keeps it.
    var addSent by rememberSaveable(editId) { mutableStateOf(false) }
    val writeState = WriteSafety.state
    LaunchedEffect(writeState) { if (addSent && writeState is WriteSafety.State.Failed) addSent = false }
    val addBlocked = editing == null && addSent && !saving

    LaunchedEffect(editId, loadGeneration) {
        loadError = null
        try {
            if (editing == null) {
                val fields = gateway.loadVehicleFields()
                draft = draft?.let { restored -> VehicleDraftSaving.resolve(restored, null).also { notKept = notKept + it.second }.first }
                    ?: VehicleDraft.empty()
                configured = fields
                notEditable = VehicleWriteRules.addUnavailable(fields)
            } else {
                val snapshot = gateway.loadEditableVehicle(editing)
                val fingerprint = VehicleWriteRules.baselineFingerprint(snapshot)
                val restored = draft
                if (baseline == null || restored == null) { baseline = fingerprint; draft = VehicleDraft.of(snapshot) }
                else {
                    val (resolved, lost) = VehicleDraftSaving.resolve(restored, VehicleDraft.of(snapshot))
                    draft = resolved
                    notKept = notKept + lost
                    if (baseline != fingerprint) changedOnServer = true
                }
                original = snapshot
            }
        } catch (e: CancellationException) { throw e
        } catch (e: VehicleNotEditableException) { notEditable = e.message
        } catch (e: Exception) { loadError = safeMessage(e) }
    }
    val loaded = draft != null && (if (editing == null) configured != null else original != null)
    val startingDraft = original?.let { VehicleDraft.of(it) } ?: VehicleDraft.empty()

    fun discardOrClose() {
        if (saving) return
        if (!loaded || draft == startingDraft) onDismiss() else discardPrompt = true
    }

    fun save() {
        val values = draft ?: return
        val problem = if (editing == null) VehicleWriteRules.validateAdd(values, configured.orEmpty())
            else original?.let { VehicleWriteRules.validateEdit(it, values) }
        if (problem != null) { error = problem; return }
        val accepted = if (editing == null) {
            val fields = configured ?: return
            WriteSafety.start(context.applicationContext, "Add vehicle ${values.year.trim()} ${values.make.trim()} ${values.model.trim()}",
                RecordWriteIntent.vehicle(WriteAction.ADD)) {
                try { cleanup.around { forget -> VehicleWriteOperations.add(gateway, values, fields, forget) } }
                catch (e: VehicleFieldsChangedException) {
                    // Nothing was sent: read the setup again, keeping what was typed.
                    loadGeneration++
                    throw e
                }
            }.also { if (it) addSent = true }
        } else {
            val stored = original ?: return
            if (!VehicleWriteRules.changes(stored, values)) { error = "No changes to save."; return }
            WriteSafety.start(context.applicationContext, "Edit vehicle ${vehicleLabel.orEmpty()}",
                RecordWriteIntent.vehicle(WriteAction.EDIT, stored.id)) {
                // Nothing was sent: never reported as saved.
                if (gateway.updateVehicle(stored, values) == EditOutcome.NOTHING_TO_SAVE)
                    throw IllegalArgumentException("No changes to save.")
            }
        }
        error = if (accepted) null else "Resolve the previous change before saving."
    }

    AlertDialog(
        onDismissRequest = { discardOrClose() },
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = true),
        title = { LubeDialogTitle(if (editing == null) "Add vehicle" else "Edit vehicle", vehicleLabel = vehicleLabel) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val values = draft
                when {
                    notEditable != null -> {
                        Text(notEditable.orEmpty())
                        TextButton(onClick = { openPage() }) { Text("Open in LubeLogger") }
                    }
                    loadError != null -> {
                        Text(loadError.orEmpty(), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { loadGeneration++ }) { Text("Try again") }
                    }
                    !loaded || values == null -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(if (editing == null) "Loading LubeLogger's vehicle fields…" else "Loading vehicle…")
                    }
                    else -> VehicleFormFields(values, editing == null, configured.orEmpty(), original, more,
                        onMore = { more = it }, onChange = { draft = it; error = null })
                }
                if (addBlocked) Text("LubeLink can't tell whether this vehicle was added. Close this form and check the " +
                    "Garage before adding it again.", color = MaterialTheme.colorScheme.error)
                if (notKept.isNotEmpty()) Text(FormTextSaver.notKeptMessage(notKept, fromLubeLogger = editing != null),
                    color = MaterialTheme.colorScheme.error)
                if (changedOnServer) Text("This vehicle changed in LubeLogger since you opened it. Close it and open it again.",
                    color = MaterialTheme.colorScheme.error)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (loaded && notEditable == null) TextButton(onClick = { openPage() }) {
                    Text(if (editing == null) "Open in LubeLogger (photo, purchase and sale)" else "Open in LubeLogger")
                }
                if (unopened) Text("No app installed to open this link.", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { discardOrClose() }, enabled = !saving) { Text("Cancel") } },
        confirmButton = {
            Button(onClick = { save() }, enabled = loaded && notEditable == null && !changedOnServer && !saving && !addBlocked) {
                Text(if (editing == null) "Add vehicle" else "Save")
            }
        }
    )
    if (discardPrompt) AlertDialog(
        onDismissRequest = { discardPrompt = false },
        title = { LubeDialogTitle("Discard vehicle changes?") },
        text = { DialogBody { Text("What you entered in this form will be lost. Nothing is changed in LubeLogger.") } },
        dismissButton = { TextButton(onClick = { discardPrompt = false }) { Text("Keep editing") } },
        confirmButton = { TextButton(onClick = { discardPrompt = false; onDismiss() }) { Text("Discard") } }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VehicleFormFields(values: VehicleDraft, adding: Boolean, configured: List<ConfiguredVehicleField>,
                              original: VehicleWriteSnapshot?, more: Boolean, onMore: (Boolean) -> Unit,
                              onChange: (VehicleDraft) -> Unit) {
    val words = KeyboardOptions(capitalization = KeyboardCapitalization.Words)
    // Kept as typed: a year that is not a whole number above 0 is refused when saving, never cut.
    OutlinedTextField(values.year, { onChange(values.copy(year = it)) }, label = { Text("Year") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(values.make, { onChange(values.copy(make = it)) }, label = { Text("Make") },
        keyboardOptions = words, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(values.model, { onChange(values.copy(model = it)) }, label = { Text("Model") },
        keyboardOptions = words, singleLine = true, modifier = Modifier.fillMaxWidth())
    val plateRequired = values.identifier == VehicleWriteRules.PLATE_IDENTIFIER
    if (adding) {
        val choices = VehicleWriteRules.identifierChoices(configured)
        // Also offered when the chosen identifier is no longer one of them (LubeLogger's setup changed), so another can
        // be chosen.
        if (choices.size > 1 || values.identifier !in choices) {
            Text("Identified by", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                choices.forEach { choice ->
                    FilterChip(selected = values.identifier == choice, onClick = { onChange(values.copy(identifier = choice)) },
                        label = { Text(identifierLabel(choice)) })
                }
            }
        }
    } else ReadOnlyLine("Identified by", identifierLabel(values.identifier))
    OutlinedTextField(values.licensePlate, { onChange(values.copy(licensePlate = it)) },
        label = { Text(if (plateRequired) "License plate" else "License plate (optional)") },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters), singleLine = true,
        modifier = Modifier.fillMaxWidth())
    if (!plateRequired) TextFieldFor(values.identifier, values, required = true, onChange)
    if (adding) {
        Text("Fuel", style = MaterialTheme.typography.labelLarge)
        // Whole chips wrap to the next line; a chip squeezed to a share of the row broke its word ("Gasolin/e").
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            VehicleFuel.entries.forEach { fuel ->
                FilterChip(selected = values.fuel == fuel, onClick = { onChange(values.copy(fuel = fuel)) },
                    label = { Text(fuel.label, maxLines = 1) })
            }
        }
    } else original?.let { ReadOnlyLine("Fuel", fuelLabel(it)) }
    TextButton(onClick = { onMore(!more) }) { Text(if (more) "Fewer details" else "More details") }
    if (more) {
        if (adding) {
            LabeledSwitch("Engine hours instead of odometer", values.useHours, { onChange(values.copy(useHours = it)) })
            LabeledSwitch("Odometer optional", values.odometerOptional, { onChange(values.copy(odometerOptional = it)) })
        } else {
            ReadOnlyLine("Engine hours", if (values.useHours) "Yes" else "No")
            ReadOnlyLine("Odometer optional", if (values.odometerOptional) "Yes" else "No")
        }
        OutlinedTextField(values.tags, { onChange(values.copy(tags = it)) }, label = { Text("Tags") },
            supportingText = { Text("Separate tags with spaces.") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        val textFields = if (adding) configured.filter { it.isText }.map { it.name to it.isRequired }
            else original?.extraFields.orEmpty().filter { it.isText }.map { it.name to it.isRequired }
        // The identifying custom field is shown above. A custom field named like the built-in plate identifier is a
        // field of its own: on Edit it is shown here; Add never offers it (nor sends it).
        textFields.filter { (name, _) ->
            if (adding) name != values.identifier && name != VehicleWriteRules.PLATE_IDENTIFIER
            else name != values.identifier || name == VehicleWriteRules.PLATE_IDENTIFIER
        }
            .forEach { (name, required) ->
                TextFieldFor(name, values, required && (adding || !original?.extraFields?.firstOrNull { it.name == name }?.value.isNullOrBlank()), onChange)
            }
        // Values typed into fields LubeLogger no longer offers as text (a form restored or left open meanwhile):
        // shown so they can be read and cleared; Add refuses them until then.
        if (adding) VehicleWriteRules.orphanedValues(values, configured).filter { it != values.identifier }.forEach { name ->
            TextFieldFor(name, values, required = false, onChange, label = "$name (no longer a text field in LubeLogger)")
        }
        original?.extraFields.orEmpty().filter { !it.isText }.forEach { ReadOnlyLine(it.name, it.value.orEmpty().ifBlank { "—" }) }
        if (!adding) Text("Fuel, engine hours, optional odometer, the identifier and other custom fields are changed in LubeLogger.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else if (!adding) Text("Fuel and the identifier are changed in LubeLogger.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun TextFieldFor(name: String, values: VehicleDraft, required: Boolean, onChange: (VehicleDraft) -> Unit,
                         label: String = if (required) name else "$name (optional)") {
    OutlinedTextField(values.fieldValues[name].orEmpty(),
        { onChange(values.copy(fieldValues = values.fieldValues + (name to it))) },
        label = { Text(label) }, singleLine = true, keyboardOptions = TextKeyboard,
        modifier = Modifier.fillMaxWidth())
}

@Composable
private fun ReadOnlyLine(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value)
    }
}


/**
 * Deleting a vehicle takes two steps (OD-95): the first names the vehicle and says what deleting does;
 * only the second, "Delete permanently", sends the delete. Each step names the vehicle as the Garage shows it, with
 * year, make, model and the plate or identifier beneath. Read-only until then: the vehicle is checked against
 * LubeLogger when the dialog opens, and again just before the delete.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeleteVehicleDialog(
    vehicle: Vehicle,
    nickname: String?,
    baseUrl: String,
    managerKey: String,
    cleanup: VehicleCleanup,
    onDismiss: () -> Unit,
    gateway: VehicleDeleteGateway = remember(baseUrl, managerKey) { LubeLoggerManagerApi(baseUrl, managerKey) },
    /** The time in nanoseconds; tests pass their own, so the gap between two taps is the one under test. */
    clock: () -> Long = { System.nanoTime() }
) {
    val context = LocalContext.current
    var plan by remember(vehicle.id, managerKey) { mutableStateOf<VehicleDeletePlan?>(null) }
    var error by remember(vehicle.id, managerKey) { mutableStateOf<String?>(null) }
    var finalStep by remember(vehicle.id) { mutableStateOf(false) }
    // "Delete permanently" takes the place of "Delete vehicle": a tap within a moment of the second step appearing is
    // ignored, so a double tap on the first step can never reach the second.
    var finalStepAt by remember(vehicle.id) { mutableLongStateOf(0L) }
    LaunchedEffect(vehicle.id, managerKey) {
        try { plan = gateway.prepareVehicleDelete(vehicle) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = safeMessage(e) }
    }
    val locked = WriteSafety.unresolved(context) != null || WriteSafety.state !is WriteSafety.State.Idle
    val title = MaintenanceRules.vehicleTitle(vehicle, nickname)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { LubeDialogTitle(if (finalStep) "Delete permanently?" else "Delete vehicle?") },
        text = {
            DialogBody(spacing = 8.dp) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (title != vehicle.displayName) Text(vehicle.displayName)
                plan?.identifier?.takeIf { it.isNotBlank() }?.let { Text(it) }
                if (finalStep) Text("LubeLogger deletes this vehicle and all its records. This cannot be undone.")
                else Text("Deleting this vehicle removes all its records from LubeLogger. This cannot be undone.")
                if (plan == null && error == null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("Checking vehicle…")
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (locked) Text("Resolve the pending change before deleting.", color = MaterialTheme.colorScheme.error)
            }
        },
        // Both buttons in one wrapping row of our own: the dialog's own button row drew "Cancel" over a two-line
        // "Delete permanently" at the largest text on a phone.
        confirmButton = { FlowRow(Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onDismiss) { Text("Cancel") }
            Button(
                enabled = plan != null && error == null && !locked,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError),
                onClick = {
                    val confirmed = plan ?: return@Button
                    if (!finalStep) { finalStep = true; finalStepAt = clock(); return@Button }
                    if (clock() - finalStepAt < FINAL_STEP_ARM_MS * 1_000_000) return@Button
                    if (WriteSafety.start(context.applicationContext, "Delete vehicle ${vehicle.displayName}",
                            RecordWriteIntent.vehicle(WriteAction.DELETE, vehicle.id)) {
                            cleanup.around { forget -> VehicleWriteOperations.delete(gateway, confirmed, forget) }
                        }) onDismiss()
                    else error = "Resolve the previous change before deleting."
                }
            ) { Text(if (finalStep) "Delete permanently" else "Delete vehicle") }
        } }
    )
}

/** How long "Delete permanently" ignores taps after it appears. */
internal const val FINAL_STEP_ARM_MS = 700L
