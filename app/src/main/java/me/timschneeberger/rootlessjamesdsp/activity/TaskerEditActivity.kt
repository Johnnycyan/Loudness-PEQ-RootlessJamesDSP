package me.timschneeberger.rootlessjamesdsp.activity

import android.content.Intent
import android.os.Bundle
import android.view.ContextThemeWrapper
import androidx.annotation.StringRes
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.DevicePresetManager
import me.timschneeberger.rootlessjamesdsp.utils.TaskerPlugin
import me.timschneeberger.rootlessjamesdsp.utils.TaskerPlugin.Action
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import org.koin.android.ext.android.inject

/**
 * Configuration screen Tasker opens for the "JamesDSP setting" plugin action.
 * A chain of choice dialogs builds the plugin bundle.
 */
class TaskerEditActivity : BaseActivity() {
    override val disableAppTheme: Boolean = true

    private val devicePresetManager: DevicePresetManager by inject()
    private val dialogContext by lazy { ContextThemeWrapper(this, R.style.Theme_RootlessJamesDSP) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        if (savedInstanceState == null)
            chooseAction()
    }

    private fun chooseAction() {
        val actions = Action.entries
        choose(R.string.tasker_select_action, actions.map { getString(it.labelRes) }) { index ->
            when (val action = actions[index]) {
                Action.PRESET -> choosePreset()
                Action.EFFECT -> chooseEffect()
                Action.PROCESSING_MODE -> chooseProcessingMode()
                else -> chooseSwitch { value -> done(TaskerPlugin.bundleOf(action, value)) }
            }
        }
    }

    private fun choosePreset() {
        val presets = devicePresetManager.listAvailablePresets()
        if (presets.isEmpty()) {
            toast(R.string.tasker_no_presets)
            finish()
            return
        }
        choose(R.string.tasker_select_preset, presets.map { it.removeSuffix(".tar") }) { index ->
            done(TaskerPlugin.bundleOf(Action.PRESET, presets[index]))
        }
    }

    private fun chooseEffect() {
        val effects = TaskerPlugin.effects
        choose(R.string.tasker_select_effect, effects.map { getString(it.titleRes) }) { index ->
            val effect = effects[index]
            chooseSwitch { value ->
                done(TaskerPlugin.bundleOf(Action.EFFECT, value, effect.namespace, getString(effect.keyRes)))
            }
        }
    }

    private fun chooseProcessingMode() {
        val values = resources.getStringArray(R.array.processing_modes_values)
        choose(R.string.tasker_select_value, resources.getStringArray(R.array.processing_modes).toList()) { index ->
            done(TaskerPlugin.bundleOf(Action.PROCESSING_MODE, values[index]))
        }
    }

    private fun chooseSwitch(onChosen: (String) -> Unit) {
        val values = listOf(TaskerPlugin.VALUE_ON, TaskerPlugin.VALUE_OFF, TaskerPlugin.VALUE_TOGGLE)
        choose(R.string.tasker_select_value, values.map { TaskerPlugin.switchLabel(this, it) }) { index ->
            onChosen(values[index])
        }
    }

    private fun choose(@StringRes title: Int, items: List<CharSequence>, onChosen: (Int) -> Unit) {
        MaterialAlertDialogBuilder(dialogContext)
            .setTitle(title)
            .setItems(items.toTypedArray()) { _, which -> onChosen(which) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun done(bundle: Bundle) {
        setResult(RESULT_OK, Intent().apply {
            putExtra(TaskerPlugin.EXTRA_BUNDLE, bundle)
            putExtra(TaskerPlugin.EXTRA_STRING_BLURB, TaskerPlugin.blurb(this@TaskerEditActivity, bundle))
        })
        finish()
    }
}
