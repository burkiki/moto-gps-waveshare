package top.maler.motogps.gateway

import top.maler.motogps.model.SpeedLimitSpan

/**
 * How a route splits over road types, by posted speed limit (from
 * OpenStreetMap). Fractions of the route length; together they make 1.
 */
data class RoadMix(
    val slow: Double,
    val medium: Double,
    val fast: Double,
    val unknown: Double,
    /** Share of the route per posted limit (km/h), slowest first. */
    val byLimit: List<Pair<Int, Double>> = emptyList(),
) {
    companion object {
        /** ≤ 50 km/h: towns, villages, quiet country lanes. */
        const val SLOW_MAX_KPH = 50
        /** ≥ 90 km/h: motorways and fast dual carriageways (NL: 100–130). */
        const val FAST_MIN_KPH = 90

        fun of(spans: List<SpeedLimitSpan>, totalDistanceM: Double): RoadMix? {
            if (totalDistanceM <= 0) return null
            var slow = 0.0
            var medium = 0.0
            var fast = 0.0
            val perLimit = HashMap<Int, Double>()
            for (span in spans) {
                val length = (minOf(span.endOffsetM, totalDistanceM) - maxOf(span.startOffsetM, 0.0)).coerceAtLeast(0.0)
                perLimit[span.kph] = (perLimit[span.kph] ?: 0.0) + length
                when {
                    span.kph <= SLOW_MAX_KPH -> slow += length
                    span.kph >= FAST_MIN_KPH -> fast += length
                    else -> medium += length
                }
            }
            val known = slow + medium + fast
            if (known <= 0) return null
            // Overlaps or rounding must not push the total past 100 %.
            val scale = if (known > totalDistanceM) totalDistanceM / known else 1.0
            return RoadMix(
                slow * scale / totalDistanceM,
                medium * scale / totalDistanceM,
                fast * scale / totalDistanceM,
                ((totalDistanceM - known * scale) / totalDistanceM).coerceAtLeast(0.0),
                perLimit.entries.sortedBy { it.key }.map { it.key to it.value * scale / totalDistanceM },
            )
        }
    }
}
