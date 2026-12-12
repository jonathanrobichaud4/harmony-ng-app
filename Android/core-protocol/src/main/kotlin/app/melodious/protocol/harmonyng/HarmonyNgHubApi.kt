package app.melodious.protocol.harmonyng

import app.melodious.protocol.catalog.BUILTIN_HUB_PROTOCOLS
import app.melodious.protocol.catalog.CatalogCommandRow
import app.melodious.protocol.catalog.HubCatalogSupport
import app.melodious.protocol.graph.ActivityGraphBuilder
import app.melodious.protocol.ir.IrProtocolTools
import app.melodious.protocol.model.BtTextHelperStatus
import app.melodious.protocol.model.DeviceSettings
import app.melodious.protocol.model.HaStateEnvelope
import app.melodious.protocol.model.HubConfigSnapshot
import app.melodious.protocol.model.HubEndpoint
import app.melodious.protocol.model.HubRestoreSupport
import app.melodious.protocol.model.IrCaptureAnalysis
import app.melodious.protocol.model.SavedBtDevice
import app.melodious.protocol.model.SystemStatusSnapshot
import app.melodious.protocol.rest.HaStatePoll
import app.melodious.protocol.rest.HubApiException
import app.melodious.protocol.rest.HubStatePoll
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The app's hub operations for a Harmony-NG hub. Method names and parameters match
 * [app.melodious.protocol.rest.CodexHubRestClient], so [app.melodious.protocol.rest.RoutingHubApi]
 * can send each call to the client that speaks the hub's API.
 *
 * What a Harmony-NG hub does not offer through this app (Melodious' Bluetooth keyboard helper,
 * Home Control, backups in Melodious' format, hub updates) answers [notOnHarmonyNg]; the hub's
 * own web console on port 8089 covers those.
 */
class HarmonyNgHubApi(
    private val rest: HarmonyNgRestClient = HarmonyNgRestClient(),
) {
    companion object {
        fun notOnHarmonyNg(what: String): HubApiException =
            HubApiException("$what isn't available on a Harmony-NG hub from this app; use the hub's web console (port 8089)", 501)

        /** A version string for [HubStatePoll]: changes whenever the activity or its state does. */
        fun stateVersion(state: NgActivityState): String =
            "${state.activityId}|${state.state}|${state.queued.orEmpty()}"
    }

    /** The id map of the last configuration read, per hub: keys must not wait for a full reload. */
    private val idMaps = java.util.concurrent.ConcurrentHashMap<String, HarmonyNgConfigAdapter.IdMap>()

    private fun hubKey(endpoint: HubEndpoint) = "${endpoint.host}:${endpoint.webUiPort}"

    private suspend fun config(endpoint: HubEndpoint): NgConfig =
        rest.config(endpoint).also { idMaps[hubKey(endpoint)] = HarmonyNgConfigAdapter.idMap(it) }

    /** Ids the hub stores as numbers are the app's ids too; only stand-ins need the map. */
    private suspend fun ids(endpoint: HubEndpoint): HarmonyNgConfigAdapter.IdMap =
        idMaps[hubKey(endpoint)] ?: HarmonyNgConfigAdapter.idMap(config(endpoint))

    /**
     * Whether [endpoint]'s host runs Harmony-NG: asks `/health` on the endpoint's port when that
     * is 8089 or any port other than Melodious' 8080, else on 8089. Returns the endpoint to use
     * (kind, port, hub id and name filled in), or null.
     */
    suspend fun detect(endpoint: HubEndpoint): HubEndpoint? {
        val ports = listOf(endpoint.webUiPort, HARMONY_NG_PORT).filter { it != 8080 && it != 8787 }.distinct()
        for (port in ports) {
            val info = rest.probe(endpoint.host, port, endpoint.basicAuthHeader) ?: continue
            return endpoint.copy(
                kind = app.melodious.protocol.model.HubKind.HARMONY_NG,
                webUiPort = port,
                hubId = endpoint.hubId.ifBlank { info.hubId },
                name = if (endpoint.name.isBlank() || endpoint.name == "Hub" || endpoint.name.startsWith("Hub (")) {
                    info.hubName.ifBlank { endpoint.name }
                } else endpoint.name,
                firmware = "Harmony-NG ${info.version}".trim(),
                isSimulated = false,
            )
        }
        return null
    }

    private suspend fun ngDeviceId(endpoint: HubEndpoint, appDeviceId: String): String =
        ids(endpoint).ng(appDeviceId)

    // ------------------------------------------------------------------ configuration and state

    suspend fun getActivityConfig(endpoint: HubEndpoint): HubConfigSnapshot {
        val cfg = config(endpoint)
        return HarmonyNgConfigAdapter.toSnapshot(cfg, revision = cfg.activities.size.toString())
    }

    suspend fun getActivityState(endpoint: HubEndpoint): String {
        val state = rest.activityState(endpoint)
        return mapActivityId(endpoint, state.activityId)
    }

    suspend fun pollStateDigest(endpoint: HubEndpoint, lastVersion: String?): HubStatePoll {
        val state = rest.activityState(endpoint)
        val version = stateVersion(state)
        val changed = version != lastVersion
        return HubStatePoll(
            changed = changed,
            version = version,
            activityId = if (changed) mapActivityId(endpoint, state.activityId) else null,
            activityStatus = if (changed) state.state else null,
        )
    }

    private suspend fun mapActivityId(endpoint: HubEndpoint, ngId: String): String {
        if (ngId == "-1" || ngId.toIntOrNull() != null) return ngId
        return ids(endpoint).app(ngId)
    }

    suspend fun getHaState(endpoint: HubEndpoint, since: Long?): HaStatePoll =
        HaStatePoll(changed = false, envelope = HaStateEnvelope(since ?: 0, false, emptyList()))

    // ------------------------------------------------------------------ activities

    suspend fun runActivity(endpoint: HubEndpoint, activityId: String): JsonObject {
        if (activityId == "-1") return powerOff(endpoint)
        val ngId = ids(endpoint).ng(activityId)
        return rest.startActivity(endpoint, ngId)
    }

    suspend fun powerOff(endpoint: HubEndpoint): JsonObject = rest.powerOff(endpoint)

    /**
     * Saves one activity the editor built (or deletes it): its devices and sequences through
     * `POST /api/activity-save`, its keys and on-screen buttons in slot 1's key map.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun saveActivityGraph(
        endpoint: HubEndpoint,
        baseRevision: String,
        builtGraph: ActivityGraphBuilder.BuiltActivityGraph,
        syncRemote: Boolean = true,
    ): JsonObject {
        val before = config(endpoint)
        val write = HarmonyNgConfigAdapter.fromBuiltGraph(builtGraph, before)
        if (write.isDelete) {
            val ngId = write.ngId ?: return buildJsonObject { put("ok", true) }
            rest.deleteActivity(endpoint, ngId)
            updateKeyMap(endpoint) { HarmonyNgConfigAdapter.mergeKeyMap(it, ngId, null) }
            return buildJsonObject { put("ok", true); put("activityId", builtGraph.activityId) }
        }
        rest.saveActivity(endpoint, write.saveBody!!)
        // A new activity's id comes from the hub (lowest free number); the answer doesn't carry it.
        val ngId = write.ngId ?: run {
            val known = before.activities.map { it.id }.toSet()
            rest.activities(endpoint).filter { it.id !in known }.maxByOrNull { it.id.toIntOrNull() ?: 0 }?.id
        } ?: throw HubApiException("The hub saved the activity but didn't list it; reload and check")
        updateKeyMap(endpoint) { HarmonyNgConfigAdapter.mergeKeyMap(it, ngId, write.bindings, write.screenButtons) }
        return buildJsonObject { put("ok", true); put("activityId", ngId) }
    }

    private suspend fun updateKeyMap(endpoint: HubEndpoint, change: (JsonObject) -> JsonObject) {
        val current = rest.keyMap(endpoint)
        val next = change(current)
        if (next != current) rest.saveKeyMap(endpoint, next)
    }

    // ------------------------------------------------------------------ devices

    suspend fun saveDeviceSettings(endpoint: HubEndpoint, deviceId: String, settings: DeviceSettings): JsonObject {
        val device = HarmonyNgConfigAdapter.device(config(endpoint), deviceId)
            ?: throw HubApiException("That device is no longer on the hub")
        return rest.saveDevice(endpoint, HarmonyNgConfigAdapter.deviceSettingsBody(device, settings))
    }

    // ------------------------------------------------------------------ sending

    @Suppress("UNUSED_PARAMETER")
    suspend fun irSend(
        endpoint: HubEndpoint,
        deviceId: String,
        command: String,
        functionId: Int? = null,
        activityId: String? = null,
    ): JsonObject = rest.sendCommand(endpoint, ngDeviceId(endpoint, deviceId), command, live = true)

    /**
     * Sends [commands] one after another, [delayMs] apart, as a test sequence (at most 64 steps,
     * API.md 4.8). [runId] is not kept: [irCancelBatch] cancels whatever the hub is sending.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun irBatchSend(
        endpoint: HubEndpoint,
        deviceId: String,
        commands: List<String>,
        delayMs: Int = 120,
        dryRun: Boolean = false,
        runId: String = IrProtocolTools.makeRunId(),
    ): JsonObject {
        val ngId = ngDeviceId(endpoint, deviceId)
        val steps = commands.take(32).flatMap { listOf(NgStep.command(ngId, it), NgStep.delay(IrProtocolTools.clampDelay(delayMs))) }
        if (dryRun) return buildJsonObject { put("ok", true); put("count", commands.size.coerceAtMost(32)); put("runId", runId) }
        val reply = rest.testSequence(endpoint, steps)
        return buildJsonObject { put("ok", true); put("count", commands.size.coerceAtMost(32)); put("runId", runId); put("executed", reply["executed"] ?: JsonPrimitive(0)) }
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun irCancelBatch(endpoint: HubEndpoint, runId: String): JsonObject = rest.cancelActivity(endpoint)

    // ------------------------------------------------------------------ learning and codes

    suspend fun captureIrSignal(endpoint: HubEndpoint, timeoutSeconds: Int = 8): IrCaptureAnalysis =
        try {
            IrProtocolTools.analyzeCaptureJson(rest.capture(endpoint, timeoutSeconds.coerceIn(3, 30)))
        } catch (e: HubApiException) {
            // 408: nothing was pressed before the timeout; the editor shows that as an empty capture.
            if (e.statusCode == 408) IrCaptureAnalysis(empty = true, mode = "", keycode = "", nec = "", raw = "") else throw e
        }

    @Suppress("UNUSED_PARAMETER")
    suspend fun testLearnedIr(
        endpoint: HubEndpoint,
        deviceId: String,
        name: String,
        mode: String,
        raw: String = "",
        keycode: String = "",
        nec: String = "",
        protocol: String = "2",
    ): JsonObject = rest.testLearned(endpoint, ngDeviceId(endpoint, deviceId), codeFor(mode, raw, keycode, nec))

    @Suppress("UNUSED_PARAMETER")
    suspend fun saveIrCommand(
        endpoint: HubEndpoint,
        deviceId: String,
        name: String,
        mode: String,
        raw: String = "",
        keycode: String = "",
        nec: String = "",
        protocol: String = "2",
    ): String = rest.saveCommand(endpoint, ngDeviceId(endpoint, deviceId), name, codeFor(mode, raw, keycode, nec)).toString()

    private fun codeFor(mode: String, raw: String, keycode: String, nec: String): String {
        val code = when (mode) {
            "keycode" -> keycode
            "raw" -> raw
            else -> keycode.ifEmpty { raw }
        }.trim()
        if (code.isNotEmpty()) return code
        if (nec.isNotBlank()) throw HubApiException("A Harmony-NG hub stores learned codes as they were captured; capture this command again")
        throw HubApiException("No code to send")
    }

    /**
     * `name|keycode|<code>` and `name|raw|<code>` lines (Pronto hex, `F…P…S…` timings or a
     * Harmony `G:` keycode) go in as they are. IRDB CSV lines (protocol and numbers) need
     * Melodious' encoder: on Harmony-NG use the IRDB search of the hub's web console.
     */
    suspend fun importIrdbCommands(endpoint: HubEndpoint, deviceId: String, payloadLines: String): JsonObject {
        val parsed = IrProtocolTools.parseIrdbLines(payloadLines)
        val usable = parsed.rows.filter { it.mode != "irdb" }
        val irdb = parsed.rows.size - usable.size
        if (usable.isEmpty()) {
            throw HubApiException(
                if (irdb > 0) "IRDB CSV rows need a Melodious hub; on Harmony-NG search the IRDB from the hub's web console"
                else "No codes found"
            )
        }
        val count = rest.saveCommands(endpoint, ngDeviceId(endpoint, deviceId), usable.map { it.name to it.code })
        return buildJsonObject {
            put("ok", true)
            put("imported", count)
            put("skipped", parsed.skipped + irdb)
        }
    }

    /** Logitech catalog commands: the hub's encoder knows Logitech's protocols, so keycodes go as they are. */
    @Suppress("UNUSED_PARAMETER")
    suspend fun importCatalogCommands(
        endpoint: HubEndpoint,
        deviceId: String,
        rows: List<CatalogCommandRow>,
        protocols: List<JsonObject> = emptyList(),
    ): JsonObject {
        val commands = rows.mapNotNull { row ->
            val code = row.keycode.ifBlank { row.raw }.trim()
            if (code.isEmpty()) null else row.name to code
        }
        val count = rest.saveCommands(endpoint, ngDeviceId(endpoint, deviceId), commands)
        return buildJsonObject {
            put("ok", true)
            put("imported", count)
        }
    }

    /** Harmony-NG encodes Logitech's own protocol definitions; the package's protocols are not needed. */
    @Suppress("UNUSED_PARAMETER")
    suspend fun getHubCatalogSupport(endpoint: HubEndpoint): HubCatalogSupport =
        HubCatalogSupport(builtin = BUILTIN_HUB_PROTOCOLS, bundled = true)

    @Suppress("UNUSED_PARAMETER")
    suspend fun getSupportedHubProtocolNames(endpoint: HubEndpoint, builtin: List<String> = BUILTIN_HUB_PROTOCOLS): List<String> =
        builtin

    // ------------------------------------------------------------------ system

    suspend fun getSystemStatus(endpoint: HubEndpoint): SystemStatusSnapshot {
        val status = rest.status(endpoint)
        val info = runCatching { rest.systemInfo(endpoint) }.getOrDefault(JsonObject(emptyMap()))
        val auth = (status["auth_enabled"] as? JsonPrimitive)?.booleanOrNull == true
        return SystemStatusSnapshot(
            ok = true,
            firmware = "Harmony-NG ${status.text("version").orEmpty()}".trim(),
            uptime = info.text("uptime") ?: status.int("uptime_sec")?.let { "${it}s" }.orEmpty(),
            memTotal = info.int("mem_total_kb")?.let { "${it / 1024} MB" }.orEmpty(),
            memory = info.text("memory").orEmpty(),
            uname = info.text("kernel").orEmpty(),
            authMode = if (auth) "sign-in required" else "open on local network",
            // Harmony-NG never talks to Logitech's cloud.
            cloudBlocked = true,
        )
    }

    /** Hub software updates of Harmony-NG are installed from its own web console (OTA). */
    @Suppress("UNUSED_PARAMETER")
    suspend fun getHubSoftware(endpoint: HubEndpoint): app.melodious.protocol.update.HubSoftware? = null

    @Suppress("UNUSED_PARAMETER")
    suspend fun getRemoteImage(endpoint: HubEndpoint, name: String): ByteArray? = null

    @Suppress("UNUSED_PARAMETER")
    suspend fun getPairedRemoteEquadIds(endpoint: HubEndpoint): List<String> = emptyList()

    @Suppress("UNUSED_PARAMETER")
    suspend fun getDeviceState(endpoint: HubEndpoint): Map<String, String?> = emptyMap()

    @Suppress("UNUSED_PARAMETER")
    suspend fun getBtTextStatus(endpoint: HubEndpoint): BtTextHelperStatus =
        BtTextHelperStatus(runtime = false, state = "unsupported")

    @Suppress("UNUSED_PARAMETER")
    suspend fun getSavedBtDevices(endpoint: HubEndpoint): List<SavedBtDevice> = emptyList()

    @Suppress("UNUSED_PARAMETER")
    suspend fun getHomeControlDevices(endpoint: HubEndpoint): List<app.melodious.protocol.model.HomeControlDevice> = emptyList()

    suspend fun getHubRestoreSupport(endpoint: HubEndpoint): HubRestoreSupport =
        HubRestoreSupport(rawImport = false, hubId = endpoint.hubId)
}
