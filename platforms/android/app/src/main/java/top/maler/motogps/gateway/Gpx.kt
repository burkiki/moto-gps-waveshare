package top.maler.motogps.gateway

import java.io.ByteArrayInputStream
import java.io.InputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import top.maler.motogps.model.ChinaCoordinateTransform
import top.maler.motogps.model.RoutePlan
import top.maler.motogps.model.WGS84Point

/**
 * A ride loaded from a GPX file. [dense] tracks (recorded or drawn along the
 * roads) are map-matched as they are; sparse route points are routed between.
 */
data class GpxTrack(val name: String, val points: List<WGS84Point>, val dense: Boolean)

class GpxException(message: String) : Exception(message)

object Gpx {
    private const val MAXIMUM_BYTES = 20 * 1_024 * 1_024
    private const val DENSE_SPACING_M = 500.0

    /** Tracks first (trk/trkpt), then routes (rte/rtept), then plain waypoints. */
    fun parse(input: InputStream, fallbackName: String): GpxTrack {
        val bytes = input.readNBytesCompat(MAXIMUM_BYTES + 1)
        if (bytes.size > MAXIMUM_BYTES) throw GpxException("GPX file is too large")
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            // No DTDs or external entities: a GPX file never needs them.
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val document = try {
            factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
        } catch (error: Exception) {
            throw GpxException("not a GPX file")
        }
        fun points(tag: String): List<WGS84Point> {
            val nodes = document.getElementsByTagNameNS("*", tag)
            return (0 until nodes.length).mapNotNull { index ->
                val element = nodes.item(index) as? Element ?: return@mapNotNull null
                val point = WGS84Point(
                    longitudeDeg = element.getAttribute("lon").toDoubleOrNull() ?: return@mapNotNull null,
                    latitudeDeg = element.getAttribute("lat").toDoubleOrNull() ?: return@mapNotNull null,
                )
                point.takeIf { it.isValid }
            }
        }
        val track = points("trkpt")
        val route = points("rtept")
        val waypoints = points("wpt")
        val (chosen, recorded) = when {
            track.size >= 2 -> track to true
            route.size >= 2 -> route to false
            waypoints.size >= 2 -> waypoints to false
            else -> throw GpxException("GPX file has no route")
        }
        val name = sequenceOf("trk", "rte", "metadata")
            .mapNotNull { parent ->
                val parents = document.getElementsByTagNameNS("*", parent)
                (0 until parents.length).asSequence().mapNotNull { i ->
                    (parents.item(i) as? Element)?.childElements()?.firstOrNull { it.localName == "name" }?.textContent?.trim()
                }.firstOrNull { it.isNotEmpty() }
            }
            .firstOrNull() ?: fallbackName
        val points = chosen.filterIndexed { i, p -> i == 0 || p != chosen[i - 1] }
        val dense = recorded || medianSpacingM(points) <= DENSE_SPACING_M
        return GpxTrack(name.take(96), points, dense)
    }

    /** The route as a GPX 1.1 track, in WGS-84 as GPX requires. */
    fun write(plan: RoutePlan, name: String): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<gpx version=\"1.1\" creator=\"Glimpse\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        append("  <metadata><name>").append(escape(name)).append("</name></metadata>\n")
        append("  <trk><name>").append(escape(name)).append("</name><trkseg>\n")
        for (point in plan.polyline) {
            val wgs = if (plan.coordinateSystem == "GCJ-02") ChinaCoordinateTransform.gcj02ToWgs84(point)
            else WGS84Point(longitudeDeg = point.longitudeDeg, latitudeDeg = point.latitudeDeg)
            append("    <trkpt lat=\"").append("%.6f".format(java.util.Locale.ROOT, wgs.latitudeDeg))
                .append("\" lon=\"").append("%.6f".format(java.util.Locale.ROOT, wgs.longitudeDeg)).append("\"/>\n")
        }
        append("  </trkseg></trk>\n</gpx>\n")
    }

    /** Recorded tracks hold a point every second; map matching needs far fewer. */
    fun thinned(points: List<WGS84Point>, minimumSpacingM: Double = 25.0): List<WGS84Point> {
        if (points.size <= 2) return points
        val kept = arrayListOf(points.first())
        for (i in 1 until points.size - 1) {
            if (distanceM(kept.last(), points[i]) >= minimumSpacingM) kept += points[i]
        }
        kept += points.last()
        return kept
    }

    private fun medianSpacingM(points: List<WGS84Point>): Double {
        if (points.size < 2) return Double.MAX_VALUE
        val gaps = points.zipWithNext { a, b -> distanceM(a, b) }.sorted()
        return gaps[gaps.size / 2]
    }

    fun distanceM(a: WGS84Point, b: WGS84Point): Double {
        val dLat = Math.toRadians(b.latitudeDeg - a.latitudeDeg)
        val dLon = Math.toRadians(b.longitudeDeg - a.longitudeDeg)
        val h = Math.sin(dLat / 2).let { it * it } +
            Math.cos(Math.toRadians(a.latitudeDeg)) * Math.cos(Math.toRadians(b.latitudeDeg)) * Math.sin(dLon / 2).let { it * it }
        return 6_371_000 * 2 * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h))
    }

    internal fun escape(text: String) =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun Element.childElements(): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

    private fun InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1_024)
        while (out.size() < limit) {
            val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
