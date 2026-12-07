package net.osmand.plus.plugins.nautical.ui

import android.app.Dialog
import android.graphics.Paint
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.fragment.app.Fragment
import net.osmand.plus.OsmandApplication
import net.osmand.plus.activities.MapActivity
import net.osmand.plus.plugins.nautical.NauticalPlugin

/**
 * Single place that applies the nautical night-vision treatment to windows
 * outside the map activity (bottom sheets, dialogs, the cockpit activity,
 * and fragments hosted by foreign activities such as My Places).
 *
 * Bottom sheets and dialogs live in their own window and therefore escape
 * the red color filter that NauticalUiOverlayManager applies to the map
 * activity decor view. Without this helper, opening any sheet at night
 * would blast bright white UI over dark-adapted eyes and reset screen
 * brightness.
 *
 * Uses the same red filter as the map layers and the same 0.2 screen
 * brightness as NauticalUiOverlayManager, so every nautical surface looks
 * identical in night vision mode.
 */
object NauticalNightWindowHelper {

    /**
     * Screen brightness used while night vision is active. Must match the
     * value applied to the map activity window by NauticalUiOverlayManager.
     */
    const val NIGHT_SCREEN_BRIGHTNESS = 0.2f

    /**
     * Applies or clears the night treatment on a dialog window.
     * Idempotent: safe to call in onStart and again after an in-dialog
     * night vision toggle.
     */
    fun applyToDialog(dialog: Dialog?) {
        val window = dialog?.window ?: return
        val app = dialog.context.applicationContext as? OsmandApplication ?: return
        applyToWindow(window, app)
    }

    /**
     * Applies or clears the night treatment on an arbitrary window.
     * Used for dialog windows and for the cockpit activity, which runs
     * outside the map activity window.
     */
    fun applyToWindow(window: Window?, app: OsmandApplication?) {
        if (window == null || app == null) return
        val decorView = window.decorView ?: return
        if (NauticalPlugin.isNightVision(app)) {
            val paint = Paint().apply {
                colorFilter = NauticalPlugin.NIGHT_VISION_FILTER
            }
            decorView.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
            val params = window.attributes
            params.screenBrightness = NIGHT_SCREEN_BRIGHTNESS
            window.attributes = params
        } else {
            clearWindow(window)
        }
    }

    /**
     * Applies or clears the night treatment on the window of the activity
     * that hosts the given fragment. Call from Fragment.onResume().
     *
     * Fragments hosted by the map activity are skipped: that window is
     * owned by NauticalUiOverlayManager, which re-applies the treatment
     * on every map refresh and would fight a second manager.
     */
    fun applyToFragmentHost(fragment: Fragment?) {
        if (fragment == null) return
        val activity = fragment.activity ?: return
        if (activity is MapActivity) return
        val app = activity.applicationContext as? OsmandApplication ?: return
        applyToWindow(activity.window, app)
    }

    /**
     * Unconditionally clears the night treatment from the window of the
     * activity that hosts the given fragment. Call from Fragment.onPause().
     *
     * Unlike applyToFragmentHost this clears even while night vision is
     * active, so a fragment leaving a foreign window (page swiped away,
     * activity receding) never leaves a red filter behind on a window
     * it no longer owns. The treatment is restored by the matching
     * onResume call of the fragment that becomes visible next.
     *
     * Fragments hosted by the map activity are skipped for the same
     * ownership reason as in applyToFragmentHost.
     */
    fun clearFromFragmentHost(fragment: Fragment?) {
        if (fragment == null) return
        val activity = fragment.activity ?: return
        if (activity is MapActivity) return
        clearWindow(activity.window)
    }

    private fun clearWindow(window: Window?) {
        if (window == null) return
        val decorView = window.decorView ?: return
        decorView.setLayerType(View.LAYER_TYPE_NONE, null)
        val params = window.attributes
        params.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = params
    }
}
