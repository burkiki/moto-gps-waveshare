package top.maler.motogps.gateway

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import top.maler.motogps.model.RoutePlan
import top.maler.motogps.model.TrafficLevel
import top.maler.motogps.model.TrafficSegment
import top.maler.motogps.model.WGS84Point

/**
 * Live traffic from TomTom for a route that Valhalla planned. The route's own
 * shape goes to TomTom as supporting points, so TomTom follows the same roads
 * and reports where the jams are and how long the ride takes with them. Needs
 * the rider's own (free) TomTom API key; without one nothing changes.
 */
class TomTomTraffic(
    private val key: () -> String?,
    private val baseUrl: String = DEFAULT_URL,
    private val http: OkHttpClient = GatewayClient.sharedHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Cached(val routeId: String, val atMs: Long, val plan: RoutePlan)

    @Volatile private var cached: Cached? = null

    val isConfigured: Boolean get() = !key().isNullOrBlank()

    /** [plan] with TomTom's traffic and travel time, or [plan] unchanged when that fails. */
    suspend fun withTraffic(plan: RoutePlan): RoutePlan {
        val apiKey = key()?.trim()?.takeIf { it.isNotEmpty() } ?: return plan
        cached?.let { if (it.routeId == plan.routeId && clock() - it.atMs < REUSE_MS) return it.plan }
        return try {
            val enriched = apply(plan, request(plan, apiKey))
            cached = Cached(plan.routeId, clock(), enriched)
            enriched
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Exception) {
            plan
        }
    }

    /** Checks a key with one short route in Amsterdam. */
    suspend fun test(apiKey: String): Boolean = runCatching {
        val url = "${baseUrl.trimEnd('/')}/52.3731,4.8925:52.3600,4.9000/json".toHttpUrl().newBuilder()
            .addQueryParameter("key", apiKey.trim()).build()
        val call = Request.Builder().url(url).get().build()
        http.newBuilder().callTimeout(TIMEOUT_S, TimeUnit.SECONDS).build().newCall(call).await().use { it.code == 200 }
    }.getOrDefault(false)

    private suspend fun request(plan: RoutePlan, apiKey: String): JsonObject {
        val points = supportingPoints(plan)
        val first = points.first()
        val last = points.last()
        val url = ("${baseUrl.trimEnd('/')}/${first.latitudeDeg},${first.longitudeDeg}:" +
            "${last.latitudeDeg},${last.longitudeDeg}/json").toHttpUrl().newBuilder()
            .addQueryParameter("key", apiKey)
            .addQueryParameter("traffic", "true")
            .addQueryParameter("sectionType", "traffic")
            .addQueryParameter("routeRepresentation", "polyline")
            .addQueryParameter("computeTravelTimeFor", "all")
            .addQueryParameter("travelMode", "motorcycle")
            .build()
        val body = buildJsonObject {
            put("supportingPoints", buildJsonArray {
                points.forEach { p -> add(buildJsonObject { put("latitude", p.latitudeDeg); put("longitude", p.longitudeDeg) }) }
            })
        }
        val call = Request.Builder().url(url).post(body.toString().toRequestBody(JSON)).build()
        val response = http.newBuilder().callTimeout(TIMEOUT_S, TimeUnit.SECONDS).build().newCall(call).await()
        return response.use {
            if (it.code !in 200..299) throw GatewayException.HttpStatus(it.code)
            val text = withContext(Dispatchers.IO) { it.body?.string().orEmpty() }
            gatewayJson.parseToJsonElement(text).jsonObject
        }
    }

    companion object {
        const val DEFAULT_URL = "https://api.tomtom.com/routing/1/calculateRoute"
        private const val TIMEOUT_S = 12L
        private const val REUSE_MS = 3 * 60_000L
        private const val MAXIMUM_SUPPORTING_POINTS = 1_000
        private val JSON = "application/json".toMediaType()

        internal fun supportingPoints(plan: RoutePlan): List<WGS84Point> {
            val all = plan.polyline.map { WGS84Point(longitudeDeg = it.longitudeDeg, latitudeDeg = it.latitudeDeg) }
            val spaced = Gpx.thinned(all, minimumSpacingM = maxOf(30.0, plan.totalDistanceM / MAXIMUM_SUPPORTING_POINTS))
            if (spaced.size <= MAXIMUM_SUPPORTING_POINTS) return spaced
            val step = (spaced.size - 1).toDouble() / (MAXIMUM_SUPPORTING_POINTS - 1)
            return List(MAXIMUM_SUPPORTING_POINTS) { spaced[Math.round(it * step).toInt()] }
        }

        /** TomTom's TRAFFIC sections become offsets along [plan]. */
        internal fun apply(plan: RoutePlan, payload: JsonObject): RoutePlan {
            val route = payload["routes"]?.jsonArray?.firstOrNull()?.jsonObject ?: return plan
            val points = route["legs"]?.jsonArray?.flatMap { leg ->
                leg.jsonObject["points"]?.jsonArray.orEmpty().map { p ->
                    val o = p.jsonObject
                    WGS84Point(longitudeDeg = o.number("longitude") ?: 0.0, latitudeDeg = o.number("latitude") ?: 0.0)
                }
            }.orEmpty()
            val summary = route["summary"]?.jsonObject
            val travelS = summary?.number("travelTimeInSeconds")?.toInt()
            if (points.size < 2) return plan
            val cumulative = DirectOsmClient.cumulativeDistances(points)
            val scale = if (cumulative.last() > 0) plan.totalDistanceM / cumulative.last() else 1.0
            val segments = route["sections"]?.jsonArray.orEmpty().mapNotNull { element ->
                val section = element.jsonObject
                if ((section["sectionType"] as? JsonPrimitive)?.content != "TRAFFIC") return@mapNotNull null
                val start = section.number("startPointIndex")?.toInt()?.coerceIn(0, points.lastIndex) ?: return@mapNotNull null
                val end = section.number("endPointIndex")?.toInt()?.coerceIn(0, points.lastIndex) ?: return@mapNotNull null
                if (end <= start) return@mapNotNull null
                val category = (section["simpleCategory"] as? JsonPrimitive)?.content
                val level = when {
                    category == "ROAD_CLOSURE" -> TrafficLevel.SEVERE
                    else -> when (section.number("magnitudeOfDelay")?.toInt()) {
                        1 -> TrafficLevel.SLOW
                        2 -> TrafficLevel.CONGESTED
                        3, 4 -> TrafficLevel.SEVERE
                        else -> TrafficLevel.SLOW
                    }
                }
                TrafficSegment(startOffsetM = cumulative[start] * scale, endOffsetM = cumulative[end] * scale, level = level)
            }.sortedBy { it.startOffsetM }
            return plan.copy(
                traffic = segments,
                totalDurationS = travelS?.takeIf { it > 0 } ?: plan.totalDurationS,
            )
        }

        private fun JsonObject.number(name: String): Double? = (this[name] as? JsonPrimitive)?.content?.toDoubleOrNull()
    }
}

/** The rider's TomTom key, set from the app's settings. */
object TrafficKeys {
    @Volatile var tomTom: String? = null
}
