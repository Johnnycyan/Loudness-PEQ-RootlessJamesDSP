package me.timschneeberger.rootlessjamesdsp.receiver

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.utils.BluetoothAutoPower
import timber.log.Timber

/**
 * Receives Bluetooth connection changes, also while the app is not running.
 * ACL broadcasts are exempt from the implicit broadcast limits, and Bluetooth
 * broadcasts allow starting a foreground service from the background.
 */
class BluetoothAutoPowerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val connected = when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> true
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> false
            ACTION_A2DP_STATE_CHANGED, ACTION_HEADSET_STATE_CHANGED ->
                intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_CONNECTED
            else -> return
        }

        val address = if (connected) {
            try {
                @Suppress("DEPRECATION")
                val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                else
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                device?.address
            } catch (ex: SecurityException) {
                Timber.w(ex)
                null
            }
        } else null

        Timber.d("onReceive: ${intent.action} connected=$connected")

        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                BluetoothAutoPower.evaluate(context.applicationContext, address)
            } catch (ex: Exception) {
                Timber.e(ex)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val ACTION_A2DP_STATE_CHANGED = "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED"
        private const val ACTION_HEADSET_STATE_CHANGED = "android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED"
    }
}
