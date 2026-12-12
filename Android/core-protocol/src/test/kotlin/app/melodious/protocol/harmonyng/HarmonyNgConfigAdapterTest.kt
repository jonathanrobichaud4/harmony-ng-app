package app.melodious.protocol.harmonyng

import app.melodious.protocol.graph.ActivityGraphBuilder
import app.melodious.protocol.graph.SequenceStep
import app.melodious.protocol.model.ActivityWizardDraft
import app.melodious.protocol.model.ButtonMappingSource
import app.melodious.protocol.model.DeviceSettings
import app.melodious.protocol.model.HubConfigSnapshot
import app.melodious.protocol.model.IrOutput
import app.melodious.protocol.model.PowerType
import app.melodious.protocol.model.WizardButtonMapping
import app.melodious.protocol.model.WizardRoleDraft
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The configuration here is Harmony-NG's own test configuration (harmony-ng
 * tests/fixtures/ha/sample_config), as `GET /api/inventory`, `/api/activities` and
 * `/api/rf-mapping?slot=1` return it.
 */
class HarmonyNgConfigAdapterTest {

    private val inventory = """
        {"devices":[
          {"id":"1","name":"Living Room TV","manufacturer":"LG","model":"OLED","type":"Television","controlPort":7,
           "interDeviceDelay":500,"interKeyDelay":100,"powerOnDelay":1500,
           "commands":[{"name":"PowerOn","keyCode":"0000 006d"},{"name":"PowerOff","keyCode":"0000 006e"},
                       {"name":"InputHdmi1","keyCode":"0000 006f"},{"name":"VolumeUp","keyCode":"0000 0070"},
                       {"name":"VolumeDown","keyCode":"0000 0071"}]},
          {"id":"2","name":"Media Player","type":"MediaPlayer","controlPort":7,
           "commands":[{"name":"PowerToggle","keyCode":"0000 0080"},{"name":"Home","keyCode":"0000 0081"},
                       {"name":"Select","keyCode":"0000 0082"}]}
        ]}
    """.trimIndent()

    private val activities = """
        {"activities":[
          {"id":"10","name":"Watch TV","type":"WatchTV","icon":"tv.png","order":1,
           "startSequence":[{"type":"Command","command":"PowerOn","deviceId":"1"},
                            {"type":"Delay","command":"","deviceId":"0","delay":200},
                            {"type":"Command","command":"InputHdmi1","deviceId":"1"}],
           "stopSequence":[{"type":"Command","command":"PowerOff","deviceId":"1"}]},
          {"id":"11","name":"Media Player","type":"Custom","icon":"media.png","order":2,
           "startSequence":[{"type":"Command","command":"PowerOn","deviceId":"1"},
                            {"type":"Command","command":"PowerToggle","deviceId":"2"},
                            {"type":"Delay","command":"","deviceId":"0","delay":200},
                            {"type":"Command","command":"Home","deviceId":"2"}],
           "stopSequence":[{"type":"Command","command":"PowerToggle","deviceId":"2"},
                           {"type":"Command","command":"PowerOff","deviceId":"1"}]}
        ],"currentId":"-1","state":0}
    """.trimIndent()

    private val keyMap = """
        {"activities":{
          "10":{"VolumeUp":{"type":"command","action":"device_cmd","deviceId":"1","command":"VolumeUp"},
                "VolumeDown":{"type":"command","action":"device_cmd","deviceId":"1","command":"VolumeDown"},
                "PowerOffActivity":{"type":"command","action":"poweroff"}},
          "11":{"VolumeUp":{"type":"command","action":"device_cmd","deviceId":"1","command":"VolumeUp"},
                "VolumeDown":{"type":"command","action":"device_cmd","deviceId":"1","command":"VolumeDown"},
                "Select":{"type":"command","action":"device_cmd","deviceId":"2","command":"Select"},
                "PowerOffActivity":{"type":"command","action":"poweroff"}}},
         "devices":{"1":{"VolumeUp":{"type":"command","action":"device_cmd","deviceId":"1","command":"VolumeUp"}}}}
    """.trimIndent()

    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun config(
        activitiesJson: String = activities,
        keyMapJson: String = keyMap,
    ) = NgConfig(
        devices = obj(inventory)["devices"]!!.jsonArray.mapNotNull { NgDevice.parse(it) },
        activities = obj(activitiesJson)["activities"]!!.jsonArray.mapNotNull { NgActivity.parse(it) },
        keyMap = obj(keyMapJson),
    )

    /** The draft the app's editor opens for an activity (MelodiousViewModel.openEditActivityWizard). */
    private fun editDraft(snapshot: HubConfigSnapshot, activityId: String): ActivityWizardDraft {
        val activity = snapshot.activities.first { it.id == activityId }
        val existing = ActivityGraphBuilder.resolveActivityButtons(snapshot, activityId).mapValues { (_, r) ->
            WizardButtonMapping(r.pressDeviceId, r.pressCommand, r.pressFunctionId, source = ButtonMappingSource.EXISTING)
        }
        val roles = activity.roles.map { WizardRoleDraft(it.roleType, it.deviceId, it.selectedInput, it.nextDevicePowerOnDelay) }
        val raw = (snapshot.activityList["Activities"] as JsonArray).map { it.jsonObject }
            .first { it["Id-"]!!.jsonPrimitive.content == activityId }
        return ActivityWizardDraft(
            editActivityId = activityId,
            name = activity.name,
            type = activity.type,
            roles = roles,
            buttons = ActivityGraphBuilder.reconcileWizardButtons(existing, roles, snapshot.devices, fillDefaults = false),
            powerOnOrder = activity.roles.sortedBy { it.powerOnOrder }.map { it.deviceId }.distinct(),
            powerOffOrder = activity.roles.sortedBy { it.powerOffOrder }.map { it.deviceId }.distinct(),
            enterSteps = ActivityGraphBuilder.parseActivityActions(raw["EnterActions"]),
            leaveSteps = ActivityGraphBuilder.parseActivityActions(raw["LeaveActions"]),
        )
    }

    private fun steps(body: JsonObject, key: String): List<String> =
        body[key]!!.jsonArray.map { s ->
            val o = s.jsonObject
            listOfNotNull(o["type"]?.jsonPrimitive?.content, o["deviceId"]?.jsonPrimitive?.content,
                o["command"]?.jsonPrimitive?.content, o["delay"]?.jsonPrimitive?.content)
                .filter { it.isNotEmpty() && it != "0" }.joinToString(":")
        }

    @Test
    fun devicesAndActivitiesBecomeTheAppsModel() {
        val snapshot = HarmonyNgConfigAdapter.toSnapshot(config())
        assertEquals(listOf("1", "2"), snapshot.devices.map { it.id })
        val tv = snapshot.devices.first { it.id == "1" }
        assertEquals("Living Room TV", tv.name)
        assertEquals(1, tv.transport)
        assertEquals(listOf("Hdmi1"), tv.inputs)
        assertEquals(listOf("10", "11"), snapshot.activities.map { it.id })
        assertEquals(listOf("Watch TV", "Media Player"), snapshot.activities.map { it.name })
    }

    @Test
    fun rolesAreGuessedFromDeviceTypes() {
        val snapshot = HarmonyNgConfigAdapter.toSnapshot(config())
        val media = snapshot.activities.first { it.id == "11" }
        val byType = media.roles.groupBy({ it.roleType }, { it.deviceId })
        assertEquals(listOf("1"), byType["DisplayActivityRole"])
        assertEquals(listOf("1"), byType["VolumeActivityRole"])
        assertEquals(listOf("2"), byType["PlayMovieActivityRole"])
    }

    @Test
    fun theInputStepBecomesTheRolesInput() {
        val snapshot = HarmonyNgConfigAdapter.toSnapshot(config())
        val watch = snapshot.activities.first { it.id == "10" }
        assertEquals("Hdmi1", watch.roles.first { it.roleType == "DisplayActivityRole" }.selectedInput)
        val draft = editDraft(snapshot, "10")
        assertEquals(listOf(SequenceStep.Command("1", "PowerOn"), SequenceStep.Delay(0.2)), draft.enterSteps)
    }

    @Test
    fun savingAnUnchangedActivityWritesTheSameSequences() {
        val cfg = config()
        val snapshot = HarmonyNgConfigAdapter.toSnapshot(cfg)
        for (id in listOf("10", "11")) {
            val built = ActivityGraphBuilder.buildActivityGraph(snapshot, editDraft(snapshot, id))
            val write = HarmonyNgConfigAdapter.fromBuiltGraph(built, cfg)
            val original = cfg.activities.first { it.id == id }
            assertEquals(id, write.ngId)
            val body = write.saveBody!!
            assertEquals(id, body["id"]!!.jsonPrimitive.content)
            assertEquals(original.name, body["name"]!!.jsonPrimitive.content)
            assertEquals(steps(original.raw, "startSequence"), steps(body, "startSequence"))
            assertEquals(steps(original.raw, "stopSequence"), steps(body, "stopSequence"))
        }
    }

    @Test
    fun theHubsKeyMapDrivesTheRemote() {
        val snapshot = HarmonyNgConfigAdapter.toSnapshot(config())
        val keys = ActivityGraphBuilder.resolveActivityRemoteKeyMap(snapshot, "11")
        assertEquals("1" to "VolumeUp", keys["VolumeUp"]!!.let { it.pressDeviceId to it.pressCommand })
        assertEquals("2" to "Select", keys["Select"]!!.let { it.pressDeviceId to it.pressCommand })
    }

    @Test
    fun anActivityWithoutKeysGetsTheEditorsDefaults() {
        val snapshot = HarmonyNgConfigAdapter.toSnapshot(config(keyMapJson = "{}"))
        val keys = ActivityGraphBuilder.resolveActivityRemoteKeyMap(snapshot, "11")
        assertEquals("1" to "VolumeUp", keys["VolumeUp"]!!.let { it.pressDeviceId to it.pressCommand })
        assertEquals("2" to "Select", keys["Select"]!!.let { it.pressDeviceId to it.pressCommand })
    }

    @Test
    fun editedKeysGoToTheKeyMapAndOtherBindingsStay() {
        val cfg = config()
        val snapshot = HarmonyNgConfigAdapter.toSnapshot(cfg)
        val draft = editDraft(snapshot, "11").let { d ->
            d.copy(
                name = "Media",
                buttons = d.buttons - "VolumeDown" +
                    ("Menu" to WizardButtonMapping("2", "Home", source = ButtonMappingSource.USER)) +
                    ("PrevChannel" to WizardButtonMapping("2", "Home", source = ButtonMappingSource.USER)),
            )
        }
        val write = HarmonyNgConfigAdapter.fromBuiltGraph(ActivityGraphBuilder.buildActivityGraph(snapshot, draft), cfg)
        assertEquals("Media", write.saveBody!!["name"]!!.jsonPrimitive.content)
        assertEquals("2" to "Home", write.bindings["Menu"])
        assertEquals("2" to "Home", write.bindings["Back"])
        assertNull(write.bindings["VolumeDown"])

        val merged = HarmonyNgConfigAdapter.mergeKeyMap(cfg.keyMap, "11", write.bindings, write.screenButtons)
        val entry = merged["activities"]!!.jsonObject["11"]!!.jsonObject
        assertEquals("poweroff", entry["PowerOffActivity"]!!.jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals("Home", entry["Menu"]!!.jsonObject["command"]!!.jsonPrimitive.content)
        assertEquals("command", entry["Menu"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertFalse("VolumeDown" in entry)
        assertTrue("Back" in entry)
        // The other activity and the device pages are untouched.
        assertEquals(cfg.keyMap["activities"]!!.jsonObject["10"], merged["activities"]!!.jsonObject["10"])
        assertEquals(cfg.keyMap["devices"], merged["devices"])
    }

    @Test
    fun aNewActivityIsSavedWithoutAnId() {
        val cfg = config()
        val snapshot = HarmonyNgConfigAdapter.toSnapshot(cfg)
        val draft = ActivityWizardDraft(
            name = "Movie Night",
            roles = listOf(
                WizardRoleDraft("DisplayActivityRole", "1", input = "Hdmi1"),
                WizardRoleDraft("PlayMovieActivityRole", "2"),
            ),
            buttons = mapOf("Select" to WizardButtonMapping("2", "Select")),
            powerOnOrder = listOf("1", "2"),
        )
        val write = HarmonyNgConfigAdapter.fromBuiltGraph(ActivityGraphBuilder.buildActivityGraph(snapshot, draft), cfg)
        assertNull(write.ngId)
        val body = write.saveBody!!
        assertNull(body["id"])
        assertEquals(listOf("1", "2"), body["deviceIds"]!!.jsonArray.map { it.jsonPrimitive.content })
        // The hub powers the devices on itself; the input follows.
        assertEquals(listOf("Command:1:InputHdmi1"), steps(body, "startSequence"))
        assertEquals("2" to "Select", write.bindings["Select"])
    }

    @Test
    fun deletingAnActivity() {
        val cfg = config()
        val snapshot = HarmonyNgConfigAdapter.toSnapshot(cfg)
        val write = HarmonyNgConfigAdapter.fromBuiltGraph(ActivityGraphBuilder.buildDeleteActivityGraph(snapshot, "10"), cfg)
        assertTrue(write.isDelete)
        assertEquals("10", write.ngId)
        val merged = HarmonyNgConfigAdapter.mergeKeyMap(cfg.keyMap, "10", null)
        assertFalse("10" in merged["activities"]!!.jsonObject)
    }

    @Test
    fun sequencesTheEditorCantShowAreKept() {
        val withSwitched = activities.replace(
            """{"type":"Command","command":"Home","deviceId":"2"}""",
            """{"type":"Switched"},{"type":"Command","command":"Home","deviceId":"2","hold":800}""",
        )
        val cfg = config(activitiesJson = withSwitched)
        val snapshot = HarmonyNgConfigAdapter.toSnapshot(cfg)
        val draft = editDraft(snapshot, "11")
        assertNull(draft.enterSteps)
        val write = HarmonyNgConfigAdapter.fromBuiltGraph(
            ActivityGraphBuilder.buildActivityGraph(snapshot, draft.copy(name = "Renamed")), cfg,
        )
        val start = write.saveBody!!["startSequence"]!!.jsonArray.map { it.jsonObject }
        assertEquals("Switched", start[3]["type"]!!.jsonPrimitive.content)
        assertEquals("800", start[4]["hold"]!!.jsonPrimitive.content)
    }

    @Test
    fun deviceSettingsBecomeADeviceSave() {
        val tv = config().devices.first { it.id == "1" }
        fun settings(type: PowerType) = DeviceSettings(
            hasPowerFeature = true, interKeyDelayMs = 150, interDeviceDelayMs = 600, repeats = 2,
            powerType = type, powerOn = "PowerOn", powerOff = "PowerOff", powerToggle = "PowerOn",
            powerOnDelayMs = 4000, alwaysOn = false, onBetweenActivities = false,
            isIrDevice = true, irOutput = IrOutput.EXTERNAL_1,
        )
        val discrete = HarmonyNgConfigAdapter.deviceSettingsBody(tv, settings(PowerType.DISCRETE))
        assertEquals("1", discrete["deviceId"]!!.jsonPrimitive.content)
        assertEquals("150", discrete["interKeyDelay"]!!.jsonPrimitive.content)
        assertEquals("2", discrete["pressMinRepeats"]!!.jsonPrimitive.content)
        assertEquals("2", discrete["controlPort"]!!.jsonPrimitive.content)
        assertEquals("PowerOff", discrete["powerOffSequence"]!!.jsonArray[0].jsonObject["command"]!!.jsonPrimitive.content)
        val none = HarmonyNgConfigAdapter.deviceSettingsBody(tv, settings(PowerType.NONE))
        assertEquals(0, none["powerOnSequence"]!!.jsonArray.size)
        assertEquals("true", none["isPowerAlwaysOn"]!!.jsonPrimitive.content)
    }

    @Test
    fun deviceSettingsAreReadBack() {
        val snapshot = HarmonyNgConfigAdapter.toSnapshot(config())
        val entry = app.melodious.protocol.model.DeviceSettingsModel.deviceEntry(snapshot, "1")!!
        val read = app.melodious.protocol.model.DeviceSettingsModel.read(entry)
        assertEquals(PowerType.DISCRETE, read.powerType)
        assertEquals("PowerOn", read.powerOn)
        assertEquals("PowerOff", read.powerOff)
        assertEquals(1500, read.powerOnDelayMs)
        assertEquals(IrOutput.ALL, read.irOutput)
        val player = app.melodious.protocol.model.DeviceSettingsModel.read(
            app.melodious.protocol.model.DeviceSettingsModel.deviceEntry(snapshot, "2")!!,
        )
        assertEquals(PowerType.TOGGLE, player.powerType)
        assertEquals("PowerToggle", player.powerToggle)
    }

    @Test
    fun textIdsGetStableNumbers() {
        val ids = HarmonyNgConfigAdapter.IdMap(listOf("1", "tv-living", "42", "007"))
        assertEquals("1", ids.app("1"))
        assertEquals("42", ids.app("42"))
        val tv = ids.app("tv-living")
        assertNotNull(tv.toIntOrNull())
        assertEquals("tv-living", ids.ng(tv))
        assertEquals("007", ids.ng(ids.app("007")))
        assertEquals(tv, HarmonyNgConfigAdapter.IdMap(listOf("tv-living")).app("tv-living"))
    }

    @Test
    fun screenButtonsRoundTrip() {
        val withScreen = keyMap.replace(
            """"11":{""",
            """"11":{"screen_buttons":[{"label":"Home","deviceId":"2","command":"Home","icon":"home.png"},{"label":"Sleep","action":"sleep_timer"}],""",
        )
        val cfg = config(keyMapJson = withScreen)
        val snapshot = HarmonyNgConfigAdapter.toSnapshot(cfg)
        val soft = ActivityGraphBuilder.resolveActivitySoftButtons(snapshot, "11")
        assertEquals(listOf("Home"), soft.map { it.label })
        val write = HarmonyNgConfigAdapter.fromBuiltGraph(
            ActivityGraphBuilder.buildActivityGraph(snapshot, editDraft(snapshot, "11")), cfg,
        )
        assertEquals(listOf(HarmonyNgConfigAdapter.ScreenButton("Home", "2", "Home")), write.screenButtons)
        val merged = HarmonyNgConfigAdapter.mergeKeyMap(cfg.keyMap, "11", write.bindings, write.screenButtons)
        val buttons = merged["activities"]!!.jsonObject["11"]!!.jsonObject["screen_buttons"]!!.jsonArray.map { it.jsonObject }
        assertEquals("home.png", buttons[0]["icon"]!!.jsonPrimitive.content)
        assertEquals("sleep_timer", buttons[1]["action"]!!.jsonPrimitive.content)
    }
}
