package top.maler.motogps.nav

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.maler.motogps.core.NavCoreSnapshot
import top.maler.motogps.gateway.DirectOsmClient
import top.maler.motogps.gateway.Gpx
import top.maler.motogps.model.ManeuverType
import top.maler.motogps.model.RouteAvoidance
import top.maler.motogps.model.RouteEnvelope
import top.maler.motogps.model.RouteManeuver
import top.maler.motogps.model.RoutePlan
import top.maler.motogps.model.RouteRequest
import top.maler.motogps.model.WGS84Point

/**
 * A ride with one stop (a petrol station) before the destination. Until the
 * rider reaches the stop every route is "to the stop, then on"; after that,
 * [next] (normal routing, or a GPX ride) takes over. NavCore only knows the
 * final destination, so the stop never ends navigation.
 */
class StopoverRouteProvider(
    private val client: DirectOsmClient,
    val stop: WGS84Point,
    val stopName: String,
    private val next: NavigationRouteProviding,
    private val arrivalNote: String,
    private val avoidance: () -> RouteAvoidance = { RouteAvoidance() },
) : NavigationRouteProviding {
    private val lock = Mutex()
    @Volatile var reached = false
        private set
    private var current: RoutePlan? = null
    private var stopOffsetM = 0.0

    override suspend fun route(request: RouteRequest): RouteEnvelope {
        if (reached) return next.route(request)
        val existing = current
        if (!request.isReroute && existing != null && request.previousRouteId == existing.routeId) {
            return RouteEnvelope(requestId = request.requestId, route = existing) // traffic refresh
        }
        return RouteEnvelope(requestId = request.requestId, route = plan(request))
    }

    suspend fun plan(request: RouteRequest): RoutePlan = lock.withLock {
        val toStop = client.routeBetween(request.origin, stop, avoidance())
        // On from the stop the way the ride would go: a GPX ride rejoins its track.
        val onward = next.route(request.copy(origin = stop, isReroute = true, previousRouteId = null)).route
        val plan = withStop(toStop, onward, arrivalNote)
        stopOffsetM = toStop.totalDistanceM
        current = plan
        plan
    }

    /** Marks the stop as reached from NavCore's progress or the rider's position. */
    fun observe(snapshot: NavCoreSnapshot) {
        if (reached) return
        val plan = current ?: return
        val onPlan = snapshot.routeId == plan.routeId && snapshot.routeProgressM >= stopOffsetM - REACHED_M
        val near = snapshot.hasUsableFix && Gpx.distanceM(
            WGS84Point(longitudeDeg = snapshot.positionLongitudeDeg, latitudeDeg = snapshot.positionLatitudeDeg), stop,
        ) <= REACHED_M
        if (onPlan || near) reached = true
    }

    companion object {
        private const val REACHED_M = 80.0

        /** [toStop] with its arrival turned into a stop prompt, then [onward]. */
        internal fun withStop(toStop: RoutePlan, onward: RoutePlan, note: String): RoutePlan {
            val stitched = DirectOsmClient.stitch(listOf(toStop, onward), toStop.generatedAtMs)
            val at = toStop.totalDistanceM
            val maneuvers = ArrayList<RouteManeuver>()
            var inserted = false
            for (m in stitched.maneuvers) {
                if (!inserted && m.routeOffsetM >= at) {
                    maneuvers += stopManeuver(at, note); inserted = true
                }
                maneuvers += m
            }
            if (!inserted) maneuvers += stopManeuver(at, note)
            return stitched.copy(
                traffic = toStop.traffic + onward.traffic.map { it.copy(startOffsetM = it.startOffsetM + at, endOffsetM = it.endOffsetM + at) },
                maneuvers = maneuvers.mapIndexed { i, m -> m.copy(id = (i + 1).toLong()) },
            )
        }

        private fun stopManeuver(offsetM: Double, note: String) = RouteManeuver(
            id = 0, type = ManeuverType.CONTINUE, routeOffsetM = offsetM, roadName = "",
            instruction = note, verbalAlert = note, verbalPre = note,
        )
    }
}
