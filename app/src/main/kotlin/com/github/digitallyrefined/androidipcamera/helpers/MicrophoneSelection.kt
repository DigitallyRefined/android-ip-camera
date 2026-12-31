package com.github.digitallyrefined.androidipcamera.helpers

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import java.util.Locale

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

    fun isMicrophoneType(type: Int, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        if (type == AudioDeviceInfo.TYPE_BUILTIN_MIC ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        ) {
            return true
        }
        return sdkInt >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET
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
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (sdkInt >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET) ->
                "Bluetooth microphone"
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

    /** Routes [record] to the saved microphone when one is available. */
    fun applyPreferredDevice(context: Context, record: AudioRecord): Boolean {
        val preferred = preferredDevice(context) ?: return false
        return try {
            record.setPreferredDevice(preferred)
        } catch (_: Exception) {
            false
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
