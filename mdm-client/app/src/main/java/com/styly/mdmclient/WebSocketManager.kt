package com.styly.mdmclient

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.TimeUnit

private val LOG_MESSAGE_TYPE = Regex("[A-Z][A-Z0-9_]{0,63}")

/** Logs protocol types only; payloads and parse errors may contain download leases. */
internal fun messageTypeForLog(message: JSONObject): String =
    (message.opt("type") as? String)?.takeIf(LOG_MESSAGE_TYPE::matches) ?: "UNKNOWN"

/**
 * Manages WebSocket connection to the STYLY-MDM server: device registration,
 * dispatching received commands, and the bounded connection window (#67).
 *
 * Connection attempts are allowed only inside a window that opens on each
 * network-available transition (which also covers process restart) and on an
 * established connection dropping. Manual mode retries only the configured URL;
 * Auto-Discovery mode runs UDP discovery before its cached/default fallback. When
 * the window expires without a connection the client goes fully
 * silent until the next network transition. Window duration and retry interval
 * come from [ClientConfig] (defaults overridable via /sdcard/styly-mdm/config.json).
 * The state logic lives in [ConnectionScheduler]; all of it runs on the main
 * looper via [reconnectHandler].
 *
 * Push/Sync protocol messages are routed to the Application-scoped
 * [PushJobCoordinator]; established commands continue to [onCommand].
 */
class WebSocketManager internal constructor(
    private val context: Context,
    private val onCommand: (type: String, payload: JSONObject, commandContext: CommandContext?) -> Unit,
    private val onStatusChanged: (connected: Boolean, message: String) -> Unit,
    private val identityResolver: DeviceIdentityResolver =
        MdmClientApplication.deviceIdentityResolver(),
) {

    internal class CommandContext internal constructor(
        internal val socket: WebSocket,
        internal val provisionalConnectionId: String?,
        private val registration: ConnectionRegistration<WebSocket>,
        private val currentSocket: () -> WebSocket?,
    ) {
        internal fun isActive(): Boolean =
            currentSocket() === socket && registration.isAcknowledged(socket) &&
                provisionalConnectionId == registration.provisionalConnectionId(socket)

        internal fun sendMessage(text: String): Boolean = isActive() && socket.send(text)

        /** Wait best-effort for this socket only; timeout does not invalidate it. */
        internal fun awaitOutboundFlush(timeoutMillis: Long): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            while (System.nanoTime() < deadline) {
                if (!isActive()) return false
                if (socket.queueSize() == 0L) return true
                Thread.sleep(50)
            }
            return isActive()
        }
    }

    companion object {
        private const val TAG = "WebSocketManager"
        const val PREF_NAME = "stylymdm_prefs"
        private const val PREF_SERVER_URL = "server_url"
        // Kept separate from PREF_SERVER_URL, which is only a discovery cache.
        private const val PREF_MANUAL_SERVER_URL = "manual_server_url_value"
        private const val MANUAL_SERVER_PATH = "/ws/device"
        private const val PRODUCTION_WS_PORT = 7070
        // Last-resort fallback used only when discovery fails and no URL is saved.
        // The port is flavor-aware (BuildConfig.DEFAULT_WS_PORT) so the dev build
        // never falls back to the production port and accidentally connects to a
        // production server. The IP is just a placeholder; discovery is the real path.
        val DEFAULT_SERVER_URL = "ws://192.168.1.100:${BuildConfig.DEFAULT_WS_PORT}/ws/device"
        // Short enough that a single black-holed connect attempt cannot consume
        // the whole connection window (OkHttp's default would be 10 s).
        private const val CONNECT_TIMEOUT_SECONDS = 3L
        private const val PING_INTERVAL_SECONDS = 15L
        private const val BATTERY_UPDATE_INTERVAL_MS = 5 * 60 * 1000L
        private const val WIFI_CONNECTION_UPDATE_INTERVAL_MS = 30 * 1000L

        const val PREF_STARTUP_APP_PACKAGE = "startup_app_package"
        const val PREF_STARTUP_APP_EXTRA = "startup_app_extra"
        const val PROVISIONAL_POWER_CONTROL_CAPABILITY = "provisional_power_control_v1"
        private val PROVISIONAL_POWER_COMMANDS = setOf("EXECUTE_REBOOT", "EXECUTE_POWER_OFF")

        internal fun saveManualServerUrl(context: Context, url: String): Boolean {
            val normalized = normalizeManualServerUrl(url) ?: return false
            preferences(context)
                .edit()
                .putString(PREF_MANUAL_SERVER_URL, normalized)
                .apply()
            return true
        }

        internal fun clearServerUrlsForAutoDiscovery(context: Context) {
            preferences(context)
                .edit()
                .remove(PREF_MANUAL_SERVER_URL)
                .remove(PREF_SERVER_URL)
                .apply()
        }

        internal fun getManualServerUrl(context: Context): String? {
            return preferences(context)
                .getString(PREF_MANUAL_SERVER_URL, null)
                ?.takeIf(::isCanonicalManualServerUrl)
        }

        internal fun getManualServerAddress(context: Context): String? {
            return getManualServerUrl(context)?.let(::serverAddress)
        }

        internal fun normalizeManualServerUrl(input: String): String? {
            val address = input.trim().lowercase(Locale.ROOT)
            if (!isValidServerAddress(address)) return null
            val candidate = "ws://$address$MANUAL_SERVER_PATH"
            return candidate.takeIf(::isCanonicalManualServerUrl)
        }

        internal fun serverAddress(url: String): String {
            val httpUrl = Request.Builder().url(url).build().url
            val host = httpUrl.host
            val formattedHost = if (host.contains(":") && !host.startsWith("[")) {
                "[$host]"
            } else {
                host
            }
            return "$formattedHost:${httpUrl.port}"
        }

        internal fun serverHttpOrigin(url: String): String {
            val httpUrl = Request.Builder().url(url).build().url
            return httpUrl.newBuilder()
                .encodedPath("/")
                .query(null)
                .fragment(null)
                .build()
                .toString()
        }

        private fun getCachedServerUrl(context: Context): String {
            return preferences(context)
                .getString(PREF_SERVER_URL, null)
                ?.takeIf(::isValidWsUrl)
                ?: DEFAULT_SERVER_URL
        }

        private fun preferences(context: Context) =
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

        internal fun isValidWsUrl(url: String): Boolean {
            if (!url.startsWith("ws://") && !url.startsWith("wss://")) return false
            return try {
                // OkHttp accepts WebSocket URLs here by normalizing ws/wss to http/https.
                val port = Request.Builder().url(url).build().url.port
                isAllowedServerPort(port)
            } catch (_: IllegalArgumentException) {
                false
            }
        }

        private fun isCanonicalManualServerUrl(url: String): Boolean {
            if (!url.startsWith("ws://")) return false
            return try {
                val httpUrl = Request.Builder().url(url).build().url
                if (httpUrl.encodedPath != MANUAL_SERVER_PATH ||
                    httpUrl.encodedQuery != null ||
                    httpUrl.encodedFragment != null
                ) {
                    return false
                }
                val address = "${httpUrl.host}:${httpUrl.port}"
                isValidServerAddress(address) && url == "ws://$address$MANUAL_SERVER_PATH"
            } catch (_: IllegalArgumentException) {
                false
            }
        }

        private fun isValidServerAddress(address: String): Boolean {
            val parts = address.split(":")
            if (parts.size != 2) return false

            if (!isValidServerHost(parts[0])) return false

            if (!isAsciiDigits(parts[1])) return false
            val port = parts[1].toIntOrNull() ?: return false
            return isAllowedServerPort(port)
        }

        private fun isAllowedServerPort(port: Int): Boolean =
            port in 1..65535 && (BuildConfig.FLAVOR != "dev" || port != PRODUCTION_WS_PORT)

        private fun isValidServerHost(host: String): Boolean {
            if (host.isEmpty()) return false
            if (host.all { it in '0'..'9' || it == '.' }) {
                val octets = host.split(".")
                return octets.size == 4 && octets.none(::isInvalidOctet)
            }
            if (host.length > 253) return false
            return host.split(".").all { label ->
                label.isNotEmpty() &&
                    label.length <= 63 &&
                    label.first().isLetterOrDigit() &&
                    label.last().isLetterOrDigit() &&
                    label.all { it.isLetterOrDigit() || it == '-' }
            }
        }

        private fun isInvalidOctet(value: String): Boolean {
            if (!isAsciiDigits(value)) return true
            val octet = value.toIntOrNull() ?: return true
            return octet !in 0..255
        }

        private fun isAsciiDigits(value: String): Boolean {
            return value.isNotEmpty() && value.all { it in '0'..'9' }
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val pushCoordinator = MdmClientApplication.pushJobCoordinator()
    private val wifiController = MdmClientApplication.wifiSettingsController()
    private val configurationPackages = MdmClientApplication.configurationPackageController()
    @Volatile
    private var webSocket: WebSocket? = null
    private var isRunning = false
    private val reconnectHandler = Handler(Looper.getMainLooper())
    private val reconnectToken = Object()
    private val telemetryToken = Object()
    private val wifiStateListener: () -> Unit = {
        reconnectHandler.post { publishWifiState() }
    }
    private val configurationListener: () -> Unit = {
        reconnectHandler.post { publishConfigurationState() }
    }

    // Main thread only. Internal journal writes notify often; send only public changes.
    private val wifiReport = SocketStateReport<WebSocket>("wifi_state", "WIFI_STATE")
    private val configurationReport = SocketStateReport<WebSocket>("configuration_state", "CONFIGURATION_STATE")
    private val currentWifiReport = SocketStateReport<WebSocket>("current_wifi", "WIFI_CONNECTION")

    private fun publishWifiState() {
        val socket = webSocket ?: return
        if (!isRunning || !registration.isCanonicalAcknowledged(socket)) return
        wifiReport.publish(socket, wifiController.stateSnapshot(), socket::send)
    }

    private fun publishConfigurationState() {
        val socket = webSocket ?: return
        if (!isRunning || !registration.isCanonicalAcknowledged(socket) || !supportsPico4UltraEnterpriseSettings()) return
        val state = configurationPackages.reportValue() ?: return
        configurationReport.publish(socket, state, socket::send)
    }

    private val scheduler = ConnectionScheduler {
        ClientConfig.load(File(Environment.getExternalStorageDirectory(), ClientConfig.CONFIG_RELATIVE_PATH))
    }

    // Invalidates the in-flight discovery thread when its attempt is cancelled.
    private var attemptGeneration = 0
    private val connectionAttemptPolicy = ConnectionAttemptPolicy()

    // registerDefaultNetworkCallback can report the new network's onAvailable
    // before the old network's onLost when the default network switches; only
    // the loss of the network we currently consider active may close the window.
    private var activeNetwork: Network? = null
    private var networkCallbackRegistered = false
    @Volatile private var socketOpen = false
    private val registration = ConnectionRegistration<WebSocket>()
    @Volatile private var connectedServerAddress: String? = null
    private val identityListener: (DeviceIdentityState) -> Unit = { state ->
        reconnectHandler.post {
            val current = webSocket
            if (isRunning && socketOpen && current != null) {
                sendRegistration(current, state)
                publishConnectedStatus(state)
            }
        }
    }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            reconnectHandler.post {
                if (!isRunning) return@post
                activeNetwork = network
                dispatch(scheduler.onNetworkAvailable(SystemClock.uptimeMillis()))
            }
        }

        override fun onLost(network: Network) {
            reconnectHandler.post {
                if (!isRunning || network != activeNetwork) return@post
                activeNetwork = null
                onStatusChanged(false, "Waiting for network...")
                dispatch(scheduler.onNetworkLost())
            }
        }
    }

    private fun saveDiscoveredServerUrl(url: String) {
        preferences(context).edit().putString(PREF_SERVER_URL, url).apply()
    }

    fun connect() {
        isRunning = true
        identityResolver.addListener(identityListener)
        wifiController.addStateListener(wifiStateListener)
        configurationPackages.addStateListener(configurationListener)
        onStatusChanged(false, "Waiting for network...")
        // The connection window is anchored on network availability, not on
        // service start: the callback fires immediately when a network is
        // already up, and again on every later network-available transition.
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.registerDefaultNetworkCallback(networkCallback)
        networkCallbackRegistered = true
    }

    fun disconnect() {
        isRunning = false
        identityResolver.removeListener(identityListener)
        wifiController.removeStateListener(wifiStateListener)
        configurationPackages.removeStateListener(configurationListener)
        if (networkCallbackRegistered) {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(networkCallback)
            networkCallbackRegistered = false
        }
        reconnectHandler.removeCallbacksAndMessages(null)
        val current = webSocket
        if (current != null) pushCoordinator.detachTransport(current)
        current?.close(1000, "Client disconnecting")
        webSocket = null
        resetConnectionState()
    }

    private fun resetConnectionState() {
        socketOpen = false
        registration.clear()
        connectedServerAddress = null
        wifiReport.clear()
        configurationReport.clear()
        currentWifiReport.clear()
    }

    fun sendMessage(json: JSONObject) {
        val text = json.toString()
        Log.d(TAG, "Sending: ${messageTypeForLog(json)}")
        webSocket?.send(text)
    }

    /** Send a power result only while the command's original registration is still active. */
    internal fun sendMessageForCommand(commandContext: CommandContext, json: JSONObject): Boolean {
        val sent = commandContext.sendMessage(json.toString())
        if (!sent) Log.w(TAG, "Command result was not sent on its original connection")
        return sent
    }

    /**
     * Best-effort wait for the outbound queue to drain. OkHttp's send() only
     * enqueues; a self-updating client is about to be killed by the installer,
     * so its last message needs a bounded chance to reach the wire first. Call
     * from a worker thread only.
     */
    fun awaitOutboundFlush(timeoutMillis: Long) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            val ws = webSocket ?: return
            if (ws.queueSize() == 0L) return
            Thread.sleep(50)
        }
    }

    /**
     * Give the command result a bounded chance to drain on its original socket.
     * A flush timeout is best-effort; only an invalidated registration cancels
     * the command. Queue drain does not prove receipt by the server.
     */
    internal fun awaitOutboundFlushForCommand(
        commandContext: CommandContext,
        timeoutMillis: Long,
    ): Boolean = commandContext.awaitOutboundFlush(timeoutMillis)

    /** Executes the side effects the scheduler decided on. Main looper only. */
    private fun dispatch(actions: List<ConnectionScheduler.Action>) {
        for (action in actions) {
            when (action) {
                is ConnectionScheduler.Action.WindowOpened ->
                    connectionAttemptPolicy.onWindowOpened(getManualServerUrl(context))
                is ConnectionScheduler.Action.StartAttempt -> startAttempt()
                is ConnectionScheduler.Action.ScheduleRetry -> {
                    onStatusChanged(false, "Reconnecting in ${action.delayMs / 1000}s...")
                    reconnectHandler.postAtTime(
                        { dispatch(scheduler.onRetryElapsed()) },
                        reconnectToken,
                        SystemClock.uptimeMillis() + action.delayMs
                    )
                }
                is ConnectionScheduler.Action.ScheduleWindowExpiry -> {
                    reconnectHandler.postAtTime(
                        { dispatch(scheduler.onWindowExpired()) },
                        reconnectToken,
                        SystemClock.uptimeMillis() + action.delayMs
                    )
                }
                is ConnectionScheduler.Action.CancelTimers ->
                    reconnectHandler.removeCallbacksAndMessages(reconnectToken)
                is ConnectionScheduler.Action.CancelAttempt -> cancelAttempt()
                is ConnectionScheduler.Action.EnterSilence -> {
                    Log.i(TAG, "No server found within the connection window, going silent")
                    onStatusChanged(false, "Standby (no server found)")
                }
            }
        }
    }

    /** Starts an attempt using the connection mode fixed when the window opened. */
    private fun startAttempt() {
        when (val target = connectionAttemptPolicy.targetForAttempt()) {
            is ConnectionAttemptPolicy.Target.Manual -> doConnect(target.url)
            ConnectionAttemptPolicy.Target.AutoDiscovery -> startAutoDiscoveryAttempt()
        }
    }

    private fun startAutoDiscoveryAttempt() {
        val generation = ++attemptGeneration
        onStatusChanged(false, "Discovering server...")
        Thread {
            val discovered = ServerDiscovery.discover()
            reconnectHandler.post {
                if (!isRunning || generation != attemptGeneration ||
                    scheduler.state != ConnectionScheduler.State.WINDOW_OPEN
                ) return@post
                if (discovered != null && isValidWsUrl(discovered)) {
                    Log.i(TAG, "Discovered server at: $discovered")
                    saveDiscoveredServerUrl(discovered)
                    doConnect(discovered)
                } else {
                    doConnect(getCachedServerUrl(context))
                }
            }
        }.start()
    }

    private fun cancelAttempt() {
        attemptGeneration++
        // cancel() aborts without a close handshake — the window expired or the
        // network vanished, so there is nothing to say goodbye to.
        val current = webSocket
        if (current != null) pushCoordinator.detachTransport(current)
        current?.cancel()
        webSocket = null
        resetConnectionState()
        stopTelemetry()
    }

    private fun doConnect(url: String) {
        if (!isRunning) return

        Log.i(TAG, "Connecting to $url")
        onStatusChanged(false, "Connecting to $url...")

        val request = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "WebSocket connected")
                reconnectHandler.post {
                    if (this@WebSocketManager.webSocket !== webSocket) return@post
                    dispatch(scheduler.onConnected())
                    socketOpen = true
                    registration.open(webSocket)
                    connectedServerAddress = serverAddress(url)
                    val identity = identityResolver.snapshot()
                    sendRegistration(webSocket, identity)
                    publishConnectedStatus(identity)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (this@WebSocketManager.webSocket !== webSocket) {
                    Log.w(TAG, "Ignoring message from superseded WebSocket")
                    return
                }
                try {
                    val json = JSONObject(text)
                    val type = json.optString("type", "")
                    val logType = messageTypeForLog(json)
                    Log.d(TAG, "Received: $logType")
                    if (type == "REGISTERED") {
                        if (!registration.acknowledge(webSocket)) {
                            Log.w(TAG, "Ignoring REGISTERED for an unregistered or superseded WebSocket")
                            return
                        }
                        pushCoordinator.onRegistered(webSocket)
                        reconnectHandler.post {
                            if (this@WebSocketManager.webSocket === webSocket &&
                                registration.isCanonicalAcknowledged(webSocket)
                            ) {
                                startTelemetry()
                                publishWifiState()
                                publishConfigurationState()
                                wifiController.refreshReadiness()
                                publishConnectedStatus(identityResolver.snapshot())
                            }
                        }
                    } else if (type == "REGISTERED_PROVISIONAL") {
                        val connectionId = json.optString("connection_id", "")
                        if (!registration.acknowledgeProvisional(webSocket, connectionId)) {
                            Log.w(TAG, "Ignoring provisional ACK for an unregistered WebSocket")
                            return
                        }
                        reconnectHandler.post {
                            if (this@WebSocketManager.webSocket === webSocket) {
                                publishConnectedStatus(identityResolver.snapshot())
                            }
                        }
                    } else if (!registration.isAcknowledged(webSocket)) {
                        Log.w(TAG, "Ignoring $logType before canonical registration acknowledgement")
                    } else if (registration.isProvisional(webSocket) &&
                        type !in PROVISIONAL_POWER_COMMANDS
                    ) {
                        Log.w(TAG, "Ignoring $logType on a provisional connection")
                    } else if (registration.isProvisional(webSocket) &&
                        json.optString("connection_id", "") != registration.provisionalConnectionId(webSocket)
                    ) {
                        Log.w(TAG, "Ignoring $logType for a different provisional connection")
                    } else if (type == "CONFIGURATION_POLICY") {
                        val owner = commandContext(webSocket) ?: return
                        val deviceId = (identityResolver.snapshot() as? DeviceIdentityState.Ready)?.deviceId
                        configurationPackages.receive(
                            json,
                            supportsPico4UltraEnterpriseSettings(),
                            serverHttpOrigin(url),
                            deviceId,
                            owner::isActive,
                        )
                    } else if (type.isNotEmpty() && !pushCoordinator.handleServerMessage(type, json)) {
                        onCommand(type, json, commandContext(webSocket))
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to process message (${e.javaClass.simpleName})")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "WebSocket closing: $code $reason")
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "WebSocket closed: $code $reason")
                onSocketGone(webSocket, "Disconnected: $reason")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "WebSocket failure: ${t.message}")
                onSocketGone(webSocket, "Connection failed: ${t.message}")
            }
        })
    }

    /** Routes a dead socket into the scheduler, ignoring cancelled/stale sockets. */
    private fun onSocketGone(deadSocket: WebSocket, message: String) {
        reconnectHandler.post {
            pushCoordinator.detachTransport(deadSocket)
            if (webSocket !== deadSocket) return@post
            webSocket = null
            resetConnectionState()
            stopTelemetry()
            onStatusChanged(false, message)
            dispatch(scheduler.onSocketDisconnected(SystemClock.uptimeMillis()))
        }
    }

    /**
     * Returns the startup app config from SharedPreferences, or null if not set.
     */
    fun getStartupAppConfig(): Pair<String, String>? {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val pkg = prefs.getString(PREF_STARTUP_APP_PACKAGE, null) ?: return null
        val extra = prefs.getString(PREF_STARTUP_APP_EXTRA, "") ?: ""
        return Pair(pkg, extra)
    }

    private fun sendRegistration(socket: WebSocket, identity: DeviceIdentityState) {
        if (registration.isSent(socket)) return
        if (identity is DeviceIdentityState.Ready) {
            pushCoordinator.attachTransport(
                socket,
                send = { message ->
                    if (this@WebSocketManager.webSocket === socket && registration.isCanonicalAcknowledged(socket)) {
                        val text = message.toString()
                        Log.d(TAG, "Sending: ${messageTypeForLog(message)}")
                        socket.send(text)
                    }
                },
                requestRegistrationRefresh = { refreshRegistrationAfterPushStateChange(socket) },
            )
        }
        if (identity is DeviceIdentityState.Ready) {
            pushCoordinator.registrationFields { pushFields ->
                reconnectHandler.post {
                    if (webSocket !== socket || registration.isSent(socket)) return@post
                    sendRegistrationPayload(socket, identity, pushFields)
                }
            }
        } else {
            reconnectHandler.post {
                if (webSocket !== socket) return@post
                sendRegistrationPayload(socket, identity, null)
            }
        }
    }

    /**
     * Push/Sync availability changed after [socket] sent REGISTER. Send a fresh REGISTER
     * on the same socket; the server refreshes Push state in place and answers REGISTERED
     * with the same session. Closing the socket instead would make the server settle the
     * device as offline. If REGISTER has not been sent yet, an already queued payload
     * send runs before this Handler task, while a later registration snapshot reads the
     * updated state on the coordinator actor.
     */
    private fun refreshRegistrationAfterPushStateChange(socket: WebSocket) {
        reconnectHandler.post {
            if (webSocket !== socket || !registration.isSent(socket)) return@post
            val identity = identityResolver.snapshot() as? DeviceIdentityState.Ready ?: return@post
            pushCoordinator.registrationFields { pushFields ->
                reconnectHandler.post {
                    if (webSocket !== socket || !registration.isSent(socket)) return@post
                    Log.i(TAG, "Refreshing registration after Push/Sync state change")
                    sendRegistrationPayload(socket, identity, pushFields)
                }
            }
        }
    }

    private fun sendRegistrationPayload(
        socket: WebSocket,
        identity: DeviceIdentityState,
        pushFields: JSONObject?,
    ) {
        val payload = JSONObject().apply {
            put("type", "REGISTER")
            put("identity_scheme", "styly_device_id_v1")
            put("model", Build.MODEL)
            put("ip", getDeviceIpAddress())
            put("version_code", BuildConfig.VERSION_CODE)
            put("version_name", BuildConfig.VERSION_NAME)
            if (identity is DeviceIdentityState.Ready) {
                put("device_id", identity.deviceId)
                put("process_instance_id", pushFields!!.getString("process_instance_id"))
                val capabilities = JSONArray(pushFields.getJSONArray("capabilities").toString())
                capabilities.put(OPEN_URL_CAPABILITY)
                capabilities.put(NativeRecordingControl.CAPABILITY)
                capabilities.put(CONFIGURATION_SUMMARY_CAPABILITY)
                if (supportsPico4UltraEnterpriseSettings()) {
                    capabilities.put(CONFIGURATION_PACKAGES_CAPABILITY)
                    capabilities.put(CONFIGURATION_LBE_MAP_CAPABILITY)
                    put("configuration_state", configurationPackages.reportValue())
                }
                put("capabilities", capabilities)
                put("push_state", pushFields.getJSONObject("push_state"))
                put("wifi_state", wifiController.stateSnapshot())
                put("current_wifi", readCurrentWifiSnapshot())
                put("push_runtime", pushFields.getJSONObject("push_runtime"))
                val startupConfig = getStartupAppConfig()
                if (startupConfig != null) {
                    put("startup_app", JSONObject().apply {
                        put("package_name", startupConfig.first)
                        put("extra", startupConfig.second)
                    })
                } else {
                    put("startup_app", JSONObject.NULL)
                }
            } else {
                put("device_id", JSONObject.NULL)
                put("identity", provisionalIdentity(identity))
                put("capabilities", JSONArray().apply {
                    put(PROVISIONAL_POWER_CONTROL_CAPABILITY)
                })
            }
        }
        val text = payload.toString()
        Log.d(TAG, "Sending: ${messageTypeForLog(payload)}")
        val canonical = identity is DeviceIdentityState.Ready
        if (canonical) registration.markSent(socket)
        if (!socket.send(text)) {
            if (canonical) registration.clearSent(socket)
        } else {
            wifiReport.recordRegistration(socket, payload)
            configurationReport.recordRegistration(socket, payload)
            currentWifiReport.recordRegistration(socket, payload)
        }
    }

    private fun commandContext(socket: WebSocket): CommandContext? {
        if (!registration.isAcknowledged(socket)) return null
        return CommandContext(socket, registration.provisionalConnectionId(socket), registration) { webSocket }
    }

    private fun provisionalIdentity(identity: DeviceIdentityState): JSONObject {
        return JSONObject().apply {
            put("state", "provisional")
            if (identity is DeviceIdentityState.Unavailable) {
                put("status", identity.status.protocolValue)
                put("diagnostic", identity.diagnostic)
                put("mint_attempted", identity.mintAttempted)
            } else {
                put("status", "resolving")
                put("diagnostic", "")
                put("mint_attempted", false)
            }
        }
    }

    private fun publishConnectedStatus(identity: DeviceIdentityState) {
        val suffix = when {
            identity is DeviceIdentityState.Ready && registration.isCanonicalAcknowledged(webSocket) -> ""
            identity is DeviceIdentityState.Ready -> " - Registering Device ID"
            identity is DeviceIdentityState.Unavailable -> " - Device ID unavailable"
            else -> " - Resolving Device ID"
        }
        val address = connectedServerAddress?.let { " ($it)" }.orEmpty()
        onStatusChanged(true, "Connected$address$suffix")
    }

    private fun startTelemetry() {
        stopTelemetry()
        sendBatteryUpdate()
        scheduleNextBatteryUpdate()
        publishCurrentWifiUpdate()
        scheduleNextCurrentWifiUpdate()
    }

    private fun stopTelemetry() {
        reconnectHandler.removeCallbacksAndMessages(telemetryToken)
    }

    private fun scheduleNextBatteryUpdate() {
        reconnectHandler.postAtTime({
            if (isRunning && webSocket != null && registration.isCanonicalAcknowledged(webSocket)) {
                sendBatteryUpdate()
                scheduleNextBatteryUpdate()
            }
        }, telemetryToken, SystemClock.uptimeMillis() + BATTERY_UPDATE_INTERVAL_MS)
    }

    private fun sendBatteryUpdate() {
        val snapshot = readBatterySnapshot()
        if (snapshot == null) {
            Log.w(TAG, "Battery state is unavailable")
            return
        }
        val update = JSONObject().apply {
            put("type", "BATTERY_UPDATE")
            put("level", snapshot.level)
            put("charging", snapshot.charging)
            put("timestamp", System.currentTimeMillis() / 1000)
        }
        sendMessage(update)
    }

    private fun publishCurrentWifiUpdate() {
        val socket = webSocket ?: return
        if (!isRunning || !registration.isCanonicalAcknowledged(socket)) return
        currentWifiReport.publish(socket, readCurrentWifiSnapshot(), socket::send)
    }

    private fun scheduleNextCurrentWifiUpdate() {
        reconnectHandler.postAtTime({
            if (isRunning && webSocket != null && registration.isCanonicalAcknowledged(webSocket)) {
                publishCurrentWifiUpdate()
                scheduleNextCurrentWifiUpdate()
            }
        }, telemetryToken, SystemClock.uptimeMillis() + WIFI_CONNECTION_UPDATE_INTERVAL_MS)
    }

    private fun readCurrentWifiSnapshot(): Any {
        val manager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return JSONObject.NULL
        val info = runCatching { manager.connectionInfo }.getOrNull() ?: return JSONObject.NULL
        if (info.supplicantState != SupplicantState.COMPLETED) return JSONObject.NULL
        return currentWifiSnapshot(info.ssid, info.bssid) ?: JSONObject.NULL
    }

    private fun readBatterySnapshot(): BatterySnapshot? {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) {
            return null
        }
        val percent = ((level * 100f) / scale).toInt().coerceIn(0, 100)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return BatterySnapshot(percent, charging)
    }

    private fun getDeviceIpAddress(): String {
        try {
            // Try WifiManager first
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val wifiInfo = wifiManager?.connectionInfo
            if (wifiInfo != null && wifiInfo.ipAddress != 0) {
                val ip = wifiInfo.ipAddress
                return "${ip and 0xFF}.${ip shr 8 and 0xFF}.${ip shr 16 and 0xFF}.${ip shr 24 and 0xFF}"
            }

            // Fallback to NetworkInterface enumeration
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress ?: "0.0.0.0"
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get IP address", e)
        }
        return "0.0.0.0"
    }

    private data class BatterySnapshot(
        val level: Int,
        val charging: Boolean
    )
}

internal fun currentWifiSnapshot(ssidValue: String?, bssidValue: String?): JSONObject? {
    if (ssidValue == null || ssidValue.equals("<unknown ssid>", ignoreCase = true)) return null
    val ssid = ssidValue.removeSurrounding("\"")
    if (ssid.isEmpty() || ssid.toByteArray().size > 32) return null
    val bssid = bssidValue?.trim()?.takeUnless {
        it.isEmpty() || it.equals("02:00:00:00:00:00", ignoreCase = true)
    }
    return JSONObject().put("ssid", ssid)
        .put("bssid", bssid?.lowercase(Locale.ROOT) ?: JSONObject.NULL)
}

internal class SocketStateReport<T : Any>(private val field: String, private val type: String) {
    private var lastSent: Pair<T, String>? = null

    fun recordRegistration(socket: T, payload: JSONObject) {
        payload.opt(field)?.let { lastSent = socket to it.toString() }
    }

    fun publish(socket: T, state: Any, send: (String) -> Boolean) {
        val encoded = state.toString()
        if (lastSent?.let { it.first === socket && it.second == encoded } == true) return
        val message = JSONObject().put("type", type).put(field, state)
        if (send(message.toString())) lastSent = socket to encoded
    }

    fun clear() { lastSent = null }
}
