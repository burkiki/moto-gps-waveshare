package top.maler.motogps.gateway

import java.io.File
import java.util.Locale
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.maler.motogps.model.ManeuverType
import top.maler.motogps.model.RouteRequest
import top.maler.motogps.model.WGS84Point

/** Uses real Valhalla / Photon responses captured for the backend tests. */
class DirectOsmClientTest {
    private fun fixture(name: String): String =
        listOf("../../../backend/fixtures/$name", "../../backend/fixtures/$name", "backend/fixtures/$name")
            .map(::File).first { it.isFile }.readText()

    private val amsterdam = WGS84Point(longitudeDeg = 4.8925, latitudeDeg = 52.3731)
    private val utrecht = WGS84Point(longitudeDeg = 5.1214, latitudeDeg = 52.0907)

    @Test
    fun decodesPolyline6() {
        val points = DirectOsmClient.decodePolyline6("_izlhA~rlgdF_{geC~ywl@_kwzCn`{nI")
        assertEquals(3, points.size)
        assertEquals(-120.2, points[0].longitudeDeg, 1e-9)
        assertEquals(38.5, points[0].latitudeDeg, 1e-9)
        assertEquals(43.252, points[2].latitudeDeg, 1e-9)
    }

    @Test
    fun parsesRealAmsterdamToUtrechtTrip() {
        val payload = gatewayJson.parseToJsonElement(fixture("valhalla-route-amsterdam-utrecht.json")).jsonObject
        val routes = DirectOsmClient.parseValhallaRoutes(payload, generatedAtMs = 1, maximumRoutes = 3)
        assertEquals(3, routes.size)
        val route = routes[0]
        assertEquals("osm", route.provider)
        assertEquals(53_129.0, route.totalDistanceM, 0.01)
        assertEquals(3_014, route.totalDurationS)
        // Outside China the GCJ-02 boundary is the identity.
        assertEquals(4.893207, route.polyline.first().longitudeDeg, 1e-9)
        assertEquals(ManeuverType.SLIGHT_RIGHT, route.maneuvers[0].type)
        assertEquals(589.0, route.maneuvers[0].routeOffsetM, 0.01)
        assertEquals("Prins Hendrikkade", route.maneuvers[0].roadName)
        assertEquals(2, route.maneuvers.first { it.type == ManeuverType.ROUNDABOUT }.roundaboutExit)
        assertEquals(ManeuverType.ARRIVE, route.maneuvers.last().type)
        assertTrue(route.maneuvers.zipWithNext().all { (a, b) -> b.routeOffsetM >= a.routeOffsetM })
        assertTrue(route.traffic.isEmpty())
        assertTrue(routes[1].routeId != route.routeId)
    }

    @Test
    fun parsesPhotonPlacesAndCities() {
        val places = DirectOsmClient.parsePhotonPlaces(
            gatewayJson.parseToJsonElement(fixture("photon-places-rijksmuseum.json")).jsonObject, amsterdam,
        )
        assertEquals("osm-W29989787", places[0].id)
        assertEquals("Rijksmuseum", places[0].name)
        assertEquals("Paulus Potterstraat, 1071 CZ", places[0].address)
        assertEquals("WGS84", places[0].location.coordinateSystem)
        assertTrue(places[0].distanceM!! in 1_000.0..2_000.0)

        val cities = DirectOsmClient.parsePhotonCities(
            gatewayJson.parseToJsonElement(fixture("photon-cities-utrecht.json")).jsonObject,
        )
        assertEquals("Utrecht", cities[0].name)
        assertEquals(listOf(4.970096, 52.026282, 5.195155, 52.1420506), cities[0].boundsWgs84)
    }

    @Test
    fun requestsMotorcycleRoutesInTheRidersLanguage() = runBlocking {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(fixture("valhalla-route-amsterdam-utrecht.json")))
            server.enqueue(MockResponse().setBody(fixture("photon-places-rijksmuseum.json")))
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error_code":442}"""))
            val base = server.url("/").toString()
            val client = DirectOsmClient(routerUrl = base, geocoderUrl = base, clock = { 5 })
            val request = RouteRequest(requestId = 9, origin = amsterdam, destination = utrecht)

            val options = client.routeOptions(request)
            assertEquals(3, options.size)
            val routeCall = server.takeRequest()
            assertEquals("/route", routeCall.path)
            val body = routeCall.body.readUtf8()
            assertTrue(body, body.contains("\"costing\":\"motorcycle\"") && body.contains("\"language\":\"nl-NL\""))

            client.searchPlaces("Rijksmuseum", amsterdam)
            val search = server.takeRequest().requestUrl!!
            assertEquals("/api", search.encodedPath)
            assertEquals("52.37310", search.queryParameter("lat"))
            assertNull(search.queryParameter("lang"))

            val failure = runCatching { client.route(request) }.exceptionOrNull()
            assertTrue(failure is GatewayException.Rejected && failure.code == "NO_ROUTE")
        }
        Locale.setDefault(previous)
    }

    @Test
    fun builtInIsTheDefaultAndFactoryPicksIt() {
        assertEquals(GatewayConfiguration.BUILTIN_OSM, GatewayConfiguration.normalizedUrl(" Builtin:OSM "))
        assertTrue(GatewayClient.create(GatewayConfiguration.BUILTIN_OSM) is DirectOsmClient)
        assertTrue(GatewayClient.create("https://nav.example.com/api/") !is DirectOsmClient)
    }

    @Test
    fun parsesDutchAddressRegisterResults() {
        val text = javaClass.classLoader!!.getResource("pdok/damrak-1012LG-1.json")!!.readText()
        val places = DirectOsmClient.parsePdokPlaces(gatewayJson.parseToJsonElement(text).jsonObject, amsterdam)
        assertEquals("Damrak 1", places[0].name)
        assertEquals("1012LG Amsterdam", places[0].address)
        assertEquals("Amsterdam", places[0].city)
        assertEquals(4.89803846, places[0].location.longitudeDeg, 1e-9)
        assertEquals(52.37714446, places[0].location.latitudeDeg, 1e-9)
        assertTrue(places[0].distanceM!! in 300.0..800.0)
    }

    @Test
    fun addressQueriesPutRegisterMatchesFirst() {
        val text = javaClass.classLoader!!.getResource("pdok/damrak-1012LG-1.json")!!.readText()
        val addresses = DirectOsmClient.parsePdokPlaces(gatewayJson.parseToJsonElement(text).jsonObject, null)
        val photon = DirectOsmClient.parsePhotonPlaces(gatewayJson.parseToJsonElement(fixture("photon-places-rijksmuseum.json")).jsonObject, null)
        assertEquals("Damrak 1", DirectOsmClient.mergePlaces("1012LG 1", photon, addresses).first().name)
        assertEquals(photon.first().name, DirectOsmClient.mergePlaces("rijksmuseum", photon, addresses).first().name)
        val merged = DirectOsmClient.mergePlaces("damrak 1", addresses + addresses, emptyList())
        assertEquals(addresses.size, merged.size)
    }

    @Test
    fun searchStillWorksWhenOneServiceIsDown() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                if (request.path!!.startsWith("/pdok/free")) {
                    MockResponse().setBody(javaClass.classLoader!!.getResource("pdok/damrak-1012LG-1.json")!!.readText())
                } else {
                    MockResponse().setResponseCode(503)
                }
        }
        server.start()
        try {
            val client = DirectOsmClient(
                geocoderUrl = server.url("/photon").toString(),
                addressUrl = server.url("/pdok").toString(),
            )
            assertEquals("Damrak 1", client.searchPlaces("1012LG 1", null).first().name)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun dutchTownsGetBoundsFromTheirBoundary() {
        val text = javaClass.classLoader!!.getResource("pdok/towns-rotterdam.json")!!.readText()
        val towns = DirectOsmClient.parsePdokTowns(gatewayJson.parseToJsonElement(text).jsonObject)
        val rotterdam = towns.first()
        assertEquals("Rotterdam", rotterdam.name)
        val (west, south, east, north) = rotterdam.boundsWgs84
        assertTrue(west in 4.3..4.45 && east in 4.55..4.7 && south in 51.8..51.9 && north in 51.95..52.05)
    }

    @Test
    fun citySearchUsesDutchTownsWhenPhotonIsDown() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                if (request.path!!.startsWith("/pdok/free")) {
                    MockResponse().setBody(javaClass.classLoader!!.getResource("pdok/towns-rotterdam.json")!!.readText())
                } else {
                    MockResponse().setResponseCode(503)
                }
        }
        server.start()
        try {
            val client = DirectOsmClient(geocoderUrl = server.url("/photon").toString(), addressUrl = server.url("/pdok").toString())
            assertEquals("Rotterdam", client.searchCities("Rotterdam").first().name)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun avoidOptionsBecomeValhallaCostingOptions() {
        assertNull(DirectOsmClient.costingOptions(top.maler.motogps.model.RouteAvoidance()))
        val options = DirectOsmClient.costingOptions(top.maler.motogps.model.RouteAvoidance(motorways = true, ferries = true))!!
        assertEquals("""{"motorcycle":{"use_highways":0.0,"use_ferry":0.0}}""", options.toString())
        val avoid = top.maler.motogps.model.RouteAvoidance(motorways = true, tolls = true)
        assertEquals(avoid, top.maler.motogps.model.RouteAvoidance.decode(avoid.encode()))
        assertEquals(top.maler.motogps.model.RouteAvoidance(), top.maler.motogps.model.RouteAvoidance.decode(null))
    }

    @Test
    fun avoidOptionsAreNeverSentToAGateway() {
        val request = RouteRequest(
            requestId = 7, origin = amsterdam, destination = utrecht,
            avoid = top.maler.motogps.model.RouteAvoidance(motorways = true),
        )
        val json = gatewayJson.encodeToString(RouteRequest.serializer(), request)
        assertTrue("avoid" !in json && "motorways" !in json)
    }

    @Test
    fun reroutesKeepTheAvoidChoices() = runBlocking {
        var seen: top.maler.motogps.model.RouteAvoidance? = null
        val client = object : GatewayClient("https://example.invalid/") {
            override suspend fun route(request: RouteRequest): top.maler.motogps.model.RouteEnvelope {
                seen = request.avoid
                throw GatewayException.InvalidResponse()
            }
        }
        val provider = top.maler.motogps.nav.GatewayRouteProvider(client) { top.maler.motogps.model.RouteAvoidance(tolls = true) }
        runCatching { provider.route(RouteRequest(requestId = 1, origin = amsterdam, destination = utrecht, isReroute = true)) }
        assertEquals(top.maler.motogps.model.RouteAvoidance(tolls = true), seen)
    }

    @Test
    fun alternativesThatBreakAvoidChoicesAreDropped() {
        val payload = gatewayJson.parseToJsonElement(fixture("valhalla-route-amsterdam-utrecht.json")).jsonObject
        val trip = payload["trip"]!!.jsonObject
        fun withHighway(value: Boolean) = kotlinx.serialization.json.JsonObject(trip + ("summary" to kotlinx.serialization.json.JsonObject(
            trip["summary"]!!.jsonObject + ("has_highway" to kotlinx.serialization.json.JsonPrimitive(value)),
        )))
        val mixed = kotlinx.serialization.json.JsonObject(mapOf(
            "trip" to withHighway(false),
            "alternates" to kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonObject(mapOf("trip" to withHighway(true))))),
        ))
        val avoid = top.maler.motogps.model.RouteAvoidance(motorways = true)
        assertEquals(1, DirectOsmClient.parseValhallaRoutes(mixed, 0, 3, avoid).size)
        assertEquals(2, DirectOsmClient.parseValhallaRoutes(mixed, 0, 3).size)
        // Nothing respects the choice (e.g. only a motorway bridge exists): keep the best one.
        val onlyMotorway = kotlinx.serialization.json.JsonObject(mapOf("trip" to withHighway(true)))
        assertEquals(1, DirectOsmClient.parseValhallaRoutes(onlyMotorway, 0, 3, avoid).size)
    }
}
