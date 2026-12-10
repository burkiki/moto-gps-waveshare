package top.maler.motogps.gateway

import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import top.maler.motogps.model.RoutePlan
import top.maler.motogps.model.WGS84Point

/** Temperature and wind the rider meets along the route, at the time they get there. */
data class WeatherOutlook(
    val minimumC: Double,
    val maximumC: Double,
    /** Strongest gust, km/h. */
    val maximumGustKph: Double,
    /** Strongest gust blowing across the road, km/h: what pushes a motorcycle sideways. */
    val maximumCrossGustKph: Double,
    val crossGustAtM: Double?,
) {
    /** Roads may freeze: below 3 °C. */
    val slipperyRisk: Boolean get() = minimumC <= SLIPPERY_C
    val strongCrossWind: Boolean get() = maximumCrossGustKph >= STRONG_CROSS_GUST_KPH
    val hasWarning: Boolean get() = slipperyRisk || strongCrossWind

    companion object {
        const val SLIPPERY_C = 3.0
        const val STRONG_CROSS_GUST_KPH = 50.0
    }
}

/**
 * Open-Meteo hourly forecast (Europe-wide, no key) at up to 10 points along
 * the route, all in one request, each read at the hour the rider gets there.
 */
class RouteWeather(
    private val baseUrl: String = DEFAULT_URL,
    private val http: OkHttpClient = GatewayClient.sharedHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun alongRoute(plan: RoutePlan, progressM: Double = 0.0, remainingDurationS: Long? = null): WeatherOutlook? {
        val samples = samples(plan, progressM, remainingDurationS)
        if (samples.isEmpty()) return null
        val url = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("latitude", samples.joinToString(",") { "%.4f".format(Locale.ROOT, it.point.latitudeDeg) })
            .addQueryParameter("longitude", samples.joinToString(",") { "%.4f".format(Locale.ROOT, it.point.longitudeDeg) })
            .addQueryParameter("hourly", "temperature_2m,wind_gusts_10m,wind_direction_10m")
            .addQueryParameter("forecast_days", "3")
            .addQueryParameter("timeformat", "unixtime")
            .addQueryParameter("wind_speed_unit", "kmh")
            .build()
        val call = Request.Builder().url(url).header("User-Agent", "Glimpse-Android").get().build()
        val response = http.newBuilder().callTimeout(TIMEOUT_S, TimeUnit.SECONDS).build().newCall(call).await()
        val payload = response.use {
            if (it.code !in 200..299) throw GatewayException.HttpStatus(it.code)
            withContext(Dispatchers.IO) { gatewayJson.parseToJsonElement(it.body?.string().orEmpty()) }
        }
        return outlook(samples, payload, clock())
    }

    data class Sample(val point: WGS84Point, val offsetM: Double, val etaS: Long, val bearingDeg: Double)

    companion object {
        const val DEFAULT_URL = "https://api.open-meteo.com/v1/forecast"
        private const val TIMEOUT_S = 12L
        private const val MAXIMUM_SAMPLES = 10
        private const val MINIMUM_SPACING_M = 10_000.0

        fun samples(plan: RoutePlan, progressM: Double, remainingDurationS: Long?): List<Sample> {
            if (plan.polyline.size < 2 || plan.totalDistanceM <= 0) return emptyList()
            val points = plan.polyline.map { WGS84Point(longitudeDeg = it.longitudeDeg, latitudeDeg = it.latitudeDeg) }
            val raw = DirectOsmClient.cumulativeDistances(points)
            val scale = if (raw.last() > 0) plan.totalDistanceM / raw.last() else 1.0
            val remainingM = (plan.totalDistanceM - progressM).coerceAtLeast(0.0)
            val remainingS = (remainingDurationS ?: (plan.totalDurationS * remainingM / plan.totalDistanceM).toLong()).coerceAtLeast(1)
            val spacing = maxOf(MINIMUM_SPACING_M, remainingM / (MAXIMUM_SAMPLES - 1))
            val samples = ArrayList<Sample>()
            var along = 0.0
            var index = 0
            while (true) {
                val target = progressM + along
                while (index < raw.size - 2 && raw[index + 1] * scale < target) index++
                samples += Sample(points[index], target, (remainingS * along / maxOf(remainingM, 1.0)).toLong(), bearing(points[index], points[index + 1]))
                if (along >= remainingM) break
                along = minOf(remainingM, along + spacing)
            }
            return samples
        }

        /** Open-Meteo answers one object for one point and an array for several. */
        fun outlook(samples: List<Sample>, payload: JsonElement, nowMs: Long): WeatherOutlook? {
            val locations = (payload as? JsonArray)?.toList() ?: listOf(payload)
            var minC = Double.MAX_VALUE
            var maxC = -Double.MAX_VALUE
            var maxGust = 0.0
            var maxCross = 0.0
            var crossAt: Double? = null
            samples.zip(locations).forEach { (sample, location) ->
                val hourly = (location as? JsonObject)?.get("hourly") as? JsonObject ?: return@forEach
                val times = hourly.numbers("time")
                if (times.isEmpty()) return@forEach
                val at = nowMs / 1_000 + sample.etaS
                val i = times.indices.minByOrNull { abs(times[it] - at) } ?: return@forEach
                if (abs(times[i] - at) > 2 * 3_600) return@forEach
                hourly.numbers("temperature_2m").getOrNull(i)?.let { minC = minOf(minC, it); maxC = maxOf(maxC, it) }
                val gust = hourly.numbers("wind_gusts_10m").getOrNull(i) ?: return@forEach
                maxGust = maxOf(maxGust, gust)
                val from = hourly.numbers("wind_direction_10m").getOrNull(i) ?: return@forEach
                val cross = gust * abs(sin(Math.toRadians(from - sample.bearingDeg)))
                if (cross > maxCross) { maxCross = cross; crossAt = sample.offsetM }
            }
            if (minC == Double.MAX_VALUE) return null
            return WeatherOutlook(minC, maxC, maxGust, maxCross, crossAt)
        }

        private fun JsonObject.numbers(name: String): List<Double> =
            (this[name] as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.content?.toDoubleOrNull() ?: Double.NaN }

        private fun bearing(a: WGS84Point, b: WGS84Point): Double {
            val lat1 = Math.toRadians(a.latitudeDeg)
            val lat2 = Math.toRadians(b.latitudeDeg)
            val dLon = Math.toRadians(b.longitudeDeg - a.longitudeDeg)
            val y = sin(dLon) * cos(lat2)
            val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
            return (Math.toDegrees(atan2(y, x)) + 360) % 360
        }
    }
}
