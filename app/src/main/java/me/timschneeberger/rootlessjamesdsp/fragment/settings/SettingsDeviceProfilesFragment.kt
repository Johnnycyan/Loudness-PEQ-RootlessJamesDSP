package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.BluetoothAutoPower
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.DevicePresetManager
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import org.koin.android.ext.android.inject

class SettingsDeviceProfilesFragment : SettingsBaseFragment() {

    private val devicePresetManager: DevicePresetManager by inject()

    private val profilesInfo by lazy { findPreference<Preference>(getString(R.string.key_device_profiles_info)) }
    private val autoPowerEnable by lazy { findPreference<SwitchPreferenceCompat>(getString(R.string.key_bt_autopower_enable)) }
    private val autoPowerDevices by lazy { findPreference<MultiSelectListPreference>(getString(R.string.key_bt_autopower_devices)) }

    private val bluetoothPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            autoPowerEnable?.isChecked = true
            onAutoPowerRuleChanged()
        } else {
            context?.toast(R.string.bt_autopower_permission_denied)
        }
        refreshDeviceChoices()
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Constants.PREF_APP
        setPreferencesFromResource(R.xml.app_device_profiles_preferences, rootKey)

        profilesInfo?.setOnPreferenceClickListener {
            context?.showAlert(
                R.string.profiles_info_title,
                R.string.profiles_info_content
            )
            true
        }

        findPreference<PreferenceCategory>("bt_autopower_category")?.isVisible = BluetoothAutoPower.isSupported

        autoPowerEnable?.setOnPreferenceChangeListener { _, newValue ->
            val enable = newValue as Boolean
            if (enable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                !BluetoothAutoPower.hasBluetoothPermission(requireContext())) {
                // Switched on in the permission callback
                bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                return@setOnPreferenceChangeListener false
            }
            if (enable) view?.post { onAutoPowerRuleChanged() }
            true
        }

        autoPowerDevices?.setOnPreferenceChangeListener { _, _ ->
            view?.post { onAutoPowerRuleChanged() }
            true
        }
        autoPowerDevices?.setSummaryProvider { pref ->
            val list = pref as MultiSelectListPreference
            list.values
                .map { value -> list.findIndexOfValue(value).takeIf { it >= 0 }?.let { list.entries[it] } ?: value }
                .joinToString(", ")
                .ifEmpty { getString(R.string.bt_autopower_devices_none_selected) }
        }

        refreshDeviceChoices()
    }

    override fun onResume() {
        super.onResume()
        refreshDeviceChoices()
    }

    private fun onAutoPowerRuleChanged() {
        val ctx = context?.applicationContext ?: return
        lifecycleScope.launch {
            BluetoothAutoPower.evaluate(ctx, null, fromSettings = true)
        }
    }

    /** Paired devices (with permission) plus every Bluetooth output seen before, by profile id. */
    private fun refreshDeviceChoices() {
        val pref = autoPowerDevices ?: return
        val ctx = context ?: return
        val choices = linkedMapOf<String, String>()
        choices.putAll(RoutingObserver.bondedBluetoothNames(ctx))

        devicePresetManager.getAllDevices()
            .filter { it.group == RoutingObserver.DeviceGroup.BLUETOOTH.name }
            .forEach { choices.putIfAbsent(it.id, it.name) }

        // Keep selections whose device is not listed right now
        pref.values.filter { it != BluetoothAutoPower.NO_DEVICE && it !in choices }
            .forEach { choices[it] = it }

        val sorted = choices.entries.sortedBy { it.value.lowercase() }
        pref.entries = (listOf(getString(R.string.bt_autopower_no_device)) + sorted.map { it.value }).toTypedArray()
        pref.entryValues = (listOf(BluetoothAutoPower.NO_DEVICE) + sorted.map { it.key }).toTypedArray()
        // Re-render summary with the new entry names. Pass a copy: getValues() returns the
        // preference's own set, which setValues() clears first (and would persist as empty)
        pref.values = pref.values.toSet()
    }

    companion object {
        fun newInstance(): SettingsDeviceProfilesFragment {
            return SettingsDeviceProfilesFragment()
        }
    }
}
