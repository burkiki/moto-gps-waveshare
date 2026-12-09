package top.maler.motogps.nav

import kotlinx.coroutines.runBlocking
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
import top.maler.motogps.gateway.DirectOsmClient
import top.maler.motogps.gateway.Gpx
import top.maler.motogps.gateway.GpxException
import top.maler.motogps.gateway.gatewayJson
import top.maler.motogps.model.ManeuverType
import top.maler.motogps.model.RouteRequest
import top.maler.motogps.model.WGS84Point
import kotlinx.serialization.json.jsonObject

class GpxTest {
    @Before
    fun strings() = TestStrings.install()

    private fun resource(name: String): String = javaClass.classLoader!!.getResource(name)!!.readText()

    private val traced by lazy {
        DirectOsmClient.parseValhallaRoutes(
            gatewayJson.parseToJsonElement(resource("valhalla/trace-route-amsterdam-utrecht.json")).jsonObject, 1, 1,
        ).first()
    }

    @Test
    fun exportedRouteReadsBackAsADenseTrack() {
        val xml = Gpx.write(traced, "Dam → Utrecht & back")
        assertTrue(xml.contains("Dam → Utrecht &amp; back"))
        val track = Gpx.parse(xml.byteInputStream(), "fallback")
        assertEquals("Dam → Utrecht & back", track.name)
        assertTrue(track.dense)
        assertEquals(traced.polyline.size, track.points.size)
        assertEquals(traced.polyline.last().latitudeDeg, track.points.last().latitudeDeg, 1e-6)
    }

    @Test
    fun sparseRoutePointsWithAPrefixAreRoutedBetween() {
        val xml = """<?xml version="1.0"?>
            <g:gpx xmlns:g="http://www.topografix.com/GPX/1/1" version="1.1">
              <g:rte><g:name>Veluwe loop</g:name>
                <g:rtept lat="52.0907" lon="5.1214"/><g:rtept lat="52.1561" lon="5.3878"/>
                <g:rtept lat="52.2112" lon="5.9699"/><g:rtept lat="52.0907" lon="5.1214"/>
              </g:rte>
            </g:gpx>"""
        val track = Gpx.parse(xml.byteInputStream(), "fallback")
        assertEquals("Veluwe loop", track.name)
        assertEquals(4, track.points.size)
        assertFalse(track.dense)
    }

    @Test(expected = GpxException::class)
    fun refusesDoctypes() {
        Gpx.parse("""<?xml version="1.0"?><!DOCTYPE gpx [<!ENTITY x SYSTEM "file:///etc/passwd">]><gpx><trk><trkseg>
            <trkpt lat="1" lon="1"><name>&x;</name></trkpt><trkpt lat="2" lon="2"/></trkseg></trk></gpx>""".byteInputStream(), "x")
    }

    @Test
    fun thinningKeepsEndsAndDropsCrowdedPoints() {
        val points = List(1_000) { WGS84Point(longitudeDeg = 5.0, latitudeDeg = 52.0 + it * 0.00001) } // ~1.1 m apart
        val thinned = Gpx.thinned(points)
        assertTrue(thinned.size in 40..50)
        assertEquals(points.first(), thinned.first())
        assertEquals(points.last(), thinned.last())
    }

    @Test
    fun piecesStitchIntoOneRide() {
        val half = traced.copy(routeId = "b")
        val ride = DirectOsmClient.stitch(listOf(traced.copy(routeId = "a"), half), 5)
        assertEquals(traced.totalDistanceM * 2, ride.totalDistanceM, 0.1)
        assertEquals(1, ride.maneuvers.count { it.type == ManeuverType.ARRIVE })
        assertTrue(ride.maneuvers.zipWithNext().all { (a, b) -> b.routeOffsetM >= a.routeOffsetM })
        assertEquals((1L..ride.maneuvers.size).toList(), ride.maneuvers.map { it.id })
    }

    private fun server(): MockWebServer = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/trace_route" -> MockResponse().setBody(resource("valhalla/trace-route-amsterdam-utrecht.json"))
                "/route" -> MockResponse().setBody(resource("valhalla/route-westerpark-to-dam.json"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        start()
    }

    private fun planner(server: MockWebServer): GpxRoutePlanner {
        val track = Gpx.parse(Gpx.write(traced, "ride").byteInputStream(), "ride")
        return GpxRoutePlanner(DirectOsmClient(routerUrl = server.url("/").toString()), track)
    }

    @Test
    fun startingAtTheTrackFollowsItDirectly() = runBlocking {
        val server = server()
        try {
            val start = traced.polyline.first().let { WGS84Point(longitudeDeg = it.longitudeDeg, latitudeDeg = it.latitudeDeg) }
            val plan = planner(server).plan(start)
            assertEquals(traced.totalDistanceM, plan.totalDistanceM, 1.0)
            assertEquals(1, server.requestCount) // only the map matching
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun startingElsewhereRidesToTheStartThenJoins() = runBlocking {
        val server = server()
        try {
            val plan = planner(server).plan(WGS84Point(longitudeDeg = 4.8720, latitudeDeg = 52.3790))
            assertEquals(6_980.0 + traced.totalDistanceM, plan.totalDistanceM, 5.0)
            val join = plan.maneuvers.first { it.instruction == "Join the GPX route" }
            assertEquals(6_980.0, join.routeOffsetM, 1.0)
            assertEquals(1, plan.maneuvers.count { it.type == ManeuverType.ARRIVE })
            assertTrue(plan.maneuvers.zipWithNext().all { (a, b) -> b.routeOffsetM >= a.routeOffsetM })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun rerouteRejoinsAheadInsteadOfGoingToTheFinish() = runBlocking {
        val server = server()
        try {
            val planner = planner(server)
            val start = traced.polyline.first().let { WGS84Point(longitudeDeg = it.longitudeDeg, latitudeDeg = it.latitudeDeg) }
            val first = planner.plan(start)
            // Traffic refreshes get the same route back.
            val same = planner.route(RouteRequest(requestId = 7, origin = start, destination = start, previousRouteId = first.routeId))
            assertEquals(first.routeId, same.route.routeId)
            // Off the track halfway: rejoin near there, not at the start or the finish.
            val halfway = traced.polyline[traced.polyline.size / 2]
            val off = WGS84Point(longitudeDeg = halfway.longitudeDeg + 0.004, latitudeDeg = halfway.latitudeDeg)
            val rerouted = planner.route(RouteRequest(requestId = 8, origin = off, destination = start, isReroute = true)).route
            val rest = rerouted.totalDistanceM - 6_980.0 // the canned connector
            assertTrue("rest $rest", rest in traced.totalDistanceM * 0.3..traced.totalDistanceM * 0.7)
        } finally {
            server.shutdown()
        }
    }
}
