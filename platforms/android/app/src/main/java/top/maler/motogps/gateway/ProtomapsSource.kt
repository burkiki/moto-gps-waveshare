package top.maler.motogps.gateway

import java.io.ByteArrayInputStream
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import top.maler.motogps.map.MapTileId
import top.maler.motogps.map.VectorTileDecoder

/**
 * Reads z15 OpenStreetMap vector tiles straight from the public Protomaps
 * daily world build (one PMTiles v3 archive on build.protomaps.com) with HTTP
 * range requests, then converts them to the gateway's tile JSON. Lets the
 * built-in mode draw the round display's road map and download offline
 * packs without a gateway. Mirrors createMapTileProvider in
 * backend/src/map-tiles.js; the app's MapTileCache does the caching.
 */
class ProtomapsSource(
    private val http: OkHttpClient = GatewayClient.sharedHttpClient,
    private val manifestUrl: String = MANIFEST_URL,
    private val buildBaseUrl: String = BUILD_BASE_URL,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    class Build(val url: String, val revision: String)

    internal class Header(
        val rootOffset: Long, val rootLength: Long,
        val leafOffset: Long, val tileDataOffset: Long,
        val internalCompression: Int, val tileCompression: Int,
        val tileType: Int, val minZoom: Int, val maxZoom: Int,
    )

    internal class Entry(val tileId: Long, val offset: Long, val length: Int, val runLength: Long)

    private class Archive(val build: Build, val header: Header, val root: List<Entry>, val etag: String?)

    private class SourceChanged : IOException("map source changed")
    private class SourceGone : IOException("map source not found")

    private val stateLock = Mutex()
    private val rangeSlots = Semaphore(4)
    private var archive: Archive? = null
    private var lastManifestAttemptMs = 0L
    private var manifestFailed = false
    private val leafCache = object : LinkedHashMap<Long, List<Entry>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, List<Entry>>?) = size > 64
    }

    suspend fun tileDocument(z: Int, x: Int, y: Int): ByteArray {
        if (z != 15 || x !in 0 until (1 shl z) || y !in 0 until (1 shl z)) {
            throw GatewayException.Rejected("INVALID_REQUEST", "map tiles require z=15")
        }
        val first = currentArchive(replacing = null)
        return try {
            retrieve(first, z, x, y)
        } catch (_: SourceGone) {
            // Old daily builds are deleted: pick the newest one and try once more.
            retrieve(currentArchive(replacing = first), z, x, y)
        } catch (_: SourceChanged) {
            retrieve(currentArchive(replacing = first), z, x, y)
        }
    }

    /** URL of the newest Protomaps build, for MapLibre's pmtiles:// source on the route screen. */
    suspend fun currentBuildUrl(): String = currentArchive(replacing = null).build.url

    private suspend fun retrieve(current: Archive, z: Int, x: Int, y: Int): ByteArray {
        val data = findTile(current, zxyToTileId(z, x, y))
        val retrievedAt = Instant.ofEpochMilli(clock()).toString()
        return withContext(Dispatchers.Default) {
            try {
                VectorTileDecoder.toTileDocument(data, MapTileId(z, x, y), current.build.revision, retrievedAt)
            } catch (_: VectorTileDecoder.InvalidTile) {
                throw GatewayException.InvalidResponse()
            }
        }
    }

    // ------------------------------------------------------------ archive

    /** [replacing] is an archive that just failed; another tile may already have replaced it. */
    private suspend fun currentArchive(replacing: Archive?): Archive = stateLock.withLock {
        val now = clock()
        val existing = archive
        if (replacing != null && existing !== replacing && existing != null) return@withLock existing
        val forceRefresh = replacing != null
        val sinceAttempt = now - lastManifestAttemptMs
        if (existing != null && !forceRefresh && sinceAttempt < (if (manifestFailed) RETRY_MS else DAY_MS)) {
            return@withLock existing
        }
        // During a manifest outage, ask at most once a minute rather than once per tile.
        if (manifestFailed && sinceAttempt < RETRY_MS) {
            return@withLock existing ?: throw GatewayException.HttpStatus(503)
        }
        lastManifestAttemptMs = now
        val build = try {
            selectLatestBuild(fetchManifest(), buildBaseUrl).also { manifestFailed = false }
        } catch (error: Exception) {
            manifestFailed = true
            if (existing != null) return@withLock existing
            throw error as? IOException ?: GatewayException.InvalidResponse()
        }
        if (existing != null && existing.build.url == build.url && !forceRefresh) return@withLock existing
        openArchive(build).also { archive = it; leafCache.clear() }
    }

    private suspend fun fetchManifest(): JsonArray {
        val request = Request.Builder().url(manifestUrl).header("Accept", "application/json").get().build()
        val response = http.newBuilder().callTimeout(TIMEOUT_S, TimeUnit.SECONDS).followRedirects(false).build()
            .newCall(request).await()
        return response.use {
            if (!it.isSuccessful) throw GatewayException.HttpStatus(it.code)
            val text = withContext(Dispatchers.IO) {
                GatewayClient.readBounded(it, MANIFEST_BYTES)
            }.toString(Charsets.UTF_8)
            gatewayJson.parseToJsonElement(text) as? JsonArray ?: throw GatewayException.InvalidResponse()
        }
    }

    private suspend fun openArchive(build: Build): Archive {
        val (bytes, etag) = range(build.url, 0, INITIAL_BYTES, etag = null, allowShort = true)
        val header = parseHeader(bytes)
        if (header.tileType != 1 || header.minZoom > 15 || header.maxZoom < 15) throw GatewayException.InvalidResponse()
        val rootEnd = header.rootOffset + header.rootLength
        val rootBytes = if (rootEnd <= bytes.size) bytes.copyOfRange(header.rootOffset.toInt(), rootEnd.toInt())
        else range(build.url, header.rootOffset, header.rootLength.toInt(), etag, allowShort = false).first
        val root = parseDirectory(decompress(rootBytes, header.internalCompression))
        return Archive(build, header, root, etag)
    }

    private suspend fun findTile(current: Archive, tileId: Long): ByteArray? {
        var directory = current.root
        repeat(4) {
            val entry = findEntry(directory, tileId) ?: return null
            if (entry.runLength > 0) {
                val raw = range(current.build.url, current.header.tileDataOffset + entry.offset, entry.length, current.etag, false).first
                return decompress(raw, current.header.tileCompression)
            }
            val leafOffset = current.header.leafOffset + entry.offset
            directory = stateLock.withLock { leafCache[leafOffset] } ?: run {
                val raw = range(current.build.url, leafOffset, entry.length, current.etag, false).first
                parseDirectory(decompress(raw, current.header.internalCompression)).also { leaf ->
                    stateLock.withLock { if (archive === current) leafCache[leafOffset] = leaf }
                }
            }
        }
        throw GatewayException.InvalidResponse()
    }

    private suspend fun range(url: String, offset: Long, length: Int, etag: String?, allowShort: Boolean): Pair<ByteArray, String?> {
        if (offset < 0 || length <= 0 || length > MAXIMUM_RANGE_BYTES) throw GatewayException.InvalidResponse()
        return rangeSlots.withPermit {
            val request = Request.Builder().url(url)
                .header("Range", "bytes=$offset-${offset + length - 1}")
                .header("Accept-Encoding", "identity")
                .get().build()
            val response = http.newBuilder().callTimeout(TIMEOUT_S, TimeUnit.SECONDS).followRedirects(false).build()
                .newCall(request).await()
            response.use {
                if (it.code == 404) throw SourceGone()
                if (it.code != 206) throw GatewayException.HttpStatus(if (it.code in 200..299) 502 else it.code)
                val match = CONTENT_RANGE.matchEntire(it.header("Content-Range").orEmpty()) ?: throw GatewayException.InvalidResponse()
                val start = match.groupValues[1].toLong()
                val end = match.groupValues[2].toLong()
                val total = match.groupValues[3].toLong()
                val shortAtEnd = allowShort && end == total - 1
                if (start != offset || end < start || total <= end || (end != offset + length - 1 && !shortAtEnd)) {
                    throw GatewayException.InvalidResponse()
                }
                val actualEtag = it.header("ETag")
                if (etag != null && actualEtag != null && etag != actualEtag) throw SourceChanged()
                val body = withContext(Dispatchers.IO) { GatewayClient.readBounded(it, length) }
                if (body.size.toLong() != end - start + 1) throw GatewayException.InvalidResponse()
                body to actualEtag
            }
        }
    }

    companion object {
        const val MANIFEST_URL = "https://build-metadata.protomaps.dev/builds.json"
        const val BUILD_BASE_URL = "https://build.protomaps.com/"
        private const val DAY_MS = 86_400_000L
        private const val RETRY_MS = 60_000L
        private const val TIMEOUT_S = 20L
        private const val INITIAL_BYTES = 16_384
        private const val MANIFEST_BYTES = 2 * 1_024 * 1_024
        private const val MAXIMUM_RANGE_BYTES = 8 * 1_024 * 1_024
        private const val MAXIMUM_DECOMPRESSED_BYTES = 8 * 1_024 * 1_024
        private val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""")
        private val BUILD_KEY = Regex("""\d{8}\.pmtiles""")
        private val SCHEMA = Regex("""4\.\d+\.\d+""")

        /** One archive state shared by every DirectOsmClient (one is made per tile). */
        val shared: ProtomapsSource by lazy { ProtomapsSource() }

        /** Newest completed v4 build; never trusts a URL from the manifest itself. */
        internal fun selectLatestBuild(manifest: JsonArray, baseUrl: String = BUILD_BASE_URL): Build {
            val key = manifest.mapNotNull { element ->
                val item = element as? JsonObject ?: return@mapNotNull null
                fun text(name: String) = (item[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val key = text("key") ?: return@mapNotNull null
                val size = (item["size"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
                val uploaded = text("uploaded")?.let { runCatching { java.time.OffsetDateTime.parse(it) }.getOrNull() ?: runCatching { Instant.parse(it) }.getOrNull() }
                if (!BUILD_KEY.matches(key) || size <= 0 || uploaded == null || !SCHEMA.matches(text("version").orEmpty())) null else key
            }.maxOrNull() ?: throw GatewayException.InvalidResponse()
            return Build(baseUrl.trimEnd('/') + "/" + key, key.take(8))
        }

        /** PMTiles v3 tile ID: tiles of lower zooms first, then the Hilbert index. */
        internal fun zxyToTileId(z: Int, x: Int, y: Int): Long {
            require(z in 0..26 && x in 0 until (1 shl z) && y in 0 until (1 shl z))
            var accumulated = 0L
            for (level in 0 until z) accumulated += 1L shl (2 * level)
            val n = 1L shl z
            var tx = x.toLong()
            var ty = y.toLong()
            var d = 0L
            var s = n / 2
            while (s > 0) {
                val rx = if (tx and s > 0) 1L else 0L
                val ry = if (ty and s > 0) 1L else 0L
                d += s * s * ((3 * rx) xor ry)
                if (ry == 0L) {
                    if (rx == 1L) { tx = s - 1 - tx; ty = s - 1 - ty }
                    val t = tx; tx = ty; ty = t
                }
                s /= 2
            }
            return accumulated + d
        }

        internal fun parseHeader(bytes: ByteArray): Header {
            if (bytes.size < 127 || String(bytes, 0, 7, Charsets.US_ASCII) != "PMTiles" || bytes[7].toInt() != 3) {
                throw GatewayException.InvalidResponse()
            }
            fun u64(at: Int): Long {
                var v = 0L
                for (i in 7 downTo 0) v = (v shl 8) or (bytes[at + i].toLong() and 0xff)
                if (v < 0) throw GatewayException.InvalidResponse()
                return v
            }
            fun u8(at: Int) = bytes[at].toInt() and 0xff
            val rootLength = u64(16)
            if (rootLength <= 0 || rootLength > MAXIMUM_RANGE_BYTES) throw GatewayException.InvalidResponse()
            return Header(
                rootOffset = u64(8), rootLength = rootLength,
                leafOffset = u64(40), tileDataOffset = u64(56),
                internalCompression = u8(97), tileCompression = u8(98),
                tileType = u8(99), minZoom = u8(100), maxZoom = u8(101),
            )
        }

        internal fun parseDirectory(bytes: ByteArray): List<Entry> {
            var position = 0
            fun varint(): Long {
                var result = 0L
                var shift = 0
                while (true) {
                    if (position >= bytes.size || shift > 63) throw GatewayException.InvalidResponse()
                    val b = bytes[position++].toInt() and 0xff
                    result = result or ((b and 0x7f).toLong() shl shift)
                    if (b < 0x80) return result
                    shift += 7
                }
            }
            val count = varint()
            if (count < 0 || count > 1_000_000) throw GatewayException.InvalidResponse()
            val n = count.toInt()
            val ids = LongArray(n)
            var last = 0L
            for (i in 0 until n) { last += varint(); ids[i] = last }
            val runs = LongArray(n) { varint() }
            val lengths = IntArray(n) {
                val length = varint()
                if (length <= 0 || length > MAXIMUM_RANGE_BYTES) throw GatewayException.InvalidResponse()
                length.toInt()
            }
            val offsets = LongArray(n)
            for (i in 0 until n) {
                val value = varint()
                offsets[i] = if (value == 0L && i > 0) offsets[i - 1] + lengths[i - 1] else value - 1
                if (offsets[i] < 0) throw GatewayException.InvalidResponse()
            }
            return List(n) { Entry(ids[it], offsets[it], lengths[it], runs[it]) }
        }

        internal fun findEntry(entries: List<Entry>, tileId: Long): Entry? {
            var lo = 0
            var hi = entries.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = tileId.compareTo(entries[mid].tileId)
                when {
                    cmp > 0 -> lo = mid + 1
                    cmp < 0 -> hi = mid - 1
                    else -> return entries[mid]
                }
            }
            if (hi >= 0) {
                val entry = entries[hi]
                if (entry.runLength == 0L) return entry
                if (tileId - entry.tileId < entry.runLength) return entry
            }
            return null
        }

        internal fun decompress(bytes: ByteArray, compression: Int): ByteArray = when (compression) {
            1 -> bytes
            2 -> try {
                GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                    val out = java.io.ByteArrayOutputStream(bytes.size * 4)
                    val buffer = ByteArray(16_384)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        if (out.size() > MAXIMUM_DECOMPRESSED_BYTES) throw GatewayException.ResponseTooLarge()
                    }
                    out.toByteArray()
                }
            } catch (error: GatewayException) {
                throw error
            } catch (_: IOException) {
                throw GatewayException.InvalidResponse()
            }
            else -> throw GatewayException.InvalidResponse()
        }
    }
}
