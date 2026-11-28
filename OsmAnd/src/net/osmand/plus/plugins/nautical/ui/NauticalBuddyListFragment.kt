package net.osmand.plus.plugins.nautical.ui

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import net.osmand.plus.R
import net.osmand.plus.base.BaseOsmAndFragment
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.settings.fragments.BaseSettingsFragment
import net.osmand.plus.settings.fragments.SettingsScreenType
import java.util.Locale

/**
 * Rendered buddy row. The list used to submit raw MMSI integers, so the
 * range/bearing/type text of each row was computed once at bind time and
 * went stale while the sheet was open; rows are now rebuilt from live AIS
 * data on every state or AIS-target update (U41 buddy flow polish).
 */
data class BuddyRow(
    val mmsi: Int,
    val name: String,
    val description: String
)

class NauticalBuddyListFragment : BaseOsmAndFragment() {

    companion object {
        const val TAG = "nautical_buddy_list"

        fun show(fragmentManager: androidx.fragment.app.FragmentManager) {
            if (fragmentManager.isStateSaved) return
            val fragment = NauticalBuddyListFragment()
            fragmentManager.beginTransaction()
                .add(R.id.fragmentContainer, fragment, TAG)
                .addToBackStack(TAG)
                .commit()
        }
    }

    private lateinit var adapter: BuddyAdapter
    private var recyclerView: RecyclerView? = null
    private var emptyLayout: View? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val view = themedInflater.inflate(R.layout.fragment_nautical_buddy_list, container, false)

        view.findViewById<View>(R.id.close_button)?.setOnClickListener {
            activity?.onBackPressedDispatcher?.onBackPressed()
        }

        view.findViewById<View>(R.id.btn_own_vessel_profile)?.setOnClickListener {
            val mapActivity = activity as? net.osmand.plus.activities.MapActivity
            if (mapActivity != null) {
                BaseSettingsFragment.showInstance(mapActivity, SettingsScreenType.AIS_SETTINGS)
            }
        }

        recyclerView = view.findViewById(R.id.recycler_view)
        emptyLayout = view.findViewById(R.id.layout_empty_list)

        adapter = BuddyAdapter(
            onClick = { mmsi ->
                if (!parentFragmentManager.isStateSaved) {
                    NauticalAisDetailsDialog.show(parentFragmentManager, mmsi)
                }
            },
            onDelete = { mmsi ->
                confirmDeleteBuddy(mmsi)
            }
        )
        recyclerView?.layoutManager = LinearLayoutManager(requireContext())
        recyclerView?.adapter = adapter

        view.findViewById<View>(R.id.fab_add_buddy)?.setOnClickListener {
            showAddBuddyDialog()
        }

        view.findViewById<View>(R.id.btn_empty_add_buddy)?.setOnClickListener {
            showAddBuddyDialog()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            NauticalPlugin.engine?.marineStateFlow?.collect { refreshRows() }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            NauticalPlugin.getInstance()?.aisManager?.aisEvents?.collect { refreshRows() }
        }
        refreshRows()

        return view
    }

    private fun refreshRows() {
        val app = app ?: return
        val buddies = NauticalPlugin.engine?.getCurrentState()?.aisBuddies ?: return
        val rows = buddies.map { mmsi -> buildRow(mmsi) }
            .sortedWith(compareBy<BuddyRow> { it.name }.thenBy { it.mmsi })
        adapter.submitList(rows)
        emptyLayout?.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        recyclerView?.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun buildRow(mmsi: Int): BuddyRow {
        val app = this.app
        val ais = NauticalPlugin.getAisObject(mmsi)
        val name = ais?.shipName?.trim()?.ifEmpty { null }
            ?: app.getString(R.string.nautical_buddy_mmsi, mmsi)

        val ownLoc = app.locationProvider.lastKnownLocation
        val pos = ais?.position
        val description = if (ownLoc != null && pos != null) {
            val targetLoc = net.osmand.Location("AIS").apply {
                latitude = pos.latitude
                longitude = pos.longitude
            }
            val distNm = ownLoc.distanceTo(targetLoc) / 1852.0
            val bearingDeg = (ownLoc.bearingTo(targetLoc) + 360f) % 360f
            val type = ais.getShipTypeString().ifEmpty { app.getString(R.string.nautical_vessel_generic) }
            app.getString(
                R.string.nautical_buddy_range_fmt,
                String.format(Locale.US, "%.2f", distNm),
                String.format(Locale.US, "%03.0f", bearingDeg),
                type
            )
        } else if (ais != null) {
            val typeNa = ais.getShipTypeString().ifEmpty { app.getString(R.string.nautical_not_available) }
            val statusNa = ais.getNavStatusString().ifEmpty { app.getString(R.string.nautical_not_available) }
            app.getString(R.string.nautical_buddy_type_status, typeNa, statusNa)
        } else {
            app.getString(R.string.nautical_vessel_data_unavailable)
        }
        return BuddyRow(mmsi, name, description)
    }

    private fun confirmDeleteBuddy(mmsi: Int) {
        MaterialAlertDialogBuilder(requireContext())
            .setMessage(getString(R.string.nautical_buddy_delete_confirm, mmsi))
            .setPositiveButton(R.string.shared_string_delete) { _, _ ->
                NauticalPlugin.getInstance()?.aisManager?.removeBuddy(mmsi)
                app.showToastMessage(getString(R.string.nautical_removed_from_buddies, mmsi.toString()))
            }
            .setNegativeButton(R.string.shared_string_cancel, null)
            .showWithNightTreatment()
    }

    private fun showAddBuddyDialog() {
        val context = context ?: return
        val manager = NauticalPlugin.getInstance()?.aisManager
        val ownMmsi = NauticalPlugin.getInstance()?.aisOwnMmsi?.get() ?: 0
        val aisObjects = manager?.getAisObjects() ?: emptyList()
        // Only offer targets that are not buddies yet and not the own vessel;
        // picking an existing buddy used to toast a misleading "added".
        val candidates = aisObjects.filter { ais ->
            val mmsi = ais.mmsi
            mmsi != ownMmsi && (manager == null || !manager.isBuddy(mmsi))
        }
        if (candidates.isEmpty()) {
            showManualMmsiDialog()
            return
        }
        val names = candidates.map { it.shipName ?: getString(R.string.nautical_mmsi_fmt, it.mmsi) }.toTypedArray()

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.nautical_add_to_buddies)
            .setItems(names) { _, which ->
                val selected = candidates[which]
                NauticalPlugin.getInstance()?.aisManager?.addBuddy(selected.mmsi)
                val label = selected.shipName ?: selected.mmsi.toString()
                app.showToastMessage(getString(R.string.nautical_added_to_buddies, label))
            }
            .setNeutralButton(R.string.shared_string_add_manually) { _, _ ->
                 showManualMmsiDialog()
            }
            .setNegativeButton(R.string.shared_string_cancel, null)
            .showWithNightTreatment()
    }

    private fun showManualMmsiDialog() {
        val context = context ?: return
        val input = EditText(context).apply {
            hint = getString(R.string.nautical_buddy_hint_mmsi)
            inputType = InputType.TYPE_CLASS_NUMBER
        }

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.nautical_add_to_buddies)
            .setView(input)
            .setPositiveButton(R.string.shared_string_add) { _, _ ->
                val text = input.text.toString().trim()
                val mmsi = text.toIntOrNull()
                val manager = NauticalPlugin.getInstance()?.aisManager
                val ownMmsi = NauticalPlugin.getInstance()?.aisOwnMmsi?.get() ?: 0
                when {
                    mmsi == null || text.length != 9 ->
                        app.showToastMessage(app.getString(R.string.nautical_toast_invalid_mmsi))
                    mmsi == ownMmsi ->
                        app.showToastMessage(app.getString(R.string.nautical_buddy_own_mmsi))
                    manager != null && manager.isBuddy(mmsi) ->
                        app.showToastMessage(app.getString(R.string.nautical_buddy_already_exists, mmsi.toString()))
                    else -> {
                        manager?.addBuddy(mmsi)
                        app.showToastMessage(getString(R.string.nautical_added_to_buddies, mmsi.toString()))
                    }
                }
            }
            .setNegativeButton(R.string.shared_string_cancel, null)
            .showWithNightTreatment()
    }

    private class BuddyAdapter(
        private val onClick: (Int) -> Unit,
        private val onDelete: (Int) -> Unit
    ) : ListAdapter<BuddyRow, BuddyViewHolder>(BuddyDiffCallback()) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BuddyViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.list_item_icon_and_menu, parent, false)
            return BuddyViewHolder(view)
        }

        override fun onBindViewHolder(holder: BuddyViewHolder, position: Int) {
            val row = getItem(position)
            val ctx = holder.itemView.context
            holder.txtName.text = row.name
            holder.txtDesc.text = row.description

            holder.icon.setImageResource(R.drawable.ic_action_favorite)
            holder.icon.setColorFilter(androidx.core.content.ContextCompat.getColor(ctx, R.color.nautical_ais_buddy_gold))
            holder.secondaryIcon.setImageResource(R.drawable.ic_action_delete_dark)
            holder.secondaryIcon.visibility = View.VISIBLE
            holder.secondaryIcon.setOnClickListener { onDelete(row.mmsi) }
            holder.itemView.setOnClickListener { onClick(row.mmsi) }
            holder.toggle.visibility = View.GONE
        }
    }

    private class BuddyDiffCallback : DiffUtil.ItemCallback<BuddyRow>() {
        override fun areItemsTheSame(oldItem: BuddyRow, newItem: BuddyRow): Boolean = oldItem.mmsi == newItem.mmsi
        override fun areContentsTheSame(oldItem: BuddyRow, newItem: BuddyRow): Boolean = oldItem == newItem
    }

    private class BuddyViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val txtName: TextView = view.findViewById(R.id.title)
        val txtDesc: TextView = view.findViewById(R.id.description)
        val icon: ImageView = view.findViewById(R.id.icon)
        val secondaryIcon: ImageView = view.findViewById(R.id.secondary_icon)
        val toggle: View = view.findViewById(R.id.toggle_item)
    }
}
