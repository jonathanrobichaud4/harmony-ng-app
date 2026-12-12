package app.melodious.protocol.harmonyng

import app.melodious.protocol.graph.ActivityGraphBuilder
import app.melodious.protocol.hbus.HBusWebSocketClient
import app.melodious.protocol.model.ActivityWizardDraft
import app.melodious.protocol.model.ButtonMappingSource
import app.melodious.protocol.model.DeviceSettingsModel
import app.melodious.protocol.model.HubEndpoint
import app.melodious.protocol.model.HubKind
import app.melodious.protocol.model.WizardButtonMapping
import app.melodious.protocol.model.WizardRoleDraft
import app.melodious.protocol.rest.RoutingHubApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Runs the app's Harmony-NG code against a real `hub_daemon`: set HARMONY_NG_TEST_HOST to
 * `host:port` of one started with harmony-ng's tests/hub_harness.py (dry run, mock hardware,
 * its sample configuration). Skipped without it. The test changes the hub's configuration.
 */
class HarmonyNgLiveHubTest {
    private val target = System.getenv("HARMONY_NG_TEST_HOST").orEmpty()
    private val api = RoutingHubApi()
    private val rest = HarmonyNgRestClient()

    private fun endpoint(): HubEndpoint {
        assumeTrue("HARMONY_NG_TEST_HOST not set", target.isNotEmpty())
        val (host, port) = target.split(":").let { it[0] to (it.getOrNull(1)?.toInt() ?: HARMONY_NG_PORT) }
        return runBlocking { api.detectHarmonyNg(HubEndpoint(name = "Hub", host = host, webUiPort = port)) }
            ?: error("No Harmony-NG hub at $target")
    }

    private suspend fun waitForActivity(ep: HubEndpoint, id: String) {
        withTimeout(15_000) {
            while (api.getActivityState(ep) != id || rest.activityState(ep).state != 2 && id != "-1") delay(200)
        }
    }

    @Test
    fun detectsTheHub() {
        val ep = endpoint()
        assertEquals(HubKind.HARMONY_NG, ep.kind)
        assertTrue(ep.firmware.startsWith("Harmony-NG"))
        // Melodious' port is not Harmony-NG.
        assertNull(runBlocking { api.detectHarmonyNg(ep.copy(kind = HubKind.MELODIOUS, webUiPort = 8080, host = "127.0.0.1")) }
            ?.takeIf { it.webUiPort == 8080 })
    }

    @Test
    fun readsTheConfigurationAndRunsActivities(): Unit = runBlocking {
        val ep = endpoint()
        val snapshot = api.getActivityConfig(ep)
        assertTrue(snapshot.activities.any { it.id == "10" && it.name.isNotBlank() })
        assertTrue(snapshot.devices.any { it.id == "1" })

        api.runActivity(ep, "10")
        waitForActivity(ep, "10")
        val poll = api.pollStateDigest(ep, null)
        assertEquals("10", poll.activityId)
        assertEquals(2, poll.activityStatus)
        assertEquals(false, api.pollStateDigest(ep, poll.version).changed)

        api.irSend(ep, "1", "VolumeUp")
        api.powerOff(ep)
        waitForActivity(ep, "-1")
    }

    @Test
    fun liveUpdatesHoldsSleepTimerAndHelp(): Unit = runBlocking {
        val ep = endpoint()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ws = HBusWebSocketClient(scope)
        try {
            ws.connect(ep)
            withTimeout(5_000) { ws.connectionState.first { it is HBusWebSocketClient.ConnectionState.Connected } }
            api.runActivity(ep, "11")
            val running = withTimeout(15_000) { ws.stateEvents.first { it.activityId == "11" && it.activityStatus == 2 } }
            assertEquals("11", running.activityId)

            ws.startButtonHold("1", "VolumeUp")
            delay(700)
            ws.stopButtonHold("1", "VolumeUp")

            val sleep = ws.request("harmony.engine?setsleeptimer", JsonObject(mapOf("interval" to JsonPrimitive(1800))))
            assertEquals("200", sleep?.get("code")?.jsonPrimitive?.content)
            val timer = rest.sleepTimer(ep)
            assertEquals("30", timer["minutes"]?.jsonPrimitive?.content)
            val cancel = ws.request("harmony.engine?setsleeptimer", JsonObject(mapOf("interval" to JsonPrimitive(-1))))
            assertEquals("200", cancel?.get("code")?.jsonPrimitive?.content)

            val help = ws.request("harmony.engine?helpdiscretes", JsonObject(mapOf("activityId" to JsonPrimitive("11"))), 30_000)
            assertEquals("200", help?.get("code")?.jsonPrimitive?.content)

            api.powerOff(ep)
            withTimeout(15_000) { ws.stateEvents.first { it.activityId == "-1" && it.activityStatus == 0 } }
        } finally {
            ws.disconnect()
            scope.cancel()
        }
    }

    @Test
    fun editsCreatesAndDeletesActivities(): Unit = runBlocking {
        val ep = endpoint()
        var snapshot = api.getActivityConfig(ep)
        val activity = snapshot.activities.first { it.id == "11" }
        val existing = ActivityGraphBuilder.resolveActivityButtons(snapshot, "11").mapValues { (_, r) ->
            WizardButtonMapping(r.pressDeviceId, r.pressCommand, source = ButtonMappingSource.EXISTING)
        }
        val raw = (snapshot.activityList["Activities"] as JsonArray).map { it.jsonObject }
            .first { it["Id-"]!!.jsonPrimitive.content == "11" }
        val draft = ActivityWizardDraft(
            editActivityId = "11",
            name = "Media (edited)",
            roles = activity.roles.map { WizardRoleDraft(it.roleType, it.deviceId, it.selectedInput) },
            buttons = existing + ("Menu" to WizardButtonMapping("2", "Home", source = ButtonMappingSource.USER)),
            powerOnOrder = activity.roles.sortedBy { it.powerOnOrder }.map { it.deviceId }.distinct(),
            enterSteps = ActivityGraphBuilder.parseActivityActions(raw["EnterActions"]),
            leaveSteps = ActivityGraphBuilder.parseActivityActions(raw["LeaveActions"]),
        )
        val before = rest.activities(ep).first { it.id == "11" }
        api.saveActivityGraph(ep, snapshot.revision, ActivityGraphBuilder.buildActivityGraph(snapshot, draft))
        val after = rest.activities(ep).first { it.id == "11" }
        assertEquals("Media (edited)", after.name)
        assertEquals(before.startSequence.map { it.type to it.command }, after.startSequence.map { it.type to it.command })
        assertEquals(before.stopSequence.map { it.command }, after.stopSequence.map { it.command })
        val map = rest.keyMap(ep)
        val menu = map["activities"]!!.jsonObject["11"]!!.jsonObject["Menu"]!!.jsonObject
        assertEquals("Home", menu["command"]!!.jsonPrimitive.content)
        assertEquals("poweroff", map["activities"]!!.jsonObject["11"]!!.jsonObject["PowerOffActivity"]!!.jsonObject["action"]!!.jsonPrimitive.content)

        // A new activity: the hub gives it the lowest free id.
        snapshot = api.getActivityConfig(ep)
        val created = ActivityWizardDraft(
            name = "Movie Night",
            roles = listOf(WizardRoleDraft("DisplayActivityRole", "1", input = "Hdmi1"), WizardRoleDraft("PlayMovieActivityRole", "2")),
            buttons = mapOf("Select" to WizardButtonMapping("2", "Select")),
            powerOnOrder = listOf("1", "2"),
        )
        val reply = api.saveActivityGraph(ep, snapshot.revision, ActivityGraphBuilder.buildActivityGraph(snapshot, created))
        val newId = reply["activityId"]!!.jsonPrimitive.content
        val saved = rest.activities(ep).first { it.id == newId }
        assertEquals("Movie Night", saved.name)
        assertEquals(listOf("1", "2"), saved.deviceIds)
        assertEquals(listOf("InputHdmi1"), saved.startSequence.map { it.command })
        assertNotNull(rest.keyMap(ep)["activities"]!!.jsonObject[newId])

        snapshot = api.getActivityConfig(ep)
        api.saveActivityGraph(ep, snapshot.revision, ActivityGraphBuilder.buildDeleteActivityGraph(snapshot, newId))
        assertTrue(rest.activities(ep).none { it.id == newId })
        assertNull(rest.keyMap(ep)["activities"]!!.jsonObject[newId])
    }

    @Test
    fun deviceSettingsAndCommands(): Unit = runBlocking {
        val ep = endpoint()
        val snapshot = api.getActivityConfig(ep)
        val settings = DeviceSettingsModel.read(DeviceSettingsModel.deviceEntry(snapshot, "2")!!)
        api.saveDeviceSettings(ep, "2", settings.copy(interKeyDelayMs = 250, powerOnDelayMs = 3000))
        val device = rest.inventory(ep).first { it.id == "2" }
        assertEquals(250, device.interKeyDelay)
        assertEquals(3000, device.powerOnDelay)
        assertEquals(listOf("PowerToggle"), device.powerOnSequence.map { it.command })

        val pronto = "0000 006D 0022 0002 0157 00AC 0015 0016 0015 0016 0015 0041 0015 0016 0015 0016 0015 0016 " +
            "0015 0016 0015 0016 0015 0041 0015 0041 0015 0016 0015 0041 0015 0041 0015 0041 0015 0041 0015 0041 " +
            "0015 0016 0015 0016 0015 0016 0015 0041 0015 0016 0015 0016 0015 0016 0015 0016 0015 0041 0015 0041 " +
            "0015 0041 0015 0016 0015 0041 0015 0041 0015 0041 0015 0041 0015 0689 0157 0056 0015 0E94"
        api.importIrdbCommands(ep, "2", "Back|raw|$pronto\nInfo|raw|$pronto")
        val names = rest.inventory(ep).first { it.id == "2" }.commands.map { it.name }
        assertTrue(names.containsAll(listOf("Back", "Info")))
        api.saveIrCommand(ep, "2", "Guide", "raw", raw = pronto)
        assertTrue(rest.inventory(ep).first { it.id == "2" }.commands.any { it.name == "Guide" })

        val status = api.getSystemStatus(ep)
        assertTrue(status.firmware.startsWith("Harmony-NG"))
    }
}
