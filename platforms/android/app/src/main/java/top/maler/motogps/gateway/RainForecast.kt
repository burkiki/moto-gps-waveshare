package top.maler.motogps.gateway

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.pow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import top.maler.motogps.model.RoutePlan
import top.maler.motogps.model.WGS84Point

/** Rain expected along a route within the next two hours. */
data class RainOutlook(
    /** Heaviest rain the rider meets, in mm/h; 0 when dry. */
    val maximumMmPerHour: Double,
    /** Minutes from now until the first rain on the way, or null when dry. */
    val firstRainInMinutes: Int?,
    /** Distance along the route of that first rain, in metres. */
    val firstRainAtM: Double?,
    /** How far ahead the radar forecast reaches along this route. */
    val checkedUpToM: Double,
) {
    val isDry: Boolean get() = firstRainInMinutes == null
    val level: RainLevel get() = RainLevel.of(maximumMmPerHour)
}

enum class RainLevel {
    NONE, LIGHT, MODERATE, HEAVY;

    companion object {
        fun of(mmPerHour: Double) = when {
            mmPerHour < MIN_RAIN_MM_H -> NONE
            mmPerHour < 2.5 -> LIGHT
            mmPerHour < 10.0 -> MODERATE
            else -> HEAVY
        }

        const val MIN_RAIN_MM_H = 0.1
    }
}

/**
 * Buienradar's two-hour radar nowcast (5-minute steps) for the Netherlands and
 * Belgium. Points along the route are checked at the time the rider gets
 * there. No key; outside the radar area nothing is reported.
 */
class RainForecast(
    private val baseUrl: String = DEFAULT_URL,
    private val http: OkHttpClient = GatewayClient.sharedHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Null when no point of the route lies in the radar area. */
    suspend fun alongRoute(plan: RoutePlan, progressM: Double = 0.0, remainingDurationS: Long? = null): RainOutlook? = coroutineScope {
        val samples = samples(plan, progressM, remainingDurationS)
        if (samples.isEmpty()) return@coroutineScope null
        val now = clock()
        val results = samples.map { sample ->
            async {
                try {
                    val rows = parse(fetch(sample.point), now)
                    sample to intensityAt(rows, now + sample.etaS * 1_000)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
            }
        }.mapNotNull { it.await() }
        if (results.isEmpty()) return@coroutineScope null
        val wet = results.filter { (_, mm) -> mm != null && mm >= RainLevel.MIN_RAIN_MM_H }
        val first = wet.minByOrNull { it.first.offsetM }
        RainOutlook(
            maximumMmPerHour = results.maxOf { it.second ?: 0.0 },
            firstRainInMinutes = first?.let { (it.first.etaS / 60).toInt() },
            firstRainAtM = first?.first?.offsetM,
            checkedUpToM = results.maxOf { it.first.offsetM },
        )
    }

    private suspend fun fetch(point: WGS84Point): String {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("lat", "%.3f".format(java.util.Locale.ROOT, point.latitudeDeg))
            .addQueryParameter("lon", "%.3f".format(java.util.Locale.ROOT, point.longitudeDeg))
            .build()
        val call = Request.Builder().url(url).header("User-Agent", "Glimpse-Android").get().build()
        val response = http.newBuilder().callTimeout(TIMEOUT_S, TimeUnit.SECONDS).build().newCall(call).await()
        return response.use {
            if (it.code !in 200..299) throw GatewayException.HttpStatus(it.code)
            withContext(Dispatchers.IO) { it.body?.string().orEmpty().take(8_192) }
        }
    }

    data class Sample(val point: WGS84Point, val offsetM: Double, val etaS: Long)

    data class Row(val epochMs: Long, val mmPerHour: Double)

    companion object {
        const val DEFAULT_URL = "https://gpsgadget.buienradar.nl/data/raintext"
        private const val TIMEOUT_S = 10L
        private const val HORIZON_S = 115 * 60L
        private const val MAXIMUM_SAMPLES = 12
        private const val MINIMUM_SPACING_M = 8_000.0
        private val AMSTERDAM: ZoneId = ZoneId.of("Europe/Amsterdam")

        /** Roughly the Dutch/Belgian radar composite. */
        fun inRadarArea(p: WGS84Point) = p.latitudeDeg in 49.4..54.6 && p.longitudeDeg in 2.0..7.9

        /** Points from the rider onwards that are reached within the forecast's two hours. */
        fun samples(plan: RoutePlan, progressM: Double, remainingDurationS: Long?): List<Sample> {
            if (plan.polyline.size < 2 || plan.totalDistanceM <= 0) return emptyList()
            val points = plan.polyline.map { WGS84Point(longitudeDeg = it.longitudeDeg, latitudeDeg = it.latitudeDeg) }
            val raw = DirectOsmClient.cumulativeDistances(points)
            val scale = if (raw.last() > 0) plan.totalDistanceM / raw.last() else 1.0
            val remainingM = (plan.totalDistanceM - progressM).coerceAtLeast(0.0)
            val remainingS = (remainingDurationS ?: (plan.totalDurationS * remainingM / plan.totalDistanceM).toLong()).coerceAtLeast(1)
            val metresPerSecond = remainingM / remainingS
            val reachM = minOf(remainingM, metresPerSecond * HORIZON_S)
            val spacing = maxOf(MINIMUM_SPACING_M, reachM / (MAXIMUM_SAMPLES - 1))
            val samples = ArrayList<Sample>()
            var along = 0.0
            var index = 0
            while (along <= reachM + 1) {
                val target = progressM + along
                while (index < raw.size - 1 && raw[index + 1] * scale < target) index++
                val point = points[index]
                if (inRadarArea(point)) {
                    samples += Sample(point, target, if (metresPerSecond > 0) (along / metresPerSecond).toLong() else 0)
                }
                if (along >= reachM) break
                along = minOf(reachM, along + spacing)
            }
            return samples
        }

        /** "intensity|HH:MM" lines; intensity 0–255 maps to mm/h as 10^((v − 109) / 32). */
        fun parse(text: String, nowMs: Long): List<Row> {
            val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), AMSTERDAM)
            val rows = ArrayList<Row>()
            var previous: ZonedDateTime? = null
            for (line in text.lineSequence()) {
                val parts = line.trim().split('|')
                if (parts.size != 2) continue
                val value = parts[0].trim().replace(',', '.').toDoubleOrNull() ?: continue
                val time = runCatching { LocalTime.parse(parts[1].trim()) }.getOrNull() ?: continue
                var at = now.with(time).withSecond(0).withNano(0)
                if (previous == null) {
                    if (at.isAfter(now.plusHours(12))) at = at.minusDays(1)
                    if (at.isBefore(now.minusHours(12))) at = at.plusDays(1)
                } else {
                    while (!at.isAfter(previous)) at = at.plusDays(1)
                    if (at.isAfter(previous.plusHours(1))) at = at.minusDays(1).takeIf { it.isAfter(previous) } ?: at
                }
                previous = at
                val mm = if (value <= 0) 0.0 else 10.0.pow((value - 109) / 32)
                rows += Row(at.toInstant().toEpochMilli(), mm)
            }
            return rows
        }

        /** The 5-minute slot nearest [atMs], or null when the forecast does not reach it. */
        fun intensityAt(rows: List<Row>, atMs: Long): Double? {
            val nearest = rows.minByOrNull { abs(it.epochMs - atMs) } ?: return null
            return if (abs(nearest.epochMs - atMs) <= 10 * 60_000) nearest.mmPerHour else null
        }
    }
}
