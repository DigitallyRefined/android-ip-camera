package com.github.digitallyrefined.androidipcamera.activities

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.util.Log
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.github.digitallyrefined.androidipcamera.AppRunState
import com.github.digitallyrefined.androidipcamera.R
import com.github.digitallyrefined.androidipcamera.RelaunchReceiver
import com.github.digitallyrefined.androidipcamera.StreamingService
import com.github.digitallyrefined.androidipcamera.databinding.ActivityMainBinding
import com.github.digitallyrefined.androidipcamera.helpers.AutoNightMode
import com.github.digitallyrefined.androidipcamera.helpers.BatteryOptimization
import com.github.digitallyrefined.androidipcamera.helpers.ListenInterface
import com.github.digitallyrefined.androidipcamera.helpers.LocaleFallback
import com.github.digitallyrefined.androidipcamera.helpers.OnvifConfig
import com.github.digitallyrefined.androidipcamera.helpers.RtspServer
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelConfig
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelController
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleFallback.wrap(newBase))
    }

    private lateinit var viewBinding: ActivityMainBinding
    private var streamingService: StreamingService? = null
    private var isBound = false
    private var hasRequestedPermissions = false
    private var batteryOptimizationChecked = false
    private var locationPermissionRequested = false
    private var pendingLocationPermissionRequest = false
    private var userHiddenPreview = false
    /** True only while the activity is resumed, so a client callback cannot reattach the preview while backgrounded. */
    private var activityResumed = false
    private lateinit var noClientMessage: TextView
    private lateinit var openTunnelText: TextView
    private var openTunnelPollJob: Job? = null
    private lateinit var backGestureCallback: OnBackPressedCallback
    private lateinit var sponsorButton: ImageButton
    private lateinit var focusLockButton: ImageButton
    private var isFullscreen = false
    private var hideZoomIndicatorJob: Job? = null
    private var pinchZoomRatio = 1.0f
    private var pinchMinZoom = 1.0f
    private var pinchMaxZoom = 1.0f
    private var lastAppliedZoom = Float.NaN

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            val binder = service as StreamingService.LocalBinder
            streamingService = binder.getService()
            isBound = true

            // Connect UI listeners
            streamingService?.onClientConnected = {
                runOnUiThread {
                    showNoClientMessage(false)
                }
            }
            streamingService?.onClientDisconnected = {
                runOnUiThread {
                    val hasClients = streamingService?.hasActiveClients() == true
                    showNoClientMessage(!hasClients)
                }
            }
            streamingService?.onLog = { message ->
                Log.i(TAG, "Service: $message")
            }

            // The service may have been restarted in the background (where Android does not
            // allow camera/microphone foreground service types). The activity is now in the
            // foreground, so retry the types before starting the server and camera.
            streamingService?.ensureForegroundTypes(force = true)

            // Initialize Server
            streamingService?.startStreamingServer()

            // Check current status
            val hasClients = streamingService?.hasActiveClients() == true

            // Set Preview if needed
            if (!userHiddenPreview) {
                if (hasClients) {
                    streamingService?.setPreviewSurface(null)
                } else {
                    streamingService?.setPreviewSurface(viewBinding.viewFinder.surfaceProvider)
                }
            }

            showNoClientMessage(!hasClients)
            updateFocusLockButton()
            updateOpenTunnelText()
            if (!maybePromptFullScreenIntentPermission()) {
                maybePromptBatteryOptimization()
            }
        }

        override fun onServiceDisconnected(arg0: ComponentName) {
            clearServiceCallbacks()
            isBound = false
            streamingService = null
            updateFocusLockButton()
        }
    }

    private val cameraRestartReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.github.digitallyrefined.androidipcamera.RESTART_CAMERA") {
                if (allPermissionsGranted() && isBound) {
                    // Trigger camera restart in service by re-setting preview or calling explicit method
                    // For now, re-setting preview triggers restart in service if camera was running
                    if (!userHiddenPreview) {
                        val hasClients = streamingService?.hasActiveClients() == true
                        if (hasClients) {
                            streamingService?.setPreviewSurface(null)
                        } else {
                            streamingService?.setPreviewSurface(viewBinding.viewFinder.surfaceProvider)
                        }
                    }
                }
            }
        }
    }

    private val closeAppReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.github.digitallyrefined.androidipcamera.CLOSE_APP") {
                finishAndRemoveTask()
            }
        }
    }

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Black window background so the system bar inset padding and the preview
        // surface never flash the light theme colour behind them.
        window.setBackgroundDrawableResource(android.R.color.black)

        // Initialize view binding first
        viewBinding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(viewBinding.root)
        noClientMessage = findViewById(R.id.noClientMessage)
        openTunnelText = findViewById(R.id.openTunnelText)

        backGestureCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                hideShowPreview()
            }
        }
        onBackPressedDispatcher.addCallback(this, backGestureCallback)

        // Draw behind the system bars and apply the bar insets as padding ourselves. This
        // keeps the buttons clear of the status bar on start (and on Android 15+, where
        // edge-to-edge is enforced) while still allowing true fullscreen in black screen mode.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applySystemBarInsets()

        supportActionBar?.hide()

        // Start with the system bars visible; fullscreen is only entered for the black
        // screen (hidden preview) mode.
        setFullscreen(false)

        applyRelaunchWindow(intent)
        RelaunchReceiver.cancelRelaunchNotification(this)

        if (!allPermissionsGranted() && !hasRequestedPermissions) {
            hasRequestedPermissions = true
            val toRequest = (REQUIRED_PERMISSIONS + OPTIONAL_PERMISSIONS).distinct().toTypedArray()
            ActivityCompat.requestPermissions(this, toRequest, REQUEST_CODE_PERMISSIONS)
        } else if (allPermissionsGranted()) {
            startService()
        } else {
            finish()
        }

        // Opening the app from the GPS notification asks for location directly. A normal launch
        // only asks when GPS night mode is already selected, so location is never requested just
        // because the app started.
        if (intent?.getBooleanExtra(EXTRA_REQUEST_LOCATION_PERMISSION, false) == true) {
            requestLocationPermissionIfNeeded(force = true)
        }

        ContextCompat.registerReceiver(this, cameraRestartReceiver, IntentFilter("com.github.digitallyrefined.androidipcamera.RESTART_CAMERA"), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(this, closeAppReceiver, IntentFilter("com.github.digitallyrefined.androidipcamera.CLOSE_APP"), ContextCompat.RECEIVER_NOT_EXPORTED)

        showNoClientMessage(true)
        updateIpAddressText()

        sponsorButton = findViewById(R.id.sponsorButton)
        sponsorButton.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, SPONSOR_URL.toUri()))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(applicationContext, getString(R.string.no_web_browser_found), Toast.LENGTH_SHORT).show()
            }
        }
        updateSponsorButtonVisibility()

        focusLockButton = findViewById(R.id.focusLockButton)
        focusLockButton.setOnClickListener { toggleFocusLock() }
        updateFocusLockButton()

        findViewById<ImageButton>(R.id.switchCameraButton).setOnClickListener { anchor ->
            showCameraPickerMenu(anchor)
        }

        findViewById<ImageButton>(R.id.settingsButton).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        findViewById<ImageButton>(R.id.hidePreviewButton).setOnClickListener {
            hideShowPreview()
        }

        findViewById<ImageButton>(R.id.helpButton).setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, "https://ip-cam.pages.dev".toUri()))
        }

        findViewById<ImageButton>(R.id.exitButton).setOnClickListener {
            exitApp()
        }

        setupPreviewPinchToZoom()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPreviewPinchToZoom() {
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (userHiddenPreview) return false
                    val service = streamingService ?: return false
                    if (service.hasActiveClients()) return false
                    val (current, min, max) = service.getZoomState()
                    if (max <= min) return false
                    pinchZoomRatio = current
                    pinchMinZoom = min
                    pinchMaxZoom = max
                    lastAppliedZoom = current
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (userHiddenPreview) return false
                    val service = streamingService ?: return false
                    pinchZoomRatio = (pinchZoomRatio * detector.scaleFactor)
                        .coerceIn(pinchMinZoom, pinchMaxZoom)
                    if (kotlin.math.abs(pinchZoomRatio - lastAppliedZoom) >= 0.02f) {
                        lastAppliedZoom = service.setZoomFromPreview(pinchZoomRatio, persist = false)
                        showZoomIndicator(lastAppliedZoom)
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    if (userHiddenPreview) return
                    val service = streamingService ?: return
                    lastAppliedZoom = service.setZoomFromPreview(pinchZoomRatio, persist = true)
                    showZoomIndicator(lastAppliedZoom)
                }
            }
        )

        viewBinding.viewFinder.setOnTouchListener { _, event ->
            if (!userHiddenPreview) {
                scaleDetector.onTouchEvent(event)
            }
            true
        }
    }

    private fun showCameraPickerMenu(anchor: View) {
        val service = streamingService ?: return
        if (service.hasActiveClients()) return
        val (options, activeId) = service.getCameraOptions()
        if (options.isEmpty()) {
            service.switchCamera()
            return
        }
        val menu = androidx.appcompat.widget.PopupMenu(this, anchor)
        val activePhysical = activeId.substringAfter(':', activeId)
        options.forEachIndexed { index, (id, label) ->
            val isCurrent = id == activeId || id.substringAfter(':', id) == activePhysical
            val title = if (isCurrent) "✓ $label" else label
            menu.menu.add(0, index, index, title)
        }
        menu.setOnMenuItemClickListener { item ->
            val selected = options.getOrNull(item.itemId) ?: return@setOnMenuItemClickListener false
            service.selectCameraById(selected.first)
            updateFocusLockButton()
            true
        }
        menu.show()
    }

    private fun showZoomIndicator(zoom: Float) {
        val indicator = viewBinding.zoomIndicator
        indicator.text = String.format(java.util.Locale.US, "%.1fx", zoom)
        indicator.visibility = View.VISIBLE
        hideZoomIndicatorJob?.cancel()
        hideZoomIndicatorJob = lifecycleScope.launch {
            delay(1200)
            indicator.visibility = View.GONE
        }
    }

    private fun startService() {
        val intent = Intent(this, StreamingService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    /**
     * One-time rationale for the full-screen-notification grant. After a
     * background update the service restarts in connectedDevice mode and
     * Android only restores camera access once this activity is visible;
     * without the grant the relaunch notification can only ask the user to
     * tap it. The grant remains available under Settings > Startup.
     *
     * Some installers reset the grant on update, so also prompt when the
     * user had to open the app from the post-update notification.
     */
    private fun maybePromptFullScreenIntentPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            !allPermissionsGranted() || isFinishing || isDestroyed ||
            RelaunchReceiver.canUseFullScreenIntent(this)
        ) {
            return false
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val openedAfterUpdate = intent.getBooleanExtra(
            RelaunchReceiver.EXTRA_RELAUNCH_AFTER_UPDATE, false
        )
        if (!openedAfterUpdate &&
            prefs.getBoolean(PREF_ASKED_FULL_SCREEN_INTENT, false)
        ) {
            return false
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.settings_full_screen_permission_title)
            .setMessage(R.string.settings_full_screen_permission_message)
            .setPositiveButton(R.string.settings_full_screen_permission_allow) { _, _ ->
                try {
                    startActivity(RelaunchReceiver.fullScreenIntentPermissionIntent(this))
                } catch (e: Exception) {
                    Log.w(TAG, "Could not open full-screen notification settings", e)
                }
            }
            .setNegativeButton(R.string.settings_cancel, null)
            .create()
        return try {
            dialog.show()
            prefs.edit { putBoolean(PREF_ASKED_FULL_SCREEN_INTENT, true) }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not show full-screen notification rationale", e)
            false
        }
    }

    /**
     * Android can kill the long-running background service after several days of inactivity even
     * while charging unless the app is exempt from battery optimization. Prompt once per launch
     * until the user either disables it or chooses "Don't ask me again".
     */
    private fun maybePromptBatteryOptimization() {
        if (batteryOptimizationChecked || !allPermissionsGranted() || isFinishing || isDestroyed) {
            return
        }
        batteryOptimizationChecked = true
        if (!BatteryOptimization.shouldPrompt(this)) {
            return
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.battery_optimization_title)
            .setMessage(R.string.battery_optimization_message)
            .setPositiveButton(R.string.battery_optimization_disable) { _, _ ->
                openBatteryOptimizationSettings()
            }
            .setNegativeButton(R.string.battery_optimization_dont_ask_again) { _, _ ->
                BatteryOptimization.markDontAskAgain(this)
            }
            .create()
        try {
            dialog.show()
        } catch (e: Exception) {
            Log.w(TAG, "Could not show battery optimization prompt", e)
        }
    }

    private fun openBatteryOptimizationSettings() {
        val intents = listOf(
            BatteryOptimization.appBatteryUsageIntent(this),
            BatteryOptimization.appDetailsIntent(this),
            BatteryOptimization.settingsIntent(),
        )
        for ((index, intent) in intents.withIndex()) {
            try {
                startActivity(intent)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Could not open battery settings fallback ${index + 1}", e)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyRelaunchWindow(intent)
        RelaunchReceiver.cancelRelaunchNotification(this)
        if (intent.getBooleanExtra(EXTRA_REQUEST_LOCATION_PERMISSION, false)) {
            requestLocationPermissionIfNeeded(force = true)
        }
    }

    /**
     * The post-update full-screen intent must be allowed to show over the
     * keyguard and wake the screen; a normal launcher/notification launch
     * must not. [RelaunchReceiver] sets the extra only on its own intents.
     */
    private fun applyRelaunchWindow(intent: Intent?) {
        if (intent?.getBooleanExtra(RelaunchReceiver.EXTRA_RELAUNCH_AFTER_UPDATE, false) != true) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        RelaunchReceiver.cancelRelaunchNotification(this)
        streamingService?.ensureForegroundTypes(force = true)
        if (!maybePromptFullScreenIntentPermission()) {
            maybePromptBatteryOptimization()
        }
        if (pendingLocationPermissionRequest) {
            requestLocationPermissionIfNeeded(force = true)
        } else {
            requestLocationPermissionIfNeeded()
        }
        if (isBound && !userHiddenPreview) {
            val hasClients = streamingService?.hasActiveClients() == true
            if (hasClients) {
                streamingService?.setPreviewSurface(null)
            } else {
                streamingService?.setPreviewSurface(viewBinding.viewFinder.surfaceProvider)
            }
        }
        // Refresh the IP address text in case the port was changed in settings
        updateIpAddressText()
        updateFocusLockButton()
        updateOpenTunnelText()
        startOpenTunnelPolling()
        checkNotificationChannelEnabled()
        // Re-apply the bar visibility: a returning activity or dialog may have restored them.
        setFullscreen(userHiddenPreview)
        updateSponsorButtonVisibility()
    }

    /** The sponsor button is opt-out through the "Hide Sponsor" settings checkbox. */
    private fun updateSponsorButtonVisibility() {
        val hidden = PreferenceManager.getDefaultSharedPreferences(this)
            .getBoolean(PREF_HIDE_SPONSOR, false)
        sponsorButton.visibility =
            if (hidden || userHiddenPreview) View.GONE else View.VISIBLE
    }

    /**
     * Pads the root layout by the system bar insets while they are visible. In fullscreen
     * mode the padding is removed so the camera preview and black screen fill the display.
     */
    private fun applySystemBarInsets() {
        val root = viewBinding.root
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            if (isFullscreen) {
                view.setPadding(0, 0, 0, 0)
            } else {
                // Include the cutout so the buttons clear a notch in landscape too.
                val bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            }
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    /**
     * Shows or hides the status and navigation bars. Hiding uses the transient-by-swipe
     * behaviour so a user can still reveal the system bars if they need them.
     */
    private fun setFullscreen(enabled: Boolean) {
        isFullscreen = enabled
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        // White icons on the app's black background regardless of the system theme.
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        if (enabled) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        ViewCompat.requestApplyInsets(viewBinding.root)
    }

    private fun updateIpAddressText() {
        val ipAddressText = findViewById<TextView>(R.id.ipAddressText)
        val ipAddress = getLocalIpAddress()
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val tlsEnabled = prefs.getBoolean("tls_enabled", true)
        val protocol = if (tlsEnabled) "https" else "http"
        val rtspProtocol = if (tlsEnabled) "rtsps" else "rtsp"
        val port = prefs.getString("server_port", "4444")?.toIntOrNull() ?: 4444
        val rtspPort = prefs.getString(RtspServer.PREF_PORT, null)?.toIntOrNull() ?: RtspServer.DEFAULT_PORT
        val rtspEnabled = prefs.getBoolean(RtspServer.PREF_ENABLED, false)
        val onvifEnabled = OnvifConfig.isEnabled(this)
        val onvifPort = prefs.getString("onvif_port", null)?.toIntOrNull() ?: 8000
        val streamUrl = "$protocol://$ipAddress:$port"
        val rtspUrl = if (rtspEnabled) "$rtspProtocol://$ipAddress:$rtspPort${RtspServer.PATH}" else null
        val rtspSubUrl = if (rtspEnabled) "$rtspProtocol://$ipAddress:$rtspPort${RtspServer.SUB_PATH}" else null
        val onvifUrl = if (onvifEnabled) "$protocol://$ipAddress:$onvifPort" else null
        val urls = buildString {
            if (rtspUrl != null) {
                append("\n$rtspUrl (& ${RtspServer.SUB_PATH})")
            }
            if (onvifUrl != null) {
                append("\nONVIF $onvifUrl")
            }
        }
        val displayText = getString(R.string.stream_urls, protocol, ipAddress, port, urls)
        val spannable = SpannableStringBuilder(displayText)
        val linkColor = ipAddressText.currentTextColor
        var searchFrom = 0
        fun addShareLink(visibleText: String, url: String) {
            val start = spannable.indexOf(visibleText, searchFrom)
            if (start < 0) return
            spannable.setSpan(
                ShareUrlSpan(url, linkColor),
                start,
                start + visibleText.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            searchFrom = start + visibleText.length
        }
        addShareLink(streamUrl, streamUrl)
        if (rtspUrl != null && rtspSubUrl != null) {
            addShareLink(rtspUrl, rtspUrl)
            addShareLink(RtspServer.SUB_PATH, rtspSubUrl)
        }
        if (onvifUrl != null) {
            addShareLink(onvifUrl, onvifUrl)
        }
        ipAddressText.text = spannable
        ipAddressText.movementMethod = LinkMovementMethod.getInstance()
    }

    private inner class ShareUrlSpan(
        private val url: String,
        private val linkColor: Int,
        private val chooserTitleRes: Int = R.string.share_url,
    ) : ClickableSpan() {
        override fun onClick(widget: View) {
            shareUrl(url, chooserTitleRes)
        }

        override fun updateDrawState(ds: TextPaint) {
            ds.color = linkColor
            ds.isUnderlineText = false
        }
    }

    private inner class TapSpan(
        private val linkColor: Int,
        private val action: () -> Unit,
    ) : ClickableSpan() {
        override fun onClick(widget: View) {
            action()
        }

        override fun updateDrawState(ds: TextPaint) {
            ds.color = linkColor
            ds.isUnderlineText = false
        }
    }

    private fun TextView.setLinkText(text: CharSequence, span: ClickableSpan) {
        val spannable = SpannableStringBuilder(text)
        spannable.setSpan(span, 0, spannable.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        this.text = spannable
        movementMethod = LinkMovementMethod.getInstance()
    }

    private fun shareUrl(url: String, chooserTitleRes: Int = R.string.share_url) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
        }
        try {
            startActivity(Intent.createChooser(send, getString(chooserTitleRes)))
        } catch (e: Exception) {
            Toast.makeText(applicationContext, getString(R.string.could_not_share_url, url), Toast.LENGTH_SHORT).show()
        }
    }

    private fun startOpenTunnelPolling() {
        openTunnelPollJob?.cancel()
        openTunnelPollJob = lifecycleScope.launch {
            while (isActive) {
                updateOpenTunnelText()
                delay(1_000)
            }
        }
    }

    /**
     * The OpenTunnel line under the local URLs:
     *  - no identity yet: the setup hint, replaced by live progress after the first tap
     *  - registered and connected: the public HTTPS URL, tap to share
     *  - registered and connecting/reconnecting/failed: one line of status
     */
    private fun updateOpenTunnelText() {
        if (!::openTunnelText.isInitialized) return
        if (!OpenTunnelConfig.isEnabled(this)) {
            openTunnelText.visibility = View.GONE
            openTunnelText.setOnClickListener(null)
            openTunnelText.isClickable = false
            openTunnelText.movementMethod = null
            return
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val tapped = prefs.getBoolean(OpenTunnelConfig.PREF_TAPPED, false)
        val status = if (isBound) {
            streamingService?.openTunnelStatus() ?: OpenTunnelController.status(this)
        } else {
            OpenTunnelController.status(this)
        }

        val text: String?
        var openUrl: String? = null
        var connect = false
        var setup = false
        when {
            status.connected && !status.url.isNullOrBlank() -> {
                text = status.url
                openUrl = status.url
            }
            status.registered && (status.busy || status.state == OpenTunnelStatus.STATE_STOPPED) -> {
                text = status.progressText()
                connect = !status.busy
            }
            !status.registered && tapped -> {
                text = status.progressText()
                // A failed or interrupted registration can be retried by tapping.
                setup = !status.busy
            }
            !status.registered -> {
                text = getString(R.string.open_tunnel_setup_hint)
                setup = true
            }
            else -> {
                // Registered but idle: nothing useful to show until it is connected.
                text = null
            }
        }

        if (text.isNullOrBlank()) {
            openTunnelText.visibility = View.GONE
            openTunnelText.setOnClickListener(null)
            openTunnelText.isClickable = false
            openTunnelText.movementMethod = null
            return
        }

        openTunnelText.visibility = if (userHiddenPreview) View.GONE else View.VISIBLE
        openTunnelText.setOnClickListener(null)
        openTunnelText.isClickable = false
        val linkColor = openTunnelText.currentTextColor
        when {
            openUrl != null -> openTunnelText.setLinkText(
                openUrl,
                ShareUrlSpan(openUrl, linkColor, R.string.share_tunnel_url)
            )
            connect || setup -> openTunnelText.setLinkText(
                text,
                TapSpan(linkColor) { onOpenTunnelTapped() }
            )
            else -> {
                openTunnelText.movementMethod = null
                openTunnelText.text = text
            }
        }
    }

    private fun onOpenTunnelTapped() {
        if (!OpenTunnelConfig.isEnabled(this)) return
        val problem = OpenTunnelConfig.credentialsProblem(this)
        if (problem != null) {
            Toast.makeText(applicationContext, problem, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        if (!OpenTunnelController.isAvailable) {
            Toast.makeText(
                applicationContext,
                OpenTunnelController.unavailableReason ?: getString(R.string.open_tunnel_unavailable),
                Toast.LENGTH_LONG
            ).show()
            return
        }

        PreferenceManager.getDefaultSharedPreferences(this).edit {
            putBoolean(OpenTunnelConfig.PREF_TAPPED, true)
        }

        val status = if (isBound) {
            streamingService?.openTunnelStatus() ?: OpenTunnelController.status(this)
        } else {
            OpenTunnelController.status(this)
        }
        val action = if (status.registered) {
            StreamingService.ACTION_OPEN_TUNNEL_CONNECT
        } else {
            StreamingService.ACTION_OPEN_TUNNEL_REGISTER
        }
        if (isBound && streamingService != null) {
            if (status.registered) streamingService?.connectOpenTunnel()
            else streamingService?.registerOpenTunnel()
        } else {
            startService(Intent(this, StreamingService::class.java).setAction(action))
        }
        updateOpenTunnelText()
    }

    private fun checkNotificationChannelEnabled() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            val channel = manager.getNotificationChannel("streaming_service_channel")
            if (channel != null && channel.importance == android.app.NotificationManager.IMPORTANCE_NONE) {
                Toast.makeText(applicationContext, getString(R.string.notification_permission_required), Toast.LENGTH_LONG).show()
                exitApp()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        activityResumed = false
        openTunnelPollJob?.cancel()
        openTunnelPollJob = null
        if (isBound) {
            streamingService?.setPreviewSurface(null)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        openTunnelPollJob?.cancel()
        openTunnelPollJob = null
        if (isBound) {
            // The service outlives this activity (it keeps streaming in the foreground), so
            // drop the UI callbacks it holds. They capture this activity and, without this,
            // would keep its whole view hierarchy alive until the service stops.
            clearServiceCallbacks()
            unbindService(connection)
            isBound = false
        }
        streamingService = null
        unregisterReceiver(cameraRestartReceiver)
        unregisterReceiver(closeAppReceiver)
    }

    /** Detach the callbacks set in onServiceConnected so the service cannot retain this activity. */
    private fun clearServiceCallbacks() {
        streamingService?.onClientConnected = null
        streamingService?.onClientDisconnected = null
        streamingService?.onLog = null
    }

    public fun exitApp() {
        // An external update must not reopen the app after the user explicitly exits.
        AppRunState.markStopped(this)
        val stopIntent = Intent(this, StreamingService::class.java).apply {
            action = StreamingService.ACTION_STOP_SERVICE
        }
        startService(stopIntent)

        clearServiceCallbacks()
        try {
            unbindService(connection)
        } catch (e: IllegalArgumentException) {
            // Ignore if not bound
        }
        isBound = false
        streamingService = null
        val intent = Intent(this, StreamingService::class.java)
        stopService(intent)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            if (allPermissionsGranted()) {
                if (!hasAudioPermission()) {
                    Toast.makeText(applicationContext, getString(R.string.microphone_permission_denied), Toast.LENGTH_LONG).show()
                }
                startService()
                if (pendingLocationPermissionRequest) {
                    requestLocationPermissionIfNeeded(force = true)
                } else {
                    requestLocationPermissionIfNeeded()
                }
            } else {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(R.string.permissions_required_title)
                    .setMessage(R.string.permissions_required_message)
                    .setPositiveButton(R.string.settings) { _, _ ->
                        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = android.net.Uri.fromParts("package", packageName, null)
                        }
                        startActivity(intent)
                    }
                    .setOnCancelListener {
                        exitApp()
                    }
                    .show()
            }
        } else if (requestCode == REQUEST_CODE_LOCATION_PERMISSION) {
            if (!hasLocationPermission()) {
                Toast.makeText(applicationContext, getString(R.string.location_permission_denied), Toast.LENGTH_LONG).show()
            } else {
                // GPS night mode can now use the foreground location service type and resolve a fix
                // immediately instead of waiting for the next polling tick.
                streamingService?.ensureForegroundTypes(force = true)
                streamingService?.recheckAutoNightMode()
            }
        }

        checkNotificationChannelEnabled()
    }

    /**
     * Asks for location only when a GPS night mode is selected, or when [force] is set by the
     * notification posted for that mode. The initial launch request deliberately excludes location
     * so apps that only use manual or non-GPS automation are never asked for it.
     */
    private fun requestLocationPermissionIfNeeded(force: Boolean = false) {
        if (hasLocationPermission()) {
            StreamingService.cancelLocationPermissionNotification(this)
            return
        }
        if (!force) {
            if (!AutoNightMode.modeIncludesGps(AutoNightMode.mode(this))) return
            if (locationPermissionRequested) return
        }
        if (!allPermissionsGranted()) {
            // The required camera/notification request is still in flight; retry after it succeeds.
            pendingLocationPermissionRequest = true
            return
        }
        locationPermissionRequested = true
        pendingLocationPermissionRequest = false
        ActivityCompat.requestPermissions(this, LOCATION_PERMISSIONS, REQUEST_CODE_LOCATION_PERMISSION)
    }

    private fun getLocalIpAddress(): String {
        ListenInterface.specificIpv4(this)?.let { return it }
        try {
            NetworkInterface.getNetworkInterfaces().toList().forEach { networkInterface ->
                networkInterface.inetAddresses.toList().forEach { address ->
                    if (!address.isLoopbackAddress && address is Inet4Address) {
                        return address.hostAddress ?: "unknown"
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return "unknown"
    }

    /** Toggle the current camera's focus lock from the on-phone preview. */
    private fun toggleFocusLock() {
        val service = streamingService ?: return
        val next = !service.isFocusLocked()
        service.setFocusLock(next)
        updateFocusLockButton()
        Toast.makeText(
            applicationContext,
            getString(if (next) R.string.focus_locked else R.string.focus_unlocked),
            Toast.LENGTH_SHORT,
        ).show()
    }

    /** Show whether the current camera's focus is locked, matching the web UI's checkbox. */
    private fun updateFocusLockButton() {
        if (!::focusLockButton.isInitialized) return
        val locked = streamingService?.isFocusLocked() == true
        focusLockButton.setImageResource(
            if (locked) R.drawable.ic_focus_lock else R.drawable.ic_focus_unlock
        )
    }

    private fun hideShowPreview() {
        val viewFinder = viewBinding.viewFinder
        val rootView = viewBinding.root
        val ipAddressText = findViewById<TextView>(R.id.ipAddressText)
        val urlBar = findViewById<View>(R.id.urlBar)
        val switchCameraButton = findViewById<ImageButton>(R.id.switchCameraButton)
        val settingsButton = findViewById<ImageButton>(R.id.settingsButton)
        val hidePreviewButton = findViewById<ImageButton>(R.id.hidePreviewButton)
        val helpButton = findViewById<ImageButton>(R.id.helpButton)
        val exitButton = findViewById<ImageButton>(R.id.exitButton)

        if (!userHiddenPreview) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            setFullscreen(true)

            viewFinder.visibility = View.INVISIBLE
            ipAddressText.visibility = View.GONE
            urlBar.visibility = View.GONE
            sponsorButton.visibility = View.GONE
            switchCameraButton.visibility = View.GONE
            settingsButton.visibility = View.GONE
            noClientMessage.visibility = View.GONE
            focusLockButton.visibility = View.GONE
            hidePreviewButton.visibility = View.GONE
            helpButton.visibility = View.GONE
            exitButton.visibility = View.GONE
            rootView.setBackgroundColor(android.graphics.Color.BLACK)
            userHiddenPreview = true
            backGestureCallback.isEnabled = true

            if (isBound) {
                streamingService?.setPreviewSurface(null)
            }

            runOnUiThread {
                Toast.makeText(applicationContext, getString(R.string.black_screen_hint), Toast.LENGTH_SHORT).show()
            }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            setFullscreen(false)

            ipAddressText.visibility = View.VISIBLE
            urlBar.visibility = View.VISIBLE
            settingsButton.visibility = View.VISIBLE
            hidePreviewButton.visibility = View.VISIBLE
            helpButton.visibility = View.VISIBLE
            exitButton.visibility = View.VISIBLE
            updateOpenTunnelText()

            val hasClients = streamingService?.hasActiveClients() == true

            switchCameraButton.visibility = if (hasClients) View.GONE else View.VISIBLE
            focusLockButton.visibility = if (hasClients) View.GONE else View.VISIBLE
            viewFinder.visibility = if (hasClients) View.INVISIBLE else View.VISIBLE
            noClientMessage.visibility = if (hasClients) View.VISIBLE else View.GONE
            noClientMessage.text = if (hasClients) getString(R.string.streaming_active) else ""
            noClientMessage.compoundDrawablePadding = (8 * resources.displayMetrics.density).toInt()
            noClientMessage.setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (hasClients) R.drawable.ic_streaming_dot else 0, 0, 0, 0
            )
            rootView.setBackgroundColor(if (hasClients) android.graphics.Color.BLACK else android.graphics.Color.TRANSPARENT)

            userHiddenPreview = false
            backGestureCallback.isEnabled = false
            updateSponsorButtonVisibility()

            if (isBound) {
                if (hasClients) {
                    streamingService?.setPreviewSurface(null)
                } else {
                    streamingService?.setPreviewSurface(viewBinding.viewFinder.surfaceProvider)
                }
            }
        }
    }

    private fun showNoClientMessage(show: Boolean) {
        val rootView = viewBinding.root
        val switchCameraButton = findViewById<ImageButton>(R.id.switchCameraButton)
        val focusLockButton = findViewById<ImageButton>(R.id.focusLockButton)
        if (show) {
            noClientMessage.visibility = View.GONE
            if (!userHiddenPreview) {
                switchCameraButton.visibility = View.VISIBLE
                focusLockButton.visibility = View.VISIBLE
                viewBinding.viewFinder.visibility = View.VISIBLE
                rootView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            }
            // Do not reattach the camera while the activity is paused (screen off / app in the
            // background) or the user chose the black-screen preview. Otherwise the last viewer
            // leaving would wake an On demand camera again, defeating its idle release.
            if (isBound && activityResumed && !userHiddenPreview) {
                streamingService?.setPreviewSurface(viewBinding.viewFinder.surfaceProvider)
            }
        } else {
            switchCameraButton.visibility = View.GONE
            // Like lens selection, locking focus only applies to the idle phone preview.
            focusLockButton.visibility = View.GONE
            noClientMessage.text = getString(R.string.streaming_active)
            noClientMessage.compoundDrawablePadding = (8 * resources.displayMetrics.density).toInt()
            noClientMessage.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_streaming_dot, 0, 0, 0)
            noClientMessage.visibility = if (!userHiddenPreview) View.VISIBLE else View.GONE
            viewBinding.viewFinder.visibility = View.INVISIBLE
            rootView.setBackgroundColor(android.graphics.Color.BLACK)
        }
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
    }
    private fun hasAudioPermission() =
        ContextCompat.checkSelfPermission(baseContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(baseContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(baseContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "MainActivity"
        private const val REQUEST_CODE_PERMISSIONS = 10
        private const val REQUEST_CODE_LOCATION_PERMISSION = 11
        /** Intent extra used by the GPS permission notification to open the permission dialog. */
        const val EXTRA_REQUEST_LOCATION_PERMISSION =
            "com.github.digitallyrefined.androidipcamera.REQUEST_LOCATION_PERMISSION"
        private const val PREF_HIDE_SPONSOR = "hide_sponsor"
        private const val PREF_ASKED_FULL_SCREEN_INTENT = "asked_full_screen_intent"
        private const val SPONSOR_URL = "https://github.com/sponsors/DigitallyRefined"
        private val REQUIRED_PERMISSIONS = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.POST_NOTIFICATIONS
            )
            // WRITE_EXTERNAL_STORAGE is required on API 24-28 for the legacy
            // local MP4 recording path (scoped storage / MediaStore used on 29+).
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.READ_EXTERNAL_STORAGE
            )
            else -> arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
        }
        private val OPTIONAL_PERMISSIONS = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.NEARBY_WIFI_DEVICES
            )
        } else {
            arrayOf(
                Manifest.permission.RECORD_AUDIO
            )
        }
        /** Location is requested on demand, only after a GPS night mode is selected. */
        private val LOCATION_PERMISSIONS = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
    }
}
