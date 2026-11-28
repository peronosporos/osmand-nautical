package net.osmand.plus.plugins.nautical.ui

import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Shows an inline Material alert dialog with the shared nautical night
 * treatment applied to its window.
 *
 * Inline alert dialogs live in their own window: they escape both the red
 * night vision filter that NauticalUiOverlayManager paints on the map
 * activity decor view and the 0.2 screen brightness it sets. Without this
 * wrapper every inline dialog would be a bright flash over dark-adapted
 * eyes at night. The treatment is applied after create() and before
 * show(), so the first presented frame is already filtered.
 */
fun MaterialAlertDialogBuilder.showWithNightTreatment(): AlertDialog {
    val dialog = create()
    NauticalNightWindowHelper.applyToDialog(dialog)
    dialog.show()
    return dialog
}
