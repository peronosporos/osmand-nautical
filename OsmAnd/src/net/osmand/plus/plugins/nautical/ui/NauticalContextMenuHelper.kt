package net.osmand.plus.plugins.nautical.ui

import android.content.Intent
import android.net.Uri
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.osmand.data.LatLon
import net.osmand.plus.widgets.ctxmenu.ContextMenuAdapter
import net.osmand.plus.widgets.ctxmenu.data.ContextMenuItem
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.activities.MapActivity
import net.osmand.plus.track.GpxDialogs
import net.osmand.plus.utils.AndroidUtils
import net.osmand.shared.gpx.primitives.WptPt
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.NauticalPlugin.NauticalModule
import net.osmand.plus.plugins.nautical.di.SailingDependencyContainer
import net.osmand.plus.plugins.nautical.engine.AutopilotController
import net.osmand.plus.plugins.nautical.engine.GpxStreamer
import net.osmand.plus.plugins.nautical.engine.NauticalSafetyManager
import net.osmand.plus.plugins.nautical.engine.SignalKEngine
import net.osmand.plus.plugins.nautical.engine.TrajectoryPoint
import net.osmand.plus.plugins.nautical.grib.parser.GribGridData
import net.osmand.plus.plugins.nautical.grib.parser.GribHeader
import net.osmand.plus.plugins.nautical.grib.parser.TimeStepGrid
import net.osmand.plus.plugins.nautical.network.PolarProfile
import net.osmand.plus.plugins.nautical.grib.ui.GribManagerBottomSheet
import net.osmand.plus.plugins.nautical.maneuvers.TacticalStartManager
import net.osmand.plus.plugins.nautical.map.controller.SailingMapLayerController
import net.osmand.plus.plugins.nautical.mob.viewmodel.MobTriggerSource
import net.osmand.plus.plugins.nautical.mob.viewmodel.MobViewModel
import net.osmand.plus.plugins.nautical.poi.ui.VhfPoiSearchLayer
import net.osmand.plus.plugins.nautical.quickaction.NauticalAnchorQuickAction
import net.osmand.plus.plugins.nautical.raster.MarineRasterSettingsControl
import net.osmand.plus.plugins.nautical.routing.model.RoutingRequest
import net.osmand.plus.plugins.nautical.routing.model.Waypoint
import net.osmand.plus.plugins.nautical.s57.S57SpatialIndex
import net.osmand.plus.plugins.nautical.ui.NauticalAisDetailsDialog
import net.osmand.plus.plugins.nautical.ui.widgets.NauticalElectricalDashboardBottomSheet
import net.osmand.plus.plugins.nautical.ui.widgets.NauticalManeuversBottomSheet
import net.osmand.plus.plugins.nautical.viewmodel.RoutingViewModel
import net.osmand.render.RenderingRuleProperty
import net.osmand.plus.settings.backend.ApplicationMode
import net.osmand.plus.settings.enums.ThemeUsageContext
import net.osmand.plus.settings.fragments.SettingsScreenType
import net.osmand.plus.settings.backend.preferences.CommonPreference
import net.osmand.shared.aistracker.AisObject
import java.util.Date
import java.util.Locale

class NauticalContextMenuHelper(internal val app: OsmandApplication) {

    private val contextMenuRegistrar = NauticalMapContextMenuRegistrar(this)

    fun registerConfigureMapCategoryActions(
        adapter: ContextMenuAdapter,
        mapActivity: MapActivity,
        customRules: MutableList<RenderingRuleProperty>,
        isPluginActive: Boolean,
        isModuleEnabled: (NauticalModule) -> Boolean,
        onRequestRefresh: () -> Unit
    ) {
        if (isPluginActive && app.settings.APPLICATION_MODE.get().isDerivedRoutingFrom(ApplicationMode.BOAT)) {
            adapter.addItem(
                ContextMenuItem("nautical_category").apply {
                    isCategory = true
                    setTitleId(R.string.nautical_category, mapActivity)
                    layout = R.layout.list_group_title_with_switch
                }
            )

            // Night vision (red mode) toggle. Previously reachable only via a
            // configurable quick action or deep in the settings list; now it is
            // available directly in the map menu. Not pref-backed: toggling
            // must run applyDisplayMode, which drives the window filter,
            // brightness, and render properties as one unit.
            adapter.addItem(
                ContextMenuItem("nautical_item_night_vision").apply {
                    setTitleId(R.string.nautical_night_vision, mapActivity)
                    selected = NauticalPlugin.isNightVision(app)
                    icon = R.drawable.ic_action_red_filter_overlay_on
                    setListener { uiAdapter, _, item, isChecked ->
                        val targetMode = if (isChecked) {
                            net.osmand.plus.settings.enums.NauticalDisplayMode.DARK
                        } else {
                            net.osmand.plus.settings.enums.NauticalDisplayMode.NORMAL
                        }
                        NauticalPlugin.getInstance()?.applyDisplayMode(mapActivity, targetMode)
                        item.selected = NauticalPlugin.isNightVision(app)
                        uiAdapter.onDataSetChanged()
                        onRequestRefresh()
                        mapActivity.mapView?.refreshMap()
                        mapActivity.updateStatusBarColor()
                        true
                    }
                }
            )

            // Pilot sheet entry point: previously reachable only via a
            // user-configured quick action.
            adapter.addItem(
                ContextMenuItem("nautical_item_pilot").apply {
                    setTitleId(R.string.nautical_pilot_title, mapActivity)
                    icon = R.drawable.ic_action_compass
                    setListener { _, _, _, _ ->
                        net.osmand.plus.plugins.nautical.ui.widgets.NauticalPilotBottomSheet.show(mapActivity.supportFragmentManager)
                        true
                    }
                }
            )

            // E86 (the UX-02 second entry point): the Tool Center - the
            // de-facto hub of the plugin's tools - was reachable only
            // through a quick action the user had to add manually; the map
            // menu now carries it alongside the Pilot sheet.
            adapter.addItem(
                ContextMenuItem("nautical_item_tool_center").apply {
                    setTitleId(R.string.nautical_tool_center, mapActivity)
                    icon = R.drawable.ic_action_settings
                    setListener { _, _, _, _ ->
                        NauticalToolCenterDialog.show(mapActivity.supportFragmentManager)
                        true
                    }
                }
            )

            // Overlays Group
            adapter.addItem(
                ContextMenuItem("nautical_overlays_group").apply {
                    title = app.getString(R.string.nautical_map_overlays)
                }
            )

            if (isModuleEnabled(NauticalModule.ENC)) {
                adapter.addItem(createToggleWithGear(R.string.nautical_enc_manager, app.settings.NAUTICAL_MODULE_ENC, mapActivity, onRequestRefresh) {
                    showSettings(mapActivity, SettingsScreenType.ENC_CHART_MANAGER)
                })
            }

            if (isModuleEnabled(NauticalModule.RASTER)) {
                adapter.addItem(createToggleWithGear(R.string.raster_layer_name, app.settings.NAUTICAL_SHOW_RASTER_CHARTS, mapActivity, onRequestRefresh) {
                    MarineRasterSettingsControl.show(mapActivity.supportFragmentManager)
                })
            }

            adapter.addItem(createToggle(R.string.nautical_show_laylines, app.settings.NAUTICAL_SHOW_LAYLINES, mapActivity, onRequestRefresh))
            adapter.addItem(createToggle(R.string.nautical_show_wind_shifts, app.settings.NAUTICAL_SHOW_WIND_SHIFTS, mapActivity, onRequestRefresh))
            adapter.addItem(createToggle(R.string.nautical_show_trajectory, app.settings.NAUTICAL_SHOW_TRAJECTORY, mapActivity, onRequestRefresh))

            // Polar Rose, Depth Profile, Radar
            adapter.addItem(createToggle(R.string.nautical_polar_target_vmg, app.settings.NAUTICAL_SHOW_POLAR_OVERLAY, mapActivity, onRequestRefresh))
            adapter.addItem(createToggle(R.string.nautical_forward_depth_clearance_title, app.settings.NAUTICAL_SHOW_DEPTH_PROFILE, mapActivity, onRequestRefresh))
            // Radar-overlay and bridge-clearance badges toggles removed (E26/E44):
            // NAUTICAL_SHOW_RADAR_OVERLAY and NAUTICAL_SHOW_CLEARANCE_BADGES had no
            // reader anywhere in the plugin (the features do not exist; wiring the
            // radar overlay as-is would even HIDE the radar layer for module-on
            // users, since its default is FALSE while NAUTICAL_RADAR_ENABLED gates
            // registration), so both toggles were dead UI.

            if (isModuleEnabled(NauticalModule.TIDES)) {
                adapter.addItem(createToggleWithGear(R.string.layer_tides_title, app.settings.NAUTICAL_SHOW_TIDES, mapActivity, onRequestRefresh) {
                    showSettings(mapActivity, SettingsScreenType.TIDE_DATA_MANAGER)
                })
            }

            if (isModuleEnabled(NauticalModule.GRIB)) {
                adapter.addItem(createToggleWithGear(R.string.grib_layer_waves, app.settings.NAUTICAL_SHOW_GRIB_WAVES, mapActivity, onRequestRefresh) {
                    GribManagerBottomSheet.show(mapActivity.supportFragmentManager)
                })
                adapter.addItem(createToggle(R.string.grib_layer_pressure, app.settings.NAUTICAL_SHOW_GRIB_PRESSURE, mapActivity, onRequestRefresh))
            }

            if (isModuleEnabled(NauticalModule.LOGBOOK)) {
                adapter.addItem(createToggleWithGear(R.string.nautical_log_entries, app.settings.NAUTICAL_SHOW_LOGBOOK_LAYER, mapActivity, onRequestRefresh) {
                    showSettings(mapActivity, SettingsScreenType.MARINE_LOGBOOK)
                })
            }

            adapter.addItem(createToggle(R.string.nautical_restricted_area, app.settings.NAUTICAL_RESTRICTED_AREAS_ENABLED, mapActivity, onRequestRefresh))

            // Vessel Projections Group
            adapter.addItem(
                ContextMenuItem("nautical_vessel_group").apply {
                    title = app.getString(R.string.nautical_vessel_indicators)
                }
            )
            adapter.addItem(createToggle(R.string.nautical_show_heading_line, app.settings.NAUTICAL_SHOW_HEADING_LINE, mapActivity, onRequestRefresh))
            adapter.addItem(createToggle(R.string.nautical_show_cog_line, app.settings.NAUTICAL_SHOW_COG_LINE, mapActivity, onRequestRefresh))
            adapter.addItem(createToggle(R.string.nautical_show_cmg_line, app.settings.NAUTICAL_SHOW_CMG_LINE, mapActivity, onRequestRefresh))
            adapter.addItem(createToggle(R.string.nautical_show_current_vector, app.settings.NAUTICAL_SHOW_CURRENT_VECTOR, mapActivity, onRequestRefresh))

            // Projection Time
            adapter.addItem(
                ContextMenuItem("nautical_look_ahead").apply {
                    title = app.getString(R.string.nautical_look_ahead_time)
                    description = "${app.settings.NAUTICAL_LOOK_AHEAD_TIME.get()} ${app.getString(R.string.shared_string_min)}"
                    icon = R.drawable.ic_action_time
                    setListener { uiAdapter, _, item, _ ->
                        val options = arrayOf<CharSequence>("2", "5", "10", "20", "30", "60")
                        val isNight = app.daynightHelper.isNightMode(app.settings.APPLICATION_MODE.get(), ThemeUsageContext.OVER_MAP)
                        MaterialAlertDialogBuilder(mapActivity, if (isNight) R.style.OsmandDarkTheme else R.style.OsmandLightTheme)
                            .setTitle(R.string.nautical_look_ahead_time)
                            .setItems(options) { _, which ->
                                val mins = options[which].toString().toInt()
                                app.settings.NAUTICAL_LOOK_AHEAD_TIME.set(mins)
                                item.description = "$mins ${app.getString(R.string.shared_string_min)}"
                                uiAdapter.onDataSetChanged()
                                onRequestRefresh()
                            }
                            .showWithNightTreatment()
                        true
                    }
                }
            )
        }
    }

    private fun createToggleWithGear(
        titleId: Int,
        pref: CommonPreference<Boolean>,
        mapActivity: MapActivity,
        onRequestRefresh: () -> Unit,
        onGearClick: () -> Unit
    ): ContextMenuItem {
        return ContextMenuItem("nautical_item_$titleId").apply {
            setTitleId(titleId, mapActivity)
            selected = pref.get()
            layout = R.layout.list_item_icon_and_menu
            icon = R.drawable.ic_action_additional_option
            secondaryIcon = R.drawable.ic_action_settings
            setListener { uiAdapter, _, item, isChecked ->
                pref.set(isChecked)
                item.selected = isChecked
                uiAdapter.onDataSetChanged()
                onRequestRefresh()
                true
            }
            setSecondaryIconClickListener { _, _, _, _ ->
                onGearClick()
                true
            }
        }
    }

    internal fun showSettings(mapActivity: MapActivity, type: SettingsScreenType) {
        net.osmand.plus.settings.fragments.BaseSettingsFragment.showInstance(mapActivity, type)
    }

    private fun createToggle(
        titleId: Int,
        pref: CommonPreference<Boolean>,
        mapActivity: MapActivity,
        onRequestRefresh: () -> Unit
    ): ContextMenuItem {
        return ContextMenuItem("nautical_item_$titleId").apply {
            setTitleId(titleId, mapActivity)
            selected = pref.get()
            icon = R.drawable.ic_action_additional_option
            setListener { uiAdapter, _, item, isChecked ->
                pref.set(isChecked)
                item.selected = isChecked
                uiAdapter.onDataSetChanged()
                onRequestRefresh()
                true
            }
        }
    }

    fun registerMapContextMenuActions(
        mapActivity: MapActivity,
        lat: Double,
        lon: Double,
        adapter: ContextMenuAdapter,
        obj: Any?,
        conf: Boolean,
        tacticalStartManager: TacticalStartManager?,
        autopilot: AutopilotController?,
        engine: SignalKEngine?,
        mobViewModel: MobViewModel?,
        routingViewModel: RoutingViewModel?,
        safetyManager: NauticalSafetyManager?,
        s57SpatialIndex: S57SpatialIndex?,
        layerController: SailingMapLayerController?,
        vhfPoiLayer: VhfPoiSearchLayer?,
        skWaypointLayer: SignalKWaypointLayer?,
        pluginScope: CoroutineScope?,
        onRequestRefresh: () -> Unit
    ) = contextMenuRegistrar.registerMapContextMenuActions(
        mapActivity,
        lat,
        lon,
        adapter,
        obj,
        conf,
        tacticalStartManager,
        autopilot,
        engine,
        mobViewModel,
        routingViewModel,
        safetyManager,
        s57SpatialIndex,
        layerController,
        vhfPoiLayer,
        skWaypointLayer,
        pluginScope,
        onRequestRefresh
    )

    fun handleGpxSelection(mapActivity: MapActivity, engine: SignalKEngine?) {
        GpxDialogs.selectGPXFile(
            mapActivity, false, false,
            { result ->
                if (!result.isNullOrEmpty()) {
                    val gpx = result[0]
                    mapActivity.lifecycleScope.launch {
                        val items = withContext(Dispatchers.IO) {
                            val extracted = mutableListOf<Pair<String, List<WptPt>>>()
                            gpx.routes.forEach { rte ->
                                if (rte.points.isNotEmpty()) extracted.add((rte.name ?: app.getString(R.string.nautical_gpx_fallback_route)) to rte.points)
                            }
                            gpx.tracks.forEach { trk ->
                                val pts = trk.segments.flatMap { it.points }
                                if (pts.isNotEmpty()) extracted.add((trk.name ?: app.getString(R.string.nautical_gpx_fallback_track)) to pts)
                            }
                            extracted
                        }

                        fun loadSelection(points: List<WptPt>) {
                            engine?.loadRoute(points.map { it.lat to it.lon })
                            app.showToastMessage(R.string.nautical_loaded_points, points.size)

                            points.firstOrNull { it.getExtensionsToRead().containsKey("arrival_radius") }?.let { pt ->
                                val radius = pt.getExtensionsToRead()["arrival_radius"]?.toDoubleOrNull()
                                radius?.let { engine?.arrivalRadiusMeters = it }
                            }
                        }

                        if (items.size == 1) {
                            loadSelection(items[0].second)
                        } else if (items.size > 1) {
                            val names = items.map { it.first as CharSequence }.toTypedArray()
                            MaterialAlertDialogBuilder(mapActivity)
                                .setTitle(R.string.nautical_select_route_from_gpx)
                                .setItems(names) { _, which: Int ->
                                    loadSelection(items[which].second)
                                }
                                .showWithNightTreatment()
                        } else {
                            val waypoints = gpx.getPointsList()
                            if (waypoints.isNotEmpty()) {
                                loadSelection(waypoints)
                            }
                        }
                    }
                }
                true
            },
            NauticalPlugin.isNightVision(app),
        )
    }

    fun exportCurrentTrajectory(activity: MapActivity, engine: SignalKEngine?, pluginScope: CoroutineScope) {
        val points = mutableListOf<TrajectoryPoint>()
        engine?.copyTrajectoryTo(points)
        if (points.isEmpty()) {
            app.showToastMessage(R.string.nautical_no_trajectory_data)
            return
        }

        pluginScope.launch {
            val file = GpxStreamer(app).exportTrajectory(points)
            if (file != null) {
                withContext(Dispatchers.Main) {
                    val uri = AndroidUtils.getUriForFile(app, file)
                    if (uri != null) {
                        val intent = Intent(Intent.ACTION_SEND)
                        intent.type = "application/gpx+xml"
                        intent.putExtra(Intent.EXTRA_STREAM, uri as android.os.Parcelable)
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        activity.startActivity(Intent.createChooser(intent, app.getString(R.string.nautical_export_trajectory)))
                    } else {
                        app.showToastMessage(R.string.nautical_trajectory_exported, file.name)
                    }
                }
            } else {
                app.showToastMessage(R.string.nautical_export_trajectory_failed)
            }
        }
    }
}
