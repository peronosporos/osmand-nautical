package net.osmand.plus.plugins.nautical.ui

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import net.osmand.data.LatLon
import net.osmand.plus.widgets.ctxmenu.ContextMenuAdapter
import net.osmand.plus.widgets.ctxmenu.data.ContextMenuItem
import net.osmand.plus.R
import net.osmand.plus.activities.MapActivity
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.di.SailingDependencyContainer
import net.osmand.plus.plugins.nautical.engine.AutopilotController
import net.osmand.plus.plugins.nautical.engine.GpxStreamer
import net.osmand.plus.plugins.nautical.engine.NauticalSafetyManager
import net.osmand.plus.plugins.nautical.engine.SignalKEngine
import net.osmand.plus.plugins.nautical.maneuvers.TacticalStartManager
import net.osmand.plus.plugins.nautical.map.controller.SailingMapLayerController
import net.osmand.plus.plugins.nautical.mob.viewmodel.MobTriggerSource
import net.osmand.plus.plugins.nautical.mob.viewmodel.MobViewModel
import net.osmand.plus.plugins.nautical.poi.ui.VhfPoiSearchLayer
import net.osmand.plus.plugins.nautical.s52.S52MarinerOverrides
import net.osmand.plus.plugins.nautical.s57.S57Object
import net.osmand.plus.plugins.nautical.s57.S57SpatialIndex
import net.osmand.plus.plugins.nautical.ui.NauticalAisDetailsDialog
import net.osmand.plus.plugins.nautical.ui.widgets.NauticalElectricalDashboardBottomSheet
import net.osmand.plus.plugins.nautical.ui.widgets.NauticalManeuversBottomSheet
import net.osmand.plus.plugins.nautical.viewmodel.RoutingViewModel
import net.osmand.plus.settings.backend.ApplicationMode
import net.osmand.plus.settings.fragments.SettingsScreenType
import net.osmand.shared.aistracker.AisObject
import java.util.Locale

internal class NauticalMapContextMenuRegistrar(private val host: NauticalContextMenuHelper) {

    private val app get() = host.app

    private fun showSettings(mapActivity: MapActivity, type: SettingsScreenType) =
        host.showSettings(mapActivity, type)

    private fun handleGpxSelection(mapActivity: MapActivity, engine: SignalKEngine?) =
        host.handleGpxSelection(mapActivity, engine)

    private fun exportCurrentTrajectory(
        activity: MapActivity,
        engine: SignalKEngine?,
        pluginScope: CoroutineScope
    ) = host.exportCurrentTrajectory(activity, engine, pluginScope)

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
    ) {
        if (!app.settings.APPLICATION_MODE.get().isDerivedRoutingFrom(ApplicationMode.BOAT)) return

        val isNight = NauticalPlugin.isNightVision(app)
        val minTouchHeight = (48f * app.resources.displayMetrics.density).toInt()
        val itemColor = if (isNight) 0xFFFF1744.toInt() else null

        fun ContextMenuItem.applyNauticalStyle(): ContextMenuItem {
            this.minHeight = minTouchHeight
            if (itemColor != null) {
                this.color = itemColor
            }
            return this
        }

        // 1. Water Long-Press Quick Actions: Drop Anchor Here, Set Layline Mark, SAR Search Datum
        adapter.addItem(
            ContextMenuItem("nautical_set_anchor_here").apply {
                setTitleId(R.string.nautical_drop_anchor_here, mapActivity)
                icon = R.drawable.ic_action_anchor
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    app.settings.NAUTICAL_ANCHOR_LAT.set(lat)
                    app.settings.NAUTICAL_ANCHOR_LON.set(lon)
                    if (app.settings.NAUTICAL_ANCHOR_RADIUS.get() <= 0f) {
                        app.settings.NAUTICAL_ANCHOR_RADIUS.set(50f)
                    }
                    val plugin = net.osmand.plus.plugins.PluginsHelper.getPlugin(NauticalPlugin::class.java)
                    plugin?.anchorWatchdog?.setAnchor(lat, lon, app.settings.NAUTICAL_ANCHOR_RADIUS.get())
                    app.showToastMessage(R.string.nautical_drop_anchor_here)
                    net.osmand.plus.plugins.nautical.ui.anchor.AnchorWatchDialogFragment.show(mapActivity.supportFragmentManager)
                    onRequestRefresh()
                    app.osmandMap?.refreshMap()
                    true
                }
            }
        )

        val isLaylinesActive = app.settings.NAUTICAL_SHOW_LAYLINES.get()
        val curTargetLat = app.settings.NAUTICAL_TACTICAL_TARGET_LAT.get()
        val curTargetLon = app.settings.NAUTICAL_TACTICAL_TARGET_LON.get()
        val isCurrentTarget = isLaylinesActive && curTargetLat == lat && curTargetLon == lon

        adapter.addItem(
            ContextMenuItem("nautical_show_laylines_to_here").apply {
                setTitleId(if (isCurrentTarget) R.string.nautical_laylines_disabled else R.string.nautical_set_layline_mark, mapActivity)
                icon = R.drawable.ic_action_sail_boat_dark
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    val isCurrentlyActive = app.settings.NAUTICAL_SHOW_LAYLINES.get() &&
                        app.settings.NAUTICAL_TACTICAL_TARGET_LAT.get() == lat &&
                        app.settings.NAUTICAL_TACTICAL_TARGET_LON.get() == lon
                    if (isCurrentlyActive) {
                        app.settings.NAUTICAL_SHOW_LAYLINES.set(false)
                        app.settings.NAUTICAL_TACTICAL_TARGET_LAT.set(0.0)
                        app.settings.NAUTICAL_TACTICAL_TARGET_LON.set(0.0)
                        app.showToastMessage(R.string.nautical_laylines_disabled)
                    } else {
                        app.settings.NAUTICAL_TACTICAL_TARGET_LAT.set(lat)
                        app.settings.NAUTICAL_TACTICAL_TARGET_LON.set(lon)
                        app.settings.NAUTICAL_SHOW_LAYLINES.set(true)
                        app.showToastMessage(R.string.nautical_laylines_enabled_target)
                    }
                    onRequestRefresh()
                    app.osmandMap?.refreshMap()
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_mob_here").apply {
                setTitleId(R.string.nautical_sar_search_datum_action, mapActivity)
                icon = R.drawable.ic_action_alert
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    mobViewModel?.triggerMob(
                        LatLon(lat, lon),
                        MobTriggerSource.MAP
                    )
                    app.showToastMessage(R.string.nautical_mob_triggered)
                    onRequestRefresh()
                    app.osmandMap?.refreshMap()
                    true
                }
            }
        )

        // Set Parallel Index (PI) Line action
        adapter.addItem(
            ContextMenuItem("nautical_set_pi_line").apply {
                title = app.getString(R.string.nautical_ctx_pi_line_title)
                icon = R.drawable.ic_action_ruler
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    val options = arrayOf(
                        app.getString(R.string.nautical_ctx_pi_option_1),
                        app.getString(R.string.nautical_ctx_pi_option_2),
                        app.getString(R.string.nautical_ctx_pi_clear)
                    )
                    MaterialAlertDialogBuilder(mapActivity)
                        .setTitle(R.string.nautical_ctx_pi_dialog_title)
                        .setItems(options) { _, which ->
                            val plugin = net.osmand.plus.plugins.PluginsHelper.getPlugin(NauticalPlugin::class.java)
                            val aisLayer = plugin?.aisAisLayer
                            val state = engine?.getCurrentState()
                            val cog = state?.courseOverGroundTrue?.let { Math.toDegrees(it) } ?: 0.0
                            when (which) {
                                0 -> {
                                    aisLayer?.piLine1 = NauticalAisLayer.ParallelIndexLine(
                                        originLat = lat,
                                        originLon = lon,
                                        bearingTrueDeg = cog,
                                        rangeNm = 0.5,
                                        isStarboard = true,
                                        label = "PI-1 (${String.format(Locale.US, "%.3f, %.3f", lat, lon)})"
                                    )
                                    app.showToastMessage(app.getString(net.osmand.plus.R.string.nautical_toast_pi_line_1_anchored, String.format(Locale.US, "%.0f°T", cog)))
                                }
                                1 -> {
                                    aisLayer?.piLine2 = NauticalAisLayer.ParallelIndexLine(
                                        originLat = lat,
                                        originLon = lon,
                                        bearingTrueDeg = cog,
                                        rangeNm = 0.5,
                                        isStarboard = false,
                                        label = "PI-2 (${String.format(Locale.US, "%.3f, %.3f", lat, lon)})"
                                    )
                                    app.showToastMessage(app.getString(net.osmand.plus.R.string.nautical_toast_pi_line_2_anchored, String.format(Locale.US, "%.0f°T", cog)))
                                }
                                2 -> {
                                    aisLayer?.piLine1 = null
                                    aisLayer?.piLine2 = null
                                    app.showToastMessage(app.getString(net.osmand.plus.R.string.nautical_toast_pi_lines_cleared))
                                }
                            }
                            onRequestRefresh()
                            app.osmandMap?.refreshMap()
                        }
                        .setNegativeButton(R.string.shared_string_cancel, null)
                        .showWithNightTreatment()
                    true
                }
            }
        )

        // Slew Camera to Point action
        adapter.addItem(
            ContextMenuItem("nautical_slew_camera").apply {
                title = app.getString(R.string.nautical_ctx_slew_camera)
                icon = R.drawable.ic_action_device_camera
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    val camManager = net.osmand.plus.plugins.nautical.camera.NauticalCameraManager.getInstance(app)
                    camManager.slewToCoordinate(
                        targetLat = lat,
                        targetLon = lon,
                        label = String.format(Locale.US, app.getString(R.string.nautical_camera_target_point_fmt), lat, lon),
                        onSuccess = { target ->
                            val msg = String.format(
                                Locale.US,
                                app.getString(R.string.nautical_toast_camera_slewed_fmt),
                                target.bearingDeg, target.distanceNm
                            )
                            app.showToastMessage(msg)
                        },
                        onError = { err ->
                            app.showToastMessage(app.getString(net.osmand.plus.R.string.nautical_toast_camera_slew_error, err))
                        }
                    )
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_switches").apply {
                setTitleId(R.string.nautical_electrical_dashboard, mapActivity)
                icon = R.drawable.ic_action_nautical_battery_volt
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    NauticalElectricalDashboardBottomSheet.show(mapActivity.supportFragmentManager)
                    true
                }
            }
        )

        val isPortSet = tacticalStartManager?.isPortPinSet() == true
        adapter.addItem(
            ContextMenuItem("nautical_ping_port").apply {
                title = if (isPortSet) mapActivity.getString(R.string.nautical_clear_port_pin) else mapActivity.getString(R.string.nautical_ping_port_pin)
                icon = if (isPortSet) R.drawable.ic_action_remove else R.drawable.ic_action_flag
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    val loc = app.locationProvider.lastKnownLocation
                    val pinLat = loc?.latitude ?: lat
                    val pinLon = loc?.longitude ?: lon
                    if (isPortSet) {
                        val options = arrayOf(
                            mapActivity.getString(R.string.nautical_pin_update_location),
                            mapActivity.getString(R.string.nautical_pin_clear_action)
                        )
                        MaterialAlertDialogBuilder(mapActivity)
                            .setTitle(R.string.nautical_pin_options_title)
                            .setItems(options) { _, which ->
                                if (which == 0) {
                                    tacticalStartManager?.setPortPin(pinLat, pinLon)
                                    app.showToastMessage(R.string.nautical_port_pin_set)
                                } else {
                                    tacticalStartManager?.clearPortPin()
                                    app.showToastMessage(R.string.nautical_pin_cleared)
                                }
                                onRequestRefresh()
                                app.osmandMap?.refreshMap()
                            }
                            .setNegativeButton(R.string.shared_string_cancel, null)
                            .showWithNightTreatment()
                    } else {
                        tacticalStartManager?.setPortPin(pinLat, pinLon)
                        app.showToastMessage(R.string.nautical_port_pin_set)
                        onRequestRefresh()
                        app.osmandMap?.refreshMap()
                    }
                    true
                }
            }
        )

        val isStbdSet = tacticalStartManager?.isStarboardPinSet() == true
        adapter.addItem(
            ContextMenuItem("nautical_ping_stbd").apply {
                title = if (isStbdSet) mapActivity.getString(R.string.nautical_clear_stbd_pin) else mapActivity.getString(R.string.nautical_ping_stbd_pin)
                icon = if (isStbdSet) R.drawable.ic_action_remove else R.drawable.ic_action_flag
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    val loc = app.locationProvider.lastKnownLocation
                    val pinLat = loc?.latitude ?: lat
                    val pinLon = loc?.longitude ?: lon
                    if (isStbdSet) {
                        val options = arrayOf(
                            mapActivity.getString(R.string.nautical_pin_update_location),
                            mapActivity.getString(R.string.nautical_pin_clear_action)
                        )
                        MaterialAlertDialogBuilder(mapActivity)
                            .setTitle(R.string.nautical_pin_options_title)
                            .setItems(options) { _, which ->
                                if (which == 0) {
                                    tacticalStartManager?.setStarboardPin(pinLat, pinLon)
                                    app.showToastMessage(R.string.nautical_stbd_pin_set)
                                } else {
                                    tacticalStartManager?.clearStarboardPin()
                                    app.showToastMessage(R.string.nautical_pin_cleared)
                                }
                                onRequestRefresh()
                                app.osmandMap?.refreshMap()
                            }
                            .setNegativeButton(R.string.shared_string_cancel, null)
                            .showWithNightTreatment()
                    } else {
                        tacticalStartManager?.setStarboardPin(pinLat, pinLon)
                        app.showToastMessage(R.string.nautical_stbd_pin_set)
                        onRequestRefresh()
                        app.osmandMap?.refreshMap()
                    }
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_anchor_watch").apply {
                setTitleId(R.string.nautical_anchor_label, mapActivity)
                icon = R.drawable.ic_action_anchor
                selected = app.settings.NAUTICAL_ANCHOR_LAT.get() != 0.0
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    net.osmand.plus.plugins.nautical.ui.anchor.AnchorWatchDialogFragment.show(mapActivity.supportFragmentManager)
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_ebl_vrm").apply {
                setTitleId(R.string.nautical_ebl_vrm, mapActivity)
                icon = R.drawable.ic_action_direction_compass
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    val state = engine?.getCurrentState()
                    val loc = app.locationProvider.lastKnownLocation
                    val vesselLat = state?.latitude ?: loc?.latitude
                    val vesselLon = state?.longitude ?: loc?.longitude

                    if (vesselLat != null && vesselLon != null) {
                        val distMeters = net.osmand.util.MapUtils.getDistance(vesselLat, vesselLon, lat, lon)
                        val distNm = distMeters / 1852.0
                        val dLon = Math.toRadians(lon - vesselLon)
                        val y = Math.sin(dLon) * Math.cos(Math.toRadians(lat))
                        val x = Math.cos(Math.toRadians(vesselLat)) * Math.sin(Math.toRadians(lat)) - Math.sin(Math.toRadians(vesselLat)) * Math.cos(Math.toRadians(lat)) * Math.cos(dLon)
                        val trueBearing = (Math.toDegrees(Math.atan2(y, x)) + 360.0) % 360.0
                        val magVar = state?.magneticVariation ?: 0.0
                        val magBearing = (trueBearing - Math.toDegrees(magVar) + 360.0) % 360.0

                        val msg = String.format(
                            Locale.US,
                            app.getString(R.string.nautical_ebl_vrm_msg_fmt),
                            distNm, distMeters, trueBearing, magBearing
                        )
                        MaterialAlertDialogBuilder(mapActivity)
                            .setTitle(R.string.nautical_ebl_vrm)
                            .setMessage(msg)
                            .setPositiveButton(R.string.shared_string_ok, null)
                            .setNeutralButton(R.string.nautical_steer_here) { _, _ ->
                                autopilot?.sendActiveWaypoint(lat, lon)
                                app.showToastMessage(R.string.nautical_command_sent)
                            }
                            .showWithNightTreatment()
                    } else {
                        app.showToastMessage(R.string.nautical_error_no_gps)
                    }
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_add_tactical_waypoint").apply {
                setTitleId(R.string.nautical_add_tactical_waypoint, mapActivity)
                icon = R.drawable.ic_action_flag
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    val currentPoints = engine?.getRoutePoints()?.toMutableList() ?: mutableListOf()
                    currentPoints.add(Pair(lat, lon))
                    engine?.loadRoute(currentPoints)
                    app.showToastMessage(app.getString(net.osmand.plus.R.string.nautical_toast_tactical_waypoint_added, currentPoints.size))
                    onRequestRefresh()
                    app.osmandMap?.refreshMap()
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_navigate_weather_route_here").apply {
                setTitleId(R.string.nautical_navigate_weather_route_here, mapActivity)
                icon = R.drawable.ic_action_plan_route
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    app.settings.NAUTICAL_TACTICAL_TARGET_LAT.set(lat)
                    app.settings.NAUTICAL_TACTICAL_TARGET_LON.set(lon)
                    net.osmand.plus.plugins.nautical.routing.ui.WeatherRoutingConfigBottomSheet.show(mapActivity.supportFragmentManager, lat, lon)
                    true
                }
            }
        )

        if (app.settings.NAUTICAL_ANCHOR_PREVIEW_LAT.get() != 0.0) {
            adapter.addItem(
                ContextMenuItem("nautical_anchor_set_preview").apply {
                    setTitleId(R.string.nautical_adjust_anchor_here, mapActivity)
                    icon = R.drawable.ic_action_anchor
                    applyNauticalStyle()
                    setListener { _, _, _, _ ->
                        app.settings.NAUTICAL_ANCHOR_PREVIEW_LAT.set(lat)
                        app.settings.NAUTICAL_ANCHOR_PREVIEW_LON.set(lon)
                        app.showToastMessage(R.string.nautical_anchor_moved_to_tap)
                        app.osmandMap?.refreshMap()
                        true
                    }
                }
            )
        }

        adapter.addItem(
            ContextMenuItem("nautical_autopilot_mode").apply {
                val modeRes = when (engine?.getCurrentState()?.autopilotState) {
                    // EB3-01: the parser keeps the raw server value, and a
                    // spec-conformant server sends "route" where pypilot sends
                    // "track"; both spellings are the same route-following mode.
                    "track", "route" -> R.string.nautical_mode_track_short
                    "wind" -> R.string.nautical_mode_wind_short
                    "auto" -> R.string.nautical_mode_auto_short
                    else -> R.string.nautical_mode_standby
                }
                val mode = autopilot?.let { " (${app.getString(modeRes)})" } ?: ""
                title = app.getString(R.string.nautical_autopilot) + mode
                icon = R.drawable.ic_action_settings
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    val options = arrayOf<CharSequence>(
                        app.getString(R.string.nautical_autopilot_mode_standby),
                        app.getString(R.string.nautical_autopilot_mode_track),
                        app.getString(R.string.nautical_autopilot_mode_wind)
                    )
                    val values = arrayOf("standby", "track", "wind")
                    MaterialAlertDialogBuilder(mapActivity)
                        .setTitle(R.string.nautical_autopilot)
                        .setItems(options) { _, which ->
                            autopilot?.setAutopilotMode(values[which])
                        }
                        .showWithNightTreatment()
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_maneuvers_menu").apply {
                setTitleId(R.string.nautical_maneuver_menu, mapActivity)
                icon = R.drawable.ic_action_sail_boat_dark
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    NauticalManeuversBottomSheet.show(mapActivity.supportFragmentManager, lat, lon)
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("mob_maneuver").apply {
                setTitleId(R.string.nautical_mob_label, mapActivity)
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    mobViewModel?.triggerMob(
                        LatLon(lat, lon),
                        MobTriggerSource.MAP
                    )
                    true
                }
            }
        )

        val multiplexer = SailingDependencyContainer.getNmeaMultiplexer(app, pluginScope)
        val recorder = multiplexer.recorder

        adapter.addItem(
            ContextMenuItem("nautical_replay_controls").apply {
                setTitleId(R.string.nautical_replay_title, mapActivity)
                icon = R.drawable.ic_action_play_dark
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    net.osmand.plus.plugins.nautical.replay.NmeaPlaybackControlBottomSheet.show(mapActivity.supportFragmentManager)
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_open_logbook_menu").apply {
                setTitleId(R.string.nautical_log_entries, mapActivity)
                icon = R.drawable.ic_action_note_dark
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    showSettings(mapActivity, SettingsScreenType.MARINE_LOGBOOK)
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_boat_ai").apply {
                setTitleId(R.string.nautical_boat_ai_title, mapActivity)
                icon = R.drawable.ic_action_message
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    showSettings(mapActivity, SettingsScreenType.BOAT_AI)
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_checklists_menu").apply {
                setTitleId(R.string.nautical_checklists, mapActivity)
                icon = R.drawable.ic_action_list_bullet
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    showSettings(mapActivity, SettingsScreenType.NAUTICAL_CHECKLISTS)
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_sail_inventory_menu").apply {
                setTitleId(R.string.nautical_sail_inventory_title, mapActivity)
                icon = R.drawable.ic_action_sail_boat_dark
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    showSettings(mapActivity, SettingsScreenType.SAIL_INVENTORY)
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_follow_gpx").apply {
                title = mapActivity.getString(R.string.nautical_follow_gpx_route)
                icon = R.drawable.ic_action_track_16
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    handleGpxSelection(mapActivity, engine)
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_export_trajectory").apply {
                title = app.getString(R.string.nautical_export_trajectory)
                icon = R.drawable.ic_action_export
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    if (pluginScope != null) {
                        exportCurrentTrajectory(mapActivity, engine, pluginScope)
                    }
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_clear_trajectory").apply {
                title = app.getString(R.string.nautical_clear_breadcrumbs)
                icon = R.drawable.ic_action_remove
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    engine?.clearTrajectory()
                    app.showToastMessage(R.string.nautical_breadcrumbs_cleared)
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_steer_id").apply {
                title = mapActivity.getString(R.string.nautical_steer_here)
                icon = R.drawable.ic_action_direction_compass
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    if (autopilot?.isConnected() == true) {
                        autopilot.sendActiveWaypoint(lat, lon)
                        app.showToastMessage(R.string.nautical_command_sent)
                    } else {
                        app.showToastMessage(R.string.nautical_autopilot_not_connected)
                    }
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_sync_routes").apply {
                title = app.getString(R.string.nautical_sync_routes_from_server)
                icon = R.drawable.ic_action_import
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    pluginScope?.launch {
                        val routes = engine?.fetchRoutesFromServer()
                        if (!routes.isNullOrEmpty()) {
                            val names = routes.values.map { (it.name ?: app.getString(R.string.nautical_unnamed_route)) as CharSequence }.toTypedArray()
                            val ids = routes.keys.toTypedArray()

                            app.runInUIThread {
                                MaterialAlertDialogBuilder(mapActivity)
                                    .setTitle(R.string.nautical_select_server_route)
                                    .setItems(names) { _, which: Int ->
                                        val routeId = ids[which]
                                        val selectedRoute = routes[routeId]

                                        MaterialAlertDialogBuilder(mapActivity)
                                            .setTitle(selectedRoute?.name ?: app.getString(R.string.nautical_route_actions))
                                            .setItems(arrayOf(app.getString(R.string.nautical_route_action_load), app.getString(R.string.nautical_route_action_update), app.getString(R.string.nautical_route_action_delete))) { _, actionIdx ->
                                                pluginScope.launch {
                                                    when (actionIdx) {
                                                        0 -> {
                                                            val fullRoute = engine?.getRestService()?.getRouteById(routeId)?.body()
                                                            (fullRoute ?: selectedRoute)?.feature?.geometry?.coordinates?.let { coords ->
                                                                val points = coords.map { Pair(it[1], it[0]) }
                                                                engine?.loadRoute(points)
                                                                app.showToastMessage(R.string.nautical_loaded_points, points.size)
                                                            }
                                                        }
                                                        1 -> {
                                                            val activePoints = engine?.getRoutePoints() ?: emptyList()
                                                            if (activePoints.isNotEmpty()) {
                                                                engine?.updateRouteOnServer(routeId, selectedRoute?.name ?: app.getString(R.string.nautical_updated_route_name), activePoints)
                                                            }
                                                        }
                                                        2 -> {
                                                            engine?.deleteRouteFromServer(routeId)
                                                        }
                                                    }
                                                }
                                            }
                                            .showWithNightTreatment()
                                    }
                                    .showWithNightTreatment()
                            }
                        } else {
                            app.showToastMessage(R.string.nautical_no_routes_found_on_server)
                        }
                    }
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_sync_charts").apply {
                setTitleId(R.string.nautical_server_charts, mapActivity)
                icon = R.drawable.ic_action_world_globe
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    pluginScope?.launch {
                        val charts = engine?.getRestService()?.getCharts()?.body()
                        if (!charts.isNullOrEmpty()) {
                            val names = charts.values.map { (it.name ?: it.identifier) as CharSequence }.toTypedArray()
                            app.runInUIThread {
                                MaterialAlertDialogBuilder(mapActivity)
                                    .setTitle(R.string.nautical_server_charts)
                                    .setItems(names) { _, which ->
                                        val chart = charts.values.toList()[which]
                                        app.settings.NAUTICAL_ACTIVE_SERVER_CHART.set(chart.identifier)
                                        app.settings.NAUTICAL_SHOW_RASTER_CHARTS.set(true)
                                        app.showToastMessage(app.getString(R.string.nautical_chart_overlay_enabled, chart.name ?: chart.identifier))
                                        app.osmandMap.refreshMap()
                                    }
                                    .showWithNightTreatment()
                            }
                        } else {
                            app.showToastMessage(R.string.nautical_no_charts_on_server)
                        }
                    }
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_upload_route").apply {
                title = app.getString(R.string.nautical_upload_route_to_server)
                icon = R.drawable.ic_action_export
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    val name = app.getString(R.string.nautical_uploaded_route_name_fmt, System.currentTimeMillis())
                    pluginScope?.launch {
                        engine?.uploadActiveRouteToSignalK(name)
                    }
                    true
                }
            }
        )

        adapter.addItem(
            ContextMenuItem("nautical_weather_route").apply {
                title = mapActivity.getString(R.string.nautical_calculate_weather_route)
                icon = R.drawable.ic_action_wind
                applyNauticalStyle()
                setListener { _, _, _, _ ->
                    app.settings.NAUTICAL_TACTICAL_TARGET_LAT.set(lat)
                    app.settings.NAUTICAL_TACTICAL_TARGET_LON.set(lon)
                    net.osmand.plus.plugins.nautical.routing.ui.WeatherRoutingConfigBottomSheet.show(mapActivity.supportFragmentManager, lat, lon)
                    true
                }
            }
        )

        val activeRoute = engine?.getRoutePoints() ?: emptyList()
        if (activeRoute.isNotEmpty()) {
            adapter.addItem(
                ContextMenuItem("nautical_export_route_active").apply {
                    setTitleId(R.string.nautical_export_route_gpx, mapActivity)
                    icon = R.drawable.ic_action_export
                    applyNauticalStyle()
                    setListener { _, _, _, _ ->
                        pluginScope?.launch {
                            val file = GpxStreamer(app).exportRoute(activeRoute)
                            if (file != null) {
                                app.showToastMessage(R.string.nautical_export_route_success, file.name)
                            } else {
                                app.showToastMessage(R.string.nautical_export_route_failed)
                            }
                        }
                        true
                    }
                }
            )
        }

        routingViewModel?.optimalRoute?.value?.let { weatherRoute ->
            adapter.addItem(
                ContextMenuItem("nautical_export_weather_route").apply {
                    title = app.getString(R.string.nautical_export_weather_route_gpx)
                    icon = R.drawable.ic_action_export
                    applyNauticalStyle()
                    setListener { _, _, _, _ ->
                        pluginScope?.launch {
                            val file = GpxStreamer(app).exportRouteGpx(weatherRoute)
                            if (file != null) {
                                app.showToastMessage(R.string.nautical_export_route_success, file.name)
                            } else {
                                app.showToastMessage(R.string.nautical_export_route_failed)
                            }
                        }
                        true
                    }
                }
            )
        }

        vhfPoiLayer?.registerContextMenuActions(adapter, obj)
        skWaypointLayer?.registerContextMenuActions(adapter, obj)

        if (obj is AisObject) {
            adapter.addItem(
                ContextMenuItem("nautical_ais_details").apply {
                    setTitleId(R.string.nautical_vessel_details, mapActivity)
                    icon = R.drawable.ic_action_info
                    applyNauticalStyle()
                    setListener { _, _, _, _ ->
                        NauticalAisDetailsDialog.show(mapActivity.supportFragmentManager, obj.mmsi)
                        true
                    }
                }
            )
        }

        // E66: E62's named follow-up - one-tap "Hide this class" for a
        // tapped S-57 feature, persisted through the same per-object-class
        // override machinery the mariner objects sheet drives (the sheet
        // remains the review/revert surface).
        if (obj is S57Object) {
            adapter.addItem(
                ContextMenuItem("nautical_hide_mariner_object_class").apply {
                    setTitleId(R.string.nautical_hide_mariner_class, mapActivity)
                    icon = R.drawable.ic_action_layers
                    applyNauticalStyle()
                    setListener { _, _, _, _ ->
                        val overrides = S52MarinerOverrides.read(app).toMutableMap()
                        overrides[obj.acronym] = S52MarinerOverrides.Override.HIDE
                        S52MarinerOverrides.write(app, overrides)
                        app.showToastMessage(R.string.nautical_mariner_class_hidden, obj.acronym)
                        onRequestRefresh()
                        app.osmandMap?.refreshMap()
                        true
                    }
                }
            )
        }
    }
}
