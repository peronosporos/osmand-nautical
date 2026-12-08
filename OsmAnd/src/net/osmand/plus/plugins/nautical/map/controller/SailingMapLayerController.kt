package net.osmand.plus.plugins.nautical.map.controller

import net.osmand.plus.activities.MapActivity
import net.osmand.plus.plugins.nautical.dr.ui.DeadReckoningMapLayer
import net.osmand.plus.plugins.nautical.hazard.ui.DynamicHazardLayer
import net.osmand.plus.plugins.nautical.hazard.ui.NavtexMapLayer
import net.osmand.plus.plugins.nautical.laylines.ui.SailingLaylinesMapLayer
import net.osmand.plus.plugins.nautical.map.layers.WeatherRoutingMapLayer
import net.osmand.plus.plugins.nautical.mob.ui.MobMapLayer
import net.osmand.plus.plugins.nautical.s57.S57SpatialIndex
import net.osmand.plus.plugins.nautical.s57.ui.S57MapLayer
import net.osmand.plus.plugins.nautical.ui.anchor.AnchorWatchMapLayer

class SailingMapLayerController(private val mapActivity: MapActivity, s57SpatialIndex: S57SpatialIndex? = null) {

    val laylinesLayer = SailingLaylinesMapLayer(mapActivity)
    private val weatherRoutingLayer = WeatherRoutingMapLayer(mapActivity)
    val mobLayer = MobMapLayer(mapActivity)
    val drLayer = DeadReckoningMapLayer(mapActivity)
    val anchorLayer = AnchorWatchMapLayer(mapActivity)
    val navtexLayer = NavtexMapLayer(mapActivity)
    val hazardLayer = DynamicHazardLayer(mapActivity)
    val localMbtilesLayer = net.osmand.plus.plugins.nautical.raster.LocalMbtilesLayer(mapActivity)
    val localKapLayer = net.osmand.plus.plugins.nautical.raster.LocalKapLayer(mapActivity)
    val skPmtilesLayer = net.osmand.plus.plugins.nautical.raster.SignalKPmtilesLayer(mapActivity)
    val localPmtilesLayer = net.osmand.plus.plugins.nautical.raster.LocalPmtilesLayer(mapActivity)
    val s57Layer = s57SpatialIndex?.let { S57MapLayer(mapActivity, it) }

    fun registerLayers() {
        updateLayerVisibility()
    }

    fun updateLayerVisibility() {
        val mapView = mapActivity.mapView
        val settings = mapActivity.app.settings

        // 1. Raster Charts (Z = 1.10f): local MBTiles imports drawn by
        // LocalMbtilesLayer (EB8-09) and KAP imports drawn by LocalKapLayer
        // (EB8-04); MarineRasterMapLayer never rendered a tile and is
        // retired with RasterChartManager.
        if (settings.NAUTICAL_SHOW_RASTER_CHARTS.get()) {
            if (!mapView.layers.contains(localMbtilesLayer)) mapView.addLayer(localMbtilesLayer, 1.10f)
            if (!mapView.layers.contains(localKapLayer)) mapView.addLayer(localKapLayer, 1.10f)
        } else {
            mapView.removeLayer(localMbtilesLayer)
            mapView.removeLayer(localKapLayer)
        }

        // 2. PMTiles (Z = 1.20f server overlay, 1.15f local imports): one
        // display toggle governs both PMTiles sources (EB8-05).
        if (settings.NAUTICAL_SHOW_PMTILES.get()) {
            if (!mapView.layers.contains(skPmtilesLayer)) mapView.addLayer(skPmtilesLayer, 1.20f)
            if (!mapView.layers.contains(localPmtilesLayer)) mapView.addLayer(localPmtilesLayer, 1.15f)
        } else {
            mapView.removeLayer(skPmtilesLayer)
            mapView.removeLayer(localPmtilesLayer)
        }

        // 3. S-57 Vector Objects (Z = 1.30f)
        s57Layer?.let {
            if (settings.NAUTICAL_SHOW_S57_CHARTS.get()) {
                if (!mapView.layers.contains(it)) mapView.addLayer(it, 1.30f)
            } else {
                mapView.removeLayer(it)
            }
        }

        // GRIB (formerly block 4): single instance owned by NauticalLayerManager
        // (module-gated, driven by GribTimeScrubberView / GribManagerBottomSheet).
        // This controller's duplicate instance was removed; the display toggle
        // now gates rendering inside OceanographicGribMapLayer.onDraw.

        // 4. Weather Routing & Isochrones (Z = 3.10f)
        if (weatherRoutingLayer.optimalRouteResult != null) {
            if (!mapView.layers.contains(weatherRoutingLayer)) mapView.addLayer(weatherRoutingLayer, 3.10f)
        } else {
            mapView.removeLayer(weatherRoutingLayer)
        }

        // 5. Sailing Laylines & Dead Reckoning (Z = 3.20f)
        if (settings.NAUTICAL_SHOW_LAYLINES.get()) {
            if (!mapView.layers.contains(laylinesLayer)) mapView.addLayer(laylinesLayer, 3.20f)
        } else {
            mapView.removeLayer(laylinesLayer)
        }

        if (settings.NAUTICAL_DR_START_TIME.get() != 0L) {
            if (!mapView.layers.contains(drLayer)) mapView.addLayer(drLayer, 3.20f)
        } else {
            mapView.removeLayer(drLayer)
        }

        // 6. Navtex & Hazards (Z = 4.10f)
        if (settings.NAVTEX_MAX_DISTANCE.get() > 0f) {
            if (!mapView.layers.contains(navtexLayer)) mapView.addLayer(navtexLayer, 4.10f)
        } else {
            mapView.removeLayer(navtexLayer)
        }

        if (!mapView.layers.contains(hazardLayer)) {
            mapView.addLayer(hazardLayer, 4.10f)
        }

        // 7. Anchor Watch (Z = 4.80f)
        if (settings.NAUTICAL_ANCHOR_LAT.get() != 0.0) {
            if (!mapView.layers.contains(anchorLayer)) mapView.addLayer(anchorLayer, 4.80f)
        } else {
            mapView.removeLayer(anchorLayer)
        }

        // 8. MOB Emergency (Z = 5.50f)
        if (settings.NAUTICAL_MOB_ACTIVE.get()) {
            if (!mapView.layers.contains(mobLayer)) mapView.addLayer(mobLayer, 5.50f)
        } else {
            mapView.removeLayer(mobLayer)
        }
    }

    fun unregisterLayers() {
        val mapView = mapActivity.mapView
        mapView.removeLayer(localMbtilesLayer)
        mapView.removeLayer(localKapLayer)
        mapView.removeLayer(skPmtilesLayer)
        mapView.removeLayer(localPmtilesLayer)
        s57Layer?.let { mapView.removeLayer(it) }
        mapView.removeLayer(laylinesLayer)
        mapView.removeLayer(weatherRoutingLayer)
        mapView.removeLayer(mobLayer)
        mapView.removeLayer(drLayer)
        mapView.removeLayer(anchorLayer)
        mapView.removeLayer(navtexLayer)
        mapView.removeLayer(hazardLayer)
    }

    fun setWeatherRoute(result: net.osmand.plus.plugins.nautical.routing.model.OptimalRouteResult?) {
        weatherRoutingLayer.optimalRouteResult = result
        mapActivity.mapView.refreshMap()
    }
}
