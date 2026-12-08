package com.kramttocs.lubelink.core

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * Vehicle add, edit and delete through the unchanged production clients,
 * against the answers captured from disposable LubeLogger servers (tests/contract/<version>, scripted in
 * scripts/capture-contract.sh). Each write is answered with its captured reply and the read after it with the
 * captured read-back; refusals, changed read-backs and failures after sending are served from captures or changed
 * copies of them. Args: <PKCS12 keystore> <capture dir>.
 */
fun main(args: Array<String>) = runBlocking {
    require(args.size == 2) { "Pass the synthetic keystore and the capture directory" }
    var passed = 0
    val failures = mutableListOf<String>()
    ContractReplayServer(args[0], args[1]).use { server ->
        val editor = LubeLoggerEditorApi(server.baseUrl, "synthetic-editor")
        val manager = LubeLoggerManagerApi(server.baseUrl, "synthetic-manager")
        val v = "/api/vehicles"

        suspend fun case(name: String, block: suspend () -> Unit) {
            server.reset()
            try {
                block()
                check(server.unserved() == 0) { "${server.unserved()} queued answers were never asked for" }
                passed++
                println("PASS vehicle replay: $name")
            } catch (e: Throwable) {
                failures += name
                println("FAIL vehicle replay: $name: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        fun list(name: String) = JSONArray(server.body(name))
        fun row(name: String, id: Int) = VehicleWriteRules.row(list(name), VehicleId(id), name)
            ?: error("$name has no vehicle $id")
        fun snap(name: String, id: Int) = VehicleWriteRules.snapshot(row(name, id))
        fun addedId(name: String) = JSONObject(server.body(name)).optJSONObject("additionalData")!!.opt("vehicleId").toString().toInt()
        fun idWhere(name: String, model: String) = ResponseFields(name).let { f ->
            f.objects(list(name)).single { f.text(it, "model") == model }.let { f.int(it, "id") } }
        fun shown(name: String, id: Int): Vehicle = row(name, id).let { r ->
            Vehicle(VehicleId(id), r.opt("year").toString().toInt(), r.opt("make") as String, r.opt("model") as String,
                r.opt("imageLocation") as String, r.opt("useHours") == true, r.opt("isElectric") == true) }
        /** A copy of a captured vehicle list with one vehicle changed. */
        fun changed(name: String, id: Int, edit: (JSONObject) -> Unit): String {
            val rows = list(name)
            for (i in 0 until rows.length()) rows.optJSONObject(i)!!.takeIf { it.opt("id").toString() == "$id" }?.let(edit)
            return rows.toString()
        }
        fun requests(method: String) = server.log().filter { it.startsWith("$method ") }
        fun sent(method: String): JSONObject = JSONObject(requests(method).single().substringAfter('\n'))
        /** The body LubeLink sent equals the one scripts/capture-contract.sh sent for the capture, field by field. */
        fun sameBody(actual: JSONObject, expected: String) {
            val want = JSONObject(expected)
            for (key in listOf("id", "year", "make", "model", "identifier", "licensePlate", "fuelType", "useEngineHours",
                    "odometerOptional", "tags", "extraFields"))
                check(actual.opt(key)?.toString() == want.opt(key)?.toString()) {
                    "body field $key: sent ${actual.opt(key)}, the capture sent ${want.opt(key)}" }
        }
        suspend fun failure(block: suspend () -> Unit): Throwable =
            runCatching { block() }.exceptionOrNull() ?: error("expected a failure; the call succeeded")
        fun uncertain(e: Throwable, id: Int? = null) {
            check(e is VehicleWriteUncertainException) { "expected uncertain, got ${e.javaClass.simpleName}: ${e.message}" }
            if (id != null) check(e.vehicleId == VehicleId(id)) { "uncertain names vehicle ${e.vehicleId}, expected $id" }
        }
        val configured = VehicleWriteRules.configuredFields(list("readback-extrafields-vehicle"))
        val plateCar = VehicleDraft.empty().copy(year = "2022", make = "Synthetic", model = "Hatch",
            licensePlate = "TEST-ADD", tags = "synthetic-new")
        val loader = VehicleDraft("2020", "Synthetic", "Loader", "Asset Tag", "", VehicleFuel.DIESEL, useHours = true,
            odometerOptional = true, tags = "synthetic-farm synthetic-utility",
            fieldValues = mapOf("Asset Tag" to "DEMO-07", "Barn" to "North"))
        // The bodies scripts/capture-contract.sh sent for these captures.
        val plateBody = """{"year":2022,"make":"Synthetic","model":"Hatch","identifier":"LicensePlate","licensePlate":"TEST-ADD","fuelType":"Gasoline","useEngineHours":false,"odometerOptional":false,"tags":"synthetic-new","extraFields":[]}"""
        val loaderBody = """{"year":2020,"make":"Synthetic","model":"Loader","identifier":"Asset Tag","licensePlate":"","fuelType":"Diesel","useEngineHours":true,"odometerOptional":true,"tags":"synthetic-farm synthetic-utility","extraFields":[{"name":"Asset Tag","value":"DEMO-07","fieldType":0,"isRequired":false},{"name":"Barn","value":"North","fieldType":0,"isRequired":false}]}"""
        val loaderUpdate = """{"id":5,"year":2020,"make":"Synthetic","model":"Loader II","identifier":"Asset Tag","licensePlate":"","fuelType":"Diesel","useEngineHours":true,"odometerOptional":true,"tags":"synthetic-farm synthetic-utility","extraFields":[{"name":"Asset Tag","value":"DEMO-07","fieldType":0,"isRequired":false},{"name":"Barn","value":"North","fieldType":0,"isRequired":false}]}"""
        val addedPlate = addedId("write-vehicle-add")
        val addedLoader = addedId("write-vehicle-add-custom")

        case("each captured vehicle reads as stored: custom identifier, plate, fuel flags, both-flag fuel, types, null tag") {
            val l = snap("readback-vehicles-after-add", addedLoader)
            check(l.identifier == "Asset Tag" && l.identifierValue == "DEMO-07" && l.licensePlate == "" && l.isDiesel &&
                !l.isElectric && l.useHours && l.odometerOptional && l.tags == listOf("synthetic-farm", "synthetic-utility") &&
                l.extraFields.map { it.name to it.value } == listOf("Asset Tag" to "DEMO-07", "Barn" to "North") &&
                l.extraFields.all { it.isText }) { "Loader: $l" }
            check(snap("readback-vehicles-after-add", addedPlate).let { it.identifierValue == "TEST-ADD" && it.fuel == VehicleFuel.GASOLINE })
            check(snap("readback-vehicles-after-add", 2).fuel == VehicleFuel.ELECTRIC)
            val both = snap("readback-vehicles-fuel-both-Gasoline", 2)
            check(both.isDiesel && both.isElectric && both.fuel == null && both.editLabel == VehicleFuel.GASOLINE) { "Both: $both" }
            val fields = snap("readback-vehicles-fields", idWhere("readback-vehicles-fields", "Trailer"))
            check(fields.extraFields.map { Triple(it.name, it.value, it.isText) } ==
                listOf(Triple("Asset Tag", "DEMO-08", true), Triple("Barn", null, true), Triple("Seats", "23", false))) { "Fields: $fields" }
            val spaced = snap("readback-vehicles-spaces", idWhere("readback-vehicles-spaces", "Spaced Van"))
            check(spaced.tags == listOf("synthetic-a", "synthetic-b") && spaced.make == "Synthetic" &&
                spaced.licensePlate == "TEST-SPC") { "Spaces (a null tag is not a tag): $spaced" }
            for (name in listOf("readback-vehicles-after-add", "readback-vehicles-web-before", "readback-vehicles-fields",
                    "readback-vehicles-spaces", "readback-driver-vehicles"))
                ResponseFields(name).objects(list(name)).forEach { VehicleWriteRules.snapshot(it) }
        }

        case("a vehicle field missing or wrongly typed is unreadable, never a default; one LubeLink can't send back is not editable") {
            val keys = listOf("id", "year", "make", "model", "vehicleIdentifier", "licensePlate", "isDiesel", "isElectric",
                "useHours", "odometerOptional", "tags", "extraFields")
            val wrong = mutableListOf<String>()
            fun expectUnreadable(label: String, edit: (JSONObject) -> Unit) {
                val raw = JSONObject(row("readback-vehicles-after-add", addedLoader).toString()).also(edit)
                val e = runCatching { VehicleWriteRules.snapshot(raw) }.exceptionOrNull()
                if (e !is UnreadableResponseException) wrong += "$label: ${e ?: "read"}"
            }
            keys.forEach { key -> expectUnreadable("$key missing") { it.remove(key) } }
            expectUnreadable("year as text") { it.put("year", "twenty") }
            expectUnreadable("isDiesel as a number") { it.put("isDiesel", 1) }
            expectUnreadable("tags not a list") { it.put("tags", "synthetic-farm") }
            expectUnreadable("a tag that is a number") { it.put("tags", JSONArray().put(7)) }
            expectUnreadable("a custom field without its type") { it.put("extraFields",
                JSONArray().put(JSONObject().put("name", "Asset Tag").put("value", "DEMO-07").put("isRequired", false))) }
            check(wrong.isEmpty()) { wrong.joinToString("; ") }
            fun notEditable(label: String, edit: (JSONObject) -> Unit) {
                val raw = JSONObject(row("readback-vehicles-after-add", addedLoader).toString()).also(edit)
                check(runCatching { VehicleWriteRules.snapshot(raw) }.exceptionOrNull() is VehicleNotEditableException) { label }
            }
            notEditable("a tag with a space") { it.put("tags", JSONArray().put("two words")) }
            notEditable("two custom fields with one name") { it.put("extraFields", JSONArray()
                .put(JSONObject().put("name", "Asset Tag").put("value", "A").put("fieldType", 0).put("isRequired", false))
                .put(JSONObject().put("name", "Asset Tag").put("value", "B").put("fieldType", 0).put("isRequired", false))) }
            notEditable("identified by a field it doesn't have") { it.put("vehicleIdentifier", "Gone Field") }
            notEditable("identified by a Number field (shown read-only, so its value could never be entered)") {
                it.put("vehicleIdentifier", "Unit No").put("extraFields", JSONArray()
                    .put(JSONObject().put("name", "Unit No").put("value", "7").put("fieldType", 1).put("isRequired", false))) }
        }

        case("the vehicle custom field setup: text fields offered, others not; no group is none; a malformed entry fails") {
            check(configured.map { Triple(it.name, it.isText, it.isRequired) } == listOf(Triple("Asset Tag", true, false),
                Triple("Barn", true, false), Triple("Seats", false, false))) { "Configured: $configured" }
            check(VehicleWriteRules.identifierChoices(configured) == listOf("LicensePlate", "Asset Tag", "Barn"))
            check(VehicleWriteRules.configuredFields(JSONArray().put(JSONObject().put("recordType", "ServiceRecord")
                .put("extraFields", JSONArray()))).isEmpty())
            val noRequired = JSONArray().put(JSONObject().put("recordType", "VehicleRecord").put("extraFields",
                JSONArray().put(JSONObject().put("name", "Barn").put("fieldType", "Text"))))
            check(runCatching { VehicleWriteRules.configuredFields(noRequired) }.exceptionOrNull() is UnreadableResponseException)
            check(VehicleWriteRules.addUnavailable(listOf(ConfiguredVehicleField("Seats", false, true))) != null)
            // A required text field named "LicensePlate" is never offered (it would read back as the plate), so Add
            // could never fill it: Add is unavailable rather than stuck on "Enter LicensePlate."
            check(VehicleWriteRules.addUnavailable(listOf(ConfiguredVehicleField("LicensePlate", true, true))) != null)
            check(VehicleWriteRules.addUnavailable(listOf(ConfiguredVehicleField("LicensePlate", true, false))) == null)
            check(VehicleWriteRules.identifierChoices(listOf(ConfiguredVehicleField("LicensePlate", true, false))) == listOf("LicensePlate"))
            server.queue("GET", "/api/extrafields", "readback-extrafields-vehicle")
            check(editor.loadVehicleFields() == configured) { "loaded through the Editor client" }
            // The baseline setup, before any vehicle field was set up, has no VehicleRecord group: none, not an error.
            check(editor.loadVehicleFields().isEmpty()) { "the baseline capture" }
        }

        case("add a plate car and a custom-identifier machine: the captured bodies, the IDs, read back as sent") {
            for ((draft, body, id) in listOf(Triple(plateCar, plateBody, addedPlate), Triple(loader, loaderBody, addedLoader))) {
                server.reset()
                server.queue("GET", "/api/extrafields", "readback-extrafields-vehicle") // the setup, read again before an add
                server.queue("GET", v, "vehicles")
                server.queue("POST", "$v/add", if (id == addedPlate) "write-vehicle-add" else "write-vehicle-add-custom")
                server.queue("GET", v, "readback-vehicles-after-add")
                check(editor.addVehicle(draft, configured) == VehicleId(id))
                sameBody(sent("POST"), body)
                check(requests("POST").size == 1)
            }
        }

        case("add with surrounding spaces and repeated tags: sent trimmed and normalised, so the stored vehicle matches") {
            val id = addedId("write-vehicle-add-spaces")
            server.queue("GET", "/api/extrafields", "readback-extrafields-vehicle") // the setup, read again before an add
            server.queue("GET", v, "vehicles")
            server.queue("POST", "$v/add", "write-vehicle-add-spaces")
            server.queue("GET", v, "readback-vehicles-spaces")
            val draft = VehicleDraft.empty().copy(year = "2017", make = " Synthetic ", model = "  Spaced Van ",
                licensePlate = " TEST-SPC ", tags = "synthetic-a  synthetic-a synthetic-b ", fieldValues = mapOf("Barn" to " North Shed "))
            check(editor.addVehicle(draft, configured) == VehicleId(id))
            val body = sent("POST")
            check(body.opt("make") == "Synthetic" && body.opt("model") == "Spaced Van" && body.opt("licensePlate") == "TEST-SPC" &&
                body.opt("tags") == "synthetic-a synthetic-b") { "Sent: $body" }
        }

        case("add refusals are definite with LubeLink's wording, and nothing is read back or resent") {
            val forms = mutableListOf("error-vehicle-add-empty", "error-vehicle-add-identifier", "error-vehicle-add-plate",
                "error-vehicle-add-fuel", "error-wrong-key")
            val viewerRefused = server.body("error-vehicle-add-viewer").contains("\"success\": false") ||
                server.body("error-vehicle-add-viewer").contains("\"success\":false")
            // On 1.7.3 a Viewer key's add succeeds (captured): the app adds only with the Editor key.
            if (viewerRefused) forms += "error-vehicle-add-viewer"
            for (form in forms) {
                server.reset()
                server.queue("GET", "/api/extrafields", "readback-extrafields-vehicle") // the setup, read again before an add
                server.queue("GET", v, "vehicles")
                server.queue("POST", "$v/add", form)
                val e = failure { editor.addVehicle(plateCar, configured) }
                check(e is VehicleRefusedException) { "$form: ${e.javaClass.simpleName}: ${e.message}" }
                val want = when (form) {
                    "error-vehicle-add-viewer" -> "Editor key doesn't have permission"
                    "error-wrong-key" -> "did not accept the Editor key"
                    else -> "didn't accept these details"
                }
                check(e.message!!.contains(want)) { "$form wording: ${e.message}" }
                check(requests("GET").size == 2 && requests("POST").size == 1) { "$form requests: ${server.log()}" }
            }
            // 1.7.3 lets a Viewer key add a vehicle (captured as a 200 success). LubeLink adds only with the Editor key
            // it checked, so it never relies on this; the capture is checked to be what the contract says.
            if (!viewerRefused) check(JSONObject(server.body("error-vehicle-add-viewer")).opt("success") == true) {
                "the 1.7.3 Viewer add capture is neither a refusal nor a success" }
            println("  (Viewer add refused here: $viewerRefused)")
        }

        case("after an add is sent, every failure is uncertain, once: a changed, missing, failed or unreadable read-back, an unconfirming or odd answer") {
            val after = "readback-vehicles-after-add"
            val forms = listOf<Pair<String, () -> Unit>>(
                "read-back differs (another model)" to { server.queueRaw("GET", v, 200, "application/json",
                    changed(after, addedPlate) { it.put("model", "Hatch II") }) },
                "read-back lost a tag" to { server.queueRaw("GET", v, 200, "application/json",
                    changed(after, addedPlate) { it.put("tags", JSONArray()) }) },
                "read-back without the vehicle" to { server.queue("GET", v, "vehicles") },
                "read-back fails (500)" to { server.queueRaw("GET", v, 500, "application/json", "{}") },
                "read-back not JSON" to { server.queueRaw("GET", v, 200, "application/json", "[{") },
                "read-back row missing a field" to { server.queueRaw("GET", v, 200, "application/json",
                    changed(after, addedPlate) { it.remove("vehicleIdentifier") }) },
                "read-back has the vehicle twice" to { server.queueRaw("GET", v, 200, "application/json",
                    JSONArray(server.body(after)).put(row(after, addedPlate)).toString()) })
            for ((label, readBack) in forms) {
                server.reset()
                server.queue("GET", "/api/extrafields", "readback-extrafields-vehicle") // the setup, read again before an add
                server.queue("GET", v, "vehicles")
                server.queue("POST", "$v/add", "write-vehicle-add")
                readBack()
                val e = failure { editor.addVehicle(plateCar, configured) }
                check(e is VehicleWriteUncertainException && e.vehicleId == VehicleId(addedPlate) &&
                    e.idsBefore == VehicleWriteRules.ids(list("vehicles"), "vehicles")) { "$label: ${e.javaClass.simpleName}: ${e.message}" }
                check(requests("POST").size == 1) { "$label: POST sent ${requests("POST").size} times" }
            }
            for ((label, status, type, body) in listOf(
                    listOf("success false at 200", 200, "application/json", """{"success":false,"message":"x"}"""),
                    listOf("no vehicle ID", 200, "application/json", """{"success":true,"message":"Vehicle Added"}"""),
                    listOf("a fractional vehicle ID", 200, "application/json", """{"success":true,"additionalData":{"vehicleId":4.5}}"""),
                    listOf("a 400 page that is not LubeLogger's refusal", 400, "text/html", "<html>Bad Request</html>"),
                    listOf("a 404", 404, "application/json", "{}"),
                    listOf("a 400 shaped like a refusal, success as text", 400, "application/json", """{"success":"false","message":"Access Denied"}"""),
                    listOf("a 403 refusal sent as plain text", 403, "text/plain", """{"success":false,"message":"Access Denied"}"""),
                    listOf("a 400 refusal without a message", 400, "application/json", """{"success":false}"""))) {
                server.reset()
                server.queue("GET", "/api/extrafields", "readback-extrafields-vehicle") // the setup, read again before an add
                server.queue("GET", v, "vehicles")
                server.queueRaw("POST", "$v/add", status as Int, type as String, body as String)
                val e = failure { editor.addVehicle(plateCar, configured) }
                check(e is VehicleWriteUncertainException && e.vehicleId == null) { "$label: ${e.javaClass.simpleName}: ${e.message}" }
                check(requests("POST").size == 1 && requests("GET").size == 2) { "$label: ${server.log()}" }
            }
        }

        case("a failed read before an add is definite and sends nothing; invalid input sends nothing") {
            server.queue("GET", "/api/extrafields", "readback-extrafields-vehicle") // the setup, read again before an add
            server.queueRaw("GET", v, 500, "application/json", "{}")
            val e = failure { editor.addVehicle(plateCar, configured) }
            check(e !is LubeLoggerEditorApi.WriteUncertainException && e is LubeLoggerEditorApi.EditorApiException) { "$e" }
            for (bad in listOf(plateCar.copy(year = "20x2"), plateCar.copy(make = " "), plateCar.copy(model = ""),
                    plateCar.copy(licensePlate = ""), loader.copy(fieldValues = mapOf("Barn" to "North")),
                    plateCar.copy(identifier = "Seats"))) {
                check(failure { editor.addVehicle(bad, configured) } is IllegalArgumentException) { "accepted $bad" }
            }
            val required = configured.map { if (it.name == "Barn") it.copy(isRequired = true) else it }
            check(failure { editor.addVehicle(plateCar, required) } is IllegalArgumentException) { "an empty required field was accepted" }
            check(requests("POST").isEmpty()) { "POST sent: ${server.log()}" }
        }

        case("edit the custom-identifier machine: the whole stored body is sent with only the model changed, and read back") {
            val original = snap("readback-vehicles-after-add", addedLoader)
            server.queue("GET", v, "readback-vehicles-after-add")
            server.queue("PUT", "$v/update", "write-vehicle-update")
            server.queue("GET", v, "readback-vehicles-after-update")
            check(editor.updateVehicle(original, VehicleDraft.of(original).copy(model = "Loader II")) == EditOutcome.SAVED)
            sameBody(sent("PUT"), loaderUpdate.replace("\"id\":5", "\"id\":$addedLoader"))
        }

        case("edit a vehicle whose purchase, sale, map and odometer details were set on the web page: they are kept and checked") {
            val id = idWhere("readback-vehicles-web-before", "Sedan")
            val original = snap("readback-vehicles-web-before", id)
            server.queue("GET", v, "readback-vehicles-web-before")
            server.queue("PUT", "$v/update", "write-vehicle-update-web")
            server.queue("GET", v, "readback-vehicles-web-after")
            check(editor.updateVehicle(original, VehicleDraft.of(original).copy(model = "Sedan LX")) == EditOutcome.SAVED)
            sameBody(sent("PUT"), """{"id":$id,"year":2018,"make":"Synthetic","model":"Sedan LX","identifier":"LicensePlate","licensePlate":"TEST-WEB","fuelType":"Gasoline","useEngineHours":false,"odometerOptional":false,"tags":"synthetic-web","extraFields":[]}""")
            for ((label, edit) in listOf<Pair<String, (JSONObject) -> Unit>>(
                    "purchase date changed" to { it.put("purchaseDate", "2018-05-02") },
                    "map location cleared" to { it.put("mapLocation", "") },
                    "odometer adjustment off" to { it.put("hasOdometerAdjustment", false) },
                    "photo changed" to { it.put("imageLocation", "/images/other.png") })) {
                server.reset()
                server.queue("GET", v, "readback-vehicles-web-before")
                server.queue("PUT", "$v/update", "write-vehicle-update-web")
                server.queueRaw("GET", v, 200, "application/json", changed("readback-vehicles-web-after", id, edit))
                uncertain(failure { editor.updateVehicle(original, VehicleDraft.of(original).copy(model = "Sedan LX")) }, id)
            }
        }

        case("an edit whose read-back differs is uncertain: the captured partial edit that erased tags, a fuel flag added") {
            val original = snap("readback-vehicles-after-add", addedPlate)
            server.queue("GET", v, "readback-vehicles-after-add")
            server.queue("PUT", "$v/update", "write-vehicle-update")
            server.queue("GET", v, "readback-vehicles-after-update") // vehicle 4 as the partial edit left it: no tags
            uncertain(failure { editor.updateVehicle(original, VehicleDraft.of(original).copy(year = "2022", model = "Hatch")
                .copy(licensePlate = "TEST-AD2")) }, addedPlate)
            server.reset()
            val ev = snap("readback-vehicles-after-add", 2)
            server.queue("GET", v, "readback-vehicles-after-add")
            server.queue("PUT", "$v/update", "write-vehicle-update")
            server.queueRaw("GET", v, 200, "application/json", changed("readback-vehicles-after-add", 2) {
                it.put("model", "Volt LT"); it.put("isDiesel", true) })
            uncertain(failure { editor.updateVehicle(ev, VehicleDraft.of(ev).copy(model = "Volt LT")) }, 2)
            check(requests("PUT").size == 1)
        }

        case("fuel on Edit: every flag state, and a vehicle with both flags, is sent the label that changes nothing (captured)") {
            val same = mapOf(1 to "Diesel", 2 to "Electric", 3 to "Gasoline")
            for ((id, label) in same) {
                // Before: the vehicle as last read before the write; after: the read-back once its own label was sent.
                val before = snap("readback-vehicles-after-update", id)
                check(VehicleWriteRules.updateBody(before, VehicleDraft.of(before)).opt("fuelType") == label) { "vehicle $id" }
                check(VehicleWriteRules.stored(snap("readback-vehicles-fuel-same", id),
                    VehicleWriteRules.expectedEdit(before, VehicleDraft.of(before)))) { "vehicle $id changed by its own label" }
                // And a mismatched label would be noticed: the other flag state never matches.
                check(!VehicleWriteRules.stored(snap("readback-vehicles-fuel-same", id), VehicleWriteRules.expectedEdit(
                    before.copy(isDiesel = !before.isDiesel), VehicleDraft.of(before)))) { "vehicle $id: a flag change passed" }
            }
            // A both-flag vehicle sent each label in turn (Gasoline first, the label Edit sends): every write leaves it as
            // it was before that write.
            val order = listOf("Gasoline", "Diesel", "Electric")
            val both = snap("readback-vehicles-fuel-both-Gasoline", 2)
            check(both.isDiesel && both.isElectric)
            check(VehicleWriteRules.updateBody(both, VehicleDraft.of(both)).opt("fuelType") == "Gasoline")
            for ((previous, label) in order.zipWithNext()) {
                val before = snap("readback-vehicles-fuel-both-$previous", 2)
                check(VehicleWriteRules.stored(snap("readback-vehicles-fuel-both-$label", 2),
                    VehicleWriteRules.expectedEdit(before, VehicleDraft.of(before)))) { "both flags after $label" }
            }
        }

        case("an edit that changes nothing sends nothing; a vehicle changed since it was opened, or gone, sends nothing") {
            val original = snap("readback-vehicles-after-add", addedLoader)
            check(editor.updateVehicle(original, VehicleDraft.of(original)) == EditOutcome.NOTHING_TO_SAVE)
            check(editor.updateVehicle(original, VehicleDraft.of(original).copy(tags = "synthetic-utility  synthetic-farm ")) ==
                EditOutcome.NOTHING_TO_SAVE)
            check(server.log().isEmpty()) { "${server.log()}" }
            server.queue("GET", v, "readback-vehicles-after-update") // the model is Loader II there
            val e = failure { editor.updateVehicle(original, VehicleDraft.of(original).copy(model = "Loader III")) }
            check(e is LubeLoggerEditorApi.EditorApiException && e !is LubeLoggerEditorApi.WriteUncertainException &&
                e.message!!.contains("changed in LubeLogger")) { "$e" }
            server.queue("GET", v, "vehicles")
            check(failure { editor.updateVehicle(original, VehicleDraft.of(original).copy(model = "Loader III")) }
                .let { it is LubeLoggerEditorApi.EditorApiException && it !is LubeLoggerEditorApi.WriteUncertainException })
            check(requests("PUT").isEmpty()) { "${server.log()}" }
        }

        case("edit refusals are definite with LubeLink's wording; read-only fields and an emptied required field send nothing") {
            val original = snap("readback-vehicles-after-add", addedLoader)
            for ((form, want) in listOf("error-vehicle-update-missing" to "no longer in LubeLogger",
                    "error-vehicle-update-noaccess" to "doesn't have access to this vehicle")) {
                server.reset()
                server.queue("GET", v, "readback-vehicles-after-add")
                server.queue("PUT", "$v/update", form)
                val e = failure { editor.updateVehicle(original, VehicleDraft.of(original).copy(model = "Loader II")) }
                check(e is VehicleRefusedException && e.message!!.contains(want)) { "$form: $e" }
            }
            server.reset()
            val draft = VehicleDraft.of(original)
            for (bad in listOf(draft.copy(fuel = VehicleFuel.GASOLINE), draft.copy(useHours = false),
                    draft.copy(odometerOptional = false), draft.copy(identifier = "LicensePlate", licensePlate = "TEST-X"),
                    draft.copy(fieldValues = draft.fieldValues + ("Asset Tag" to "")), draft.copy(year = "")))
                check(failure { editor.updateVehicle(original, bad) } is IllegalArgumentException) { "accepted $bad" }
            val required = original.copy(extraFields = original.extraFields.map { if (it.name == "Barn") it.copy(isRequired = true) else it })
            check(failure { editor.updateVehicle(required, VehicleDraft.of(required).copy(fieldValues =
                mapOf("Asset Tag" to "DEMO-07", "Barn" to ""))) } is IllegalArgumentException)
            val alreadyEmpty = required.copy(extraFields = required.extraFields.map { if (it.name == "Barn") it.copy(value = null) else it })
            check(VehicleWriteRules.validateEdit(alreadyEmpty, VehicleDraft.of(alreadyEmpty).copy(model = "Loader II")) == null)
            check(server.log().isEmpty()) { "${server.log()}" }
        }

        case("non-text custom fields are sent back exactly; an empty optional field is sent empty and reads back as unset") {
            val id = idWhere("readback-vehicles-fields", "Trailer")
            val s = snap("readback-vehicles-fields", id)
            val body = VehicleWriteRules.updateBody(s, VehicleDraft.of(s).copy(model = "Trailer XL"))
            check(body.opt("extraFields").toString() == """[{"name":"Asset Tag","value":"DEMO-08","fieldType":0,"isRequired":false},{"name":"Barn","value":"","fieldType":0,"isRequired":false},{"name":"Seats","value":"23","fieldType":1,"isRequired":false}]""") {
                "Sent: ${body.opt("extraFields")}" }
            check(VehicleDraft.of(s).fieldValues.keys == setOf("Asset Tag", "Barn"))
        }

        case("delete: confirmed by LubeLogger, then absent from the list; one DELETE") {
            val shownCar = shown("readback-vehicles-after-update", addedPlate)
            server.queue("GET", v, "readback-vehicles-after-update")
            val plan = manager.prepareVehicleDelete(shownCar)
            server.queue("GET", v, "readback-vehicles-after-update")
            server.queue("DELETE", "$v/delete?id=$addedPlate", "write-vehicle-delete")
            server.queue("GET", v, "readback-vehicles-after-delete")
            manager.deleteVehicle(plan)
            check(requests("DELETE").size == 1)
        }

        case("delete: only success then absence is deleted; a refusal is definite only while the vehicle is listed") {
            val shownCar = shown("readback-vehicles-after-update", addedPlate)
            val path = "$v/delete?id=$addedPlate"
            server.queue("GET", v, "readback-vehicles-after-update")
            val plan = manager.prepareVehicleDelete(shownCar)
            fun attempt(reply: () -> Unit, after: (() -> Unit)?): Throwable? {
                server.reset()
                server.queue("GET", v, "readback-vehicles-after-update")
                reply()
                after?.invoke()
                return runCatching { runBlocking { manager.deleteVehicle(plan) } }.exceptionOrNull()
            }
            val absent = { server.queue("GET", v, "readback-vehicles-after-delete") }
            val present = { server.queue("GET", v, "readback-vehicles-after-update") }
            val rows = listOf<Triple<String, Throwable?, String>>(
                Triple("success:false at 200, vehicle gone", attempt({ server.queueRaw("DELETE", path, 200, "application/json",
                    """{"success":false,"message":"Vehicle Deleted"}""") }, null), "uncertain"),
                Triple("400 Invalid Vehicle Id, vehicle gone", attempt({ server.queue("DELETE", path, "error-vehicle-delete-again") }, absent), "uncertain"),
                Triple("400 Invalid Vehicle Id, vehicle still there", attempt({ server.queue("DELETE", path, "error-vehicle-delete-missing") }, present), "refused"),
                Triple("403 Editor key, vehicle still there", attempt({ server.queue("DELETE", path, "error-vehicle-delete-editor") }, present), "refused:permission"),
                Triple("403 no access, vehicle still there", attempt({ server.queue("DELETE", path, "error-vehicle-delete-noaccess") }, present), "refused:access"),
                Triple("403 no access, vehicle gone (a second DELETE)", attempt({ server.queue("DELETE", path, "error-vehicle-delete-noaccess") }, absent), "uncertain"),
                Triple("a refusal, then the check fails", attempt({ server.queue("DELETE", path, "error-vehicle-delete-missing") },
                    { server.queueRaw("GET", v, 500, "application/json", "{}") }), "uncertain"),
                Triple("200 not JSON", attempt({ server.queueRaw("DELETE", path, 200, "text/html", "<html></html>") }, null), "uncertain"),
                Triple("200 empty", attempt({ server.queueRaw("DELETE", path, 200, "application/json", "") }, null), "uncertain"),
                Triple("success, still listed", attempt({ server.queue("DELETE", path, "write-vehicle-delete") }, present), "uncertain"),
                Triple("success, the check fails", attempt({ server.queue("DELETE", path, "write-vehicle-delete") },
                    { server.queueRaw("GET", v, 500, "application/json", "{}") }), "uncertain"),
                Triple("success, the check is unreadable", attempt({ server.queue("DELETE", path, "write-vehicle-delete") },
                    { server.queueRaw("GET", v, 200, "application/json", "[7]") }), "uncertain"))
            val wrong = rows.filterNot { (_, e, want) -> when {
                want == "uncertain" -> e is VehicleWriteUncertainException && e.vehicleId == VehicleId(addedPlate)
                want == "refused" -> e is VehicleRefusedException &&
                    e.message == "LubeLogger did not delete this vehicle. Nothing was changed."
                want == "refused:permission" -> e is VehicleRefusedException && e.message!!.contains("Manager key doesn't have permission")
                else -> e is VehicleRefusedException && e.message!!.contains("doesn't have access")
            } }.map { (label, e, want) -> "$label: expected $want, got ${e?.javaClass?.simpleName}: ${e?.message}" }
            check(wrong.isEmpty()) { wrong.joinToString("; ") }
        }

        case("delete sends nothing when the vehicle changed since the dialog opened, or is gone") {
            val shownCar = shown("readback-vehicles-after-add", addedLoader)
            server.queue("GET", v, "readback-vehicles-after-add")
            val plan = manager.prepareVehicleDelete(shownCar)
            server.queue("GET", v, "readback-vehicles-after-update") // the Loader was edited (Loader II)
            check(failure { manager.deleteVehicle(plan) } is LubeLoggerManagerApi.ManagerException)
            server.queueRaw("GET", v, 200, "application/json", changed("readback-vehicles-after-add", addedLoader) {
                it.put("tags", JSONArray().put("synthetic-farm")) })
            check(failure { manager.deleteVehicle(plan) } is LubeLoggerManagerApi.ManagerException)
            server.queue("GET", v, "vehicles")
            check(failure { manager.deleteVehicle(plan) } is LubeLoggerManagerApi.ManagerException)
            check(requests("DELETE").isEmpty()) { "${server.log()}" }
        }

        case("an ordinary user's keys: the add is listed for that user; another user's vehicle is refused with LubeLink's wording") {
            check(ResponseFields("whoami").identity(JSONObject(server.body("whoami-driver-editor")), "username") ==
                ResponseFields("whoami").identity(JSONObject(server.body("whoami-driver-manager")), "username"))
            val mine = addedId("user-vehicle-add")
            check(VehicleWriteRules.row(list("readback-driver-vehicles"), VehicleId(mine), "driver") != null)
            check(VehicleWriteRules.ids(list("readback-driver-vehicles-after-delete"), "driver").isEmpty())
            for (form in listOf("error-vehicle-update-noaccess", "error-vehicle-delete-noaccess"))
                check(VehicleWriteRules.refusal(403, VehicleWriteRules.refusalMessage(server.body(form).toByteArray(), "application/json; charset=utf-8"), "Manager key") ==
                    "Your LubeLogger account doesn't have access to this vehicle. Nothing was changed.") { form }
        }

        case("local settings are cleared for the vehicle ID only after LubeLogger confirmed the write; a failed clear is uncertain") {
            val forgotten = mutableListOf<VehicleId>()
            fun gateways(outcome: Throwable?) = object : VehicleEditorGateway, VehicleDeleteGateway {
                override suspend fun loadVehicleFields() = configured
                override suspend fun addVehicle(draft: VehicleDraft, configured: List<ConfiguredVehicleField>): VehicleId {
                    outcome?.let { throw it }; return VehicleId(9) }
                override suspend fun loadEditableVehicle(vehicle: Vehicle) = error("not used")
                override suspend fun updateVehicle(original: VehicleWriteSnapshot, draft: VehicleDraft) = error("not used")
                override suspend fun prepareVehicleDelete(vehicle: Vehicle) = error("not used")
                override suspend fun deleteVehicle(plan: VehicleDeletePlan) { outcome?.let { throw it } }
            }
            val plan = VehicleDeletePlan(shown("readback-vehicles-after-add", addedPlate), "signature")
            val remember = { id: VehicleId -> forgotten += id; true }
            check(VehicleWriteOperations.add(gateways(null), plateCar, configured, remember) == VehicleId(9))
            VehicleWriteOperations.delete(gateways(null), plan, remember)
            check(forgotten == listOf(VehicleId(9), VehicleId(addedPlate))) { "cleared: $forgotten" }
            for (outcome in listOf(VehicleWriteUncertainException("lost", VehicleId(9)), VehicleRefusedException("no", 403),
                    LubeLoggerEditorApi.EditorApiException("nothing sent"))) {
                forgotten.clear()
                check(runCatching { VehicleWriteOperations.add(gateways(outcome), plateCar, configured, remember) }
                    .exceptionOrNull() === outcome)
                check(runCatching { VehicleWriteOperations.delete(gateways(outcome), plan, remember) }.exceptionOrNull() === outcome)
                check(forgotten.isEmpty()) { "cleared after ${outcome.javaClass.simpleName}: $forgotten" }
            }
            for (failing in listOf({ _: VehicleId -> false }, { _: VehicleId -> throw IllegalStateException("disk") })) {
                uncertain(failure { VehicleWriteOperations.add(gateways(null), plateCar, configured, failing) }, 9)
                uncertain(failure { VehicleWriteOperations.delete(gateways(null), plan, failing) }, addedPlate)
            }
        }

        case("refusal wording: LubeLink's own for the captured messages; another message is labelled as LubeLogger's") {
            check(VehicleWriteRules.refusal(400, "Something new happened", "Editor key") ==
                "LubeLogger refused it. LubeLogger said: \"Something new happened\"")
            check(VehicleWriteRules.refusal(400, null, "Editor key").contains("HTTP 400"))
            check(VehicleWriteRules.refusalMessage("""{"success":true,"message":"Vehicle Added"}""".toByteArray(), "application/json; charset=utf-8") == null)
            check(VehicleWriteRules.refusalMessage("<html>".toByteArray(), "text/html") == null)
            // Only the exact shape is a refusal: boolean false, text that is not blank, sent as JSON.
            check(VehicleWriteRules.refusalMessage("""{"success":false,"message":"Access Denied"}""".toByteArray(), "application/json; charset=utf-8") == "Access Denied")
            for ((type, body) in listOf("application/json; charset=utf-8" to """{"success":"false","message":"Access Denied"}""",
                    "application/json; charset=utf-8" to """{"success":false,"message":42}""", "application/json; charset=utf-8" to """{"success":false}""",
                    "application/json; charset=utf-8" to """{"success":false,"message":""}""", "text/plain" to """{"success":false,"message":"Access Denied"}""",
                    null to """{"success":false,"message":"Access Denied"}"""))
                check(VehicleWriteRules.refusalMessage(body.toByteArray(), type) == null) { "$type $body read as a refusal" }
        }

        // Malformed and contradictory answers, and changes while a form is open: each must fail closed.

        case("a custom field entry without its value member is unreadable on load, before an edit and after it, never an empty value") {
            val after = "readback-vehicles-after-add"
            val noValue = changed(after, addedLoader) { r -> r.optJSONArray("extraFields")!!.optJSONObject(1)!!.remove("value") }
            val raw = VehicleWriteRules.row(JSONArray(noValue), VehicleId(addedLoader), "edited")!!
            check(runCatching { VehicleWriteRules.snapshot(raw) }.exceptionOrNull() is UnreadableResponseException) {
                "a missing value member was read as a value" }
            val nullValue = changed(after, addedLoader) { r -> r.optJSONArray("extraFields")!!.optJSONObject(1)!!.put("value", org.json.JsonNull) }
            check(VehicleWriteRules.snapshot(VehicleWriteRules.row(JSONArray(nullValue), VehicleId(addedLoader), "null")!!)
                .extraFields[1].value == null) { "an explicit null value is LubeLogger's unset value" }
            val original = snap(after, addedLoader)
            server.queueRaw("GET", v, 200, "application/json", noValue)
            check(failure { editor.updateVehicle(original, VehicleDraft.of(original).copy(model = "Loader II")) }
                .let { it is LubeLoggerEditorApi.EditorApiException && it !is LubeLoggerEditorApi.WriteUncertainException }) { "preflight" }
            check(requests("PUT").isEmpty()) { "PUT sent after an unreadable preflight: ${server.log()}" }
            server.reset()
            server.queue("GET", v, after)
            server.queue("PUT", "$v/update", "write-vehicle-update")
            server.queueRaw("GET", v, 200, "application/json",
                changed("readback-vehicles-after-update", addedLoader) { r -> r.optJSONArray("extraFields")!!.optJSONObject(1)!!.remove("value") })
            uncertain(failure { editor.updateVehicle(original, VehicleDraft.of(original).copy(model = "Loader II")) }, addedLoader)
            check(requests("PUT").size == 1)
            server.reset()
            server.queueRaw("GET", v, 200, "application/json", noValue)
            check(runCatching { editor.loadEditableVehicle(shown(after, addedLoader)) }.exceptionOrNull() is UnreadableResponseException) { "load" }
        }

        case("an add whose answer names a vehicle already listed before it was sent is uncertain, and nothing is cleared") {
            val after = "readback-vehicles-after-add"
            server.queue("GET", "/api/extrafields", "readback-extrafields-vehicle") // the setup, read again before an add
            server.queue("GET", v, after) // the identical plate car is already listed
            server.queueRaw("POST", "$v/add", 200, "application/json",
                """{"success":true,"message":"Vehicle Added","additionalData":{"vehicleId":$addedPlate}}""")
            server.queue("GET", v, after)
            val e = failure { editor.addVehicle(plateCar, configured) }
            check(e is VehicleWriteUncertainException && e.vehicleId == null) { "${e.javaClass.simpleName}: ${e.message}" }
            // One POST; the queued read-back is never needed: an already listed ID is refused before it.
            check(requests("POST").size == 1 && requests("GET").size == 2) { "${server.log()}" }
            val cleared = mutableListOf<VehicleId>()
            val gateway = object : VehicleEditorGateway {
                override suspend fun loadVehicleFields() = configured
                override suspend fun addVehicle(draft: VehicleDraft, configured: List<ConfiguredVehicleField>) = editor.addVehicle(draft, configured)
                override suspend fun loadEditableVehicle(vehicle: Vehicle) = error("not used")
                override suspend fun updateVehicle(original: VehicleWriteSnapshot, draft: VehicleDraft) = error("not used")
            }
            server.reset()
            server.queue("GET", "/api/extrafields", "readback-extrafields-vehicle") // the setup, read again before an add
            server.queue("GET", v, after)
            server.queueRaw("POST", "$v/add", 200, "application/json",
                """{"success":true,"message":"Vehicle Added","additionalData":{"vehicleId":$addedPlate}}""")
            server.queue("GET", v, after)
            uncertain(failure { VehicleWriteOperations.add(gateway, plateCar, configured) { cleared += it; true } })
            check(cleared.isEmpty()) { "cleared settings of an existing vehicle: $cleared" }
            server.reset()
        }

        case("vehicle ID lists with a zero, negative or repeated ID are unreadable, never proof of absence") {
            val base = list("readback-vehicles-after-add")
            for ((label, edit) in listOf<Pair<String, (JSONArray) -> Unit>>(
                    "an ID of 0" to { it.optJSONObject(0)!!.put("id", 0) },
                    "a negative ID" to { it.optJSONObject(0)!!.put("id", -3) },
                    "an ID listed twice" to { it.put(JSONObject(it.optJSONObject(0)!!.toString())) })) {
                val rows = JSONArray(base.toString()).also(edit)
                val other = (0 until rows.length()).map { rows.optJSONObject(it)!!.opt("id").toString().toInt() }.max() + 100
                check(runCatching { VehicleWriteRules.ids(rows, label) }.exceptionOrNull() is UnreadableResponseException) { "ids: $label" }
                check(runCatching { VehicleWriteRules.row(rows, VehicleId(other), label) }.exceptionOrNull() is UnreadableResponseException) {
                    "row: $label proved vehicle $other absent" }
            }
        }

        case("delete is prepared only from a readable identity; a malformed one sends nothing; a valid vehicle Edit refuses stays deletable") {
            val after = "readback-vehicles-after-add"
            val loaderShown = shown(after, addedLoader)
            val wrong = mutableListOf<String>()
            for ((label, edit) in listOf<Pair<String, (JSONObject) -> Unit>>(
                    "no vehicleIdentifier" to { it.remove("vehicleIdentifier") },
                    "vehicleIdentifier a number" to { it.put("vehicleIdentifier", 4) },
                    "the identifying entry without its value" to { it.optJSONArray("extraFields")!!.optJSONObject(0)!!.remove("value") },
                    "the identifying value a number" to { it.optJSONArray("extraFields")!!.optJSONObject(0)!!.put("value", 7) },
                    "an entry that is not an object" to { it.optJSONArray("extraFields")!!.put(3) },
                    "no licensePlate" to { it.remove("licensePlate") },
                    "no extraFields" to { it.remove("extraFields") })) {
                server.reset()
                server.queueRaw("GET", v, 200, "application/json", changed(after, addedLoader, edit))
                val e = runCatching { manager.prepareVehicleDelete(loaderShown) }
                if (e.isSuccess) wrong += "$label: prepared (identifier \"${e.getOrNull()?.identifier}\")"
            }
            check(wrong.isEmpty()) { wrong.joinToString("; ") }
            server.reset()
            // Identified by a Number field: Edit refuses it, delete must not.
            val numberId = changed(after, addedLoader) {
                it.put("vehicleIdentifier", "Unit No").put("extraFields", JSONArray()
                    .put(JSONObject().put("name", "Unit No").put("value", "7").put("fieldType", 1).put("isRequired", false))) }
            server.queueRaw("GET", v, 200, "application/json", numberId)
            check(manager.prepareVehicleDelete(loaderShown).identifier == "Unit No: 7")
            server.queue("GET", v, after)
            check(manager.prepareVehicleDelete(loaderShown).identifier == "Asset Tag: DEMO-07")
            check(requests("DELETE").isEmpty())
        }

        case("a delete answered by anything but LubeLogger's refusal (a redirect, an unreadable 4xx) is uncertain even while the vehicle is listed") {
            val shownCar = shown("readback-vehicles-after-update", addedPlate)
            val path = "$v/delete?id=$addedPlate"
            server.queue("GET", v, "readback-vehicles-after-update")
            val plan = manager.prepareVehicleDelete(shownCar)
            val wrong = mutableListOf<String>()
            for ((label, status, type, body) in listOf(
                    listOf("a 302 to a login page", 302, "text/html", "<html>Sign in</html>"),
                    listOf("a 400 HTML page", 400, "text/html", "<html>Bad Request</html>"),
                    listOf("a 403 without a body", 403, "application/json", ""),
                    listOf("a 404", 404, "application/json", "{}"),
                    listOf("a 400 success:true", 400, "application/json", """{"success":true}"""),
                    listOf("a 403 shaped like a refusal, success as text", 403, "application/json", """{"success":"false","message":"Access Denied"}"""),
                    listOf("a 403 refusal sent as plain text", 403, "text/plain", """{"success":false,"message":"Access Denied"}"""),
                    listOf("a 400 refusal whose message is a number", 400, "application/json", """{"success":false,"message":42}"""))) {
                server.reset()
                server.queue("GET", v, "readback-vehicles-after-update")
                server.queueRaw("DELETE", path, status as Int, type as String, body as String)
                server.queue("GET", v, "readback-vehicles-after-update")
                val e = runCatching { manager.deleteVehicle(plan) }.exceptionOrNull()
                if (!(e is VehicleWriteUncertainException && e.vehicleId == VehicleId(addedPlate)))
                    wrong += "$label: ${e?.javaClass?.simpleName}: ${e?.message}"
            }
            server.reset()
            check(wrong.isEmpty()) { wrong.joinToString("; ") }
        }

        case("a fractional field type in the vehicle field setup is unreadable; a whole number or a name is read") {
            fun setup(type: Any) = JSONArray().put(JSONObject().put("recordType", "VehicleRecord").put("extraFields",
                JSONArray().put(JSONObject().put("name", "Barn").put("fieldType", type).put("isRequired", false))))
            for (bad in listOf(0.5, 1.5, 0.0))
                check(runCatching { VehicleWriteRules.configuredFields(setup(bad)) }.exceptionOrNull() is UnreadableResponseException) { "accepted $bad" }
            check(VehicleWriteRules.configuredFields(setup(0)).single().isText)
            check(!VehicleWriteRules.configuredFields(setup(1)).single().isText)
            check(VehicleWriteRules.configuredFields(setup("Text")).single().isText)
        }

        case("an add rechecks the field setup before sending; a changed setup, or a typed value in a field no longer set up, sends nothing") {
            /** The captured setup with the vehicle group's entries changed. */
            fun setup(edit: (JSONObject) -> Unit): String {
                val groups = list("readback-extrafields-vehicle")
                for (i in 0 until groups.length()) groups.optJSONObject(i)!!.takeIf { it.opt("recordType") == "VehicleRecord" }?.let(edit)
                return groups.toString()
            }
            fun entries(group: JSONObject) = group.optJSONArray("extraFields")!!
            fun entry(entries: JSONArray, name: String): JSONObject =
                (0 until entries.length()).map { entries.optJSONObject(it)!! }.single { it.opt("name") == name }
            val wrong = mutableListOf<String>()
            for ((label, body) in listOf(
                    "Barn made required" to setup { entry(entries(it), "Barn").put("isRequired", true) },
                    "Barn removed" to setup { g -> val e = entries(g); val keep = JSONArray()
                        (0 until e.length()).map { e.optJSONObject(it)!! }.filter { it.opt("name") != "Barn" }.forEach { keep.put(it) }
                        g.put("extraFields", keep) },
                    "Seats now text" to setup { entry(entries(it), "Seats").put("fieldType", "Text") },
                    "a field added" to setup { entries(it).put(JSONObject().put("name", "Owner").put("fieldType", "Text").put("isRequired", false)) })) {
                server.reset()
                server.queueRaw("GET", "/api/extrafields", 200, "application/json", body)
                server.queue("GET", v, "vehicles")
                val e = runCatching { editor.addVehicle(loader, configured) }.exceptionOrNull()
                if (e !is VehicleFieldsChangedException || requests("POST").isNotEmpty()) wrong += "$label: ${e?.javaClass?.simpleName}: ${server.log()}"
            }
            server.reset()
            check(wrong.isEmpty()) { wrong.joinToString("; ") }
            server.queueRaw("GET", "/api/extrafields", 500, "application/json", "{}")
            check(failure { editor.addVehicle(loader, configured) }.let {
                it is LubeLoggerEditorApi.EditorApiException && it !is LubeLoggerEditorApi.WriteUncertainException }) { "a failed setup read" }
            check(requests("POST").isEmpty())
            // The same setup listed in another order is the same setup.
            check(VehicleWriteRules.sameSetup(configured.reversed(), configured))
            // A restored draft holding a value for a field the setup no longer has: refused until it is cleared.
            val withoutBarn = configured.filter { it.name != "Barn" }
            check(VehicleWriteRules.validateAdd(loader, withoutBarn)?.contains("\"Barn\" is no longer a text field") == true) {
                "${VehicleWriteRules.validateAdd(loader, withoutBarn)}" }
            check(VehicleWriteRules.validateAdd(loader.copy(fieldValues = loader.fieldValues + ("Barn" to "")), withoutBarn) == null)
            val retyped = configured.map { if (it.name == "Barn") it.copy(isText = false) else it }
            check(VehicleWriteRules.validateAdd(loader, retyped) != null) { "a value typed into a field now not text" }
            server.reset()
            check(failure { editor.addVehicle(loader, withoutBarn) } is IllegalArgumentException)
            check(server.log().isEmpty()) { "${server.log()}" }
        }

        case("the Edit baseline fingerprint tells apart snapshots a display string confused, and is fixed-size") {
            val base = snap("readback-vehicles-after-add", addedPlate)
            val a = base.copy(make = "A, model=B", model = "C")
            val b = base.copy(make = "A", model = "B, model=C")
            check(a != b)
            check(VehicleWriteRules.baselineFingerprint(a) != VehicleWriteRules.baselineFingerprint(b)) { "a delimiter collision" }
            check(VehicleWriteRules.baselineFingerprint(base) == VehicleWriteRules.baselineFingerprint(base.copy()))
            for ((label, other) in listOf("a tag split differently" to base.copy(tags = listOf("x y")).let { base.copy(tags = listOf("x", "y")) to it },
                    "null and empty custom value" to (base.copy(extraFields = listOf(VehicleExtraField("Barn", null, 0, false))) to
                        base.copy(extraFields = listOf(VehicleExtraField("Barn", "", 0, false)))),
                    "web-only details" to (base to base.copy(webOnly = base.webOnly + "x"))))
                check(VehicleWriteRules.baselineFingerprint(other.first) != VehicleWriteRules.baselineFingerprint(other.second)) { label }
            check(VehicleWriteRules.baselineFingerprint(base).length == 64)
        }

        case("an add never sends, nor expects back, a text custom field named like the plate identifier") {
            val withPlateField = configured + ConfiguredVehicleField("LicensePlate", true, false)
            val draft = plateCar.copy(fieldValues = mapOf("LicensePlate" to "HIDDEN-VALUE"))
            check(VehicleWriteRules.validateAdd(draft, withPlateField) == null)
            check(!VehicleWriteRules.addBody(draft, withPlateField).opt("extraFields").toString().contains("HIDDEN-VALUE")) {
                "${VehicleWriteRules.addBody(draft, withPlateField)}" }
            check(VehicleWriteRules.expectedAdd(draft, withPlateField, VehicleId(9)).extraFields.isEmpty())
        }
    }
    println("Vehicle replay (${args[1]}): $passed passed, ${failures.size} failed")
    check(failures.isEmpty()) { "Vehicle replay failed: $failures" }
}
