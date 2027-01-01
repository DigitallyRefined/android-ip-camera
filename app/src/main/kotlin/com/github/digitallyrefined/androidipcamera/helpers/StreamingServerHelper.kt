package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import com.github.digitallyrefined.androidipcamera.helpers.SecureStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.TimeZone
import kotlin.math.ceil
import kotlin.math.floor
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLException
import org.json.JSONArray
import org.json.JSONObject

/** Snapshot of the service state that the HTTP server cannot observe directly. */
data class LiveStatus(
    val cameraActive: Boolean = false,
    val recording: Boolean = false,
    val mode: String = "off",
    val rtspClients: Int = 0,
)

/**
 * Builds the body returned by every control route. `streaming` is the legacy name for the gate and
 * is kept as an alias while clients migrate; `cameraActive` reports whether the camera is actually
 * running, so On-demand with no viewers is enabled but not active.
 */
internal fun streamingStatusJson(
    streamingEnabled: Boolean,
    live: LiveStatus,
    mjpegClients: Int,
    h264Clients: Int,
    audioClients: Int,
): String = JSONObject().apply {
    put("streamingEnabled", streamingEnabled)
    // Deprecated: mirrors streamingEnabled until the legacy key is removed.
    put("streaming", streamingEnabled)
    put("cameraActive", live.cameraActive)
    put("viewers", JSONObject().apply {
        put("mjpeg", mjpegClients)
        put("h264", h264Clients)
        put("audio", audioClients)
        put("rtsp", live.rtspClients)
        put("total", mjpegClients + h264Clients + audioClients + live.rtspClients)
    })
    put("recording", live.recording)
    put("mode", live.mode)
}.toString()

/**
 * Routes a view-only account may use. Everything else is refused before it can reach a handler,
 * so a viewer cannot change server settings, recordings or any other shared state. The root page
 * is matched without a query string: all `/?key=value` requests are control commands.
 */
private val VIEW_ONLY_ALLOWED_PATHS = setOf(
    "/ui/strings.json",
    "/info.json",
    "/video/mjpeg",
    "/video/h264",
    "/audio",
    "/audio/raw",
    "/record/status",
)

internal fun viewOnlyAllowsRequest(httpMethod: String, uri: String): Boolean {
    val path = uri.substringBefore('?')

    // Recordings may be browsed, played and downloaded. HEAD is needed for byte-range media
    // probes; DELETE is refused here and again inside FileManager.
    val isFileRoute = path == "/files" || path == "/files.json" || path.startsWith("/files/")
    if (isFileRoute) {
        return when {
            path == "/files.json" -> httpMethod == "GET" // ?dir=... selects the folder
            path == "/files" -> httpMethod == "GET"
            httpMethod == "GET" || httpMethod == "HEAD" -> true
            else -> false
        }
    }

    if (httpMethod != "GET") return false
    if (uri == "/" || uri == "") return true
    // Snapshot may carry a read-only ?camera=<id> selector. The other allowed routes are
    // matched by path, so query strings such as cache-busters are ignored rather than
    // treated as control commands.
    if (path == "/video/snapshot") return true
    return path in VIEW_ONLY_ALLOWED_PATHS
}

/**
 * Decides whether a repeated failure from [key] is worth another log line. A client that keeps
 * retrying a connection it cannot establish would otherwise fill the bounded app log with
 * near-identical errors and push out everything that came before.
 */
internal class RepeatedFailureLogThrottle(
    private val intervalMs: Long,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
) {
    private val lastLogAtMs = HashMap<String, Long>()

    @Synchronized
    fun shouldLog(key: String): Boolean {
        val nowMs = wallClockMs()
        val lastMs = lastLogAtMs[key]
        // A negative age after the wall clock was set back counts as outside the window, so the
        // failure is still reported rather than hidden for the length of the step.
        if (lastMs != null && nowMs - lastMs in 0 until intervalMs) return false
        // Forget keys whose interval has ended, so the map does not remember every client forever.
        val iterator = lastLogAtMs.values.iterator()
        while (iterator.hasNext()) {
            if (nowMs - iterator.next() >= intervalMs) iterator.remove()
        }
        lastLogAtMs[key] = nowMs
        return true
    }
}

/**
 * True when TLS failed because the client refused this server's certificate. The server cannot fix
 * that: the client must trust the certificate, or the app needs one the client already trusts. The
 * OpenSSL alert name is the stable part of the platform's message; the pointers around it are not.
 */
internal fun isTlsClientCertificateRejection(error: Throwable): Boolean {
    var cause: Throwable? = error
    while (cause != null) {
        if (cause is SSLException &&
            cause.message?.contains("SSLV3_ALERT_CERTIFICATE_UNKNOWN", ignoreCase = true) == true
        ) {
            return true
        }
        cause = cause.cause
    }
    return false
}

/** A client that does not trust the certificate may retry forever; report each client this often. */
private const val TLS_CERTIFICATE_REJECTION_LOG_INTERVAL_MS = 15 * 60 * 1000L

class StreamingServerHelper(
    private val context: Context,
    private val streamPort: Int = 4444,
    private val maxClients: Int = 3,
    private val maxAuthenticatedClients: Int = 10, // Higher limit for authenticated users
    private val onLog: (String) -> Unit = {},
    private val onClientConnected: () -> Unit = {},
    private val onClientDisconnected: () -> Unit = {},
    private val onControlCommand: (String, String, Long) -> Unit = { _, _, _ -> },
    private val onSnapshot: (String) -> ByteArray? = { null },
    private val onRecordStart: () -> Triple<Boolean, String, String> = { Triple(false, "503 Service Unavailable", """{"error":"unavailable"}""") },
    private val onRecordStop: () -> Triple<Boolean, String, String> = { Triple(false, "409 Conflict", """{"error":"not_recording"}""") },
    private val onRecordStatus: () -> JSONObject = { JSONObject().put("recording", false) },
    /** Frame size the running H.264 encoder is producing, or null while the camera is idle. */
    private val actualStreamSize: () -> Pair<Int, Int>? = { null },
    /** Capture backend currently owning the camera ("camerax"/"camera1"), or null while idle. */
    private val activeCaptureApi: () -> String? = { null },
    /**
     * True while any camera session is opening, running or closing. Opening Camera1 from
     * `/info.json` to enumerate preview sizes evicts the active session on single-HAL devices,
     * so that probe is skipped whenever the service holds the camera.
     */
    private val cameraBusy: () -> Boolean = { false },
    /** True while the night profile is intentionally served from the live video stream. */
    private val nightProfileLiveVideo: () -> Boolean = { false },
    /** API 33+ flash strength ceiling for the selected camera, or null when unsupported. */
    private val torchStrengthMaxLevel: () -> Int? = { null },
    /** Live focus-control state of the running backend, for diagnostics. */
    private val runtimeFocus: () -> String? = { null },
    /** Live camera/recording state owned by the service; the HTTP viewer counts stay in this helper. */
    private val liveStatus: () -> LiveStatus = { LiveStatus() },
    private val onStreamingEnabledChanged: (Boolean) -> Unit = {}
) {
    data class Client(
        val socket: Socket,
        val outputStream: OutputStream,
        val writer: PrintWriter,
        val connectedAt: Long = System.currentTimeMillis(),
        val isAuthenticated: Boolean = false,
        @Volatile var waitingKey: Boolean = true, // H.264: skip frames until first keyframe
        @Volatile var lastSuccessfulWriteMs: Long = System.currentTimeMillis()
    ) {
        fun markWriteSuccess() {
            lastSuccessfulWriteMs = System.currentTimeMillis()
        }
    }

    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    @Volatile
    private var isStarting = false
    /**
     * True while the service wants the listener up. Stays set across failed binds so the watchdog
     * keeps retrying, and is cleared only by an explicit stop.
     */
    @Volatile
    private var keepRunning = false
    /** Watches for a listener that is missing or no longer accepting and brings it back. */
    private var watchdogJob: Job? = null
    private val clients = CopyOnWriteArrayList<Client>()
    private val h264Clients = CopyOnWriteArrayList<Client>()  // raw H.264 (/h264) viewers
    private val audioClients = CopyOnWriteArrayList<Socket>()
    /** Only genuine failed credential checks are counted here; challenge requests are not. */
    private val authRateLimiter = AuthRateLimiter()
    /** Cameras whose zoom details were already logged: /info.json is polled every 3-60 s by the web UI and the values never change. */
    private val zoomInfoLoggedCameraIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Throttles TLS certificate rejections: a client that does not trust the certificate retries indefinitely. */
    private val tlsCertificateRejectionLog = RepeatedFailureLogThrottle(TLS_CERTIFICATE_REJECTION_LOG_INTERVAL_MS)
    @Volatile
    private var appInForeground: Boolean = true
    @Volatile
    private var serverGeneration: Long = 0

    // One shared AudioTrack for push-to-talk playback, so packets stream into a single
    // continuous speaker session instead of one track per request. A watchdog stops it
    // after a moment of silence, and the next packet lazily re-creates it.
    private val talkLock = Any()
    private var talkTrack: AudioTrack? = null
    private var talkTrackActive = false
    private var talkLastWriteAt = 0L
    @Volatile
    private var talkWatchdogStarted = false

    // Connection limits
    private val MAX_CONNECTION_DURATION_MS = 30 * 60 * 1000L // 30 minutes max per connection (unauthenticated)
    private val MAX_AUTHENTICATED_CONNECTION_DURATION_MS = 24 * 60 * 60 * 1000L // 24 hours for authenticated users
    private val CONNECTION_READ_TIMEOUT_MS = 30 * 1000 // 30 seconds read timeout
    private val SOCKET_TIMEOUT_MS = 60_000 // 60 seconds socket timeout
    /** Short blocking-read timeout used to notice a streaming client's EOF promptly. */
    private val STREAM_READ_PROBE_TIMEOUT_MS = 5_000
    /** Disconnect streaming clients whose writes have not completed within this window. */
    private val STALE_WRITE_TIMEOUT_MS = 15_000L
    private val CONNECTION_CLEANUP_INTERVAL_MS = 60_000L
    /** Whether the media routes serve at all. The control routes ignore it — see the handler. */
    private val PREF_STREAMING_ENABLED = "streaming_enabled"
    /** Wait before restarting a server whose accept loop ended on its own — see scheduleServerRestart. */
    private val SERVER_RESTART_DELAY_MS = 5_000L
    /** How often the watchdog verifies the listener is still alive, which catches failed binds too. */
    private val SERVER_WATCHDOG_INTERVAL_MS = 30_000L
    /** Hard cap on the whole /video/snapshot request (snapshot() is already internally bounded). */
    private val SNAPSHOT_TOTAL_WAIT_MS = 14_000L
    private val SNAPSHOT_MAX_ATTEMPTS = 3
    private val SNAPSHOT_RETRY_DELAY_MS = 250L
    /** Max retries when binding the server socket fails (e.g. port still in TIME_WAIT). */
    private val SOCKET_BIND_MAX_RETRIES = 5
    /** Base delay between bind retries (exponential backoff: 200, 400, 800, 1600, 3200 ms). */
    private val SOCKET_BIND_RETRY_DELAY_MS = 200L

    /** GET /files, GET|DELETE /files/<filename> — see [FileManager]. */
    private val fileManager = FileManager(context, onLog)

    fun getClients(): List<Client> = clients.toList()
    fun getH264Clients(): List<Client> = h264Clients.toList()
    fun resetH264Wait() { h264Clients.forEach { it.waitingKey = true } }  // resync viewers at next keyframe
    fun removeH264Client(client: Client) {
        if (!h264Clients.remove(client)) return
        try { client.socket.close() } catch (_: Exception) {}
        onClientDisconnected()
    }

    private fun parseQueryParams(uri: String): Map<String, String> {
        val query = uri.substringAfter("?", missingDelimiterValue = "")
        if (query.isBlank()) return emptyMap()
        return query.split("&")
            .mapNotNull { param ->
                val parts = param.split("=", limit = 2)
                if (parts.size != 2) {
                    null
                } else {
                    decodeQueryValue(parts[0]) to decodeQueryValue(parts[1])
                }
            }
            .toMap()
    }

    private fun decodeQueryValue(value: String): String =
        try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            value
        }

    fun isStreamingEnabled(): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean(PREF_STREAMING_ENABLED, true)

    /**
     * Flips the streaming gate. Turning it off also drops the viewers that are already connected —
     * otherwise an established MJPEG connection would keep the camera open indefinitely and "off"
     * would only apply to whoever connected next.
     */
    fun setStreamingEnabled(enabled: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(context).edit {
            putBoolean(PREF_STREAMING_ENABLED, enabled)
        }
        onLog(if (enabled) "Streaming enabled" else "Streaming disabled")
        if (!enabled) closeClientConnection()
        onStreamingEnabledChanged(enabled)
    }

    /**
     * Body shared by every control route. `streaming` is the legacy name for the gate and is
     * kept as an alias while clients migrate; `cameraActive` reports whether the camera is actually
     * running, so On-demand with no viewers is enabled but not active.
     */
    private fun statusJson(): String = streamingStatusJson(
        streamingEnabled = isStreamingEnabled(),
        live = liveStatus(),
        mjpegClients = clients.size,
        h264Clients = h264Clients.size,
        audioClients = audioClients.size,
    )

    /**
     * Brings the server back after it ended without anyone asking it to.
     *
     * The failure this exists for is silent: the service keeps running with its foreground
     * notification and the camera still available, but the port is dead, so nothing on the device
     * looks wrong and the outage is only visible to whoever tries to connect. There is no other
     * recovery path — the activity only starts the server when it binds, so an app left running in
     * the background stays dead until it is force-stopped and relaunched by hand.
     *
     * This also runs when the listener never managed to bind (interface not up yet after a boot,
     * port still held by the old process, certificate not ready). Each failed attempt schedules
     * the next one for as long as [keepRunning] stays set, so a transient failure self-heals.
     */
    private fun scheduleServerRestart(generation: Long) {
        CoroutineScope(Dispatchers.IO).launch {
            kotlinx.coroutines.delay(SERVER_RESTART_DELAY_MS)
            val stillStopped = synchronized(this@StreamingServerHelper) {
                generation == serverGeneration && keepRunning
            }
            if (!stillStopped) return@launch  // something already restarted it, or it was stopped
            onLog("Server not listening, restarting")
            startStreamingServer(notify = false)
        }
    }

    /** True while the listener is bound and its accept loop is alive. */
    fun isListening(): Boolean = synchronized(this) {
        serverSocket?.let { !it.isClosed } == true && serverJob?.isActive == true
    }

    /**
     * Keeps a low-frequency eye on [isListening]. [scheduleServerRestart] handles the fast path
     * right after an accept loop ends; this catches everything else, especially a start that
     * failed before it ever published a socket (then no loop existed to schedule a retry).
     */
    private fun ensureWatchdog() {
        synchronized(this) {
            if (watchdogJob?.isActive == true) return
            watchdogJob = CoroutineScope(Dispatchers.IO).launch {
                while (isActive) {
                    kotlinx.coroutines.delay(SERVER_WATCHDOG_INTERVAL_MS)
                    if (!keepRunning) continue
                    val down = synchronized(this@StreamingServerHelper) {
                        !isStarting && !isListeningLocked()
                    }
                    if (!down) continue
                    onLog("HTTP server watchdog: listener is down, restarting")
                    startStreamingServer(notify = false)
                }
            }
        }
    }

    /** [isListening] body, for callers already holding the helper lock. */
    private fun isListeningLocked(): Boolean =
        serverSocket?.let { !it.isClosed } == true && serverJob?.isActive == true

    fun stopServer() {
        synchronized(this) {
            keepRunning = false
            watchdogJob?.cancel()
            watchdogJob = null
            serverGeneration++
            isStarting = false
            serverJob?.cancel()
            serverSocket?.close()
            serverJob = null
            serverSocket = null
        }
        closeClientConnection()
    }

    /**
     * Binds the HTTP(S) listener, retrying while the port is still in TIME_WAIT. TLS sockets come
     * from the shared [TlsServerConfig] so the web, RTSP and ONVIF endpoints use one certificate.
     */
    private fun bindServerSocket(port: Int, tls: TlsServerConfig?): ServerSocket {
        val bindAddress = ListenInterface.resolve(context)
        if (!ListenInterface.isAssigned(bindAddress)) {
            throw IOException(ListenInterface.unavailableMessage(ListenInterface.value(context)))
        }
        var lastError: IOException? = null
        for (attempt in 0..SOCKET_BIND_MAX_RETRIES) {
            try {
                return tls?.createServerSocket(port, 50, bindAddress, soTimeout = 30_000) ?: ServerSocket().apply {
                    reuseAddress = true
                    soTimeout = 30_000
                    bind(InetSocketAddress(bindAddress, port), 50)
                }
            } catch (e: IOException) {
                lastError = e
                val msg = e.message ?: ""
                val isBindError = msg.contains("Address already in use") ||
                    msg.contains("BindException") ||
                    msg.contains("errno = 48") ||
                    msg.contains("EADDRINUSE")
                if (!isBindError || attempt == SOCKET_BIND_MAX_RETRIES) throw e
                val delay = SOCKET_BIND_RETRY_DELAY_MS * (1L shl attempt)
                onLog("Port $port in use, retrying in ${delay}ms (attempt ${attempt + 1}/$SOCKET_BIND_MAX_RETRIES)")
                Thread.sleep(delay)
            }
        }
        throw lastError ?: IOException("Failed to create server socket after retries")
    }

    private fun isRateLimited(clientIp: String): Boolean = authRateLimiter.isBlocked(clientIp)

    private fun recordFailedAttempt(clientIp: String) {
        if (!authRateLimiter.recordFailure(clientIp)) return
        val blockMinutes = AuthRateLimiter.DEFAULT_BLOCK_DURATION_MS / (60 * 1000)
        // Logged when the block starts, not on every retry it refuses: a device polling every few
        // seconds would otherwise fill the app log with this line and push out what came before.
        onLog(
            "SECURITY: IP $clientIp blocked for $blockMinutes minutes due to too many failed authentication attempts"
        )
    }

    private fun clearFailedAttempts(clientIp: String) = authRateLimiter.recordSuccess(clientIp)

    /**
     * Starts the HTTP(S) listener (idempotent) and keeps it supervised until [stopServer] or
     * [stopStreamingServer]. [notify] is false for watchdog restarts so a retry loop does not
     * keep toasting "Server starting..." on the phone.
     */
    fun startStreamingServer(notify: Boolean = true) {
        keepRunning = true
        ensureWatchdog()
        val generation: Long
        // Prevent concurrent starts
        synchronized(this) {
            if (isStarting) {
                return
            }

            // Check if server is already running
            if (serverJob != null && serverSocket != null && !serverSocket!!.isClosed) {
                return
            }

            isStarting = true
            serverGeneration++
            generation = serverGeneration
        }

        // Show toast when starting server
        if (notify) Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, "Server starting...", Toast.LENGTH_SHORT).show()
        }

        // Stop existing server BEFORE creating new one (outside the coroutine)
        // This must be done to avoid cancelling the new job
        val oldJob: Job?
        val oldSocket: ServerSocket?
        synchronized(this) {
            oldJob = serverJob
            oldSocket = serverSocket
            serverJob = null
            serverSocket = null
        }

        // Stop old server and wait for it to fully stop (if it exists)
        if (oldJob != null || oldSocket != null) {
            runBlocking(Dispatchers.IO) {
                try {
                    oldSocket?.close()
                } catch (e: IOException) {
                    onLog("Error closing old server socket: ${e.message}")
                }
                oldJob?.cancel()
                try {
                    oldJob?.join()
                } catch (e: Exception) {
                    // Ignore cancellation exceptions
                }
                closeClientConnection()
                // Small delay to ensure port is released
                try {
                    Thread.sleep(500)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }

        synchronized(this) {
              serverJob = CoroutineScope(Dispatchers.IO).launch {
              var localServerSocket: ServerSocket? = null
              try {
                  val prefs = PreferenceManager.getDefaultSharedPreferences(context)
                  val port = prefs.getString("server_port", null)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: streamPort

                  // The same TLS material is shared with RTSP and ONVIF (see TlsHelper).
                  val tlsConfig = try {
                      TlsHelper.serverConfig(context) { onLog(it) }
                  } catch (e: Exception) {
                      Handler(Looper.getMainLooper()).post {
                          onLog("Certificate loading failed: ${e.message}")
                          val errorMsg = when {
                              e.message?.contains("password") == true ->
                                  "Certificate password is incorrect, check Settings > Advanced Security"
                              e.message?.contains("keystore") == true ->
                                  "Certificate file is corrupted or invalid, regenerate with setup.bat"
                              else ->
                                  "Certificate error: ${e.message}"
                          }
                          Toast.makeText(context, errorMsg, Toast.LENGTH_LONG).show()
                          // Retrying cannot fix a certificate problem, so stop the supervisor from
                          // looping until the user changes the certificate settings.
                          keepRunning = false
                      }
                      return@launch
                  }

                  val createdServerSocket = try {
                      bindServerSocket(port, tlsConfig)
                  } catch (e: Exception) {
                      Handler(Looper.getMainLooper()).post {
                          onLog("CRITICAL: Failed to create server: ${e.message}")
                          if (notify) {
                              Toast.makeText(context, "Failed to start server: ${e.message}", Toast.LENGTH_LONG).show()
                          }
                      }
                      return@launch
                  }
                  localServerSocket = createdServerSocket
                  val published = synchronized(this@StreamingServerHelper) {
                      if (generation != serverGeneration || !isActive) false
                      else {
                          serverSocket = createdServerSocket
                          true
                      }
                  }
                  if (!published) return@launch

                  onLog("Server started on port $port (${if (tlsConfig != null) "HTTPS" else "HTTP"})")
                  // Clear the starting flag now that server is running
                  synchronized(this@StreamingServerHelper) {
                      if (generation == serverGeneration) isStarting = false
                  }
                  if (notify) Handler(Looper.getMainLooper()).post {
                      Toast.makeText(context, "Server started", Toast.LENGTH_SHORT).show()
                  }
                  var lastConnectionCleanupMs = 0L
                  while (isActive && !Thread.currentThread().isInterrupted) {
                      try {
                          val now = System.currentTimeMillis()
                          if (now - lastConnectionCleanupMs >= CONNECTION_CLEANUP_INTERVAL_MS) {
                              cleanupExpiredConnections()
                              lastConnectionCleanupMs = now
                          }
                          val socket = createdServerSocket.accept()
                          val clientIp = socket.inetAddress.hostAddress ?: "unknown"

                          // Handle each connection in a separate coroutine to avoid blocking the accept loop
                          CoroutineScope(Dispatchers.IO).launch {
                              handleClientConnection(socket, clientIp, generation)
                          }
                      } catch (e: IOException) {
                          // Check if server socket was closed
                          if (createdServerSocket.isClosed) {
                              onLog("Server socket closed, stopping server")
                              break
                          }
                          // Ignore other connection errors
                      } catch (e: InterruptedException) {
                          Thread.currentThread().interrupt()
                          break
                      } catch (e: Exception) {
                          // Check if server socket was closed
                          if (createdServerSocket.isClosed) {
                              onLog("Server socket closed, stopping server")
                              break
                          }
                          onLog("Unexpected error in server loop: ${e.message}")
                      }
                  }
              } catch (e: IOException) {
                  onLog("Could not start server: ${e.message}")
              } finally {
                  try { localServerSocket?.close() } catch (_: IOException) {}
                  val endedOnItsOwn = synchronized(this@StreamingServerHelper) {
                      if (serverSocket === localServerSocket) serverSocket = null
                      if (generation == serverGeneration) isStarting = false
                      // stopServer() and every new start bump serverGeneration. If it is still
                      // ours, nobody asked this loop to end — the socket was closed underneath it,
                      // an exception escaped, or it never managed to bind — and nothing else will
                      // bring the server back.
                      generation == serverGeneration
                  }
                  if (endedOnItsOwn && keepRunning) scheduleServerRestart(generation)
              }
            }
        }
    }

    private suspend fun handleClientConnection(socket: Socket, clientIp: String, generation: Long) {
        try {
            val outputStream = socket.getOutputStream()
            val writer = PrintWriter(outputStream, true)

            // Configure socket timeouts for security and faster detection of stalled clients
            socket.soTimeout = SOCKET_TIMEOUT_MS
            socket.keepAlive = true
            try {
                socket.tcpNoDelay = true
                if (DeviceMemoryHelper.isLowRamDevice(context)) {
                    socket.sendBufferSize = 32 * 1024
                }
            } catch (_: Exception) {
            }

            // ISO-8859-1 is byte-preserving (1 byte == 1 char), which lets the same reader
            // safely decode binary request bodies (e.g. chunked PCM audio) after the headers.
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))

            // Read the request line (e.g., GET /video/mjpeg HTTP/1.1)
            val requestLine = reader.readLine() ?: return
            val requestParts = requestLine.split(" ")
            if (requestParts.size < 2) return
            val httpMethod = requestParts[0].uppercase(Locale.US)
            val uri = requestParts[1]
            val path = uri.substringBefore('?')

            val secureStorage = SecureStorage(context)
            val rawUsername = secureStorage.getSecureString(SecureStorage.KEY_USERNAME, "") ?: ""
            val rawPassword = secureStorage.getSecureString(SecureStorage.KEY_PASSWORD, "") ?: ""
            val rawViewOnlyUsername =
                secureStorage.getSecureString(SecureStorage.KEY_VIEW_ONLY_USERNAME, "") ?: ""
            val rawViewOnlyPassword =
                secureStorage.getSecureString(SecureStorage.KEY_VIEW_ONLY_PASSWORD, "") ?: ""

            // Check if authentication is enabled
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val enableAuth = prefs.getBoolean("enable_auth", true)
            val viewOnlyEnabled = prefs.getBoolean("view_only_enabled", false)

            // Validate stored credentials if auth is enabled
            val username = if (enableAuth) {
                InputValidator.validateAndSanitizeUsername(rawUsername)
            } else {
                null
            }
            val password = if (enableAuth) {
                InputValidator.validatePassword(rawPassword)
            } else {
                null
            }
            val viewOnlyUsername = if (enableAuth && viewOnlyEnabled) {
                InputValidator.validateAndSanitizeUsername(rawViewOnlyUsername)
            } else {
                null
            }
            val viewOnlyPassword = if (enableAuth && viewOnlyEnabled) {
                InputValidator.validatePassword(rawViewOnlyPassword)
            } else {
                null
            }

            if (enableAuth) {
                if (username == null || password == null || username.isEmpty() || password.isEmpty()) {
                    // CRITICAL: No valid credentials configured - reject all connections. This is a
                    // server configuration problem, not a credential guess, so it must not count
                    // towards the per-IP brute-force block: doing so would keep legitimate clients
                    // locked out for minutes after the configuration is repaired.
                    writeFixedResponse(
                        writer, outputStream, "403 Forbidden", "text/plain",
                        "SECURITY ERROR: Authentication credentials not properly configured.\r\n" +
                                "Configure username and password in app settings.\r\n"
                    )
                    socket.close()
                    onLog(
                        if (!secureStorage.isAvailable) {
                            "SECURITY: Connection rejected - secure storage unavailable, " +
                                "authentication credentials cannot be read; refusing access"
                        } else {
                            "SECURITY: Connection rejected - authentication credentials not configured"
                        }
                    )
                    return
                }
            }

            // Read HTTP headers
            val headers = mutableListOf<String>()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                if (line.isNullOrEmpty()) break
                headers.add(line)
            }

            // SECURITY: Require Basic Authentication header for all requests (when auth is enabled)
            // Parse headers in a robust, case-insensitive way (RFC 7230: header field names are case-insensitive)
            val authHeaderPair = headers.mapNotNull { hdr ->
                val idx = hdr.indexOf(":")
                if (idx == -1) return@mapNotNull null
                val name = hdr.substring(0, idx).trim()
                val value = hdr.substring(idx + 1).trim()
                name to value
            }.find { (name, value) ->
                name.equals("Authorization", ignoreCase = true) && value.startsWith("Basic ", ignoreCase = true)
            }

            var isViewOnly = false
            if (enableAuth) {
                if (authHeaderPair == null) {
                    // A missing Authorization header is the normal first leg of Basic auth, not a
                    // failed attempt: browsers and media clients retry with credentials only after
                    // this challenge. Counting it used to lock out well-behaved clients.
                    writeFixedResponse(
                        writer, outputStream, "401 Unauthorized", "text/plain",
                        "Unauthorized. Check username and password in the app settings.\r\n",
                        "WWW-Authenticate: Basic realm=\"Android IP Camera\"\r\n"
                    )
                    socket.close()
                    return
                }

                val authValue = authHeaderPair.second
                val providedAuthEncoded = authValue.substringAfter("Basic ", "")
                val providedAuth = try {
                    val decoded = Base64.decode(providedAuthEncoded, Base64.DEFAULT)
                    String(decoded)
                } catch (e: IllegalArgumentException) {
                    // Malformed base64
                    if (isRateLimited(clientIp)) {
                        writeFixedResponse(
                            writer, outputStream, "429 Too Many Requests", null,
                            ByteArray(0), "Retry-After: 30\r\n"
                        )
                        socket.close()
                        onLog("SECURITY: Rate limited malformed auth attempt from $clientIp")
                        Thread.sleep(100)
                        return
                    }
                    recordFailedAttempt(clientIp)
                    writeFixedResponse(
                        writer, outputStream, "401 Unauthorized", "text/plain",
                        "Unauthorized. Check username and password in the app settings.\r\n"
                    )
                    socket.close()
                    onLog("SECURITY: Failed authentication attempt from $clientIp (malformed base64)")
                    return
                }

                val adminCredentials = "$username:$password"
                // A view-only login may read the stream but never change shared server state.
                // Require a complete, valid pair and never treat the admin pair as view-only.
                val viewOnlyCredentials = if (
                    viewOnlyUsername != null && viewOnlyUsername.isNotEmpty() &&
                    viewOnlyPassword != null && viewOnlyPassword.isNotEmpty()
                ) {
                    "$viewOnlyUsername:$viewOnlyPassword"
                } else {
                    null
                }

                if (providedAuth == adminCredentials) {
                    isViewOnly = false
                } else if (
                    viewOnlyCredentials != null &&
                    viewOnlyCredentials != adminCredentials &&
                    providedAuth == viewOnlyCredentials
                ) {
                    isViewOnly = true
                } else {
                    // Rate limiting ONLY applies to failed authentication attempts
                    if (isRateLimited(clientIp)) {
                        writeFixedResponse(
                            writer, outputStream, "429 Too Many Requests", null,
                            ByteArray(0), "Retry-After: 30\r\n" // Reduced to 30 seconds for failed auth
                        )
                        socket.close()
                        onLog("SECURITY: Rate limited failed auth attempt from $clientIp")
                        Thread.sleep(100)
                        return
                    }
                    recordFailedAttempt(clientIp)
                    writeFixedResponse(
                        writer, outputStream, "401 Unauthorized", "text/plain",
                        "Unauthorized. Check username and password in the app settings.\r\n"
                    )
                    socket.close()
                    onLog("SECURITY: Failed authentication attempt from $clientIp")
                    return
                }
            }
            // A valid login proves the client knows the credentials; forget earlier failures so a
            // legitimate client is never left serving a block caused by mistyped old credentials.
            if (enableAuth) clearFailedAttempts(clientIp)

            // Reject view-only callers before the route handlers: even a read-looking query on
            // `/` is a control command, and recordings/files/control endpoints are admin-only.
            if (isViewOnly && !viewOnlyAllowsRequest(httpMethod, uri)) {
                writeFixedResponse(
                    writer, outputStream, "403 Forbidden", "text/plain",
                    "Forbidden: view-only users can only watch the stream.\r\n"
                )
                try { socket.close() } catch (_: Exception) {}
                onLog("SECURITY: View-only user denied $httpMethod $path")
                return
            }

            // Handle Control UI and Commands
            if (uri == "/" || uri == "") {
                val htmlResponse = try {
                    context.assets.open("index.html").bufferedReader().use { it.readText() }
                } catch (e: Exception) {
                    "<html><body>Error loading interface.</body></html>"
                }
                // Tell the page to hide every admin control before its own script runs, avoiding
                // a flash of settings the viewer cannot use. /info.json repeats the flag.
                val page = if (isViewOnly) {
                    htmlResponse.replace(
                        "</head>",
                        "<script>window.__VIEW_ONLY__=true;" +
                            "document.documentElement.classList.add('view-only');</script></head>"
                    )
                } else {
                    htmlResponse
                }

                writeFixedResponse(writer, outputStream, "200 OK", "text/html; charset=utf-8", page)
                try { socket.close() } catch (_: Exception) {}
                return
            }

            // Localized strings for the web control panel. The asset is chosen from the app's
            // current locale, so the page follows the Android language settings.
            if (path == "/ui/strings.json") {
                writeFixedResponse(
                    writer, outputStream, "200 OK", "application/json; charset=utf-8",
                    UiStrings.json(context), "Cache-Control: no-store\r\n"
                )
                try { socket.close() } catch (_: Exception) {}
                return
            }

            // Admin diagnostics. /log is deliberately absent from VIEW_ONLY_ALLOWED_PATHS, so the checks
            // above have already answered 401 (no login) or 403 (view-only login) when authentication is
            // on. Keep it above the generic `?key=value` control handler. Never call onLog here: polling
            // the log must not add lines to it.
            if (path == "/log") {
                val response = appLogResponse(AppLog.store, httpMethod, parseQueryParams(uri)["after"], TimeZone.getDefault())
                // A reader that gives up mid-transfer (the panel's 8 s timeout, a cancelled download)
                // breaks the write. Caught here, so the shared catch below does not log it.
                try {
                    writeFixedResponse(writer, outputStream, response.status, response.contentType, response.body, response.extraHeaders)
                } catch (_: IOException) {
                } finally {
                    try { socket.close() } catch (_: Exception) {}
                }
                return
            }

            // Streaming on/off, so a home-automation system can stop the camera serving without
            // needing access to the device. Deliberately does NOT close the listening socket:
            // shutting the port would make /control/start unreachable and turning the camera back
            // on would need physical access. Only the media routes are refused.
            if (path.startsWith("/control/")) {
                when (path) {
                    "/control/start" -> setStreamingEnabled(true)
                    "/control/stop" -> setStreamingEnabled(false)
                    "/control/status" -> {}
                    else -> {
                        writeFixedResponse(writer, outputStream, "404 Not Found", null, ByteArray(0))
                        try { socket.close() } catch (_: Exception) {}
                        return
                    }
                }
                writeFixedResponse(
                    writer, outputStream, "200 OK", "application/json",
                    statusJson()
                )
                try { socket.close() } catch (_: Exception) {}
                return
            }

            if (!isStreamingEnabled() &&
                (path.startsWith("/video") || path == "/audio" || path == "/audio/raw" || path == "/audio/upload")
            ) {
                writeFixedResponse(
                    writer, outputStream, "503 Service Unavailable", "text/plain",
                    "Streaming is disabled. POST /control/start to re-enable.\r\n"
                )
                try { socket.close() } catch (_: Exception) {}
                return
            }

            if (path == "/video/snapshot") {
                // One JPEG captured into RAM (no disk). ?camera=<id>. For polling / dual-camera views.
                val id = parseQueryParams(uri)["camera"] ?: ""

                // snapshot() is internally bounded (never returns stale images); retry briefly to ride
                // out a transient camera restart, but never let the request hang past the total cap.
                val deadline = System.currentTimeMillis() + SNAPSHOT_TOTAL_WAIT_MS
                var jpeg = onSnapshot(id)
                var attempt = 0
                while (jpeg == null && attempt < SNAPSHOT_MAX_ATTEMPTS &&
                    System.currentTimeMillis() < deadline && !socket.isClosed) {
                    attempt++
                    try {
                        kotlinx.coroutines.delay(SNAPSHOT_RETRY_DELAY_MS)
                    } catch (_: Exception) {
                        // If coroutine is cancelled or interrupted, stop retrying
                        break
                    }
                    jpeg = onSnapshot(id)
                }

                if (jpeg != null) {
                    writer.print("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\n")
                    writer.print("Content-Length: ${jpeg.size}\r\n")
                    writer.print("Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n")
                    writer.print("Pragma: no-cache\r\n")
                    writer.print("Expires: 0\r\n")
                    writer.print("Connection: close\r\n\r\n")
                    writer.flush(); outputStream.write(jpeg); outputStream.flush()
                } else {
                    writeFixedResponse(
                        writer, outputStream, "503 Service Unavailable", "text/plain",
                        "no frame", "Cache-Control: no-store\r\n"
                    )
                }
                try { socket.close() } catch (_: Exception) {}
                return
            }

            // ---- Recording endpoints ----
            if (path == "/record/start" && requestParts[0] == "POST") {
                val (_, status, json) = onRecordStart()
                writeFixedResponse(writer, outputStream, status, "application/json", json)
                try { socket.close() } catch (_: Exception) {}
                return
            }

            if (path == "/record/stop" && requestParts[0] == "POST") {
                val (_, status, json) = onRecordStop()
                writeFixedResponse(writer, outputStream, status, "application/json", json)
                try { socket.close() } catch (_: Exception) {}
                return
            }

            if (path == "/record/status") {
                val json = onRecordStatus().toString()
                writeFixedResponse(writer, outputStream, "200 OK", "application/json", json)
                try { socket.close() } catch (_: Exception) {}
                return
            }

            // ---- Recorded files endpoints (Movies/AndroidIPCamera or the custom folder) ----
            if (fileManager.handleRequest(
                    httpMethod, path, uri, headers, writer, outputStream, readOnly = isViewOnly
                )
            ) {
                try { socket.close() } catch (_: Exception) {}
                return
            }

            if (path == "/audio" || path == "/audio/raw") {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    writeFixedResponse(
                        writer, outputStream, "403 Forbidden", "text/plain",
                        "Microphone permission not granted.\r\n"
                    )
                    try { socket.close() } catch (_: Exception) {}
                    return
                }
                val accepted = synchronized(this) {
                    if (generation != serverGeneration) false
                    else { audioClients.add(socket); true }
                }
                if (!accepted) {
                    try { socket.close() } catch (_: Exception) {}
                    return
                }
                try {
                    writer.print("HTTP/1.1 200 OK\r\n")
                    writer.print("Connection: keep-alive\r\n")
                    writer.print("Cache-Control: no-cache, no-store, must-revalidate\r\n")
                    writer.print("Pragma: no-cache\r\n")
                    writer.print("Expires: 0\r\n")
                    writer.print("Content-Type: audio/wav\r\n")
                    writer.print("Transfer-Encoding: chunked\r\n\r\n")
                    writer.flush()

                    val sampleRate = 44100
                    val channelConfig = AudioFormat.CHANNEL_IN_MONO
                    val audioFormat = AudioFormat.ENCODING_PCM_16BIT
                    val minBuffer = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
                    if (minBuffer <= 0) {
                        throw IOException("Invalid AudioRecord buffer size: $minBuffer")
                    }
                    val bufferSize = minBuffer * 2
                    val rawAudio = path == "/audio/raw"
                    val route = MicrophoneSelection.openRoute(context, onLog)
                    var audioRecord: AudioRecord? = null
                    try {
                        // Bluetooth SCO is a voice-call route: VOICE_COMMUNICATION lets the
                        // platform use the headset mic and resample its SCO link.
                        val audioSource = when {
                            route.isBluetooth -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
                            rawAudio -> MediaRecorder.AudioSource.UNPROCESSED
                            else -> MediaRecorder.AudioSource.MIC
                        }
                        // UNPROCESSED is a hint; many HALs (especially on API 24-28) don't
                        // implement it and the AudioRecord ctor throws IllegalArgumentException.
                        // Fall back to the plain MIC source in that case.
                        val record = if (audioSource == MediaRecorder.AudioSource.UNPROCESSED) {
                            try {
                                AudioRecord(
                                    audioSource,
                                    sampleRate,
                                    channelConfig,
                                    audioFormat,
                                    bufferSize
                                )
                            } catch (e: IllegalArgumentException) {
                                onLog("UNPROCESSED audio source unsupported, falling back to MIC")
                                AudioRecord(
                                    MediaRecorder.AudioSource.MIC,
                                    sampleRate,
                                    channelConfig,
                                    audioFormat,
                                    bufferSize
                                )
                            }
                        } else {
                            AudioRecord(
                                audioSource,
                                sampleRate,
                                channelConfig,
                                audioFormat,
                                bufferSize
                            )
                        }
                        audioRecord = record
                        route.applyTo(record)

                        val wavHeader = createWavHeader(
                            sampleRate = sampleRate,
                            bitsPerSample = 16,
                            channels = 1
                        )
                        writeChunk(outputStream, wavHeader, wavHeader.size)

                        record.startRecording()
                        route.logRoutedDevice(record)
                        val pcmBuffer = ByteArray(bufferSize)
                        val audioPrefs = PreferenceManager.getDefaultSharedPreferences(context)
                        try {
                            while (socket.isConnected && !socket.isClosed && appInForeground) {
                                val read = record.read(pcmBuffer, 0, pcmBuffer.size)
                                if (read <= 0) continue

                                // Read audio gain dynamically to allow real-time changes
                                val audioGain = audioPrefs.getString("audio_gain", "1.0")?.toFloatOrNull() ?: 1.0f

                                // Apply audio gain if not 1.0
                                val processedBuffer = if (audioGain != 1.0f) {
                                    applyAudioGain(pcmBuffer, read, audioGain)
                                } else {
                                    pcmBuffer
                                }

                                try {
                                    writeChunk(outputStream, processedBuffer, read)
                                } catch (e: java.net.SocketTimeoutException) {
                                    // Handle slow network - client is not reading fast enough
                                    onLog("Audio stream timeout: ${e.message}")
                                    break
                                } catch (e: IOException) {
                                    // Network error - client disconnected or network issue
                                    onLog("Audio stream IO error: ${e.message}")
                                    break
                                }
                            }
                        } finally {
                            try {
                                record.stop()
                            } catch (_: Exception) {
                            }
                            try {
                                record.release()
                            } catch (_: Exception) {
                            }
                            audioRecord = null
                            try {
                                outputStream.write("0\r\n\r\n".toByteArray())
                                outputStream.flush()
                            } catch (_: Exception) {
                            }
                            try {
                                socket.close()
                            } catch (_: Exception) {
                            }
                        }
                    } finally {
                        try {
                            audioRecord?.stop()
                        } catch (_: Exception) {
                        }
                        try {
                            audioRecord?.release()
                        } catch (_: Exception) {
                        }
                        try {
                            route.close()
                        } catch (_: Exception) {
                        }
                    }
                } catch (sec: SecurityException) {
                    writeFixedResponse(
                        writer, outputStream, "403 Forbidden", "text/plain",
                        "Microphone permission not granted.\r\n"
                    )
                    try { socket.close() } catch (_: Exception) {}
                } catch (e: Exception) {
                    onLog("Audio stream error: ${e.message}")
                    try {
                        writeFixedResponse(
                            writer, outputStream, "500 Internal Server Error", "text/plain",
                            "Audio streaming failed.\r\n"
                        )
                    } catch (_: Exception) {
                    } finally {
                        try { socket.close() } catch (_: Exception) {}
                    }
                } finally {
                    audioClients.remove(socket)
                    try { socket.close() } catch (_: Exception) {}
                }
                return
            }

            // ---- Push-to-talk: browser streams mic PCM to the phone's speaker ----
            if (path == "/audio/upload" && httpMethod == "POST") {
                val headerMap = headers.mapNotNull { hdr ->
                    val idx = hdr.indexOf(":")
                    if (idx == -1) return@mapNotNull null
                    hdr.substring(0, idx).trim().lowercase() to hdr.substring(idx + 1).trim()
                }.toMap()
                if (headerMap["expect"]?.contains("100-continue", ignoreCase = true) == true) {
                    writer.print("HTTP/1.1 100 Continue\r\n\r\n")
                    writer.flush()
                }
                val contentLength = headerMap["content-length"]?.toIntOrNull()
                val chunked = headerMap["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
                handleTalkUpload(socket, reader, writer, contentLength, chunked)
                return
            }

            if (path == "/info.json") {
                val info = buildDeviceInfo(viewOnly = isViewOnly)
                writeFixedResponse(writer, outputStream, "200 OK", "application/json", info.toJsonString())
                try { socket.close() } catch (_: Exception) {}
                return
            }

            if (path == "/video/h264") {
                // Raw Annex-B H.264 elementary stream (hardware-encoded). The web UI decodes it
                // with WebCodecs when TLS is enabled; media players can consume it directly.
                if (handleMaxH264Clients(socket, isAuthenticated = enableAuth)) return
                writer.print("HTTP/1.1 200 OK\r\n")
                writer.print("Connection: keep-alive\r\n")
                writer.print("Cache-Control: no-cache, no-store, must-revalidate\r\n")
                writer.print("Content-Type: video/h264\r\n\r\n")
                writer.flush()
                val client = Client(socket, outputStream, writer, System.currentTimeMillis(), isAuthenticated = enableAuth)
                val accepted = synchronized(this) {
                    if (generation != serverGeneration) false
                    else { h264Clients.add(client); true }
                }
                if (!accepted) {
                    try { socket.close() } catch (_: Exception) {}
                    return
                }
                onClientConnected()  // starts camera + encoder
                try {
                    awaitStreamClientClose(socket, reader)
                } finally {
                    removeH264Client(client)
                }
                return
            }

            if (path == "/video/mjpeg") {
                // AUTHENTICATED CONNECTION if auth is enabled - No rate limiting, higher connection limits
                if (handleMaxClients(socket, isAuthenticated = enableAuth)) return

                // Send HTTP response headers for MJPEG stream
                // Use HTTP/1.1 with keep-alive for better streaming performance
                writer.print("HTTP/1.1 200 OK\r\n")
                writer.print("Connection: keep-alive\r\n")
                writer.print("Cache-Control: no-cache, no-store, must-revalidate\r\n")
                writer.print("Pragma: no-cache\r\n")
                writer.print("Expires: 0\r\n")
                writer.print("Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n")
                writer.flush()

                // Add client to list - frames will be sent from MainActivity.processImage()
                val client = Client(socket, outputStream, writer, System.currentTimeMillis(), isAuthenticated = enableAuth)
                val accepted = synchronized(this) {
                    if (generation != serverGeneration) false
                    else { clients.add(client); true }
                }
                if (!accepted) {
                    try { socket.close() } catch (_: Exception) {}
                    return
                }
                onClientConnected()

                // Keep connection alive - frames are written by [MjpegStreamingEncoder]. Wait for
                // the client to close so the camera can be released as soon as the last one leaves.
                try {
                    awaitStreamClientClose(socket, reader)
                } finally {
                    removeClient(client)
                }
                return
            }

            // Query-parameter control commands. Dedicated routes above (streams, snapshot,
            // audio, info, recordings, files, log and control endpoints) are matched by path
            // first, so unknown parameters such as cache-busters never turn them into control
            // commands that answer with plain-text OK.
            if (uri.contains("?")) {
                val params = parseQueryParams(uri)
                val ts = params["ts"]?.toLongOrNull() ?: 0L // for ordering; 0 = none

                // Support a single-shot reset command: ?resetCamera=<id>
                val resetId = params["resetCamera"]
                if (!resetId.isNullOrBlank()) {
                    try {
                        resetCameraPreferences(resetId)
                    } catch (e: Exception) {
                        onLog("Error resetting camera prefs for $resetId: ${e.message}")
                    }
                    writeFixedResponse(writer, outputStream, "200 OK", "text/plain", "OK")
                    try { socket.close() } catch (_: Exception) {}
                    return
                }

                params.forEach { (key, value) ->
                    if (key == "ts") return@forEach
                    onControlCommand(key, value, ts)
                }
                writeFixedResponse(writer, outputStream, "200 OK", "text/plain", "OK")
                try { socket.close() } catch (_: Exception) {}
                return
            }

            writeFixedResponse(writer, outputStream, "404 Not Found", "text/plain", "Not Found\r\n")
            try {
                socket.close()
            } catch (_: Exception) {
            }
        } catch (e: Exception) {
            if (isTlsClientCertificateRejection(e)) {
                // The client refused the certificate: nothing on this side can fix it, and a
                // retrying viewer would otherwise flood the log with the same alert every few
                // seconds. Report it often enough to explain why that client cannot connect.
                if (tlsCertificateRejectionLog.shouldLog(clientIp)) {
                    onLog(
                        "TLS client $clientIp rejected the server certificate (CERTIFICATE_UNKNOWN). " +
                            "The client does not trust this server's certificate; trust it on the client " +
                            "or use one the client already trusts. Further rejections from this client " +
                            "are not logged for ${TLS_CERTIFICATE_REJECTION_LOG_INTERVAL_MS / 60_000} minutes."
                    )
                }
            } else {
                onLog("Error handling client connection from $clientIp: ${e.message}")
            }
            try {
                socket.close()
            } catch (closeException: Exception) {
                // Ignore
            }
        }
    }

    private fun createWavHeader(sampleRate: Int, bitsPerSample: Int, channels: Int): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = (channels * bitsPerSample / 8).toShort()
        val dataChunkSize = 0x7FFFFFFF // Placeholder large size for live stream
        val riffChunkSize = 36 + dataChunkSize

        val buffer = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(riffChunkSize)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16) // Subchunk1Size for PCM
        buffer.putShort(1) // AudioFormat PCM
        buffer.putShort(channels.toShort())
        buffer.putInt(sampleRate)
        buffer.putInt(byteRate)
        buffer.putShort(blockAlign)
        buffer.putShort(bitsPerSample.toShort())
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataChunkSize)
        return buffer.array()
    }

    private fun writeChunk(outputStream: OutputStream, data: ByteArray, length: Int) {
        val header = length.toString(16) + "\r\n"
        outputStream.write(header.toByteArray())
        outputStream.write(data, 0, length)
        outputStream.write("\r\n".toByteArray())
        outputStream.flush()
    }

    private fun applyAudioGain(buffer: ByteArray, length: Int, gain: Float): ByteArray {
        // Process 16-bit PCM samples (2 bytes per sample, little-endian)
        val result = ByteArray(length)
        for (i in 0 until length step 2) {
            if (i + 1 >= length) break
            // Convert little-endian bytes to short
            val sample = ((buffer[i + 1].toInt() shl 8) or (buffer[i].toInt() and 0xFF)).toShort()
            // Apply gain and clamp to prevent overflow
            val amplified = (sample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            // Convert back to little-endian bytes
            result[i] = (amplified and 0xFF).toByte()
            result[i + 1] = ((amplified shr 8) and 0xFF).toByte()
        }
        return result
    }

    /**
     * Push-to-talk upload: the web UI sends the browser-microphone 16-bit PCM (mono, 44.1 kHz)
     * as fixed-size POST packets with Content-Length (Chrome refuses streamed upload bodies over
     * HTTP/1.x). Each packet is appended to one shared [AudioTrack] and the response is sent
     * immediately, so the browser stays ahead of playback (no growing latency). The blocking
     * AudioTrack.write() provides natural back-pressure and keeps the phone's speaker in sync.
     */
    private fun handleTalkUpload(
        socket: Socket,
        reader: BufferedReader,
        writer: PrintWriter,
        contentLength: Int?,
        chunked: Boolean
    ) {
        val outputStream = socket.getOutputStream()
        var headersSent = false
        try {
            ensureTalkWatchdog()
            val completed: Boolean
            if (chunked || contentLength == null) {
                completed = readChunkedBody(reader) { chunk -> writeTalkBytes(chunk) }
            } else {
                var remaining = contentLength
                val charBuf = CharArray(8192)
                var clean = true
                while (remaining > 0 && clean) {
                    val want = minOf(charBuf.size, remaining)
                    val n = reader.read(charBuf, 0, want)
                    if (n <= 0) {
                        clean = false
                        break
                    }
                    val chunk = ByteArray(n)
                    for (i in 0 until n) chunk[i] = charBuf[i].code.toByte()
                    remaining -= n
                    clean = writeTalkBytes(chunk)
                }
                completed = clean && remaining <= 0
            }
            if (completed) {
                writeFixedResponse(writer, outputStream, "200 OK", "text/plain", "OK\r\n")
                headersSent = true
            } else {
                onLog("Talk: packet dropped (incomplete body)")
            }
        } catch (e: Exception) {
            onLog("Talk upload error: ${e.message}")
            if (!headersSent) {
                try {
                    writeFixedResponse(
                        writer, outputStream, "500 Internal Server Error", "text/plain",
                        "Talk streaming failed.\r\n"
                    )
                } catch (_: Exception) {
                }
            }
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun writeTalkBytes(chunk: ByteArray): Boolean {
        return synchronized(talkLock) {
            try {
                if (talkTrack == null) {
                    val minBuf = AudioTrack.getMinBufferSize(
                        44100,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    )
                    if (minBuf <= 0) {
                        onLog("Talk: invalid AudioTrack min buffer ($minBuf)")
                        return@writeTalkBytes false
                    }
                    val track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(44100)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(maxOf(minBuf * 2, 88 * 1024))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                    if (track.state != AudioTrack.STATE_INITIALIZED) {
                        track.release()
                        onLog("Talk: AudioTrack could not be initialized (no audio output available)")
                        return@writeTalkBytes false
                    }
                    talkTrack = track
                }
                val track = talkTrack!!
                if (!talkTrackActive) {
                    track.play()
                    talkTrackActive = true
                }
                var off = 0
                while (off < chunk.size) {
                    val written = track.write(chunk, off, chunk.size - off)
                    if (written <= 0) {
                        onLog("Talk: AudioTrack.write returned $written")
                        return@writeTalkBytes false
                    }
                    off += written
                }
                talkLastWriteAt = System.currentTimeMillis()
                true
            } catch (e: Exception) {
                onLog("Talk: AudioTrack write error: ${e.message}")
                false
            }
        }
    }

    private fun ensureTalkWatchdog() {
        if (talkWatchdogStarted) return
        synchronized(talkLock) {
            if (talkWatchdogStarted) return
            talkWatchdogStarted = true
        }
        Thread {
            try {
                while (true) {
                    try {
                        Thread.sleep(500)
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (talkLastWriteAt != 0L && System.currentTimeMillis() - talkLastWriteAt > 1500) {
                        synchronized(talkLock) {
                            if (System.currentTimeMillis() - talkLastWriteAt > 1500) {
                                talkLastWriteAt = 0L
                                try {
                                    talkTrack?.stop()
                                } catch (_: Exception) {
                                }
                                try {
                                    talkTrack?.release()
                                } catch (_: Exception) {
                                }
                                talkTrack = null
                                talkTrackActive = false
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }.also { it.isDaemon = true }.start()
    }

    /**
     * Reads a chunked transfer-encoded HTTP request body (RFC 7230 §4.1), handing each decoded
     * chunk to [onChunk]. Returns false if the stream ended uncleanly or [onChunk] aborted it.
     * Relies on the reader being byte-preserving (ISO-8859-1) so binary payloads survive the
     * char round-trip intact.
     */
    private fun readChunkedBody(reader: BufferedReader, onChunk: (ByteArray) -> Boolean): Boolean {
        val charBuf = CharArray(8192)
        while (true) {
            val sizeLine = reader.readLine() ?: return false
            // Chunk size may carry `;extensions` which we ignore.
            val hex = sizeLine.substringBefore(';').trim()
            val size = hex.toIntOrNull(16) ?: return false
            if (size == 0) break
            val chunk = ByteArray(size)
            var off = 0
            while (off < size) {
                val want = minOf(charBuf.size, size - off)
                val n = reader.read(charBuf, 0, want)
                if (n <= 0) return false
                for (i in 0 until n) chunk[off + i] = charBuf[i].code.toByte()
                off += n
            }
            // Consume the CRLF that terminates each chunk's data.
            if (reader.read() < 0) return false
            if (reader.read() < 0) return false
            if (!onChunk(chunk)) return false
        }
        // Trailer section ends at the first blank line after the terminal zero chunk.
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
        }
        return true
    }

    fun handleMaxClients(socket: Socket, isAuthenticated: Boolean = false): Boolean {
        val maxAllowed = if (isAuthenticated) maxAuthenticatedClients else maxClients
        if (clients.size >= maxAllowed) {
            val outputStream = socket.getOutputStream()
            PrintWriter(outputStream, true).use { writer ->
                writeFixedResponse(
                    writer, outputStream, "503 Service Unavailable", null,
                    ByteArray(0), "Retry-After: 30\r\n" // 30 seconds
                )
            }
            socket.close()
            // Add small delay to prevent rapid reconnection loops
            Thread.sleep(100)
            return true
        }
        return false
    }

    fun handleMaxH264Clients(socket: Socket, isAuthenticated: Boolean = false): Boolean {
        val maxAllowed = if (isAuthenticated) maxAuthenticatedClients else maxClients
        if (h264Clients.size >= maxAllowed) {
            val outputStream = socket.getOutputStream()
            PrintWriter(outputStream, true).use { writer ->
                writeFixedResponse(
                    writer, outputStream, "503 Service Unavailable", null,
                    ByteArray(0), "Retry-After: 30\r\n" // 30 seconds
                )
            }
            socket.close()
            // Add small delay to prevent rapid reconnection loops
            Thread.sleep(100)
            return true
        }
        return false
    }

    /**
     * Reset stored per-camera preferences for a given camera id.
     * This will remove stored zoom/exposure/focus/rotate/scale/contrast/crop prefs
     * for the camera token and its physical fallback, so the server will
     * return defaults (which now prefer the camera-reported `minZoom`).
     */
    fun resetCameraPreferences(cameraId: String) {
        try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val physical = cameraId.substringAfter(':', cameraId)
            // Known keys to remove for a camera
            val keys = listOf(
                "zoom_$cameraId", "zoom_$physical",
                "exposure_$cameraId", "exposure_$physical",
                "focus_$cameraId", "focus_$physical",
                "focus_lock_$cameraId", "focus_lock_$physical",
                "focus_lock_distance_$cameraId", "focus_lock_distance_$physical",
                "camera_rotate_$cameraId", "camera_rotate_$physical",
                "stream_scale_$cameraId", "stream_scale_$physical",
                "camera_contrast_$cameraId", "camera_contrast_$physical",
                "mirror_$cameraId", "mirror_$physical",
                "snapshot_res_$cameraId", "snapshot_res_$physical",
                "${CropRegion.PREF_PREFIX}$cameraId", "${CropRegion.PREF_PREFIX}$physical"
            )
            prefs.edit {
                keys.forEach { k -> if (prefs.contains(k)) remove(k) }
            }
            onLog("Reset preferences for camera $cameraId")

            // Apply canonical defaults immediately so the live camera reflects the reset
            try {
                val info = buildDeviceInfo()
                val cam = info.cameras.firstOrNull { it.id == cameraId }
                    ?: info.cameras.firstOrNull { it.id.endsWith(":$cameraId") }
                val minZoom = cam?.minZoom ?: 1.0f

                val now = System.currentTimeMillis()
                val defaults = mapOf(
                    // "low" also restores the Auto preset's quality, not just stream_res=auto.
                    "resolution" to "low",
                    "zoom" to String.format(Locale.US, "%.1f", minZoom),
                    "exposure" to "0",
                    "focus_distance" to "-1",
                    "focus_lock" to "false",
                    "scale" to "1.0",
                    "contrast" to "0",
                    "mirror" to "false",
                    "fps" to "30",
                    "fps_min" to "5",
                    "low_light_exposure" to "off",
                    StreamEncoding.PREF_BITRATE to StreamEncoding.AUTO,
                    StreamEncoding.PREF_BITRATE_MODE to StreamEncoding.MODE_VBR,
                    StreamEncoding.PREF_KEYFRAME_INTERVAL to StreamEncoding.DEFAULT_KEYFRAME_INTERVAL_SEC.toString(),
                    NoiseReduction.PREF to NoiseReduction.DEFAULT_LEVEL.toString(),
                    "rotate" to "0",
                    "crop" to "reset"
                )

                // Dispatch each control through the central handler so prefs are re-written
                defaults.forEach { (k, v) ->
                    try { onControlCommand(k, v, now) } catch (e: Exception) { onLog("Error applying default $k=$v: ${e.message}") }
                }
            } catch (e: Exception) {
                onLog("Error applying defaults after reset for $cameraId: ${e.message}")
            }
        } catch (e: Exception) {
            onLog("Error resetting prefs for $cameraId: ${e.message}")
        }
    }


    fun setAppInForeground(foreground: Boolean) {
        appInForeground = foreground
    }

    suspend fun stopStreamingServer() {
        val jobToCancel: Job?
        val socketToClose: ServerSocket?

        synchronized(this) {
            // Get references to close outside synchronized block
            keepRunning = false
            watchdogJob?.cancel()
            watchdogJob = null
            serverGeneration++
            isStarting = false
            jobToCancel = serverJob
            socketToClose = serverSocket
            serverSocket = null
            serverJob = null
        }

        // If there's nothing to stop, return immediately
        if (jobToCancel == null && socketToClose == null) {
            return
        }

        // Run socket closing operations on background thread to avoid NetworkOnMainThreadException
        withContext(Dispatchers.IO) {
            // Close the server socket first to interrupt any blocking accept() calls
            try {
                socketToClose?.close()
            } catch (e: IOException) {
                onLog("Error closing server socket: ${e.message}")
            }

            // Cancel the server coroutine and wait for it to finish
            jobToCancel?.cancel()
            try {
                // Wait for the coroutine to finish
                jobToCancel?.join()
            } catch (e: Exception) {
                onLog("Error waiting for server job: ${e.message}")
            }

            // Close all client connections (this involves network operations)
            closeClientConnection()

            // Wait a bit longer to ensure port is fully released
            try {
                Thread.sleep(300)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }

        }
    }

    fun closeClientConnection() {
        val clientsToClose = clients.toList()
        val h264ClientsToClose = h264Clients.toList()
        val audioClientsToClose = audioClients.toList()
        clients.clear()
        h264Clients.clear()
        audioClients.clear()
        (clientsToClose + h264ClientsToClose).forEach { client ->
            try {
                client.socket.close()
            } catch (e: IOException) {
                onLog("Error closing client connection: ${e.message}")
            }
        }
        audioClientsToClose.forEach { socket ->
            try {
                socket.close()
            } catch (e: IOException) {
                onLog("Error closing audio connection: ${e.message}")
            }
        }
        if (clientsToClose.isNotEmpty() || h264ClientsToClose.isNotEmpty()) onClientDisconnected()
    }

    fun removeClient(client: Client) {
        if (!clients.remove(client)) return
        try {
            client.socket.close()
        } catch (e: IOException) {
            onLog("Error closing client socket: ${e.message}")
        }
        onClientDisconnected()
    }

    /**
     * Wait for an HTTP streaming client to close.
     *
     * A blocking read is the only reliable EOF signal here: [BufferedReader.ready] returns false at
     * EOF, so the old polling loops never noticed an abruptly disconnected client and kept the
     * camera running for a viewer that was already gone.
     */
    private fun awaitStreamClientClose(socket: Socket, reader: BufferedReader) {
        try {
            socket.soTimeout = STREAM_READ_PROBE_TIMEOUT_MS
        } catch (_: Exception) {
        }
        try {
            while (socket.isConnected && !socket.isClosed) {
                val line = try {
                    reader.readLine()
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
                if (line == null) return
            }
        } catch (_: Exception) {
        }
    }

    /** Estimated stream bandwidth at a given resolution: H.264 target and MJPEG at the current fps. */
    private data class Bitrates(val h264: Int, val mjpeg: Int)

    private data class InfoSize(val w: Int, val h: Int, val bitrateKbps: Bitrates)

    private data class InfoCamera(
        val id: String,
        val facing: String,
        val label: String,
        val sizes: List<InfoSize>,
        val hasFlash: Boolean,
        val sensorOrientation: Int,
        val minZoom: Float?,
        val maxZoom: Float?,
        val nightMode: Boolean,
        val nightManual: Boolean,
        val nightExposureMinMs: Long?,
        val nightExposureMaxMs: Long?,
        val nightIsoMin: Int?,
        val nightIsoMax: Int?,
        /** True when the active path can address focus distance (CameraX on modern Camera2 HALs). */
        val manualFocus: Boolean,
        /** True when this lens has adjustable autofocus that can be frozen. */
        val focusLock: Boolean,
        /** Nearest focus distance in dioptres (1/m), or null when the device does not report it. */
        val minFocusDistance: Float?,
    )

    private data class CameraInfoSource(
        val id: String,
        val logicalId: String,
        val physicalId: String?,
        val facing: String,
        val characteristics: CameraCharacteristics,
        val sizesCharacteristics: CameraCharacteristics,
        val fallbackIndex: Int,
    )

    private data class StreamSettings(
        val cameraId: String?,
        val resolution: String,
        val streamRes: String,
        /** Configured capture API: auto|camerax|camera1. */
        val captureApi: String,
        /** Backend actually running, or null while the camera is idle. */
        val activeCaptureApi: String?,
        val fps: String,
        /** Lowest FPS auto-exposure may fall to in low light ("fps" stays the ceiling). */
        val fpsMin: String,
        /** Advertised CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES of the selected camera (lower..upper). */
        val fpsRanges: List<FpsRange>,
        val lowLightExposureMs: Int,
        val lowLightExposureMaxMs: Int?,
        /** Exposure compensation range of the selected camera; null when it has none. */
        val exposureCompensation: ExposureCompensation?,
        val torch: String,
        val deviceHasFlash: Boolean,
        val audioGain: String,
        val snapshotRes: String,
        val motionDetectionEnabled: Boolean,
        /** Independent Notify on motion switch (off for On demand). */
        val notifyOnMotion: Boolean,
        val motionSensitivity: String,
        val motionRecordStopDelay: String,
        /** Motion zones and the schedule/cooldown that gate detection events. */
        val motionZones: List<MotionZone>,
        val motionArmSchedule: Boolean,
        val motionArmStart: String,
        val motionArmEnd: String,
        val motionArmDays: Int,
        val motionCooldownSeconds: Int,
        val motionSessionActive: Boolean,
        /** ML object-detection gate settings and model state. */
        val mlEnabled: Boolean,
        val mlConfidence: Int,
        val mlPeople: Boolean,
        val mlAnimals: Boolean,
        val mlVehicles: Boolean,
        val mlModelStatus: String,
        val mlModelProgress: Float,
        val mlLastLabels: List<String>,
        /** Sound detection/classification settings and model state. */
        val soundEnabled: Boolean,
        val soundThreshold: Int,
        val soundAdaptiveFloor: Boolean,
        val soundCooldownSeconds: Int,
        val soundClassification: Boolean,
        val soundConfidence: Int,
        val soundModelStatus: String,
        val soundModelProgress: Float,
        val soundLastLabel: String?,
        /** Stable id of the selected microphone; the available devices are at the JSON root. */
        val microphoneId: String?,
        /** Eco idle FPS toggle and live state. */
        val ecoIdleEnabled: Boolean,
        val ecoIdleActive: Boolean,
        val ecoIdleFps: Int,
        /** "Keep device awake" (wake + Wi-Fi lock while idle) and whether Doze may still ignore it. */
        val keepAwakeEnabled: Boolean,
        val keepAwakeBatteryExempt: Boolean,
        /** FTP upload settings and last status. The password is never serialized. */
        val ftpEnabled: Boolean,
        val ftpHost: String,
        val ftpPort: Int,
        val ftpUser: String,
        val ftpRemotePath: String,
        val ftpPassive: Boolean,
        val ftpTls: Boolean,
        val ftpDeleteAfterUpload: Boolean,
        val ftpHasPassword: Boolean,
        val ftpStatus: String,
        val ftpLastError: String?,
        val ftpLastUploaded: String?,
        val recordingMode: String,
        val recordingEvents: RecordingEventConfig,
        val recordingSegmentMinutes: String,
        val recordingStorageLimitPercent: String,
        val recordingRetentionDays: String,
        /** Include microphone audio in local recordings (default on). */
        val recordAudio: Boolean,
        /** Scheduled recording window (daily, day-masked). */
        val recordingScheduleStart: String,
        val recordingScheduleEnd: String,
        val recordingScheduleDays: Int,
        val recordingScheduleActive: Boolean,
        /** Scheduled streaming window (daily, day-masked) gating the media routes. */
        val streamingScheduleEnabled: Boolean,
        val streamingScheduleStart: String,
        val streamingScheduleEnd: String,
        val streamingScheduleDays: Int,
        val streamingScheduleActive: Boolean,
        val onvifEnabled: Boolean,
        val rtspEnabled: Boolean,
        val rtspAudio: Boolean,
        val rtspSubSize: String,
        val rtspSubFps: String,
        val rtspSubBitrate: String,
        /** Main stream target: [StreamEncoding.AUTO] or a manual kbps value. */
        val streamBitrate: String,
        /** "vbr" or "cbr". */
        val streamBitrateMode: String,
        /** Seconds between main-stream keyframes. */
        val streamKeyframeInterval: String,
        /** Spatial GPU denoise strength, 0 (off) to 10. */
        val streamDenoise: String,
        /** Effective H.264 frame size for the current selection/Auto, e.g. "1280x720". */
        val effectiveResolution: String,
        /** Estimated H.264 and MJPEG bitrates for [effectiveResolution], in kbps. */
        val streamBitrateKbps: Bitrates,
        /** Selected night-sight mode; `nightMode.active` also accounts for flash suppression. */
        val nightMode: Boolean,
        /** Night profile is served from live video because this camera's still path is unreliable. */
        val nightLiveVideo: Boolean,
        /** Remove colour from both the live GL and night still pipelines. */
        val nightGrayscale: Boolean,
        /** Whether the selected camera has any usable night still pipeline. */
        val nightModeSupported: Boolean,
        /** Manual night exposure support and limits for the selected camera. */
        val nightManualSupported: Boolean,
        val nightExposureMinMs: Long?,
        val nightExposureMaxMs: Long?,
        val nightExposureMs: Long?,
        val nightIsoMin: Int?,
        val nightIsoMax: Int?,
        val nightIso: Int?,
        /** Automatic night mode: "off", "gps", "lux" or "gps_lux". */
        val nightAutoMode: String,
        val nightAuto: Boolean,
        /** Whether the trigger is allowed to switch night-sight stills itself. */
        val nightAutoSwitching: Boolean,
        val nightAutoOffsetMinutes: Int,
        /** Whether location permission is granted, so the UI can explain why GPS mode is unavailable. */
        val nightAutoLocationGranted: Boolean,
        /** True while a GPS fix is actively being acquired. */
        val nightAutoLocationAcquiring: Boolean,
        val nightAutoLuxThreshold: Int,
        /** Whether the phone has an ambient-light sensor for LUX mode. */
        val nightAutoLuxAvailable: Boolean,
        /** Phone-local start and end of the current/upcoming automatic night-mode period. */
        val nightAutoStart: String?,
        val nightAutoEnd: String?,
        /** Motion-triggered flash/full-video cycle while night mode is active. */
        val nightAutoFlash: Boolean,
        val nightAutoFlashSeconds: Int,
        /** Text burned into the stream itself (web, RTSP and recordings). */
        val osd: CameraOsd.Settings,
        /** Battery temperature in °C at which streaming pauses; 0 disables the guard. */
        val overheatPauseC: Int,
        /** Privacy-mask master switch and the zones (normalised to the displayed picture). */
        val maskingEnabled: Boolean,
        val maskingZones: List<MaskZone>,
        /** Software siren running state and the optional auto-stop duration. */
        val sirenActive: Boolean,
        val sirenDurationSeconds: Int,
        /** Torch brightness override (0 = device default) and the API 33+ ceiling. */
        val torchStrength: Int,
        val torchStrengthMaxLevel: Int?,
        /** The "Hide Sponsor" setting: hides the sponsor button in the app and the web UI. */
        val hideSponsor: Boolean,
    )

    private data class DeviceInfo(
        val context: Context,
        val cameras: List<InfoCamera>,
        val microphones: List<MicrophoneDevice>,
        val batteryPercent: Int,
        /** True while the phone is on external power (charging or full). */
        val charging: Boolean,
        val wifiStrength: Int,
        /** Battery temperature in degrees Celsius, or null when the device does not report it. */
        val temperatureC: Double?,
        val settings: StreamSettings,
        /** Recording state shared with the `/record/status` endpoint. */
        val recordStatus: JSONObject,
        val perCameraSettings: Map<String, Map<String, String>> = emptyMap(),
        /** Live focus-control state of the running backend, for diagnostics. */
        val runtimeFocus: String? = null,
        /** True when the request authenticated with the view-only account. */
        val viewOnly: Boolean = false,
    ) {
        fun toJsonString(): String = JSONObject().apply {
            put("viewOnly", viewOnly)
            put("cameras", JSONArray().apply {
                cameras.forEach { camera ->
                    put(JSONObject().apply {
                        put("id", camera.id)
                        put("facing", camera.facing)
                        put("label", camera.label)
                        put("hasFlash", camera.hasFlash)
                        put("nightMode", JSONObject().apply {
                            put("available", camera.nightMode)
                            put("manual", camera.nightManual)
                            put("exposureMinMs", camera.nightExposureMinMs ?: JSONObject.NULL)
                            put("exposureMaxMs", camera.nightExposureMaxMs ?: JSONObject.NULL)
                            put("isoMin", camera.nightIsoMin ?: JSONObject.NULL)
                            put("isoMax", camera.nightIsoMax ?: JSONObject.NULL)
                        })
                        put("sensorOrientation", camera.sensorOrientation)
                        put("focus", JSONObject().apply {
                            put("manual", camera.manualFocus)
                            put("lock", camera.focusLock)
                            put("minDistance", camera.minFocusDistance ?: JSONObject.NULL)
                        })
                        try {
                            put("zoom", JSONObject().apply {
                                try {
                                    if (camera.minZoom != null) put("min", String.format(Locale.US, "%.1f", camera.minZoom))
                                    else put("min", JSONObject.NULL)
                                } catch (_: Exception) { try { put("min", JSONObject.NULL) } catch (_: Exception) {} }
                                try {
                                    if (camera.maxZoom != null) put("max", String.format(Locale.US, "%.1f", camera.maxZoom))
                                    else put("max", JSONObject.NULL)
                                } catch (_: Exception) { try { put("max", JSONObject.NULL) } catch (_: Exception) {} }
                            })
                        } catch (_: Exception) {}
                        put("sizes", JSONArray().apply {
                            camera.sizes.forEach { size ->
                                put(JSONObject().apply {
                                    put("w", size.w)
                                    put("h", size.h)
                                    put("bitrateKbps", JSONObject().apply {
                                        put("h264", size.bitrateKbps.h264)
                                        put("mjpeg", size.bitrateKbps.mjpeg)
                                    })
                                })
                            }
                        })
                        // Attach any stored per-camera lens/settings if available
                        val lensMap = perCameraSettings[camera.id]
                        if (lensMap != null && lensMap.isNotEmpty()) {
                            put("lensSettings", JSONObject().apply {
                                lensMap.forEach { (k, v) -> put(k, v) }
                            })
                        }
                    })
                }
            })
            put("microphones", JSONArray().apply {
                microphones.forEach { microphone ->
                    put(JSONObject().apply {
                        put("id", microphone.id)
                        put("label", microphone.label)
                        put("type", microphone.type)
                        put("builtIn", microphone.builtIn)
                    })
                }
            })
            put("status", deviceStatusJson(
                recordStatus,
                batteryPercent,
                charging,
                wifiStrength,
                temperatureC,
                runtimeFocus,
                isBatteryOptimizationEnabled = BatteryOptimization.isBatteryOptimizationEnabled(context),
            ))
            put("settings", JSONObject().apply {
                // Keep global stream-level settings here; per-camera lens settings are exposed
                // under `cameras[].lensSettings` and should be used by the UI.
                put("cameraId", settings.cameraId)
                put("resolution", settings.resolution)
                put("streamRes", settings.streamRes)
                put("captureApi", settings.captureApi)
                put("activeCaptureApi", settings.activeCaptureApi ?: JSONObject.NULL)
                put("fps", settings.fps)
                // Low-light behaviour: the floor of the AE target range. A lower floor lets the
                // driver trade frame rate for exposure time in a dark scene.
                put("fpsMin", settings.fpsMin)
                // AE frame-rate ranges the camera advertises, as [lower, upper] pairs, so the
                // panel lists only what the device can actually be asked for.
                put("fpsRanges", JSONArray().apply {
                    settings.fpsRanges.forEach { r ->
                        put(JSONArray().apply { put(r.lower); put(r.upper) })
                    }
                })
                // Live exposure time used when auto-exposure cannot brighten a dark scene (0 = off),
                // the longest one this camera accepts (null = unsupported) and whether it is in use.
                put("lowLightExposure", settings.lowLightExposureMs)
                put("lowLightExposureMaxMs", settings.lowLightExposureMaxMs ?: JSONObject.NULL)
                put("lowLightExposureActive", CameraLightMeter.isManualLowLight())
                // Exposure compensation (EV steps), so the panel can bound its slider to what the
                // sensor accepts instead of a hard-coded ±10 steps.
                put("exposureCompensation", JSONObject().apply {
                    val ec = settings.exposureCompensation
                    put("supported", ec != null)
                    put("min", ec?.minIndex ?: JSONObject.NULL)
                    put("max", ec?.maxIndex ?: JSONObject.NULL)
                    put("stepEv", ec?.stepEv ?: JSONObject.NULL)
                })
                put("torch", settings.torch)
                // Whether ANY rear lens can drive the flash — the torch is a device-level unit,
                // so the UI may offer it even when the selected camera reports none.
                put("deviceHasFlash", settings.deviceHasFlash)
                put("audioGain", settings.audioGain)
                put("snapshotRes", settings.snapshotRes)
                put("motionDetectionEnabled", settings.motionDetectionEnabled)
                put("notifyOnMotion", settings.notifyOnMotion)
                put("motionSensitivity", settings.motionSensitivity)
                put("motionRecordStopDelay", settings.motionRecordStopDelay)
                put("motionZones", JSONArray(MotionZoneSettings.toJson(settings.motionZones)))
                put("motionArmSchedule", settings.motionArmSchedule)
                put("motionArmStart", settings.motionArmStart)
                put("motionArmEnd", settings.motionArmEnd)
                put("motionArmDays", settings.motionArmDays)
                put("motionCooldownSeconds", settings.motionCooldownSeconds)
                put("motionSessionActive", settings.motionSessionActive)
                put("mlEnabled", settings.mlEnabled)
                put("mlConfidence", settings.mlConfidence)
                put("mlPeople", settings.mlPeople)
                put("mlAnimals", settings.mlAnimals)
                put("mlVehicles", settings.mlVehicles)
                put("mlModelStatus", settings.mlModelStatus)
                put("mlModelProgress", settings.mlModelProgress)
                put("mlLastLabels", JSONArray(settings.mlLastLabels))
                put("soundEnabled", settings.soundEnabled)
                put("soundThreshold", settings.soundThreshold)
                put("soundAdaptiveFloor", settings.soundAdaptiveFloor)
                put("soundCooldownSeconds", settings.soundCooldownSeconds)
                put("soundClassification", settings.soundClassification)
                put("soundConfidence", settings.soundConfidence)
                put("soundModelStatus", settings.soundModelStatus)
                put("soundModelProgress", settings.soundModelProgress)
                put("soundLastLabel", settings.soundLastLabel ?: JSONObject.NULL)
                put("microphoneId", settings.microphoneId ?: JSONObject.NULL)
                put("ecoIdleEnabled", settings.ecoIdleEnabled)
                put("ecoIdleActive", settings.ecoIdleActive)
                put("ecoIdleFps", settings.ecoIdleFps)
                put("keepAwakeEnabled", settings.keepAwakeEnabled)
                put("keepAwakeBatteryExempt", settings.keepAwakeBatteryExempt)
                put("ftpEnabled", settings.ftpEnabled)
                put("ftpHost", settings.ftpHost)
                put("ftpPort", settings.ftpPort)
                put("ftpUser", settings.ftpUser)
                put("ftpRemotePath", settings.ftpRemotePath)
                put("ftpPassive", settings.ftpPassive)
                put("ftpTls", settings.ftpTls)
                put("ftpDeleteAfterUpload", settings.ftpDeleteAfterUpload)
                put("ftpHasPassword", settings.ftpHasPassword)
                put("ftpStatus", settings.ftpStatus)
                put("ftpLastError", settings.ftpLastError ?: JSONObject.NULL)
                put("ftpLastUploaded", settings.ftpLastUploaded ?: JSONObject.NULL)
                put("recordingMode", settings.recordingMode)
                put("recordingEvents", settings.recordingEvents.toJsonObject())
                put("recordingSegmentMinutes", settings.recordingSegmentMinutes)
                put("recordingStorageLimitPercent", settings.recordingStorageLimitPercent)
                put("recordingRetentionDays", settings.recordingRetentionDays)
                put("recordAudio", settings.recordAudio)
                put("recordingScheduleStart", settings.recordingScheduleStart)
                put("recordingScheduleEnd", settings.recordingScheduleEnd)
                put("recordingScheduleDays", settings.recordingScheduleDays)
                put("recordingScheduleActive", settings.recordingScheduleActive)
                put("streamingScheduleEnabled", settings.streamingScheduleEnabled)
                put("streamingScheduleStart", settings.streamingScheduleStart)
                put("streamingScheduleEnd", settings.streamingScheduleEnd)
                put("streamingScheduleDays", settings.streamingScheduleDays)
                put("streamingScheduleActive", settings.streamingScheduleActive)
                // Whether RTSP/ONVIF is enabled. Motion detection is always available in the web UI.
                put("onvifEnabled", settings.onvifEnabled)
                put("rtspEnabled", settings.rtspEnabled)
                put("rtspAudio", settings.rtspAudio)
                put("rtspSubSize", settings.rtspSubSize)
                put("rtspSubFps", settings.rtspSubFps)
                put("rtspSubBitrate", settings.rtspSubBitrate)
                put("streamBitrate", settings.streamBitrate)
                put("streamBitrateMode", settings.streamBitrateMode)
                put("streamKeyframeInterval", settings.streamKeyframeInterval)
                put("streamDenoise", settings.streamDenoise)
                put("effectiveResolution", settings.effectiveResolution)
                put("nightMode", JSONObject().apply {
                    put("enabled", settings.nightMode)
                    put("liveVideo", settings.nightLiveVideo)
                    put("nightSightOverride", NightMode.currentNightSightOverride(context) ?: JSONObject.NULL)
                    put("nightSightDesired", NightMode.desiredNightSight(context))
                    put("active", NightMode.isActive(context))
                    put("flashPaused", NightMode.isFlashSuppressed())
                    put("grayscale", settings.nightGrayscale)
                    put("grayscaleDesired", NightMode.desiredGrayscale(context))
                    put("grayscaleFollow", NightMode.isGrayscaleFollowEnabled(context))
                    put("lens", NightLens.nightCamera(context) ?: JSONObject.NULL)
                    put("lensDay", NightLens.dayCamera(context) ?: JSONObject.NULL)
                    put("grayscaleOverride", NightMode.currentGrayscaleOverride(context) ?: JSONObject.NULL)
                    put("grayscaleEffective", NightMode.effectiveGrayscale(context) || settings.nightLiveVideo)
                    put("torchMode", NightMode.torchMode(context))
                    put("available", settings.nightModeSupported)
                    put("manual", settings.nightManualSupported)
                    put("exposureMinMs", settings.nightExposureMinMs ?: JSONObject.NULL)
                    put("exposureMaxMs", settings.nightExposureMaxMs ?: JSONObject.NULL)
                    put("exposureMs", settings.nightExposureMs ?: JSONObject.NULL)
                    put("isoMin", settings.nightIsoMin ?: JSONObject.NULL)
                    put("isoMax", settings.nightIsoMax ?: JSONObject.NULL)
                    put("iso", settings.nightIso ?: JSONObject.NULL)
                    put("auto", settings.nightAuto)
                    put("autoMode", settings.nightAutoMode)
                    put("autoSwitching", settings.nightAutoSwitching)
                    put("autoDark", AutoNightMode.currentDark() ?: JSONObject.NULL)
                    put("autoOffsetMinutes", settings.nightAutoOffsetMinutes)
                    put("autoLocationGranted", settings.nightAutoLocationGranted)
                    put("autoLocationAcquiring", settings.nightAutoLocationAcquiring)
                    put("autoLuxThreshold", settings.nightAutoLuxThreshold)
                    put("autoLuxAvailable", settings.nightAutoLuxAvailable)
                    put("autoLux", AutoNightMode.currentLux(context) ?: JSONObject.NULL)
                    put("autoStart", settings.nightAutoStart ?: JSONObject.NULL)
                    put("autoEnd", settings.nightAutoEnd ?: JSONObject.NULL)
                    put("autoFlash", settings.nightAutoFlash)
                    put("autoFlashSeconds", settings.nightAutoFlashSeconds)
                    put("autoScheduleStart", AutoNightMode.formatScheduleTime(AutoNightMode.scheduleStartMinutes(context)))
                    put("autoScheduleEnd", AutoNightMode.formatScheduleTime(AutoNightMode.scheduleEndMinutes(context)))
                    put("autoCameraAeThreshold", AutoNightMode.cameraAeThreshold(context))
                    put("autoCameraAeExitLuma", AutoNightMode.cameraAeExitLuma(context))
                    put("autoCameraAeSource", CameraLightMeter.currentSource())
                    put("autoCameraAeLatched", CameraLightMeter.isLatched())
                    val ae = CameraLightMeter.sample()
                    put("autoCameraAeIso", ae?.iso ?: JSONObject.NULL)
                    put("autoCameraAeIsoMax", ae?.isoMax ?: JSONObject.NULL)
                    put("autoCameraAeExposureMs", ae?.exposureNs?.let { it / 1_000_000.0 } ?: JSONObject.NULL)
                    put("autoCameraAeFrameMs", ae?.frameDurationNs?.let { it / 1_000_000.0 } ?: JSONObject.NULL)
                    put("autoCameraAeLuma", ae?.luma ?: JSONObject.NULL)
                    put("autoCameraAeNight", CameraLightMeter.currentDecision() ?: JSONObject.NULL)
                    put("captureMode", try {
                        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                        NightMode.captureMode(cm, settings.cameraId).name.lowercase(Locale.US)
                    } catch (_: Exception) {
                        "unknown"
                    })
                })
                put("osd", JSONObject().apply {
                    put("enabled", settings.osd.enabled)
                    put("time", settings.osd.time)
                    put("date", settings.osd.date)
                    put("battery", settings.osd.battery)
                    put("wifi", settings.osd.wifi)
                    put("temperature", settings.osd.temperature)
                    put("cameraName", settings.osd.cameraNameEnabled)
                    put("name", settings.osd.cameraName)
                    put("backgroundAlpha", settings.osd.backgroundAlpha)
                })
                put("overheatPauseC", settings.overheatPauseC)
                put("maskingEnabled", settings.maskingEnabled)
                put("maskingZones", JSONArray(PrivacySettings.toJson(settings.maskingZones)))
                put("sirenActive", settings.sirenActive)
                put("sirenDurationSeconds", settings.sirenDurationSeconds)
                put("torchStrength", settings.torchStrength)
                put("torchStrengthMaxLevel", settings.torchStrengthMaxLevel ?: JSONObject.NULL)
                // Donors can opt out of the sponsor button in the app and the web UI.
                put("hideSponsor", settings.hideSponsor)
                put("streamBitrateKbps", JSONObject().apply {
                    put("h264", settings.streamBitrateKbps.h264)
                    put("mjpeg", settings.streamBitrateKbps.mjpeg)
                })
            })
            put("appVersion", context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty())
        }.toString()
    }

    private fun buildDeviceInfo(viewOnly: Boolean = false): DeviceInfo {
        val context = context
        val idle = clients.isEmpty() && h264Clients.isEmpty() && !cameraBusy()
        val cameraList = buildCameraInfoList(idle)
        // Gather per-camera stored settings from SharedPreferences. Keys use suffixes like
        // zoom_<cameraId>, exposure_<cameraId>, focus_<cameraId> which are already used
        // by getStreamSettings()/handleRemoteControl.
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        // Helper to read a string preference with fallback keys (tries keys in order)
        fun prefStringFallback(default: String?, vararg keys: String): String? {
            for (k in keys) {
                if (prefs.contains(k)) return prefs.getString(k, default)
            }
            return default
        }

        // Helper to read an int preference with fallback keys
        fun prefIntFallback(default: Int, vararg keys: String): Int {
            for (k in keys) {
                if (prefs.contains(k)) return prefs.getInt(k, default)
            }
            return default
        }

        val perCamera = cameraList.associate { cam ->
            val id = cam.id
            // Physical id may be present after ':' (e.g. "1:3")
            val physical = id.substringAfter(':', id)
            val map = mutableMapOf<String, String>()

            // The rotate=/zoom=/scale= controls, the encoders and the GL pipes all bucket per-camera
            // prefs by the *stored* `camera_id` (camId()). That id can be a logical id ("0") whose
            // lenses are enumerated here as tokens ("0:2"), the physical id ("2"), the token itself,
            // or the "back"/"front" facing fallback. `/info.json` must therefore report each entry
            // using the stored camera's keys first (so the active camera mirrors exactly what the
            // stream is baking in), then fall back to the entry's own token/physical keys.
            val storedCamId = prefs.getString("camera_id", null)
            val logicalOfStored = storedCamId?.substringBefore(':')
            val storedPhysical = storedCamId?.substringAfter(':', storedCamId)
            // A token stored id (e.g. "0:4") names ONE exact lens — no siblings share its keys, so
            // only that entry (and its physical fallback) is "the stored camera". Colon-less ids are
            // either the facing placeholder ("back"/"front") or the bare logical id used while no
            // specific lens has been selected; those genuinely broadcast to every camera in their
            // group/facing, because that's exactly what the stream applies when in that state.
            val isStoredCamera = storedCamId != null && when {
                storedCamId.contains(':') -> id == storedCamId || physical == storedPhysical
                else -> id == storedCamId ||
                    physical == storedCamId ||
                    physical == storedPhysical ||
                    id.substringBefore(':') == logicalOfStored ||
                    (storedCamId == "back" && cam.facing == "back") ||
                    (storedCamId == "front" && cam.facing == "front")
            }
            val prefBases = buildList {
                if (isStoredCamera) {
                    add(storedCamId)
                    if (storedPhysical != null && storedPhysical != storedCamId) add(storedPhysical)
                }
                add(id)
                if (physical != id) add(physical)
            }
            fun storedPrefInt(default: Int, prefix: String): Int {
                for (base in prefBases) {
                    val key = "$prefix$base"
                    if (prefs.contains(key)) return prefs.getInt(key, default)
                }
                return default
            }
            fun storedPrefString(default: String?, prefix: String): String? {
                for (base in prefBases) {
                    val key = "$prefix$base"
                    if (prefs.contains(key)) return prefs.getString(key, default)
                }
                return default
            }

            // Zoom: prefer stored-camera key, then token, then physical.
            // Default to the camera-reported minZoom when no saved preference exists
            val defaultMin = String.format(Locale.US, "%.1f", cam.minZoom ?: 1.0f)
            val zoomVal = storedPrefString(defaultMin, "zoom_") ?: defaultMin
            map["zoom"] = zoomVal

            // Exposure
            map["exposure"] = storedPrefString("0", "exposure_") ?: "0"

            // Focus distance
            map["focusDistance"] = storedPrefString("-1", "focus_") ?: "-1"
            // Focus lock (freeze autofocus at the current lens position) is per camera too.
            map["focusLock"] = storedPrefString("false", "focus_lock_") ?: "false"

            // Rotation
            map["rotate"] = storedPrefInt(0, "camera_rotate_").toString()

            // Scale
            map["scale"] = storedPrefString("1.0", "stream_scale_") ?: "1.0"

            // Contrast
            map["contrast"] = storedPrefString("0", "camera_contrast_") ?: "0"

            // Mirror
            map["mirror"] = storedPrefString("false", "mirror_") ?: "false"

            // Snapshot resolution optional (per-camera)
            storedPrefString(null, "snapshot_res_")?.let { map["snapshotRes"] = it }

            // Crop rectangle (normalised left,top,right,bottom); empty means the full frame.
            map["crop"] = storedPrefString("", CropRegion.PREF_PREFIX) ?: ""

            id to map
        }

        val microphoneSnapshot = MicrophoneSelection.snapshot(context)
        return DeviceInfo(
            context = context,
            cameras = cameraList,
            microphones = microphoneSnapshot.microphones,
            batteryPercent = getBatteryPercent(),
            charging = getCharging(),
            wifiStrength = getWifiStrength(),
            temperatureC = getTemperatureC(),
            settings = getStreamSettings(cameraList, microphoneSnapshot.selected?.id),
            recordStatus = onRecordStatus(),
            perCameraSettings = perCamera,
            runtimeFocus = runtimeFocus(),
            viewOnly = viewOnly,
        )
    }

    private fun getStreamSettings(
        cameraList: List<InfoCamera> = emptyList(),
        microphoneId: String? = null,
    ): StreamSettings {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val storedCameraId = prefs.getString("camera_id", null)
        // Prefer the stored camera id; if it's canonical (e.g. physical id) but the UI
        // options use a logical:physical token (e.g. "1:3"), map to that token so the
        // client can select the correct option value. Fall back to the first camera id.
        var cameraId = storedCameraId
        if (cameraId == null) cameraId = cameraList.firstOrNull()?.id
        else {
            // If the stored id isn't in cameraList but a camera has a matching physical id,
            // prefer the cameraList id (logical:physical) so UI selection matches.
            if (cameraList.none { it.id == cameraId }) {
                val match = cameraList.firstOrNull { it.id.endsWith(":$cameraId") }
                if (match != null) cameraId = match.id
            }
        }
        val quality = prefs.getString("camera_resolution", "low") ?: "low"
        val streamRes = prefs.getString("stream_res", "auto") ?: "auto"
        val fps = prefs.getString("stream_fps", "30") ?: "30"
        val fpsInt = (fps.toIntOrNull() ?: 30).coerceIn(1, 60)
        val manualKbps = StreamEncoding.parseBitrateKbps(
            prefs.getString(StreamEncoding.PREF_BITRATE, null)
        )
        val keyframeIntervalSec = StreamEncoding.parseKeyframeIntervalSec(
            prefs.getString(StreamEncoding.PREF_KEYFRAME_INTERVAL, null)
        )
        val bitrateMode = StreamEncoding.normalizeMode(
            prefs.getString(StreamEncoding.PREF_BITRATE_MODE, null)
        )
        // Same sizing/clamping path the encoder uses, so the UI's estimate matches the stream.
        // When the camera is live, prefer the encoder's real frame size: a lens can negotiate a
        // smaller size than requested (notably a front camera whose YUV path tops out below its
        // preview sizes), and the status must not keep advertising the request.
        val encCaps = H264HardwareEncoder.caps()
        val (effectiveW, effectiveH) = actualStreamSize()
            ?: effectiveStreamSize(cameraId, streamRes, quality, encCaps)
        val h264Bps = StreamSizing.targetBps(effectiveW, effectiveH, fpsInt, manualKbps, encCaps)
        // MJPEG applies the per-camera Scale post-processing before compressing, so its estimate
        // uses the scaled output size.
        val scale = streamScaleFor(cameraId)
        val mjpegW = Math.round(effectiveW * scale).coerceAtLeast(1)
        val mjpegH = Math.round(effectiveH * scale).coerceAtLeast(1)
        val nightManual = NightMode.manualExposure(context, cameraId)
        val autoMode = AutoNightMode.mode(context)
        val autoOffset = AutoNightMode.offsetMinutes(context)
        val autoWindow = if (AutoNightMode.modeIncludesGps(autoMode)) {
            AutoNightMode.cachedLocation(context)?.let { point ->
                AutoNightMode.nightWindow(
                    System.currentTimeMillis(),
                    point.latitude,
                    point.longitude,
                    autoOffset,
                )
            }
        } else {
            null
        }
        val autoStartText = when {
            autoWindow != null -> AutoNightMode.formatLocalTime(context, autoWindow.startMs)
            AutoNightMode.modeIncludesSchedule(autoMode) ->
                AutoNightMode.formatScheduleTime(AutoNightMode.scheduleStartMinutes(context))
            else -> null
        }
        val autoEndText = when {
            autoWindow != null -> AutoNightMode.formatLocalTime(context, autoWindow.endMs)
            AutoNightMode.modeIncludesSchedule(autoMode) ->
                AutoNightMode.formatScheduleTime(AutoNightMode.scheduleEndMinutes(context))
            else -> null
        }
        // The stored camera id may be a logical token ("0:2") while the snapshot path uses the
        // openable id ("2"). Check every alias so the panel and /video/snapshot agree on the mode.
        val snapshotResBases = linkedSetOf<String>()
        fun addSnapshotBasis(id: String?) {
            if (id.isNullOrBlank()) return
            snapshotResBases.add(id)
            val phys = id.substringAfter(':', id)
            if (phys.isNotBlank()) snapshotResBases.add(phys)
        }
        addSnapshotBasis(storedCameraId)
        addSnapshotBasis(cameraId)
        val snapshotRes = snapshotResBases.firstNotNullOfOrNull { base ->
            prefs.getString("snapshot_res_$base", null)?.takeIf { it == "max" || it == "stream" }
        } ?: "max"
        val captureApiPref = prefs.getString("capture_api", "auto") ?: "auto"
        val activeApi = activeCaptureApi()
        // While the camera is idle the backend is null, so fall back to what chooseApi() would use
        // for this camera instead of treating an idle Camera1 device as CameraX-capable.
        val effectiveApi = activeApi ?: when (captureApiPref) {
            "camera1", "camerax" -> captureApiPref
            else -> {
                val legacy = try {
                    val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                    NightMode.characteristics(cm, cameraId)
                        ?.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ==
                        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
                } catch (_: Exception) {
                    false
                }
                if (legacy) "camera1" else "camerax"
            }
        }
        val lowLightCapability = if (effectiveApi == "camera1") null
            else LowLightExposure.capability(context, cameraId)
        val lowLightRequested = prefs.getString(LowLightExposure.PREF, null)
            ?.let(LowLightExposure::parse) ?: LowLightExposure.OFF
        val lowLightExposure = lowLightCapability?.let {
            LowLightExposure.effectiveMs(lowLightRequested, it)
        } ?: lowLightRequested
        return StreamSettings(
            cameraId = cameraId,
            resolution = quality,
            streamRes = streamRes,
            captureApi = captureApiPref,
            activeCaptureApi = activeApi,
            fps = fps,
            fpsMin = (prefs.getString("stream_fps_min", "5")?.toIntOrNull() ?: 5)
                .coerceIn(1, fpsInt)
                .toString(),
            fpsRanges = CaptureFps.advertised(context, cameraId),
            lowLightExposureMs = lowLightExposure,
            lowLightExposureMaxMs = lowLightCapability?.maxExposureMs,
            exposureCompensation = ExposureCompensation.forCamera(context, cameraId),
            torch = prefs.getString("camera_torch", "off") ?: "off",
            deviceHasFlash = anyBackCameraWithFlash(),
            audioGain = prefs.getString("audio_gain", "1.0") ?: "1.0",
            snapshotRes = snapshotRes,
            motionDetectionEnabled = MotionMonitor.motionDetectionEnabled(context),
            notifyOnMotion = MotionMonitor.notifyEnabled(context),
            motionSensitivity = prefs.getString(MotionMonitor.PREF_SENSITIVITY, MotionMonitor.DEFAULT_SENSITIVITY.toString())
                ?: MotionMonitor.DEFAULT_SENSITIVITY.toString(),
            motionRecordStopDelay = prefs.getString(MotionMonitor.PREF_STOP_DELAY, MotionMonitor.DEFAULT_STOP_DELAY.toString())
                ?: MotionMonitor.DEFAULT_STOP_DELAY.toString(),
            motionZones = MotionZoneSettings.zones(prefs),
            motionArmSchedule = prefs.getBoolean(MotionMonitor.PREF_ARM_ENABLED, false),
            motionArmStart = MotionArmingPolicy.formatClock(
                MotionArmingPolicy.parseClock(prefs.getString(MotionMonitor.PREF_ARM_START, MotionMonitor.DEFAULT_ARM_START), 0),
            ),
            motionArmEnd = MotionArmingPolicy.formatClock(
                MotionArmingPolicy.parseClock(prefs.getString(MotionMonitor.PREF_ARM_END, MotionMonitor.DEFAULT_ARM_END), 0),
            ),
            motionArmDays = prefs.getInt(MotionMonitor.PREF_ARM_DAYS, MotionMonitor.DEFAULT_ARM_DAYS)
                .let { if (it == 0) MotionMonitor.DEFAULT_ARM_DAYS else it and 0x7f },
            motionCooldownSeconds = (prefs.getString(MotionMonitor.PREF_MOTION_COOLDOWN, MotionMonitor.DEFAULT_MOTION_COOLDOWN.toString())
                ?.toIntOrNull() ?: MotionMonitor.DEFAULT_MOTION_COOLDOWN).coerceIn(0, MotionMonitor.MAX_MOTION_COOLDOWN),
            motionSessionActive = MotionSessionState.active,
            mlEnabled = MlDetectionSettings.notifyMotion(prefs),
            mlConfidence = MlDetectionSettings.confidence(prefs),
            mlPeople = MlDetectionSettings.people(prefs),
            mlAnimals = MlDetectionSettings.animals(prefs),
            mlVehicles = MlDetectionSettings.vehicles(prefs),
            mlModelStatus = MlDetectionState.objectStatus(),
            mlModelProgress = MlDetectionState.objectProgress(),
            mlLastLabels = MlDetectionState.lastLabels,
            soundEnabled = SoundDetectionSettings.enabled(prefs),
            soundThreshold = SoundDetectionSettings.threshold(prefs),
            soundAdaptiveFloor = SoundDetectionSettings.adaptive(prefs),
            soundCooldownSeconds = SoundDetectionSettings.cooldown(prefs),
            soundClassification = SoundDetectionSettings.classification(prefs),
            soundConfidence = SoundDetectionSettings.confidence(prefs),
            soundModelStatus = MlDetectionState.soundStatus(),
            soundModelProgress = MlDetectionState.soundProgress(),
            soundLastLabel = MlDetectionState.lastSoundLabel,
            microphoneId = microphoneId,
            ecoIdleEnabled = prefs.getBoolean("eco_idle_enabled", false),
            ecoIdleActive = EcoIdleState.active,
            ecoIdleFps = EcoIdleState.effectiveFps.takeIf { it > 0 }
                ?: (prefs.getString("stream_fps", "30")?.toIntOrNull() ?: 30),
            keepAwakeEnabled = prefs.getBoolean(KeepAwake.PREF_ENABLED, false),
            keepAwakeBatteryExempt = BatteryOptimization.isIgnoringBatteryOptimizations(context),
            ftpEnabled = FtpSettings.read(prefs).enabled,
            ftpHost = FtpSettings.read(prefs).host,
            ftpPort = FtpSettings.read(prefs).port,
            ftpUser = FtpSettings.read(prefs).user,
            ftpRemotePath = FtpSettings.read(prefs).remotePath,
            ftpPassive = FtpSettings.read(prefs).passive,
            ftpTls = FtpSettings.read(prefs).tls,
            ftpDeleteAfterUpload = FtpSettings.read(prefs).deleteAfterUpload,
            ftpHasPassword = SecureStorage(context).containsSecureString(SecureStorage.KEY_FTP_PASSWORD),
            ftpStatus = FtpSettings.status(prefs),
            ftpLastError = FtpSettings.lastError(prefs),
            ftpLastUploaded = FtpSettings.lastUploaded(prefs),
            recordingMode = MotionMonitor.modeFor(context),
            recordingEvents = RecordingEventConfig.read(prefs),
            recordingSegmentMinutes = prefs.getString(
                MotionMonitor.PREF_SEGMENT_MINUTES,
                MotionMonitor.DEFAULT_SEGMENT_MINUTES.toString()
            ) ?: MotionMonitor.DEFAULT_SEGMENT_MINUTES.toString(),
            recordingStorageLimitPercent = prefs.getString(
                MotionMonitor.PREF_STORAGE_LIMIT_PERCENT,
                MotionMonitor.DEFAULT_STORAGE_LIMIT_PERCENT.toString()
            ) ?: MotionMonitor.DEFAULT_STORAGE_LIMIT_PERCENT.toString(),
            recordingRetentionDays = RecordingsHelper.retentionDays(context).toString(),
            recordAudio = RecordingsHelper.recordAudioEnabled(context),
            recordingScheduleStart = ScheduledRecordingPolicy.startText(prefs),
            recordingScheduleEnd = ScheduledRecordingPolicy.endText(prefs),
            recordingScheduleDays = ScheduledRecordingPolicy.daysMask(prefs),
            recordingScheduleActive = ScheduledRecordingPolicy.isActive(context),
            streamingScheduleEnabled = ScheduledStreamingPolicy.isEnabled(prefs),
            streamingScheduleStart = ScheduledStreamingPolicy.startText(prefs),
            streamingScheduleEnd = ScheduledStreamingPolicy.endText(prefs),
            streamingScheduleDays = ScheduledStreamingPolicy.daysMask(prefs),
            streamingScheduleActive = ScheduledStreamingPolicy.isActive(context),
            onvifEnabled = OnvifConfig.isEnabled(context),
            rtspEnabled = prefs.getBoolean(RtspServer.PREF_ENABLED, false),
            rtspAudio = prefs.getBoolean(RtspServer.PREF_AUDIO, true),
            rtspSubSize = prefs.getString(RtspServer.PREF_SUB_SIZE, null)
                ?: RtspServer.DEFAULT_SUB_SIZE.toString(),
            rtspSubFps = prefs.getString(RtspServer.PREF_SUB_FPS, null)
                ?: RtspServer.DEFAULT_SUB_FPS.toString(),
            rtspSubBitrate = prefs.getString(RtspServer.PREF_SUB_BITRATE, null)
                ?: RtspServer.DEFAULT_SUB_BITRATE_KBPS.toString(),
            streamBitrate = manualKbps?.toString() ?: StreamEncoding.AUTO,
            streamBitrateMode = bitrateMode,
            streamKeyframeInterval = keyframeIntervalSec.toString(),
            streamDenoise = NoiseReduction.stored(prefs).toString(),
            effectiveResolution = "${effectiveW}x${effectiveH}",
            streamBitrateKbps = Bitrates(
                h264 = h264Bps / 1000,
                mjpeg = StreamSizing.estimateMjpegKbps(
                    mjpegW,
                    mjpegH,
                    fpsInt,
                    DeviceMemoryHelper.mjpegJpegQuality(context),
                ),
            ),
            nightMode = NightMode.isEnabled(context),
            nightLiveVideo = nightProfileLiveVideo(),
            nightGrayscale = NightMode.isGrayscaleEnabled(context),
            nightModeSupported = NightMode.supports(context, cameraId),
            nightManualSupported = nightManual != null,
            nightExposureMinMs = nightManual?.minExposureMs,
            nightExposureMaxMs = nightManual?.maxExposureMs,
            nightExposureMs = nightManual?.let { NightMode.currentExposureMs(context, cameraId, it) },
            nightIsoMin = nightManual?.minIso,
            nightIsoMax = nightManual?.maxIso,
            nightIso = nightManual?.let { NightMode.currentIso(context, cameraId, it) },
            nightAuto = AutoNightMode.isEnabled(context),
            nightAutoMode = autoMode,
            nightAutoSwitching = AutoNightMode.isSwitchingEnabled(context),
            nightAutoOffsetMinutes = autoOffset,
            nightAutoLocationGranted = AutoNightMode.hasLocationPermission(context),
            nightAutoLocationAcquiring = AutoNightMode.isAcquiringLocation(),
            nightAutoLuxThreshold = AutoNightMode.luxThreshold(context),
            nightAutoLuxAvailable = AutoNightMode.hasLightSensor(context),
            nightAutoStart = autoStartText,
            nightAutoEnd = autoEndText,
            nightAutoFlash = NightMode.autoFlashEnabled(context),
            nightAutoFlashSeconds = NightMode.autoFlashSeconds(context),
            osd = CameraOsd.read(prefs),
            overheatPauseC = OverheatProtection.stored(prefs),
            maskingEnabled = prefs.getBoolean(PrivacySettings.PREF_ENABLED, false),
            maskingZones = PrivacySettings.zones(prefs),
            sirenActive = SirenState.active,
            sirenDurationSeconds = prefs.getString("siren_duration_seconds", "0")?.toIntOrNull() ?: 0,
            torchStrength = TorchStrengthPolicy.sanitize(
                prefs.getString("torch_strength", "0")?.toIntOrNull(),
            ),
            torchStrengthMaxLevel = torchStrengthMaxLevel(),
            hideSponsor = prefs.getBoolean("hide_sponsor", false),
        )
    }

    /**
     * The size the selected lens will actually capture before a stream starts: the stored size
     * fitted to encoder caps, then negotiated against the output path the lens uses. This is the
     * idle counterpart of [actualStreamSize], and keeps `/info.json` honest when a front camera's
     * YUV path cannot reach the 1080p listed for its preview surface.
     */
    private fun effectiveStreamSize(
        cameraId: String?,
        streamRes: String,
        quality: String,
        caps: H264HardwareEncoder.Companion.Caps,
    ): Pair<Int, Int> {
        val (w, h) = StreamSizing.effectiveSize(streamRes, quality, caps)
        val source = cameraSourceFor(cameraId) ?: return w to h
        val ch = source.sizesCharacteristics
        val hardwareLevel = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            ?: source.characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val path = CameraStreamSizing.outputPath(
            front = source.facing == "front",
            hardwareLevel = hardwareLevel,
            captureApi = prefs.getString("capture_api", "auto"),
        )
        val supported = CameraStreamSizing.outputSizes(ch, path)
            ?.filter { it.first <= caps.maxW && it.second <= caps.maxH }
            ?: return w to h
        return StreamSizing.negotiateSize(w, h, supported)
    }

    /** The camera list entry matching a stored id/token, or null when it cannot be resolved. */
    private fun cameraSourceFor(cameraId: String?): CameraInfoSource? {
        if (cameraId.isNullOrBlank()) return null
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            cameraInfoSources(cm).firstOrNull {
                it.id == cameraId || it.logicalId == cameraId || it.physicalId == cameraId
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Per-camera MJPEG output scale (the Scale post-processing control); 1.0 when unset. */
    private fun streamScaleFor(cameraId: String?): Float {
        if (cameraId.isNullOrBlank()) return 1f
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val physicalId = cameraId.substringAfter(':', cameraId)
        val keys = if (physicalId != cameraId) {
            listOf("stream_scale_$cameraId", "stream_scale_$physicalId")
        } else {
            listOf("stream_scale_$cameraId")
        }
        for (key in keys) {
            if (prefs.contains(key)) {
                val value = prefs.getString(key, null)?.toFloatOrNull() ?: return 1f
                return if (value.isFinite() && value > 0f) value else 1f
            }
        }
        return 1f
    }

    /** True if any rear-facing lens reports a flash unit. Auxiliary lenses (ultra-wide, depth)
     *  often report none even though they physically share the main lens's flash — the torch is
     *  a device-level unit, so one capable rear camera is enough to offer it everywhere. */
    private fun anyBackCameraWithFlash(): Boolean = try {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        cm.cameraIdList.any { id ->
            try {
                val ch = cm.getCameraCharacteristics(id)
                ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    ch.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT
            } catch (_: Throwable) { false }
        }
    } catch (_: Throwable) { false }

    private fun buildCameraInfoList(idle: Boolean): List<InfoCamera> {
        val encCaps = H264HardwareEncoder.caps()
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        return try {
            val sources = cameraInfoSources(cm)

            // Sensor size varies between physical lenses (e.g. ultra-wide sensors are often
            // smaller than the main sensor), so a simple focal-length ratio (e.g. 2.22/4.38 = 0.51)
            // understates how wide the ultra-wide lens actually is. The OEM camera HAL derives its
            // zoom ratio from the *effective* focal length (focal length normalized by sensor
            // width), which accounts for this. We replicate that here: effectiveFocal = focal_mm / sensorWidth_mm.
            fun sensorWidthMm(s: CameraInfoSource): Float? = try {
                val sz = s.sizesCharacteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    ?: s.characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                sz?.width?.takeIf { it > 0f }
            } catch (_: Exception) { null }

            fun focalLengthsOf(s: CameraInfoSource): FloatArray? = try {
                s.sizesCharacteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?: s.characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            } catch (_: Exception) { null }

            // Effective (sensor-normalized) focal length for a source; larger = narrower FOV = more "zoomed in"
            fun effectiveFocal(s: CameraInfoSource): Float? {
                val fl = focalLengthsOf(s)?.takeIf { it.isNotEmpty() } ?: return null
                val sw = sensorWidthMm(s) ?: return null
                val f = fl.maxOrNull() ?: return null
                return f / sw
            }

            // Group by logical camera id: only lenses within the same logical multi-camera group
            // (e.g. main + ultra-wide under logical "0") share a common zoom slider / 1.0x reference.
            val groupMaxEffectiveFocal: Map<String, Float?> = sources.groupBy { it.logicalId }
                .mapValues { (_, group) -> group.mapNotNull { effectiveFocal(it) }.maxOrNull() }

            // Fallback: plain focal-length ratio within the same logical group (used only if
            // sensor physical size isn't available on this device).
            val groupMaxRawFocal: Map<String, Float?> = sources.groupBy { it.logicalId }
                .mapValues { (_, group) ->
                    group.mapNotNull { focalLengthsOf(it)?.maxOrNull() }.maxOrNull()
                }

            // Keep the user's saved stream size in the reported list even when the camera is busy
            // and does not enumerate it right now (Camera1 preview sizes below are only available
            // while idle). Without this, /info.json can omit the selected size and the web UI would
            // treat it as unsupported and fall back to Auto.
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val streamFps = (prefs.getString("stream_fps", "30")?.toIntOrNull() ?: 30).coerceAtLeast(1)
            val mjpegQuality = DeviceMemoryHelper.mjpegJpegQuality(context)
            val storedCamId = prefs.getString("camera_id", null)
            val captureApi = prefs.getString("capture_api", "auto")
            val savedStreamSize = Regex("^(\\d+)x(\\d+)$")
                .find(prefs.getString("stream_res", "auto") ?: "auto")
                ?.let { m ->
                    val w = m.groupValues[1].toIntOrNull()
                    val h = m.groupValues[2].toIntOrNull()
                    if (w != null && h != null && w > 0 && h > 0) w to h else null
                }

            sources.map { source ->
                val ch = source.sizesCharacteristics
                val label = cameraLabel(source)
                val hardwareLevel = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                    ?: source.characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                val path = CameraStreamSizing.outputPath(
                    front = source.facing == "front",
                    hardwareLevel = hardwareLevel,
                    captureApi = captureApi,
                )
                val set = LinkedHashSet<Pair<Int, Int>>()
                when (path) {
                    CameraOutputStream.SURFACE, CameraOutputStream.YUV ->
                        CameraStreamSizing.outputSizes(ch, path)?.let { set.addAll(it) }
                    CameraOutputStream.CAMERA1 -> {
                        // Camera2's surface list is a useful fallback while the camera is busy and
                        // the legacy API cannot be opened to enumerate its preview sizes.
                        CameraStreamSizing.outputSizes(ch, CameraOutputStream.SURFACE)
                            ?.let { set.addAll(it) }
                        if (idle) {  // Camera1 preview sizes expose 16:9 that LEGACY Camera2 omits
                            try {
                                @Suppress("DEPRECATION") val c1 = android.hardware.Camera.open(source.physicalId?.toIntOrNull() ?: source.logicalId.toIntOrNull() ?: source.fallbackIndex)
                                @Suppress("DEPRECATION") c1.parameters.supportedPreviewSizes?.forEach { set.add(it.width to it.height) }
                                @Suppress("DEPRECATION") c1.release()
                            } catch (_: Exception) {}
                        }
                    }
                }
                if (savedStreamSize != null) {
                    val savedApplies = storedCamId == null ||
                        storedCamId == source.id ||
                        storedCamId == source.logicalId ||
                        storedCamId == source.physicalId ||
                        storedCamId == source.facing
                    // Only advertise the stored size if this lens can really deliver it. The web UI
                    // separately keeps an unavailable saved value selectable, so dropping it here
                    // does not rewrite the preference to Auto.
                    if (savedApplies && (set.isEmpty() || savedStreamSize in set)) set.add(savedStreamSize)
                }
                val scale = streamScaleFor(source.id)
                val sizes = set
                    .filter { it.first <= encCaps.maxW && it.second <= encCaps.maxH }
                    .sortedByDescending { it.first * it.second }
                    .map { (w, h) ->
                        val (effectiveW, effectiveH) = StreamSizing.fitToCaps(w, h, encCaps)
                        val mjpegW = Math.round(effectiveW * scale).coerceAtLeast(1)
                        val mjpegH = Math.round(effectiveH * scale).coerceAtLeast(1)
                        InfoSize(
                            w, h,
                            Bitrates(
                                h264 = StreamSizing.estimateKbps(effectiveW, effectiveH, streamFps, encCaps),
                                mjpeg = StreamSizing.estimateMjpegKbps(
                                    mjpegW, mjpegH, streamFps, mjpegQuality
                                ),
                            )
                        )
                    }
                // Check both physical and logical characteristics for flash availability
                // Some devices report flash on logical camera, others on physical
                val hasFlash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true ||
                    source.characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                // Night mode can be exposed through the OEM Camera Extension, a Camera2 scene mode,
                // or (newer devices) the low-light AE boost mode. Check every path.
                val nightMode = NightMode.hasNightExtension(cm, source.logicalId) ||
                    NightMode.sceneModeSupported(ch) ||
                    NightMode.lowLightBoostSupported(ch) ||
                    NightMode.sceneModeSupported(source.characteristics) ||
                    NightMode.lowLightBoostSupported(source.characteristics) ||
                    NightMode.manualExposure(ch) != null ||
                    NightMode.manualExposure(source.characteristics) != null
                val nightManual = NightMode.manualExposure(cm, source.id)
                val sensorOrientation = (ch.get(CameraCharacteristics.SENSOR_ORIENTATION)
                    ?: source.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION)) ?: 0
                // Gather zoom-related characteristics and compute fallbacks
                val (minZoom, maxZoom) = try {
                    val rangeRaw = getZoomRatioRangeSafe(ch) ?: getZoomRatioRangeSafe(source.characteristics)
                    val focalLensRaw = focalLengthsOf(source)
                    val scalerMaxRaw = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                        ?: source.characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)

                    val thisEffectiveFocal = effectiveFocal(source)
                    val groupMaxEff = groupMaxEffectiveFocal[source.logicalId]
                    val thisRawFocalMax = focalLensRaw?.maxOrNull()
                    val groupMaxRaw = groupMaxRawFocal[source.logicalId]

                    // Preferred: sensor-size-normalized ratio (matches how the camera HAL derives
                    // its multi-camera zoom ratio). Falls back to a plain focal-length ratio
                    // (within the same logical group) if sensor physical size isn't reported.
                    val focalDerivedMin: Float? = try {
                        when {
                            thisEffectiveFocal != null && groupMaxEff != null && groupMaxEff > 0f ->
                                (thisEffectiveFocal / groupMaxEff).coerceAtLeast(0.05f)
                            thisRawFocalMax != null && groupMaxRaw != null && groupMaxRaw > 0f ->
                                (thisRawFocalMax / groupMaxRaw).coerceAtLeast(0.05f)
                            else -> null
                        }
                    } catch (_: Exception) { null }

                    val computedMin: Float? = try {
                        when {
                            // If the camera reports a zoom range, prefer its lower bound,
                            // but allow a focal-derived min if it suggests a smaller (sub-1.0) min zoom.
                            rangeRaw != null -> {
                                val reported = rangeRaw.lower.toFloat()
                                if (focalDerivedMin != null && focalDerivedMin < reported) focalDerivedMin else reported
                            }
                            // Otherwise use focal-derived min if available
                            focalDerivedMin != null -> focalDerivedMin
                            else -> null
                        }
                    } catch (_: Exception) { null }

                    val computedMax: Float? = try {
                        when {
                            // The zoom-ratio range is the camera's complete supported interval.
                            // Prefer its upper bound over SCALER_AVAILABLE_MAX_DIGITAL_ZOOM: the
                            // latter describes crop zoom and can be broader than the ratio range
                            // exposed by a logical/physical multi-camera configuration, which would
                            // advertise a slider max that CameraX rejects.
                            rangeRaw != null -> rangeRaw.upper.toFloat()
                            // Older cameras do not expose CONTROL_ZOOM_RATIO_RANGE; use their
                            // digital crop maximum as the best available upper bound.
                            scalerMaxRaw != null -> try { scalerMaxRaw } catch (_: Exception) { null }
                            // Otherwise derive from the same sensor-normalized ratio, inverted
                            thisEffectiveFocal != null && groupMaxEff != null && thisEffectiveFocal > 0f ->
                                (groupMaxEff / thisEffectiveFocal).coerceAtLeast(1.0f)
                            thisRawFocalMax != null && groupMaxRaw != null && thisRawFocalMax > 0f ->
                                (groupMaxRaw / thisRawFocalMax).coerceAtLeast(1.0f)
                            else -> null
                        }
                    } catch (_: Exception) { null }

                    // Detailed debug log to help trace why min/max were chosen
                    // Apply rounding policy: min -> floor to 1 decimal, max -> ceil to 1 decimal
                    fun roundDown1(v: Float) = floor(v * 10f) / 10f
                    fun roundUp1(v: Float) = ceil(v * 10f) / 10f

                    var roundedMin: Float? = null
                    var roundedMax: Float? = null
                    try {
                        val focalStr = focalLensRaw?.joinToString(",") ?: "<none>"
                        roundedMin = computedMin?.let { roundDown1(it) }
                        roundedMax = computedMax?.let { roundUp1(it) } ?: scalerMaxRaw?.let { try { roundUp1(it) } catch (_: Exception) { null } }

                        val minStr = roundedMin?.toString() ?: "<unknown>"
                        val maxStr = roundedMax?.toString() ?: "<none>"
                        val reportedLower = try { rangeRaw?.lower?.toString() ?: "<none>" } catch (_: Exception) { "<err>" }
                        val reportedUpper = try { rangeRaw?.upper?.toString() ?: "<none>" } catch (_: Exception) { "<err>" }

                        if (zoomInfoLoggedCameraIds.add(source.id)) onLog("Camera ${source.id} zoom info: CONTROL_ZOOM_RATIO_RANGE=[$reportedLower,$reportedUpper], LENS_INFO_AVAILABLE_FOCAL_LENGTHS=$focalStr, effectiveFocal=${thisEffectiveFocal ?: "<none>"}, groupMaxEffectiveFocal=${groupMaxEff ?: "<none>"}, focalDerivedMin=${focalDerivedMin ?: "<none>"}, computedMinZoom=$minStr, computedMaxZoom=$maxStr")
                    } catch (_: Exception) {}

                    Pair(roundedMin, roundedMax)
                } catch (_: Exception) { Pair(null, null) }
                val minFocusDistance = try {
                    ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                        ?: source.characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                } catch (_: Exception) { null }
                val afModes = try {
                    ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                        ?: source.characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                } catch (_: Exception) { null }
                val focusLock = afModes?.any {
                    it == CameraCharacteristics.CONTROL_AF_MODE_AUTO ||
                        it == CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE ||
                        it == CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                } == true || (minFocusDistance ?: 0f) > 0f
                // Camera1 (used on LEGACY HALs) has no focus-distance control, and LEGACY Camera2
                // only accepts infinity, so only offer the graded slider on the CameraX path.
                val manualFocus = hardwareLevel != CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY &&
                    captureApi != "camera1"
                InfoCamera(
                    source.id, source.facing, label, sizes, hasFlash, sensorOrientation,
                    minZoom, maxZoom, nightMode, nightManual != null,
                    nightManual?.minExposureMs, nightManual?.maxExposureMs,
                    nightManual?.minIso, nightManual?.maxIso,
                    manualFocus, focusLock, minFocusDistance,
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun cameraInfoSources(cm: CameraManager): List<CameraInfoSource> {
        val sources = mutableListOf<CameraInfoSource>()
        val allPhysicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            cm.cameraIdList.flatMap { logicalId ->
                try {
                    cm.getCameraCharacteristics(logicalId).physicalCameraIds
                } catch (_: Throwable) {
                    emptySet()
                }
            }.toSet()
        } else emptySet()
        cm.cameraIdList.forEachIndexed { i, logicalId ->
            if (logicalId in allPhysicalIds) return@forEachIndexed
            val logical = cm.getCameraCharacteristics(logicalId)
            val facing = when (logical.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_FRONT -> "front"
                CameraCharacteristics.LENS_FACING_BACK -> "back"
                else -> "external"
            }
            val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                logical.physicalCameraIds
                    .filter { it != logicalId }
                    .sorted()
            } else emptyList()

            if (physicalIds.isNotEmpty()) {
                physicalIds.forEach { physicalId ->
                    val physical = try {
                        cm.getCameraCharacteristics(physicalId)
                    } catch (_: Throwable) {
                        logical
                    }
                    sources.add(CameraInfoSource("$logicalId:$physicalId", logicalId, physicalId, facing, logical, physical, i))
                }
            } else {
                sources.add(CameraInfoSource(logicalId, logicalId, null, facing, logical, logical, i))
            }
        }
        return sources
    }

    /** Returns `(cameraId, label)` pairs matching the web UI's lens selector. */
    fun listCameraOptions(): List<Pair<String, String>> = try {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        cameraInfoSources(cm).map { source -> source.id to cameraLabel(source) }
    } catch (_: Exception) {
        emptyList()
    }

    private fun cameraLabel(source: CameraInfoSource): String {
        val id = source.physicalId ?: source.logicalId
        val displayId = source.physicalId ?: source.logicalId
        val facing = source.facing
        val ch = source.characteristics
        val facingLabel = facing.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        val physicalLabel = "Lens $displayId"
        val focalLengths = (source.sizesCharacteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?: ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS))
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString("/") { length -> "${"%.1f".format(length)}mm" }
        return if (focalLengths == null) "$facingLabel $physicalLabel" else "$facingLabel $physicalLabel ($focalLengths)"
    }

    private fun getZoomRatioRangeSafe(ch: CameraCharacteristics?): android.util.Range<Float>? {
        if (ch == null) return null
        // The fallback CameraCharacteristics.Key constructor needs API 29; zoom ratio itself
        // only exists from API 30, so older devices have no range to report.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            @Suppress("UNCHECKED_CAST")
            val key = try {
                CameraCharacteristics::class.java.getField("CONTROL_ZOOM_RATIO_RANGE").get(null) as? CameraCharacteristics.Key<android.util.Range<Float>>
            } catch (e: NoSuchFieldException) {
                try {
                    @Suppress("UNCHECKED_CAST")
                    CameraCharacteristics.Key("android.control.zoomRatioRange", android.util.Range::class.java) as? CameraCharacteristics.Key<android.util.Range<Float>>
                } catch (_: Exception) {
                    null
                }
            }
            key?.let { ch.get(it) }
        } catch (e: Exception) {
            null
        }
    }

    private fun getBatteryPercent(): Int = DeviceStatus.batteryPercent(context)

    private fun getCharging(): Boolean = DeviceStatus.isCharging(context)

    private fun getTemperatureC(): Double? = DeviceStatus.temperatureC(context)

    private fun getWifiStrength(): Int = DeviceStatus.wifiStrength(context)


    private fun cleanupExpiredConnections() {
        val now = System.currentTimeMillis()
        val toRemove = clients.filter { client ->
            val maxDuration = if (client.isAuthenticated) MAX_AUTHENTICATED_CONNECTION_DURATION_MS else MAX_CONNECTION_DURATION_MS
            now - client.connectedAt > maxDuration
        }

        toRemove.forEach { client ->
            val authStatus = if (client.isAuthenticated) "authenticated" else "unauthenticated"
            onLog("Removing expired $authStatus connection from ${client.socket.inetAddress.hostAddress}")
            removeClient(client)
        }
    }
}
