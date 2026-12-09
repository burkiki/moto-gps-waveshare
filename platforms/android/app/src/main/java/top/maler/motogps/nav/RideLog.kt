package top.maler.motogps.nav

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.Serializable
import top.maler.motogps.gateway.Gpx
import top.maler.motogps.gateway.gatewayJson
import top.maler.motogps.model.WGS84Point

/** One recorded ride. Points are [lat, lon, epoch s] triples, at least 20 m apart. */
@Serializable
data class Ride(
    val id: String,
    val name: String,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val distanceM: Double,
    val movingS: Long,
    val maxSpeedKph: Double,
    val points: List<List<Double>>,
) {
    val averageMovingKph: Double get() = if (movingS > 0) distanceM / movingS * 3.6 else 0.0

    fun toGpx(): String = buildString {
        val time = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<gpx version=\"1.1\" creator=\"Glimpse\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        append("  <trk><name>").append(Gpx.escape(name)).append("</name><trkseg>\n")
        for (p in points) {
            append("    <trkpt lat=\"%.6f\" lon=\"%.6f\"><time>".format(Locale.ROOT, p[0], p[1]))
            append(time.format(Date((p[2] * 1000).toLong()))).append("</time></trkpt>\n")
        }
        append("  </trkseg></trk>\n</gpx>\n")
    }
}

/**
 * Turns position fixes into a ride: distance only from believable steps
 * (no GPS jumps), moving time only while faster than walking pace.
 */
class RideRecorder(private val nowMs: () -> Long = System::currentTimeMillis) {
    private val points = ArrayList<List<Double>>()
    private var last: WGS84Point? = null
    private var lastAtMs = 0L
    private var startedAtMs = 0L
    var distanceM = 0.0
        private set
    private var movingMs = 0L
    private var maxKph = 0.0

    val isEmpty: Boolean get() = points.size < 2 || distanceM < MINIMUM_RIDE_M

    /** Adds a fix; returns the metres ridden since the previous one (0 when ignored). */
    fun add(point: WGS84Point, speedMps: Double, accuracyM: Double, atMs: Long = nowMs()): Double {
        if (!point.isValid || accuracyM > MAXIMUM_ACCURACY_M) return 0.0
        if (startedAtMs == 0L) startedAtMs = atMs
        val previous = last
        if (previous == null) {
            keep(point, atMs)
            return 0.0
        }
        val step = Gpx.distanceM(previous, point)
        val seconds = (atMs - lastAtMs) / 1000.0
        if (seconds <= 0) return 0.0
        if (step < MINIMUM_STEP_M) {
            // Count time in traffic as moving only if the wheels turn.
            if (speedMps * 3.6 >= MOVING_KPH) movingMs += atMs - lastAtMs
            lastAtMs = atMs
            return 0.0
        }
        val stepKph = step / seconds * 3.6
        if (stepKph > MAXIMUM_PLAUSIBLE_KPH) {
            lastAtMs = atMs
            return 0.0
        }
        distanceM += step
        if (stepKph >= MOVING_KPH) movingMs += atMs - lastAtMs
        maxKph = maxOf(maxKph, minOf(speedMps * 3.6, MAXIMUM_PLAUSIBLE_KPH))
        keep(point, atMs)
        return step
    }

    private fun keep(point: WGS84Point, atMs: Long) {
        points += listOf(point.latitudeDeg, point.longitudeDeg, atMs / 1000.0)
        last = point
        lastAtMs = atMs
    }

    fun finish(name: String, endedAtMs: Long = nowMs()): Ride = Ride(
        id = startedAtMs.toString(),
        name = name,
        startedAtMs = startedAtMs,
        endedAtMs = endedAtMs,
        distanceM = distanceM,
        movingS = movingMs / 1000,
        maxSpeedKph = maxKph,
        points = points.toList(),
    )

    companion object {
        const val MINIMUM_STEP_M = 20.0
        const val MAXIMUM_ACCURACY_M = 50.0
        const val MOVING_KPH = 5.0
        const val MAXIMUM_PLAUSIBLE_KPH = 300.0
        const val MINIMUM_RIDE_M = 300.0
    }
}

/** Rides stored as one JSON file each in the app's private storage. */
class RideStore(private val directory: File) {
    fun save(ride: Ride) {
        directory.mkdirs()
        File(directory, "${ride.id}.json").writeText(gatewayJson.encodeToString(Ride.serializer(), ride))
    }

    fun list(): List<Ride> = directory.listFiles { f -> f.extension == "json" }.orEmpty()
        .mapNotNull { runCatching { gatewayJson.decodeFromString(Ride.serializer(), it.readText()) }.getOrNull() }
        .sortedByDescending { it.startedAtMs }

    fun delete(id: String) {
        File(directory, "$id.json").delete()
    }
}

/**
 * Kilometres ridden since the tank was last filled, against the rider's own
 * range. Persisted by the caller.
 */
data class FuelRange(val tankRangeKm: Int, val sinceFillM: Double) {
    val enabled: Boolean get() = tankRangeKm > 0
    val remainingKm: Double get() = (tankRangeKm - sinceFillM / 1000).coerceAtLeast(0.0)
    val isLow: Boolean get() = enabled && remainingKm <= LOW_KM

    companion object {
        const val LOW_KM = 50.0
    }
}
