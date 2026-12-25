package com.github.digitallyrefined.androidipcamera.activities

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import com.github.digitallyrefined.androidipcamera.R
import com.github.digitallyrefined.androidipcamera.RelaunchReceiver
import com.github.digitallyrefined.androidipcamera.StreamingService
import com.github.digitallyrefined.androidipcamera.helpers.BatteryOptimization
import com.github.digitallyrefined.androidipcamera.helpers.InputValidator
import com.github.digitallyrefined.androidipcamera.helpers.KeepAwake
import com.github.digitallyrefined.androidipcamera.helpers.ListenInterface
import com.github.digitallyrefined.androidipcamera.helpers.LocaleFallback
import com.github.digitallyrefined.androidipcamera.helpers.MotionMonitor
import com.github.digitallyrefined.androidipcamera.helpers.OnvifConfig
import com.github.digitallyrefined.androidipcamera.helpers.RecordingsHelper
import com.github.digitallyrefined.androidipcamera.helpers.RtspServer
import com.github.digitallyrefined.androidipcamera.helpers.SecureStorage
import com.github.digitallyrefined.androidipcamera.helpers.TlsHelper
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelConfig
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelController
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelMigration
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

class SettingsActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleFallback.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OpenTunnelMigration.preserveRootRouteForExistingTunnels(this)
        supportActionBar?.elevation = 0f
        val isNight = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        supportFragmentManager
            .beginTransaction()
            .replace(android.R.id.content, SettingsFragment())
            .commit()

        // AppCompat extends the action bar behind the status bar on Android 15+, but
        // leaves the content edge to edge and dispatches the window insets to it.
        // Consume them so the preference list starts below the action bar and above
        // the navigation bar.
        val content = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                systemBars.left,
                systemBars.top,
                systemBars.right,
                systemBars.bottom
            )
            insets
        }
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        private var openTunnelPollJob: Job? = null

        private val pickCertificateFile = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                handleCertificateResult(result.data)
            }
        }

        private val pickRecordingFolder = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                handleRecordingFolderResult(result.data)
            }
        }

        companion object {
            private const val PREF_ONVIF_NAME = "onvif_name"
            private const val PREF_ONVIF_PORT = "onvif_port"
            // Common ports blocked by Chromium/Firefox/Safari (WHATWG Fetch bad port list).
            private val BROWSER_BLOCKED_PORTS = setOf(
                1, 7, 9, 11, 13, 15, 17, 19, 20, 21, 22, 23, 25, 37, 42, 43, 53, 69, 77, 79, 87,
                95, 101, 102, 103, 104, 109, 110, 111, 113, 115, 117, 119, 123, 135, 137, 139,
                143, 161, 179, 389, 427, 465, 512, 513, 514, 515, 526, 530, 531, 532, 540, 548,
                554, 556, 563, 587, 601, 636, 989, 990, 993, 995, 1719, 1720, 1723, 2049, 3659,
                4045, 5060, 5061, 6000, 6566, 6665, 6666, 6667, 6668, 6669, 6697, 10080
            )
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            setDivider(null)
            setDividerHeight(0)
            listView?.apply {
                clipToPadding = false
                val density = resources.displayMetrics.density
                val bottomPad = (24 * density).toInt()
                setPadding(paddingLeft, paddingTop, paddingRight, bottomPad)
                val dividerPaint = android.graphics.Paint().apply {
                    color = androidx.core.content.ContextCompat.getColor(requireContext(), R.color.ui_divider)
                    strokeWidth = (1f * density).coerceAtLeast(1f)
                }
                val horizontalMargin = 16f * density
                addItemDecoration(object : androidx.recyclerview.widget.RecyclerView.ItemDecoration() {
                    override fun onDrawOver(
                        c: android.graphics.Canvas,
                        parent: androidx.recyclerview.widget.RecyclerView,
                        state: androidx.recyclerview.widget.RecyclerView.State
                    ) {
                        for (i in 0 until parent.childCount) {
                            val child = parent.getChildAt(i)
                            if (child.id == R.id.preferenceCategoryRoot && parent.getChildAdapterPosition(child) > 0) {
                                val y = child.top.toFloat()
                                c.drawLine(horizontalMargin, y, parent.width - horizontalMargin, y, dividerPaint)
                            }
                        }
                    }
                })
            }
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)

            findPreference<androidx.preference.ListPreference>("app_language")?.apply {
                // The locale itself is stored by AppCompat. Keeping this preference
                // non-persistent lets an untouched install keep following the system
                // language instead of pinning the language that was active at first launch.
                isPersistent = false
                val appLocales = AppCompatDelegate.getApplicationLocales()
                val systemLocales = resources.configuration.locales
                val effectiveLocale = when {
                    !appLocales.isEmpty -> appLocales[0]
                    systemLocales.isEmpty -> java.util.Locale.getDefault()
                    else -> systemLocales[0]
                }
                // LocaleFallback maps every zh-* context to zh-Hant (Traditional: Hant script
                // or TW/HK/MO) or zh-Hans, so report Chinese locales the same way.
                val isChinese = effectiveLocale?.language == "zh"
                val currentValue = if (isChinese) LocaleFallback.chineseTag(effectiveLocale) else "en"
                if (value != currentValue) {
                    value = currentValue
                }
                summaryProvider = androidx.preference.ListPreference.SimpleSummaryProvider.getInstance()
                setOnPreferenceChangeListener { _, newValue ->
                    val selected = newValue as String
                    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(selected))
                    true
                }
            }

            // Starting the camera/microphone foreground service from BOOT_COMPLETED is only
            // blocked on Android 14+, where the app posts a notification instead. Only warn while
            // the option is enabled.
            findPreference<androidx.preference.TwoStatePreference>("start_on_boot")?.apply {
                summaryProvider = Preference.SummaryProvider<androidx.preference.TwoStatePreference> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && it.isChecked) {
                        getString(R.string.pref_start_on_boot_warning)
                    } else {
                        getString(R.string.pref_start_on_boot_summary)
                    }
                }
            }

            // Doze ignores wake locks of apps that are not exempt from battery optimization, so
            // warn while the option is on without the exemption and offer the settings page.
            findPreference<androidx.preference.TwoStatePreference>(KeepAwake.PREF_ENABLED)?.apply {
                summaryProvider = Preference.SummaryProvider<androidx.preference.TwoStatePreference> {
                    val exempt = BatteryOptimization.isIgnoringBatteryOptimizations(requireContext())
                    if (KeepAwake.needsBatteryExemption(it.isChecked, exempt)) {
                        getString(R.string.pref_keep_awake_warning)
                    } else {
                        getString(R.string.pref_keep_awake_summary)
                    }
                }
                setOnPreferenceChangeListener { _, newValue ->
                    val exempt = BatteryOptimization.isIgnoringBatteryOptimizations(requireContext())
                    if (KeepAwake.needsBatteryExemption(newValue == true, exempt)) {
                        BatteryOptimization.openSettings(requireActivity())
                    }
                    true
                }
            }

            // Android 14+ denies full-screen notifications by default for most apps. Without
            // the grant, a background update restarts the servers but still needs a tap on
            // the relaunch notification (or manually opening the app) to restore the camera.
            findPreference<Preference>("allow_full_screen_notifications")?.apply {
                setOnPreferenceClickListener {
                    try {
                        startActivity(RelaunchReceiver.fullScreenIntentPermissionIntent(requireContext()))
                    } catch (e: Exception) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            e.message ?: getString(R.string.settings_full_screen_permission_title),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    true
                }
            }
            refreshFullScreenNotificationPreference()

            // Set up certificate selection preference
            findPreference<Preference>("certificate_path")?.apply {
                setOnPreferenceClickListener {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/x-pkcs12", "application/pkcs12", "*/*"))
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }
                    pickCertificateFile.launch(
                        Intent.createChooser(intent, getString(R.string.settings_select_tls_certificate))
                    )
                    true
                }

                setOnPreferenceChangeListener { _, _ ->
                    // Restart server when certificate path changes
                    restartStreamingServer()
                    true
                }
            }

            val secureStorage = SecureStorage(requireContext())
            if (!secureStorage.isAvailable) {
                // Fail closed: without encrypted storage the credential fields cannot be read or
                // saved, and the servers reject connections rather than falling back to plaintext.
                Toast.makeText(
                    requireContext().applicationContext,
                    getString(R.string.settings_secure_storage_unavailable),
                    Toast.LENGTH_LONG
                ).show()
            }

            fun isAuthEnabled(): Boolean =
                findPreference<androidx.preference.TwoStatePreference>("enable_auth")?.isChecked != false

            fun isViewOnlyEnabled(): Boolean =
                findPreference<androidx.preference.TwoStatePreference>("view_only_enabled")?.isChecked == true

            // The view-only credentials only make sense while authentication is on. Keep the
            // toggle in the auth category, but reveal its username/password only when enabled.
            // The auth override matters while its switch is changing: the preference framework
            // has not persisted the new value yet when the listener runs.
            fun updateViewOnlyVisibility(
                authOverride: Boolean? = null,
                viewOnlyOverride: Boolean? = null,
            ) {
                val authEnabled = authOverride ?: isAuthEnabled()
                val viewOnlyEnabled = viewOnlyOverride ?: isViewOnlyEnabled()
                findPreference<androidx.preference.TwoStatePreference>("view_only_enabled")?.isVisible =
                    authEnabled
                findPreference<EditTextPreference>("view_only_username")?.isVisible =
                    authEnabled && viewOnlyEnabled
                findPreference<EditTextPreference>("view_only_password")?.isVisible =
                    authEnabled && viewOnlyEnabled
            }

            // Configure authentication enable/disable checkbox
            findPreference<androidx.preference.TwoStatePreference>("enable_auth")?.apply {
                // Initialize visibility based on current value
                val enabled = isChecked
                findPreference<EditTextPreference>("username")?.isVisible = enabled
                findPreference<EditTextPreference>("password")?.isVisible = enabled
                updateViewOnlyVisibility()

                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    // Show/hide username and password preferences
                    findPreference<EditTextPreference>("username")?.isVisible = enabled
                    findPreference<EditTextPreference>("password")?.isVisible = enabled
                    updateViewOnlyVisibility(authOverride = enabled)
                    // Restart server when authentication setting changes
                    restartStreamingServer()
                    true
                }
            }

            // Configure TLS checkbox to hide/show certificate options
            val tlsCheckbox = findPreference<androidx.preference.TwoStatePreference>("tls_enabled")
            fun updateTlsVisibility(enabled: Boolean) {
                findPreference<Preference>("certificate_path")?.isVisible = enabled
                findPreference<EditTextPreference>("certificate_password")?.isVisible = enabled
                findPreference<Preference>("test_certificate")?.isVisible = enabled
            }
            updateTlsVisibility(tlsCheckbox?.isChecked ?: true)
            tlsCheckbox?.setOnPreferenceChangeListener { _, newValue ->
                val enabled = newValue as Boolean
                updateTlsVisibility(enabled)
                restartStreamingServer()
                true
            }

            // Configure username (optional - defaults available)
            findPreference<EditTextPreference>("username")?.apply {
                // Load current value from secure storage
                val currentUsername =
                    secureStorage.getSecureString(SecureStorage.KEY_USERNAME, "") ?: ""
                text = currentUsername
                summary = if (currentUsername.isBlank()) getString(R.string.pref_not_set) else currentUsername

                setOnPreferenceChangeListener { _, newValue ->
                    val username = newValue.toString()
                    if (username.isNotEmpty() && !InputValidator.isValidUsername(username)) {
                        Toast.makeText(requireContext().applicationContext,
                            getString(R.string.settings_username_invalid),
                            Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    val viewOnlyUsername =
                        secureStorage.getSecureString(SecureStorage.KEY_VIEW_ONLY_USERNAME, "") ?: ""
                    if (username.isNotEmpty() && username == viewOnlyUsername) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_view_only_username_same),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    // Store securely only; do not persist plaintext in SharedPreferences
                    if (!secureStorage.putSecureString(SecureStorage.KEY_USERNAME, username)) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_secure_storage_unavailable),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    text = username
                    summary = if (username.isBlank()) getString(R.string.pref_not_set) else username
                    // Restart server when username changes
                    restartStreamingServer()
                    false
                }
            }

            // Configure password (optional - defaults available)
            findPreference<EditTextPreference>("password")?.apply {
                // Never reveal the stored password, only whether one is set.
                summary = if (
                    (secureStorage.getSecureString(SecureStorage.KEY_PASSWORD, "") ?: "").isEmpty()
                ) {
                    getString(R.string.pref_not_set)
                } else {
                    "***"
                }

                // Do not show the existing password when editing
                setOnBindEditTextListener { editText ->
                    editText.text = null
                    editText.hint = getString(R.string.settings_enter_new_password)
                }

                setOnPreferenceChangeListener { _, newValue ->
                    val password = newValue.toString()

                    // Empty input means "no change" – keep existing password
                    if (password.isEmpty()) {
                        return@setOnPreferenceChangeListener false
                    }

                    if (!InputValidator.isValidPassword(password)) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_password_invalid),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }

                    // Store securely only; do not persist plaintext in SharedPreferences
                    if (!secureStorage.putSecureString(SecureStorage.KEY_PASSWORD, password)) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_secure_storage_unavailable),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    summary = "***"
                    // Restart server when password changes
                    restartStreamingServer()
                    // Returning false prevents EditTextPreference from saving the plaintext
                    false
                }
            }

            // Optional second account: can watch the stream and change browser-local playback
            // settings, but every server-changing API call is rejected.
            findPreference<androidx.preference.TwoStatePreference>("view_only_enabled")?.apply {
                updateViewOnlyVisibility()
                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    updateViewOnlyVisibility(viewOnlyOverride = enabled)
                    if (enabled) {
                        val viewOnlyUsername =
                            secureStorage.getSecureString(SecureStorage.KEY_VIEW_ONLY_USERNAME, "") ?: ""
                        val viewOnlyPassword =
                            secureStorage.getSecureString(SecureStorage.KEY_VIEW_ONLY_PASSWORD, "") ?: ""
                        if (viewOnlyUsername.isBlank() || viewOnlyPassword.isBlank()) {
                            Toast.makeText(
                                requireContext().applicationContext,
                                getString(R.string.settings_view_only_credentials_required),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    restartStreamingServer()
                    true
                }
            }

            findPreference<EditTextPreference>("view_only_username")?.apply {
                val currentUsername =
                    secureStorage.getSecureString(SecureStorage.KEY_VIEW_ONLY_USERNAME, "") ?: ""
                text = currentUsername
                summary = if (currentUsername.isBlank()) {
                    getString(R.string.pref_not_set)
                } else {
                    currentUsername
                }

                setOnPreferenceChangeListener { _, newValue ->
                    val username = newValue.toString()
                    if (username.isBlank() && isViewOnlyEnabled()) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_view_only_credentials_required),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (username.isNotEmpty() && !InputValidator.isValidUsername(username)) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_username_invalid),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    val mainUsername =
                        secureStorage.getSecureString(SecureStorage.KEY_USERNAME, "") ?: ""
                    if (username.isNotEmpty() && username == mainUsername) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_view_only_username_same),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    // Store securely only; do not persist plaintext in SharedPreferences
                    if (!secureStorage.putSecureString(SecureStorage.KEY_VIEW_ONLY_USERNAME, username)) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_secure_storage_unavailable),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    text = username
                    summary = if (username.isBlank()) getString(R.string.pref_not_set) else username
                    restartStreamingServer()
                    false
                }
            }

            findPreference<EditTextPreference>("view_only_password")?.apply {
                summary = if (
                    (secureStorage.getSecureString(SecureStorage.KEY_VIEW_ONLY_PASSWORD, "") ?: "").isEmpty()
                ) {
                    getString(R.string.pref_not_set)
                } else {
                    "***"
                }

                setOnBindEditTextListener { editText ->
                    editText.text = null
                    editText.hint = getString(R.string.settings_enter_new_password)
                }

                setOnPreferenceChangeListener { _, newValue ->
                    val password = newValue.toString()
                    if (password.isEmpty()) {
                        return@setOnPreferenceChangeListener false
                    }
                    if (!InputValidator.isValidPassword(password)) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_password_invalid),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    // Store securely only; do not persist plaintext in SharedPreferences
                    if (!secureStorage.putSecureString(SecureStorage.KEY_VIEW_ONLY_PASSWORD, password)) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_secure_storage_unavailable),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    summary = "***"
                    restartStreamingServer()
                    false
                }
            }

            // Configure streaming port preference
            findPreference<EditTextPreference>("server_port")?.apply {
                setOnBindEditTextListener { editText ->
                    editText.inputType = android.text.InputType.TYPE_CLASS_NUMBER
                }

                setOnPreferenceChangeListener { _, newValue ->
                    val portStr = newValue.toString()
                    val port = portStr.toIntOrNull()
                    if (port == null || port !in 1..65535) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_port_invalid),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (port in BROWSER_BLOCKED_PORTS) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_port_blocked_by_browser, port),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (isRtspEnabled() && port == configuredRtspPort()) {
                        Toast.makeText(requireContext().applicationContext, getString(R.string.settings_port_used_by_rtsp), Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (isRtspEnabled() && port == configuredOnvifPort()) {
                        Toast.makeText(requireContext().applicationContext, getString(R.string.settings_port_used_by_onvif), Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    summary = getString(R.string.settings_port_value, port)
                    view?.post { restartStreamingServer() } ?: restartStreamingServer()
                    true
                }
            }

            // Interface shared by the web, RTSP and ONVIF servers. The list is rebuilt from the
            // interfaces present when settings are opened, so it never offers a stale address.
            findPreference<androidx.preference.ListPreference>(ListenInterface.PREF)?.apply {
                val options = ListenInterface.options()
                entries = options.map { it.first }.toTypedArray()
                entryValues = options.map { it.second }.toTypedArray()
                // Migrates IP addresses saved by older versions to the matching interface name.
                value = ListenInterface.value(requireContext())
                summaryProvider = Preference.SummaryProvider<androidx.preference.ListPreference> {
                    it.entry ?: getString(R.string.settings_all_interfaces)
                }
                setOnPreferenceChangeListener { _, newValue ->
                    if (newValue.toString() !in entryValues) {
                        return@setOnPreferenceChangeListener false
                    }
                    restartStreamingServer()
                    true
                }
            }

            // Optional RTSP server: shares the camera, encoder and credentials with the HTTP
            // server. ONVIF rides on it but has its own switch below.
            findPreference<androidx.preference.TwoStatePreference>(RtspServer.PREF_ENABLED)?.apply {
                setRtspOptionsVisible(isChecked)
                setOnvifOptionsVisible(isChecked)
                summaryProvider = Preference.SummaryProvider<androidx.preference.TwoStatePreference> {
                    getString(R.string.pref_rtsp_summary, if (TlsHelper.isEnabled(requireContext())) "rtsps" else "rtsp")
                }

                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    if (enabled && configuredRtspPort() == configuredHttpPort()) {
                        Toast.makeText(requireContext().applicationContext,
                            getString(R.string.settings_rtsp_port_differs_streaming),
                            Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (enabled && configuredRtspPort() == configuredOnvifPort()) {
                        Toast.makeText(requireContext().applicationContext,
                            getString(R.string.settings_rtsp_port_differs_onvif),
                            Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (enabled && configuredOnvifPort() == configuredHttpPort()) {
                        Toast.makeText(requireContext().applicationContext,
                            getString(R.string.settings_onvif_port_differs_streaming),
                            Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (enabled) {
                        // RTSP provides the stream ONVIF advertises, so enabling RTSP also turns
                        // ONVIF on. Write it before refreshing visibility so the name/port appear.
                        PreferenceManager.getDefaultSharedPreferences(requireContext()).edit {
                            putBoolean(OnvifConfig.PREF_ENABLED, true)
                        }
                        findPreference<androidx.preference.TwoStatePreference>(OnvifConfig.PREF_ENABLED)
                            ?.isChecked = true
                    }
                    setRtspOptionsVisible(enabled)
                    setOnvifOptionsVisible(enabled)
                    restartStreamingServer()
                    true
                }
            }

            findPreference<EditTextPreference>(RtspServer.PREF_PORT)?.apply {
                setOnBindEditTextListener { editText ->
                    editText.inputType = android.text.InputType.TYPE_CLASS_NUMBER
                }

                setOnPreferenceChangeListener { _, newValue ->
                    val port = newValue.toString().toIntOrNull()
                    if (port == null || port !in 1..65535) {
                        Toast.makeText(requireContext().applicationContext, getString(R.string.settings_port_invalid), Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (port == configuredHttpPort()) {
                        Toast.makeText(requireContext().applicationContext, getString(R.string.settings_rtsp_port_differs_streaming), Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (isRtspEnabled() && port == configuredOnvifPort()) {
                        Toast.makeText(requireContext().applicationContext, getString(R.string.settings_rtsp_port_differs_onvif), Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    summary = getString(R.string.settings_port_value, port)
                    restartStreamingServer()
                    true
                }
            }

            // ONVIF has its own switch, but it still needs RTSP or an always-on recording mode
            // to point at. Restarting the server starts or stops it immediately. Notify on motion
            // is delivered over ONVIF, so turning the switch off also clears that setting.
            findPreference<androidx.preference.TwoStatePreference>(OnvifConfig.PREF_ENABLED)?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue == true
                    // Write the switch before restarting so the service reads the new value even
                    // though the preference framework persists it only after this listener returns.
                    PreferenceManager.getDefaultSharedPreferences(requireContext()).edit {
                        putBoolean(OnvifConfig.PREF_ENABLED, enabled)
                        if (!enabled) putBoolean(MotionMonitor.PREF_NOTIFY, false)
                    }
                    setOnvifOptionsVisible(isRtspEnabled())
                    restartStreamingServer()
                    true
                }
            }

            // ONVIF name and port apply whenever ONVIF runs, whether from RTSP or a recording mode.
            findPreference<EditTextPreference>(PREF_ONVIF_NAME)?.apply {
                setOnPreferenceChangeListener { _, _ ->
                    restartStreamingServer()
                    true
                }
            }

            findPreference<EditTextPreference>(PREF_ONVIF_PORT)?.apply {
                setOnBindEditTextListener { editText ->
                    editText.inputType = android.text.InputType.TYPE_CLASS_NUMBER
                }
                setOnPreferenceChangeListener { _, newValue ->
                    val port = newValue.toString().toIntOrNull()
                    if (port == null || port !in 1..65535) {
                        Toast.makeText(requireContext().applicationContext, getString(R.string.settings_port_invalid), Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (port == configuredHttpPort()) {
                        Toast.makeText(requireContext().applicationContext, getString(R.string.settings_onvif_port_differs_streaming), Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (port == configuredRtspPort()) {
                        Toast.makeText(requireContext().applicationContext, getString(R.string.settings_onvif_port_differs_rtsp), Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    summary = getString(R.string.settings_port_value, port)
                    restartStreamingServer()
                    true
                }
            }

            // Add validation for certificate password
            findPreference<EditTextPreference>("certificate_password")?.apply {
                // Do not pre-fill the existing certificate password when editing
                setOnBindEditTextListener { editText ->
                    editText.text = null
                    editText.hint = getString(R.string.settings_enter_certificate_password)
                }

                setOnPreferenceChangeListener { _, newValue ->
                    val password = newValue.toString()
                    if (!InputValidator.isValidCertificatePassword(password)) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_certificate_password_too_long),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }

                    // Basic validation - check if password is not empty for certificate usage
                    if (password.isEmpty()) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_certificate_password_required),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }

                    // Store securely only; do not persist plaintext in SharedPreferences
                    if (!secureStorage.putSecureString(SecureStorage.KEY_CERT_PASSWORD, password)) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_secure_storage_unavailable),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    Toast.makeText(
                        requireContext().applicationContext,
                        getString(R.string.settings_certificate_password_saved),
                        Toast.LENGTH_SHORT
                    ).show()
                    // Restart server when certificate password changes
                    restartStreamingServer()
                    // Returning false prevents EditTextPreference from saving the plaintext
                    false
                }
            }

            // Configure the video recording storage location (defaults to Movies/AndroidIPCamera)
            findPreference<Preference>("recording_storage_uri")?.apply {
                summary = recordingStorageSummary()
                setOnPreferenceClickListener {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        )
                    }
                    pickRecordingFolder.launch(
                        Intent.createChooser(intent, getString(R.string.settings_select_recording_folder))
                    )
                    true
                }
            }

            findPreference<Preference>("reset_recording_storage")?.apply {
                setOnPreferenceClickListener {
                    val current = RecordingsHelper.customStorageUri(requireContext())
                    if (current != null) {
                        try {
                            requireContext().contentResolver.releasePersistableUriPermission(
                                current,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            )
                        } catch (_: Exception) {
                            // Permission may already be gone; nothing to release
                        }
                    }
                    PreferenceManager.getDefaultSharedPreferences(requireContext()).edit {
                        remove(RecordingsHelper.PREF_RECORDING_STORAGE_URI)
                    }
                    findPreference<Preference>("recording_storage_uri")?.summary = recordingStorageSummary()
                    Toast.makeText(requireContext().applicationContext,
                        getString(R.string.settings_recordings_saved_to, RecordingsHelper.DEFAULT_RELATIVE_PATH),
                        Toast.LENGTH_SHORT).show()
                    true
                }
            }

            // Add test certificate functionality
            findPreference<Preference>("test_certificate")?.apply {
                setOnPreferenceClickListener {
                    val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
                    val certificatePath = prefs.getString("certificate_path", null)
                    val certPassword = secureStorage.getSecureString(SecureStorage.KEY_CERT_PASSWORD, "")

                    if (certPassword.isNullOrEmpty()) {
                        Toast.makeText(requireContext().applicationContext,
                            getString(R.string.settings_certificate_password_missing),
                            Toast.LENGTH_LONG).show()
                        return@setOnPreferenceClickListener true
                    }

                    val isValid = if (certificatePath != null) {
                        // Test the private copy that the servers actually load.
                        val privateFile = File(requireContext().filesDir, "certificate.p12")
                        if (privateFile.exists()) {
                            InputValidator.validateCertificateFile(privateFile, certPassword)
                        } else {
                            val certUri = certificatePath.toUri()
                            InputValidator.validateCertificateUsability(requireContext(), certUri, certPassword)
                        }
                    } else {
                        // Test built-in certificate
                        InputValidator.validateBuiltInCertificate(requireContext(), certPassword)
                    }

                    if (isValid) {
                        Toast.makeText(requireContext().applicationContext,
                            getString(R.string.settings_certificate_valid),
                            Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(requireContext().applicationContext,
                            getString(R.string.settings_certificate_invalid),
                            Toast.LENGTH_LONG).show()
                    }

                    true
                }
            }

            setupOpenTunnelPreferences()

            // Hiding the sponsor button is the app's way of thanking donors.
            findPreference<androidx.preference.TwoStatePreference>("hide_sponsor")?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    if (newValue == true) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_thank_you_donation),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    true
                }
            }
        }

        override fun onResume() {
            super.onResume()
            refreshFullScreenNotificationPreference()
            refreshKeepAwakeSummary()
            startOpenTunnelPolling()
        }

        /** Re-evaluate the battery-exemption warning after returning from the system settings. */
        private fun refreshKeepAwakeSummary() {
            findPreference<androidx.preference.TwoStatePreference>(KeepAwake.PREF_ENABLED)?.let {
                // Reassigning the provider makes the preference redraw its summary.
                it.summaryProvider = it.summaryProvider
            }
        }

        private fun refreshFullScreenNotificationPreference() {
            findPreference<Preference>("allow_full_screen_notifications")?.isVisible =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    !RelaunchReceiver.canUseFullScreenIntent(requireContext())
        }

        override fun onPause() {
            openTunnelPollJob?.cancel()
            openTunnelPollJob = null
            super.onPause()
        }

        private fun setupOpenTunnelPreferences() {
            findPreference<androidx.preference.TwoStatePreference>(OpenTunnelConfig.PREF_ENABLED)?.apply {
                setOpenTunnelOptionsVisible(isChecked)
                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    setOpenTunnelOptionsVisible(enabled)
                    if (!enabled) {
                        val status = OpenTunnelController.status(requireContext())
                        val wasRegistered = status.registered || status.connected
                        // Drop a live tunnel but keep the identity and every other preference.
                        requireContext().startService(
                            Intent(requireContext(), StreamingService::class.java).setAction(
                                StreamingService.ACTION_OPEN_TUNNEL_DISCONNECT
                            )
                        )
                        if (wasRegistered) {
                            Toast.makeText(
                                requireContext().applicationContext,
                                getString(R.string.settings_opentunnel_disconnected),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    true
                }
            }

            findPreference<ReadOnlyEditTextPreference>(OpenTunnelConfig.PREF_API_URL)?.apply {
                summary = OpenTunnelConfig.apiUrl(requireContext())
                positiveButtonText = getString(R.string.settings_save)
                negativeButtonText = getString(R.string.settings_cancel)
                // EditTextPreference ignores android:inputType from the XML, so ask the keyboard
                // for its URL layout here: text class plus the URI variation.
                setOnBindEditTextListener { editText ->
                    editText.inputType =
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                }
                onReadOnlyClick = {
                    Toast.makeText(requireContext().applicationContext, registeredServerMessage(), Toast.LENGTH_LONG).show()
                }
                setOnPreferenceChangeListener { _, newValue ->
                    val raw = newValue?.toString().orEmpty().trim()
                    val normalized = OpenTunnelConfig.normalizeApiUrl(raw)
                    val status = OpenTunnelController.status(requireContext())
                    if ((status.registered || status.hasFiles) &&
                        normalized != OpenTunnelConfig.apiUrl(requireContext())) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            registeredServerMessage(),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (raw.isEmpty()) {
                        // An empty field means "use the default", not an invalid URL.
                        text = OpenTunnelConfig.DEFAULT_API_URL
                        summary = OpenTunnelConfig.DEFAULT_API_URL
                        return@setOnPreferenceChangeListener false
                    }
                    if (normalized == null) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_opentunnel_url_invalid),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    summary = normalized
                    true
                }
            }

            findPreference<EditTextPreference>(OpenTunnelConfig.PREF_TUNNEL_NAME)?.apply {
                summary = openTunnelNameSummary(OpenTunnelConfig.tunnelName(requireContext()))
                setOnPreferenceChangeListener { _, newValue ->
                    val previous = OpenTunnelConfig.tunnelName(requireContext())
                    val raw = newValue?.toString().orEmpty()
                    val normalized = OpenTunnelConfig.normalizeTunnelName(raw)
                    if (normalized == null) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_opentunnel_name_invalid),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    summary = openTunnelNameSummary(normalized)
                    if (normalized != previous) {
                        // Runs after the preference has been persisted, so the service reads the new name.
                        view?.post { reconnectOpenTunnelIfConnected() }
                    }
                    if (normalized != raw) {
                        // Persist the normalized value, including resetting an empty field to "@".
                        text = normalized
                        return@setOnPreferenceChangeListener false
                    }
                    true
                }
            }

            findPreference<Preference>("opentunnel_status")?.apply {
                isSelectable = false
                setOnPreferenceClickListener {
                    val url = OpenTunnelController.status(requireContext()).url
                    if (url.isNullOrBlank()) return@setOnPreferenceClickListener false
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, url)
                    }
                    startActivity(Intent.createChooser(send, getString(R.string.share_tunnel_url)))
                    true
                }
            }

            findPreference<Preference>("opentunnel_action")?.apply {
                setOnPreferenceClickListener {
                    val problem = OpenTunnelConfig.credentialsProblem(requireContext())
                    if (problem != null) {
                        Toast.makeText(requireContext().applicationContext, problem, Toast.LENGTH_LONG).show()
                        return@setOnPreferenceClickListener true
                    }
                    if (!OpenTunnelController.isAvailable) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            OpenTunnelController.unavailableReason ?: getString(R.string.open_tunnel_unavailable),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceClickListener true
                    }
                    val registered = OpenTunnelController.status(requireContext()).registered
                    val action = if (registered) {
                        StreamingService.ACTION_OPEN_TUNNEL_CONNECT
                    } else {
                        StreamingService.ACTION_OPEN_TUNNEL_REGISTER
                    }
                    requireContext().startService(
                        Intent(requireContext(), StreamingService::class.java).setAction(action)
                    )
                    Toast.makeText(
                        requireContext().applicationContext,
                        if (registered) getString(R.string.settings_opentunnel_connecting) else getString(R.string.settings_opentunnel_registering),
                        Toast.LENGTH_SHORT
                    ).show()
                    true
                }
            }

            findPreference<Preference>("opentunnel_disconnect")?.apply {
                setOnPreferenceClickListener {
                    AlertDialog.Builder(requireContext())
                        .setTitle(R.string.settings_opentunnel_disconnect_title)
                        .setMessage(R.string.settings_opentunnel_disconnect_message)
                        .setPositiveButton(R.string.pref_disconnect_associate) { _, _ ->
                            requireContext().startService(
                                Intent(requireContext(), StreamingService::class.java).setAction(
                                    StreamingService.ACTION_OPEN_TUNNEL_FORGET
                                )
                            )
                            Toast.makeText(
                                requireContext().applicationContext,
                                getString(R.string.settings_opentunnel_disconnecting),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        .setNegativeButton(R.string.settings_cancel, null)
                        .show()
                    true
                }
            }

            refreshOpenTunnelPreferences()
        }

        private fun registeredServerMessage(): String =
            getString(R.string.settings_registered_server_message)

        private fun openTunnelNameSummary(name: String): String =
            if (name == OpenTunnelConfig.ROOT_TUNNEL_NAME) {
                getString(R.string.pref_opentunnel_name_summary)
            } else {
                name
            }

        private fun reconnectOpenTunnelIfConnected() {
            val context = context ?: return
            if (!OpenTunnelController.status(context).connected) return
            context.startService(
                Intent(context, StreamingService::class.java).setAction(
                    StreamingService.ACTION_OPEN_TUNNEL_RECONNECT
                )
            )
        }

        private fun setOpenTunnelOptionsVisible(visible: Boolean) {
            listOf(
                OpenTunnelConfig.PREF_API_URL,
                OpenTunnelConfig.PREF_TUNNEL_NAME,
                "opentunnel_status",
                "opentunnel_action",
                "opentunnel_disconnect"
            ).forEach { findPreference<Preference>(it)?.isVisible = visible }
        }

        private fun startOpenTunnelPolling() {
            openTunnelPollJob?.cancel()
            openTunnelPollJob = lifecycleScope.launch {
                while (isActive) {
                    refreshOpenTunnelPreferences()
                    delay(1_000)
                }
            }
        }

        private fun refreshOpenTunnelPreferences() {
            val context = context ?: return
            val enabled = OpenTunnelConfig.isEnabled(context)
            setOpenTunnelOptionsVisible(enabled)
            if (!enabled) return

            val status = OpenTunnelController.status(context)
            val registered = status.registered
            val connected = status.connected
            val unavailable = !OpenTunnelController.isAvailable

            findPreference<ReadOnlyEditTextPreference>(OpenTunnelConfig.PREF_API_URL)?.apply {
                summary = OpenTunnelConfig.apiUrl(context)
                readOnly = registered || status.hasFiles
            }

            findPreference<EditTextPreference>(OpenTunnelConfig.PREF_TUNNEL_NAME)?.apply {
                summary = openTunnelNameSummary(OpenTunnelConfig.tunnelName(context))
            }

            findPreference<Preference>("opentunnel_status")?.apply {
                summary = when {
                    unavailable -> OpenTunnelController.unavailableReason ?: getString(R.string.settings_opentunnel_unavailable)
                    status.busy -> status.progressText()
                    connected -> status.url ?: status.hostname ?: getString(R.string.settings_opentunnel_connected)
                    status.state == OpenTunnelStatus.STATE_STOPPED -> status.progressText()
                    !registered && status.hasFiles -> getString(R.string.settings_opentunnel_incomplete)
                    !registered -> getString(R.string.settings_opentunnel_not_registered)
                    else -> getString(R.string.settings_opentunnel_registered_not_connected)
                }
                // A live public URL can be shared; every other state is informational only.
                isSelectable = connected && !status.url.isNullOrBlank()
            }

            findPreference<Preference>("opentunnel_action")?.apply {
                // Progress lives in the status row, so only offer the action when it can run.
                isVisible = !connected && !status.busy
                isEnabled = !unavailable
                if (registered) {
                    title = getString(R.string.settings_opentunnel_connect)
                    summary = getString(R.string.settings_opentunnel_connect_summary)
                } else {
                    title = getString(R.string.pref_register)
                    summary = getString(R.string.pref_register_summary)
                }
            }

            findPreference<Preference>("opentunnel_disconnect")?.apply {
                // Registered identities can be removed whether connected or not. Incomplete
                // provisioning (e.g. a failed certificate request) can be cleared too.
                isVisible = registered || status.hasFiles
                isEnabled = !unavailable && status.state != OpenTunnelStatus.STATE_FORGETTING
            }
        }

        private fun handleCertificateResult(data: Intent?) {
            if (data != null) {
                data.data?.let { uri ->
                    val certificatePath = uri.toString()

                    // Enhanced certificate validation
                    if (!InputValidator.isValidCertificatePath(requireContext(), certificatePath)) {
                        Toast.makeText(requireContext().applicationContext,
                            getString(R.string.settings_certificate_invalid_file),
                            Toast.LENGTH_LONG).show()
                        return@let
                    }

                    // Validate certificate can actually be loaded and used
                    val secureStorage = SecureStorage(requireContext())
                    val certPassword = secureStorage.getSecureString(SecureStorage.KEY_CERT_PASSWORD, "")
                    val certificateUri = certificatePath.toUri()

                    // Keep a private copy so the certificate does not depend on URI permissions
                    // that may be lost when the app restarts.
                    val privateFile = File(requireContext().filesDir, "certificate.p12")
                    try {
                        requireContext().contentResolver.openInputStream(certificateUri)?.use { input ->
                            privateFile.outputStream().use { output -> input.copyTo(output) }
                        } ?: throw IllegalStateException("Unable to open the selected file")
                    } catch (e: Exception) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_certificate_store_failed, e.message),
                            Toast.LENGTH_LONG
                        ).show()
                        return@let
                    }

                    // Ask for persistable access when the provider supports it. The private copy
                    // above is what the servers actually use, so failure here is not fatal.
                    if (uri.scheme == "content") {
                        try {
                            requireContext().contentResolver.takePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                        } catch (_: Exception) {
                            // Provider does not offer persistable grants; the private copy covers it.
                        }
                    }

                    // Store the certificate path
                    preferenceManager.sharedPreferences?.edit {
                        putString("certificate_path", certificatePath)
                    }
                    // Update the preference summary
                    findPreference<Preference>("certificate_path")?.summary = certificatePath

                    // A certificate generated on first launch has a random password that the user
                    // never sees. If the stored password does not unlock the new file, clear it so
                    // the user is prompted to enter the password for this certificate. Selection
                    // must not fail just because the password has not been set yet.
                    val unlocked = !certPassword.isNullOrEmpty() &&
                        InputValidator.validateCertificateFile(privateFile, certPassword)
                    if (!unlocked && !certPassword.isNullOrEmpty()) {
                        secureStorage.removeSecureString(SecureStorage.KEY_CERT_PASSWORD)
                    }

                    if (unlocked) {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_certificate_configured),
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            requireContext().applicationContext,
                            getString(R.string.settings_certificate_selected),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }

        private fun handleRecordingFolderResult(data: Intent?) {
            if (data != null) {
                data.data?.let { uri ->
                    try {
                        requireContext().contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        )
                        PreferenceManager.getDefaultSharedPreferences(requireContext()).edit {
                            putString(RecordingsHelper.PREF_RECORDING_STORAGE_URI, uri.toString())
                        }
                        findPreference<Preference>("recording_storage_uri")?.summary = recordingStorageSummary()
                        Toast.makeText(requireContext().applicationContext,
                            getString(R.string.settings_recording_location_updated), Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        Toast.makeText(requireContext().applicationContext,
                            getString(R.string.settings_recording_folder_failed, e.message),
                            Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        /** Summary for the storage preference: the chosen folder name or the default path. */
        private fun recordingStorageSummary(): String {
            val uri = RecordingsHelper.customStorageUri(requireContext())
                ?: return getString(R.string.settings_recording_default_summary, RecordingsHelper.DEFAULT_RELATIVE_PATH)
            val name = DocumentFile.fromTreeUri(requireContext(), uri)?.name
            return getString(R.string.settings_recording_custom_summary, name ?: uri)
        }

        private fun setRtspOptionsVisible(visible: Boolean) {
            listOf(RtspServer.PREF_PORT)
                .forEach { findPreference<Preference>(it)?.isVisible = visible }
        }

        /**
         * ONVIF can run when RTSP is enabled or an always-on recording mode keeps the camera
         * available, matching StreamingService.onvifEnabled(). Pass the pending RTSP state while
         * its switch is changing because the preference has not been saved yet. The name and port
         * only matter while the ONVIF switch itself is on.
         */
        private fun setOnvifOptionsVisible(rtspEnabled: Boolean) {
            val canRun = rtspEnabled || MotionMonitor.modeFor(requireContext()) != MotionMonitor.MODE_OFF
            findPreference<Preference>(OnvifConfig.PREF_ENABLED)?.isVisible = canRun
            val detailsVisible = canRun && isOnvifEnabled()
            listOf(PREF_ONVIF_NAME, PREF_ONVIF_PORT)
                .forEach { findPreference<Preference>(it)?.isVisible = detailsVisible }
        }

        private fun configuredHttpPort(): Int =
            preferenceManager.sharedPreferences?.getString("server_port", null)?.toIntOrNull() ?: 4444

        private fun configuredRtspPort(): Int =
            preferenceManager.sharedPreferences?.getString(RtspServer.PREF_PORT, null)?.toIntOrNull()
                ?: RtspServer.DEFAULT_PORT

        private fun configuredOnvifPort(): Int =
            preferenceManager.sharedPreferences?.getString(PREF_ONVIF_PORT, null)?.toIntOrNull() ?: 8000

        private fun isRtspEnabled(): Boolean =
            preferenceManager.sharedPreferences?.getBoolean(RtspServer.PREF_ENABLED, false) == true

        private fun isOnvifEnabled(): Boolean =
            preferenceManager.sharedPreferences
                ?.getBoolean(OnvifConfig.PREF_ENABLED, OnvifConfig.DEFAULT_ENABLED)
                ?: OnvifConfig.DEFAULT_ENABLED

        private fun restartStreamingServer() {
            val intent = Intent(requireContext(), StreamingService::class.java).apply {
                action = StreamingService.ACTION_RESTART_SERVER
            }
            requireContext().startService(intent)
            Toast.makeText(requireContext().applicationContext, getString(R.string.settings_server_restarting), Toast.LENGTH_SHORT).show()
        }
    }
}
