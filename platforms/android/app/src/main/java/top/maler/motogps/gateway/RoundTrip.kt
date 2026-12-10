package top.maler.motogps.gateway

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import top.maler.motogps.model.RoadStyle
import top.maler.motogps.model.RouteAvoidance
import top.maler.motogps.model.RoutePlan
import top.maler.motogps.model.WGS84Point

/** What the rider asked for: ride about [durationMin] minutes, heading [directionDeg] (null: any way). */
data class RoundTripRequest(val durationMin: Int, val directionDeg: Double?)

/**
 * Builds loops back to the start: waypoints on a circle that leaves the
 * start in the chosen direction, sized from the wanted riding time, then
 * corrected once with the router's own time estimate.
 */
class RoundTripPlanner(
    private val client: DirectOsmClient,
    private val random: kotlin.random.Random = kotlin.random.Random.Default,
) {
    /** Up to three different loops, closest to the wanted time first. */
    suspend fun plan(origin: WGS84Point, request: RoundTripRequest, avoid: RouteAvoidance): List<RoutePlan> = coroutineScope {
        val headings = headings(request.directionDeg, random.nextDouble(0.0, 360.0))
        val targetS = request.durationMin * 60.0
        val firstRadius = radiusM(request.durationMin, avoid.roadStyle)
        // The free public router turns away bursts: at most two loops at once.
        val gate = Semaphore(2)
        val loops = headings.mapIndexed { index, heading ->
            async {
                try {
                    gate.withPermit { loopNear(origin, heading, firstRadius, targetS, avoid, clockwise = index % 2 == 0) }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
            }
        }.awaitAll().filterNotNull()
        if (loops.isEmpty()) throw GatewayException.Rejected("NO_ROUTE", "no loop")
        distinct(loops).sortedBy { abs(it.totalDurationS - targetS) }.take(3)
    }

    private suspend fun loopNear(
        origin: WGS84Point,
        heading: Double,
        radiusM: Double,
        targetS: Double,
        avoid: RouteAvoidance,
        clockwise: Boolean,
    ): RoutePlan {
        // The router's time estimate decides: resize the circle up to twice.
        var radius = radiusM
        var best = client.loop(origin, waypoints(origin, heading, radius, clockwise), avoid)
        var last = best
        repeat(2) {
            val ratio = targetS / last.totalDurationS.coerceAtLeast(1)
            if (ratio in 0.9..1.1) return best
            radius *= ratio.coerceIn(0.4, 2.5)
            last = runCatching { client.loop(origin, waypoints(origin, heading, radius, clockwise), avoid) }.getOrNull() ?: return best
            if (abs(last.totalDurationS - targetS) < abs(best.totalDurationS - targetS)) best = last
        }
        return best
    }

    companion object {
        /** Average speed in the router's own estimates for such loops, km/h (measured around Utrecht). */
        fun averageKph(style: RoadStyle): Double = when (style) {
            RoadStyle.FAST -> 50.0
            RoadStyle.MAIN -> 38.0
            RoadStyle.QUIET -> 30.0
            RoadStyle.CUSTOM -> 34.0
        }

        /** Roads wind: a loop is ~1.35 times the circle it is drawn on. */
        fun radiusM(durationMin: Int, style: RoadStyle): Double =
            averageKph(style) * 1000.0 * durationMin / 60.0 / (2 * PI * ROAD_FACTOR)

        fun headings(direction: Double?, randomStart: Double): List<Double> =
            if (direction != null) listOf(direction, direction + 35, direction - 35).map { (it + 360) % 360 }
            else listOf(0.0, 120.0, 240.0).map { (randomStart + it) % 360 }

        /**
         * Three points on a circle through [origin] whose centre lies
         * [radiusM] away towards [headingDeg]: the far point, and one each side.
         */
        fun waypoints(origin: WGS84Point, headingDeg: Double, radiusM: Double, clockwise: Boolean): List<WGS84Point> {
            val centre = destination(origin, headingDeg, radiusM)
            val back = headingDeg + 180 // From the centre, the start lies this way.
            val sign = if (clockwise) 1 else -1
            return listOf(90.0, 180.0, 270.0).map { step -> destination(centre, back + sign * step, radiusM) }
        }

        internal fun destination(from: WGS84Point, bearingDeg: Double, distanceM: Double): WGS84Point {
            val r = 6_371_000.0
            val d = distanceM / r
            val b = Math.toRadians(bearingDeg)
            val lat1 = Math.toRadians(from.latitudeDeg)
            val lon1 = Math.toRadians(from.longitudeDeg)
            val lat2 = asin(sin(lat1) * cos(d) + cos(lat1) * sin(d) * cos(b))
            val lon2 = lon1 + atan2(sin(b) * sin(d) * cos(lat1), cos(d) - sin(lat1) * sin(lat2))
            return WGS84Point(longitudeDeg = Math.toDegrees(lon2), latitudeDeg = Math.toDegrees(lat2))
        }

        /** Drops loops that are nearly the same ride. */
        internal fun distinct(loops: List<RoutePlan>): List<RoutePlan> {
            val kept = ArrayList<RoutePlan>()
            for (loop in loops) {
                if (kept.none { abs(it.totalDistanceM - loop.totalDistanceM) < 0.02 * loop.totalDistanceM }) kept += loop
            }
            return kept
        }

        private const val ROAD_FACTOR = 1.35
    }
}
