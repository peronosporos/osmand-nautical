package net.osmand.plus.plugins.nautical.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.FragmentManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import net.osmand.plus.R
import net.osmand.plus.base.BaseMaterialBottomSheetDialogFragment
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.quickaction.NauticalMobQuickAction
import net.osmand.plus.plugins.nautical.ui.anchor.AnchorWatchDialogFragment
import net.osmand.plus.plugins.nautical.ui.widgets.NauticalElectricalDashboardBottomSheet
import net.osmand.plus.settings.fragments.BaseSettingsFragment
import net.osmand.plus.settings.fragments.SettingsScreenType

class NauticalToolCenterDialog : BaseMaterialBottomSheetDialogFragment() {

    companion object {
        const val TAG = "NauticalToolCenterDialog"
        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_TOOL = 1
        fun show(fragmentManager: FragmentManager) {
            if (fragmentManager.isStateSaved) return
            NauticalToolCenterDialog().show(fragmentManager, TAG)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val root = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            val p = (16 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, (20 * resources.displayMetrics.density).toInt())
        }
        
        val titleView = TextView(requireContext()).apply {
            text = getString(R.string.nautical_tool_center)
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            val p = (8 * resources.displayMetrics.density).toInt()
            setPadding(0, 0, 0, p)
            setTextColor(net.osmand.plus.utils.AndroidUtils.getColorFromAttr(context, android.R.attr.textColorPrimary))
        }
        root.addView(titleView)

        val recyclerView = RecyclerView(requireContext()).apply {
            layoutManager = LinearLayoutManager(requireContext())
        }
        root.addView(recyclerView)
        
        // E86 (the UX-02 grouping): the twenty-eight tools were one flat
        // undifferentiated list; they are now grouped by sailing purpose
        // with section headers - Navigation, Safety, Data & comms,
        // Systems & records - the items themselves unchanged.
        val groups = listOf(
            ToolGroup(getString(R.string.nautical_tool_group_navigation), listOf(
            ToolItem(getString(R.string.nautical_pilot_title), R.drawable.ic_action_compass) {
                // The pilot sheet was previously reachable only through a
                // user-configured quick action; the tool center is its
                // always-available entry point now.
                net.osmand.plus.plugins.nautical.ui.widgets.NauticalPilotBottomSheet.show(parentFragmentManager)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_sail_inventory_title), R.drawable.ic_action_sail_boat_dark) {
                BaseSettingsFragment.showInstance(requireActivity(), SettingsScreenType.SAIL_INVENTORY)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_compass_wizard), R.drawable.ic_action_compass) {
                net.osmand.plus.views.mapwidgets.widgets.NauticalCompassWizardDialog.show(this)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_polar_manager), R.drawable.ic_action_settings) {
                BaseSettingsFragment.showInstance(requireActivity(), SettingsScreenType.SAILING_PERFORMANCE_SETTINGS)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_polar_recorder_title), R.drawable.ic_action_rec_start) {
                net.osmand.plus.plugins.nautical.ui.polar.PolarRecorderBottomSheet.show(parentFragmentManager)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_weather_routing_title), R.drawable.ic_action_plan_route) {
                net.osmand.plus.plugins.nautical.routing.ui.WeatherRoutingConfigBottomSheet.show(parentFragmentManager)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_passage_plan_inspector), R.drawable.ic_action_map_routes) {
                net.osmand.plus.plugins.nautical.routing.ui.PassagePlanBottomSheet.show(parentFragmentManager)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_radar_controls_title), R.drawable.ic_action_layers) {
                net.osmand.plus.plugins.nautical.radar.ui.RadarControlBottomSheet.show(parentFragmentManager)
                dismiss()
            }
            )),
            ToolGroup(getString(R.string.nautical_tool_group_safety), listOf(
            ToolItem(getString(R.string.nautical_night_vision), R.drawable.ic_action_red_filter_overlay_on) {
                val act = activity as? net.osmand.plus.activities.MapActivity
                val plugin = NauticalPlugin.getInstance()
                if (act == null || plugin == null) {
                    app.showToastMessage(R.string.nautical_plugin_inactive)
                } else {
                    plugin.toggleNightVision(act)
                    act.mapView?.refreshMap()
                    act.updateStatusBarColor()
                    plugin.requestRefresh()
                }
                // Keep this sheet open and restyle it immediately, so the
                // effect of the toggle is visible without dismissing.
                NauticalNightWindowHelper.applyToDialog(dialog)
            },
            ToolItem(getString(R.string.nautical_mob_label), R.drawable.ic_action_alert) {
                val plugin = NauticalPlugin.getInstance()
                val act = activity as? net.osmand.plus.activities.MapActivity
                if (act != null && plugin != null) {
                    NauticalMobQuickAction().execute(act)
                }
                dismiss()
            },
            ToolItem(getString(R.string.nautical_anchor_label), R.drawable.ic_action_anchor) {
                AnchorWatchDialogFragment.show(parentFragmentManager)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_ais_targets_title), R.drawable.ic_action_motorboat) {
                val aisObjects = NauticalPlugin.getInstance()?.aisManager?.getAisObjects() ?: emptyList()
                if (aisObjects.isNotEmpty()) {
                    if (!parentFragmentManager.isStateSaved) {
                        NauticalTargetPicker.newInstance(aisObjects).show(parentFragmentManager, "ais_target_picker")
                    }
                } else {
                    BaseSettingsFragment.showInstance(requireActivity(), SettingsScreenType.NAUTICAL_AIS_BUDDIES)
                }
                dismiss()
            },
            ToolItem(getString(R.string.nautical_ais_buddies_title), R.drawable.ic_action_group_list) {
                BaseSettingsFragment.showInstance(requireActivity(), SettingsScreenType.NAUTICAL_AIS_BUDDIES)
                dismiss()
            },
            ToolItem(getString(R.string.navtex_dialog_title), R.drawable.ic_action_notification) {
                val act = activity
                if (act != null && !act.supportFragmentManager.isStateSaved) {
                    act.supportFragmentManager.beginTransaction()
                        .add(android.R.id.content, net.osmand.plus.plugins.nautical.hazard.ui.NavtexListFragment(), net.osmand.plus.plugins.nautical.hazard.ui.NavtexListFragment.TAG)
                        .addToBackStack(net.osmand.plus.plugins.nautical.hazard.ui.NavtexListFragment.TAG)
                        .commit()
                }
                dismiss()
            },
            ToolItem(getString(R.string.nautical_sar_config_title), R.drawable.ic_action_flag) {
                NauticalSarConfigDialog.newInstance().show(parentFragmentManager, "SarConfig")
                dismiss()
            },
            ToolItem(getString(R.string.shared_string_checklist), R.drawable.ic_action_done) {
                net.osmand.plus.plugins.nautical.ui.checklists.NauticalChecklistDialogFragment.show(parentFragmentManager)
                dismiss()
            }
            )),
            ToolGroup(getString(R.string.nautical_tool_group_data_comms), listOf(
            ToolItem(getString(R.string.nautical_signalk_diagnostics_title), R.drawable.ic_action_info_dark) {
                BaseSettingsFragment.showInstance(requireActivity(), SettingsScreenType.NAUTICAL_SIGNALK_DIAGNOSTICS)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_vhf_title), R.drawable.ic_action_volume_up) {
                net.osmand.plus.plugins.nautical.ui.widgets.NauticalVhfBottomSheet.show(parentFragmentManager)
                dismiss()
            },
            ToolItem(getString(R.string.grib_files_manager), R.drawable.ic_action_import) {
                net.osmand.plus.plugins.nautical.grib.ui.GribManagerBottomSheet.show(parentFragmentManager)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_tide_manager), R.drawable.ic_action_import) {
                BaseSettingsFragment.showInstance(requireActivity(), SettingsScreenType.TIDE_DATA_MANAGER)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_replay_title), R.drawable.ic_action_play_dark) {
                net.osmand.plus.plugins.nautical.replay.NmeaPlaybackControlBottomSheet.show(parentFragmentManager)
                dismiss()
            }
            )),
            ToolGroup(getString(R.string.nautical_tool_group_systems), listOf(
            ToolItem(getString(R.string.logbook_title), R.drawable.ic_action_track_16) {
                BaseSettingsFragment.showInstance(requireActivity(), SettingsScreenType.MARINE_LOGBOOK)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_electrical_dashboard), R.drawable.ic_action_nautical_battery_volt) {
                NauticalElectricalDashboardBottomSheet.show(parentFragmentManager)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_own_vessel_profile), R.drawable.ic_action_sail_boat_dark) {
                BaseSettingsFragment.showInstance(requireActivity(), SettingsScreenType.AIS_SETTINGS)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_systems_group), R.drawable.ic_action_settings) {
                net.osmand.plus.plugins.nautical.ui.widgets.NauticalSystemsBottomSheet.show(parentFragmentManager)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_cockpit_label), R.drawable.ic_action_obd_speed) {
                startActivity(android.content.Intent(requireContext(), net.osmand.plus.plugins.nautical.ui.cockpit.CockpitShellActivity::class.java))
                dismiss()
            },
            ToolItem(getString(R.string.nautical_switch_panel_title), R.drawable.ic_action_settings) {
                BaseSettingsFragment.showInstance(requireActivity(), SettingsScreenType.NAUTICAL_SWITCH_PANEL)
                dismiss()
            },
            ToolItem(getString(R.string.nautical_master_telemetry), R.drawable.ic_action_info) {
                MasterTelemetryBottomSheet.show(parentFragmentManager)
                dismiss()
            }
            ))
        )

        val rows = groups.flatMap { g -> listOf<Row>(Row.Header(g.title)) + g.items.map { Row.Tool(it) } }
        recyclerView.adapter = ToolAdapter(rows)
        return root
    }

    private data class ToolItem(val title: String, val icon: Int, val action: () -> Unit)

    /** E86 (the UX-02 grouping): a named section of the tool center. */
    private data class ToolGroup(val title: String, val items: List<ToolItem>)

    /** E86 (the UX-02 grouping): one adapter row - either a section header or a tool. */
    private sealed class Row {
        data class Header(val title: String) : Row()
        data class Tool(val item: ToolItem) : Row()
    }

    private inner class ToolAdapter(private val rows: List<Row>) : RecyclerView.Adapter<ToolViewHolder>() {
        override fun getItemViewType(position: Int): Int =
            if (rows[position] is Row.Header) VIEW_TYPE_HEADER else VIEW_TYPE_TOOL

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ToolViewHolder {
            if (viewType == VIEW_TYPE_HEADER) {
                // E86: a programmatic section-header row (the E43c
                // programmatic-control precedent - no new layout file).
                val density = parent.resources.displayMetrics.density
                val header = TextView(parent.context).apply {
                    textSize = 13f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(net.osmand.plus.utils.AndroidUtils.getColorFromAttr(parent.context, android.R.attr.textColorSecondary))
                    setPadding((12 * density).toInt(), (14 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
                }
                return ToolViewHolder(header)
            }
            val view = LayoutInflater.from(parent.context).inflate(R.layout.list_item_icon_and_menu, parent, false)
            return ToolViewHolder(view)
        }
        override fun onBindViewHolder(holder: ToolViewHolder, position: Int) = holder.bind(rows[position])
        override fun getItemCount(): Int = rows.size
    }

    private class ToolViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        fun bind(row: Row) {
            when (row) {
                is Row.Header -> (itemView as TextView).text = row.title
                is Row.Tool -> {
                    val title = itemView.findViewById<TextView>(R.id.title)
                    title.text = row.item.title
                    val icon = itemView.findViewById<android.widget.ImageView>(R.id.icon)
                    icon.visibility = View.VISIBLE
                    icon.setImageResource(row.item.icon)
                    itemView.setOnClickListener { row.item.action() }
                }
            }
        }
    }
}
