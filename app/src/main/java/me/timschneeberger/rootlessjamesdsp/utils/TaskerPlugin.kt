package me.timschneeberger.rootlessjamesdsp.utils

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.annotation.StringRes
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.EngineUtils.toggleEnginePower
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber

/**
 * Tasker integration through the Locale plugin API, which Tasker, MacroDroid and
 * Automate all support. The edit activity stores one [Action] and its arguments in a
 * bundle; Tasker hands the bundle back to the fire receiver when a task runs it.
 */
object TaskerPlugin : KoinComponent {
    const val ACTION_EDIT_SETTING = "com.twofortyfouram.locale.intent.action.EDIT_SETTING"
    const val ACTION_FIRE_SETTING = "com.twofortyfouram.locale.intent.action.FIRE_SETTING"
    const val EXTRA_BUNDLE = "com.twofortyfouram.locale.intent.extra.BUNDLE"
    const val EXTRA_STRING_BLURB = "com.twofortyfouram.locale.intent.extra.BLURB"

    private const val KEY_ACTION = "jdsp_action"
    private const val KEY_VALUE = "jdsp_value"
    private const val KEY_NAMESPACE = "jdsp_namespace"
    private const val KEY_PREF = "jdsp_pref"

    const val VALUE_ON = "on"
    const val VALUE_OFF = "off"
    const val VALUE_TOGGLE = "toggle"

    private val prefsApp: Preferences.App by inject()
    private val devicePresetManager: DevicePresetManager by inject()

    enum class Action(@StringRes val labelRes: Int) {
        POWER(R.string.tasker_action_power),
        PRESET(R.string.tasker_action_preset),
        EFFECT(R.string.tasker_action_effect),
        PRIVILEGED_CAPTURE(R.string.tasker_action_privileged_capture),
        PROCESSING_MODE(R.string.tasker_action_processing_mode),
        BT_AUTOPOWER(R.string.tasker_action_bt_autopower),
        DEVICE_PROFILES(R.string.tasker_action_device_profiles),
    }

    /** Main-screen effects: title, preference namespace, enable key. */
    class Effect(@StringRes val titleRes: Int, val namespace: String, @StringRes val keyRes: Int)

    val effects = listOf(
        Effect(R.string.output_control_header, Constants.PREF_OUTPUT, R.string.key_output_control_enable),
        Effect(R.string.compander_enable, Constants.PREF_COMPANDER, R.string.key_compander_enable),
        Effect(R.string.bass_enable, Constants.PREF_BASS, R.string.key_bass_enable),
        Effect(R.string.eq_enable, Constants.PREF_EQ, R.string.key_eq_enable),
        Effect(R.string.peq_enable, Constants.PREF_PEQ, R.string.key_peq_enable),
        Effect(R.string.dyneq_title, Constants.PREF_DYNAMICEQ, R.string.key_dynamiceq_enable),
        Effect(R.string.noisecomp_enable, Constants.PREF_NOISECOMP, R.string.key_noisecomp_enable),
        Effect(R.string.squig_enable, Constants.PREF_SQUIG, R.string.key_squig_enable),
        Effect(R.string.geq_enable, Constants.PREF_GEQ, R.string.key_geq_enable),
        Effect(R.string.ddc_enable, Constants.PREF_DDC, R.string.key_ddc_enable),
        Effect(R.string.convolver_enable, Constants.PREF_CONVOLVER, R.string.key_convolver_enable),
        Effect(R.string.liveprog_enable, Constants.PREF_LIVEPROG, R.string.key_liveprog_enable),
        Effect(R.string.tube_enable, Constants.PREF_TUBE, R.string.key_tube_enable),
        Effect(R.string.harmonic_expander_enable, Constants.PREF_HARMONIC_EXPANDER, R.string.key_harmonic_expander_enable),
        Effect(R.string.subharmonic_expander_enable, Constants.PREF_SUBHARMONIC_EXPANDER, R.string.key_subharmonic_expander_enable),
        Effect(R.string.stereowide_enable, Constants.PREF_STEREOWIDE, R.string.key_stereowide_enable),
        Effect(R.string.crossfeed_enable, Constants.PREF_CROSSFEED, R.string.key_crossfeed_enable),
        Effect(R.string.reverb_enable, Constants.PREF_REVERB, R.string.key_reverb_enable),
        Effect(R.string.loudness_enable, Constants.PREF_LOUDNESS, R.string.key_loudness_enable),
        Effect(R.string.fetcomp_enable, Constants.PREF_FETCOMP, R.string.key_fetcomp_enable),
        Effect(R.string.clarity_enable, Constants.PREF_CLARITY, R.string.key_clarity_enable),
        Effect(R.string.fieldsurround_enable, Constants.PREF_FIELDSURROUND, R.string.key_fieldsurround_enable),
        Effect(R.string.agc_enable, Constants.PREF_AGC, R.string.key_agc_enable),
        Effect(R.string.cure_enable, Constants.PREF_CURE, R.string.key_cure_enable),
        Effect(R.string.tape_enable, Constants.PREF_TAPE, R.string.key_tape_enable),
        Effect(R.string.voice_isolation_enable, Constants.PREF_VOICE_ISOLATION, R.string.key_voice_isolation_enable),
    )

    fun bundleOf(action: Action, value: String, namespace: String? = null, prefKey: String? = null) = Bundle().apply {
        putString(KEY_ACTION, action.name)
        putString(KEY_VALUE, value)
        namespace?.let { putString(KEY_NAMESPACE, it) }
        prefKey?.let { putString(KEY_PREF, it) }
    }

    private fun Bundle.action() = getString(KEY_ACTION)?.let { name -> Action.entries.firstOrNull { it.name == name } }

    fun blurb(context: Context, bundle: Bundle): String {
        val action = bundle.action() ?: return ""
        val value = bundle.getString(KEY_VALUE) ?: ""
        val shownValue = when (action) {
            Action.PRESET -> value.removeSuffix(".tar")
            Action.PROCESSING_MODE -> processingModeLabel(context, value)
            else -> switchLabel(context, value)
        }
        val title = if (action == Action.EFFECT)
            effects.firstOrNull { context.getString(it.keyRes) == bundle.getString(KEY_PREF) }
                ?.let { context.getString(it.titleRes) } ?: bundle.getString(KEY_PREF)
        else
            context.getString(action.labelRes)
        return "$title: $shownValue"
    }

    fun switchLabel(context: Context, value: String) = context.getString(
        when (value) {
            VALUE_ON -> R.string.tasker_value_on
            VALUE_OFF -> R.string.tasker_value_off
            else -> R.string.tasker_value_toggle
        }
    )

    fun processingModeLabel(context: Context, value: String): String {
        val values = context.resources.getStringArray(R.array.processing_modes_values)
        val labels = context.resources.getStringArray(R.array.processing_modes)
        return labels.getOrNull(values.indexOf(value)) ?: value
    }

    private fun resolve(value: String?, current: Boolean) = when (value) {
        VALUE_ON -> true
        VALUE_OFF -> false
        else -> !current
    }

    fun fire(context: Context, bundle: Bundle) {
        val action = bundle.action() ?: run {
            Timber.w("fire: unknown bundle $bundle")
            return
        }
        val value = bundle.getString(KEY_VALUE)
        Timber.d("fire: $action value=$value")

        when (action) {
            Action.POWER -> {
                val running = if (isRootless())
                    BaseAudioProcessorService.activeServices > 0
                else
                    prefsApp.get<Boolean>(R.string.key_powered_on)
                context.toggleEnginePower(resolve(value, running))
            }
            Action.PRESET -> value?.let(devicePresetManager::applyPreset)
            Action.EFFECT -> setEffect(context, bundle.getString(KEY_NAMESPACE), bundle.getString(KEY_PREF), value)
            Action.PRIVILEGED_CAPTURE -> toggleAppPref(R.string.key_privileged_loopback, value)
            Action.BT_AUTOPOWER -> toggleAppPref(R.string.key_bt_autopower_enable, value)
            Action.DEVICE_PROFILES -> toggleAppPref(R.string.key_device_profiles_enable, value)
            Action.PROCESSING_MODE -> {
                val allowed = context.resources.getStringArray(R.array.processing_modes_values)
                if (value in allowed)
                    prefsApp.set(R.string.key_processing_mode, value!!)
            }
        }
    }

    private fun toggleAppPref(@StringRes key: Int, value: String?) {
        prefsApp.set(key, resolve(value, prefsApp.get<Boolean>(key)))
    }

    @SuppressLint("ApplySharedPref", "DiscouragedApi")
    private fun setEffect(context: Context, namespace: String?, key: String?, value: String?) {
        // Only the enable switches listed above are accepted
        if (effects.none { it.namespace == namespace && context.getString(it.keyRes) == key })
            return

        val prefs = context.getSharedPreferences(namespace, Context.MODE_PRIVATE)
        val defaultRes = context.resources.getIdentifier("default_$key", "bool", context.packageName)
        val current = prefs.getBoolean(key, defaultRes != 0 && context.resources.getBoolean(defaultRes))
        prefs.edit().putBoolean(key, resolve(value, current)).commit()
        context.sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
    }
}
