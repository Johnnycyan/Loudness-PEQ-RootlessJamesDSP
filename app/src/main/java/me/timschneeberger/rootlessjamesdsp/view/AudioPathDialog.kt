package me.timschneeberger.rootlessjamesdsp.view

import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.interop.AudioProfile
import me.timschneeberger.rootlessjamesdsp.interop.AudioProfile.Group
import me.timschneeberger.rootlessjamesdsp.service.AudioPathSnapshot
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService

/**
 * Live audio path diagnostics: sources, formats, latency per stage and the effect
 * chain in processing order with per-effect CPU time. Profiling runs only while
 * the dialog is shown and refreshes once a second.
 */
class AudioPathDialog(
    private val context: Context,
    private val serviceProvider: () -> RootlessAudioProcessorService?,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val pad = dp(20)
        setPadding(pad, dp(8), pad, dp(8))
    }
    private var dialog: AlertDialog? = null
    private var profilingService: RootlessAudioProcessorService? = null

    // The snapshot reads `dumpsys audio`, a blocking binder call: keep it off the UI thread
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()

    private val refresh = object : Runnable {
        override fun run() {
            val service = ensureProfiling()
            worker.execute {
                val snapshot = runCatching { service?.audioPathSnapshot() }.getOrNull()
                handler.post {
                    if (dialog?.isShowing != true) return@post
                    render(snapshot)
                    handler.postDelayed(this, REFRESH_MS)
                }
            }
        }
    }

    fun show() {
        dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.audio_path_title)
            .setView(ScrollView(context).apply { addView(content) })
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { stop() }
            .show()
        renderWaiting()
        // First window needs a moment to fill before the numbers mean anything
        handler.postDelayed(refresh, FIRST_REFRESH_MS)
    }

    private fun stop() {
        handler.removeCallbacks(refresh)
        worker.shutdown()
        profilingService?.setPathProfiling(false)
        profilingService = null
    }

    private fun ensureProfiling(): RootlessAudioProcessorService? {
        val service = serviceProvider()
        if (service !== profilingService) {
            profilingService?.setPathProfiling(false)
            service?.setPathProfiling(true)
            profilingService = service
        }
        return service
    }

    private fun renderWaiting() {
        content.removeAllViews()
        val service = ensureProfiling()
        content.addView(body(context.getString(
            if (service == null) R.string.audio_path_not_running else R.string.audio_path_measuring
        )))
    }

    private fun render(snapshot: AudioPathSnapshot?) {
        content.removeAllViews()
        if (snapshot == null) {
            content.addView(body(context.getString(R.string.audio_path_not_running)))
            return
        }

        section(R.string.audio_path_section_source)
        if (snapshot.sources.isEmpty())
            content.addView(body(context.getString(R.string.audio_path_no_sources), secondary = true))
        snapshot.sources.forEach { src ->
            row(src.label, listOfNotNull(
                src.usage,
                src.sampleRate.takeIf { it > 0 }?.let { "$it Hz" },
            ).joinToString(" · "))
        }

        section(R.string.audio_path_section_capture)
        row(context.getString(R.string.audio_path_method), context.getString(
            if (snapshot.privilegedCapture) R.string.audio_path_method_privileged
            else R.string.audio_path_method_projection
        ))
        row(context.getString(R.string.audio_path_format), format(snapshot.input))
        row(context.getString(R.string.audio_path_block), "%d frames (%.1f ms)".format(
            snapshot.blockFrames, snapshot.latency.captureBlockMs
        ))

        section(R.string.audio_path_section_processing)
        row(context.getString(R.string.audio_path_mode), snapshot.processingMode)
        row(context.getString(R.string.audio_path_format), format(snapshot.dsp))

        section(R.string.audio_path_section_output)
        row(context.getString(R.string.audio_path_format), format(snapshot.output))
        row(context.getString(R.string.audio_path_device), snapshot.outputDevice ?: "—")
        row(context.getString(R.string.audio_path_track), snapshot.outputPerformanceMode)
        row(context.getString(R.string.audio_path_track_buffer), "%d frames (%.0f ms)".format(
            snapshot.trackBufferFrames, snapshot.trackBufferFrames * 1000.0 / snapshot.output.sampleRate
        ))
        row(context.getString(R.string.audio_path_underruns), snapshot.trackUnderruns.toString())

        section(R.string.audio_path_section_latency)
        val l = snapshot.latency
        row(context.getString(R.string.audio_path_lat_capture), ms(l.captureBlockMs))
        l.inputQueueMs?.let { row(context.getString(R.string.audio_path_lat_input_queue), ms(it)) }
        row(context.getString(R.string.audio_path_lat_processing), l.processingMs?.let(::ms) ?: "—")
        row(context.getString(R.string.audio_path_lat_effects), ms(l.effectsMs))
        l.outputQueueMs?.let { queued ->
            row(context.getString(R.string.audio_path_lat_output_queue), ms(queued) +
                (l.outputQueueTargetMs?.let { " (target ${ms(it)})" } ?: ""))
        }
        row(context.getString(R.string.audio_path_lat_device), l.mixerDeviceMs?.let(::ms) ?: "—")
        row(context.getString(R.string.audio_path_lat_total), ms(l.totalMs), bold = true)
        content.addView(body(context.getString(R.string.audio_path_lat_note), secondary = true, small = true))

        section(R.string.audio_path_section_chain)
        val profile = snapshot.profile
        if (profile == null || profile.blocks == 0L) {
            content.addView(body(context.getString(R.string.audio_path_measuring), secondary = true))
            return
        }
        content.addView(body(context.getString(R.string.audio_path_chain_header, profile.blockUs / 1000.0),
            secondary = true, small = true))
        effectHeader()
        var index = 1
        AudioProfile.Stage.entries.filter { it.group != Group.TOTAL }.forEach { stage ->
            val t = profile.timing(stage)
            val delay = when {
                stage == AudioProfile.Stage.GRAPHIC_EQ && t.enabled && profile.graphicEqDelayMs > 0 ->
                    ms(profile.graphicEqDelayMs)
                else -> ""
            }
            effectRow("${index++}. ${context.getString(stage.title)}", t, profile, delay)
        }
        profile.voiceIsolation?.let { vi ->
            val us = vi.inferenceMs * 1000.0
            effectRow(
                "${index}. ${context.getString(R.string.audio_path_stage_voice_isolation)}",
                AudioProfile.StageTiming(AudioProfile.Stage.NATIVE_TOTAL, true, us, us),
                profile, ms(vi.latencyMs.toDouble()),
                cpuOverride = if (vi.budgetMs > 0) vi.inferenceMs / vi.budgetMs * 100.0 else null,
            )
        }
        if (!profile.coreTimed)
            content.addView(body(context.getString(R.string.audio_path_core_untimed), secondary = true, small = true))

        val total = profile.timing(AudioProfile.Stage.NATIVE_TOTAL)
        val viUs = profile.voiceIsolation?.let { it.inferenceMs * 1000.0 } ?: 0.0
        val viPct = profile.voiceIsolation?.let { if (it.budgetMs > 0) it.inferenceMs / it.budgetMs * 100.0 else 0.0 } ?: 0.0
        content.addView(divider())
        effectRow(context.getString(R.string.audio_path_stage_core_total),
            profile.timing(AudioProfile.Stage.CORE_TOTAL), profile, "", bold = true)
        effectRow(context.getString(R.string.audio_path_total_all),
            total.copy(avgUs = total.avgUs + viUs, maxUs = total.maxUs + viUs), profile,
            ms(snapshot.latency.effectsMs), bold = true,
            cpuOverride = profile.cpuPercent(total.avgUs) + viPct)
        content.addView(body(context.getString(R.string.audio_path_chain_note), secondary = true, small = true))
    }

    // ---- view helpers ----

    private fun format(f: AudioPathSnapshot.Format) =
        "${f.sampleRate} Hz · ${f.encoding} · ${if (f.channels == 2) "stereo" else "${f.channels} ch"}"

    private fun ms(v: Double) = if (v < 10) "%.1f ms".format(v) else "%.0f ms".format(v)

    private fun section(title: Int) {
        content.addView(TextView(context).apply {
            text = context.getString(title)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(MaterialColors.getColor(content, androidx.appcompat.R.attr.colorPrimary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(14), 0, dp(4))
        })
    }

    private fun body(text: String, secondary: Boolean = false, small: Boolean = false) = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (small) 12f else 14f)
        if (secondary) setTextColor(MaterialColors.getColor(content, android.R.attr.textColorSecondary))
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun row(label: String, value: String, bold: Boolean = false) {
        content.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(2))
            addView(TextView(context).apply {
                text = label
                setTextColor(MaterialColors.getColor(content, android.R.attr.textColorSecondary))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.45f)
            })
            addView(TextView(context).apply {
                text = value
                if (bold) setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.55f)
            })
        })
    }

    private fun effectHeader() {
        content.addView(effectLine(
            listOf(
                context.getString(R.string.audio_path_col_effect),
                context.getString(R.string.audio_path_col_avg),
                context.getString(R.string.audio_path_col_max),
                context.getString(R.string.audio_path_col_cpu),
                context.getString(R.string.audio_path_col_delay),
            ),
            secondary = true, bold = true,
        ))
    }

    private fun effectRow(
        name: String,
        t: AudioProfile.StageTiming,
        profile: AudioProfile,
        delay: String,
        bold: Boolean = false,
        cpuOverride: Double? = null,
    ) {
        val cells = if (t.enabled) listOf(
            name,
            "%.0f".format(t.avgUs),
            "%.0f".format(t.maxUs),
            "%.1f%%".format(cpuOverride ?: profile.cpuPercent(t.avgUs)),
            delay,
        ) else listOf(name, context.getString(R.string.audio_path_off), "", "", "")
        content.addView(effectLine(cells, secondary = !t.enabled, bold = bold))
    }

    private fun effectLine(cells: List<String>, secondary: Boolean, bold: Boolean) =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(1), 0, dp(1))
            val weights = floatArrayOf(0.40f, 0.14f, 0.14f, 0.15f, 0.17f)
            cells.forEachIndexed { i, cell ->
                addView(TextView(context).apply {
                    text = cell
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    if (bold) setTypeface(typeface, Typeface.BOLD)
                    if (secondary) setTextColor(MaterialColors.getColor(content, android.R.attr.textColorSecondary))
                    gravity = if (i == 0) Gravity.START else Gravity.END
                    maxLines = 2
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weights[i])
                })
            }
        }

    private fun divider() = View(context).apply {
        setBackgroundColor(MaterialColors.getColor(content, com.google.android.material.R.attr.colorOutlineVariant))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(6); bottomMargin = dp(6)
        }
    }

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    private companion object {
        const val REFRESH_MS = 1000L
        const val FIRST_REFRESH_MS = 600L
    }
}
