package me.timschneeberger.rootlessjamesdsp.utils

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import androidx.core.content.getSystemService
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber

/**
 * Starts and stops rootless processing from Bluetooth connection changes.
 *
 * Processing should run while a selected Bluetooth audio device is connected, or, if
 * [NO_DEVICE] is selected, while no Bluetooth audio device is connected. The engine is
 * switched only when that wanted state changes, so a manual start or stop holds until
 * the next relevant connection change.
 *
 * Starting from the background needs a mode without the MediaProjection consent dialog:
 * privileged capture (Shizuku) or Direct mode.
 */
object BluetoothAutoPower : KoinComponent {
    /** Selection value meaning "no Bluetooth audio device connected". */
    const val NO_DEVICE = "__no_bluetooth_device__"

    private const val POLL_INTERVAL_MS = 500L
    private const val CONNECT_TIMEOUT_MS = 8000L
    private const val DISCONNECT_SETTLE_MS = 500L

    private val prefsApp: Preferences.App by inject()
    private val prefsVar: Preferences.Var by inject()
    private val mutex = Mutex()

    val isSupported get() = isRootless() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun hasBluetoothPermission(context: Context) =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun selectedDevices(): Set<String> =
        prefsApp.preferences.getStringSet(prefsApp.context.getString(R.string.key_bt_autopower_devices), null)
            ?: emptySet()

    fun canStartInBackground(): Boolean =
        prefsApp.get<Boolean>(R.string.key_privileged_loopback) ||
            prefsApp.get<String>(R.string.key_processing_mode).toIntOrNull() == 2 // ProcessingMode.DIRECT

    /**
     * @param connectedAddress address of a device that just connected; waits for its audio output to appear
     * @param fromSettings the rule was just changed by the user: only start, never stop
     */
    suspend fun evaluate(context: Context, connectedAddress: String?, fromSettings: Boolean = false) =
        // One connection fires several broadcasts (ACL, A2DP, headset); never decide twice at once
        mutex.withLock { evaluateLocked(context, connectedAddress, fromSettings) }

    private suspend fun evaluateLocked(context: Context, connectedAddress: String?, fromSettings: Boolean) {
        if (!isSupported || !prefsApp.get<Boolean>(R.string.key_bt_autopower_enable))
            return

        val audioManager = context.getSystemService<AudioManager>() ?: return
        var connected = RoutingObserver.connectedBluetoothIds(audioManager)

        if (connectedAddress != null) {
            // The ACL link comes up before the audio profile; wait for the audio output
            val target = RoutingObserver.bluetoothIdFor(connectedAddress)
            var waited = 0L
            while (target !in connected && waited < CONNECT_TIMEOUT_MS) {
                delay(POLL_INTERVAL_MS)
                waited += POLL_INTERVAL_MS
                connected = RoutingObserver.connectedBluetoothIds(audioManager)
            }
        } else if (!fromSettings) {
            delay(DISCONNECT_SETTLE_MS)
            connected = RoutingObserver.connectedBluetoothIds(audioManager)
        }

        val selected = selectedDevices()
        val wanted = isWanted(connected, selected)
        val lastWanted = prefsVar.get<Boolean>(R.string.key_bt_autopower_last_state)
        prefsVar.set(R.string.key_bt_autopower_last_state, wanted)

        val running = BaseAudioProcessorService.activeServices > 0
        Timber.d("evaluate: connected=$connected selected=$selected wanted=$wanted last=$lastWanted running=$running")

        if (fromSettings) {
            if (wanted && !running) start(context)
            return
        }
        if (wanted == lastWanted)
            return

        when {
            wanted && !running -> start(context)
            !wanted && running -> RootlessAudioProcessorService.stop(context)
        }
    }

    private fun isWanted(connected: Set<String>, selected: Set<String>) =
        connected.any { it in selected } || (connected.isEmpty() && NO_DEVICE in selected)

    /**
     * Call at boot. Nothing runs yet, so the state remembered from before the reboot is reset:
     * a trigger device that connects later is then seen as a change and starts processing.
     *
     * @return whether processing is wanted for the devices connected right now,
     *         or null if auto start/stop is off and the boot settings decide alone
     */
    fun onBoot(context: Context): Boolean? {
        prefsVar.set(R.string.key_bt_autopower_last_state, false)
        if (!isSupported || !prefsApp.get<Boolean>(R.string.key_bt_autopower_enable))
            return null
        val audioManager = context.getSystemService<AudioManager>() ?: return null
        val connected = RoutingObserver.connectedBluetoothIds(audioManager)
        return isWanted(connected, selectedDevices()).also {
            Timber.d("onBoot: connected=$connected wanted=$it")
        }
    }

    private fun start(context: Context) {
        if (!canStartInBackground()) {
            Timber.w("Auto start skipped: needs privileged capture or Direct mode")
            return
        }
        RootlessAudioProcessorService.start(context, null)
    }
}
