package top.maler.motogps.map

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.exp
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import top.maler.motogps.model.ChinaCoordinateTransform
import top.maler.motogps.model.WGS84Point

/**
 * Turns one Protomaps (OpenStreetMap) Mapbox Vector Tile into the same road /
 * building JSON the gateway serves from /v1/map/tiles. Mirrors
 * transformVectorTile in backend/src/map-tiles.js so the round display sees
 * identical data with or without a gateway.
 */
object VectorTileDecoder {
    private const val MAXIMUM_TILE_BYTES = 8 * 1_024 * 1_024
    private val MOTOR_ROADS = setOf(
        "motorway", "motorway_link", "trunk", "trunk_link", "primary", "primary_link",
        "secondary", "secondary_link", "tertiary", "tertiary_link", "residential",
        "living_street", "service", "unclassified", "road", "track",
    )

    class InvalidTile(message: String) : Exception(message)

    private class Feature(val type: Int, val tags: IntArray, val geometry: IntArray)
    private class Layer(val name: String, val extent: Int, val keys: List<String>, val values: List<Any?>, val features: List<Feature>)

    // ------------------------------------------------------------- protobuf

    private class Pbf(val buffer: ByteArray, var position: Int = 0, val end: Int = buffer.size) {
        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                if (position >= end || shift > 63) throw InvalidTile("truncated varint")
                val byte = buffer[position++].toInt() and 0xff
                result = result or ((byte and 0x7f).toLong() shl shift)
                if (byte < 0x80) return result
                shift += 7
            }
        }

        fun bytes(): Pbf {
            val length = varint()
            if (length < 0 || position + length > end) throw InvalidTile("truncated field")
            val sub = Pbf(buffer, position, position + length.toInt())
            position += length.toInt()
            return sub
        }

        fun string(): String { val b = bytes(); return String(buffer, b.position, b.end - b.position, Charsets.UTF_8) }

        fun fixed64(): Long {
            if (position + 8 > end) throw InvalidTile("truncated fixed64")
            var v = 0L
            for (i in 0 until 8) v = v or ((buffer[position + i].toLong() and 0xff) shl (8 * i))
            position += 8
            return v
        }

        fun fixed32(): Int {
            if (position + 4 > end) throw InvalidTile("truncated fixed32")
            var v = 0
            for (i in 0 until 4) v = v or ((buffer[position + i].toInt() and 0xff) shl (8 * i))
            position += 4
            return v
        }

        fun packedUInt32(): IntArray {
            val b = bytes()
            val out = ArrayList<Int>()
            while (b.position < b.end) out += b.varint().toInt()
            return out.toIntArray()
        }

        fun skip(wireType: Int) {
            when (wireType) {
                0 -> varint()
                1 -> { if (position + 8 > end) throw InvalidTile("truncated"); position += 8 }
                2 -> bytes()
                5 -> { if (position + 4 > end) throw InvalidTile("truncated"); position += 4 }
                else -> throw InvalidTile("unsupported wire type $wireType")
            }
        }

        inline fun fields(block: (field: Int, wireType: Int) -> Unit) {
            while (position < end) {
                val key = varint()
                block((key ushr 3).toInt(), (key and 7).toInt())
            }
        }
    }

    private fun parseValue(p: Pbf): Any? {
        var value: Any? = null
        p.fields { field, wire ->
            when (field) {
                1 -> value = p.string()
                2 -> value = java.lang.Float.intBitsToFloat(p.fixed32()).toDouble()
                3 -> value = java.lang.Double.longBitsToDouble(p.fixed64())
                4, 5 -> value = p.varint()
                6 -> { val v = p.varint(); value = (v ushr 1) xor -(v and 1) }
                7 -> value = p.varint() != 0L
                else -> p.skip(wire)
            }
        }
        return value
    }

    private fun parseLayer(p: Pbf): Layer {
        var name = ""
        var extent = 4096
        val keys = ArrayList<String>()
        val values = ArrayList<Any?>()
        val features = ArrayList<Feature>()
        p.fields { field, wire ->
            when (field) {
                1 -> name = p.string()
                2 -> {
                    val f = p.bytes()
                    var type = 0
                    var tags = IntArray(0)
                    var geometry = IntArray(0)
                    f.fields { ff, fw ->
                        when (ff) {
                            2 -> tags = f.packedUInt32()
                            3 -> type = f.varint().toInt()
                            4 -> geometry = f.packedUInt32()
                            else -> f.skip(fw)
                        }
                    }
                    features += Feature(type, tags, geometry)
                    if (features.size > 50_000) throw InvalidTile("too many source features")
                }
                3 -> keys += p.string()
                4 -> values += parseValue(p.bytes())
                5 -> extent = p.varint().toInt()
                else -> p.skip(wire)
            }
        }
        if (extent <= 0) throw InvalidTile("invalid extent")
        return Layer(name, extent, keys, values, features)
    }

    private fun property(layer: Layer, feature: Feature, key: String): Any? {
        var i = 0
        while (i + 1 < feature.tags.size) {
            if (layer.keys.getOrNull(feature.tags[i]) == key) return layer.values.getOrNull(feature.tags[i + 1])
            i += 2
        }
        return null
    }

    /** Geometry as rings / lines of tile-space points (MoveTo starts a new one). */
    private fun geometry(feature: Feature): List<List<LongArray>> {
        val lines = ArrayList<List<LongArray>>()
        var current: ArrayList<LongArray>? = null
        var x = 0L
        var y = 0L
        var i = 0
        val g = feature.geometry
        while (i < g.size) {
            val command = g[i] and 7
            val count = g[i] ushr 3
            i++
            when (command) {
                1, 2 -> repeat(count) {
                    if (i + 1 >= g.size) throw InvalidTile("truncated geometry")
                    val dx = g[i].toLong() and 0xffffffffL
                    val dy = g[i + 1].toLong() and 0xffffffffL
                    i += 2
                    x += (dx ushr 1) xor -(dx and 1)
                    y += (dy ushr 1) xor -(dy and 1)
                    if (command == 1) {
                        current?.let { if (it.isNotEmpty()) lines += it }
                        current = ArrayList()
                    }
                    current?.add(longArrayOf(x, y))
                }
                7 -> current?.let { if (it.isNotEmpty()) it.add(it[0].copyOf()) }
                else -> throw InvalidTile("unknown geometry command")
            }
        }
        current?.let { if (it.isNotEmpty()) lines += it }
        return lines
    }

    private fun signedArea(ring: List<LongArray>): Double {
        var sum = 0.0
        var j = ring.size - 1
        for (i in ring.indices) {
            val p1 = ring[i]; val p2 = ring[j]
            sum += (p2[0] - p1[0]).toDouble() * (p1[1] + p2[1]).toDouble()
            j = i
        }
        return sum
    }

    /** Outer rings only, grouped the way @mapbox/vector-tile's classifyRings does. */
    private fun outerRings(rings: List<List<LongArray>>): List<List<LongArray>> {
        if (rings.size <= 1) return rings
        val outers = ArrayList<List<LongArray>>()
        var ccw: Boolean? = null
        for (ring in rings) {
            val area = signedArea(ring)
            if (area == 0.0) continue
            if (ccw == null) ccw = area < 0
            if (ccw == (area < 0)) outers += ring
        }
        return outers
    }

    // ------------------------------------------------------------- transform

    private fun roadClass(detail: String): String = when {
        detail.startsWith("motorway") -> "motorway"
        detail.startsWith("primary") || detail.startsWith("trunk") -> "primary"
        detail.startsWith("secondary") || detail.startsWith("tertiary") -> "secondary"
        detail == "residential" || detail == "living_street" -> "residential"
        detail == "service" -> "service"
        else -> "other"
    }

    fun tileBoundsWgs84(z: Int, x: Int, y: Int): List<Double> {
        val n = (1 shl z).toDouble()
        fun latitude(row: Int) = atan(kotlin.math.sinh(PI * (1 - 2 * row / n))) * 180 / PI
        return listOf(x / n * 360 - 180, latitude(y + 1), (x + 1) / n * 360 - 180, latitude(y))
    }

    /**
     * Builds the tile document JSON. [data] is the decompressed MVT, or null
     * for an empty tile (open sea, unmapped land).
     */
    fun toTileDocument(data: ByteArray?, tile: MapTileId, revision: String, retrievedAt: String): ByteArray {
        val roads = ArrayList<JsonElement>()
        val buildings = ArrayList<JsonElement>()
        if (data != null) {
            if (data.size > MAXIMUM_TILE_BYTES) throw InvalidTile("map tile exceeds decode limit")
            val layers = ArrayList<Layer>()
            val root = Pbf(data)
            root.fields { field, wire -> if (field == 3) layers += parseLayer(root.bytes()) else root.skip(wire) }
            var pointCount = 0
            for (layer in layers) {
                if (layer.name != "roads" && layer.name != "buildings") continue
                val size = layer.extent.toDouble() * (1L shl tile.z)
                val x0 = layer.extent.toDouble() * tile.x
                val y0 = layer.extent.toDouble() * tile.y
                fun points(raw: List<LongArray>, polygon: Boolean): JsonArray {
                    val out = ArrayList<IntArray>()
                    for (p in raw) {
                        if (++pointCount > 120_000) throw InvalidTile("map tile has too many vertices")
                        // Same projection as @mapbox/vector-tile's toGeoJSON.
                        val longitude = (p[0] + x0) * 360 / size - 180
                        val y2 = 180 - (p[1] + y0) * 360 / size
                        val latitude = 360 / PI * atan(exp(y2 * PI / 180)) - 90
                        if (!longitude.isFinite() || !latitude.isFinite() || kotlin.math.abs(longitude) > 180 || kotlin.math.abs(latitude) > 90) continue
                        val converted = ChinaCoordinateTransform.wgs84ToGcj02(WGS84Point(longitudeDeg = longitude, latitudeDeg = latitude))
                        val value = intArrayOf(
                            (converted.latitudeDeg * 1e6).roundToLong().toInt(),
                            (converted.longitudeDeg * 1e6).roundToLong().toInt(),
                        )
                        val previous = out.lastOrNull()
                        if (previous == null || !previous.contentEquals(value)) out += value
                    }
                    if (polygon && out.size > 1 && out.first().contentEquals(out.last())) out.removeAt(out.size - 1)
                    if (out.size > 2_048) throw InvalidTile("map feature has too many vertices")
                    return buildJsonArray { out.forEach { addJsonArray { add(JsonPrimitive(it[0])); add(JsonPrimitive(it[1])) } } }
                }
                for (feature in layer.features) {
                    if (layer.name == "roads") {
                        val detail = property(layer, feature, "kind_detail") as? String ?: continue
                        if (feature.type != 2 || detail !in MOTOR_ROADS) continue
                        for (line in geometry(feature)) {
                            val vertices = points(line, polygon = false)
                            if (vertices.size >= 2) roads += buildJsonObject {
                                put("class", roadClass(detail)); put("points_e6", vertices)
                            }
                        }
                    } else {
                        if (feature.type != 3 || property(layer, feature, "kind") != "building") continue
                        val name = (property(layer, feature, "name") as? String)?.trim()?.take(120)?.takeIf { it.isNotEmpty() }
                        for (ring in outerRings(geometry(feature))) {
                            val vertices = points(ring, polygon = true)
                            if (vertices.map { it.toString() }.toSet().size < 3) continue
                            buildings += buildJsonObject {
                                put("class", "generic"); put("points_e6", vertices)
                                if (name != null) put("name", name)
                            }
                        }
                    }
                }
            }
            if (roads.size + buildings.size > 12_000) throw InvalidTile("map tile has too many features")
        }
        val document = buildJsonObject {
            put("schema_version", 1)
            put("coordinate_system", "GCJ-02")
            putJsonObject("tile") { put("z", tile.z); put("x", tile.x); put("y", tile.y) }
            put("roads", JsonArray(roads))
            put("buildings", JsonArray(buildings))
            putJsonObject("source") {
                put("provider", "protomaps-openstreetmap")
                put("licence", "ODbL-1.0")
                put("attribution_url", "https://www.openstreetmap.org/copyright")
                put("retrieved_at", retrievedAt)
                put("source_revision", revision)
                putJsonArray("bbox_wgs84") { tileBoundsWgs84(tile.z, tile.x, tile.y).forEach { add(JsonPrimitive(it)) } }
            }
        }
        val bytes = document.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAXIMUM_TILE_BYTES) throw InvalidTile("map tile JSON exceeds the size limit")
        return bytes
    }
}
