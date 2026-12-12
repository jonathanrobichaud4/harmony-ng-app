package app.melodious.protocol.harmonyng

import app.melodious.protocol.graph.ActivityGraphBuilder
import app.melodious.protocol.graph.SequenceStep
import app.melodious.protocol.graph.SoftButtonAction
import app.melodious.protocol.graph.SoftButtonDraft
import app.melodious.protocol.graph.TouchScreenDraft
import app.melodious.protocol.graph.TouchScreenGraph
import app.melodious.protocol.model.ActivityWizardDraft
import app.melodious.protocol.model.ButtonMappingSource
import app.melodious.protocol.model.DeviceSettings
import app.melodious.protocol.model.HubConfigSnapshot
import app.melodious.protocol.model.IrOutput
import app.melodious.protocol.model.PowerType
import app.melodious.protocol.model.RemoteLayout
import app.melodious.protocol.model.WizardButtonMapping
import app.melodious.protocol.model.WizardRoleDraft
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.zip.CRC32

/**
 * Translates between Harmony-NG's configuration and the Logitech-shaped [HubConfigSnapshot] the
 * rest of the app works on, so the remote, the device pages and the activity editor run
 * unchanged on a Harmony-NG hub. docs/HARMONY_NG.md describes the mapping and what it loses.
 *
 * Reading: devices become `DeviceList` entries, activities `ActivityList` entries with roles
 * guessed from the device types, and each activity gets the wizard's button map
 * (`16414Activity<id>`) built from slot 1's key map on the hub, or from defaults when the hub
 * has none.
 *
 * Writing: an edited activity goes back as `POST /api/activity-save` (devices, start and stop
 * sequences) plus its key bindings in slot 1's key map.
 */
object HarmonyNgConfigAdapter {

    /** Marks an activity sequence the editor can't show (a `Switched` or `BTCommand` step). */
    const val OPAQUE_ACTION_TYPE = "HarmonyNgSequenceAction"

    /** Melodious' remote calls the Back key PrevChannel; Harmony-NG's key maps call it Back. */
    private val KEY_TO_NG = mapOf("PrevChannel" to "Back")
    private val KEY_FROM_NG = KEY_TO_NG.entries.associate { it.value to it.key }

    fun ngKeyName(buttonKey: String): String = KEY_TO_NG[buttonKey] ?: buttonKey
    fun appKeyName(ngKey: String): String = KEY_FROM_NG[ngKey] ?: ngKey

    // ------------------------------------------------------------------ ids

    /**
     * The Logitech-shaped graph stores ids as 32-bit numbers. Harmony-NG ids are numbers too
     * ("lowest free number"), but a hand-edited file may hold any text: those get a stable
     * stand-in number, mapped back on every write and send.
     */
    class IdMap(realIds: Collection<String>) {
        private val toApp = LinkedHashMap<String, String>()
        private val toNg = LinkedHashMap<String, String>()

        init {
            for (id in realIds) {
                val numeric = id.toIntOrNull()?.takeIf { it > 0 && id == it.toString() }
                var candidate = numeric?.toString() ?: syntheticFor(id)
                while (candidate in toNg && toNg[candidate] != id) candidate = (candidate.toInt() + 1).toString()
                toApp[id] = candidate
                toNg[candidate] = id
            }
        }

        fun app(ngId: String): String = toApp[ngId] ?: ngId
        fun ng(appId: String): String = toNg[appId] ?: appId

        private fun syntheticFor(id: String): String {
            val crc = CRC32().apply { update(id.toByteArray()) }.value
            return (1_000_000_000L + crc % 800_000_000L).toString()
        }
    }

    fun idMap(config: NgConfig): IdMap =
        IdMap(config.devices.map { it.id } + config.activities.map { it.id })

    // ------------------------------------------------------------------ reading

    /** Logitech `Device.Transport` bitmask for a Harmony-NG device: 1 IR, 32 Bluetooth, 64 network. */
    fun transportOf(device: NgDevice): Int = when {
        device.isBluetooth -> 32
        device.isInfrared -> 1
        else -> 64
    }

    /** Commands that select an input: `InputHdmi1` -> input "Hdmi1". */
    fun inputCommands(device: NgDevice): List<Pair<String, String>> =
        device.commands.map { it.name }
            .filter { it.length > 5 && it.startsWith("Input", ignoreCase = true) }
            .map { it.substring(5).trimStart(' ', '_', '-').ifBlank { it } to it }
            .distinctBy { it.first }

    /** The role a device most likely plays in an activity, from its type and name. */
    fun guessRole(device: NgDevice): String {
        val text = "${device.type} ${device.name} ${device.model}".lowercase()
        fun has(vararg words: String) = words.any { it in text }
        return when {
            has("television", "tv", "projector", "monitor", "display", "beamer") &&
                !has("apple tv", "android tv", "google tv", "fire tv", "tv box", "set-top", "settop") -> "DisplayActivityRole"
            has("receiver", "amplifier", "amp", "soundbar", "sound bar", "audio", "speaker", "avr") -> "VolumeActivityRole"
            has("game", "console", "xbox", "playstation", "ps4", "ps5", "nintendo", "switch") -> "PlayGameActivityRole"
            has("cable", "satellite", "tuner", "set-top", "settop", "stb", "dvr", "pvr", "freeview", "sky") -> "ChannelChangingActivityRole"
            has("music", "sonos", "radio", "cd ") -> "PlayMediaActivityRole"
            has("blu", "dvd", "stream", "media", "player", "apple tv", "roku", "shield", "fire tv", "chromecast", "kodi", "tv box") ||
                device.isBluetooth -> "PlayMovieActivityRole"
            else -> ActivityGraphBuilder.POWER_ONLY_ROLE_TYPE
        }
    }

    /**
     * Roles for an activity's devices. Every activity gets a device for the picture, the volume
     * and the controls where it can, so the remote's keys have somewhere to go: the TV also
     * takes the volume when nothing else does, and a device that only powers on takes the
     * controls when no other device does.
     */
    fun guessRoles(deviceIds: List<String>, devicesById: Map<String, NgDevice>): List<Pair<String, String>> {
        val roles = deviceIds.mapNotNull { id -> devicesById[id]?.let { id to guessRole(it) } }.toMutableList()
        val controlTypes = setOf(
            "PlayGameActivityRole", "PlayMovieActivityRole", "PlayMediaActivityRole", "ChannelChangingActivityRole",
        )
        if (roles.none { it.second in controlTypes }) {
            val idx = roles.indexOfLast { it.second == ActivityGraphBuilder.POWER_ONLY_ROLE_TYPE }
            if (idx >= 0) roles[idx] = roles[idx].first to "PlayMovieActivityRole"
        }
        if (roles.none { it.second == "VolumeActivityRole" }) {
            roles.firstOrNull { it.second == "DisplayActivityRole" }?.let { roles += it.first to "VolumeActivityRole" }
        }
        if (roles.none { it.second in controlTypes }) {
            roles.firstOrNull { it.second == "DisplayActivityRole" }?.let { roles += it.first to "PlayMovieActivityRole" }
        }
        return roles
    }

    /**
     * Takes the input selections out of a start sequence: for each activity device, its first
     * tapped command of its `Input*` set, wherever it is. Returns device to input name, and the
     * rest of the sequence (a delay the input step carried stays in its place).
     */
    fun extractInputs(
        steps: List<NgStep>,
        deviceIds: List<String>,
        devicesById: Map<String, NgDevice>,
    ): Pair<Map<String, String>, List<NgStep>> {
        val inputs = LinkedHashMap<String, String>()
        val rest = mutableListOf<NgStep>()
        for (step in steps) {
            val device = devicesById[step.deviceId]
            val input = device?.let { d -> inputCommands(d).firstOrNull { it.second == step.command } }
            if (step.isCommand && step.holdMs == null && step.deviceId in deviceIds && step.deviceId !in inputs && input != null) {
                inputs[step.deviceId] = input.first
                if (step.delayMs > 0) rest += NgStep.delay(step.delayMs)
            } else {
                rest += step
            }
        }
        return inputs to rest
    }

    private fun isPowerStep(step: NgStep, deviceId: String): Boolean =
        step.isCommand && step.deviceId == deviceId &&
            (step.command.equals("PowerOn", true) || step.command.equals("PowerToggle", true) || step.command.equals("Power", true))

    /**
     * Puts input selections back into a start sequence: after the device's own power command and
     * the delays right after it when the sequence powers it on, else first (the hub powers it on
     * and waits for it before the start sequence, API.md 4.3).
     */
    fun insertInputs(rest: List<NgStep>, inputSteps: List<NgStep>): List<NgStep> {
        val out = rest.toMutableList()
        var front = 0
        for (input in inputSteps) {
            val power = out.indexOfLast { isPowerStep(it, input.deviceId) }
            if (power < 0) {
                out.add(front++, input)
            } else {
                var at = power + 1
                while (at < out.size && out[at].isDelay) at++
                out.add(at, input)
            }
        }
        return out
    }

    /** Harmony-NG steps as the editor's steps, or null when one can't be shown (kept as it is). */
    fun toEditorSteps(steps: List<NgStep>, ids: IdMap): List<SequenceStep>? {
        val out = mutableListOf<SequenceStep>()
        for (step in steps) {
            when {
                step.isCommand && step.deviceId.isNotEmpty() && step.command.isNotEmpty() -> {
                    out += SequenceStep.Command(ids.app(step.deviceId), step.command, holdMs = step.holdMs)
                    if (step.delayMs > 0) out += SequenceStep.Delay(step.delayMs / 1000.0)
                }
                step.isDelay -> out += SequenceStep.Delay(step.delayMs / 1000.0)
                else -> return null
            }
        }
        return out
    }

    fun fromEditorSteps(steps: List<SequenceStep>, ids: IdMap): List<NgStep> = steps.map { step ->
        when (step) {
            is SequenceStep.Command -> NgStep.command(ids.ng(step.deviceId), step.command, holdMs = step.holdMs)
            is SequenceStep.Delay -> NgStep.delay((step.seconds * 1000).toInt().coerceIn(0, 120_000))
        }
    }

    private fun actionsJson(steps: List<SequenceStep>?): JsonArray =
        if (steps == null) {
            JsonArray(listOf(JsonObject(mapOf("__type" to JsonPrimitive(OPAQUE_ACTION_TYPE), "ActionOrder" to JsonPrimitive(0)))))
        } else {
            ActivityGraphBuilder.activityActionsJson(steps)
        }

    private fun powerFeature(device: NgDevice): JsonObject {
        fun single(seq: List<NgStep>): String? =
            seq.filter { !it.isDelay }.singleOrNull()?.takeIf { it.isCommand && it.deviceId in setOf("", device.id) }?.command
        val on = single(device.powerOnSequence)
        val off = single(device.powerOffSequence)
        val names = device.commands.map { it.name }
        fun named(vararg candidates: String) = candidates.firstNotNullOfOrNull { c -> names.firstOrNull { it.equals(c, true) } }
        val typeId: Int
        val onCmd: String?
        val offCmd: String?
        val toggleCmd: String?
        when {
            device.isPowerAlwaysOn && device.powerOnSequence.isEmpty() && device.powerOffSequence.isEmpty() -> {
                typeId = 3; onCmd = null; offCmd = null; toggleCmd = null
            }
            on != null && off != null && on == off -> {
                typeId = 2; onCmd = null; offCmd = null; toggleCmd = on
            }
            on != null && off != null -> {
                typeId = 1; onCmd = on; offCmd = off; toggleCmd = null
            }
            // No sequences: the hub sends PowerOn / PowerOff, else PowerToggle / Power (API.md 4.3).
            device.powerOnSequence.isEmpty() && device.powerOffSequence.isEmpty() && named("PowerOn") != null && named("PowerOff") != null -> {
                typeId = 1; onCmd = named("PowerOn"); offCmd = named("PowerOff"); toggleCmd = null
            }
            device.powerOnSequence.isEmpty() && device.powerOffSequence.isEmpty() && named("PowerToggle", "Power") != null -> {
                typeId = 2; onCmd = null; offCmd = null; toggleCmd = named("PowerToggle", "Power")
            }
            else -> {
                typeId = 3; onCmd = null; offCmd = null; toggleCmd = null
            }
        }
        fun actions(cmd: String?) = JsonArray(listOfNotNull(cmd?.let {
            JsonObject(mapOf("__type" to JsonPrimitive("IRPressAction"), "IRCommandName" to JsonPrimitive(it)))
        }))
        return JsonObject(
            mapOf(
                "__type" to JsonPrimitive("PowerFeature"),
                "PowerTypeId" to JsonPrimitive(typeId),
                "PowerOnActions" to actions(onCmd),
                "PowerOffActions" to actions(offCmd),
                "PowerToggleActions" to actions(toggleCmd),
                "PowerOnDelay" to JsonPrimitive(device.powerOnDelay),
                "IsPowerAlwaysOn" to JsonPrimitive(device.isPowerAlwaysOn),
            )
        )
    }

    private fun deviceEntry(device: NgDevice, ids: IdMap): JsonObject {
        val transport = transportOf(device)
        val dev = LinkedHashMap<String, JsonElement>()
        dev["Id-"] = JsonPrimitive(ids.app(device.id).toInt())
        dev["Name"] = JsonPrimitive(device.name)
        dev["Manufacturer"] = JsonPrimitive(device.manufacturer)
        dev["Model"] = JsonPrimitive(device.model)
        dev["DeviceTypeDisplayName"] = JsonPrimitive(device.type)
        dev["Transport"] = JsonPrimitive(transport)
        dev["InterKeyDelay"] = JsonPrimitive(device.interKeyDelay)
        dev["InterDeviceDelay"] = JsonPrimitive(device.interDeviceDelay)
        device.pressMinRepeats?.let { dev["PressMinRepeats"] = JsonPrimitive(it) }
        device.controlPort?.let { dev["ControlPort"] = JsonPrimitive(it) }
        if (device.bdaddr.isNotEmpty()) dev["BTAddress"] = JsonPrimitive(device.bdaddr)
        val commandTransport = if (transport == 1) 1 else transport
        val commands = device.commands.map { c ->
            JsonObject(
                mapOf(
                    "Name" to JsonPrimitive(c.name),
                    "Label" to JsonPrimitive(c.name),
                    "FunctionId-" to JsonPrimitive(0),
                    "KeyCode" to JsonPrimitive(c.keyCode),
                    "TransportType" to JsonPrimitive(commandTransport),
                )
            )
        }
        val inputs = inputCommands(device).mapIndexed { i, (name, command) ->
            JsonObject(
                mapOf(
                    "InputName" to JsonPrimitive(name),
                    "InputOrder" to JsonPrimitive(i),
                    "Actions" to JsonArray(listOf(JsonObject(mapOf("IRCommandName" to JsonPrimitive(command))))),
                )
            )
        }
        val features = buildList {
            add(powerFeature(device))
            if (inputs.isNotEmpty()) add(JsonObject(mapOf("__type" to JsonPrimitive("InputFeature"), "Inputs" to JsonArray(inputs))))
        }
        return JsonObject(
            mapOf(
                "Device" to JsonObject(dev),
                "Commands" to JsonArray(commands),
                "DeviceFeatures" to JsonArray(features),
            )
        )
    }

    /** The binding of [key] in an activity entry of a key map, as device and command, or null. */
    private fun deviceCommandOf(binding: JsonElement?): Pair<String, String>? {
        val obj = binding as? JsonObject ?: return null
        val action = obj.text("action") ?: "device_cmd"
        if (action != "device_cmd") return null
        val device = obj.text("deviceId") ?: return null
        val command = obj.text("command") ?: return null
        return device to command
    }

    /** The activity entries of a key map: under `activities`, or at the top level in an older map. */
    fun keyMapActivities(keyMap: JsonObject): JsonObject =
        keyMap["activities"] as? JsonObject
            ?: JsonObject(keyMap.filterKeys { it != "devices" && it != "layers" })

    /**
     * The key bindings the physical remote uses in [activityId], as the hub looks them up
     * (API.md 7.6): the activity's own entry, then `"-1"`, then `"default"`.
     */
    fun remoteBindings(keyMap: JsonObject, activityId: String): Map<String, Pair<String, String>> {
        val acts = keyMapActivities(keyMap)
        val out = LinkedHashMap<String, Pair<String, String>>()
        for (entryId in listOf(activityId, "-1", "default")) {
            val entry = acts[entryId] as? JsonObject ?: continue
            for ((key, binding) in entry) {
                val appKey = appKeyName(key)
                if (appKey in out) continue
                deviceCommandOf(binding)?.let { out[appKey] = it }
            }
        }
        return out
    }

    /** Builds the snapshot the app shows for a Harmony-NG hub. */
    fun toSnapshot(config: NgConfig, revision: String = ""): HubConfigSnapshot {
        val ids = idMap(config)
        val devicesById = config.devices.associateBy { it.id }
        val deviceList = JsonObject(mapOf("DevicesWithFeatures" to JsonArray(config.devices.map { deviceEntry(it, ids) })))
        val parsedDevices = ActivityGraphBuilder.parseDevices(deviceList)

        var roleId = 900_000_000
        val drafts = mutableListOf<ActivityWizardDraft>()
        val activities = config.activities.sortedBy { it.order }.mapIndexed { index, activity ->
            val deviceIds = activity.deviceIds.filter { it in devicesById }
            val (inputs, startRest) = extractInputs(activity.startSequence, deviceIds, devicesById)
            val roles = guessRoles(deviceIds, devicesById)
            val rolesJson = roles.mapIndexed { order, (deviceId, roleType) ->
                val input = inputs[deviceId]?.takeIf { roleType != ActivityGraphBuilder.POWER_ONLY_ROLE_TYPE }
                JsonObject(
                    mapOf(
                        "DeviceId-" to JsonPrimitive(ids.app(deviceId).toInt()),
                        "SelectedInput" to (input?.let {
                            JsonObject(mapOf("ChannelNumber" to JsonNull, "Id-" to JsonPrimitive(++roleId), "Name" to JsonPrimitive(it)))
                        } ?: JsonNull),
                        "PowerOffOrder" to JsonPrimitive(deviceIds.indexOf(deviceId) + 1),
                        "__type" to JsonPrimitive(roleType),
                        "PowerOnOrder" to JsonPrimitive(deviceIds.indexOf(deviceId) + 1),
                        "NextDevicePowerOnDelay" to JsonNull,
                        "Id-" to JsonPrimitive(++roleId + order),
                    )
                )
            }
            val appId = ids.app(activity.id)
            val enter = toEditorSteps(startRest, ids)
            val leave = toEditorSteps(activity.stopSequence, ids)
            val wizardRoles = roles.map { (deviceId, roleType) ->
                WizardRoleDraft(roleType, ids.app(deviceId), input = inputs[deviceId])
            }
            val bindings = remoteBindings(config.keyMap, activity.id)
            val buttons = if (bindings.isEmpty()) {
                ActivityGraphBuilder.deriveDefaultButtons(wizardRoles, parsedDevices)
            } else {
                bindings.filterKeys { it in RemoteLayout.REMOTE_BUTTONS.mapNotNull { b -> b.canonicalButtonKey } }
                    .mapValues { (_, dc) ->
                        WizardButtonMapping(deviceId = ids.app(dc.first), commandName = dc.second, source = ButtonMappingSource.EXISTING)
                    }
            }
            drafts += ActivityWizardDraft(
                editActivityId = appId,
                name = activity.name,
                type = 1,
                roles = wizardRoles,
                buttons = buttons,
                powerOnOrder = deviceIds.map { ids.app(it) },
                enterSteps = null,
                leaveSteps = null,
            )
            JsonObject(
                mapOf(
                    "Id-" to JsonPrimitive(appId.toInt()),
                    "Name" to JsonPrimitive(activity.name),
                    "ActivityDisplayName" to JsonPrimitive(activity.name),
                    "Type" to JsonPrimitive(1),
                    "ActivityOrder" to JsonPrimitive(index),
                    "Roles" to JsonArray(rolesJson),
                    "EnterActions" to actionsJson(enter),
                    "LeaveActions" to actionsJson(leave),
                )
            )
        }

        val empty = JsonObject(emptyMap())
        var snapshot = ActivityGraphBuilder.parseConfigSnapshot(
            JsonObject(
                mapOf(
                    "revision" to JsonPrimitive(revision),
                    "activityList" to JsonObject(mapOf("Activities" to JsonArray(activities))),
                    "mapList" to JsonObject(mapOf("ButtonMaps" to JsonArray(listOf(touchSurface)))),
                    "functionList" to JsonObject(mapOf("FunctionMaps" to JsonArray(emptyList()))),
                    "deviceList" to deviceList,
                    "harmonyNg" to empty,
                )
            )
        )
        fun apply(built: ActivityGraphBuilder.BuiltActivityGraph) {
            snapshot = ActivityGraphBuilder.parseConfigSnapshot(
                JsonObject(
                    snapshot.rawRoot.toMutableMap().apply {
                        put("activityList", built.activityList)
                        put("mapList", built.mapList)
                        put("functionList", built.functionList)
                    }
                )
            )
        }
        // Each activity's button map, built the way the editor builds one, then its on-screen
        // buttons from the key map's `screen_buttons` (touchscreen remotes, API.md 7.6).
        for (draft in drafts) {
            apply(ActivityGraphBuilder.buildActivityGraph(snapshot, draft))
            val appId = draft.editActivityId ?: continue
            val screen = screenButtons(config.keyMap, ids.ng(appId))
            if (screen.isNotEmpty()) {
                val buttons = screen.map { b ->
                    SoftButtonDraft(b.label, SoftButtonAction.Command(SequenceStep.Command(ids.app(b.deviceId), b.command)))
                }
                apply(TouchScreenGraph.build(snapshot, TouchScreenDraft(appId, buttons, emptyList())))
            }
        }
        return snapshot
    }

    /**
     * Harmony-NG drives touchscreen remotes (Elite, Ultimate, 950, Touch) itself: this stands in
     * for the touch surface Logitech's maps carry, so the editor can make on-screen buttons,
     * which go to the key map's `screen_buttons`.
     */
    private val touchSurface = JsonObject(
        mapOf(
            "ButtonMapId-" to JsonPrimitive(ActivityGraphBuilder.MAP_ID_FLOOR),
            "__type" to JsonPrimitive("RemoteButtonMap"),
            "ButtonMapIdentifier" to JsonPrimitive("16417Root"),
            "SurfaceId-" to JsonPrimitive(16417),
            "ButtonMapSurfaceId-" to JsonPrimitive(16417),
            "RemoteId-" to JsonPrimitive(16417),
            "Buttons" to JsonArray(emptyList()),
            "Sequences" to JsonArray(emptyList()),
        )
    )

    /** One entry of an activity's `screen_buttons` that sends a device command. */
    data class ScreenButton(val label: String, val deviceId: String, val command: String)

    fun screenButtons(keyMap: JsonObject, activityId: String): List<ScreenButton> {
        val entry = keyMapActivities(keyMap)[activityId] as? JsonObject ?: return emptyList()
        return (entry["screen_buttons"] as? JsonArray).orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val device = o.text("deviceId") ?: return@mapNotNull null
            val command = o.text("command") ?: return@mapNotNull null
            ScreenButton(o.text("label") ?: command, device, command)
        }
    }

    // ------------------------------------------------------------------ writing

    /** What [fromBuiltGraph] asks the hub to do for one saved activity. */
    data class ActivityWrite(
        /** Harmony-NG id, or null for a new activity. */
        val ngId: String?,
        /** `POST /api/activity-save` body, or null when the activity was deleted. */
        val saveBody: JsonObject?,
        /** Key bindings for slot 1, by Harmony-NG key name; empty for a delete. */
        val bindings: Map<String, Pair<String, String>>,
        /** The activity's on-screen buttons that send a device command, or null to leave them. */
        val screenButtons: List<ScreenButton>? = null,
    ) {
        val isDelete: Boolean get() = saveBody == null
    }

    /**
     * Turns the editor's result for one activity into Harmony-NG writes. [config] is the hub's
     * configuration read just before, so sequences the editor could not show are kept as the
     * hub has them.
     */
    fun fromBuiltGraph(
        built: ActivityGraphBuilder.BuiltActivityGraph,
        config: NgConfig,
    ): ActivityWrite {
        val ids = idMap(config)
        val devicesById = config.devices.associateBy { it.id }
        val ngId = ids.ng(built.activityId).takeIf { id -> config.activities.any { it.id == id } }
        val obj = (built.activityList["Activities"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .firstOrNull { it["Id-"]?.jsonPrimitive?.contentOrNull == built.activityId }
            ?: return ActivityWrite(ngId, null, emptyMap())
        val existing = config.activities.firstOrNull { it.id == ngId }

        val roles = (obj["Roles"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .sortedBy { it["PowerOnOrder"]?.jsonPrimitive?.intOrNull ?: 0 }
        val deviceIds = roles.mapNotNull { it["DeviceId-"]?.jsonPrimitive?.contentOrNull?.let(ids::ng) }.distinct()
        val inputSteps = roles.mapNotNull { role ->
            val deviceId = role["DeviceId-"]?.jsonPrimitive?.contentOrNull?.let(ids::ng) ?: return@mapNotNull null
            val input = ((role["SelectedInput"] as? JsonObject)?.get("Name") as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val device = devicesById[deviceId] ?: return@mapNotNull null
            val command = inputCommands(device).firstOrNull { it.first == input }?.second ?: return@mapNotNull null
            NgStep.command(deviceId, command)
        }.distinctBy { it.deviceId }

        fun stepsFor(key: String, fallback: List<NgStep>): List<NgStep> {
            val actions = obj[key]
            val opaque = (actions as? JsonArray).orEmpty().any {
                ((it as? JsonObject)?.get("__type") as? JsonPrimitive)?.contentOrNull == OPAQUE_ACTION_TYPE
            }
            if (opaque) return fallback
            val steps = ActivityGraphBuilder.parseActivityActions(actions) ?: return fallback
            return fromEditorSteps(steps, ids)
        }
        val existingRest = existing?.let {
            extractInputs(it.startSequence, it.deviceIds.filter { d -> d in devicesById }, devicesById).second
        }.orEmpty()
        val start = insertInputs(stepsFor("EnterActions", existingRest), inputSteps)
        val stop = stepsFor("LeaveActions", existing?.stopSequence.orEmpty())

        val name = (obj["Name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifEmpty { "New Activity" }
        val body = LinkedHashMap<String, JsonElement>()
        ngId?.let { body["id"] = JsonPrimitive(it) }
        body["name"] = JsonPrimitive(name)
        if (existing == null) body["type"] = JsonPrimitive("Custom")
        body["deviceIds"] = JsonArray(deviceIds.map(::JsonPrimitive))
        body["startSequence"] = JsonArray(start.map { it.toJson() })
        body["stopSequence"] = JsonArray(stop.map { it.toJson() })

        val snapshot = ActivityGraphBuilder.parseConfigSnapshot(
            JsonObject(
                mapOf(
                    "activityList" to built.activityList,
                    "mapList" to built.mapList,
                    "functionList" to built.functionList,
                    "deviceList" to JsonObject(mapOf("DevicesWithFeatures" to JsonArray(config.devices.map { deviceEntry(it, ids) }))),
                )
            )
        )
        val bindings = ActivityGraphBuilder.resolveActivityButtons(snapshot, built.activityId)
            .filterValues { it.pressSequenceId == null && it.pressDeviceId.isNotBlank() && it.pressCommand.isNotBlank() }
            .entries.associate { (key, action) -> ngKeyName(key) to (ids.ng(action.pressDeviceId) to action.pressCommand) }
        val hasTouchMap = (built.mapList["ButtonMaps"] as? JsonArray).orEmpty().any {
            ((it as? JsonObject)?.get("ButtonMapIdentifier") as? JsonPrimitive)?.contentOrNull == TouchScreenGraph.identifier(built.activityId)
        }
        val screen = if (!hasTouchMap) null else ActivityGraphBuilder.resolveActivitySoftButtons(snapshot, built.activityId)
            .filter { it.steps.isEmpty() && it.digit == null && it.deviceId.isNotBlank() && it.command.isNotBlank() }
            .sortedBy { it.order }
            .map { ScreenButton(it.label, ids.ng(it.deviceId), it.command) }
        return ActivityWrite(ngId, JsonObject(body), bindings, screen)
    }

    /**
     * Slot 1's key map with [activityId]'s device command bindings replaced by [bindings]. Keys
     * the editor knows but did not bind lose their device command; other kinds of binding
     * (activity starts, the sleep timer, layers) and keys the editor doesn't show are kept.
     * [bindings] null removes the activity's entry (a deleted activity).
     */
    fun mergeKeyMap(
        keyMap: JsonObject,
        activityId: String,
        bindings: Map<String, Pair<String, String>>?,
        screenButtons: List<ScreenButton>? = null,
    ): JsonObject {
        val nested = keyMap["activities"] is JsonObject || keyMap.isEmpty()
        val acts = keyMapActivities(keyMap).toMutableMap()
        if (bindings == null) {
            acts.remove(activityId)
        } else {
            val editorKeys = RemoteLayout.REMOTE_BUTTONS.mapNotNull { it.canonicalButtonKey }.map(::ngKeyName).toSet()
            val entry = (acts[activityId] as? JsonObject)?.toMutableMap() ?: LinkedHashMap()
            for (key in editorKeys) {
                val current = entry[key]
                val isDeviceCommand = current == null || deviceCommandOf(current) != null
                val next = bindings[key]
                when {
                    next != null -> entry[key] = JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("command"),
                            "action" to JsonPrimitive("device_cmd"),
                            "deviceId" to JsonPrimitive(next.first),
                            "command" to JsonPrimitive(next.second),
                        )
                    )
                    isDeviceCommand -> entry.remove(key)
                }
            }
            if (screenButtons != null) {
                // Keep each kept button's icon, width and other options; buttons that run something
                // else than a device command (the sleep timer) stay as they were.
                val old = (entry["screen_buttons"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                val others = old.filter { it.text("deviceId") == null || it.text("command") == null }
                val rebuilt = screenButtons.map { b ->
                    val previous = old.firstOrNull { it.text("label") == b.label } ?: JsonObject(emptyMap())
                    JsonObject(previous + mapOf(
                        "label" to JsonPrimitive(b.label),
                        "deviceId" to JsonPrimitive(b.deviceId),
                        "command" to JsonPrimitive(b.command),
                    ))
                }
                val all = rebuilt + others
                if (all.isEmpty()) entry.remove("screen_buttons") else entry["screen_buttons"] = JsonArray(all)
            }
            acts[activityId] = JsonObject(entry)
        }
        return if (nested) {
            JsonObject(keyMap.toMutableMap().apply {
                put("activities", JsonObject(acts))
                if (!containsKey("devices")) put("devices", JsonObject(emptyMap()))
            })
        } else {
            JsonObject(keyMap.filterKeys { it == "devices" || it == "layers" } + acts)
        }
    }

    /** `POST /api/device-save` body for the device settings editor. */
    fun deviceSettingsBody(device: NgDevice, settings: DeviceSettings): JsonObject {
        val body = LinkedHashMap<String, JsonElement>()
        body["deviceId"] = JsonPrimitive(device.id)
        body["interKeyDelay"] = JsonPrimitive(settings.interKeyDelayMs.coerceIn(0, 10_000))
        body["interDeviceDelay"] = JsonPrimitive(settings.interDeviceDelayMs.coerceIn(0, 10_000))
        if (device.isInfrared) body["pressMinRepeats"] = JsonPrimitive(settings.repeats.coerceIn(0, 20))
        body["powerOnDelay"] = JsonPrimitive(settings.powerOnDelayMs.coerceIn(0, 120_000))
        fun seq(command: String) = JsonArray(
            listOfNotNull(command.trim().takeIf { it.isNotEmpty() }?.let { NgStep.command(device.id, it).toJson() })
        )
        when (settings.powerType) {
            PowerType.DISCRETE -> {
                body["powerOnSequence"] = seq(settings.powerOn)
                body["powerOffSequence"] = seq(settings.powerOff)
                body["isPowerAlwaysOn"] = JsonPrimitive(settings.alwaysOn)
            }
            PowerType.TOGGLE -> {
                body["powerOnSequence"] = seq(settings.powerToggle)
                body["powerOffSequence"] = seq(settings.powerToggle)
                body["isPowerAlwaysOn"] = JsonPrimitive(settings.alwaysOn)
            }
            // No power commands: the hub then neither powers it on nor off.
            PowerType.NONE -> {
                body["powerOnSequence"] = JsonArray(emptyList())
                body["powerOffSequence"] = JsonArray(emptyList())
                body["isPowerAlwaysOn"] = JsonPrimitive(true)
            }
        }
        val output = settings.irOutput
        if (device.isInfrared && output != null) {
            // Harmony-NG has no remote blaster; 0 there means "no blasters".
            body["controlPort"] = JsonPrimitive(if (output == IrOutput.REMOTE) 0 else output.wire)
        }
        return JsonObject(body)
    }

    /** The parsed device, for callers that hold an app id. */
    fun device(config: NgConfig, appDeviceId: String): NgDevice? {
        val ids = idMap(config)
        return config.devices.firstOrNull { it.id == ids.ng(appDeviceId) }
    }
}
