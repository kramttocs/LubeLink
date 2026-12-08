package com.kramttocs.lubelink.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Adding, editing and deleting vehicles: the typed snapshot read from
 * `GET /api/vehicles`, the write body, the read-back comparison and the refusal wording. No network here; the calls
 * are in [LubeLoggerEditorApi] and [LubeLoggerManagerApi]. Behaviour rests on captures in tests/contract
 * (docs/API-CONTRACT.md, "vehicle add, edit and delete").
 */

/** Fuel as LubeLogger's vehicle write takes it; [label] is the exact text sent. */
enum class VehicleFuel(val label: String) { GASOLINE("Gasoline"), DIESEL("Diesel"), ELECTRIC("Electric") }

/** One custom field stored on a vehicle. [value] is null when LubeLogger stores none. */
data class VehicleExtraField(val name: String, val value: String?, val fieldType: Int, val isRequired: Boolean) {
    val isText: Boolean get() = fieldType == VehicleWriteRules.TEXT_FIELD_TYPE
}

/** A vehicle custom field set up in LubeLogger (`GET /api/extrafields`, group `VehicleRecord`). */
data class ConfiguredVehicleField(val name: String, val isText: Boolean, val isRequired: Boolean)

/**
 * Every field a vehicle write sends, as LubeLogger last stored it, plus a signature of the fields only its web page
 * sets ([webOnly]), which an edit must leave as they were. [licensePlate] is "" when none is stored.
 */
data class VehicleWriteSnapshot(
    val id: VehicleId,
    val year: Int,
    val make: String,
    val model: String,
    val identifier: String,
    val licensePlate: String,
    val isDiesel: Boolean,
    val isElectric: Boolean,
    val useHours: Boolean,
    val odometerOptional: Boolean,
    val tags: List<String>,
    val extraFields: List<VehicleExtraField>,
    val webOnly: String
) {
    /** The stored fuel, or null for a vehicle LubeLogger marks both diesel and electric. */
    val fuel: VehicleFuel? get() = when {
        isDiesel && isElectric -> null
        isDiesel -> VehicleFuel.DIESEL
        isElectric -> VehicleFuel.ELECTRIC
        else -> VehicleFuel.GASOLINE
    }

    /** The label an edit sends. LubeLogger's update only ever sets the two flags, so the stored label changes
     * nothing; a vehicle with both flags is sent Gasoline, which sets none (captured on 1.7.3 and 1.7.4). */
    val editLabel: VehicleFuel get() = fuel ?: VehicleFuel.GASOLINE

    /** The value shown for the display identifier: the plate, or that custom field's value. */
    val identifierValue: String get() = if (identifier == VehicleWriteRules.PLATE_IDENTIFIER) licensePlate
        else extraFields.firstOrNull { it.name == identifier }?.value.orEmpty()
}

/**
 * What the form holds. On Add every field is the user's; on Edit only year, make, model, plate, tags and text custom
 * field values may differ from the snapshot: the rest is read-only and sent as read.
 * [fieldValues] holds text custom fields by name.
 */
data class VehicleDraft(
    val year: String,
    val make: String,
    val model: String,
    val identifier: String,
    val licensePlate: String,
    val fuel: VehicleFuel,
    val useHours: Boolean,
    val odometerOptional: Boolean,
    val tags: String,
    val fieldValues: Map<String, String>
) {
    companion object {
        /** A new vehicle's starting values. */
        fun empty(): VehicleDraft = VehicleDraft("", "", "", VehicleWriteRules.PLATE_IDENTIFIER, "",
            VehicleFuel.GASOLINE, useHours = false, odometerOptional = false, tags = "", fieldValues = emptyMap())

        /** The form for editing [snapshot]: every value exactly as stored. */
        fun of(snapshot: VehicleWriteSnapshot): VehicleDraft = VehicleDraft(
            snapshot.year.toString(), snapshot.make, snapshot.model, snapshot.identifier, snapshot.licensePlate,
            snapshot.editLabel, snapshot.useHours, snapshot.odometerOptional, snapshot.tags.joinToString(" "),
            snapshot.extraFields.filter { it.isText }.associate { it.name to it.value.orEmpty() })
    }
}

/** A vehicle LubeLink cannot edit safely (a field it cannot send back as stored): editing is left to LubeLogger's
 * web page. Thrown before anything is sent. */
class VehicleNotEditableException(message: String) : LubeLoggerEditorApi.EditorApiException(message)

/** The vehicle custom fields set up in LubeLogger changed after the Add form read them. Thrown before anything is
 * sent. */
class VehicleFieldsChangedException : LubeLoggerEditorApi.EditorApiException(
    "LubeLogger's vehicle custom fields changed since this form opened. Nothing was sent. Check the form and add again.")

/** LubeLogger refused a vehicle write with an answer that shows it changed nothing. */
class VehicleRefusedException(message: String, httpStatus: Int) :
    LubeLoggerEditorApi.EditorApiException(message, httpStatus)

/**
 * A vehicle write whose outcome LubeLink could not confirm. [vehicleId] is the ID an add's answer named, when it did;
 * [idsBefore] the vehicle IDs listed before an add was sent, so the vehicles added since can be listed for the user to
 * check (never taken to be the user's).
 */
class VehicleWriteUncertainException(message: String, val vehicleId: VehicleId? = null,
                                     val idsBefore: Set<VehicleId>? = null) :
    LubeLoggerEditorApi.WriteUncertainException(message)

/** What a confirmed delete was prepared from: the vehicle as the Garage showed it, its stored fields' signature, and
 * the plate or identifier value the dialogs show beneath its name ("" when it has none). */
data class VehicleDeletePlan(val vehicle: Vehicle, val signature: String, val identifier: String = "")

internal object VehicleWriteRules {
    const val PLATE_IDENTIFIER = "LicensePlate"
    const val TEXT_FIELD_TYPE = 0
    private const val NOT_EDITABLE = "Edit this vehicle in LubeLogger."
    /** The fields only LubeLogger's web page sets: never sent, and compared before and after an edit. */
    private val WEB_ONLY = listOf("imageLocation", "mapLocation", "purchaseDate", "soldDate", "purchasePrice",
        "soldPrice", "hasOdometerAdjustment", "odometerMultiplier", "odometerDifference", "dashboardMetrics")

    /** Tags as LubeLogger stores them: split on whitespace, without empty pieces or repeats, in order
     * (LubeLogger stores an empty piece as a null tag, captured). */
    fun tags(text: String): List<String> = text.split(Regex("\\s+")).filter { it.isNotEmpty() }.distinct()

    /** The row with [id] from a vehicle list, or null when the list, read in full, has none. */
    fun row(list: JSONArray, id: VehicleId, source: String): JSONObject? =
        rows(list, source).firstOrNull { it.first == id }?.second

    /** The IDs in a vehicle list. */
    fun ids(list: JSONArray, source: String): Set<VehicleId> = rows(list, source).map { it.first }.toSet()

    /** Every row of a vehicle list with its ID. Each entry must be an object with a positive ID, and no ID may
     * appear twice; otherwise the list is unreadable. */
    private fun rows(list: JSONArray, source: String): List<Pair<VehicleId, JSONObject>> {
        val fields = ResponseFields(source)
        val rows = fields.objects(list).map { row ->
            VehicleId(fields.int(row, "id")).takeIf { it.isValid }?.let { it to row } ?: fields.fail("id")
        }
        return fields.unique(rows, "id (more than one vehicle has it)") { it.first }
    }

    /**
     * Reads one vehicle row strictly: a missing or wrongly typed field is [UnreadableResponseException]; a vehicle
     * whose stored values LubeLink could not send back as they are is [VehicleNotEditableException].
     */
    fun snapshot(raw: JSONObject, source: String = "the vehicle"): VehicleWriteSnapshot {
        val fields = ResponseFields(source)
        val tags = fields.array(raw, "tags").let { list ->
            (0 until list.length()).mapNotNull { index ->
                // A JSON null tag is LubeLogger's empty tag: not a tag. Anything but text or null fails.
                when (val tag = list.opt(index)) {
                    is String -> tag
                    null -> null
                    is Number, is Boolean, is JSONObject, is JSONArray -> fields.fail("tags")
                    else -> if (tag.toString() == "null") null else fields.fail("tags")
                }
            }
        }.filter { it.isNotEmpty() }
        if (tags.any { tag -> tag.any(Char::isWhitespace) })
            throw VehicleNotEditableException("A tag on this vehicle contains a space, which LubeLink cannot send " +
                "back. $NOT_EDITABLE")
        val extras = fields.objects(fields.array(raw, "extraFields")).map { entry ->
            val name = fields.text(entry, "name").ifBlank { fields.fail("extraFields name") }
            // The value member must be present: only an explicit JSON null is LubeLogger's unset value.
            val value = when {
                !entry.has("value") -> fields.fail("extraFields value")
                entry.isNull("value") -> null
                else -> entry.opt("value") as? String ?: fields.fail("extraFields value")
            }
            VehicleExtraField(name, value, fields.int(entry, "fieldType"), fields.boolean(entry, "isRequired"))
        }
        if (extras.map { it.name }.toSet().size != extras.size)
            throw VehicleNotEditableException("This vehicle has two custom fields with the same name. $NOT_EDITABLE")
        val identifier = fields.text(raw, "vehicleIdentifier").ifBlank { fields.fail("vehicleIdentifier") }
        val snapshot = VehicleWriteSnapshot(
            id = VehicleId(fields.int(raw, "id")),
            year = fields.int(raw, "year"),
            make = fields.text(raw, "make"),
            model = fields.text(raw, "model"),
            identifier = identifier,
            licensePlate = fields.text(raw, "licensePlate"),
            isDiesel = fields.boolean(raw, "isDiesel"),
            isElectric = fields.boolean(raw, "isElectric"),
            useHours = fields.boolean(raw, "useHours"),
            odometerOptional = fields.boolean(raw, "odometerOptional"),
            tags = tags,
            extraFields = extras,
            webOnly = webOnly(raw))
        if (identifier != PLATE_IDENTIFIER && snapshot.identifierValue.isBlank())
            throw VehicleNotEditableException("This vehicle is identified by \"$identifier\", which has no value " +
                "on it. $NOT_EDITABLE")
        if (identifier != PLATE_IDENTIFIER && extras.first { it.name == identifier }.let { !it.isText })
            throw VehicleNotEditableException("This vehicle is identified by \"$identifier\", a field LubeLink " +
                "shows only as text it cannot change. $NOT_EDITABLE")
        return snapshot
    }

    /** The web-only fields, each marked absent, unset (JSON null or "", which LubeLogger uses interchangeably:
     * captured) or its value, length-prefixed so no value can pass for another split. */
    fun webOnly(raw: JSONObject): String = WEB_ONLY.joinToString("") { name ->
        when {
            !raw.has(name) -> "$name-;"
            raw.isNull(name) || raw.opt(name) == "" -> "$name~;"
            else -> raw.opt(name).toString().let { "$name=${it.length}:$it;" }
        }
    }

    /** The vehicle custom fields set up in LubeLogger. No `VehicleRecord` group means none are set up; any entry
     * LubeLink cannot read fails the whole answer (never "none"). */
    fun configuredFields(groups: JSONArray): List<ConfiguredVehicleField> {
        val fields = ResponseFields("the custom field setup")
        val vehicle = fields.objects(groups).filter { fields.text(it, "recordType").ifBlank { fields.fail("recordType") } == "VehicleRecord" }
        if (vehicle.size > 1) fields.fail("recordType (VehicleRecord twice)")
        val entries = vehicle.singleOrNull()?.let { fields.objects(fields.array(it, "extraFields")) }.orEmpty()
        val configured = entries.map { entry ->
            val name = fields.text(entry, "name").ifBlank { fields.fail("name") }
            val type = fields.fieldType(entry)
            ConfiguredVehicleField(name, type == "Text" || type == TEXT_FIELD_TYPE.toString(), fields.boolean(entry, "isRequired"))
        }
        return fields.unique(configured, "name") { it.name }
    }

    /** The display identifiers Add offers: the plate and every text custom field (one named "LicensePlate" would
     * read back as the plate, so it is not offered). */
    fun identifierChoices(configured: List<ConfiguredVehicleField>): List<String> =
        listOf(PLATE_IDENTIFIER) + configured.filter { it.isText && it.name != PLATE_IDENTIFIER }.map { it.name }

    /** Why a new vehicle cannot be added here, or null. */
    fun addUnavailable(configured: List<ConfiguredVehicleField>): String? =
        configured.firstOrNull { it.isRequired && (!it.isText || it.name == PLATE_IDENTIFIER) }?.let {
            "LubeLogger requires the custom field \"${it.name}\", which LubeLink can't fill in. Add this vehicle in LubeLogger."
        }

    /** The first problem with a new vehicle, in the server's own rules plus required custom fields, or null. A value
     * typed into a field that is no longer a text field in [configured] (a form restored or left open while the
     * setup changed) is a problem until it is cleared: it would not be sent. */
    fun validateAdd(draft: VehicleDraft, configured: List<ConfiguredVehicleField>): String? {
        addUnavailable(configured)?.let { return it }
        orphanedValues(draft, configured).firstOrNull()?.let {
            return "\"$it\" is no longer a text field in LubeLogger. Clear it here, or add this vehicle in LubeLogger."
        }
        common(draft)?.let { return it }
        if (draft.identifier != PLATE_IDENTIFIER && draft.identifier !in identifierChoices(configured))
            return "Choose how this vehicle is identified."
        if (draft.identifier == PLATE_IDENTIFIER && draft.licensePlate.isBlank()) return "Enter the license plate."
        if (draft.identifier != PLATE_IDENTIFIER && draft.fieldValues[draft.identifier].isNullOrBlank())
            return "Enter ${draft.identifier}."
        configured.firstOrNull { it.isText && it.isRequired && draft.fieldValues[it.name].isNullOrBlank() }
            ?.let { return "Enter ${it.name}." }
        return null
    }

    /** The names of fields holding a typed value that [configured] no longer offers as a text field. */
    fun orphanedValues(draft: VehicleDraft, configured: List<ConfiguredVehicleField>): List<String> {
        val text = configured.filter { it.isText }.map { it.name }.toSet()
        return draft.fieldValues.filter { (name, value) -> value.isNotBlank() && name !in text }.keys.sorted()
    }

    /** Whether two reads of the field setup agree: the same fields, each with the same type and required flag. */
    fun sameSetup(a: List<ConfiguredVehicleField>, b: List<ConfiguredVehicleField>): Boolean = a.toSet() == b.toSet()

    /**
     * A fixed-size (64 hex characters) fingerprint of every field of [s]: what an Edit form saves across process
     * death to tell whether the vehicle it was typed over is still the one LubeLogger stores. Each value is written
     * with its length (and null apart from ""), so no two different snapshots share an encoding.
     */
    fun baselineFingerprint(s: VehicleWriteSnapshot): String {
        val out = StringBuilder("vehicle-baseline-1;")
        fun put(value: String?) { if (value == null) out.append("~;") else out.append(value.length).append(':').append(value).append(';') }
        listOf(s.id.value.toString(), s.year.toString(), s.make, s.model, s.identifier, s.licensePlate,
            s.isDiesel.toString(), s.isElectric.toString(), s.useHours.toString(), s.odometerOptional.toString()).forEach(::put)
        put(s.tags.size.toString()); s.tags.forEach(::put)
        put(s.extraFields.size.toString())
        s.extraFields.sortedBy { it.name }.forEach { put(it.name); put(it.value); put(it.fieldType.toString()); put(it.isRequired.toString()) }
        put(s.webOnly)
        return java.security.MessageDigest.getInstance("SHA-256").digest(out.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** The first problem with an edit of [original], or null. Read-only fields must be unchanged; a
     * required field already empty does not block saving, emptying one does. */
    fun validateEdit(original: VehicleWriteSnapshot, draft: VehicleDraft): String? {
        if (draft.identifier != original.identifier || draft.fuel != original.editLabel ||
            draft.useHours != original.useHours || draft.odometerOptional != original.odometerOptional ||
            draft.fieldValues.keys != original.extraFields.filter { it.isText }.map { it.name }.toSet())
            return "Fuel, engine hours, optional odometer and the identifier are changed in LubeLogger."
        common(draft)?.let { return it }
        if (draft.identifier == PLATE_IDENTIFIER && draft.licensePlate.isBlank()) return "Enter the license plate."
        if (draft.identifier != PLATE_IDENTIFIER && draft.fieldValues[draft.identifier].isNullOrBlank())
            return "Enter ${draft.identifier}."
        original.extraFields.firstOrNull { it.isText && it.isRequired && !it.value.isNullOrBlank() &&
            draft.fieldValues[it.name].isNullOrBlank() }?.let { return "Enter ${it.name}." }
        return null
    }

    private fun common(draft: VehicleDraft): String? {
        val year = draft.year.trim().toIntOrNull()
        if (year == null || year <= 0 || !draft.year.trim().all(Char::isDigit)) return "Enter the year as a whole number."
        if (draft.make.isBlank()) return "Enter the make."
        if (draft.model.isBlank()) return "Enter the model."
        return null
    }

    /** True when saving [draft] would change what LubeLogger stores for [original]. */
    fun changes(original: VehicleWriteSnapshot, draft: VehicleDraft): Boolean =
        expectedEdit(original, draft) != comparable(original)

    /** The text fields an add sends when filled: every configured text field but one named like the plate identifier,
     * which Add does not offer (it would read back as the plate). */
    private fun addFields(draft: VehicleDraft, configured: List<ConfiguredVehicleField>) =
        configured.filter { it.isText && it.name != PLATE_IDENTIFIER && !draft.fieldValues[it.name].isNullOrBlank() }

    /** The add body; [configured] supplies each text field's required flag. Only filled text fields are sent. */
    fun addBody(draft: VehicleDraft, configured: List<ConfiguredVehicleField>): JSONObject {
        val extras = addFields(draft, configured).map {
            VehicleExtraField(it.name, draft.fieldValues.getValue(it.name).trim(), TEXT_FIELD_TYPE, it.isRequired)
        }
        return body(null, draft.year.trim().toInt(), draft.make, draft.model, draft.identifier, draft.licensePlate,
            draft.fuel, draft.useHours, draft.odometerOptional, tags(draft.tags), extras)
    }

    /** The update body: every writable field as stored, with only the editable values replaced. */
    fun updateBody(original: VehicleWriteSnapshot, draft: VehicleDraft): JSONObject {
        val e = expectedEdit(original, draft)
        return body(original.id, e.year, e.make, e.model, original.identifier, e.licensePlate, original.editLabel,
            original.useHours, original.odometerOptional, tags(draft.tags), editedExtras(original, draft))
    }

    private fun editedExtras(original: VehicleWriteSnapshot, draft: VehicleDraft): List<VehicleExtraField> =
        original.extraFields.map { field ->
            if (!field.isText) field
            else draft.fieldValues[field.name]?.trim()?.takeIf { it != field.value.orEmpty() }
                ?.let { field.copy(value = it) } ?: field
        }

    private fun body(id: VehicleId?, year: Int, make: String, model: String, identifier: String, plate: String,
                     fuel: VehicleFuel, useHours: Boolean, odometerOptional: Boolean, tags: List<String>,
                     extras: List<VehicleExtraField>): JSONObject {
        val json = JSONObject()
        if (id != null) json.put("id", id.value)
        val fieldArray = JSONArray()
        // An unset value is sent as "": LubeLogger stores it as unset, as it does JSON null (captured).
        extras.forEach { fieldArray.put(JSONObject().put("name", it.name).put("value", it.value.orEmpty())
            .put("fieldType", it.fieldType).put("isRequired", it.isRequired)) }
        return json.put("year", year).put("make", make.trim()).put("model", model.trim())
            .put("identifier", identifier).put("licensePlate", plate.trim()).put("fuelType", fuel.label)
            .put("useEngineHours", useHours).put("odometerOptional", odometerOptional)
            .put("tags", tags.joinToString(" ")).put("extraFields", fieldArray)
    }

    /** What LubeLogger should store after an add: the values the body sends, normalised as LubeLogger stores them. */
    fun expectedAdd(draft: VehicleDraft, configured: List<ConfiguredVehicleField>, id: VehicleId): StoredVehicle {
        return StoredVehicle(id, draft.year.trim().toInt(), draft.make.trim(), draft.model.trim(), draft.identifier,
            draft.licensePlate.trim(), draft.fuel == VehicleFuel.DIESEL, draft.fuel == VehicleFuel.ELECTRIC,
            draft.useHours, draft.odometerOptional, tags(draft.tags).toSet(),
            fieldsOf(addFields(draft, configured).map {
                VehicleExtraField(it.name, draft.fieldValues.getValue(it.name).trim(), TEXT_FIELD_TYPE, it.isRequired)
            }), webOnly = null)
    }

    /** What LubeLogger should store after an edit: the stored vehicle with only the editable values changed. */
    fun expectedEdit(original: VehicleWriteSnapshot, draft: VehicleDraft): StoredVehicle = StoredVehicle(
        original.id, draft.year.trim().toIntOrNull() ?: original.year, draft.make.trim(), draft.model.trim(),
        original.identifier, draft.licensePlate.trim(), original.isDiesel, original.isElectric, original.useHours,
        original.odometerOptional, tags(draft.tags).toSet(), fieldsOf(editedExtras(original, draft)), original.webOnly)

    /** The stored vehicle in the form a write is compared by. */
    fun comparable(s: VehicleWriteSnapshot): StoredVehicle = StoredVehicle(s.id, s.year, s.make, s.model, s.identifier,
        s.licensePlate, s.isDiesel, s.isElectric, s.useHours, s.odometerOptional, s.tags.toSet(),
        fieldsOf(s.extraFields), s.webOnly)

    /** Custom fields compared by name: value (an unset one as ""), type and required flag. An entry with no value is
     * the same as no entry, as LubeLogger stores both alike. */
    private fun fieldsOf(extras: List<VehicleExtraField>): Map<String, Triple<String, Int, Boolean>> =
        extras.filter { !it.value.isNullOrEmpty() }.associate { it.name to Triple(it.value!!, it.fieldType, it.isRequired) }

    /** Did LubeLogger store [expected]? A null [StoredVehicle.webOnly] (an add) is not compared. */
    fun stored(actual: VehicleWriteSnapshot, expected: StoredVehicle): Boolean {
        val read = comparable(actual)
        return read == (if (expected.webOnly == null) expected.copy(webOnly = read.webOnly) else expected)
    }

    data class StoredVehicle(val id: VehicleId, val year: Int, val make: String, val model: String,
                          val identifier: String, val licensePlate: String, val isDiesel: Boolean,
                          val isElectric: Boolean, val useHours: Boolean, val odometerOptional: Boolean,
                          val tags: Set<String>, val extraFields: Map<String, Triple<String, Int, Boolean>>,
                          val webOnly: String?)

    /**
     * The line the delete dialogs show beneath the vehicle's name: the plate, or "<field>: <value>" for a vehicle
     * identified by a custom field; "" when the vehicle has no such value stored. Read strictly: a missing or wrongly
     * typed identifier, plate or custom field list is [UnreadableResponseException]. Not the edit rules, so a vehicle
     * LubeLink cannot edit can still be deleted.
     */
    fun identifierLine(row: JSONObject, source: String): String {
        val fields = ResponseFields(source)
        val identifier = fields.text(row, "vehicleIdentifier").ifBlank { fields.fail("vehicleIdentifier") }
        val plate = fields.text(row, "licensePlate").trim()
        val extras = extraFieldEntries(fields.array(row, "extraFields"), source)
        if (identifier == PLATE_IDENTIFIER) return plate
        val value = extras.firstOrNull { it.first == identifier }?.second.orEmpty().trim()
        return if (value.isEmpty()) "" else "$identifier: $value"
    }

    /** True when [row] is still the vehicle the Garage showed (ID, year, make, model). */
    fun matchesShown(row: JSONObject, vehicle: Vehicle, source: String): Boolean {
        val fields = ResponseFields(source)
        return fields.int(row, "year") == vehicle.year && fields.text(row, "make") == vehicle.make &&
            fields.text(row, "model") == vehicle.model
    }

    /** The signature a delete is confirmed against: every stored field, each marked absent, null or its value,
     * length-prefixed. Read without the edit rules, so a vehicle LubeLink cannot edit can still be deleted. */
    fun deleteSignature(raw: JSONObject): String = (listOf("id", "year", "make", "model", "licensePlate",
        "vehicleIdentifier", "isDiesel", "isElectric", "useHours", "odometerOptional", "tags", "extraFields") + WEB_ONLY)
        .joinToString("") { name ->
            when {
                !raw.has(name) -> "$name-;"
                raw.isNull(name) -> "$name~;"
                else -> raw.opt(name).toString().let { "$name=${it.length}:$it;" }
            }
        }

    /**
     * A refusal's wording: LubeLink's own for the ones LubeLogger is captured sending, otherwise LubeLogger's
     * message labelled as LubeLogger's, otherwise the status. [key] names the key used.
     */
    fun refusal(status: Int, message: String?, key: String): String {
        val text = message?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            text == null -> httpFailureMessage(status, key)
            text.startsWith("Input object invalid") ->
                "LubeLogger didn't accept these details: a required field is empty or not valid. Nothing was saved."
            text == "Invalid Vehicle Id" -> "This vehicle is no longer in LubeLogger. Refresh the Garage."
            text.startsWith("Access Denied, you don't have access to this vehicle") ->
                "Your LubeLogger account doesn't have access to this vehicle. Nothing was changed."
            text == "Access Denied" -> "The $key doesn't have permission for this in LubeLogger. Nothing was changed."
            else -> "LubeLogger refused it. LubeLogger said: \"${text.take(200)}\""
        }
    }

    /** The `message` of LubeLogger's refusal: a JSON reply ([contentType] names JSON) that [refusalIn] reads as one.
     * Null for any other reply, which is then not a refusal. */
    fun refusalMessage(body: ByteArray, contentType: String?): String? {
        if (contentType?.lowercase()?.contains("json") != true) return null
        return runCatching { refusalIn(JSONObject(String(body, Charsets.UTF_8))) }.getOrNull()
    }

    /** The `message` of a reply whose `success` is the JSON boolean false and whose `message` is text that is not
     * blank: the only shape in which LubeLogger refuses a write. Null for any other reply. */
    fun refusalIn(reply: JSONObject): String? {
        val message = reply.opt("message")
        return if (reply.opt("success") == false && message is String && message.isNotBlank()) message else null
    }
}

/** Runs a vehicle add or delete, giving it [forget] (what clears this device's settings for a vehicle ID, as
 * [VehicleWriteOperations] takes it) and whatever must surround the write and its cleanup. */
interface VehicleCleanup {
    suspend fun around(write: suspend (forget: (VehicleId) -> Boolean) -> Unit)

    companion object {
        /** [forget] as it is, with nothing around the write. */
        fun of(forget: (VehicleId) -> Boolean): VehicleCleanup = object : VehicleCleanup {
            override suspend fun around(write: suspend (forget: (VehicleId) -> Boolean) -> Unit) = write(forget)
        }
    }
}

/**
 * The vehicle writes as the write lock runs them: the call, then, only once LubeLogger confirmed it, [forget] clears
 * what this device keeps for that vehicle ID. Both happen before the lock is released, so a restart between them
 * leaves the lock set. Deleting clears the deleted vehicle's settings; adding clears any left for the new ID, as
 * LubeLogger gives a deleted vehicle's ID to a new vehicle after a restart. [forget] returns false, or throws, when
 * its write did not reach the disk: the outcome is then uncertain, with what to check.
 */
internal object VehicleWriteOperations {
    /** [forget] reads and commits preferences (and may decrypt the key for the account scope): never on the main
     * thread. */
    private suspend fun cleared(forget: (VehicleId) -> Boolean, id: VehicleId): Boolean =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { forget(id) }.getOrDefault(false) }

    suspend fun add(gateway: VehicleEditorGateway, draft: VehicleDraft, configured: List<ConfiguredVehicleField>,
                    forget: (VehicleId) -> Boolean): VehicleId {
        val id = gateway.addVehicle(draft, configured)
        if (!cleared(forget, id))
            throw VehicleWriteUncertainException("LubeLogger added the vehicle (ID $id), but LubeLink could not clear " +
                "settings it kept for an earlier vehicle with this ID. Check its nickname and reminder alerts.", id)
        return id
    }

    suspend fun delete(gateway: VehicleDeleteGateway, plan: VehicleDeletePlan, forget: (VehicleId) -> Boolean) {
        gateway.deleteVehicle(plan)
        if (!cleared(forget, plan.vehicle.id))
            throw VehicleWriteUncertainException("LubeLogger deleted the vehicle, but LubeLink could not clear its " +
                "nickname and reminder settings on this device.", plan.vehicle.id)
    }
}
