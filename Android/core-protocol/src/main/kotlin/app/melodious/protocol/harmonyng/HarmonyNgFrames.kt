package app.melodious.protocol.harmonyng

import app.melodious.protocol.hbus.SleepTimerState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Frames of Harmony-NG's WebSocket (`ws://<hub>:8089/ws`, harmony-ng docs/API.md section 10),
 * translated to and from what [app.melodious.protocol.hbus.HBusWebSocketClient] offers the app.
 */
object HarmonyNgFrames {

    /** What one pushed frame means to the app. */
    sealed interface Event {
        data class ActivityState(val activityId: String, val state: Int) : Event
        data class SleepTimer(val timer: SleepTimerState) : Event
        /** `devices`, `activities` or `remote_map` changed on the hub: reload the configuration. */
        data class ConfigChanged(val files: List<String>) : Event
        /** An `ack` or `pong` for request [msgId]. */
        data class Reply(val msgId: Int, val body: JsonObject) : Event
    }

    fun wsUrl(host: String, port: Int): String = "ws://$host:$port/ws"

    /** Every event in one frame: a `snapshot` carries the activity state and the sleep timer. */
    fun parse(text: String): List<Event> {
        val obj = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return emptyList()
        val out = mutableListOf<Event>()
        obj.int("msgId")?.takeIf { it != 0 }?.let { out += Event.Reply(it, obj) }
        when (obj.text("type")) {
            "activity_state" -> activityState(obj)?.let { out += it }
            "snapshot" -> {
                activityState(obj["activity_state"] as? JsonObject)?.let { out += it }
                (obj["sleep_timer"] as? JsonObject)?.let { out += Event.SleepTimer(sleepTimer(it)) }
            }
            "sleep_timer" -> out += Event.SleepTimer(sleepTimer(obj))
            "config_changed" -> {
                val files = (obj["files"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                if (files.any { it == "devices" || it == "activities" || it == "remote_map" }) out += Event.ConfigChanged(files)
            }
        }
        return out
    }

    private fun activityState(obj: JsonObject?): Event.ActivityState? {
        obj ?: return null
        val id = obj.text("activity") ?: return null
        return Event.ActivityState(id, obj.int("state") ?: 0)
    }

    /** NG's timer has no id; a running one is reported with id 1, as the app only checks for -1. */
    fun sleepTimer(obj: JsonObject): SleepTimerState {
        val active = (obj["active"] as? JsonPrimitive)?.booleanOrNull == true
        val remaining = obj.int("remainingS")?.toLong() ?: 0L
        return if (active && remaining > 0) SleepTimerState(1, remaining) else SleepTimerState(-1, 0)
    }

    /** `send_command` for a held key: `press`, then `hold` every 200 ms, then `release` (API.md 10.3). */
    fun holdFrame(deviceId: String, command: String, status: String, msgId: Int): String = JsonObject(
        mapOf(
            "action" to JsonPrimitive("send_command"),
            "deviceId" to JsonPrimitive(deviceId),
            "command" to JsonPrimitive(command),
            "cmdAction" to JsonPrimitive(status),
            "live" to JsonPrimitive(true),
            "msgId" to JsonPrimitive(msgId),
        )
    ).toString()

    fun actionFrame(action: String, msgId: Int, fields: Map<String, JsonElement> = emptyMap()): String =
        JsonObject(fields + mapOf("action" to JsonPrimitive(action), "msgId" to JsonPrimitive(msgId))).toString()

    /**
     * An `ack` as the reply the app expects from the stock engine: `code` "200" on success, else
     * the status and the hub's error in `msg` (and in `data.error.msg`, where the sleep timer
     * looks for it).
     */
    fun hbusReplyFromAck(ack: JsonObject): JsonObject {
        val ok = (ack["ok"] as? JsonPrimitive)?.booleanOrNull != false
        if (ok) return JsonObject(mapOf("code" to JsonPrimitive("200"), "msg" to JsonPrimitive("OK"), "data" to ack))
        val error = ack.text("error") ?: "hub error"
        return JsonObject(
            mapOf(
                "code" to JsonPrimitive((ack.int("code") ?: 500).toString()),
                "msg" to JsonPrimitive(error),
                "data" to JsonObject(mapOf("error" to JsonObject(mapOf("msg" to JsonPrimitive(error))))),
            )
        )
    }

    /** A REST answer of the sleep timer route as the same kind of reply. */
    fun hbusReplyFromRest(ok: Boolean, error: String?): JsonObject = if (ok) {
        JsonObject(mapOf("code" to JsonPrimitive("200"), "msg" to JsonPrimitive("OK"), "data" to JsonObject(emptyMap())))
    } else {
        JsonObject(
            mapOf(
                "code" to JsonPrimitive("409"),
                "msg" to JsonPrimitive(error ?: "hub error"),
                "data" to JsonObject(mapOf("error" to JsonObject(mapOf("msg" to JsonPrimitive(error ?: "hub error"))))),
            )
        )
    }

    /** Minutes for `POST /api/sleep-timer` from the stock engine's `interval` (seconds, -1 cancels). */
    fun sleepMinutes(intervalSeconds: Int): Int =
        if (intervalSeconds <= 0) 0 else ((intervalSeconds + 59) / 60).coerceIn(1, 240)
}
