package top.maler.motogps.nav

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import top.maler.motogps.TestStrings
import top.maler.motogps.core.NavCoreSnapshot
import top.maler.motogps.gateway.DirectOsmClient
import top.maler.motogps.gateway.TomTomSearch
import top.maler.motogps.gateway.gatewayJson
import top.maler.motogps.model.ManeuverType
import top.maler.motogps.model.RouteRequest
import top.maler.motogps.model.WGS84Point

class FuelAndSearchTest {
    @Before
    fun strings() = TestStrings.install()

    private fun resource(name: String): String = javaClass.classLoader!!.getResource(name)!!.readText()
    private fun json(name: String) = gatewayJson.parseToJsonElement(resource(name)).jsonObject

    private val route by lazy { DirectOsmClient.parseValhallaRoutes(json("valhalla/trace-route-amsterdam-utrecht.json"), 1, 1).first() }

    @Test
    fun tomTomFindsBusinessesWithTheirAddress() {
        val places = TomTomSearch.parsePlaces(json("tomtom-search-mcdonalds.json"))
        assertTrue(places.size >= 3)
        val first = places.first()
        assertEquals("McDonald's Utrecht Overvecht", first.name)
        assertEquals("Gloriantdreef 48, 3562 KZ Utrecht", first.address)
        assertEquals("Utrecht", first.city)
        assertTrue(first.id.startsWith("tomtom:"))
        assertEquals(2_765.0, first.distanceM!!, 1.0)
    }

    @Test
    fun fuelStationsComeInRouteOrderWithTheirDetour() {
        val stops = TomTomSearch.parseFuel(json("tomtom-along-route-fuel.json"), startOffsetM = 1_000.0)
        assertTrue(stops.size in 15..20)
        assertTrue(stops.zipWithNext().all { (a, b) -> b.offsetM >= a.offsetM })
        assertEquals("BP", stops.first().name)
        assertEquals(6_832.0, stops.first().offsetM, 0.5)
        assertEquals(169, stops.first().detourS)
        // TomTom lists the same BP twice at one spot; one is kept.
        assertEquals(1, stops.count { it.name == "BP" && Math.round(it.offsetM / 100) == 141L })
    }

    @Test
    fun onlyTheRouteAheadIsSent() {
        val (all, start) = TomTomSearch.routeAhead(route, 0.0)
        assertEquals(0.0, start, 1e-6)
        val (ahead, from) = TomTomSearch.routeAhead(route, 30_000.0)
        assertTrue(from in 29_000.0..30_000.0)
        assertTrue(ahead.size < all.size && ahead.size <= 1_000)
        assertEquals(route.polyline.last().latitudeDeg, ahead.last().latitudeDeg, 1e-9)
    }

    @Test
    fun searchUsesTomTomInsteadOfPhotonWithAKey() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path!!.startsWith("/tomtom/search/") -> MockResponse().setBody(resource("tomtom-search-mcdonalds.json"))
                request.path!!.startsWith("/pdok/") -> MockResponse().setBody("""{"response":{"docs":[]}}""")
                else -> MockResponse().setResponseCode(500) // Photon must not be needed
            }
        }
        server.start()
        try {
            val client = DirectOsmClient(
                geocoderUrl = server.url("/photon").toString(),
                addressUrl = server.url("/pdok").toString(),
                tomTomSearch = TomTomSearch({ "k" }, baseUrl = server.url("/tomtom").toString()),
            )
            val places = client.searchPlaces("mcdonalds utrecht", WGS84Point(longitudeDeg = 5.12, latitudeDeg = 52.09))
            assertEquals("McDonald's Utrecht Overvecht", places.first().name)
            val paths = (1..server.requestCount).map { server.takeRequest().path!! }
            assertTrue(paths.none { it.startsWith("/photon") })
            assertTrue(paths.first { it.startsWith("/tomtom") }.contains("mcdonalds%20utrecht.json"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun aStopRidesThereThenOnAndIsMarkedReached() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/route") MockResponse().setBody(resource("valhalla/route-westerpark-to-dam.json"))
                else MockResponse().setResponseCode(404)
        }
        server.start()
        try {
            val client = DirectOsmClient(routerUrl = server.url("/").toString())
            val stopPoint = WGS84Point(longitudeDeg = 4.8932, latitudeDeg = 52.3729)
            val provider = StopoverRouteProvider(client, stopPoint, "Esso", GatewayRouteProvider(client), "You have reached Esso.")
            val origin = WGS84Point(longitudeDeg = 4.8720, latitudeDeg = 52.3790)
            val request = RouteRequest(requestId = 3, origin = origin, destination = WGS84Point(longitudeDeg = 5.12, latitudeDeg = 52.09))
            val plan = provider.route(request).route
            // Canned legs: 6.98 km to the stop and 6.98 km on.
            assertEquals(13_960.0, plan.totalDistanceM, 5.0)
            val stop = plan.maneuvers.first { it.instruction == "You have reached Esso." }
            assertEquals(6_980.0, stop.routeOffsetM, 1.0)
            assertEquals(1, plan.maneuvers.count { it.type == ManeuverType.ARRIVE })
            // Traffic refresh returns the same route; nothing is reached yet.
            assertEquals(plan.routeId, provider.route(request.copy(requestId = 4, previousRouteId = plan.routeId)).route.routeId)
            provider.observe(NavCoreSnapshot(routeId = plan.routeId, routeProgressM = 3_000.0))
            assertFalse(provider.reached)
            provider.observe(NavCoreSnapshot(routeId = plan.routeId, routeProgressM = 6_950.0))
            assertTrue(provider.reached)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun aBusyRouteServerIsRetriedOnceButNoRouteIsNot() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody(resource("valhalla/route-westerpark-to-dam.json")))
        server.enqueue(MockResponse().setResponseCode(400))
        server.start()
        try {
            val client = DirectOsmClient(routerUrl = server.url("/").toString())
            val a = WGS84Point(longitudeDeg = 4.8720, latitudeDeg = 52.3790)
            val b = WGS84Point(longitudeDeg = 4.8932, latitudeDeg = 52.3729)
            assertEquals(6_980.0, client.routeBetween(a, b, top.maler.motogps.model.RouteAvoidance()).totalDistanceM, 1.0)
            assertEquals(2, server.requestCount)
            val noRoute = runCatching { client.routeBetween(a, b, top.maler.motogps.model.RouteAvoidance()) }.exceptionOrNull()
            assertTrue(noRoute is top.maler.motogps.gateway.GatewayException.Rejected)
            assertEquals(3, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}
