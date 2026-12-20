package net.osmand.plus.plugins.nautical.s57.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.base.BaseMaterialBottomSheetDialogFragment
import net.osmand.plus.plugins.nautical.s52.S52MarinerOverrides
import net.osmand.plus.plugins.nautical.s57.S57SqliteHelper

/**
 * The mariner's object-display sheet (E62): per-object-class
 * Auto / Always / Never decisions over the object classes present in
 * the indexed S-57 cells. Tapping a row cycles the decision, persists
 * the whole override map through the custom-render-property channel
 * ([S52MarinerOverrides]) and refreshes the map; the reset button
 * clears every override. The stylizer consults the overrides before
 * the Phase 5 display-category filter, so Always shows a class under
 * a stricter category selection and Never hides it under every one.
 *
 * Built entirely in code per the E49 settings-row precedent (the
 * raster control sheet pattern): title, reset button and a scroll
 * list whose rows are created after the class census loads on a
 * background dispatcher.
 *
 * Honest limitations, deliberate: the census lists the classes
 * present in the feature store (all indexed cells), not the full S-52
 * object catalogue; overrides are class-keyed, not chart-keyed, so a
 * decision applies to every cell and to classes a future chart adds;
 * the row's state label shows the mariner's decision, not the class's
 * effective category (that is the display-category setting's own
 * surface); there is no per-instance selection (S-52 mariner
 * selection is per object class).
 */
class S52MarinerObjectsSheet : BaseMaterialBottomSheetDialogFragment() {

    private lateinit var listContainer: android.widget.LinearLayout
    private var overrides: MutableMap<String, S52MarinerOverrides.Override> = mutableMapOf()
    private val stateViews = mutableMapOf<String, TextView>()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val app = requireActivity().application as OsmandApplication
        val dp = resources.displayMetrics.density
        overrides = S52MarinerOverrides.read(app).toMutableMap()

        val root = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (16 * dp).toInt(), (20 * dp).toInt(), (16 * dp).toInt())
        }
        root.addView(android.widget.TextView(requireContext()).apply {
            text = getString(R.string.nautical_s52_mariner_objects_title)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        root.addView(com.google.android.material.button.MaterialButton(requireContext()).apply {
            text = getString(R.string.nautical_s52_mariner_reset)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * dp).toInt() }
            setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                overrides.clear()
                S52MarinerOverrides.write(app, overrides)
                stateViews.values.forEach { view -> view.text = stateLabel(S52MarinerOverrides.Override.AUTO) }
                app.osmandMap.refreshMap()
            }
        })

        // A bounded scroll area: the sheet sizes to the title and reset
        // button, the list never exceeds two thirds of the screen height
        // (a class census can hold a hundred-plus rows).
        listContainer = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        root.addView(android.widget.ScrollView(requireContext()).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 2) / 3
            ).apply { topMargin = (8 * dp).toInt() }
            addView(listContainer)
        })

        // The census reads the feature store on a background dispatcher;
        // an empty store (or a read failure) shows the localized empty
        // line instead of a blank sheet.
        viewLifecycleOwner.lifecycleScope.launch {
            val census = withContext(Dispatchers.IO) {
                try {
                    val helper = S57SqliteHelper(requireContext())
                    val classes = helper.getObjectClassCensus()
                    helper.close()
                    classes
                } catch (_: Exception) {
                    emptyList()
                }
            }
            if (census.isEmpty()) {
                listContainer.addView(android.widget.TextView(requireContext()).apply {
                    text = getString(R.string.nautical_s52_mariner_empty)
                })
                return@launch
            }
            for ((acronym, count) in census) {
                listContainer.addView(buildRow(app, acronym, count))
            }
        }

        return root
    }

    /**
     * One census row: acronym (weight-stretched), instance count, and
     * the decision label; tapping cycles Auto -> Always -> Never ->
     * Auto, persists the override map and refreshes the map.
     */
    private fun buildRow(app: OsmandApplication, acronym: String, count: Int): View {
        val dp = resources.displayMetrics.density
        val state = TextView(requireContext())
        state.text = stateLabel(overrides[acronym] ?: S52MarinerOverrides.Override.AUTO)
        stateViews[acronym] = state
        val row = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = (48 * dp).toInt()
            addView(android.widget.TextView(requireContext()).apply {
                text = acronym
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(android.widget.TextView(requireContext()).apply {
                text = getString(R.string.nautical_s52_mariner_objects_count_fmt, count)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (12 * dp).toInt() }
            })
            addView(state)
            setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                val next = when (overrides[acronym] ?: S52MarinerOverrides.Override.AUTO) {
                    S52MarinerOverrides.Override.AUTO -> S52MarinerOverrides.Override.SHOW
                    S52MarinerOverrides.Override.SHOW -> S52MarinerOverrides.Override.HIDE
                    S52MarinerOverrides.Override.HIDE -> S52MarinerOverrides.Override.AUTO
                }
                if (next == S52MarinerOverrides.Override.AUTO) overrides.remove(acronym) else overrides[acronym] = next
                S52MarinerOverrides.write(app, overrides)
                state.text = stateLabel(next)
                app.osmandMap.refreshMap()
            }
        }
        return row
    }

    private fun stateLabel(state: S52MarinerOverrides.Override): String = when (state) {
        S52MarinerOverrides.Override.SHOW -> getString(R.string.nautical_s52_mariner_state_show)
        S52MarinerOverrides.Override.HIDE -> getString(R.string.nautical_s52_mariner_state_hide)
        else -> getString(R.string.nautical_s52_mariner_state_auto)
    }

    companion object {
        const val TAG = "S52MarinerObjectsSheet"

        fun show(fragmentManager: androidx.fragment.app.FragmentManager) {
            if (fragmentManager.isStateSaved) return
            if (fragmentManager.findFragmentByTag(TAG) == null) {
                S52MarinerObjectsSheet().show(fragmentManager, TAG)
            }
        }
    }
}
