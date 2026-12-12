package app.melodious.protocol.harmonyng

import app.melodious.protocol.model.HubEndpoint
import app.melodious.protocol.rest.HubApiException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Thin client for Harmony-NG's `hub_daemon` REST API (harmony-ng docs/API.md), one method per
 * route the app uses. The caller's [HubEndpoint] carries the address (port 8089) and, when the
 * hub has authentication on, a Basic credential, which the hub accepts on every route (11.1).
 *
 * Requests carry no `Origin` header: the hub refuses browser requests from other sites, and a
 * native client sends none (API.md, "Requests from web pages").
 */
class HarmonyNgRestClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // An activity start answers at once, but a test sequence and an IR capture answer only when
    // they end: up to 300 s and 30 s (API.md 4.8, 5.2a).
    private val slowClient = httpClient.newBuilder().readTimeout(320, TimeUnit.SECONDS).build()

    companion object {
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

        /** True when a `/health` answer is Harmony-NG's (`"service": "hub_daemon"`). */
        fun isHarmonyNgHealth(body: JsonObject): Boolean =
            body.text("service") == "hub_daemon"

        fun parseHubInfo(health: JsonObject, status: JsonObject?): NgHubInfo {
            val s = status ?: JsonObject(emptyMap())
            return NgHubInfo(
                service = health.text("service").orEmpty(),
                version = s.text("version") ?: health.text("version").orEmpty(),
                hubName = s.text("hub_name").orEmpty(),
                hubId = s.text("hub_id")?.takeUnless { it == "unknown" }.orEmpty(),
                authEnabled = (s["auth_enabled"] as? JsonPrimitive)?.booleanOrNull == true,
                role = s.text("role") ?: "admin",
                capabilities = (s["capabilities"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.content }.toSet(),
                activityId = s.text("activity") ?: "-1",
                state = s.int("state") ?: 0,
            )
        }

        /** The hub's error text: `error`, else `message`, else the HTTP status. */
        fun errorText(body: String, code: Int): String {
            val obj = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            val text = obj?.text("error") ?: obj?.text("message")
            return when {
                !text.isNullOrBlank() -> text
                code == 401 -> "The hub needs a user name and password"
                code == 403 -> "This account may not do that on the hub (admin needed)"
                else -> "Hub answered HTTP $code"
            }
        }
    }

    // ---------------------------------------------------------------- status

    /** `GET /health` without credentials; null when nothing answers or it is not Harmony-NG. */
    suspend fun probe(host: String, port: Int = HARMONY_NG_PORT, auth: String? = null): NgHubInfo? =
        withContext(Dispatchers.IO) {
            val quick = httpClient.newBuilder()
                .connectTimeout(1500, TimeUnit.MILLISECONDS)
                .readTimeout(2500, TimeUnit.MILLISECONDS)
                .build()
            val health = runCatching {
                quick.newCall(Request.Builder().url("http://$host:$port/health").build()).execute().use { r ->
                    if (!r.isSuccessful) return@use null
                    json.parseToJsonElement(r.body?.string().orEmpty()) as? JsonObject
                }
            }.getOrNull() ?: return@withContext null
            if (!isHarmonyNgHealth(health)) return@withContext null
            // /api/status needs credentials when authentication is on; the hub is still Harmony-NG.
            val status = runCatching {
                val b = Request.Builder().url("http://$host:$port/api/status")
                auth?.let { b.header("Authorization", it) }
                quick.newCall(b.build()).execute().use { r ->
                    if (!r.isSuccessful) null else json.parseToJsonElement(r.body?.string().orEmpty()) as? JsonObject
                }
            }.getOrNull()
            parseHubInfo(health, status)
        }

    suspend fun status(endpoint: HubEndpoint): JsonObject = get(endpoint, "/api/status")

    suspend fun systemInfo(endpoint: HubEndpoint): JsonObject = get(endpoint, "/api/system-info")

    // ---------------------------------------------------------------- configuration

    suspend fun inventory(endpoint: HubEndpoint): List<NgDevice> =
        (get(endpoint, "/api/inventory")["devices"] as? JsonArray).orEmpty().mapNotNull { NgDevice.parse(it) }

    suspend fun activities(endpoint: HubEndpoint): List<NgActivity> =
        (get(endpoint, "/api/activities")["activities"] as? JsonArray).orEmpty().mapNotNull { NgActivity.parse(it) }

    /** Slot [slot]'s key map, or an empty object when the hub has none (or no remote support). */
    suspend fun keyMap(endpoint: HubEndpoint, slot: Int = 1): JsonObject =
        runCatching { get(endpoint, "/api/rf-mapping?slot=$slot") }.getOrDefault(JsonObject(emptyMap()))

    suspend fun saveKeyMap(endpoint: HubEndpoint, map: JsonObject, slot: Int = 1): JsonObject =
        post(endpoint, "/api/rf-mapping-save?slot=$slot", map)

    suspend fun config(endpoint: HubEndpoint): NgConfig =
        NgConfig(devices = inventory(endpoint), activities = activities(endpoint), keyMap = keyMap(endpoint))

    // ---------------------------------------------------------------- activities

    suspend fun activityState(endpoint: HubEndpoint): NgActivityState =
        NgActivityState.parse(get(endpoint, "/api/activity"))
            ?: throw HubApiException("Couldn't read the current activity")

    suspend fun startActivity(endpoint: HubEndpoint, activityId: String): JsonObject =
        post(endpoint, "/api/activity", buildJsonObject { put("activity", activityId) })

    suspend fun powerOff(endpoint: HubEndpoint): JsonObject =
        post(endpoint, "/api/poweroff", JsonObject(emptyMap()))

    suspend fun cancelActivity(endpoint: HubEndpoint): JsonObject =
        post(endpoint, "/api/activity-cancel", JsonObject(emptyMap()))

    suspend fun saveActivity(endpoint: HubEndpoint, body: JsonObject): JsonObject =
        post(endpoint, "/api/activity-save", body)

    suspend fun deleteActivity(endpoint: HubEndpoint, activityId: String): JsonObject =
        post(endpoint, "/api/activity-delete", buildJsonObject { put("id", activityId) })

    suspend fun testSequence(endpoint: HubEndpoint, steps: List<NgStep>): JsonObject =
        post(endpoint, "/api/activity-test-sequence", JsonObject(mapOf("steps" to JsonArray(steps.map { it.toJson() }))), slowClient)

    // ---------------------------------------------------------------- devices and commands

    suspend fun saveDevice(endpoint: HubEndpoint, body: JsonObject): JsonObject =
        post(endpoint, "/api/device-save", body)

    suspend fun deleteDevice(endpoint: HubEndpoint, deviceId: String): JsonObject =
        post(endpoint, "/api/device-delete", buildJsonObject { put("deviceId", deviceId) })

    suspend fun saveCommand(endpoint: HubEndpoint, deviceId: String, name: String, code: String): JsonObject =
        post(endpoint, "/api/command-save", buildJsonObject {
            put("deviceId", deviceId)
            put("name", name)
            put("raw", code)
        })

    suspend fun deleteCommand(endpoint: HubEndpoint, deviceId: String, name: String): JsonObject =
        post(endpoint, "/api/command-delete", buildJsonObject {
            put("deviceId", deviceId)
            put("name", name)
        })

    /** `POST /api/commands-batch`; [commands] are name to code. Bodies stay under the hub's 64 KB. */
    suspend fun saveCommands(endpoint: HubEndpoint, deviceId: String, commands: List<Pair<String, String>>): Int {
        var stored = 0
        for (chunk in chunkCommands(commands)) {
            val body = JsonObject(
                mapOf(
                    "deviceId" to JsonPrimitive(deviceId),
                    "commands" to JsonArray(chunk.map { (name, code) ->
                        JsonObject(mapOf("name" to JsonPrimitive(name), "raw" to JsonPrimitive(code)))
                    }),
                )
            )
            stored += post(endpoint, "/api/commands-batch", body).int("count") ?: 0
        }
        return stored
    }

    // ---------------------------------------------------------------- sending

    /**
     * `POST /api/ir-send` with one device command. [action] is `tap` (default), `press`, `hold`
     * or `release` (API.md 5.1); [live] marks a person's press, sent at once like a remote key.
     */
    suspend fun sendCommand(
        endpoint: HubEndpoint,
        deviceId: String,
        command: String,
        action: String = "tap",
        live: Boolean = true,
    ): JsonObject = post(endpoint, "/api/ir-send", buildJsonObject {
        put("deviceId", deviceId)
        put("command", command)
        if (action != "tap") put("action", action)
        if (live) put("live", true)
    })

    /** `POST /api/capture`: learns one press from the hub's receiver (API.md 5.2a). */
    suspend fun capture(endpoint: HubEndpoint, timeoutSeconds: Int): JsonObject =
        post(endpoint, "/api/capture", buildJsonObject { put("timeout", timeoutSeconds.coerceIn(1, 30)) }, slowClient)

    suspend fun testLearned(endpoint: HubEndpoint, deviceId: String, keycode: String): JsonObject =
        post(endpoint, "/api/ir-test-learned", buildJsonObject {
            put("deviceId", deviceId)
            put("keycode", keycode)
        })

    // ---------------------------------------------------------------- sleep timer

    suspend fun sleepTimer(endpoint: HubEndpoint): JsonObject = get(endpoint, "/api/sleep-timer")

    // ---------------------------------------------------------------- HTTP

    suspend fun get(endpoint: HubEndpoint, path: String): JsonObject = withContext(Dispatchers.IO) {
        execute(endpoint, Request.Builder().url(endpoint.baseUrl + path).get(), httpClient)
    }

    suspend fun post(
        endpoint: HubEndpoint,
        path: String,
        body: JsonObject,
        client: OkHttpClient = httpClient,
    ): JsonObject = withContext(Dispatchers.IO) {
        execute(endpoint, Request.Builder().url(endpoint.baseUrl + path).post(body.toString().toRequestBody(JSON_TYPE)), client)
    }

    private fun execute(endpoint: HubEndpoint, builder: Request.Builder, client: OkHttpClient): JsonObject {
        endpoint.basicAuthHeader?.let { builder.header("Authorization", it) }
        builder.header("Accept", "application/json")
        try {
            client.newCall(builder.build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw HubApiException(errorText(text, response.code), response.code)
                val parsed = runCatching { json.parseToJsonElement(text) }.getOrNull()
                val obj = parsed as? JsonObject ?: JsonObject(emptyMap())
                // Some routes answer 200 with {"ok": false} (an unknown device, a missing field).
                if ((obj["ok"] as? JsonPrimitive)?.booleanOrNull == false) {
                    throw HubApiException(obj.text("error") ?: obj.text("message") ?: "The hub refused the request", response.code)
                }
                return obj
            }
        } catch (e: HubApiException) {
            throw e
        } catch (e: IOException) {
            throw HubApiException("Can't reach the hub: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    internal fun chunkCommands(commands: List<Pair<String, String>>, maxBytes: Int = 48_000): List<List<Pair<String, String>>> {
        val out = mutableListOf<List<Pair<String, String>>>()
        var current = mutableListOf<Pair<String, String>>()
        var size = 0
        for (c in commands) {
            val cost = c.first.length + c.second.length + 32
            if (current.isNotEmpty() && size + cost > maxBytes) {
                out += current
                current = mutableListOf()
                size = 0
            }
            current += c
            size += cost
        }
        if (current.isNotEmpty()) out += current
        return out
    }
}
