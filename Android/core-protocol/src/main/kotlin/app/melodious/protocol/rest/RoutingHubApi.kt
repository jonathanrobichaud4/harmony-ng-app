package app.melodious.protocol.rest

import app.melodious.protocol.catalog.BUILTIN_HUB_PROTOCOLS
import app.melodious.protocol.catalog.CatalogCommandRow
import app.melodious.protocol.catalog.HubCatalogSupport
import app.melodious.protocol.graph.ActivityGraphBuilder
import app.melodious.protocol.harmonyng.HarmonyNgHubApi
import app.melodious.protocol.ir.IrProtocolTools
import app.melodious.protocol.model.BluetoothSetup
import app.melodious.protocol.model.BtAdapterStatus
import app.melodious.protocol.model.BtTextHelperStatus
import app.melodious.protocol.model.HubConfigSnapshot
import app.melodious.protocol.model.HubEndpoint
import app.melodious.protocol.model.HubRestoreSupport
import app.melodious.protocol.model.IrCaptureAnalysis
import app.melodious.protocol.model.OwnerBundleRestoreResult
import app.melodious.protocol.model.SavedBtDevice
import app.melodious.protocol.model.SystemStatusSnapshot
import app.melodious.protocol.update.HubSoftware
import kotlinx.serialization.json.JsonObject

/**
 * The hub operations the app uses, sent to the client that speaks the hub's API: Melodious'
 * [CodexHubRestClient], or [HarmonyNgHubApi] for a hub whose [HubEndpoint.kind] is Harmony-NG.
 * Operations a Harmony-NG hub doesn't offer through the app fail with a message that points to
 * the hub's own web console.
 *
 * One method per call MelodiousViewModel makes, with CodexHubRestClient's signature. To add one,
 * copy its signature here and route it.
 */
class RoutingHubApi(
    val codex: CodexHubRestClient = CodexHubRestClient(),
    val ng: HarmonyNgHubApi = HarmonyNgHubApi(),
) {
    /** [endpoint] as a Harmony-NG hub when its host runs Harmony-NG, else null. */
    suspend fun detectHarmonyNg(endpoint: HubEndpoint): HubEndpoint? = ng.detect(endpoint)

    suspend fun btCall(endpoint: HubEndpoint, action: String, type: String = BluetoothSetup.DEFAULT_PROFILE, bdaddr: String = "", name: String? = null, code: String = "", pin: String = "", timeoutSeconds: Int? = null, gapMs: Int? = null): BtAdapterStatus =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Bluetooth setup") else codex.btCall(endpoint = endpoint, action = action, type = type, bdaddr = bdaddr, name = name, code = code, pin = pin, timeoutSeconds = timeoutSeconds, gapMs = gapMs)

    suspend fun captureIrSignal(endpoint: HubEndpoint, timeoutSeconds: Int = 8): IrCaptureAnalysis =
        if (endpoint.isHarmonyNg) ng.captureIrSignal(endpoint = endpoint, timeoutSeconds = timeoutSeconds) else codex.captureIrSignal(endpoint = endpoint, timeoutSeconds = timeoutSeconds)

    suspend fun deleteBtCommand(endpoint: HubEndpoint, deviceId: String, command: String): String =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Bluetooth keyboard scripts") else codex.deleteBtCommand(endpoint = endpoint, deviceId = deviceId, command = command)

    suspend fun deleteBtDevice(endpoint: HubEndpoint, deviceId: String): String =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Bluetooth keyboards") else codex.deleteBtDevice(endpoint = endpoint, deviceId = deviceId)

    suspend fun downloadOwnerBundle(endpoint: HubEndpoint): String =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Backup in Melodious format") else codex.downloadOwnerBundle(endpoint = endpoint)

    suspend fun getActivityConfig(endpoint: HubEndpoint): HubConfigSnapshot =
        if (endpoint.isHarmonyNg) ng.getActivityConfig(endpoint = endpoint) else codex.getActivityConfig(endpoint = endpoint)

    suspend fun getActivityState(endpoint: HubEndpoint): String =
        if (endpoint.isHarmonyNg) ng.getActivityState(endpoint = endpoint) else codex.getActivityState(endpoint = endpoint)

    suspend fun getBtTextStatus(endpoint: HubEndpoint): BtTextHelperStatus =
        if (endpoint.isHarmonyNg) ng.getBtTextStatus(endpoint = endpoint) else codex.getBtTextStatus(endpoint = endpoint)

    suspend fun getDeviceState(endpoint: HubEndpoint): Map<String, String?> =
        if (endpoint.isHarmonyNg) ng.getDeviceState(endpoint = endpoint) else codex.getDeviceState(endpoint = endpoint)

    suspend fun getFavorites(endpoint: HubEndpoint, deviceId: String): JsonObject =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Favorite channels") else codex.getFavorites(endpoint = endpoint, deviceId = deviceId)

    suspend fun getHaState(endpoint: HubEndpoint, since: Long?): HaStatePoll =
        if (endpoint.isHarmonyNg) ng.getHaState(endpoint = endpoint, since = since) else codex.getHaState(endpoint = endpoint, since = since)

    suspend fun getHomeControlDevices(endpoint: HubEndpoint): List<app.melodious.protocol.model.HomeControlDevice> =
        if (endpoint.isHarmonyNg) ng.getHomeControlDevices(endpoint = endpoint) else codex.getHomeControlDevices(endpoint = endpoint)

    suspend fun getHubCatalogSupport(endpoint: HubEndpoint): HubCatalogSupport =
        if (endpoint.isHarmonyNg) ng.getHubCatalogSupport(endpoint = endpoint) else codex.getHubCatalogSupport(endpoint = endpoint)

    suspend fun getHubRestoreSupport(endpoint: HubEndpoint): HubRestoreSupport =
        if (endpoint.isHarmonyNg) ng.getHubRestoreSupport(endpoint = endpoint) else codex.getHubRestoreSupport(endpoint = endpoint)

    suspend fun getHubSoftware(endpoint: HubEndpoint): HubSoftware? =
        if (endpoint.isHarmonyNg) ng.getHubSoftware(endpoint = endpoint) else codex.getHubSoftware(endpoint = endpoint)

    suspend fun getPairedRemoteEquadIds(endpoint: HubEndpoint): List<String> =
        if (endpoint.isHarmonyNg) ng.getPairedRemoteEquadIds(endpoint = endpoint) else codex.getPairedRemoteEquadIds(endpoint = endpoint)

    suspend fun getRemoteImage(endpoint: HubEndpoint, name: String): ByteArray? =
        if (endpoint.isHarmonyNg) ng.getRemoteImage(endpoint = endpoint, name = name) else codex.getRemoteImage(endpoint = endpoint, name = name)

    suspend fun getSavedBtDevices(endpoint: HubEndpoint): List<SavedBtDevice> =
        if (endpoint.isHarmonyNg) ng.getSavedBtDevices(endpoint = endpoint) else codex.getSavedBtDevices(endpoint = endpoint)

    suspend fun getSupportedHubProtocolNames(endpoint: HubEndpoint, builtin: List<String> = BUILTIN_HUB_PROTOCOLS): List<String> =
        if (endpoint.isHarmonyNg) ng.getSupportedHubProtocolNames(endpoint = endpoint, builtin = builtin) else codex.getSupportedHubProtocolNames(endpoint = endpoint, builtin = builtin)

    suspend fun getSystemStatus(endpoint: HubEndpoint): SystemStatusSnapshot =
        if (endpoint.isHarmonyNg) ng.getSystemStatus(endpoint = endpoint) else codex.getSystemStatus(endpoint = endpoint)

    suspend fun importCatalogCommands(endpoint: HubEndpoint, deviceId: String, rows: List<CatalogCommandRow>, protocols: List<JsonObject> = emptyList()): JsonObject =
        if (endpoint.isHarmonyNg) ng.importCatalogCommands(endpoint = endpoint, deviceId = deviceId, rows = rows, protocols = protocols) else codex.importCatalogCommands(endpoint = endpoint, deviceId = deviceId, rows = rows, protocols = protocols)

    suspend fun importIrdbCommands(endpoint: HubEndpoint, deviceId: String, payloadLines: String): JsonObject =
        if (endpoint.isHarmonyNg) ng.importIrdbCommands(endpoint = endpoint, deviceId = deviceId, payloadLines = payloadLines) else codex.importIrdbCommands(endpoint = endpoint, deviceId = deviceId, payloadLines = payloadLines)

    suspend fun irBatchSend(endpoint: HubEndpoint, deviceId: String, commands: List<String>, delayMs: Int = 120, dryRun: Boolean = false, runId: String = IrProtocolTools.makeRunId()): JsonObject =
        if (endpoint.isHarmonyNg) ng.irBatchSend(endpoint = endpoint, deviceId = deviceId, commands = commands, delayMs = delayMs, dryRun = dryRun, runId = runId) else codex.irBatchSend(endpoint = endpoint, deviceId = deviceId, commands = commands, delayMs = delayMs, dryRun = dryRun, runId = runId)

    suspend fun irCancelBatch(endpoint: HubEndpoint, runId: String): JsonObject =
        if (endpoint.isHarmonyNg) ng.irCancelBatch(endpoint = endpoint, runId = runId) else codex.irCancelBatch(endpoint = endpoint, runId = runId)

    suspend fun irSend(endpoint: HubEndpoint, deviceId: String, command: String, functionId: Int? = null, activityId: String? = null): JsonObject =
        if (endpoint.isHarmonyNg) ng.irSend(endpoint = endpoint, deviceId = deviceId, command = command, functionId = functionId, activityId = activityId) else codex.irSend(endpoint = endpoint, deviceId = deviceId, command = command, functionId = functionId, activityId = activityId)

    suspend fun pollStateDigest(endpoint: HubEndpoint, lastVersion: String?): HubStatePoll =
        if (endpoint.isHarmonyNg) ng.pollStateDigest(endpoint = endpoint, lastVersion = lastVersion) else codex.pollStateDigest(endpoint = endpoint, lastVersion = lastVersion)

    suspend fun powerOff(endpoint: HubEndpoint): JsonObject =
        if (endpoint.isHarmonyNg) ng.powerOff(endpoint = endpoint) else codex.powerOff(endpoint = endpoint)

    suspend fun removeHomeControlDevice(endpoint: HubEndpoint, deviceId: String, dryRun: Boolean = false): JsonObject =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Home Control") else codex.removeHomeControlDevice(endpoint = endpoint, deviceId = deviceId, dryRun = dryRun)

    suspend fun restoreHomeControlDevice(endpoint: HubEndpoint, deviceId: String): JsonObject =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Home Control") else codex.restoreHomeControlDevice(endpoint = endpoint, deviceId = deviceId)

    suspend fun restoreOwnerBundle(endpoint: HubEndpoint, bundleJson: String, accounts: Boolean = false, devicesOnly: Boolean = false, force: Boolean = false): OwnerBundleRestoreResult =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Restoring a Melodious backup") else codex.restoreOwnerBundle(endpoint = endpoint, bundleJson = bundleJson, accounts = accounts, devicesOnly = devicesOnly, force = force)

    suspend fun runActivity(endpoint: HubEndpoint, activityId: String): JsonObject =
        if (endpoint.isHarmonyNg) ng.runActivity(endpoint = endpoint, activityId = activityId) else codex.runActivity(endpoint = endpoint, activityId = activityId)

    suspend fun saveActivityGraph(endpoint: HubEndpoint, baseRevision: String, builtGraph: ActivityGraphBuilder.BuiltActivityGraph, syncRemote: Boolean = true): JsonObject =
        if (endpoint.isHarmonyNg) ng.saveActivityGraph(endpoint = endpoint, baseRevision = baseRevision, builtGraph = builtGraph, syncRemote = syncRemote) else codex.saveActivityGraph(endpoint = endpoint, baseRevision = baseRevision, builtGraph = builtGraph, syncRemote = syncRemote)

    suspend fun saveBtCommand(endpoint: HubEndpoint, deviceId: String, name: String, script: String, delayMs: Int, oldName: String = ""): String =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Bluetooth keyboard scripts") else codex.saveBtCommand(endpoint = endpoint, deviceId = deviceId, name = name, script = script, delayMs = delayMs, oldName = oldName)

    suspend fun saveBtDevice(endpoint: HubEndpoint, name: String, type: String, address: String): String =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Bluetooth keyboards") else codex.saveBtDevice(endpoint = endpoint, name = name, type = type, address = address)

    suspend fun saveDeviceKeys(endpoint: HubEndpoint, deviceId: String, changes: Map<String, String?>, reset: Boolean): JsonObject =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Device key editing") else codex.saveDeviceKeys(endpoint = endpoint, deviceId = deviceId, changes = changes, reset = reset)

    suspend fun saveDeviceScreen(endpoint: HubEndpoint, deviceId: String, remove: Boolean): JsonObject =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Device screens for the Touch") else codex.saveDeviceScreen(endpoint = endpoint, deviceId = deviceId, remove = remove)

    suspend fun saveDeviceScreenRows(endpoint: HubEndpoint, deviceId: String, rows: List<app.melodious.protocol.model.DeviceScreenRow>): JsonObject =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Device screens for the Touch") else codex.saveDeviceScreenRows(endpoint = endpoint, deviceId = deviceId, rows = rows)

    suspend fun saveDeviceSettings(endpoint: HubEndpoint, deviceId: String, settings: app.melodious.protocol.model.DeviceSettings): JsonObject =
        if (endpoint.isHarmonyNg) ng.saveDeviceSettings(endpoint = endpoint, deviceId = deviceId, settings = settings) else codex.saveDeviceSettings(endpoint = endpoint, deviceId = deviceId, settings = settings)

    suspend fun saveFavorites(endpoint: HubEndpoint, body: JsonObject): JsonObject =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Favorite channels") else codex.saveFavorites(endpoint = endpoint, body = body)

    suspend fun saveIrCommand(endpoint: HubEndpoint, deviceId: String, name: String, mode: String, raw: String = "", keycode: String = "", nec: String = "", protocol: String = "2"): String =
        if (endpoint.isHarmonyNg) ng.saveIrCommand(endpoint = endpoint, deviceId = deviceId, name = name, mode = mode, raw = raw, keycode = keycode, nec = nec, protocol = protocol) else codex.saveIrCommand(endpoint = endpoint, deviceId = deviceId, name = name, mode = mode, raw = raw, keycode = keycode, nec = nec, protocol = protocol)

    suspend fun sendBtText(endpoint: HubEndpoint, text: String): JsonObject =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Bluetooth text entry") else codex.sendBtText(endpoint = endpoint, text = text)

    suspend fun sendSavedBtCommand(endpoint: HubEndpoint, deviceId: String, command: String): String =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Bluetooth keyboard scripts") else codex.sendSavedBtCommand(endpoint = endpoint, deviceId = deviceId, command = command)

    suspend fun setBtHarmonyDevice(endpoint: HubEndpoint, deviceId: String, publish: Boolean): JsonObject =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Bluetooth keyboards") else codex.setBtHarmonyDevice(endpoint = endpoint, deviceId = deviceId, publish = publish)

    suspend fun setHubLed(endpoint: HubEndpoint, action: String = "fire_command"): JsonObject =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("The hub light test") else codex.setHubLed(endpoint = endpoint, action = action)

    suspend fun setTrackedState(endpoint: HubEndpoint, deviceId: String, value: String): JsonObject =
        if (endpoint.isHarmonyNg) throw HarmonyNgHubApi.notOnHarmonyNg("Device state correction") else codex.setTrackedState(endpoint = endpoint, deviceId = deviceId, value = value)

    suspend fun testLearnedIr(endpoint: HubEndpoint, deviceId: String, name: String, mode: String, raw: String = "", keycode: String = "", nec: String = "", protocol: String = "2"): JsonObject =
        if (endpoint.isHarmonyNg) ng.testLearnedIr(endpoint = endpoint, deviceId = deviceId, name = name, mode = mode, raw = raw, keycode = keycode, nec = nec, protocol = protocol) else codex.testLearnedIr(endpoint = endpoint, deviceId = deviceId, name = name, mode = mode, raw = raw, keycode = keycode, nec = nec, protocol = protocol)
}
