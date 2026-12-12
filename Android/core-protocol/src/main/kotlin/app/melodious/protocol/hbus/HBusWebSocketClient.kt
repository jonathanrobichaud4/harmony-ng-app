package app.melodious.protocol.hbus

import app.melodious.protocol.harmonyng.HarmonyNgFrames
import app.melodious.protocol.model.HubEndpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.atomic.AtomicInteger

/**
 * Direct LAN WebSocket client to the hub's stock HBus engine (`<hub-ip>:8088`).
 *
 * Why this exists alongside `:8080` (`codex_webui`):
 * 1. **True Press-and-Hold**: Volume and D-pad keys can stream `press` -> `hold` (every 200ms) -> `release`
 *    frames over a single persistent socket without fork overhead.
 * 2. **Instant State Push**: When a household member presses an activity button on the physical universal remote
 *    handset, the hub pushes `connect.stateDigest?notify` immediately.
 *
 * For a Harmony-NG hub ([HubEndpoint.isHarmonyNg]) the same calls go to its own WebSocket
 * (`ws://<hub-ip>:8089/ws`, harmony-ng docs/API.md section 10) through [HarmonyNgFrames]: held
 * keys as `send_command` press/hold/release, activity and sleep timer pushes as state events,
 * and the two engine requests the app makes (sleep timer, Help) as their Harmony-NG equivalents.
 */
class HBusWebSocketClient(
    private val scope: CoroutineScope,
    // Pings let a silently rebooted hub surface as a failure instead of a socket that looks open forever.
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(30, java.util.concurrent.TimeUnit.SECONDS)
        .build(),
) {
    sealed interface ConnectionState {
        data object Disconnected : ConnectionState
        data class Connecting(val endpoint: HubEndpoint) : ConnectionState
        data class Connected(val endpoint: HubEndpoint) : ConnectionState
        data class Error(val message: String) : ConnectionState
    }

    data class StateDigestEvent(
        val activityId: String,
        val activityStatus: Int,
        val stateVersion: Int?,
        val sleepTimer: SleepTimerState? = null,
    )

    private val requestIdSeq = AtomicInteger(100)
    private var webSocket: WebSocket? = null
    private var activeHoldJob: Job? = null
    private var hubId: String = "0"

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _stateEvents = MutableSharedFlow<StateDigestEvent>(extraBufferCapacity = 16)
    val stateEvents: SharedFlow<StateDigestEvent> = _stateEvents.asSharedFlow()

    /** The hub's configuration changed (Harmony-NG pushes this; reload it). */
    private val _configChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val configChanged: SharedFlow<Unit> = _configChanged.asSharedFlow()

    /** Set while connected to a Harmony-NG hub. */
    private var ngEndpoint: HubEndpoint? = null
    private var ngActivityId: String = "-1"
    private var ngActivityState: Int = 0
    private val ngReplies = java.util.concurrent.ConcurrentHashMap<Int, kotlinx.coroutines.CompletableDeferred<JsonObject>>()

    /**
     * The stock HBus socket only accepts connections that name the hub's `activeRemoteId`.
     * The hub answers `setup.account?getProvisionInfo` over plain HTTP on the same port.
     */
    suspend fun fetchHubId(endpoint: HubEndpoint): String? = withContext(Dispatchers.IO) {
        if (endpoint.isHarmonyNg) return@withContext null
        runCatching {
            val body = """{"id":1,"cmd":"setup.account?getProvisionInfo","params":{}}"""
                .toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("http://${endpoint.host}:${endpoint.hbusPort}/")
                .header("Origin", "http://sl.dhg.myharmony.com")
                .post(body)
                .build()
            httpClient.newCall(request).execute().use { response ->
                val root = Json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
                (root["data"] as? JsonObject)?.get("activeRemoteId")?.jsonPrimitive?.content
                    ?.takeIf { it.isNotBlank() && it != "null" }
            }
        }.getOrNull()
    }

    fun connect(endpoint: HubEndpoint) {
        disconnect()
        hubId = endpoint.hubId.ifBlank { "0" }
        if (endpoint.isSimulated) {
            // The Node UI simulator only serves HTTP on :8787; HBus WS is only on real/QEMU hubs (:8088)
            _connectionState.value = ConnectionState.Disconnected
            return
        }
        _connectionState.value = ConnectionState.Connecting(endpoint)
        if (endpoint.isHarmonyNg) {
            connectHarmonyNg(endpoint)
            return
        }
        val request = Request.Builder()
            .url(endpoint.hbusWsUrl)
            .header("Origin", "http://sl.dhg.myharmony.com")
            .build()

        // Callbacks from a socket we already replaced must not overwrite the current state.
        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== this@HBusWebSocketClient.webSocket) return
                _connectionState.value = ConnectionState.Connected(endpoint)
                requestStateDigest()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== this@HBusWebSocketClient.webSocket) return
                handleIncomingFrame(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== this@HBusWebSocketClient.webSocket) return
                stopButtonHold()
                _connectionState.value = ConnectionState.Error(t.message ?: "HBus WebSocket failure")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== this@HBusWebSocketClient.webSocket) return
                _connectionState.value = ConnectionState.Error("Hub closed the connection ($code)")
            }
        })
    }

    fun disconnect() {
        stopButtonHold()
        webSocket?.close(1000, "Client closing")
        webSocket = null
        ngEndpoint = null
        ngReplies.values.forEach { it.cancel() }
        ngReplies.clear()
        _connectionState.value = ConnectionState.Disconnected
    }

    /** No `Origin` header: the hub refuses other web sites' origins, and a native client sends none. */
    private fun connectHarmonyNg(endpoint: HubEndpoint) {
        ngEndpoint = endpoint
        val builder = Request.Builder().url(HarmonyNgFrames.wsUrl(endpoint.host, endpoint.webUiPort))
        endpoint.basicAuthHeader?.let { builder.header("Authorization", it) }
        webSocket = httpClient.newWebSocket(builder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== this@HBusWebSocketClient.webSocket) return
                _connectionState.value = ConnectionState.Connected(endpoint)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== this@HBusWebSocketClient.webSocket) return
                handleHarmonyNgFrame(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== this@HBusWebSocketClient.webSocket) return
                stopButtonHold()
                val why = if (response?.code == 401) "The hub needs a user name and password" else t.message
                _connectionState.value = ConnectionState.Error(why ?: "Harmony-NG WebSocket failure")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== this@HBusWebSocketClient.webSocket) return
                _connectionState.value = ConnectionState.Error("Hub closed the connection ($code)")
            }
        })
    }

    private fun handleHarmonyNgFrame(text: String) {
        for (event in HarmonyNgFrames.parse(text)) {
            when (event) {
                is HarmonyNgFrames.Event.Reply -> ngReplies[event.msgId]?.complete(event.body)
                is HarmonyNgFrames.Event.ActivityState -> {
                    ngActivityId = event.activityId
                    ngActivityState = event.state
                    _stateEvents.tryEmit(StateDigestEvent(event.activityId, event.state, null))
                }
                is HarmonyNgFrames.Event.SleepTimer ->
                    _stateEvents.tryEmit(StateDigestEvent(ngActivityId, ngActivityState, null, event.timer))
                is HarmonyNgFrames.Event.ConfigChanged -> _configChanged.tryEmit(Unit)
            }
        }
    }

    private suspend fun ngRequest(frame: (Int) -> String, timeoutMs: Long): JsonObject? {
        val ws = webSocket ?: return null
        val id = requestIdSeq.incrementAndGet()
        val reply = kotlinx.coroutines.CompletableDeferred<JsonObject>()
        ngReplies[id] = reply
        return try {
            if (!ws.send(frame(id))) null else kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { reply.await() }
        } finally {
            ngReplies.remove(id)
        }
    }

    /** The stock engine requests the app makes, done the Harmony-NG way. */
    private suspend fun harmonyNgRequest(endpoint: HubEndpoint, cmd: String, params: JsonObject, timeoutMs: Long): JsonObject? =
        when (cmd) {
            "harmony.engine?helpdiscretes" -> {
                val activity = (params["activityId"] as? JsonPrimitive)?.content
                val fields = if (activity.isNullOrBlank() || activity == "-1") emptyMap() else mapOf("activity" to JsonPrimitive(activity))
                ngRequest({ id -> HarmonyNgFrames.actionFrame("activity_help", id, fields) }, timeoutMs)
                    ?.let(HarmonyNgFrames::hbusReplyFromAck)
            }
            "harmony.engine?setsleeptimer" -> withContext(Dispatchers.IO) {
                val seconds = (params["interval"] as? JsonPrimitive)?.intOrNull ?: -1
                val body = JsonObject(mapOf("minutes" to JsonPrimitive(HarmonyNgFrames.sleepMinutes(seconds)))).toString()
                val req = Request.Builder()
                    .url("${endpoint.baseUrl}/api/sleep-timer")
                    .post(body.toRequestBody("application/json".toMediaType()))
                endpoint.basicAuthHeader?.let { req.header("Authorization", it) }
                runCatching {
                    httpClient.newCall(req.build()).execute().use { r ->
                        val text = r.body?.string().orEmpty()
                        val error = runCatching { (Json.parseToJsonElement(text) as? JsonObject)?.get("error") as? JsonPrimitive }
                            .getOrNull()?.content
                        HarmonyNgFrames.hbusReplyFromRest(r.isSuccessful, error ?: if (r.isSuccessful) null else "hub error ${r.code}")
                    }
                }.getOrNull()
            }
            else -> null
        }

    fun requestStateDigest(): Boolean = if (ngEndpoint != null) {
        webSocket?.send(HarmonyNgFrames.actionFrame("get_state", requestIdSeq.incrementAndGet())) ?: false
    } else sendHBusCommand(
        cmd = "connect.statedigest?get",
        params = JsonObject(mapOf("format" to JsonPrimitive("json"))),
    )

    /**
     * Begins a continuous button press-and-hold session over HBus (`control.button?press` + `hold`),
     * automatically sending `release` when `stopButtonHold()` is called on finger up.
     */
    fun startButtonHold(deviceId: String, commandName: String) {
        stopButtonHold()
        if (ngEndpoint != null) {
            sendNgHold(deviceId, commandName, "press")
            activeHoldJob = scope.launch {
                while (isActive) {
                    delay(200)
                    sendNgHold(deviceId, commandName, "hold")
                }
            }
            return
        }
        val actionJson = """{"command":"$commandName","type":"IRCommand","deviceId":"$deviceId"}"""
        sendButtonFrame(actionJson, status = "press")

        activeHoldJob = scope.launch {
            while (isActive) {
                delay(200)
                sendButtonFrame(actionJson, status = "hold")
            }
        }
    }

    fun stopButtonHold(deviceId: String? = null, commandName: String? = null) {
        activeHoldJob?.cancel()
        activeHoldJob = null
        if (ngEndpoint != null) {
            if (deviceId != null && commandName != null) sendNgHold(deviceId, commandName, "release")
            return
        }
        if (deviceId != null && commandName != null) {
            val actionJson = """{"command":"$commandName","type":"IRCommand","deviceId":"$deviceId"}"""
            sendButtonFrame(actionJson, status = "release")
        }
    }

    private fun sendNgHold(deviceId: String, commandName: String, status: String): Boolean =
        webSocket?.send(HarmonyNgFrames.holdFrame(deviceId, commandName, status, requestIdSeq.incrementAndGet())) ?: false

    private fun sendButtonFrame(actionJson: String, status: String): Boolean {
        val params = JsonObject(
            mapOf(
                "action" to JsonPrimitive(actionJson),
                "status" to JsonPrimitive(status),
                "timestamp" to JsonPrimitive(System.currentTimeMillis().toString()),
            )
        )
        return sendHBusCommand("vnd.logitech.harmony/vnd.logitech.harmony.engine?holdAction", params)
    }

    private val pendingReplies = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<JsonObject>>()

    /**
     * Sends an engine command and waits for its reply frame (matched by id). Returns null when the
     * socket is down or the hub doesn't answer in time.
     */
    suspend fun request(cmd: String, params: JsonObject = JsonObject(emptyMap()), timeoutMs: Long = 8_000): JsonObject? {
        ngEndpoint?.let { return harmonyNgRequest(it, cmd, params, timeoutMs) }
        val id = requestIdSeq.incrementAndGet().toString()
        val reply = kotlinx.coroutines.CompletableDeferred<JsonObject>()
        pendingReplies[id] = reply
        return try {
            if (!sendHBusCommand(cmd, params, id)) null
            else kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { reply.await() }
        } finally {
            pendingReplies.remove(id)
        }
    }

    private fun sendHBusCommand(cmd: String, params: JsonObject, requestId: String? = null): Boolean {
        val ws = webSocket ?: return false
        val id = requestId ?: requestIdSeq.incrementAndGet().toString()
        val envelope = JsonObject(
            mapOf(
                "hubId" to JsonPrimitive(hubId),
                "timeout" to JsonPrimitive(30),
                "hbus" to JsonObject(
                    mapOf(
                        "cmd" to JsonPrimitive(cmd),
                        "id" to JsonPrimitive(id),
                        "params" to params,
                    )
                )
            )
        )
        return ws.send(envelope.toString())
    }

    private fun handleIncomingFrame(rawText: String) {
        try {
            val root = Json.parseToJsonElement(rawText).jsonObject
            root["id"]?.jsonPrimitive?.content?.let { pendingReplies[it]?.complete(root) }
            val dataObj = root["data"] as? JsonObject ?: return
            val activityId = dataObj["activityId"]?.jsonPrimitive?.content ?: return
            val activityStatus = dataObj["activityStatus"]?.jsonPrimitive?.intOrNull ?: 0
            val stateVersion = dataObj["stateVersion"]?.jsonPrimitive?.intOrNull
            _stateEvents.tryEmit(
                StateDigestEvent(
                    activityId = activityId,
                    activityStatus = activityStatus,
                    stateVersion = stateVersion,
                    sleepTimer = SleepTimerState.fromDigest(
                        timerId = dataObj["sleepTimerId"]?.jsonPrimitive?.intOrNull,
                        endEpochSeconds = dataObj["sleepTimerValue"]?.jsonPrimitive?.content?.toDoubleOrNull()?.toLong(),
                        hubEpochSeconds = dataObj["time"]?.jsonPrimitive?.content?.toLongOrNull(),
                    ),
                )
            )
        } catch (_: Exception) {
            // Non-digest HBus reply frame
        }
    }
}

/**
 * The hub's sleep timer, from the state digest. The end time is on the hub's clock, so it is
 * stored as seconds remaining at the moment the digest was produced.
 */
data class SleepTimerState(val timerId: Int, val secondsRemaining: Long) {
    companion object {
        fun fromDigest(timerId: Int?, endEpochSeconds: Long?, hubEpochSeconds: Long?): SleepTimerState? {
            if (timerId == null) return null
            if (timerId == -1 || endEpochSeconds == null || hubEpochSeconds == null) return SleepTimerState(-1, 0)
            return SleepTimerState(timerId, (endEpochSeconds - hubEpochSeconds).coerceAtLeast(0))
        }
    }

    val isRunning: Boolean get() = timerId != -1 && secondsRemaining > 0
}
