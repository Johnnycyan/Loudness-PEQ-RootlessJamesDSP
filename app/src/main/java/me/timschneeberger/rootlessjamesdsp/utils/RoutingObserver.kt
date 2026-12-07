package me.timschneeberger.rootlessjamesdsp.utils

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import androidx.core.content.getSystemService
import androidx.mediarouter.media.MediaControlIntent
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver.DeviceGroup.Companion.usesSingleProfile
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import kotlin.properties.Delegates


class RoutingObserver(val context: Context) : MediaRouter.Callback(), KoinComponent,
    SharedPreferences.OnSharedPreferenceChangeListener {

    private val callbacks = mutableListOf<RoutingChangedCallback>()
    private val router by lazy { MediaRouter.getInstance(context) }
    private val audioManager by lazy { context.getSystemService<AudioManager>()!! }
    private val handler = Handler(Looper.getMainLooper())
    private val prefs: Preferences.App by inject()

    var currentDevice by Delegates.observable<Device?>(null) { _, old, new ->
        if (old?.id != new?.id || old?.name != new?.name)
            callbacks.forEach { it.onRoutingDeviceChanged(new) }
    }

    /*
     * The output device is resolved from AudioManager, not from MediaRouter routes.
     * MediaRouter only exposes generic system routes. On newer Android versions the
     * Bluetooth device can be the default route itself, so matching route kinds to
     * AudioDeviceInfo types misclassified some Bluetooth sinks (car adapters, for
     * example) and they never became a device. MediaRouter stays only as a change
     * trigger: picking another output without connecting or disconnecting a device
     * fires no AudioDeviceCallback.
     */
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = scheduleRefresh()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = scheduleRefresh()
    }

    private val refreshRunnable = Runnable { refresh() }

    private fun scheduleRefresh() {
        refresh()
        // The audio policy moves the media route shortly after a port appears
        handler.removeCallbacks(refreshRunnable)
        handler.postDelayed(refreshRunnable, ROUTE_SETTLE_DELAY_MS)
    }

    private fun refresh() {
        // During calls the media attributes may resolve to the earpiece; keep the media device
        if (audioManager.mode != AudioManager.MODE_NORMAL)
            return

        currentDevice = findMediaOutput(audioManager)?.let { info ->
            val group = DeviceGroup.from(info.type)
            val address = info.address ?: ""
            val productName = info.productName?.toString() ?: ""
            Device(
                // Prefer the name the user gave the device in Android's Bluetooth settings
                if (group == DeviceGroup.BLUETOOTH)
                    bondedBluetoothNames(context)[bluetoothIdFor(address)] ?: productName
                else
                    productName,
                address,
                group
            )
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when(key) {
            context.getString(R.string.key_device_profiles_enable) -> {
                if(prefs.get<Boolean>(R.string.key_device_profiles_enable))
                    retrigger()
            }
        }
    }

    override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) = scheduleRefresh()
    override fun onRouteUnselected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) = scheduleRefresh()
    override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = scheduleRefresh()
    override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = scheduleRefresh()

    fun retrigger() {
        callbacks.forEach { callback -> currentDevice?.let(callback::onRoutingDeviceChanged) }
    }

    fun registerOnRoutingChangeListener(callback: RoutingChangedCallback) {
        if (callbacks.isEmpty()) {
            prefs.registerOnSharedPreferenceChangeListener(this)
            router.addCallback(
                MediaRouteSelector.Builder()
                    .addControlCategory(MediaControlIntent.CATEGORY_LIVE_AUDIO)
                    .build(),
                this,
                0
            )
            audioManager.registerAudioDeviceCallback(deviceCallback, handler)
            refresh()
        }
        callbacks.add(callback)
        currentDevice?.let(callback::onRoutingDeviceChanged)
    }

    fun unregisterOnRoutingChangeListener(callback: RoutingChangedCallback) {
        callbacks.remove(callback)

        if (callbacks.isEmpty()) {
            prefs.unregisterOnSharedPreferenceChangeListener(this)
            router.removeCallback(this)
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
            handler.removeCallbacks(refreshRunnable)
        }
    }

    interface RoutingChangedCallback {
        fun onRoutingDeviceChanged(device: Device?)
    }

    inner class Device(
        private val productName: String,
        private val address: String,
        val group: DeviceGroup,
    ) {
        init {
            // Log unexpected events
            if(!group.usesSingleProfile() && !hasProductName()) {
                Timber.e(IllegalStateException("Device has no valid product name: $this"))
            }
        }

        val id: String
            get() = idFor(group, productName, address)
        val name: String
            // If single profile, only use generic name
            get() = if(group.usesSingleProfile())
                context.getString(group.nameRes)
            // If Bluetooth device without address, resort to single profile
            else if((group == DeviceGroup.BLUETOOTH && address.isBlank()))
                "${context.getString(group.nameRes)} (${context.getString(R.string.group_unknown)})"
            else {
                "${if(hasProductName()) productName else address} (${context.getString(group.nameRes)})".let {
                    // Cleanup USB driver name prefix
                    if(group == DeviceGroup.USB)
                        it.replace("USB-Audio - ", "")
                    else
                        it
                }
            }


        override fun toString() = "Device(id=$id, group=$group, name='$name', productName='$productName', address='$address')"
        private fun hasProductName(): Boolean {
            // Special case: you can connect two phones of the same model name via bluetooth
            return (productName != Build.MODEL || group == DeviceGroup.BLUETOOTH) && productName.isNotEmpty()
        }
    }

    enum class DeviceGroup(@StringRes val nameRes: Int) {
        /* WARNING: Names of existing enum members are used as stable ids and must not be changed */
        ANALOG(R.string.group_wired_headphones),
        BLUETOOTH(R.string.group_bluetooth),
        HDMI(R.string.group_hdmi),
        SPEAKER(R.string.group_speaker),
        USB(R.string.group_usb),
        OTHER(R.string.group_unknown);

        companion object {
            fun DeviceGroup.usesSingleProfile() = this == ANALOG || this == SPEAKER || this == OTHER

            fun from(type: Int) = when (type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> SPEAKER
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_LINE_ANALOG,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> ANALOG
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_HEARING_AID,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_BLE_BROADCAST -> BLUETOOTH
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY,
                AudioDeviceInfo.TYPE_USB_HEADSET -> USB
                AudioDeviceInfo.TYPE_HDMI_ARC,
                AudioDeviceInfo.TYPE_HDMI_EARC,
                AudioDeviceInfo.TYPE_HDMI -> HDMI
                else -> OTHER
            }
        }
    }

    companion object {
        private const val ROUTE_SETTLE_DELAY_MS = 750L
        private const val ANONYMIZED_PREFIX = "XX:XX:XX:XX"
        private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

        private val MEDIA_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        // Fallback order below Android 13, following the default media routing policy.
        // SCO is left out: it carries calls, not media.
        private val FALLBACK_PRIORITY = intArrayOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_HDMI,
            AudioDeviceInfo.TYPE_HDMI_ARC,
            AudioDeviceInfo.TYPE_HDMI_EARC,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        )

        /** The output device media playback is routed to right now. */
        fun findMediaOutput(audioManager: AudioManager): AudioDeviceInfo? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Skip virtual outputs: with privileged capture the AudioPolicy loopback
                // routes media to a remote submix, not to the physical device
                audioManager.getAudioDevicesForAttributes(MEDIA_ATTRIBUTES)
                    .firstOrNull { DeviceGroup.from(it.type) != DeviceGroup.OTHER }
                    ?.let { return it }
            }
            val sinks = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(AudioDeviceInfo::isSink)
            return sinks
                .filter { it.type in FALLBACK_PRIORITY }
                .minByOrNull { FALLBACK_PRIORITY.indexOf(it.type) }
        }

        /** Profile ids of all connected Bluetooth audio outputs. */
        fun connectedBluetoothIds(audioManager: AudioManager): Set<String> =
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter { it.isSink && DeviceGroup.from(it.type) == DeviceGroup.BLUETOOTH }
                .map { bluetoothIdFor(it.address ?: "") }
                .toSet()

        /**
         * Display names of paired devices by profile id: the alias set in Android's
         * Bluetooth settings, else the device's own name. Empty without BLUETOOTH_CONNECT.
         */
        @SuppressLint("MissingPermission")
        fun bondedBluetoothNames(context: Context): Map<String, String> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                return emptyMap()
            return try {
                context.getSystemService<BluetoothManager>()?.adapter?.bondedDevices
                    ?.associate { device ->
                        val alias = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) device.alias else null
                        bluetoothIdFor(device.address) to (alias ?: device.name ?: device.address)
                    } ?: emptyMap()
            } catch (ex: SecurityException) {
                Timber.w(ex)
                emptyMap()
            }
        }

        fun bluetoothIdFor(address: String) =idFor(DeviceGroup.BLUETOOTH, "", address)

        fun idFor(group: DeviceGroup, productName: String, address: String): String =
            if (group.usesSingleProfile())
                group.name.lowercase()
            else {
                val key = if (group == DeviceGroup.BLUETOOTH) normalizeBluetoothAddress(address) else productName
                "${group.name.lowercase()}_${key.lowercase().sanitize()}"
            }

        /**
         * Android 14+ anonymizes Bluetooth addresses (XX:XX:XX:XX:AB:CD) for apps without
         * BLUETOOTH_CONNECT. Always use that form there, so granting the permission does
         * not change the ids of devices that are already known.
         */
        private fun normalizeBluetoothAddress(address: String): String =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && MAC_REGEX.matches(address))
                ANONYMIZED_PREFIX + address.substring(ANONYMIZED_PREFIX.length)
            else
                address

        private fun String.sanitize() = this.replace("[ \\;/:*?\"<>|&']".toRegex(),"_")
    }
}
