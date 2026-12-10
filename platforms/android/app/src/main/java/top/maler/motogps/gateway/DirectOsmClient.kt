package top.maler.motogps.gateway

import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import top.maler.motogps.model.ChinaCoordinateTransform
import top.maler.motogps.model.GCJ02Point
import top.maler.motogps.model.ManeuverType
import top.maler.motogps.model.PlaceSearchResult
import top.maler.motogps.model.RouteAvoidance
import top.maler.motogps.model.RouteEnvelope
import top.maler.motogps.model.RouteManeuver
import top.maler.motogps.model.RoutePlan
import top.maler.motogps.model.RouteRequest
import top.maler.motogps.model.RoadStyle
import top.maler.motogps.model.SpeedLimitSpan
import top.maler.motogps.model.WGS84Point

/**
 * Built-in routing for Europe and other regions outside AMap's coverage. The
 * phone calls public services directly (Valhalla for motorcycle routes, PDOK's
 * Dutch address register plus Photon for search), so no gateway server is
 * needed. None of them uses an API key. Routing mirrors backend/src/osm-provider.js.
 */
class DirectOsmClient(
    private val routerUrl: String = DEFAULT_ROUTER_URL,
    private val geocoderUrl: String = DEFAULT_GEOCODER_URL,
    private val addressUrl: String = DEFAULT_ADDRESS_URL,
    private val http: OkHttpClient = GatewayClient.sharedHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val mapSource: ProtomapsSource = ProtomapsSource.shared,
    private val traffic: TomTomTraffic = TomTomTraffic({ TrafficKeys.tomTom }),
    private val tomTomSearch: TomTomSearch = TomTomSearch({ TrafficKeys.tomTom }),
) : GatewayClient(GatewayConfiguration.BUILTIN_OSM, http) {

    override suspend fun route(request: RouteRequest): RouteEnvelope {
        val routes = parseValhallaRoutes(fetchRoutes(request, alternates = 0), clock(), maximumRoutes = 1, avoid = request.avoid)
        // With the rider's TomTom key, live traffic and a traffic-aware ETA are added.
        val route = routes.first()
        return RouteEnvelope(requestId = request.requestId, route = withTimeoutOrNull(TRAFFIC_WAIT_MS) { traffic.withTraffic(route) } ?: route)
    }

    override suspend fun routeOptions(request: RouteRequest): List<RoutePlan> = withTraffic(routeOptionsWithoutTraffic(request))

    suspend fun routeOptionsWithoutTraffic(request: RouteRequest): List<RoutePlan> {
        if (request.avoid.roadStyle == RoadStyle.CUSTOM && !request.avoid.avoidsMotorways) return customMixRoutes(request)
        val seen = HashSet<String>()
        return parseValhallaRoutes(fetchRoutes(request, alternates = 2), clock(), maximumRoutes = 3, avoid = request.avoid)
            .filter { it.polyline.size >= 2 && it.totalDistanceM > 0 && seen.add(it.routeId) }
            .ifEmpty { throw GatewayException.InvalidResponse() }
    }

    /** Motorway preference that hit each wanted share, reused for reroutes and round trips. */
    private val tunedUse = java.util.concurrent.ConcurrentHashMap<Int, Double>()
    /** Speed limits per route id: the preview's road mix and the ride share one lookup. */
    private val spanCache = object : LinkedHashMap<String, List<SpeedLimitSpan>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SpeedLimitSpan>>) = size > 12
    }

    private fun tunedHighwayUse(avoid: RouteAvoidance): Double? =
        if (avoid.roadStyle == RoadStyle.CUSTOM) tunedUse[avoid.custom.motorwayPercent] else null

    /**
     * Routes for a wanted motorway share: tries up to three preferences,
     * halving the gap each time, measures each route and returns the
     * closest first, then the other distinct tries as alternatives.
     */
    private suspend fun customMixRoutes(request: RouteRequest): List<RoutePlan> {
        val target = request.avoid.custom.motorwayPercent / 100.0
        var low = 0.0
        var high = 0.5
        var use = tunedUse[request.avoid.custom.motorwayPercent] ?: guessHighwayUse(request.avoid.custom.motorwayPercent)
        val tried = ArrayList<Triple<Double, RoutePlan, Double>>() // use, route, error
        for (attempt in 0 until 3) {
            val plan = parseValhallaRoutes(fetchRoutes(request, alternates = 0, highwayUse = use), clock(), maximumRoutes = 1, avoid = request.avoid).first()
            val fast = roadMix(plan)?.fast ?: return listOf(plan) // No mix data: nothing to tune against.
            val error = kotlin.math.abs(fast - target)
            tried += Triple(use, plan, error)
            if (error <= MIX_TOLERANCE) break
            if (fast < target) low = use else high = use
            if (high <= low + 0.01) break
            use = (low + high) / 2
        }
        val best = tried.minBy { it.third }
        tunedUse[request.avoid.custom.motorwayPercent] = best.first
        val seen = HashSet<String>()
        return (listOf(best) + tried.filter { it !== best }.sortedBy { it.third }).map { it.second }
            .filter { it.polyline.size >= 2 && it.totalDistanceM > 0 && seen.add(it.routeId) }
            .take(3)
    }

    /** How [plan] splits over slow, medium and fast roads; null when the map has no limits there. */
    suspend fun roadMix(plan: RoutePlan): RoadMix? = RoadMix.of(speedLimits(plan), plan.totalDistanceM)

    /** Live traffic for each route when a TomTom key is set; never waits more than 5 s. */
    suspend fun withTraffic(plans: List<RoutePlan>): List<RoutePlan> = coroutineScope {
        if (!traffic.isConfigured) return@coroutineScope plans
        plans.map { plan -> async { withTimeoutOrNull(TRAFFIC_WAIT_MS) { traffic.withTraffic(plan) } ?: plan } }
            .map { it.await() }
    }

    /** Petrol stations along [plan] ahead of [fromOffsetM]; needs a TomTom key. */
    suspend fun fuelAlong(plan: RoutePlan, fromOffsetM: Double): List<FuelStop> = tomTomSearch.fuelAlong(plan, fromOffsetM)

    /** True when live traffic is added to routes (the rider entered a TomTom key). */
    val hasLiveTraffic: Boolean get() = traffic.isConfigured

    /**
     * A navigable route that follows a GPX ride. Recorded or drawn tracks are
     * map-matched (Valhalla trace_route) in pieces of up to 150 km; sparse
     * route points are routed between, at most 20 per request.
     */
    suspend fun followTrack(track: GpxTrack): RoutePlan = coroutineScope {
        val parts = if (track.dense) {
            val points = Gpx.thinned(track.points)
            traceChunks(cumulativeDistances(points)).map { range ->
                async {
                    val body = buildJsonObject {
                        put("encoded_polyline", encodePolyline6(points.subList(range.first, range.last + 1)))
                        put("shape_match", "map_snap")
                        put("costing", "motorcycle")
                        put("directions_options", directionsOptions())
                    }
                    parseValhallaRoutes(postJson("/trace_route", body, ROUTE_TIMEOUT_S), clock(), maximumRoutes = 1).first()
                }
            }
        } else {
            val windows = track.points.windowed(size = MAXIMUM_LOCATIONS, step = MAXIMUM_LOCATIONS - 1, partialWindows = true)
                .filter { it.size >= 2 }
            windows.map { window ->
                async {
                    val body = buildJsonObject {
                        put("locations", buildJsonArray {
                            window.forEachIndexed { i, point ->
                                add(buildJsonObject {
                                    put("lat", point.latitudeDeg); put("lon", point.longitudeDeg)
                                    put("type", if (i == 0 || i == window.lastIndex) "break" else "through")
                                })
                            }
                        })
                        put("costing", "motorcycle")
                        put("directions_options", directionsOptions())
                    }
                    parseValhallaRoutes(postJson("/route", body, ROUTE_TIMEOUT_S), clock(), maximumRoutes = 1).first()
                }
            }
        }.map { it.await() }
        stitch(parts, clock())
    }

    /** Route from [origin] to [destination] with the rider's avoid choices. */
    suspend fun routeBetween(origin: WGS84Point, destination: WGS84Point, avoid: RouteAvoidance): RoutePlan =
        parseValhallaRoutes(
            fetchRoutes(RouteRequest(requestId = 1, origin = origin, destination = destination, avoid = avoid), alternates = 0),
            clock(), maximumRoutes = 1, avoid = avoid,
        ).first()

    /**
     * A loop from [origin] through [waypoints] and back. "through" points
     * forbid a U-turn there, so the loop does not dead-end into a spur.
     */
    suspend fun loop(origin: WGS84Point, waypoints: List<WGS84Point>, avoid: RouteAvoidance): RoutePlan {
        fun location(point: WGS84Point, type: String) = buildJsonObject {
            put("lat", point.latitudeDeg); put("lon", point.longitudeDeg); put("type", type)
        }
        val body = buildJsonObject {
            put("locations", buildJsonArray {
                add(location(origin, "break"))
                waypoints.forEach { add(location(it, "through")) }
                add(location(origin, "break"))
            })
            put("costing", "motorcycle")
            costingOptions(avoid, tunedHighwayUse(avoid))?.let { put("costing_options", it) }
            put("directions_options", directionsOptions())
        }
        return parseValhallaRoutes(postJson("/route", body, ROUTE_TIMEOUT_S), clock(), maximumRoutes = 1, avoid = avoid).first()
    }

    private fun directionsOptions() = buildJsonObject {
        put("units", "kilometers")
        put("language", valhallaLanguage())
    }

    /**
     * Posted speed limits along [plan], from Valhalla's map matching of the
     * route's own shape. Long routes are matched in pieces, because the public
     * server limits one trace to about 200 km. Missing limits leave gaps.
     */
    override suspend fun speedLimits(plan: RoutePlan): List<SpeedLimitSpan> {
        synchronized(spanCache) { spanCache[plan.routeId] }?.let { return it }
        val spans = fetchSpeedLimits(plan)
        synchronized(spanCache) { spanCache[plan.routeId] = spans }
        return spans
    }

    private suspend fun fetchSpeedLimits(plan: RoutePlan): List<SpeedLimitSpan> = coroutineScope {
        val points = plan.polyline.map { WGS84Point(longitudeDeg = it.longitudeDeg, latitudeDeg = it.latitudeDeg) }
        if (points.size < 2) return@coroutineScope emptyList()
        val cumulative = cumulativeDistances(points)
        val scale = if (cumulative.last() > 0) plan.totalDistanceM / cumulative.last() else 1.0
        traceChunks(cumulative).map { range ->
            async {
                val body = buildJsonObject {
                    put("encoded_polyline", encodePolyline6(points.subList(range.first, range.last + 1)))
                    put("shape_match", "walk_or_snap")
                    put("costing", "motorcycle")
                    put("filters", buildJsonObject {
                        put("attributes", buildJsonArray {
                            listOf("edge.speed_limit", "edge.begin_shape_index", "edge.end_shape_index").forEach { add(JsonPrimitive(it)) }
                        })
                        put("action", "include")
                    })
                }
                parseTraceSpeedLimits(postJson("/trace_attributes", body, TRACE_TIMEOUT_S), cumulative, range.first, scale)
            }
        }.flatMap { it.await() }.let(::mergeSpans)
    }

    /**
     * Photon finds places and businesses but misses many exact Dutch house
     * numbers. PDOK's Locatieserver (the Dutch government's address
     * register, BAG) finds every Dutch address, including "1012LG 1". Both
     * run together; either one failing still leaves the other's results.
     */
    override suspend fun searchPlaces(keywords: String, near: WGS84Point?): List<PlaceSearchResult> = coroutineScope {
        val query = keywords.trim()
        if (query.length < 2) return@coroutineScope emptyList()
        // With the rider's TomTom key, TomTom (fast, finds businesses) replaces Photon.
        val photon = async {
            if (tomTomSearch.isConfigured) {
                runCatchingSearch { tomTomSearch.places(query, near) }
                    .recoverCatching { searchPhoton(query, near) }
            } else {
                runCatchingSearch { searchPhoton(query, near) }
            }
        }
        val addresses = async { runCatchingSearch { searchDutchAddresses(query, near) } }
        val addressResult = addresses.await()
        // The public Photon server can take 30 s; don't hold back exact register hits for it.
        val registerHits = addressResult.getOrNull().orEmpty()
        val exactHit = registerHits.isNotEmpty() &&
            (query.any { it.isDigit() } || registerHits.first().name.equals(query, ignoreCase = true))
        val photonResult = if (exactHit) {
            withTimeoutOrNull(PHOTON_GRACE_MS) { photon.await() } ?: Result.success<List<PlaceSearchResult>>(emptyList()).also { photon.cancel() }
        } else {
            photon.await()
        }
        val photonPlaces = photonResult.getOrNull()
        val addressPlaces = addressResult.getOrNull()
        if (photonPlaces == null && addressPlaces == null) throw photonResult.exceptionOrNull()!!
        mergePlaces(query, photonPlaces.orEmpty(), addressPlaces.orEmpty())
    }

    private suspend fun searchPhoton(query: String, near: WGS84Point?): List<PlaceSearchResult> {
        val url = photonUrl().newBuilder().apply {
            addQueryParameter("q", query)
            addQueryParameter("limit", "12")
            if (near != null && near.isValid) {
                addQueryParameter("lat", String.format(Locale.US, "%.5f", near.latitudeDeg))
                addQueryParameter("lon", String.format(Locale.US, "%.5f", near.longitudeDeg))
            }
            photonLanguage()?.let { addQueryParameter("lang", it) }
        }.build()
        return parsePhotonPlaces(getJson(url, PLACE_TIMEOUT_S), near)
    }

    private suspend fun searchDutchAddresses(query: String, near: WGS84Point?): List<PlaceSearchResult> {
        val url = addressUrl.trimEnd('/').plus("/free").toHttpUrl().newBuilder().apply {
            addQueryParameter("q", query)
            addQueryParameter("rows", "8")
            addQueryParameter("fq", "type:(adres OR postcode OR weg OR woonplaats)")
            addQueryParameter("fl", "id type weergavenaam centroide_ll straatnaam huisnummer postcode woonplaatsnaam gemeentenaam")
        }.build()
        return parsePdokPlaces(getJson(url, ADDRESS_TIMEOUT_S), near)
    }

    private suspend fun runCatchingSearch(block: suspend () -> List<PlaceSearchResult>): Result<List<PlaceSearchResult>> =
        try {
            Result.success(block())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        }

    override suspend fun searchCities(keywords: String): List<MapCity> = coroutineScope {
        val query = keywords.trim()
        val photon = async { runCatchingCities { searchPhotonCities(query) } }
        val towns = async { runCatchingCities { searchDutchTowns(query) } }
        val townResult = towns.await()
        val dutch = townResult.getOrNull().orEmpty()
        val photonResult = if (dutch.isNotEmpty()) {
            withTimeoutOrNull(PHOTON_GRACE_MS) { photon.await() } ?: Result.success<List<MapCity>>(emptyList()).also { photon.cancel() }
        } else {
            photon.await()
        }
        val international = photonResult.getOrNull()
        if (international == null && townResult.isFailure) throw photonResult.exceptionOrNull()!!
        // Dutch towns first; Photon results for the same name and area are dropped.
        (dutch + international.orEmpty().filter { city ->
            dutch.none { it.name.equals(city.name, ignoreCase = true) && overlaps(it.boundsWgs84, city.boundsWgs84) }
        }).take(20)
    }

    private suspend fun searchPhotonCities(query: String): List<MapCity> {
        val url = photonUrl().newBuilder().apply {
            addQueryParameter("q", query)
            addQueryParameter("limit", "10")
            listOf("city", "district", "county").forEach { addQueryParameter("layer", it) }
            photonLanguage()?.let { addQueryParameter("lang", it) }
        }.build()
        return parsePhotonCities(getJson(url, PLACE_TIMEOUT_S))
    }

    private suspend fun searchDutchTowns(query: String): List<MapCity> {
        val url = addressUrl.trimEnd('/').plus("/free").toHttpUrl().newBuilder().apply {
            addQueryParameter("q", query)
            addQueryParameter("rows", "8")
            addQueryParameter("fq", "type:woonplaats")
            addQueryParameter("fl", "id weergavenaam woonplaatsnaam gemeentenaam provincienaam geometrie_ll")
        }.build()
        return parsePdokTowns(getJson(url, ADDRESS_TIMEOUT_S))
    }

    private suspend fun runCatchingCities(block: suspend () -> List<MapCity>): Result<List<MapCity>> =
        try {
            Result.success(block())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        }

    /** Road / building tiles for the round display, read from the Protomaps OpenStreetMap build. */
    override suspend fun mapTile(z: Int, x: Int, y: Int, maximumBytes: Int): ByteArray =
        mapSource.tileDocument(z, x, y).also { if (it.size > maximumBytes) throw GatewayException.ResponseTooLarge() }

    override suspend fun health(): GatewayHealth = GatewayHealth(status = "ok", readyForLiveNavigation = true)

    private suspend fun fetchRoutes(request: RouteRequest, alternates: Int, highwayUse: Double? = null): JsonObject {
        fun location(point: WGS84Point) = buildJsonObject {
            put("lat", point.latitudeDeg); put("lon", point.longitudeDeg); put("type", "break")
        }
        val body = buildJsonObject {
            put("locations", buildJsonArray { add(location(request.origin)); add(location(request.destination)) })
            put("costing", "motorcycle")
            costingOptions(request.avoid, highwayUse ?: tunedHighwayUse(request.avoid))?.let { put("costing_options", it) }
            put("alternates", alternates)
            put("directions_options", directionsOptions())
        }
        return postJson("/route", body, ROUTE_TIMEOUT_S)
    }

    /**
     * The free public Valhalla server sometimes stalls or answers 5xx under
     * load; one quick retry usually lands. "No route" (400) is not retried.
     */
    private suspend fun postJson(path: String, body: JsonObject, timeoutS: Long): JsonObject =
        try {
            postJsonOnce(path, body, timeoutS)
        } catch (error: CancellationException) {
            throw error
        } catch (error: GatewayException.Rejected) {
            throw error
        } catch (error: Exception) {
            delay(RETRY_DELAY_MS)
            postJsonOnce(path, body, timeoutS)
        }

    private suspend fun postJsonOnce(path: String, body: JsonObject, timeoutS: Long): JsonObject {
        val url = routerUrl.trimEnd('/').plus(path).toHttpUrl()
        val call = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .post(body.toString().toRequestBody(JSON))
            .build()
        val response = http.newBuilder().callTimeout(timeoutS, TimeUnit.SECONDS).build().newCall(call).await()
        return response.use {
            // Valhalla answers "no path between these points" and similar with 400.
            if (it.code == 400) throw GatewayException.Rejected("NO_ROUTE", "no route")
            if (it.code !in 200..299) throw GatewayException.HttpStatus(it.code)
            parseObject(readBody(it))
        }
    }

    private suspend fun getJson(url: HttpUrl, timeoutS: Long): JsonObject {
        val call = Request.Builder().url(url).header("Accept", "application/json").header("User-Agent", USER_AGENT).get().build()
        val response = http.newBuilder()
            .callTimeout(timeoutS, TimeUnit.SECONDS)
            .readTimeout(timeoutS, TimeUnit.SECONDS) // Photon can be silent for 30 s before answering.
            .build().newCall(call).await()
        return response.use {
            if (it.code !in 200..299) throw GatewayException.HttpStatus(it.code)
            parseObject(readBody(it))
        }
    }

    private fun photonUrl(): HttpUrl = geocoderUrl.trimEnd('/').plus("/api").toHttpUrl()

    companion object {
        const val DEFAULT_ROUTER_URL = "https://valhalla1.openstreetmap.de"
        const val DEFAULT_GEOCODER_URL = "https://photon.komoot.io"
        const val DEFAULT_ADDRESS_URL = "https://api.pdok.nl/bzk/locatieserver/search/v3_1"
        private const val ADDRESS_TIMEOUT_S = 10L
        private const val PHOTON_GRACE_MS = 1_500L
        private val COORDINATE_PAIR = Regex("""(-?\d+(?:\.\d+)?)\s+(-?\d+(?:\.\d+)?)""")
        private val POINT = Regex("""POINT\(\s*(-?[0-9.]+)\s+(-?[0-9.]+)\s*\)""")
        private const val USER_AGENT = "Glimpse-Android/0.4 (+https://github.com/mx3353672833-debug/moto-gps-waveshare)"
        private const val ROUTE_TIMEOUT_S = 15L
        private const val RETRY_DELAY_MS = 800L
        /** The route list never waits longer than this for TomTom's traffic. */
        private const val TRAFFIC_WAIT_MS = 5_000L
        private const val TRACE_TIMEOUT_S = 20L
        private const val MAXIMUM_LOCATIONS = 20

        /** Joins consecutive pieces of one ride; only the last keeps its arrival. */
        internal fun stitch(parts: List<RoutePlan>, generatedAtMs: Long): RoutePlan {
            require(parts.isNotEmpty())
            if (parts.size == 1) return parts[0]
            val polyline = ArrayList<top.maler.motogps.model.GCJ02Point>()
            val maneuvers = ArrayList<RouteManeuver>()
            var offsetM = 0.0
            var durationS = 0
            parts.forEachIndexed { index, part ->
                part.polyline.forEach { if (polyline.lastOrNull() != it) polyline += it }
                part.maneuvers
                    .filter { index == parts.lastIndex || it.type != ManeuverType.ARRIVE }
                    .forEach { maneuvers += it.copy(id = (maneuvers.size + 1).toLong(), routeOffsetM = it.routeOffsetM + offsetM) }
                offsetM += part.totalDistanceM
                durationS += part.totalDurationS
            }
            val hash = MessageDigest.getInstance("SHA-256").digest(parts.joinToString("|") { it.routeId }.toByteArray())
                .joinToString("") { "%02x".format(it) }.take(20)
            return parts[0].copy(
                routeId = "osm-$hash",
                generatedAtMs = generatedAtMs,
                totalDistanceM = (offsetM * 100).roundToInt() / 100.0,
                totalDurationS = durationS.coerceAtLeast(1),
                polyline = polyline,
                maneuvers = maneuvers,
            )
        }
        private const val TRACE_CHUNK_M = 150_000.0
        private const val TRACE_CHUNK_POINTS = 4_000

        internal fun cumulativeDistances(points: List<WGS84Point>): DoubleArray {
            val out = DoubleArray(points.size)
            for (i in 1 until points.size) out[i] = out[i - 1] + haversineM(points[i - 1], points[i])
            return out
        }

        /** Index ranges of at most ~150 km / 4,000 points; neighbours share one point. */
        internal fun traceChunks(cumulative: DoubleArray): List<IntRange> {
            val chunks = ArrayList<IntRange>()
            var start = 0
            while (start < cumulative.size - 1) {
                var end = start + 1
                while (end < cumulative.size - 1 && end - start < TRACE_CHUNK_POINTS &&
                    cumulative[end + 1] - cumulative[start] <= TRACE_CHUNK_M
                ) end++
                chunks += start..end
                start = end
            }
            return chunks
        }

        internal fun parseTraceSpeedLimits(
            payload: JsonObject,
            cumulative: DoubleArray,
            firstIndex: Int,
            scale: Double,
        ): List<SpeedLimitSpan> = payload["edges"].arr().orEmpty().mapNotNull { element ->
            val edge = element.obj() ?: return@mapNotNull null
            // Germany's unrestricted Autobahn and unknown limits carry no usable number.
            val kph = edge["speed_limit"].num()?.toInt()?.takeIf { it in 5..200 } ?: return@mapNotNull null
            val begin = edge["begin_shape_index"].num()?.toInt() ?: return@mapNotNull null
            val end = edge["end_shape_index"].num()?.toInt() ?: return@mapNotNull null
            val from = cumulative.getOrNull(firstIndex + begin) ?: return@mapNotNull null
            val to = cumulative.getOrNull(firstIndex + end) ?: cumulative.last()
            if (to <= from) null else SpeedLimitSpan(from * scale, to * scale, kph)
        }

        /** Sorts and joins touching spans with the same limit. */
        internal fun mergeSpans(spans: List<SpeedLimitSpan>): List<SpeedLimitSpan> {
            val merged = ArrayList<SpeedLimitSpan>()
            for (span in spans.sortedBy { it.startOffsetM }) {
                val last = merged.lastOrNull()
                if (last != null && last.kph == span.kph && span.startOffsetM - last.endOffsetM < 1.0) {
                    merged[merged.size - 1] = last.copy(endOffsetM = maxOf(last.endOffsetM, span.endOffsetM))
                } else {
                    merged += span
                }
            }
            return merged
        }

        internal fun haversineM(a: WGS84Point, b: WGS84Point): Double {
            val dLat = Math.toRadians(b.latitudeDeg - a.latitudeDeg)
            val dLon = Math.toRadians(b.longitudeDeg - a.longitudeDeg)
            val h = sin(dLat / 2).let { it * it } +
                cos(Math.toRadians(a.latitudeDeg)) * cos(Math.toRadians(b.latitudeDeg)) * sin(dLon / 2).let { it * it }
            return 6_371_000 * 2 * atan2(sqrt(h), sqrt(1 - h))
        }

        internal fun encodePolyline6(points: List<WGS84Point>): String {
            val out = StringBuilder()
            var lastLat = 0L
            var lastLon = 0L
            fun put(value: Long) {
                var v = if (value < 0) (value shl 1).inv() else value shl 1
                while (v >= 0x20) {
                    out.append(((0x20 or (v and 0x1f).toInt()) + 63).toChar())
                    v = v shr 5
                }
                out.append((v.toInt() + 63).toChar())
            }
            for (p in points) {
                val lat = Math.round(p.latitudeDeg * 1e6)
                val lon = Math.round(p.longitudeDeg * 1e6)
                put(lat - lastLat); put(lon - lastLon)
                lastLat = lat; lastLon = lon
            }
            return out.toString()
        }
        private const val PLACE_TIMEOUT_S = 40L
        private const val MAXIMUM_BYTES = 8 * 1_024 * 1_024
        private const val MAXIMUM_POLYLINE_POINTS = 8_192
        private val JSON = "application/json".toMediaType()

        private val VALHALLA_LANGUAGES = mapOf(
            "en" to "en-US", "nl" to "nl-NL", "de" to "de-DE", "fr" to "fr-FR", "it" to "it-IT",
            "es" to "es-ES", "pt" to "pt-PT", "pl" to "pl-PL", "cs" to "cs-CZ", "da" to "da-DK",
            "sv" to "sv-SE", "nb" to "nb-NO", "fi" to "fi-FI", "zh" to "zh-CN",
        )

        /**
         * Valhalla motorcycle costing: 0 = avoid as far as possible, 0.5 = default.
         * [highwayUse] is the tuned motorway preference for a custom mix.
         */
        internal fun costingOptions(avoid: RouteAvoidance, highwayUse: Double? = null): JsonObject? {
            val custom = avoid.roadStyle == RoadStyle.CUSTOM && !avoid.avoidsMotorways
            if (!avoid.avoidsMotorways && !avoid.tolls && !avoid.ferries && !custom) return null
            return buildJsonObject {
                put("motorcycle", buildJsonObject {
                    if (custom) put("use_highways", highwayUse ?: guessHighwayUse(avoid.custom.motorwayPercent))
                    else if (avoid.avoidsMotorways) put("use_highways", 0.0)
                    if (avoid.tolls) put("use_tolls", 0.0)
                    if (avoid.ferries) put("use_ferry", 0.0)
                    if (avoid.roadStyle == RoadStyle.QUIET) {
                        // Caps the speed Valhalla counts on: fast main roads lose their edge.
                        put("top_speed", 80)
                        put("use_primary", 0.0)
                    }
                })
            }
        }

        /**
         * First try for a motorway share. Measured The Hague → Eindhoven:
         * use_highways 0.2 → 15 %, 0.3 → 41 %, 0.5 → 91 % on 90+ km/h roads.
         */
        internal fun guessHighwayUse(percent: Int): Double = (0.12 + percent * 0.004).coerceIn(0.0, 1.0)

        /** Close enough to the wanted motorway share: within this many percent points. */
        internal const val MIX_TOLERANCE = 0.06

        internal fun valhallaLanguage(locale: Locale = Locale.getDefault()): String =
            VALHALLA_LANGUAGES[locale.language] ?: "en-US"

        /** Photon's public index only carries English, German and French names. */
        internal fun photonLanguage(locale: Locale = Locale.getDefault()): String? =
            locale.language.takeIf { it in setOf("en", "de", "fr") }

        private suspend fun readBody(response: okhttp3.Response): String = withContext(Dispatchers.IO) {
            val source = response.body?.source() ?: return@withContext ""
            val buffer = okio.Buffer()
            while (source.read(buffer, 8_192) != -1L) {
                if (buffer.size > MAXIMUM_BYTES) throw GatewayException.ResponseTooLarge()
            }
            buffer.readUtf8()
        }

        private fun parseObject(text: String): JsonObject = try {
            gatewayJson.parseToJsonElement(text).jsonObject
        } catch (_: Exception) {
            throw GatewayException.InvalidResponse()
        }

        private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
        private fun JsonElement?.arr(): JsonArray? = this as? JsonArray
        private fun JsonElement?.num(): Double? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull
        private fun JsonElement?.text(): String? =
            (this as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content
                ?: (this as? JsonArray)?.mapNotNull { it.text() }?.filter { it.isNotBlank() }?.joinToString("/")

        /** Valhalla shape: Google polyline algorithm at 1e6 precision. */
        internal fun decodePolyline6(encoded: String): List<WGS84Point> {
            val points = ArrayList<WGS84Point>()
            var index = 0
            var latitude = 0L
            var longitude = 0L
            fun next(): Long {
                var result = 0L
                var shift = 0
                var byte: Int
                do {
                    if (index >= encoded.length) throw GatewayException.InvalidResponse()
                    byte = encoded[index++].code - 63
                    result = result or ((byte and 0x1f).toLong() shl shift)
                    shift += 5
                } while (byte >= 0x20 && shift < 64)
                return if (result and 1L != 0L) (result shr 1).inv() else result shr 1
            }
            while (index < encoded.length) {
                latitude += next()
                longitude += next()
                val point = WGS84Point(longitudeDeg = longitude / 1e6, latitudeDeg = latitude / 1e6)
                if (!point.isValid) throw GatewayException.InvalidResponse()
                points += point
            }
            return points
        }

        internal fun maneuverType(type: Int): ManeuverType = when (type) {
            4, 5, 6 -> ManeuverType.ARRIVE
            7, 8, 17, 22, 25 -> ManeuverType.CONTINUE
            9, 18, 20, 23, 37 -> ManeuverType.SLIGHT_RIGHT
            16, 19, 21, 24, 38 -> ManeuverType.SLIGHT_LEFT
            10 -> ManeuverType.RIGHT
            11 -> ManeuverType.SHARP_RIGHT
            12 -> ManeuverType.U_TURN_RIGHT
            15 -> ManeuverType.LEFT
            14 -> ManeuverType.SHARP_LEFT
            13 -> ManeuverType.U_TURN_LEFT
            26 -> ManeuverType.ROUNDABOUT
            27 -> ManeuverType.EXIT
            else -> ManeuverType.UNKNOWN
        }

        internal fun parseValhallaRoutes(
            payload: JsonObject,
            generatedAtMs: Long,
            maximumRoutes: Int,
            avoid: RouteAvoidance = RouteAvoidance(),
        ): List<RoutePlan> {
            val all = buildList {
                payload["trip"].obj()?.let(::add)
                payload["alternates"].arr()?.forEach { alternate -> alternate.obj()?.get("trip").obj()?.let(::add) }
            }
            // Valhalla treats avoidance as a strong preference, and alternatives
            // can still use e.g. a motorway: drop those, unless nothing else is left.
            fun respects(trip: JsonObject): Boolean {
                val summary = trip["summary"].obj() ?: return true
                fun flag(name: String) = (summary[name] as? JsonPrimitive)?.content == "true"
                return !(avoid.avoidsMotorways && flag("has_highway")) && !(avoid.tolls && flag("has_toll")) &&
                    !(avoid.ferries && flag("has_ferry"))
            }
            val trips = all.filter(::respects).ifEmpty { all.take(1) }.take(maximumRoutes)
            if (trips.isEmpty()) throw GatewayException.Rejected("NO_ROUTE", "no route")
            return trips.map { parseTrip(it, generatedAtMs) }
        }

        private fun parseTrip(trip: JsonObject, generatedAtMs: Long): RoutePlan {
            val polyline = ArrayList<GCJ02Point>()
            val maneuvers = ArrayList<RouteManeuver>()
            var offsetM = 0.0
            for (leg in trip["legs"].arr().orEmpty()) {
                val legObject = leg.obj() ?: continue
                for (point in decodePolyline6(legObject["shape"].text().orEmpty())) {
                    // Identity outside mainland China; keeps one coordinate contract with AMap routes.
                    val converted = ChinaCoordinateTransform.wgs84ToGcj02(point)
                    if (polyline.lastOrNull() != converted) polyline += converted
                }
                for (element in legObject["maneuvers"].arr().orEmpty()) {
                    val maneuver = element.obj() ?: continue
                    val type = maneuver["type"].num()?.toInt() ?: 0
                    val lengthM = ((maneuver["length"].num() ?: 0.0) * 1_000).coerceAtLeast(0.0)
                    // A Valhalla maneuver happens where it begins: record the distance before it.
                    if (type !in 1..3) {
                        maneuvers += RouteManeuver(
                            id = (maneuvers.size + 1).toLong(),
                            type = maneuverType(type),
                            routeOffsetM = (offsetM * 100).roundToInt() / 100.0,
                            roadName = (maneuver["street_names"].text() ?: maneuver["begin_street_names"].text()).orEmpty().take(96),
                            instruction = maneuver["instruction"].text().orEmpty().take(256),
                            roundaboutExit = if (type == 26) (maneuver["roundabout_exit_count"].num()?.toInt() ?: 0).coerceIn(0, 32) else 0,
                            verbalAlert = (maneuver["verbal_transition_alert_instruction"].text()
                                ?: maneuver["verbal_pre_transition_instruction"].text()).orEmpty().take(256),
                            verbalPre = maneuver["verbal_pre_transition_instruction"].text().orEmpty().take(256),
                        )
                    }
                    offsetM += lengthM
                }
            }
            if (polyline.size < 2) throw GatewayException.InvalidResponse()
            val thinned = if (polyline.size <= MAXIMUM_POLYLINE_POINTS) polyline else {
                val step = (polyline.size - 1).toDouble() / (MAXIMUM_POLYLINE_POINTS - 1)
                List(MAXIMUM_POLYLINE_POINTS) { polyline[(it * step).roundToInt()] }
            }
            val summary = trip["summary"].obj()
            val totalDistanceM = ((summary?.get("length").num() ?: 0.0) * 1_000).takeIf { it > 0 } ?: offsetM
            val totalDurationS = (summary?.get("time").num() ?: 0.0).roundToInt().coerceAtLeast(1)
            if (totalDistanceM <= 0) throw GatewayException.Rejected("NO_ROUTE", "no route")
            val signature = "$totalDistanceM|$totalDurationS|${thinned.first()}|${thinned.last()}|${thinned.size}"
            val hash = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }.take(20)
            return RoutePlan(
                routeId = "osm-$hash",
                provider = "osm",
                generatedAtMs = generatedAtMs,
                totalDistanceM = (totalDistanceM * 100).roundToInt() / 100.0,
                totalDurationS = totalDurationS,
                polyline = thinned,
                maneuvers = maneuvers,
                traffic = emptyList(),
            )
        }

        internal fun parsePhotonPlaces(payload: JsonObject, near: WGS84Point?): List<PlaceSearchResult> {
            val seen = HashSet<String>()
            val places = ArrayList<PlaceSearchResult>()
            for (element in payload["features"].arr().orEmpty()) {
                val feature = element.obj() ?: continue
                val p = feature["properties"].obj() ?: JsonObject(emptyMap())
                val coordinates = feature["geometry"].obj()?.get("coordinates").arr() ?: continue
                val location = WGS84Point(
                    longitudeDeg = coordinates.getOrNull(0).num() ?: continue,
                    latitudeDeg = coordinates.getOrNull(1).num() ?: continue,
                )
                if (!location.isValid) continue
                val street = listOfNotNull(p["street"].text(), p["housenumber"].text()).joinToString(" ").trim()
                val name = (p["name"].text()?.takeIf { it.isNotBlank() } ?: street.ifBlank { p["city"].text() }).orEmpty().trim().take(96)
                if (name.isEmpty()) continue
                val id = "osm-${p["osm_type"].text() ?: "X"}${p["osm_id"].num()?.toLong() ?: places.size}".take(64)
                if (!seen.add(id)) continue
                val city = (p["city"].text() ?: p["county"].text() ?: p["state"].text()).orEmpty().take(32)
                val district = (p["district"].text() ?: p["locality"].text()).orEmpty().take(32)
                places += PlaceSearchResult(
                    id = id,
                    name = name,
                    address = listOf(street.takeIf { it != name }.orEmpty(), p["postcode"].text().orEmpty())
                        .filter { it.isNotBlank() }.joinToString(", ").take(160),
                    city = city,
                    district = district,
                    displayArea = listOf(city, district.ifBlank { p["country"].text().orEmpty() })
                        .filter { it.isNotBlank() }.joinToString(" · "),
                    location = location,
                    distanceM = near?.takeIf { it.isValid }?.let { distanceMetres(it, location) },
                )
                if (places.size >= 12) break
            }
            return places
        }

        /** PDOK Locatieserver "free" search: Dutch addresses, postcodes, streets and towns. */
        internal fun parsePdokPlaces(payload: JsonObject, near: WGS84Point?): List<PlaceSearchResult> {
            val docs = payload["response"].obj()?.get("docs").arr().orEmpty()
            return docs.mapNotNull { element ->
                val doc = element.obj() ?: return@mapNotNull null
                val point = POINT.matchEntire(doc["centroide_ll"].text().orEmpty().trim()) ?: return@mapNotNull null
                val location = WGS84Point(
                    longitudeDeg = point.groupValues[1].toDoubleOrNull() ?: return@mapNotNull null,
                    latitudeDeg = point.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null,
                )
                if (!location.isValid) return@mapNotNull null
                val display = doc["weergavenaam"].text()?.trim().orEmpty()
                if (display.isEmpty()) return@mapNotNull null
                // "Damrak 1, 1012LG Amsterdam" -> name "Damrak 1", address "1012LG Amsterdam".
                val name = display.substringBefore(", ").take(96)
                val city = doc["woonplaatsnaam"].text().orEmpty().take(32)
                val municipality = doc["gemeentenaam"].text().orEmpty().take(32)
                PlaceSearchResult(
                    id = "pdok-${doc["id"].text() ?: display}".take(64),
                    name = name,
                    address = display.substringAfter(", ", "").take(160),
                    city = city,
                    district = municipality.takeIf { it != city }.orEmpty(),
                    displayArea = listOf(city, municipality.takeIf { it != city }.orEmpty())
                        .filter { it.isNotBlank() }.joinToString(" · "),
                    location = location,
                    distanceM = near?.takeIf { it.isValid }?.let { distanceMetres(it, location) },
                )
            }
        }

        /**
         * A query with a number is probably an address: exact register matches
         * come first. Otherwise Photon's places lead. Results within ~30 m of
         * each other with the same name are shown once.
         */
        internal fun mergePlaces(query: String, photon: List<PlaceSearchResult>, addresses: List<PlaceSearchResult>): List<PlaceSearchResult> {
            val looksLikeAddress = query.any { it.isDigit() }
            val ordered = if (looksLikeAddress) addresses + photon else photon + addresses
            val merged = ArrayList<PlaceSearchResult>()
            for (place in ordered) {
                val duplicate = merged.any {
                    it.name.equals(place.name, ignoreCase = true) && distanceMetres(it.location, place.location) < 30
                }
                if (!duplicate) merged += place
                if (merged.size >= 12) break
            }
            return merged
        }

        /** PDOK towns (woonplaatsen) with their bounding box taken from the boundary polygon. */
        internal fun parsePdokTowns(payload: JsonObject): List<MapCity> {
            val docs = payload["response"].obj()?.get("docs").arr().orEmpty()
            return docs.mapNotNull { element ->
                val doc = element.obj() ?: return@mapNotNull null
                val name = doc["woonplaatsnaam"].text()?.trim()?.take(80)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                var west = 180.0; var east = -180.0; var south = 90.0; var north = -90.0
                COORDINATE_PAIR.findAll(doc["geometrie_ll"].text().orEmpty()).forEach { match ->
                    val lon = match.groupValues[1].toDouble()
                    val lat = match.groupValues[2].toDouble()
                    west = minOf(west, lon); east = maxOf(east, lon); south = minOf(south, lat); north = maxOf(north, lat)
                }
                if (!(west < east && south < north) || west < -180 || east > 180 || south < -85 || north > 85) return@mapNotNull null
                MapCity(
                    id = "pdok-${doc["id"].text() ?: name}".take(64),
                    name = name,
                    detail = listOfNotNull(
                        doc["gemeentenaam"].text()?.takeIf { !it.equals(name, ignoreCase = true) },
                        doc["provincienaam"].text(),
                    ).joinToString(" · "),
                    boundsWgs84 = listOf(west, south, east, north),
                )
            }
        }

        private fun overlaps(a: List<Double>, b: List<Double>): Boolean =
            a.size == 4 && b.size == 4 && a[0] < b[2] && b[0] < a[2] && a[1] < b[3] && b[1] < a[3]

        internal fun parsePhotonCities(payload: JsonObject): List<MapCity> {
            val seen = HashSet<String>()
            return payload["features"].arr().orEmpty().mapNotNull { element ->
                val p = element.obj()?.get("properties").obj() ?: return@mapNotNull null
                val extent = p["extent"].arr()?.mapNotNull { it.num() }?.takeIf { it.size == 4 } ?: return@mapNotNull null
                // Photon extents are [west, north, east, south].
                val (west, north, east, south) = extent
                if (!(west < east && south < north) || west < -180 || east > 180 || south < -85 || north > 85) return@mapNotNull null
                val name = p["name"].text()?.trim()?.take(80)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val id = "osm-${p["osm_type"].text() ?: "X"}${p["osm_id"].num()?.toLong() ?: 0}"
                if (!seen.add(id)) return@mapNotNull null
                MapCity(
                    id = id,
                    name = name,
                    detail = listOfNotNull(p["state"].text(), p["country"].text()).joinToString(" · "),
                    boundsWgs84 = listOf(west, south, east, north),
                )
            }.take(20)
        }

        private fun distanceMetres(a: WGS84Point, b: WGS84Point): Double {
            fun rad(d: Double) = Math.toRadians(d)
            val dLat = rad(b.latitudeDeg - a.latitudeDeg)
            val dLon = rad(b.longitudeDeg - a.longitudeDeg)
            val h = sin(dLat / 2) * sin(dLat / 2) +
                cos(rad(a.latitudeDeg)) * cos(rad(b.latitudeDeg)) * sin(dLon / 2) * sin(dLon / 2)
            return (6_371_000 * 2 * atan2(sqrt(h), sqrt(1 - h))).roundToInt().toDouble()
        }
    }
}
