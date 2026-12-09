package top.maler.motogps.gateway

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import top.maler.motogps.model.TrafficLevel

class TomTomTrafficTest {
    private val route by lazy {
        DirectOsmClient.parseValhallaRoutes(
            gatewayJson.parseToJsonElement(
                javaClass.classLoader!!.getResource("valhalla/trace-route-amsterdam-utrecht.json")!!.readText(),
            ).jsonObject, 1, 1,
        ).first()
    }

    /** Shaped like TomTom's calculateRoute answer: points along the route and TRAFFIC sections by point index. */
    private fun answer(): String {
        val points = route.polyline.filterIndexed { i, _ -> i % 4 == 0 } + route.polyline.last()
        val n = points.size
        return """{"routes":[{"summary":{"lengthInMeters":53000,"travelTimeInSeconds":4200,"trafficDelayInSeconds":900},
            "legs":[{"points":[${points.joinToString(",") { """{"latitude":${it.latitudeDeg},"longitude":${it.longitudeDeg}}""" }}]}],
            "sections":[{"startPointIndex":0,"endPointIndex":${n - 1},"sectionType":"TRAVEL_MODE","travelMode":"motorcycle"},
              {"startPointIndex":${n / 2},"endPointIndex":${n / 2 + 20},"sectionType":"TRAFFIC","simpleCategory":"JAM","magnitudeOfDelay":2,"delayInSeconds":600},
              {"startPointIndex":${n - 30},"endPointIndex":${n - 25},"sectionType":"TRAFFIC","simpleCategory":"ROAD_CLOSURE","magnitudeOfDelay":4}]}]}"""
    }

    @Test
    fun jamsBecomeTrafficAlongTheValhallaRoute() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(answer()))
        server.start()
        try {
            var now = 0L
            val traffic = TomTomTraffic({ "test-key" }, baseUrl = server.url("/routing/1/calculateRoute").toString(), clock = { now })
            val plan = traffic.withTraffic(route)
            val request = server.takeRequest()
            assertTrue(request.path!!.contains("key=test-key") && request.path!!.contains("traffic=true"))
            assertTrue(request.body.readUtf8().contains("supportingPoints"))
            assertEquals(4200, plan.totalDurationS)
            assertEquals(route.routeId, plan.routeId) // NavCore keeps following the same route
            assertEquals(listOf(TrafficLevel.CONGESTED, TrafficLevel.SEVERE), plan.traffic.map { it.level })
            val jam = plan.traffic[0]
            assertTrue(jam.startOffsetM in route.totalDistanceM * 0.4..route.totalDistanceM * 0.6)
            assertTrue(plan.traffic.last().endOffsetM <= route.totalDistanceM + 1)
            // Within 3 minutes the same route is not asked for again.
            now = 60_000
            assertSame(plan, traffic.withTraffic(route))
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun withoutAKeyOrOnErrorsTheRouteIsUnchanged() = runBlocking {
        assertSame(route, TomTomTraffic({ null }).withTraffic(route))
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(403))
        server.start()
        try {
            assertSame(route, TomTomTraffic({ "bad" }, baseUrl = server.url("/x").toString()).withTraffic(route))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun longRoutesSendAtMostAThousandPoints() {
        val long = route.copy(polyline = List(20) { route.polyline }.flatten(), totalDistanceM = 1_000_000.0)
        assertTrue(TomTomTraffic.supportingPoints(long).size <= 1_000)
    }
}
