package com.astrion.remote.ha

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

/**
 * One WebSocket per HA connection, per the protocol in the build brief section 4:
 * auth_required -> auth -> auth_ok -> subscribe_entities for the entities in [watch],
 * with an app-level ping every 30s and exponential-backoff reconnect.
 */
class HaClient(
    val host: String,
    val token: String,
    private val scope: CoroutineScope
) {
    private val client = OkHttpClient.Builder().socketFactory(DiscardOnCloseSocketFactory).build()

    @Volatile
    private var webSocket: WebSocket? = null

    /** Bumped whenever a socket is opened or given up on, so late callbacks are ignored. */
    @Volatile
    private var generation = 0
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()
    private val eventHandlers = ConcurrentHashMap<Int, (JsonObject) -> Unit>()
    private var pingJob: Job? = null
    private var aliveJob: Job? = null
    private var handshakeJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    private var authRejectedAt = 0L

    /** Messages received; lets [checkAlive] tell a quiet connection from a dead one. */
    @Volatile
    private var received = 0L
    private var manuallyClosed = false

    /** What to subscribe to. Empty until [watch] is called. */
    private var watched: Set<String> = emptySet()
    private var paused = false
    private var subscriptionId: Int? = null

    /** False until the current subscription has delivered its starting states. */
    private var seeded = false

    /** Turned off if HA refuses subscribe_entities; then we listen to everything instead. */
    private var canFilter = true

    private val jsonFmt = Json { ignoreUnknownKeys = true; isLenient = true }

    private val _entities = MutableStateFlow<Map<String, EntityState>>(emptyMap())
    val entities: StateFlow<Map<String, EntityState>> = _entities

    private val _status = MutableStateFlow<ConnectionStatus>(ConnectionStatus.Disconnected)
    val status: StateFlow<ConnectionStatus> = _status

    /** True only when HA has accepted us, i.e. a command sent now can actually run. */
    val isConnected: Boolean get() = _status.value is ConnectionStatus.AuthOk

    @Synchronized
    fun connect() {
        manuallyClosed = false
        reconnectJob?.cancel()
        webSocket?.cancel()
        val wsUrl = toWsUrl(host)
        // A retry after a rejected login keeps saying so until we learn otherwise.
        if (_status.value !is ConnectionStatus.AuthRejected) _status.value = ConnectionStatus.Connecting
        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(request, Listener(++generation))
    }

    @Synchronized
    fun close() {
        manuallyClosed = true
        generation++
        stopJobs()
        failPending("connection closed")
        webSocket?.close(1000, "bye")
        webSocket = null
        _status.value = ConnectionStatus.Disconnected
    }

    /** Screen woke or Wi-Fi came back: verify the connection now, or retry without the backoff wait. */
    @Synchronized
    fun recheck() {
        if (manuallyClosed) return
        when {
            isConnected -> checkAlive()
            webSocket != null -> Unit // an attempt is already in progress
            _status.value is ConnectionStatus.AuthRejected &&
                SystemClock.elapsedRealtime() - authRejectedAt < AUTH_RETRY_MS -> Unit
            else -> connect()
        }
    }

    /** Sets the entities to receive. Safe to call any time; does nothing if unchanged. */
    @Synchronized
    fun watch(entityIds: Set<String>) {
        if (entityIds == watched) return
        watched = entityIds
        resubscribe()
    }

    /**
     * Stops state updates while nothing is on screen, so a sleeping remote isn't woken by
     * them. Commands still work. Resuming delivers a fresh copy of every watched entity.
     */
    @Synchronized
    fun setPaused(value: Boolean) {
        if (value == paused) return
        paused = value
        resubscribe()
    }

    /** Wi-Fi went away: drop the socket now so nothing sits in its buffer to be delivered later. */
    fun onNetworkLost() = lose(generation, ConnectionStatus.Disconnected)

    /** The one place a connection ends. Later callbacks from the same socket are ignored. */
    @Synchronized
    private fun lose(gen: Int, newStatus: ConnectionStatus) {
        if (gen != generation || manuallyClosed || webSocket == null) return
        generation++
        webSocket?.cancel()
        webSocket = null
        stopJobs()
        _status.value = newStatus
        eventHandlers.clear()
        failPending("connection lost")
        if (newStatus is ConnectionStatus.AuthRejected) {
            // Repeating a bad login can get this remote banned by HA; recheck() retries sparingly.
            authRejectedAt = SystemClock.elapsedRealtime()
        } else {
            scheduleReconnect()
        }
    }

    private fun stopJobs() {
        pingJob?.cancel()
        aliveJob?.cancel()
        handshakeJob?.cancel()
        reconnectJob?.cancel()
    }

    /**
     * Send one ping and give up on the connection if nothing at all arrives in time. Runs on
     * the existing 30s heartbeat, on wake, and after a command; never on a timer of its own.
     */
    @Synchronized
    private fun checkAlive() {
        if (!isConnected || aliveJob?.isActive == true) return
        val gen = generation
        val before = received
        send(buildJsonObject {
            put("id", nextId.getAndIncrement())
            put("type", "ping")
        })
        aliveJob = scope.launch {
            delay(REPLY_TIMEOUT_MS)
            if (received == before) {
                Log.w(TAG, "No reply from HA in ${REPLY_TIMEOUT_MS}ms, reconnecting")
                lose(gen, ConnectionStatus.Error("no reply"))
            }
        }
    }

    /** Commands are dropped, never queued, while HA isn't connected. */
    fun callService(domain: String, service: String, entityId: String? = null, data: JsonObject? = null) {
        if (!isConnected) {
            Log.i(TAG, "Dropped $domain.$service: not connected")
            return
        }
        val id = nextId.getAndIncrement()
        val payload = buildJsonObject {
            put("id", id)
            put("type", "call_service")
            put("domain", domain)
            put("service", service)
            if (entityId != null) {
                putJsonObject("target") { put("entity_id", entityId) }
            }
            if (data != null) put("service_data", data)
        }
        send(payload)
        checkAlive()
    }

    /**
     * Fetch a forecast via weather.get_forecasts (return_response), per build brief section 4.7.
     * Forecast data lives in HA's response payload, not on the entity's state attributes.
     */
    suspend fun getForecast(entityId: String, type: String = "daily"): List<ForecastDay> {
        val result = sendAndAwait { id ->
            buildJsonObject {
                put("id", id)
                put("type", "call_service")
                put("domain", "weather")
                put("service", "get_forecasts")
                put("return_response", true)
                putJsonObject("target") { put("entity_id", entityId) }
                putJsonObject("service_data") { put("type", type) }
            }
        }
        val forecastArray = result["result"]?.jsonObject
            ?.get("response")?.jsonObject
            ?.get(entityId)?.jsonObject
            ?.get("forecast")?.jsonArray
            ?: return emptyList()
        return forecastArray.mapNotNull { el ->
            val o = el.jsonObject
            val datetime = o["datetime"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            ForecastDay(
                datetime = datetime,
                temperature = o["temperature"]?.jsonPrimitive?.doubleOrNull,
                templow = o["templow"]?.jsonPrimitive?.doubleOrNull,
                condition = o["condition"]?.jsonPrimitive?.contentOrNull
            )
        }
    }

    /**
     * Start an Assist voice pipeline run (stt -> intent -> tts). Pipeline events for this
     * run are delivered to [onEvent]; audio is streamed with [sendAssistAudio] using the
     * stt_binary_handler_id from the run-start event. Returns the run's message id.
     */
    fun startAssist(sampleRate: Int, pipeline: String?, onEvent: (JsonObject) -> Unit): Int {
        val id = nextId.getAndIncrement()
        eventHandlers[id] = onEvent
        send(buildJsonObject {
            put("id", id)
            put("type", "assist_pipeline/run")
            put("start_stage", "stt")
            put("end_stage", "tts")
            if (pipeline != null) put("pipeline", pipeline)
            putJsonObject("input") { put("sample_rate", sampleRate) }
        })
        return id
    }

    fun endAssist(id: Int) {
        eventHandlers.remove(id)
    }

    /** Binary WS frame: first byte is the stt handler id, rest is 16-bit PCM audio. */
    fun sendAssistAudio(handlerId: Int, data: ByteArray, length: Int) {
        if (!isConnected) return
        val framed = ByteArray(length + 1)
        framed[0] = handlerId.toByte()
        System.arraycopy(data, 0, framed, 1, length)
        webSocket?.send(framed.toByteString(0, framed.size))
    }

    /** Empty payload with just the handler id byte = end of audio stream. */
    fun endAssistAudio(handlerId: Int) {
        if (!isConnected) return
        webSocket?.send(byteArrayOf(handlerId.toByte()).toByteString(0, 1))
    }

    private suspend fun sendAndAwait(build: (Int) -> JsonObject): JsonObject {
        status.first { it is ConnectionStatus.AuthOk } // HA rejects anything sent before login
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        send(build(id))
        return deferred.await()
    }

    private fun failPending(reason: String) {
        val stale = pending.keys.toList()
        stale.forEach { id -> pending.remove(id)?.completeExceptionally(IllegalStateException(reason)) }
    }

    private fun send(obj: JsonObject) {
        webSocket?.send(obj.toString())
    }

    private inner class Listener(private val gen: Int) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (gen != generation) return
            Log.i(TAG, "WS open")
            // Connected at the network level but HA never answers the login: treat as down.
            handshakeJob = scope.launch {
                delay(HANDSHAKE_TIMEOUT_MS)
                if (!isConnected) lose(gen, ConnectionStatus.Error("login timed out"))
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (gen != generation) return
            received++
            handleMessage(text)
        }

        // HA shutting down says goodbye here; onClosed only follows if we answer, which we don't.
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Log.w(TAG, "WS closing: $code $reason")
            lose(gen, ConnectionStatus.Disconnected)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            lose(gen, ConnectionStatus.Disconnected)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (gen == generation) Log.w(TAG, "WS failure: ${t.message}")
            lose(gen, ConnectionStatus.Error(t.message ?: "connection failed"))
        }
    }

    private fun scheduleReconnect() {
        reconnectAttempt++
        val delayMs = (1000L * (1 shl minOf(reconnectAttempt, 5))).coerceAtMost(30_000L)
        reconnectJob = scope.launch {
            delay(delayMs)
            // Detach first: connect() cancels reconnectJob, which would be this very job.
            reconnectJob = null
            if (!manuallyClosed) connect()
        }
    }

    private fun handleMessage(text: String) {
        // Any exception escaping onMessage kills the whole WebSocket (OkHttp treats it as
        // a stream failure), so one malformed/unexpected message must never propagate.
        try {
            handleMessageInner(text)
        } catch (e: Exception) {
            Log.w(TAG, "Error handling WS message: ${e.message}")
        }
    }

    private fun handleMessageInner(text: String) {
        val obj = try {
            jsonFmt.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            Log.w(TAG, "Bad WS message (unparseable)")
            return
        }
        when (obj["type"]?.jsonPrimitive?.contentOrNull) {
            "auth_required" -> send(buildJsonObject {
                put("type", "auth")
                put("access_token", token)
            })
            "auth_ok" -> {
                Log.i(TAG, "auth_ok")
                handshakeJob?.cancel()
                reconnectAttempt = 0
                _status.value = ConnectionStatus.AuthOk
                onConnected()
                startPing()
            }
            "auth_invalid" -> {
                Log.w(TAG, "auth_invalid")
                lose(generation, ConnectionStatus.AuthRejected)
            }
            "result" -> handleResult(obj)
            "event" -> handleEvent(obj)
            "pong" -> { /* heartbeat ok */ }
        }
    }

    private fun requestStates() {
        scope.launch {
            try {
                val result = sendAndAwait { id ->
                    buildJsonObject {
                        put("id", id)
                        put("type", "get_states")
                    }
                }
                val success = result["success"]?.jsonPrimitive?.booleanOrNull ?: true
                if (!success) {
                    Log.w(TAG, "get_states failed")
                    return@launch
                }
                val resultArray = result["result"]?.jsonArray ?: return@launch
                val map = HashMap<String, EntityState>()
                for (el in resultArray) {
                    val e = el.jsonObject
                    val entityId = e["entity_id"]?.jsonPrimitive?.contentOrNull ?: continue
                    map[entityId] = EntityState(
                        entityId = entityId,
                        state = e["state"]?.jsonPrimitive?.contentOrNull ?: "",
                        attributes = e["attributes"]?.jsonObject ?: JsonObject(emptyMap())
                    )
                }
                _entities.value = map
                Log.i(TAG, "Seeded ${map.size} entities")
                // Climate devices have a history of re-registering under new entity ids
                // (leaving the config pointing at a dead orphan) — log what HA actually has.
                map.keys.filter { it.startsWith("climate.") }.sorted().forEach {
                    Log.i(TAG, "climate entity: $it state=${map[it]?.state}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "get_states failed: ${e.message}")
            }
        }
    }

    @Synchronized
    private fun onConnected() {
        subscriptionId = null // the old one died with its socket
        resubscribe()
    }

    /** Replaces the live subscription with one matching [watched] and [paused]. */
    @Synchronized
    private fun resubscribe() {
        if (!isConnected) return // onConnected() will do it
        subscriptionId?.let { old ->
            send(buildJsonObject {
                put("id", nextId.getAndIncrement())
                put("type", "unsubscribe_events")
                put("subscription", old)
            })
        }
        subscriptionId = null
        seeded = false
        // Never send an empty list: HA takes that to mean every entity.
        if (paused || watched.isEmpty()) {
            Log.i(TAG, "State updates off (paused=$paused)")
            return
        }
        val id = nextId.getAndIncrement()
        subscriptionId = id
        if (canFilter) {
            send(buildJsonObject {
                put("id", id)
                put("type", "subscribe_entities")
                putJsonArray("entity_ids") { watched.forEach { add(it) } }
            })
            Log.i(TAG, "Watching ${watched.size} entities")
        } else {
            requestStates()
            send(buildJsonObject {
                put("id", id)
                put("type", "subscribe_events")
                put("event_type", "state_changed")
            })
            Log.i(TAG, "Watching all entities")
        }
    }

    private fun handleResult(obj: JsonObject) {
        val id = obj["id"]?.jsonPrimitive?.intOrNull ?: return
        if (obj["success"]?.jsonPrimitive?.booleanOrNull == false) onRequestFailed(id, obj)
        pending.remove(id)?.complete(obj)
    }

    @Synchronized
    private fun onRequestFailed(id: Int, obj: JsonObject) {
        if (id != subscriptionId) return
        Log.w(TAG, "Subscription refused: ${obj["error"]}")
        subscriptionId = null
        if (canFilter) {
            canFilter = false
            resubscribe()
        }
    }

    private fun handleEvent(obj: JsonObject) {
        val event = obj["event"] as? JsonObject ?: return
        // Assist pipeline (and other per-id subscriptions) route to their registered handler.
        val id = obj["id"]?.jsonPrimitive?.intOrNull
        if (id != null) {
            eventHandlers[id]?.let { handler ->
                handler(event)
                return
            }
        }
        applyStateEvent(id, event)
    }

    /** Synchronized, and checks the id, so a late event can't mix into a newer subscription. */
    @Synchronized
    private fun applyStateEvent(id: Int?, event: JsonObject) {
        if (id == null || id != subscriptionId) return
        if (canFilter) {
            applyEntityChanges(event)
            return
        }
        if (event["event_type"]?.jsonPrimitive?.contentOrNull != "state_changed") return
        val data = event["data"] as? JsonObject ?: return
        // new_state is JSON null (not absent) when an entity is removed — as? handles both.
        val newState = data["new_state"] as? JsonObject
        if (newState == null) {
            val entityId = data["entity_id"]?.jsonPrimitive?.contentOrNull ?: return
            _entities.update { it - entityId }
            return
        }
        val entityId = newState["entity_id"]?.jsonPrimitive?.contentOrNull ?: return
        val updated = EntityState(
            entityId = entityId,
            state = newState["state"]?.jsonPrimitive?.contentOrNull ?: "",
            attributes = newState["attributes"]?.jsonObject ?: JsonObject(emptyMap())
        )
        _entities.update { it + (entityId to updated) }
    }

    /**
     * subscribe_entities format: "a" has whole entities, "c" has only what changed, "r" lists
     * removed ids. The first event is always an "a" with the starting states.
     */
    private fun applyEntityChanges(event: JsonObject) {
        val map = HashMap(if (seeded) _entities.value else emptyMap())
        (event["a"] as? JsonObject)?.forEach { (entityId, value) ->
            val e = value as? JsonObject ?: return@forEach
            map[entityId] = EntityState(entityId, e.str("s") ?: "", e["a"] as? JsonObject ?: JsonObject(emptyMap()))
        }
        (event["c"] as? JsonObject)?.forEach { (entityId, value) ->
            val old = map[entityId] ?: return@forEach
            val diff = value as? JsonObject ?: return@forEach
            val changed = diff["+"] as? JsonObject
            val dropped = (diff["-"] as? JsonObject)?.stringList("a").orEmpty()
            map[entityId] = old.copy(
                state = changed?.str("s") ?: old.state,
                attributes = JsonObject(old.attributes + (changed?.get("a") as? JsonObject).orEmpty() - dropped.toSet())
            )
        }
        event.stringList("r").forEach { map.remove(it) }
        if (!seeded) {
            seeded = true
            val missing = watched - map.keys
            Log.i(TAG, "Seeded ${map.size} entities; not in HA: ${missing.sorted()}")
        }
        _entities.value = map
    }

    private fun startPing() {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive) {
                delay(30_000)
                checkAlive()
            }
        }
    }

    private fun toWsUrl(httpHost: String): String {
        val trimmed = httpHost.trimEnd('/')
        val ws = when {
            trimmed.startsWith("https://") -> "wss://" + trimmed.removePrefix("https://")
            trimmed.startsWith("http://") -> "ws://" + trimmed.removePrefix("http://")
            else -> "ws://$trimmed"
        }
        return "$ws/api/websocket"
    }

    companion object {
        private const val TAG = "AstrionHaClient"
        private const val REPLY_TIMEOUT_MS = 5_000L
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val AUTH_RETRY_MS = 5 * 60_000L
    }
}

/**
 * Sockets that throw away unsent data when closed. By default the OS keeps trying to deliver
 * it for a while, so a button pressed as the connection died could still fire later.
 */
private object DiscardOnCloseSocketFactory : SocketFactory() {
    private val default = getDefault()
    private fun Socket.discardOnClose() = apply { setSoLinger(true, 0) }

    override fun createSocket(): Socket = default.createSocket().discardOnClose()
    override fun createSocket(host: String?, port: Int): Socket =
        default.createSocket(host, port).discardOnClose()
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        default.createSocket(host, port, localHost, localPort).discardOnClose()
    override fun createSocket(host: InetAddress?, port: Int): Socket =
        default.createSocket(host, port).discardOnClose()
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        default.createSocket(address, port, localAddress, localPort).discardOnClose()
}
