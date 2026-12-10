package top.maler.motogps.nav

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import top.maler.motogps.TestStrings
import top.maler.motogps.gateway.DirectOsmClient
import top.maler.motogps.gateway.Gpx
import top.maler.motogps.gateway.RoundTripPlanner
import top.maler.motogps.gateway.RouteWeather
import top.maler.motogps.gateway.SpeedCamera
import top.maler.motogps.gateway.SpeedCameraAlerts
import top.maler.motogps.gateway.SpeedCameras
import top.maler.motogps.gateway.gatewayJson
import top.maler.motogps.model.RoadStyle
import top.maler.motogps.model.CustomRoadMix
import top.maler.motogps.model.SpeedLimitSpan
import top.maler.motogps.gateway.RoadMix
import top.maler.motogps.model.RouteAvoidance
import top.maler.motogps.model.WGS84Point

class RideAidsTest {
    @Before
    fun strings() = TestStrings.install()

    private fun resource(name: String): String = javaClass.classLoader!!.getResource(name)!!.readText()
    private fun json(name: String) = gatewayJson.parseToJsonElement(resource(name)).jsonObject
    private val route by lazy { DirectOsmClient.parseValhallaRoutes(json("valhalla/trace-route-amsterdam-utrecht.json"), 1, 1).first() }
    private val points by lazy { route.polyline.map { WGS84Point(longitudeDeg = it.longitudeDeg, latitudeDeg = it.latitudeDeg) } }

    // ------------------------------------------------------------- road type

    @Test
    fun roadTypeIsStoredWithTheAvoidOptions() {
        val quiet = RouteAvoidance(tolls = true, roadStyle = RoadStyle.QUIET)
        assertEquals("tolls,style:quiet", quiet.encode())
        assertEquals(quiet, RouteAvoidance.decode(quiet.encode()))
        assertEquals(RoadStyle.FAST, RouteAvoidance.decode("motorways").roadStyle)
        assertTrue(RouteAvoidance(roadStyle = RoadStyle.MAIN).avoidsMotorways)
        assertFalse(RouteAvoidance().avoidsMotorways)
    }

    @Test
    fun quietRoadsAlsoKeepOffMainRoads() {
        val main = DirectOsmClient.costingOptions(RouteAvoidance(roadStyle = RoadStyle.MAIN))!!["motorcycle"]!!.jsonObject
        assertEquals("0.0", main["use_highways"].toString())
        assertNull(main["top_speed"])
        val quiet = DirectOsmClient.costingOptions(RouteAvoidance(roadStyle = RoadStyle.QUIET))!!["motorcycle"]!!.jsonObject
        assertEquals("80", (quiet["top_speed"] as JsonPrimitive).content.substringBefore('.'))
        assertNull(DirectOsmClient.costingOptions(RouteAvoidance()))
    }

    @Test
    fun customMixIsStoredAndSteersMotorwayUse() {
        val custom = RouteAvoidance(roadStyle = RoadStyle.CUSTOM, custom = CustomRoadMix(40))
        assertEquals("style:custom:40", custom.encode())
        assertEquals(custom, RouteAvoidance.decode(custom.encode()))
        assertFalse(custom.avoidsMotorways)
        assertTrue(RouteAvoidance(roadStyle = RoadStyle.CUSTOM, custom = CustomRoadMix(0)).avoidsMotorways)
        val options = DirectOsmClient.costingOptions(custom, highwayUse = 0.27)!!["motorcycle"]!!.jsonObject
        assertEquals(0.27, (options["use_highways"] as JsonPrimitive).content.toDouble(), 1e-9)
        val guessed = DirectOsmClient.costingOptions(custom)!!["motorcycle"]!!.jsonObject
        assertEquals(DirectOsmClient.guessHighwayUse(40), (guessed["use_highways"] as JsonPrimitive).content.toDouble(), 1e-9)
        // "Avoid motorways" still wins over a custom mix.
        val avoid = DirectOsmClient.costingOptions(custom.copy(motorways = true), highwayUse = 0.4)!!["motorcycle"]!!.jsonObject
        assertEquals(0.0, (avoid["use_highways"] as JsonPrimitive).content.toDouble(), 1e-9)
    }

    @Test
    fun roadMixSplitsTheRouteBySpeedLimit() {
        val spans = listOf(
            SpeedLimitSpan(0.0, 1_000.0, 30),
            SpeedLimitSpan(1_000.0, 2_000.0, 50),
            SpeedLimitSpan(2_000.0, 5_000.0, 80),
            SpeedLimitSpan(5_000.0, 9_000.0, 100),
        )
        val mix = RoadMix.of(spans, 10_000.0)!!
        assertEquals(0.2, mix.slow, 1e-9)
        assertEquals(0.3, mix.medium, 1e-9)
        assertEquals(0.4, mix.fast, 1e-9)
        assertEquals(0.1, mix.unknown, 1e-9)
        assertEquals(listOf(30, 50, 80, 100), mix.byLimit.map { it.first })
        assertEquals(0.3, mix.byLimit.first { it.first == 80 }.second, 1e-9)
        assertNull(RoadMix.of(emptyList(), 10_000.0))
        // Spans past the route end never push the total over 100 %.
        val over = RoadMix.of(listOf(SpeedLimitSpan(0.0, 12_000.0, 120)), 10_000.0)!!
        assertEquals(1.0, over.fast, 1e-9)
        assertEquals(0.0, over.unknown, 1e-9)
    }

    // ------------------------------------------------------------- round trip

    @Test
    fun roundTripCircleLeavesInTheChosenDirection() {
        val start = WGS84Point(longitudeDeg = 5.12, latitudeDeg = 52.09)
        val radius = RoundTripPlanner.radiusM(90, RoadStyle.MAIN)
        val (side1, far, side2) = RoundTripPlanner.waypoints(start, 90.0, radius, clockwise = true)
        // The far point lies two radii due east.
        assertEquals(2 * radius, Gpx.distanceM(start, far), 2 * radius * 0.01)
        assertEquals(52.09, far.latitudeDeg, 0.01)
        assertTrue(far.longitudeDeg > 5.12)
        // The side points are a quarter of the way round, on either side.
        assertEquals(radius * Math.sqrt(2.0), Gpx.distanceM(start, side1), radius * 0.02)
        assertTrue((side1.latitudeDeg - 52.09) * (side2.latitudeDeg - 52.09) < 0)
    }

    @Test
    fun anyDirectionSpreadsTheThreeLoops() {
        assertEquals(listOf(10.0, 130.0, 250.0), RoundTripPlanner.headings(null, 10.0))
        assertEquals(listOf(0.0, 35.0, 325.0), RoundTripPlanner.headings(0.0, 99.0))
        // Quieter roads mean a smaller circle for the same time.
        assertTrue(RoundTripPlanner.radiusM(60, RoadStyle.QUIET) < RoundTripPlanner.radiusM(60, RoadStyle.FAST))
    }

    // ------------------------------------------------------------- weather

    @Test
    fun weatherIsReadAtTheHourTheRiderArrives() {
        val now = 1_765_000_000_000L
        val samples = RouteWeather.samples(route, 0.0, null)
        assertTrue(samples.size in 3..10)
        assertEquals(0L, samples.first().etaS)
        val hourStart = now / 1000 / 3600 * 3600
        // Every point: 3 °C now, 1 °C an hour later; a gale from the north at the last point.
        val payload = buildJsonArray {
            samples.forEachIndexed { i, _ ->
                add(buildJsonObject {
                    put("hourly", buildJsonObject {
                        put("time", buildJsonArray { (0..5).forEach { add(JsonPrimitive(hourStart + it * 3600)) } })
                        put("temperature_2m", buildJsonArray { listOf(3.0, 1.0, 1.0, 1.0, 1.0, 1.0).forEach { add(JsonPrimitive(it)) } })
                        put("wind_gusts_10m", buildJsonArray { repeat(6) { add(JsonPrimitive(if (i == samples.lastIndex) 70.0 else 20.0)) } })
                        put("wind_direction_10m", buildJsonArray { repeat(6) { add(JsonPrimitive(0.0)) } })
                    })
                })
            }
        }
        val outlook = RouteWeather.outlook(samples, payload, now)!!
        assertEquals(70.0, outlook.maximumGustKph, 1e-6)
        assertTrue(outlook.maximumCrossGustKph <= 70.0)
        assertTrue(outlook.slipperyRisk)
        assertTrue(outlook.hasWarning)
    }

    // ------------------------------------------------------------- speed cameras

    @Test
    fun camerasAreFoundAlongTheRouteOnly() {
        val cumulative = DirectOsmClient.cumulativeDistances(points)
        val scale = route.totalDistanceM / cumulative.last()
        val i = points.size / 2
        val near = points[i]
        val payload = gatewayJson.parseToJsonElement(
            """{"elements":[
              {"type":"node","id":1,"lat":${near.latitudeDeg + 0.00012},"lon":${near.longitudeDeg},"tags":{"highway":"speed_camera","maxspeed":"80"}},
              {"type":"node","id":2,"lat":${near.latitudeDeg + 0.01},"lon":${near.longitudeDeg},"tags":{"highway":"speed_camera"}},
              {"type":"node","id":3,"lat":${points[5].latitudeDeg},"lon":${points[5].longitudeDeg},"tags":{"highway":"speed_camera","maxspeed":"50 mph"}}
            ]}""",
        ).jsonObject
        val cameras = SpeedCameras.project(points, route.totalDistanceM, payload)
        assertEquals(listOf(3L, 1L), cameras.map { it.id })
        assertEquals(cumulative[i] * scale, cameras[1].offsetM, 30.0)
        assertEquals(80, cameras[1].maxSpeedKph)
        assertEquals(50, cameras[0].maxSpeedKph)
    }

    @Test
    fun cameraQueryStaysSmallOnLongRoutes() {
        val query = SpeedCameras.query(points)
        assertTrue(query.startsWith("[out:json]"))
        assertTrue(query.contains("node(around:40,"))
        assertTrue(query.contains("[\"highway\"=\"speed_camera\"]"))
        val coordinates = query.substringAfter("around:40,").substringBefore(")").split(',').size / 2
        assertTrue(coordinates in 100..420)
    }

    @Test
    fun eachCameraIsAnnouncedOnceAboutTwelveSecondsAhead() {
        val alerts = SpeedCameraAlerts()
        val cameras = listOf(SpeedCamera(7, 5_000.0, 100), SpeedCamera(8, 9_000.0, null))
        assertNull(alerts.due(cameras, 4_500.0, 100.0)) // 500 m out at 100 km/h: 18 s, too early
        assertEquals(7L, alerts.due(cameras, 4_700.0, 100.0)?.id)
        assertNull(alerts.due(cameras, 4_800.0, 100.0))
        assertEquals(8L, alerts.next(cameras, 5_100.0)?.id)
        assertEquals(8L, alerts.due(cameras, 8_750.0, 20.0)?.id) // slow: still 300 m warning
    }

    // ------------------------------------------------------------- ride log and range

    @Test
    fun rideLogIgnoresGpsJumpsAndStandingStill() {
        val recorder = RideRecorder()
        var t = 0L
        var step = 0.0
        val track = points.take(200)
        track.forEach { p ->
            t += 5_000
            step += recorder.add(p, speedMps = 15.0, accuracyM = 5.0, atMs = t)
        }
        val expected = Gpx.thinned(track, 20.0).zipWithNext { a, b -> Gpx.distanceM(a, b) }.sum()
        assertEquals(expected, recorder.distanceM, expected * 0.1)
        assertEquals(recorder.distanceM, step, 1e-6)
        // A jump of 5 km in one second is ignored; a poor fix too.
        val before = recorder.distanceM
        recorder.add(WGS84Point(longitudeDeg = track.last().longitudeDeg + 0.07, latitudeDeg = track.last().latitudeDeg), 15.0, 5.0, t + 1_000)
        recorder.add(points[300], 15.0, 200.0, t + 2_000)
        assertEquals(before, recorder.distanceM, 1e-6)
        val ride = recorder.finish("Test", t + 3_000)
        assertFalse(recorder.isEmpty)
        assertTrue(ride.maxSpeedKph in 53.0..55.0)
        assertTrue(ride.toGpx().contains("<trkpt lat="))
        assertTrue(ride.averageMovingKph > 0)
    }

    @Test
    fun rideStoreKeepsRidesNewestFirst() {
        val dir = kotlin.io.path.createTempDirectory("rides").toFile()
        val store = RideStore(dir)
        store.save(Ride("1", "A", 1_000, 2_000, 1_000.0, 60, 50.0, listOf(listOf(52.0, 5.0, 1.0))))
        store.save(Ride("2", "B", 3_000, 4_000, 2_000.0, 60, 60.0, emptyList()))
        assertEquals(listOf("2", "1"), store.list().map { it.id })
        store.delete("2")
        assertEquals(listOf("1"), store.list().map { it.id })
        dir.deleteRecursively()
    }

    @Test
    fun fuelRangeWarnsAtFiftyKilometresLeft() {
        assertFalse(FuelRange(0, 999_000.0).isLow)
        assertFalse(FuelRange(250, 199_000.0).isLow)
        assertTrue(FuelRange(250, 200_000.0).isLow)
        assertEquals(0.0, FuelRange(250, 300_000.0).remainingKm, 1e-9)
        assertNotNull(FuelRange(250, 0.0).takeIf { it.enabled })
    }
}
