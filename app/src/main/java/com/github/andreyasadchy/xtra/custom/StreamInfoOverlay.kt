package com.github.andreyasadchy.xtra.custom

import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import com.github.andreyasadchy.xtra.R
import com.github.andreyasadchy.xtra.ui.main.MainActivity
import com.github.andreyasadchy.xtra.ui.player.BasePlaybackService
import com.github.andreyasadchy.xtra.ui.player.PlayerFragment
import com.github.andreyasadchy.xtra.util.prefs

/**
 * Xtra5s custom: persistent viewer count and uptime on live streams (full-size, landscape), at
 * the bottom left - in the black bar under the video when there is one, else in the video's
 * corner. Settings > Player > Stream info under video: Viewer count, Uptime (each on / off) and
 * the opacity while idle. It shows while the controls are hidden and fades out as they appear
 * (they have their own viewer count and uptime, and buttons in that spot). Values come from the
 * controls' own viewer count and uptime, so they match them.
 */
object StreamInfoOverlay {

    const val PREF_VIEWERS = "xtra5s_info_viewers"
    const val PREF_UPTIME = "xtra5s_info_uptime"
    const val PREF_FADED_OPACITY = "xtra5s_info_faded_opacity"
    private const val TICK_MS = 1000L

    /** "03:12" for an uptime in milliseconds (hours can go past 99). */
    internal fun uptime(ms: Long): String {
        val minutes = (ms / 60_000).coerceAtLeast(0)
        return "%02d:%02d".format(minutes / 60, minutes % 60)
    }

    internal fun line(viewers: String?, uptime: String?): String? {
        val parts = listOfNotNull(viewers?.takeIf { it.isNotBlank() }?.let { "👁 $it" }, uptime?.let { "⏱ $it" })
        return if (parts.isEmpty()) null else parts.joinToString("   ·   ")
    }

    fun register(activity: MainActivity) {
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(object : FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
                if (f is PlayerFragment) attach(f, v)
            }
        }, true)
    }

    private fun attach(player: PlayerFragment, view: View) {
        val container = view.findViewById<FrameLayout>(R.id.playerLayout) ?: return
        val controls = view.findViewById<View>(R.id.playerControls) ?: return
        if (container.findViewWithTag<View>("xtra5s_stream_info") != null) return
        val context = view.context
        val dp = context.resources.displayMetrics.density
        val text = TextView(context).apply {
            tag = "xtra5s_stream_info"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setShadowLayer(3f, 0f, 0f, 0x99000000.toInt())
            setSingleLine()
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        container.addView(text, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            leftMargin = (10 * dp).toInt()
        })
        val handler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                if (!container.isAttachedToWindow) return
                update(player, container, controls, text)
                handler.postDelayed(this, TICK_MS)
            }
        }
        container.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { handler.removeCallbacks(tick); handler.post(tick) }
            override fun onViewDetachedFromWindow(v: View) = handler.removeCallbacks(tick)
        })
        if (container.isAttachedToWindow) handler.post(tick)
        container.viewTreeObserver.addOnGlobalLayoutListener { if (text.isVisible) place(container, text) }
        // Fades out as the controls fade in, frame by frame.
        container.viewTreeObserver.addOnPreDrawListener {
            if (text.isVisible) applyAlpha(controls, text)
            true
        }
    }

    private fun update(player: PlayerFragment, container: FrameLayout, controls: View, text: TextView) {
        val view = player.view ?: return
        val prefs = container.context.prefs()
        val wantViewers = prefs.getBoolean(PREF_VIEWERS, false)
        val wantUptime = prefs.getBoolean(PREF_UPTIME, false)
        val state = if (player.isAdded) player.xtra5PlayerState() else null
        val show = (wantViewers || wantUptime) && state != null && state.isMaximized && player.isResumed &&
            state.type == BasePlaybackService.STREAM &&
            container.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val viewers = if (wantViewers && view.findViewById<View>(R.id.viewersLayout)?.isVisible == true)
            view.findViewById<TextView>(R.id.viewersText)?.text?.toString() else null
        val uptime = if (wantUptime && view.findViewById<View>(R.id.uptimeLayout)?.isVisible == true)
            view.findViewById<Chronometer>(R.id.uptimeTimer)?.let { uptime(SystemClock.elapsedRealtime() - it.base) } else null
        val line = if (show) line(viewers, uptime) else null
        if (line == null) {
            text.visibility = View.GONE
            return
        }
        if (text.text.toString() != line) text.text = line
        if (!text.isVisible) {
            text.visibility = View.VISIBLE
            applyAlpha(controls, text)
        }
        place(container, text)
    }

    /** In the black bar under the video if it fits, else just inside the video's bottom corner. */
    private fun place(container: FrameLayout, text: TextView) {
        val video = container.findViewById<View>(R.id.aspectRatioFrameLayout) ?: return
        if (text.height == 0 || video.height == 0) return
        val dp = container.resources.displayMetrics.density
        val bar = container.height - video.bottom
        val top = if (bar >= text.height + (4 * dp).toInt()) video.bottom + (bar - text.height) / 2
        else (video.bottom - text.height - (8 * dp).toInt()).coerceAtLeast(0)
        (text.layoutParams as? FrameLayout.LayoutParams)?.let {
            if (it.topMargin != top) {
                it.topMargin = top
                text.layoutParams = it
            }
        }
    }

    private fun applyAlpha(controls: View, text: TextView) {
        val shown = if (controls.isVisible) controls.alpha.coerceIn(0f, 1f) else 0f
        val idle = text.context.prefs().getInt(PREF_FADED_OPACITY, 60).coerceIn(0, 100) / 100f
        val alpha = idle * (1f - shown)
        if (text.alpha != alpha) text.alpha = alpha
    }
}
