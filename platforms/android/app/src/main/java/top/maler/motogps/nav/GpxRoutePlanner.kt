package top.maler.motogps.nav

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.maler.motogps.R
import top.maler.motogps.core.str
import top.maler.motogps.gateway.DirectOsmClient
import top.maler.motogps.gateway.Gpx
import top.maler.motogps.gateway.GpxTrack
import top.maler.motogps.model.ManeuverType
import top.maler.motogps.model.RouteEnvelope
import top.maler.motogps.model.RouteAvoidance
import top.maler.motogps.model.RouteManeuver
import top.maler.motogps.model.RoutePlan
import top.maler.motogps.model.RouteRequest
import top.maler.motogps.model.WGS84Point

/**
 * Navigates a GPX ride. The whole ride is matched to the road network once;
 * every route handed to NavCore is then "ride to the track, then follow the
 * rest of it". A reroute rejoins the track a little ahead of where the rider
 * left it, instead of heading straight for the finish.
 */
class GpxRoutePlanner(
    private val client: DirectOsmClient,
    val track: GpxTrack,
    private val avoidance: () -> RouteAvoidance = { RouteAvoidance() },
    /** A ride already on the road network (a round trip): skips map matching. */
    basePlan: RoutePlan? = null,
) : NavigationRouteProviding {
    private val lock = Mutex()
    private var trackPlan: RoutePlan? = basePlan
    private var cumulativeM = basePlan?.let(::scaledCumulative) ?: DoubleArray(0)
    private var joinIndex = 0
    private var current: RoutePlan? = null

    /** The ride from [origin]: to the start, or onto the track if already on it. */
    suspend fun plan(origin: WGS84Point, reroute: Boolean = false): RoutePlan = lock.withLock {
        val base = trackPlan ?: client.followTrack(track).also { plan ->
            trackPlan = plan
            cumulativeM = scaledCumulative(plan)
        }
        val join = chooseJoin(base, origin, reroute)
        joinIndex = join
        val rest = slice(base, join, cumulativeM)
        val joinPoint = base.polyline[join].let { WGS84Point(longitudeDeg = it.longitudeDeg, latitudeDeg = it.latitudeDeg) }
        val plan = if (Gpx.distanceM(origin, joinPoint) <= ON_TRACK_M) rest else {
            val connector = client.routeBetween(origin, joinPoint, avoidance())
            joined(connector, rest)
        }
        current = plan
        plan
    }

    override suspend fun route(request: RouteRequest): RouteEnvelope {
        // NavCore's periodic traffic refresh asks for the same route again.
        val existing = current
        if (!request.isReroute && existing != null && request.previousRouteId == existing.routeId) {
            return RouteEnvelope(requestId = request.requestId, route = existing)
        }
        return RouteEnvelope(requestId = request.requestId, route = plan(request.origin, reroute = request.isReroute))
    }

    private fun chooseJoin(base: RoutePlan, origin: WGS84Point, reroute: Boolean): Int {
        val from = if (reroute) joinIndex else 0
        var best = from
        var bestM = Double.MAX_VALUE
        val distances = DoubleArray(base.polyline.size) { Double.MAX_VALUE }
        for (i in from until base.polyline.size) {
            val p = base.polyline[i]
            distances[i] = Gpx.distanceM(origin, WGS84Point(longitudeDeg = p.longitudeDeg, latitudeDeg = p.latitudeDeg))
            if (distances[i] < bestM) { bestM = distances[i]; best = i }
        }
        // A loop passes the same place twice: take the earliest pass that is about as close.
        val earliest = (from..best).firstOrNull { distances[it] <= bestM + LOOP_TOLERANCE_M } ?: best
        if (!reroute) return if (distances[earliest] <= START_ON_TRACK_M) earliest else 0
        // Rejoin a little further on, so the rider is not sent back to where they left.
        val target = cumulativeM[earliest] + REJOIN_AHEAD_M
        return (earliest until base.polyline.size).firstOrNull { cumulativeM[it] >= target }
            ?: (base.polyline.size - 2).coerceAtLeast(0)
    }

    companion object {
        private const val ON_TRACK_M = 40.0
        private const val START_ON_TRACK_M = 500.0
        private const val LOOP_TOLERANCE_M = 300.0
        private const val REJOIN_AHEAD_M = 250.0

        internal fun scaledCumulative(plan: RoutePlan): DoubleArray {
            val points = plan.polyline.map { WGS84Point(longitudeDeg = it.longitudeDeg, latitudeDeg = it.latitudeDeg) }
            val raw = DirectOsmClient.cumulativeDistances(points)
            val scale = if (raw.last() > 0) plan.totalDistanceM / raw.last() else 1.0
            return DoubleArray(raw.size) { raw[it] * scale }
        }

        /** The part of [plan] from polyline index [from] on, with offsets from there. */
        internal fun slice(plan: RoutePlan, from: Int, cumulativeM: DoubleArray): RoutePlan {
            if (from <= 0) return plan
            val start = cumulativeM[from]
            val remaining = (plan.totalDistanceM - start).coerceAtLeast(1.0)
            val maneuvers = plan.maneuvers.filter { it.routeOffsetM > start }
                .mapIndexed { i, m -> m.copy(id = (i + 1).toLong(), routeOffsetM = m.routeOffsetM - start) }
            return plan.copy(
                routeId = plan.routeId + "-$from",
                totalDistanceM = remaining,
                totalDurationS = (plan.totalDurationS * remaining / plan.totalDistanceM).toInt().coerceAtLeast(1),
                polyline = plan.polyline.subList(from, plan.polyline.size).toList(),
                maneuvers = maneuvers,
            )
        }

        /** [connector] to the track, a "join the route" prompt, then the track. */
        internal fun joined(connector: RoutePlan, rest: RoutePlan): RoutePlan {
            val note = str(R.string.gpx_join_route)
            val stitched = DirectOsmClient.stitch(listOf(connector, rest), connector.generatedAtMs)
            val joinAt = connector.totalDistanceM
            val maneuvers = ArrayList<RouteManeuver>()
            var inserted = false
            for (m in stitched.maneuvers) {
                if (!inserted && m.routeOffsetM >= joinAt) {
                    maneuvers += joinManeuver(joinAt, note)
                    inserted = true
                }
                maneuvers += m
            }
            if (!inserted) maneuvers += joinManeuver(joinAt, note)
            return stitched.copy(maneuvers = maneuvers.mapIndexed { i, m -> m.copy(id = (i + 1).toLong()) })
        }

        private fun joinManeuver(offsetM: Double, note: String) = RouteManeuver(
            id = 0,
            type = ManeuverType.CONTINUE,
            routeOffsetM = offsetM,
            roadName = "",
            instruction = note,
            verbalAlert = note,
            verbalPre = note,
        )
    }
}
