package top.maler.motogps.nav

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.maler.motogps.core.NavCoreSnapshot
import top.maler.motogps.gateway.DirectOsmClient
import top.maler.motogps.gateway.gatewayJson
import top.maler.motogps.model.ManeuverType
import top.maler.motogps.model.RoutePlan
import top.maler.motogps.model.SpeedLimitSpan

class VoiceAndSpeedLimitTest {
    private fun backendFixture(name: String): String =
        listOf("../../../backend/fixtures/$name", "../../backend/fixtures/$name", "backend/fixtures/$name")
            .map(::File).first { it.isFile }.readText()

    private fun resource(name: String): String = javaClass.classLoader!!.getResource(name)!!.readText()

    private val route: RoutePlan by lazy {
        val payload = gatewayJson.parseToJsonElement(backendFixture("valhalla-route-amsterdam-utrecht.json")).jsonObject
        DirectOsmClient.parseValhallaRoutes(payload, generatedAtMs = 1, maximumRoutes = 1).first()
    }

    @Test
    fun valhallaSpokenTextIsKept() {
        val first = route.maneuvers[0]
        assertEquals("Bear right onto Prins Hendrikkade.", first.verbalPre)
        assertTrue(first.verbalAlert.isNotEmpty())
        assertTrue(route.maneuvers.last().type == ManeuverType.ARRIVE && route.maneuvers.last().verbalPre.isNotEmpty())
    }

    @Test
    fun polylineEncodingRoundTrips() {
        val encoded = DirectOsmClient.encodePolyline6(route.polyline.map {
            top.maler.motogps.model.WGS84Point(longitudeDeg = it.longitudeDeg, latitudeDeg = it.latitudeDeg)
        })
        val decoded = DirectOsmClient.decodePolyline6(encoded)
        assertEquals(route.polyline.size, decoded.size)
        assertEquals(route.polyline[500].latitudeDeg, decoded[500].latitudeDeg, 1e-6)
        assertEquals(route.polyline.last().longitudeDeg, decoded.last().longitudeDeg, 1e-6)
    }

    @Test
    fun longRoutesAreTracedInPieces() {
        // 1,000 points 1 km apart: about 7 pieces of <= 150 km sharing their ends.
        val cumulative = DoubleArray(1_000) { it * 1_000.0 }
        val chunks = DirectOsmClient.traceChunks(cumulative)
        assertEquals(0, chunks.first().first)
        assertEquals(999, chunks.last().last)
        assertTrue(chunks.all { cumulative[it.last] - cumulative[it.first] <= 150_000.0 })
        assertTrue(chunks.zipWithNext().all { (a, b) -> a.last == b.first })
    }

    @Test
    fun realTraceGivesSpeedLimitsAlongTheRoute() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(resource("valhalla/trace-amsterdam-utrecht.json")))
        server.start()
        try {
            val client = DirectOsmClient(routerUrl = server.url("/").toString())
            val spans = client.speedLimits(route)
            val request = server.takeRequest()
            assertEquals("/trace_attributes", request.path)
            assertTrue(request.body.readUtf8().contains("\"walk_or_snap\""))
            assertTrue(spans.zipWithNext().all { (a, b) -> b.startOffsetM >= a.endOffsetM - 1.0 })
            val covered = spans.sumOf { it.endOffsetM - it.startOffsetM }
            assertTrue("covered $covered", covered > 0.9 * route.totalDistanceM)
            // The A2 towards Utrecht is a 100 km/h motorway; Amsterdam's centre is 30 or 50.
            assertEquals(100, SpeedLimitLookup.at(spans, route.totalDistanceM * 0.6))
            assertTrue(SpeedLimitLookup.at(spans, 300.0) in setOf(30, 50))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun lookupFindsTheSpanOrNothing() {
        val spans = DirectOsmClient.mergeSpans(listOf(
            SpeedLimitSpan(100.0, 200.0, 50), SpeedLimitSpan(0.0, 100.0, 50), SpeedLimitSpan(250.0, 400.0, 80),
        ))
        assertEquals(2, spans.size)
        assertEquals(50, SpeedLimitLookup.at(spans, 150.0))
        assertEquals(0, SpeedLimitLookup.at(spans, 220.0))
        assertEquals(80, SpeedLimitLookup.at(spans, 399.0))
        assertEquals(0, SpeedLimitLookup.at(spans, 400.0))
    }

    private val phrases = object : VoicePromptPlanner.Phrases {
        override fun inDistance(meters: Int, kilometers: Double?, text: String) =
            if (kilometers != null) "In $kilometers km, $text" else "In $meters m, $text"
        override val rerouted = "Route recalculated."
    }

    private fun snapshot(maneuverId: Long, distanceM: Double, speedMps: Double = 13.0, routeId: String = route.routeId) =
        NavCoreSnapshot(
            stateName = "navigating", routeId = routeId, hasNextManeuver = true,
            maneuverId = maneuverId, distanceToManeuverM = distanceM, speedMps = speedMps,
        )

    @Test
    fun announcesEachManeuverEarlyAndClose() {
        val planner = VoicePromptPlanner(phrases)
        val m = route.maneuvers[0]
        assertNull(planner.next(snapshot(m.id, 900.0), route))
        assertEquals("In 300 m, ${VoicePromptPlanner.lowerFirst(m.verbalAlert)}", planner.next(snapshot(m.id, 340.0), route))
        assertNull(planner.next(snapshot(m.id, 300.0), route))
        assertEquals(m.verbalPre, planner.next(snapshot(m.id, 95.0), route))
        assertNull(planner.next(snapshot(m.id, 40.0), route))
    }

    @Test
    fun motorwaySpeedAnnouncesFurtherAhead() {
        val planner = VoicePromptPlanner(phrases)
        val m = route.maneuvers.first { it.type != ManeuverType.CONTINUE }
        val prompt = planner.next(snapshot(m.id, 1_480.0, speedMps = 30.0), route)
        assertTrue(prompt!!.startsWith("In 1.5 km, "))
    }

    @Test
    fun saysRouteRecalculatedAfterAReroute() {
        val planner = VoicePromptPlanner(phrases)
        val m = route.maneuvers[0]
        planner.next(snapshot(m.id, 900.0), route)
        val other = route.copy(routeId = "osm-new")
        val prompt = planner.next(snapshot(m.id, 80.0, routeId = "osm-new"), other)
        assertEquals("Route recalculated. ${m.verbalPre}", prompt)
    }

    @Test
    fun silentWhenNotNavigating() {
        val planner = VoicePromptPlanner(phrases)
        assertNull(planner.next(snapshot(route.maneuvers[0].id, 50.0).copy(stateName = "rerouting"), route))
    }
}
