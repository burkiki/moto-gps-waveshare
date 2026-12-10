package top.maler.motogps.gateway

import top.maler.motogps.R
import top.maler.motogps.core.str
import java.net.URI
import java.net.URISyntaxException

class GatewayAddressException(message: String) : IllegalArgumentException(message)

/** Minimal persistence seam so address rules can be tested without Android. */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}

/**
 * The rider's own gateway root. Mirrors GatewayConfiguration in the shared
 * Swift package: HTTPS only, no credentials/query/fragment, and a base URL
 * rather than a concrete /healthz or /v1/... endpoint.
 */
object GatewayConfiguration {
    const val PREFERENCES_KEY = "MotoGPS.GatewayBaseURL.v1"

    /**
     * Saved in place of a URL when the phone routes with OpenStreetMap services
     * directly (Europe and elsewhere), without a gateway server. The default.
     */
    const val BUILTIN_OSM = "builtin:osm"

    private val INVALID_ADDRESS: String get() = str(R.string.gw_invalid_address)
    private val ENDPOINT_INSTEAD_OF_BASE: String get() = str(R.string.gw_endpoint_not_base)

    fun normalizedUrl(input: String): String {
        val value = input.trim()
        if (value.equals(BUILTIN_OSM, ignoreCase = true)) return BUILTIN_OSM
        if (value.isEmpty() || value.any { it.isWhitespace() }) throw GatewayAddressException(INVALID_ADDRESS)
        val uri = try {
            URI(value)
        } catch (_: URISyntaxException) {
            throw GatewayAddressException(INVALID_ADDRESS)
        }
        val host = uri.host?.lowercase()
        val port = uri.port
        val path = uri.path ?: ""
        val valid = uri.scheme.equals("https", ignoreCase = true) &&
            !host.isNullOrEmpty() &&
            host != "example.invalid" && !host.endsWith(".invalid") &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            (port == -1 || port in 1..65_535) &&
            path.split('/').none { it == "." || it == ".." }
        if (!valid) throw GatewayAddressException(INVALID_ADDRESS)

        val components = path.split('/').filter { it.isNotEmpty() }
        if (components.lastOrNull() == "healthz" || components.contains("v1")) {
            throw GatewayAddressException(ENDPOINT_INSTEAD_OF_BASE)
        }
        val rawPath = (uri.rawPath ?: "").let { if (it.endsWith("/")) it else "$it/" }
        val authority = if (port == -1) host else "$host:$port"
        return "https://$authority$rawPath"
    }

    fun isValid(input: String?): Boolean = input != null && runCatching { normalizedUrl(input) }.isSuccess

    /** Saved address first, then a valid build default; never a placeholder. */
    fun resolvedUrl(store: KeyValueStore, bundledAddress: String?): String? {
        store.getString(PREFERENCES_KEY)?.let { saved ->
            runCatching { normalizedUrl(saved) }.getOrNull()?.let { return it }
        }
        return bundledAddress?.takeIf { it.isNotBlank() }?.let { runCatching { normalizedUrl(it) }.getOrNull() }
            ?: BUILTIN_OSM
    }

    fun save(address: String, store: KeyValueStore): String {
        val url = normalizedUrl(address)
        store.putString(PREFERENCES_KEY, url)
        return url
    }

    /** Joins a relative endpoint to a normalized base that always ends in '/'. */
    fun endpoint(baseUrl: String, relativePath: String): String =
        baseUrl.trimEnd('/') + "/" + relativePath.trimStart('/')
}
