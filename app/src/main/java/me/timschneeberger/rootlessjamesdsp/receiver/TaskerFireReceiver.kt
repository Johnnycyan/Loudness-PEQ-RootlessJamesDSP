package me.timschneeberger.rootlessjamesdsp.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import me.timschneeberger.rootlessjamesdsp.utils.TaskerPlugin
import timber.log.Timber

/** Runs a plugin action configured in [me.timschneeberger.rootlessjamesdsp.activity.TaskerEditActivity]. */
class TaskerFireReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TaskerPlugin.ACTION_FIRE_SETTING)
            return

        val bundle = try {
            intent.getBundleExtra(TaskerPlugin.EXTRA_BUNDLE)
        } catch (ex: Exception) {
            // Malformed extras from another app
            Timber.w(ex)
            null
        } ?: return

        try {
            TaskerPlugin.fire(context, bundle)
        } catch (ex: Exception) {
            Timber.e(ex)
        }
    }
}
