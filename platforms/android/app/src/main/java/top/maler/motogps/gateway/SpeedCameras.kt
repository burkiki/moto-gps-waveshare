package top.maler.motogps.gateway

import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import top.maler.motogps.model.RoutePlan
import top.maler.motogps.model.WGS84Point

/** A fixed speed camera on the route, as mapped in OpenStreetMap. */
data class SpeedCamera(val id: Long, val offsetM: Double, val maxSpeedKph: Int?)

/**
 * Fixed speed cameras (OSM highway=speed_camera) within 40 m of the route,
 * from the public Overpass servers, trying the next server when one fails or
 * answers with an error page instead of JSON. OSM coverage is incomplete:
 * no camera found does not mean there is none.
 */
class SpeedCameras(
    private val servers: List<String> = DEFAULT_SERVERS,
    private val http: OkHttpClient = GatewayClient.sharedHttpClient,
) {
    suspend fun alongRoute(plan: RoutePlan): List<SpeedCamera> {
        val points = routePoints(plan)
        if (points.size < 2) return emptyList()
        val query = query(points)
        var lastError: Throwable? = null
        for (server in servers) {
            val result = runCatching { fetch(server, query) }
            result.onSuccess { payload -> return project(points, plan.totalDistanceM, payload) }
            lastError = result.exceptionOrNull()
        }
        throw lastError ?: GatewayException.HttpStatus(0)
    }

    private suspend fun fetch(server: String, query: String): JsonObject {
        val request = Request.Builder()
            .url(server)
            .header("User-Agent", "Glimpse-Android")
            .post(FormBody.Builder().add("data", query).build())
            .build()
        val response = http.newBuilder().callTimeout(TIMEOUT_S, TimeUnit.SECONDS).build().newCall(request).await()
        return response.use {
            if (it.code !in 200..299) throw GatewayException.HttpStatus(it.code)
            val text = withContext(Dispatchers.IO) { it.body?.string().orEmpty() }
            // Overpass reports server trouble as an HTML page with status 200.
            val payload = runCatching { gatewayJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            if (payload == null || payload["elements"] !is JsonArray) throw GatewayException.HttpStatus(502)
            payload
        }
    }

    companion object {
        val DEFAULT_SERVERS = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.private.coffee/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
            "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
        )
        private const val TIMEOUT_S = 30L
        const val NEAR_ROUTE_M = 40.0
        private const val MAXIMUM_QUERY_POINTS = 400
        private const val QUERY_SPACING_M = 60.0

        internal fun routePoints(plan: RoutePlan): List<WGS84Point> =
            plan.polyline.map { WGS84Point(longitudeDeg = it.longitudeDeg, latitudeDeg = it.latitudeDeg) }

        /** Overpass `around` with a line: points must be close enough that the 40 m corridor has no gaps. */
        fun query(points: List<WGS84Point>): String {
            val total = DirectOsmClient.cumulativeDistances(points).last()
            val spacing = maxOf(QUERY_SPACING_M, total / MAXIMUM_QUERY_POINTS)
            val thinned = Gpx.thinned(points, spacing)
            // A straight line between two thinned points is covered by `around` on the polyline.
            val coordinates = thinned.joinToString(",") {
                "%.5f,%.5f".format(Locale.ROOT, it.latitudeDeg, it.longitudeDeg)
            }
            return "[out:json][timeout:25];node(around:${NEAR_ROUTE_M.toInt()},$coordinates)[\"highway\"=\"speed_camera\"];out;"
        }

        /** Places each camera at its distance along the route; drops those not on it. */
        fun project(points: List<WGS84Point>, totalDistanceM: Double, payload: JsonObject): List<SpeedCamera> {
            val cumulative = DirectOsmClient.cumulativeDistances(points)
            val scale = if (cumulative.last() > 0) totalDistanceM / cumulative.last() else 1.0
            val elements = payload["elements"] as? JsonArray ?: return emptyList()
            return elements.mapNotNull { element ->
                val node = element as? JsonObject ?: return@mapNotNull null
                val id = (node["id"] as? JsonPrimitive)?.content?.toLongOrNull() ?: return@mapNotNull null
                val lat = (node["lat"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: return@mapNotNull null
                val lon = (node["lon"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: return@mapNotNull null
                val tags = node["tags"] as? JsonObject
                val maxSpeed = (tags?.get("maxspeed") as? JsonPrimitive)?.content
                    ?.trim()?.takeWhile { it.isDigit() }?.toIntOrNull()
                val camera = WGS84Point(longitudeDeg = lon, latitudeDeg = lat)
                var best = Double.MAX_VALUE
                var bestOffset = 0.0
                for (i in 0 until points.size - 1) {
                    val (distance, fraction) = distanceToSegment(camera, points[i], points[i + 1])
                    if (distance < best) {
                        best = distance
                        bestOffset = (cumulative[i] + fraction * (cumulative[i + 1] - cumulative[i])) * scale
                    }
                }
                if (best > NEAR_ROUTE_M + 10) null else SpeedCamera(id, bestOffset, maxSpeed)
            }.distinctBy { it.id }.sortedBy { it.offsetM }
        }

        /** Flat-earth projection, fine over one route segment. */
        private fun distanceToSegment(p: WGS84Point, a: WGS84Point, b: WGS84Point): Pair<Double, Double> {
            val metresPerDegLat = 111_320.0
            val metresPerDegLon = 111_320.0 * kotlin.math.cos(Math.toRadians(a.latitudeDeg))
            val bx = (b.longitudeDeg - a.longitudeDeg) * metresPerDegLon
            val by = (b.latitudeDeg - a.latitudeDeg) * metresPerDegLat
            val px = (p.longitudeDeg - a.longitudeDeg) * metresPerDegLon
            val py = (p.latitudeDeg - a.latitudeDeg) * metresPerDegLat
            val lengthSq = bx * bx + by * by
            val t = if (lengthSq <= 0) 0.0 else ((px * bx + py * by) / lengthSq).coerceIn(0.0, 1.0)
            val dx = px - t * bx
            val dy = py - t * by
            return kotlin.math.sqrt(dx * dx + dy * dy) to t
        }
    }
}

/** Says "Speed camera ahead" once per camera, about 12 seconds before it. */
class SpeedCameraAlerts {
    private val announced = HashSet<Long>()

    fun reset() = announced.clear()

    /** The camera to announce now, if any. */
    fun due(cameras: List<SpeedCamera>, progressM: Double, speedKph: Double): SpeedCamera? {
        val lead = maxOf(MINIMUM_LEAD_M, speedKph / 3.6 * LEAD_S)
        val camera = cameras.firstOrNull { it.id !in announced && it.offsetM >= progressM - 20 && it.offsetM - progressM <= lead }
            ?: return null
        announced += camera.id
        return camera
    }

    /** Next camera still ahead, for the ride screen. */
    fun next(cameras: List<SpeedCamera>, progressM: Double): SpeedCamera? =
        cameras.firstOrNull { it.offsetM >= progressM - 20 }

    companion object {
        const val MINIMUM_LEAD_M = 300.0
        const val LEAD_S = 12.0
    }
}
