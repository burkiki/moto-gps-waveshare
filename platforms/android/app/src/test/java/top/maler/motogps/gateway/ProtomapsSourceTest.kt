package top.maler.motogps.gateway

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import top.maler.motogps.map.MapTileDocument
import top.maler.motogps.map.MapTileId
import top.maler.motogps.map.VectorTileDecoder

/**
 * The reference tile (Amsterdam, Dam square) and its expected JSON come from
 * the backend's transformVectorTile, so both paths produce the same map.
 */
class ProtomapsSourceTest {
    private val tile = MapTileId(15, 16829, 10768)

    private fun resource(name: String): ByteArray =
        GZIPInputStream(javaClass.classLoader!!.getResourceAsStream("protomaps/$name")!!).use { it.readBytes() }

    @Test
    fun tileIdsMatchThePmtilesReference() {
        assertEquals(0L, ProtomapsSource.zxyToTileId(0, 0, 0))
        assertEquals(76L, ProtomapsSource.zxyToTileId(3, 5, 2))
        assertEquals(1_270_694_982L, ProtomapsSource.zxyToTileId(15, 16829, 10768))
    }

    @Test
    fun picksTheNewestCompletedV4Build() {
        val manifest = gatewayJson.parseToJsonElement(
            """[{"key":"20261208.pmtiles","size":10,"uploaded":"2026-12-08T05:00:00Z","version":"4.15.2"},
               {"key":"20261209.pmtiles","size":10,"uploaded":"2026-12-09T05:00:00Z","version":"4.15.2"},
               {"key":"20261210.pmtiles","size":0,"uploaded":"2026-12-10T05:00:00Z","version":"4.15.2"},
               {"key":"20261211.pmtiles","size":10,"uploaded":"2026-12-11T05:00:00Z","version":"5.0.0"},
               {"key":"../evil.pmtiles","size":10,"uploaded":"2026-12-12T05:00:00Z","version":"4.1.0"}]""",
        ) as JsonArray
        val build = ProtomapsSource.selectLatestBuild(manifest)
        assertEquals("https://build.protomaps.com/20261209.pmtiles", build.url)
        assertEquals("20261209", build.revision)
    }

    @Test
    fun decoderMatchesTheBackendTransform() {
        val actual = gatewayJson.parseToJsonElement(
            VectorTileDecoder.toTileDocument(resource("amsterdam-15-16829-10768.mvt.gz"), tile, "20261209", "2026-01-01T00:00:00.000Z")
                .toString(Charsets.UTF_8),
        ).jsonObject
        val expected = gatewayJson.parseToJsonElement(resource("amsterdam-15-16829-10768.json.gz").toString(Charsets.UTF_8)).jsonObject
        assertEquals(109, actual["roads"]!!.jsonArray.size)
        assertEquals(1_874, actual["buildings"]!!.jsonArray.size)
        assertEquals(expected["tile"], actual["tile"])
        assertEquals(expected["source"]!!.jsonObject.keys, actual["source"]!!.jsonObject.keys)
        for (layer in listOf("roads", "buildings")) {
            val e = expected[layer]!!.jsonArray
            val a = actual[layer]!!.jsonArray
            assertEquals(e.size, a.size)
            for (i in e.indices) {
                val ef = e[i].jsonObject
                val af = a[i].jsonObject
                assertEquals("$layer[$i] class", ef["class"], af["class"])
                assertEquals("$layer[$i] name", ef["name"], af["name"])
                val ep = ef["points_e6"]!!.jsonArray
                val ap = af["points_e6"]!!.jsonArray
                assertEquals("$layer[$i] point count", ep.size, ap.size)
                for (j in ep.indices) for (k in 0..1) {
                    val diff = ep[j].jsonArray[k].jsonPrimitive.int - ap[j].jsonArray[k].jsonPrimitive.int
                    assertTrue("$layer[$i][$j] differs by $diff", kotlin.math.abs(diff) <= 1)
                }
            }
        }
        // And the app's own validator accepts it.
        MapTileDocument.decode(
            VectorTileDecoder.toTileDocument(resource("amsterdam-15-16829-10768.mvt.gz"), tile, "20261209", "2026-01-01T00:00:00Z"),
            tile,
        )
    }

    @Test
    fun emptyTileIsAValidDocument() {
        val bytes = VectorTileDecoder.toTileDocument(null, tile, "20261209", "2026-01-01T00:00:00Z")
        val document = gatewayJson.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        assertEquals(0, document["roads"]!!.jsonArray.size)
        MapTileDocument.decode(bytes, tile)
    }

    /** Builds a one-tile PMTiles v3 archive and serves it with HTTP range requests. */
    @Test
    fun readsATileThroughRangeRequests() = runBlocking {
        val mvt = resource("amsterdam-15-16829-10768.mvt.gz")
        val tileData = gzip(mvt)
        val root = gzip(directory(ProtomapsSource.zxyToTileId(15, tile.x, tile.y), tileData.size))
        val header = ByteBuffer.allocate(127).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("PMTiles".toByteArray()); put(3)
            putLong(127); putLong(root.size.toLong())               // root directory
            putLong(0); putLong(0)                                   // metadata
            putLong(0); putLong(0)                                   // leaf directories
            putLong(127L + root.size); putLong(tileData.size.toLong()) // tile data
            putLong(1); putLong(1); putLong(1)
            put(1); put(2); put(2); put(1); put(0); put(15)
        }.array()
        val archive = header + root + tileData
        val requests = mutableListOf<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request.path!!
                return when (request.path) {
                    "/builds.json" -> MockResponse().setBody(
                        """[{"key":"20261209.pmtiles","size":${archive.size},"uploaded":"2026-12-09T05:00:00Z","version":"4.15.2"}]""",
                    )
                    else -> {
                        val (start, end) = Regex("""bytes=(\d+)-(\d+)""").matchEntire(request.getHeader("Range")!!)!!
                            .destructured.let { (a, b) -> a.toInt() to minOf(b.toInt(), archive.size - 1) }
                        MockResponse().setResponseCode(206)
                            .setHeader("Content-Range", "bytes $start-$end/${archive.size}")
                            .setHeader("ETag", "\"v1\"")
                            .setBody(Buffer().write(archive.copyOfRange(start, end + 1)))
                    }
                }
            }
        }
        server.start()
        try {
            val source = ProtomapsSource(manifestUrl = server.url("/builds.json").toString(), buildBaseUrl = server.url("/").toString())
            val bytes = source.tileDocument(15, tile.x, tile.y)
            val document = MapTileDocument.decode(bytes, tile)
            assertEquals(109, document.roads.size)
            // Neighbouring tile is absent from the archive: valid but empty.
            val empty = MapTileDocument.decode(source.tileDocument(15, tile.x + 1, tile.y), MapTileId(15, tile.x + 1, tile.y))
            assertEquals(0, empty.roads.size)
            assertEquals(1, requests.count { it == "/builds.json" })
        } finally {
            server.shutdown()
        }
    }

    private fun gzip(bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

    private fun directory(tileId: Long, length: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun varint(value: Long) {
            var v = value
            while (v >= 0x80) { out.write(((v and 0x7f) or 0x80).toInt()); v = v ushr 7 }
            out.write(v.toInt())
        }
        varint(1); varint(tileId); varint(1); varint(length.toLong()); varint(1) // offset 0 stored as 1
        return out.toByteArray()
    }
}
