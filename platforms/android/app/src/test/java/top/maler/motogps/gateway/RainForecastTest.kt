package top.maler.motogps.gateway

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.maler.motogps.model.GCJ02Point

class RainForecastTest {
    private val amsterdam = ZoneId.of("Europe/Amsterdam")
    private fun at(h: Int, m: Int) = ZonedDateTime.of(2026, 12, 9, h, m, 0, 0, amsterdam).toInstant().toEpochMilli()

    /** Buienradar text: "intensity|HH:MM", 24 rows of 5 minutes, CRLF line ends. */
    private fun text(start: ZonedDateTime, values: (Int) -> Int) =
        (0 until 24).joinToString("\r\n") { i ->
            val t = start.plusMinutes(5L * i)
            "%03d|%02d:%02d".format(values(i), t.hour, t.minute)
        } + "\r\n"

    private val route by lazy {
        val payload = gatewayJson.parseToJsonElement(
            javaClass.classLoader!!.getResource("valhalla/trace-route-amsterdam-utrecht.json")!!.readText(),
        ).jsonObject
        DirectOsmClient.parseValhallaRoutes(payload, 1, 1).first()
    }

    @Test
    fun parsesIntensityAndCrossesMidnight() {
        val now = at(23, 2)
        val rows = RainForecast.parse(text(ZonedDateTime.of(2026, 12, 9, 23, 0, 0, 0, amsterdam)) { if (it == 6) 77 else 0 }, now)
        assertEquals(24, rows.size)
        assertTrue(rows.zipWithNext().all { (a, b) -> b.epochMs - a.epochMs == 300_000L })
        // 077 → 10^((77-109)/32) = 0.1 mm/h, at 23:30.
        assertEquals(0.1, RainForecast.intensityAt(rows, at(23, 31))!!, 1e-9)
        assertEquals(0.0, RainForecast.intensityAt(rows, at(23, 50))!!, 1e-9)
        assertNull(RainForecast.intensityAt(rows, at(23, 2) + 3 * 3_600_000L))
    }

    @Test
    fun samplesStayInTheRadarAreaAndTheTwoHours() {
        val samples = RainForecast.samples(route, 0.0, null)
        assertTrue(samples.size in 5..12)
        assertEquals(0.0, samples.first().offsetM, 1e-6)
        assertTrue(samples.last().etaS <= 115 * 60)
        assertTrue(samples.zipWithNext().all { (a, b) -> b.offsetM > a.offsetM && b.etaS >= a.etaS })
        val china = route.copy(polyline = route.polyline.map { GCJ02Point(longitudeDeg = it.longitudeDeg + 110, latitudeDeg = it.latitudeDeg - 20) })
        assertTrue(RainForecast.samples(china, 0.0, null).isEmpty())
    }

    @Test
    fun findsTheFirstRainOnTheWay() = runBlocking {
        val now = at(14, 3)
        val start = ZonedDateTime.of(2026, 12, 9, 14, 0, 0, 0, amsterdam)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val lon = request.requestUrl!!.queryParameter("lon")!!.toDouble()
                // Rain east of 5.0 (towards Utrecht) from 14:20 on; dry in Amsterdam.
                return MockResponse().setBody(text(start) { i -> if (lon > 5.0 && i >= 4) 140 else 0 })
            }
        }
        server.start()
        try {
            val forecast = RainForecast(baseUrl = server.url("/raintext").toString(), clock = { now })
            val outlook = forecast.alongRoute(route)!!
            assertTrue(!outlook.isDry)
            assertTrue(outlook.firstRainAtM!! > 10_000)
            assertTrue(outlook.firstRainInMinutes!! in 10..60)
            assertEquals(RainLevel.MODERATE, outlook.level) // 140 → 9.3 mm/h
        } finally {
            server.shutdown()
        }
    }
}
