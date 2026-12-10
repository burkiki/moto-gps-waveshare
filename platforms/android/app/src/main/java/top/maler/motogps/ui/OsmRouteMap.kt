package top.maler.motogps.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.RectF
import android.view.MotionEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import top.maler.motogps.gateway.ProtomapsSource
import top.maler.motogps.model.WGS84Point
import top.maler.motogps.nav.RoutePreviewCandidate

/**
 * Route choice on a real OpenStreetMap background (streets, water, parks,
 * place names), rendered by MapLibre from the same Protomaps build the round
 * display uses. No API key. Tap a grey route to choose it. Only for
 * OpenStreetMap routes: their coordinates are plain WGS84, like the map.
 * Falls back to the plain drawing when the map source can't be reached.
 */
@Composable
fun OsmRouteMap(
    candidates: List<RoutePreviewCandidate>,
    selectedId: String?,
    origin: WGS84Point?,
    destination: WGS84Point,
    description: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var styleJson by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        styleJson = try {
            styleFor(context, ProtomapsSource.shared.currentBuildUrl())
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
            null
        }
    }
    val json = styleJson
    if (failed || json == null) {
        RouteOverviewMap(candidates, selectedId, origin, destination, description, modifier)
        return
    }

    val currentSelect by rememberUpdatedState(onSelect)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val holder = remember { MapHolder() }
    val mapView = remember {
        MapLibre.getInstance(context.applicationContext)
        MapView(context).apply {
            onCreate(null)
            holder.density = resources.displayMetrics.density
            getMapAsync { map ->
                holder.map = map
                map.uiSettings.apply {
                    isRotateGesturesEnabled = false
                    isTiltGesturesEnabled = false
                    isCompassEnabled = false
                    isLogoEnabled = false // OSM / Protomaps attribution stays via the (i) button.
                }
                map.setStyle(Style.Builder().fromJson(json)) { style ->
                    addRouteLayers(style)
                    holder.style = style
                    holder.render(fitCamera = true)
                }
                map.addOnMapClickListener { latLng ->
                    val point = map.projection.toScreenLocation(latLng)
                    val slop = 24 * resources.displayMetrics.density
                    val hit = map.queryRenderedFeatures(
                        RectF(point.x - slop, point.y - slop, point.x + slop, point.y + slop), ALTERNATIVE_LAYER,
                    ).firstOrNull()?.getStringProperty("id")
                    if (hit != null) currentSelect(hit)
                    hit != null
                }
            }
        }
    }
    holder.update(candidates, selectedId, origin, destination)

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) mapView.onStart()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) mapView.onResume()
        onDispose {
            lifecycle.removeObserver(observer)
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }

    Box(modifier.semantics { contentDescription = description }) {
        AndroidView(
            factory = {
                mapView.apply {
                    // Keep pans and pinches on the map instead of scrolling the page.
                    @SuppressLint("ClickableViewAccessibility")
                    setOnTouchListener { view, event ->
                        if (event.actionMasked == MotionEvent.ACTION_DOWN) view.parent?.requestDisallowInterceptTouchEvent(true)
                        false
                    }
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private class MapHolder {
    var map: MapLibreMap? = null
    var style: Style? = null
    var density: Float = 2f
    private var candidates: List<RoutePreviewCandidate> = emptyList()
    private var selectedId: String? = null
    private var origin: WGS84Point? = null
    private var destination: WGS84Point? = null
    private var fittedFor: List<String> = emptyList()

    fun update(candidates: List<RoutePreviewCandidate>, selectedId: String?, origin: WGS84Point?, destination: WGS84Point) {
        val routesChanged = candidates.map { it.id } != this.candidates.map { it.id }
        this.candidates = candidates
        this.selectedId = selectedId
        this.origin = origin
        this.destination = destination
        render(fitCamera = routesChanged)
    }

    fun render(fitCamera: Boolean) {
        val style = style ?: return
        val map = map ?: return
        val routes = candidates.map { candidate ->
            Feature.fromGeometry(
                LineString.fromLngLats(candidate.route.polyline.map { Point.fromLngLat(it.longitudeDeg, it.latitudeDeg) }),
            ).apply {
                addStringProperty("id", candidate.id)
                addBooleanProperty("selected", candidate.id == selectedId)
            }
        }
        style.getSourceAs<GeoJsonSource>(ROUTE_SOURCE)?.setGeoJson(FeatureCollection.fromFeatures(routes))
        val endpoints = listOfNotNull(
            origin?.let { Feature.fromGeometry(Point.fromLngLat(it.longitudeDeg, it.latitudeDeg)).apply { addStringProperty("kind", "origin") } },
            destination?.let { Feature.fromGeometry(Point.fromLngLat(it.longitudeDeg, it.latitudeDeg)).apply { addStringProperty("kind", "destination") } },
        )
        style.getSourceAs<GeoJsonSource>(ENDPOINT_SOURCE)?.setGeoJson(FeatureCollection.fromFeatures(endpoints))

        val ids = candidates.map { it.id }
        if (!fitCamera && fittedFor == ids) return
        val points = candidates.flatMap { it.route.polyline }.map { LatLng(it.latitudeDeg, it.longitudeDeg) } +
            listOfNotNull(origin, destination).map { LatLng(it.latitudeDeg, it.longitudeDeg) }
        if (points.size < 2) return
        val bounds = LatLngBounds.Builder().includes(points).build()
        val pad = (36 * density).toInt()
        map.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds, pad, pad, pad, pad))
        fittedFor = ids
    }
}

private const val ROUTE_SOURCE = "moto-routes"
private const val ENDPOINT_SOURCE = "moto-endpoints"
private const val ALTERNATIVE_LAYER = "moto-route-alternative"

private fun addRouteLayers(style: Style) {
    style.addSource(GeoJsonSource(ROUTE_SOURCE))
    style.addSource(GeoJsonSource(ENDPOINT_SOURCE))
    val selected = Expression.eq(Expression.get("selected"), Expression.literal(true))
    val notSelected = Expression.eq(Expression.get("selected"), Expression.literal(false))
    val round = arrayOf(PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND))
    style.addLayer(
        LineLayer("moto-route-casing", ROUTE_SOURCE).withProperties(
            *round, PropertyFactory.lineColor("#0B0B0F"), PropertyFactory.lineWidth(9f),
        ),
    )
    style.addLayer(
        LineLayer(ALTERNATIVE_LAYER, ROUTE_SOURCE).withFilter(notSelected).withProperties(
            *round, PropertyFactory.lineColor("#9AA0A6"), PropertyFactory.lineWidth(5f),
        ),
    )
    style.addLayer(
        LineLayer("moto-route-selected", ROUTE_SOURCE).withFilter(selected).withProperties(
            *round, PropertyFactory.lineColor("#1E88FF"), PropertyFactory.lineWidth(6f),
        ),
    )
    style.addLayer(
        CircleLayer("moto-endpoints", ENDPOINT_SOURCE).withProperties(
            PropertyFactory.circleRadius(8f),
            PropertyFactory.circleStrokeWidth(3f),
            PropertyFactory.circleStrokeColor("#FFFFFF"),
            PropertyFactory.circleColor(
                Expression.match(
                    Expression.get("kind"), Expression.literal("#1E88FF"),
                    Expression.stop("destination", "#FF3B30"),
                ),
            ),
        ),
    )
}

/** Bundled Protomaps "dark" style for the app language, pointed at the current build. */
private fun styleFor(context: Context, buildUrl: String): String {
    val language = when (Locale.getDefault().language) {
        "nl" -> "nl"
        "zh" -> "zh"
        else -> "en"
    }
    val template = context.assets.open("map/protomaps-dark-$language.json").use { it.readBytes().toString(Charsets.UTF_8) }
    return template.replace("__PMTILES_URL__", buildUrl)
}
