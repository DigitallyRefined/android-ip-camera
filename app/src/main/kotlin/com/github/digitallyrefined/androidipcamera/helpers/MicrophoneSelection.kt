package com.github.digitallyrefined.androidipcamera.helpers

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One microphone input exposed to the web control panel through `/info.json`. */
data class MicrophoneDevice(
    val id: String,
    val label: String,
    val builtIn: Boolean,
    val type: Int,
)

/**
 * Pure microphone discovery/selection decisions.
 *
 * The device id is derived from the audio route (type/address/product name) instead of the
 * runtime [AudioDeviceInfo.id], so a saved USB microphone can be found again after the app
 * restarts or the device is re-enumerated. [resolve] always falls back to a built-in
 * microphone (then any input) when the saved device is unplugged or missing.
 */
@Suppress("InlinedApi")
internal object MicrophonePolicy {
    const val PREF_KEY = "microphone_device"

    fun isBluetoothType(type: Int, sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (sdkInt >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    fun isMicrophoneType(type: Int, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        if (type == AudioDeviceInfo.TYPE_BUILTIN_MIC ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            isBluetoothType(type, sdkInt)
        ) {
            return true
        }
        return false
    }

    fun deviceId(type: Int, address: String, productName: String): String {
        val route = address.trim()
        if (route.isNotEmpty()) return "$type:$route"
        val product = productName.trim()
        if (product.isNotEmpty()) return "$type:$product"
        return if (type == AudioDeviceInfo.TYPE_BUILTIN_MIC) "$type:builtin" else "$type:default"
    }

    fun deviceLabel(type: Int, productName: String, sdkInt: Int = Build.VERSION.SDK_INT): String {
        val product = productName.trim()
        return when {
            type == AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in microphone"
            product.isNotEmpty() -> product
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
                type == AudioDeviceInfo.TYPE_USB_HEADSET -> "USB microphone"
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset microphone"
            isBluetoothType(type, sdkInt) -> "Bluetooth microphone"
            else -> "Microphone"
        }
    }

    fun sort(options: List<MicrophoneDevice>): List<MicrophoneDevice> =
        options.sortedWith(
            compareByDescending<MicrophoneDevice> { it.builtIn }
                .thenBy { it.label.lowercase(Locale.ROOT) }
                .thenBy { it.id }
        )

    fun resolve(savedId: String?, options: List<MicrophoneDevice>): MicrophoneDevice? {
        if (options.isEmpty()) return null
        val saved = savedId?.trim().orEmpty()
        if (saved.isNotEmpty()) {
            options.firstOrNull { it.id == saved }?.let { return it }
        }
        return options.firstOrNull { it.builtIn } ?: options.first()
    }
}

/** Enumerates Android's audio inputs and applies the saved microphone to [AudioRecord]. */
internal object MicrophoneSelection {
    data class Snapshot(
        val microphones: List<MicrophoneDevice>,
        val selected: MicrophoneDevice?,
    )

    private data class Entry(val option: MicrophoneDevice, val device: AudioDeviceInfo)

    fun snapshot(context: Context): Snapshot {
        val entries = entries(context)
        val options = entries.map { it.option }
        val selected = MicrophonePolicy.resolve(savedId(context), options)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (selected != null && savedId(context) != selected.id) {
            prefs.edit { putString(MicrophonePolicy.PREF_KEY, selected.id) }
        }
        return Snapshot(options, selected)
    }

    /** Returns true when [id] matched an available microphone and was saved. */
    fun select(context: Context, id: String): Boolean {
        val match = entries(context).firstOrNull { it.option.id == id } ?: return false
        PreferenceManager.getDefaultSharedPreferences(context).edit {
            putString(MicrophonePolicy.PREF_KEY, match.option.id)
        }
        return true
    }

    fun preferredDevice(context: Context): AudioDeviceInfo? {
        val entries = entries(context)
        val selected = MicrophonePolicy.resolve(savedId(context), entries.map { it.option }) ?: return null
        val saved = savedId(context)
        if (saved != selected.id) {
            PreferenceManager.getDefaultSharedPreferences(context).edit {
                putString(MicrophonePolicy.PREF_KEY, selected.id)
            }
        }
        return entries.firstOrNull { it.option.id == selected.id }?.device
    }

    /**
     * Opens the selected microphone route. Bluetooth SCO inputs need an active SCO link and the
     * communication audio route before an AudioRecord can capture from them; closing the route
     * tears that link down again. Other inputs only need the preferred-device preference.
     */
    fun openRoute(context: Context, onLog: (String) -> Unit = {}): Route {
        val device = preferredDevice(context)
        if (device == null || !MicrophonePolicy.isBluetoothType(device.type)) {
            return Route(device, null, onLog)
        }
        val lease = MicrophoneBluetoothRoute.acquire(context.applicationContext, device, onLog)
        return Route(device, lease, onLog)
    }

    /** A selected microphone route held for the lifetime of one AudioRecord capture. */
    class Route internal constructor(
        private val device: AudioDeviceInfo?,
        private var lease: MicrophoneBluetoothRoute.Lease?,
        private val onLog: (String) -> Unit,
    ) : AutoCloseable {
        val isBluetooth: Boolean
            get() = device != null && MicrophonePolicy.isBluetoothType(device.type)

        val selectedDeviceId: Int?
            get() = device?.id

        /** Routes [record] to this route's microphone. */
        fun applyTo(record: AudioRecord): Boolean {
            val target = device ?: return false
            val accepted = try {
                record.setPreferredDevice(target)
            } catch (_: Exception) {
                false
            }
            if (!accepted) {
                onLog("Selected microphone unavailable; using the system default microphone")
            }
            return accepted
        }

        fun logRoutedDevice(record: AudioRecord) {
            if (!isBluetooth) return
            val routed = try {
                record.routedDevice
            } catch (_: Exception) {
                null
            }
            onLog("Bluetooth microphone routed: ${routed?.productName ?: "unknown"}")
        }

        override fun close() {
            val active = lease ?: return
            lease = null
            MicrophoneBluetoothRoute.release(active, onLog)
        }
    }

    private fun savedId(context: Context): String? =
        PreferenceManager.getDefaultSharedPreferences(context).getString(MicrophonePolicy.PREF_KEY, null)

    private fun entries(context: Context): List<Entry> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return emptyList()
        val devices = try {
            manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
        } catch (_: Exception) {
            return emptyList()
        }
        val seen = HashMap<String, Int>()
        val entries = ArrayList<Entry>(devices.size)
        var builtInAdded = false
        for (device in devices) {
            val type = device.type
            if (!device.isSource || !MicrophonePolicy.isMicrophoneType(type)) continue
            // Phones often expose several internal microphone routes (bottom/back/top). They are
            // one physical built-in microphone choice, not selectable external microphones.
            if (type == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                if (builtInAdded) continue
                builtInAdded = true
            }
            val product = try {
                device.productName?.toString().orEmpty()
            } catch (_: Exception) {
                ""
            }
            val address = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    device.address.orEmpty()
                } catch (_: Exception) {
                    ""
                }
            } else {
                ""
            }
            val baseId = MicrophonePolicy.deviceId(type, address, product)
            val count = seen.getOrDefault(baseId, 0)
            seen[baseId] = count + 1
            val id = if (count == 0) baseId else "$baseId#$count"
            val option = MicrophoneDevice(
                id = id,
                label = MicrophonePolicy.deviceLabel(type, product),
                builtIn = type == AudioDeviceInfo.TYPE_BUILTIN_MIC,
                type = type,
            )
            entries.add(Entry(option, device))
        }
        val ordered = MicrophonePolicy.sort(entries.map { it.option })
        val byId = entries.associateBy { it.option.id }
        return ordered.mapNotNull { byId[it.id] }
    }
}

/**
 * Holds the system Bluetooth SCO / communication route while any capture uses a Bluetooth
 * microphone. Android rejects a communication route to an input device, so the matching sink
 * (headset) is selected; the platform then routes the SCO input to it. The reference count keeps
 * concurrent RTSP/recording and HTTP audio captures from tearing down each other's route.
 */
@Suppress("InlinedApi")
internal object MicrophoneBluetoothRoute {
    class Lease internal constructor() {
        internal var released = false
    }

    private val lock = Any()
    private var users = 0
    private var activeDeviceId = -1
    private var activeManager: AudioManager? = null
    private var savedMode = AudioManager.MODE_NORMAL
    private var savedScoOn = false
    private var savedCommunicationDevice: AudioDeviceInfo? = null

    fun acquire(context: Context, input: AudioDeviceInfo, onLog: (String) -> Unit): Lease {
        synchronized(lock) {
            val lease = Lease()
            if (users > 0 && activeDeviceId == input.id) {
                users++
                return lease
            }
            val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (manager == null) {
                onLog("Bluetooth microphone route unavailable: AudioManager missing")
                return lease
            }
            if (users > 0) {
                // Another Bluetooth input is already routed; keep that route alive and let the
                // preferred-device request handle any switch between identical headsets.
                users++
                return lease
            }
            activeManager = manager
            savedMode = try { manager.mode } catch (_: Exception) { AudioManager.MODE_NORMAL }
            activeDeviceId = input.id
            users = 1
            val routed = try {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    activateCommunication(context, manager, input, onLog)
                } else {
                    activateLegacySco(context, manager, input, onLog)
                }
            } catch (e: SecurityException) {
                onLog("Bluetooth microphone route failed: ${e.message}; grant audio settings permission")
                false
            } catch (e: Exception) {
                onLog("Bluetooth microphone route failed: ${e.message}")
                false
            }
            if (!routed) {
                onLog("Bluetooth microphone route did not connect; trying preferred input device")
            }
            return lease
        }
    }

    fun release(lease: Lease, onLog: (String) -> Unit) {
        synchronized(lock) {
            if (lease.released) return
            lease.released = true
            if (users == 0) return
            users--
            if (users > 0) return
            val manager = activeManager ?: return
            activeManager = null
            activeDeviceId = -1
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val previous = savedCommunicationDevice
                    if (previous != null) {
                        manager.setCommunicationDevice(previous)
                    } else {
                        manager.clearCommunicationDevice()
                    }
                } else {
                    @Suppress("DEPRECATION")
                    manager.isBluetoothScoOn = savedScoOn
                    if (!savedScoOn) {
                        @Suppress("DEPRECATION")
                        manager.stopBluetoothSco()
                    }
                }
            } catch (e: Exception) {
                onLog("Could not release Bluetooth microphone route: ${e.message}")
            } finally {
                savedCommunicationDevice = null
                try { manager.mode = savedMode } catch (_: Exception) {}
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun activateCommunication(
        context: Context,
        manager: AudioManager,
        input: AudioDeviceInfo,
        onLog: (String) -> Unit,
    ): Boolean {
        val sink = findCommunicationSink(manager, input)
        if (sink == null) {
            onLog("Bluetooth microphone route unavailable: no matching communication device")
            return false
        }
        savedCommunicationDevice = try { manager.communicationDevice } catch (_: Exception) { null }
        val current = try { manager.communicationDevice } catch (_: Exception) { null }
        if (sameCommunicationDevice(current, sink, input)) return true

        val latch = CountDownLatch(1)
        val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            if (sameCommunicationDevice(device, sink, input)) latch.countDown()
        }
        var registered = false
        try {
            manager.addOnCommunicationDeviceChangedListener(context.mainExecutor, listener)
            registered = true
        } catch (_: Exception) {
        }
        try {
            val accepted = try {
                manager.setCommunicationDevice(sink)
            } catch (e: Exception) {
                onLog("Could not select Bluetooth microphone route: ${e.message}")
                false
            }
            if (!accepted) {
                onLog("Android rejected the Bluetooth microphone route")
                return false
            }
            val after = try { manager.communicationDevice } catch (_: Exception) { null }
            if (sameCommunicationDevice(after, sink, input)) return true
            return latch.await(3, TimeUnit.SECONDS)
        } finally {
            if (registered) {
                try {
                    manager.removeOnCommunicationDeviceChangedListener(listener)
                } catch (_: Exception) {
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun activateLegacySco(
        context: Context,
        manager: AudioManager,
        input: AudioDeviceInfo,
        onLog: (String) -> Unit,
    ): Boolean {
        if (!manager.isBluetoothScoAvailableOffCall) {
            onLog("Bluetooth SCO is not available off-call on this device")
            return false
        }
        savedScoOn = manager.isBluetoothScoOn
        if (savedScoOn) return true
        val connected = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val state = intent?.getIntExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_ERROR,
                ) ?: AudioManager.SCO_AUDIO_STATE_ERROR
                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                    connected.set(true)
                    latch.countDown()
                } else if (state == AudioManager.SCO_AUDIO_STATE_ERROR) {
                    latch.countDown()
                }
            }
        }
        var registered = false
        try {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            registered = true
        } catch (e: Exception) {
            onLog("Could not listen for Bluetooth SCO state: ${e.message}")
        }
        try {
            manager.startBluetoothSco()
            manager.isBluetoothScoOn = true
            latch.await(3, TimeUnit.SECONDS)
            if (!connected.get()) {
                onLog("Bluetooth microphone SCO did not connect for ${input.productName ?: "selected headset"}")
            }
            return connected.get()
        } catch (e: Exception) {
            onLog("Could not start Bluetooth SCO: ${e.message}")
            return false
        } finally {
            if (registered) {
                try { context.unregisterReceiver(receiver) } catch (_: Exception) {}
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun findCommunicationSink(manager: AudioManager, input: AudioDeviceInfo): AudioDeviceInfo? {
        val available = try {
            manager.availableCommunicationDevices
        } catch (_: Exception) {
            emptyList()
        }
        val address = deviceAddress(input)
        val product = try { input.productName?.toString().orEmpty() } catch (_: Exception) { "" }
        return available.firstOrNull { candidate ->
            candidate.isSink && address.isNotEmpty() && deviceAddress(candidate) == address
        } ?: available.firstOrNull { candidate ->
            candidate.isSink && candidate.type == input.type
        } ?: available.firstOrNull { candidate ->
            candidate.isSink && MicrophonePolicy.isBluetoothType(candidate.type)
        } ?: available.firstOrNull { candidate ->
            candidate.isSink && product.isNotEmpty() &&
                try { candidate.productName?.toString() == product } catch (_: Exception) { false }
        }
    }

    private fun sameCommunicationDevice(
        current: AudioDeviceInfo?,
        sink: AudioDeviceInfo,
        input: AudioDeviceInfo,
    ): Boolean {
        if (current == null) return false
        if (current.id == sink.id) return true
        if (current.type != sink.type && current.type != input.type) return false
        return try {
            val currentAddress = deviceAddress(current)
            val sinkAddress = deviceAddress(sink)
            when {
                currentAddress.isNotEmpty() && sinkAddress.isNotEmpty() -> currentAddress == sinkAddress
                else -> current.productName?.toString() == sink.productName?.toString()
            }
        } catch (_: Exception) {
            current.type == sink.type
        }
    }

    private fun deviceAddress(device: AudioDeviceInfo): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try { device.address.orEmpty() } catch (_: Exception) { "" }
        } else {
            ""
        }
}
