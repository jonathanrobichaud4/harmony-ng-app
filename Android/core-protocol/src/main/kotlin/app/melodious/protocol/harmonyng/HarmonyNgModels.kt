package app.melodious.protocol.harmonyng

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/*
 * The parts of Harmony-NG's `devices.json` and `activities.json` the app reads, as
 * `GET /api/inventory` and `GET /api/activities` return them (harmony-ng docs/API.md 3.1, 4.1).
 * Each model keeps the object it was read from in [raw], so a save can send back what the app
 * does not edit.
 */

/** Default port of `hub_daemon`'s REST API and WebSocket. */
const val HARMONY_NG_PORT = 8089

/** `GET /health` / `GET /api/status` of a Harmony-NG hub. */
data class NgHubInfo(
    val service: String,
    val version: String,
    val hubName: String = "",
    val hubId: String = "",
    val authEnabled: Boolean = false,
    val role: String = "admin",
    val capabilities: Set<String> = emptySet(),
    val activityId: String = "-1",
    val state: Int = 0,
)

/** One step of an activity sequence or a device power sequence (docs/API.md 4.6). */
data class NgStep(
    /** `Command`, `BTCommand`, `Delay` or `Switched`. */
    val type: String,
    val deviceId: String = "",
    val command: String = "",
    /** ms after a command, or the length of a Delay step. */
    val delayMs: Int = 0,
    /** ms a Command step holds its key; null for a tap. */
    val holdMs: Int? = null,
    val raw: JsonObject = JsonObject(emptyMap()),
) {
    val isCommand: Boolean get() = type.equals("Command", ignoreCase = true)
    val isDelay: Boolean get() = type.equals("Delay", ignoreCase = true)

    fun toJson(): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        out["type"] = JsonPrimitive(type)
        if (deviceId.isNotEmpty() && !isDelay) out["deviceId"] = JsonPrimitive(deviceId)
        if (command.isNotEmpty() && !isDelay) out["command"] = JsonPrimitive(command)
        if (delayMs > 0 || isDelay) out["delay"] = JsonPrimitive(delayMs)
        holdMs?.takeIf { it > 0 }?.let { out["hold"] = JsonPrimitive(it) }
        return JsonObject(out)
    }

    companion object {
        fun command(deviceId: String, command: String, delayMs: Int = 0, holdMs: Int? = null) =
            NgStep("Command", deviceId = deviceId, command = command, delayMs = delayMs, holdMs = holdMs)

        fun delay(ms: Int) = NgStep("Delay", delayMs = ms)

        fun parse(element: JsonElement?): NgStep? {
            val obj = element as? JsonObject ?: return null
            val type = obj.text("type") ?: obj.text("Type") ?: return null
            return NgStep(
                type = type,
                deviceId = obj.text("deviceId").orEmpty(),
                command = obj.text("command").orEmpty(),
                delayMs = obj.int("delay") ?: obj.int("delayMs") ?: 0,
                holdMs = obj.int("hold")?.takeIf { it > 0 },
                raw = obj,
            )
        }

        fun parseList(element: JsonElement?): List<NgStep> =
            (element as? JsonArray).orEmpty().mapNotNull { parse(it) }
    }
}

data class NgCommand(
    val name: String,
    val keyCode: String = "",
    val id: String = "",
    val isMacro: Boolean = false,
    val raw: JsonObject = JsonObject(emptyMap()),
)

data class NgDevice(
    val id: String,
    val name: String,
    val manufacturer: String = "",
    val model: String = "",
    val type: String = "",
    val controlPort: Int? = null,
    val interKeyDelay: Int = 100,
    val interDeviceDelay: Int = 500,
    val pressMinRepeats: Int? = null,
    val powerOnDelay: Int = 1500,
    val isPowerAlwaysOn: Boolean = false,
    val powerOnSequence: List<NgStep> = emptyList(),
    val powerOffSequence: List<NgStep> = emptyList(),
    val commands: List<NgCommand> = emptyList(),
    val bdaddr: String = "",
    val plugin: String = "",
    val hideOnRemote: Boolean = false,
    val raw: JsonObject = JsonObject(emptyMap()),
) {
    /** Bluetooth (`BT`, `BTHID`, or a type that contains `Bluetooth`), as the hub decides it. */
    val isBluetooth: Boolean
        get() = type.equals("BT", true) || type.equals("BTHID", true) || type.contains("Bluetooth", true)

    val isMqtt: Boolean
        get() = type.equals("MQTT", true) || (raw["mqttEnabled"] as? JsonPrimitive)?.booleanOrNull == true

    val isNetwork: Boolean get() = type.equals("HTTP", true) || type.equals("TCP", true)

    val isHomeAssistant: Boolean get() = type.equals("HomeAssistant", true)

    val isPlugin: Boolean get() = plugin.isNotEmpty() || type.startsWith("plugin:", true)

    /** An infrared device: every kind that is not one of the others (API.md 3.1). */
    val isInfrared: Boolean get() = !isBluetooth && !isMqtt && !isNetwork && !isHomeAssistant && !isPlugin

    companion object {
        fun parse(element: JsonElement?): NgDevice? {
            val obj = element as? JsonObject ?: return null
            val id = obj.text("id") ?: return null
            val commands = (obj["commands"] as? JsonArray).orEmpty().mapNotNull { c ->
                val co = c as? JsonObject ?: return@mapNotNull null
                val name = co.text("name") ?: return@mapNotNull null
                NgCommand(
                    name = name,
                    keyCode = co.text("keyCode") ?: co.text("raw").orEmpty(),
                    id = co.text("id").orEmpty(),
                    isMacro = (co["isMacro"] as? JsonPrimitive)?.booleanOrNull == true,
                    raw = co,
                )
            }
            return NgDevice(
                id = id,
                name = obj.text("name") ?: "Device $id",
                manufacturer = obj.text("manufacturer").orEmpty(),
                model = obj.text("model").orEmpty(),
                type = obj.text("type").orEmpty(),
                controlPort = obj.int("controlPort"),
                interKeyDelay = obj.int("interKeyDelay") ?: 100,
                interDeviceDelay = obj.int("interDeviceDelay") ?: 500,
                pressMinRepeats = obj.int("pressMinRepeats"),
                powerOnDelay = obj.int("powerOnDelay") ?: 1500,
                isPowerAlwaysOn = (obj["isPowerAlwaysOn"] as? JsonPrimitive)?.booleanOrNull == true,
                powerOnSequence = NgStep.parseList(obj["powerOnSequence"]),
                powerOffSequence = NgStep.parseList(obj["powerOffSequence"]),
                commands = commands,
                bdaddr = obj.text("bdaddr").orEmpty(),
                plugin = obj.text("plugin").orEmpty(),
                hideOnRemote = (obj["hideOnRemote"] as? JsonPrimitive)?.booleanOrNull == true,
                raw = obj,
            )
        }
    }
}

data class NgActivity(
    val id: String,
    val name: String,
    val type: String = "Custom",
    val icon: String = "",
    val order: Int = 0,
    val deviceIds: List<String> = emptyList(),
    val startSequence: List<NgStep> = emptyList(),
    val stopSequence: List<NgStep> = emptyList(),
    val raw: JsonObject = JsonObject(emptyMap()),
) {
    companion object {
        fun parse(element: JsonElement?): NgActivity? {
            val obj = element as? JsonObject ?: return null
            val id = obj.text("id") ?: return null
            val start = NgStep.parseList(obj["startSequence"])
            val stop = NgStep.parseList(obj["stopSequence"])
            val listed = when (val d = obj["deviceIds"] ?: obj["devices"]) {
                is JsonArray -> d.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                is JsonPrimitive -> d.contentOrNull.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
                else -> emptyList()
            }
            // Without a device list the hub uses the devices the two sequences name (API.md 4.6).
            val deviceIds = listed.ifEmpty {
                (start + stop).filter { it.isCommand && it.deviceId.isNotEmpty() && it.deviceId != "0" }.map { it.deviceId }.distinct()
            }
            return NgActivity(
                id = id,
                name = obj.text("name") ?: "Activity $id",
                type = obj.text("type") ?: "Custom",
                icon = obj.text("icon").orEmpty(),
                order = obj.int("order") ?: 0,
                deviceIds = deviceIds,
                startSequence = start,
                stopSequence = stop,
                raw = obj,
            )
        }
    }
}

/** `GET /api/activity` and the WebSocket's `activity_state` (docs/API.md 4.2, 10.8). */
data class NgActivityState(
    val activityId: String,
    /** 0 idle, 1 starting, 2 running, 3 stopping. */
    val state: Int,
    val busy: Boolean = false,
    val queued: String? = null,
) {
    companion object {
        fun parse(obj: JsonObject?): NgActivityState? {
            obj ?: return null
            val activity = obj.text("activity") ?: obj.text("currentId") ?: return null
            return NgActivityState(
                activityId = activity,
                state = obj.int("state") ?: 0,
                busy = (obj["busy"] as? JsonPrimitive)?.booleanOrNull == true,
                queued = (obj["queued"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull,
            )
        }
    }
}

/** The hub's whole configuration as the app needs it. */
data class NgConfig(
    val devices: List<NgDevice>,
    val activities: List<NgActivity>,
    /** Slot 1's key map (`GET /api/rf-mapping?slot=1`), or an empty object. */
    val keyMap: JsonObject = JsonObject(emptyMap()),
)

internal fun JsonObject.text(key: String): String? {
    val p = this[key] as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.contentOrNull
}

internal fun JsonObject.int(key: String): Int? {
    val p = this[key] as? JsonPrimitive ?: return null
    return p.intOrNull ?: p.doubleOrNull?.toInt() ?: p.contentOrNull?.trim()?.toIntOrNull()
}
