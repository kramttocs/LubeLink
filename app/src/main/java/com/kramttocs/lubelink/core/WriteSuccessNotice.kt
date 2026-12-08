package com.kramttocs.lubelink.core

/** Stable machine identity of a write; labels are only presentation. */
internal enum class WriteAction { ADD, EDIT, DELETE }

/**
 * What a write is, stored with the write marker so an interrupted write can be described after a restart. A record
 * write has its [kind]; a vehicle write has no kind and, once known, the vehicle's ID ([vehicleId]).
 * Stored as "ACTION:KIND", or "ACTION:VEHICLE" and "ACTION:VEHICLE:<id>". A build that does not know a code reads it
 * as unknown and keeps the lock, so the marker's format version stays 1.
 */
internal data class RecordWriteIntent(val action: WriteAction, val kind: RecordKind?, val vehicleId: VehicleId? = null) {
    init { require(kind == null || vehicleId == null) { "A record write names no vehicle ID here" } }
    val isVehicle: Boolean get() = kind == null

    fun persistedCode(): String = if (kind != null) "${action.name}:${kind.name}"
        else "${action.name}:$VEHICLE" + (vehicleId?.let { ":$it" } ?: "")

    companion object {
        private const val VEHICLE = "VEHICLE"
        fun vehicle(action: WriteAction, vehicleId: VehicleId? = null): RecordWriteIntent {
            require(vehicleId == null || vehicleId.isValid)
            return RecordWriteIntent(action, null, vehicleId)
        }

        fun fromPersistedCode(value: String?): RecordWriteIntent? {
            val parts = value?.split(':') ?: return null
            val action = WriteAction.entries.firstOrNull { it.name == parts[0] } ?: return null
            if (parts.size == 2 && parts[1] == VEHICLE) return vehicle(action)
            if (parts.size == 3 && parts[1] == VEHICLE) {
                // Only the form persistedCode writes: a positive Int in plain digits.
                val id = parts[2].toIntOrNull()?.takeIf { it.toString() == parts[2] }
                    ?.let(::VehicleId)?.takeIf { it.isValid } ?: return null
                return vehicle(action, id)
            }
            if (parts.size != 2) return null
            val kind = RecordKind.entries.firstOrNull { it.name == parts[1] } ?: return null
            return RecordWriteIntent(action, kind)
        }
    }
}

/** Short, non-sensitive feedback for a server-confirmed operation. */
internal object WriteSuccessNotice {
    fun message(intent: RecordWriteIntent): String =
        (intent.kind?.let { "${it.label} record " } ?: "Vehicle ") + when (intent.action) {
            WriteAction.ADD -> "added"
            WriteAction.EDIT -> "updated"
            WriteAction.DELETE -> "deleted"
        }
}
