package top.maler.motogps.gateway

import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import top.maler.motogps.model.PlaceSearchResult
import top.maler.motogps.model.RoutePlan
import top.maler.motogps.model.WGS84Point

/** A petrol station near the route, [offsetM] along it, [detourS] extra riding time. */
data class FuelStop(
    val id: String,
    val name: String,
    val address: String,
    val location: WGS84Point,
    val offsetM: Double,
    val detourS: Int,
)

/**
 * TomTom place search (businesses, brands, addresses) and search along a
 * route, with the rider's own key. Without a key the callers fall back to the
 * free OpenStreetMap search and there is no fuel search.
 */
class TomTomSearch(
    private val key: () -> String?,
    private val baseUrl: String = DEFAULT_URL,
    private val http: OkHttpClient = GatewayClient.sharedHttpClient,
) {
    val isConfigured: Boolean get() = !key().isNullOrBlank()

    suspend fun places(query: String, near: WGS84Point?): List<PlaceSearchResult> {
        val apiKey = requireKey()
        val url = "${baseUrl.trimEnd('/')}/search/${encode(query)}.json".toHttpUrl().newBuilder().apply {
            addQueryParameter("key", apiKey)
            addQueryParameter("limit", "12")
            addQueryParameter("language", language())
            if (near != null && near.isValid) {
                addQueryParameter("lat", "%.5f".format(Locale.ROOT, near.latitudeDeg))
                addQueryParameter("lon", "%.5f".format(Locale.ROOT, near.longitudeDeg))
            }
        }.build()
        return parsePlaces(send(Request.Builder().url(url).get().build()))
    }

    /** Petrol stations within a 10-minute detour, ahead of [fromOffsetM], in route order. */
    suspend fun fuelAlong(plan: RoutePlan, fromOffsetM: Double = 0.0): List<FuelStop> {
        val apiKey = requireKey()
        val (points, startOffsetM) = routeAhead(plan, fromOffsetM)
        if (points.size < 2) return emptyList()
        val url = "${baseUrl.trimEnd('/')}/searchAlongRoute/%20.json".toHttpUrl().newBuilder()
            .addQueryParameter("key", apiKey)
            .addQueryParameter("categorySet", FUEL_CATEGORY)
            .addQueryParameter("maxDetourTime", "600")
            .addQueryParameter("limit", "20")
            .addQueryParameter("sortBy", "detourOffset")
            .addQueryParameter("spreadingMode", "auto")
            .addQueryParameter("language", language())
            .build()
        val body = buildJsonObject {
            put("route", buildJsonObject {
                put("points", buildJsonArray {
                    points.forEach { p -> add(buildJsonObject { put("lat", p.latitudeDeg); put("lon", p.longitudeDeg) }) }
                })
            })
        }
        val request = Request.Builder().url(url).post(body.toString().toRequestBody(JSON)).build()
        return parseFuel(send(request), startOffsetM)
    }

    private fun requireKey(): String = key()?.trim()?.takeIf { it.isNotEmpty() } ?: throw GatewayException.Rejected("NO_KEY", "no TomTom key")

    private suspend fun send(request: Request): JsonObject {
        val response = http.newBuilder().callTimeout(TIMEOUT_S, TimeUnit.SECONDS).build().newCall(request).await()
        return response.use {
            if (it.code !in 200..299) throw GatewayException.HttpStatus(it.code)
            val text = withContext(Dispatchers.IO) { it.body?.string().orEmpty() }
            gatewayJson.parseToJsonElement(text).jsonObject
        }
    }

    companion object {
        const val DEFAULT_URL = "https://api.tomtom.com/search/2"
        private const val FUEL_CATEGORY = "7311"
        private const val TIMEOUT_S = 12L
        private const val MAXIMUM_ROUTE_POINTS = 1_000
        private val JSON = "application/json".toMediaType()

        private fun encode(query: String): String =
            HttpUrl.Builder().scheme("https").host("x").addPathSegment(query.replace('/', ' ')).build().encodedPath.removePrefix("/")

        internal fun language(locale: Locale = Locale.getDefault()): String = when (locale.language) {
            "nl" -> "nl-NL"
            "de" -> "de-DE"
            "fr" -> "fr-FR"
            "zh" -> "zh-CN"
            else -> "en-GB"
        }

        /** The route from the rider on, thinned to at most 1,000 points, and where it starts. */
        internal fun routeAhead(plan: RoutePlan, fromOffsetM: Double): Pair<List<WGS84Point>, Double> {
            val points = plan.polyline.map { WGS84Point(longitudeDeg = it.longitudeDeg, latitudeDeg = it.latitudeDeg) }
            if (points.size < 2) return emptyList<WGS84Point>() to 0.0
            val raw = DirectOsmClient.cumulativeDistances(points)
            val scale = if (raw.last() > 0) plan.totalDistanceM / raw.last() else 1.0
            val first = raw.indexOfFirst { it * scale >= fromOffsetM }.let { if (it <= 0) 0 else it - 1 }
            val ahead = points.subList(first, points.size)
            val spacing = maxOf(30.0, (plan.totalDistanceM - raw[first] * scale) / MAXIMUM_ROUTE_POINTS)
            var thinned = Gpx.thinned(ahead, spacing)
            if (thinned.size > MAXIMUM_ROUTE_POINTS) {
                val step = (thinned.size - 1).toDouble() / (MAXIMUM_ROUTE_POINTS - 1)
                thinned = List(MAXIMUM_ROUTE_POINTS) { thinned[Math.round(it * step).toInt()] }
            }
            return thinned to raw[first] * scale
        }

        internal fun parsePlaces(payload: JsonObject): List<PlaceSearchResult> =
            (payload["results"] as? JsonArray).orEmpty().mapNotNull { element ->
                val result = element as? JsonObject ?: return@mapNotNull null
                val location = result.position() ?: return@mapNotNull null
                val address = result["address"] as? JsonObject
                val freeform = address.text("freeformAddress")
                val poiName = (result["poi"] as? JsonObject).text("name")
                val street = listOf(address.text("streetName"), address.text("streetNumber")).filter { it.isNotEmpty() }.joinToString(" ")
                val name = poiName.ifEmpty { street.ifEmpty { freeform } }.take(96)
                if (name.isEmpty()) return@mapNotNull null
                val city = address.text("municipality")
                PlaceSearchResult(
                    id = "tomtom:" + result.text("id").ifEmpty { "${location.latitudeDeg},${location.longitudeDeg}" },
                    name = name,
                    address = freeform.take(160),
                    city = city,
                    displayArea = listOf(city, address.text("countrySubdivisionName")).filter { it.isNotEmpty() }.distinct().joinToString(" · "),
                    location = location,
                    distanceM = (result["dist"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
                )
            }

        internal fun parseFuel(payload: JsonObject, startOffsetM: Double): List<FuelStop> =
            (payload["results"] as? JsonArray).orEmpty().mapNotNull { element ->
                val result = element as? JsonObject ?: return@mapNotNull null
                val location = result.position() ?: return@mapNotNull null
                val poi = result["poi"] as? JsonObject
                val brand = ((poi?.get("brands") as? JsonArray)?.firstOrNull() as? JsonObject).text("name")
                val name = poi.text("name").ifEmpty { brand }.ifEmpty { return@mapNotNull null }
                FuelStop(
                    id = result.text("id").ifEmpty { "${location.latitudeDeg},${location.longitudeDeg}" },
                    name = name.take(96),
                    address = (result["address"] as? JsonObject).text("freeformAddress").take(160),
                    location = location,
                    offsetM = startOffsetM + ((result["detourOffset"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0),
                    detourS = (result["detourTime"] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt() ?: 0,
                )
            }.distinctBy { "${it.name}|${Math.round(it.offsetM / 100)}" }.sortedBy { it.offsetM }

        private fun JsonObject?.text(name: String): String = ((this?.get(name)) as? JsonPrimitive)?.content?.trim().orEmpty()

        private fun JsonObject.position(): WGS84Point? {
            val p = this["position"] as? JsonObject ?: return null
            val point = WGS84Point(
                longitudeDeg = (p["lon"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: return null,
                latitudeDeg = (p["lat"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: return null,
            )
            return point.takeIf { it.isValid }
        }
    }
}
