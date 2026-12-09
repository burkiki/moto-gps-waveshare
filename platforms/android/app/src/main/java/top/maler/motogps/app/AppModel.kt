package top.maler.motogps.app

import androidx.annotation.StringRes
import top.maler.motogps.R
import top.maler.motogps.core.str
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.coroutines.withContext
import android.net.Uri
import android.provider.OpenableColumns
import top.maler.motogps.gateway.Gpx
import top.maler.motogps.gateway.RainForecast
import top.maler.motogps.gateway.FuelStop
import top.maler.motogps.nav.StopoverRouteProvider
import top.maler.motogps.nav.NavigationRouteProviding
import top.maler.motogps.model.RoutePlan
import top.maler.motogps.gateway.TomTomTraffic
import top.maler.motogps.gateway.TrafficKeys
import top.maler.motogps.gateway.RainLevel
import top.maler.motogps.gateway.RainOutlook
import top.maler.motogps.gateway.GpxException
import top.maler.motogps.gateway.GpxTrack
import top.maler.motogps.nav.GpxRoutePlanner
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import top.maler.motogps.BuildConfig
import top.maler.motogps.ble.BleCommandDisposition
import top.maler.motogps.ble.BleDeviceSnapshot
import top.maler.motogps.ble.Esp32BleCentral
import top.maler.motogps.core.BleGoldenCheck
import top.maler.motogps.core.NavCoreSnapshot
import top.maler.motogps.gateway.GatewayClient
import top.maler.motogps.gateway.GatewayConfiguration
import top.maler.motogps.gateway.KeyValueStore
import top.maler.motogps.gateway.gatewayJson
import top.maler.motogps.location.AndroidNavigationLocationSource
import top.maler.motogps.location.SearchLocationBiasSource
import top.maler.motogps.location.SearchLocationStatus
import top.maler.motogps.map.SurroundingMapStore
import top.maler.motogps.media.MediaSessionController
import top.maler.motogps.media.VoiceSpeaker
import top.maler.motogps.gateway.DirectOsmClient
import top.maler.motogps.nav.VoicePromptPlanner
import java.text.NumberFormat
import java.util.Locale
import top.maler.motogps.model.GCJ02Point
import top.maler.motogps.model.PlaceSearchResult
import top.maler.motogps.model.RouteAvoidance
import top.maler.motogps.model.RouteRequest
import top.maler.motogps.model.WGS84Point
import top.maler.motogps.nav.DemoNavigationLocationSource
import top.maler.motogps.nav.DemoNavigationRouteProvider
import top.maler.motogps.nav.DemoNavigationSession
import top.maler.motogps.nav.GatewayRouteProvider
import top.maler.motogps.nav.JinanDemoFixture
import top.maler.motogps.nav.PreviewSelectedRouteProvider
import top.maler.motogps.nav.RoutePreviewCandidate
import top.maler.motogps.nav.SharedNavigationRuntime
import top.maler.motogps.nav.formatDistance
import top.maler.motogps.nav.formatDuration
import top.maler.motogps.service.NavigationForegroundService

private class PreferencesStore(context: Context) : KeyValueStore {
    private val preferences = context.getSharedPreferences("moto_gps", Context.MODE_PRIVATE)
    override fun getString(key: String): String? = preferences.getString(key, null)
    override fun putString(key: String, value: String) {
        preferences.edit { putString(key, value) }
    }
    fun remove(key: String) = preferences.edit { remove(key) }
}

enum class RoundDisplayPage(val wireId: Int, @StringRes private val titleRes: Int) {
    SPEED(1, R.string.page_speed), COMPASS(2, R.string.page_compass), MUSIC(3, R.string.page_music), CAMERA(4, R.string.page_camera);

    val title: String get() = str(titleRes)

    data class Entry(val page: RoundDisplayPage, val visible: Boolean)

    companion object {
        fun read(stored: String?): List<Entry> {
            val saved = stored?.split(',')?.mapNotNull { token ->
                token.toIntOrNull()?.let { id ->
                    entries.firstOrNull { id == it.wireId || id == -it.wireId }?.let { Entry(it, id > 0) }
                }
            }.orEmpty()
            val ordered = saved.distinctBy { it.page }
            return ordered + entries.filter { page -> ordered.none { it.page == page } }.map { Entry(it, true) }
        }

        fun pack(pages: List<Entry>, legacy: Boolean = true): Int = pages.filter { it.visible && (!legacy || it.page != CAMERA) }.foldIndexed(0) { i, packed, entry ->
            packed or (entry.page.wireId shl ((if (legacy) 2 else 3) * i))
        }
    }
}

/**
 * Application-wide state: one destination → route → ride flow plus the round
 * screen link. It outlives activities so a ride continues with the screen off;
 * the foreground service only keeps the process alive. Port of AppModel.swift.
 * Main thread only.
 */
class AppModel(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val preferences = PreferencesStore(context)

    var navigation by mutableStateOf(NavCoreSnapshot())
        private set
    var device by mutableStateOf(BleDeviceSnapshot())
        private set
    var displayPages by mutableStateOf(RoundDisplayPage.read(preferences.getString("round_display_pages_v1")))
        private set
    val cameras = top.maler.motogps.camera.ActionCameras(context, scope)
    /** Motorways / tolls / ferries to avoid; used for previews and every reroute. */
    var routeAvoidance by mutableStateOf(RouteAvoidance.decode(preferences.getString("route-avoid-v1")))
        private set

    /** Avoid options only change built-in OpenStreetMap routes; gateways ignore them. */
    val supportsRouteAvoidance: Boolean get() = isBuiltinRouting

    /** Spoken turn prompts through the phone or a Bluetooth helmet intercom. */
    var voiceGuidance by mutableStateOf(preferences.getString(VOICE_KEY) != "off")
        private set

    fun changeVoiceGuidance(enabled: Boolean) {
        voiceGuidance = enabled
        preferences.putString(VOICE_KEY, if (enabled) "on" else "off")
        if (enabled && isNavigationActive) speaker() else releaseSpeaker()
    }

    private var voiceSpeaker: VoiceSpeaker? = null
    private val voicePlanner = VoicePromptPlanner(object : VoicePromptPlanner.Phrases {
        override fun inDistance(meters: Int, kilometers: Double?, text: String): String = when {
            kilometers == null -> str(R.string.voice_in_meters, meters, text)
            kilometers == 1.0 -> str(R.string.voice_in_one_km, text)
            else -> str(R.string.voice_in_km, NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }.format(kilometers), text)
        }
        override val rerouted: String get() = str(R.string.voice_rerouted)
    })

    private fun speaker(): VoiceSpeaker = voiceSpeaker ?: VoiceSpeaker(
        context,
        // Valhalla writes its spoken text in this language; the voice must match.
        if (isBuiltinRouting) Locale.forLanguageTag(DirectOsmClient.valhallaLanguage()) else Locale.getDefault(),
    ).also { voiceSpeaker = it }

    private fun releaseSpeaker() {
        voiceSpeaker?.shutdown()
        voiceSpeaker = null
    }

    fun changeRouteAvoidance(value: RouteAvoidance) {
        if (value == routeAvoidance) return
        routeAvoidance = value
        preferences.putString("route-avoid-v1", value.encode())
        if (!isNavigationActive && selectedPlace != null && (hasRoutePreview || isPlanningRoutePreview || routePreviewFailure != null)) {
            planRoutePreview()
        }
    }

    var brightness by mutableStateOf(preferences.getString("display-brightness")?.toIntOrNull()?.coerceIn(1,100) ?: 70)
        private set
    fun changeBrightness(value: Int) {
        brightness=value.coerceIn(1,100)
        preferences.putString("display-brightness",brightness.toString())
        syncSettings()
    }
    private fun syncSettings() {
        bluetooth.setDisplayPageOrder(RoundDisplayPage.pack(displayPages))
        bluetooth.setDisplaySettings(brightness,RoundDisplayPage.pack(displayPages,legacy=false))
    }
    var navigationFailure by mutableStateOf<String?>(null)
        private set
    var isNavigationActive by mutableStateOf(false)
        private set
    var isDemoActive by mutableStateOf(false)
        private set

    var destinationQuery by mutableStateOf("")
        private set
    var placeResults by mutableStateOf<List<PlaceSearchResult>>(emptyList())
        private set
    var selectedPlace by mutableStateOf<PlaceSearchResult?>(null)
        private set
    var recentPlaces by mutableStateOf<List<PlaceSearchResult>>(emptyList())
        private set
    var isSearchingPlaces by mutableStateOf(false)
        private set
    var placeSearchFailure by mutableStateOf<String?>(null)
        private set
    var searchLocationStatus by mutableStateOf(SearchLocationStatus.PREPARING)
        private set
    var routePreviewCandidates by mutableStateOf<List<RoutePreviewCandidate>>(emptyList())
        private set
    var selectedRoutePreviewId by mutableStateOf<String?>(null)
        private set
    var routePreviewOrigin by mutableStateOf<WGS84Point?>(null)
        private set
    var isPlanningRoutePreview by mutableStateOf(false)
        private set
    var routePreviewFailure by mutableStateOf<String?>(null)
        private set
    var gatewayBaseUrl by mutableStateOf<String?>(null)
        private set
    var isUpdatingGateway by mutableStateOf(false)
        private set
    var hasMediaAccess by mutableStateOf(false)
        private set

    private val demoFixture: JinanDemoFixture by lazy {
        JinanDemoFixture.parse(context.assets.open(JinanDemoFixture.ASSET_NAME).bufferedReader().use { it.readText() })
    }
    private val goldenFixture: String? by lazy {
        runCatching { context.assets.open(BleGoldenCheck.ASSET_NAME).bufferedReader().use { it.readText() } }.getOrNull()
    }

    val bluetooth = Esp32BleCentral(context, scope, goldenFixture = if (BuildConfig.DEBUG) ({ goldenFixture }) else null)
    private val liveLocation = AndroidNavigationLocationSource(context)
    private val searchLocation = SearchLocationBiasSource(context)
    private val media = MediaSessionController(context)
    private var gatewayClient: GatewayClient? = null
    val surroundingMap: SurroundingMapStore
    private var runtime: SharedNavigationRuntime? = null
    private var placeSearchJob: Job? = null
    private var routePreviewJob: Job? = null
    private var routePreviewRequestId = 1L
    private var routePreviewGeneration = 0L
    private var started = false

    init {
        gatewayBaseUrl = GatewayConfiguration.resolvedUrl(preferences, BuildConfig.BUNDLED_GATEWAY_BASE_URL)
        gatewayClient = gatewayBaseUrl?.let(GatewayClient::create)
        surroundingMap = SurroundingMapStore(context, scope, gatewayBaseUrl)
        recentPlaces = loadRecentPlaces()
        syncSettings()
        cameras.onUpdate = bluetooth::sendCamera
        media.onArtworkChange = bluetooth::sendArtwork

        surroundingMap.onScene = { scene -> bluetooth.sendMapScene(scene.toBleInput()) }
        bluetooth.onSnapshotChange = { snapshot ->
            val justConnected = !device.isReady && snapshot.isReady
            device = snapshot
            if (justConnected) cameras.onRoundDisplayReady()
        }
        bluetooth.onDeviceCommand = { command ->
            when (command.kind) {
                0 -> runtime?.let { if (it.selectDisplayPage(command.page)) BleCommandDisposition.ACCEPTED else BleCommandDisposition.UNSUPPORTED }
                    ?: BleCommandDisposition.INVALID_STATE
                20,21 -> {
                    val focus = if(command.kind == 20) top.maler.motogps.map.OfflineMapPointE6(command.browseLatE6,command.browseLonE6) else null
                    if(surroundingMap.setBrowseFocus(focus)) BleCommandDisposition.ACCEPTED else BleCommandDisposition.INVALID_STATE
                }
                22,23 -> if (cameras.record(command.kind==22, command.cameraToken)) BleCommandDisposition.ACCEPTED else BleCommandDisposition.INVALID_STATE
                in 16..19 -> media.handleDeviceCommand(command.kind)
                else -> BleCommandDisposition.UNSUPPORTED
            }
        }
        media.onStateChange = { state -> bluetooth.sendMediaState(state) }
        searchLocation.onLocationChange = { point ->
            val query = destinationQuery.trim()
            if (point != null && selectedPlace == null && query.length >= 2) {
                // A fresh fix may arrive after a nationwide request started;
                // replace it with a location-biased search.
                schedulePlaceSearch(query, delayMs = 0)
            }
            if (point != null && selectedPlace != null && isPlanningRoutePreview && routePreviewJob == null) {
                beginRoutePreviewRequestIfPossible()
            }
        }
        searchLocation.onStatusChange = { status ->
            searchLocationStatus = status
            if (isPlanningRoutePreview && routePreviewJob == null && searchLocation.latestPoint == null) {
                if (status == SearchLocationStatus.PERMISSION_DENIED) {
                    failRoutePreview(str(R.string.err_location_required_plan))
                } else if (status == SearchLocationStatus.UNAVAILABLE) {
                    failRoutePreview(str(R.string.err_location_unavailable_retry))
                }
            }
        }
    }

    /** Begins location, media and round-screen work once the UI is first shown. */
    fun start() {
        if (started) return
        started = true
        searchLocation.prepare()
        media.start()
        cameras.restore()
        hasMediaAccess = media.hasAccess
        bluetooth.connect()
    }

    /** Re-evaluates permissions after the user returns from a dialog or system settings. */
    fun onPermissionsChanged() {
        if (!started) return
        if (searchLocationStatus != SearchLocationStatus.AVAILABLE) searchLocation.prepare()
        media.refreshSessions()
        hasMediaAccess = media.hasAccess
        when (device.connection) {
            BleDeviceSnapshot.Connection.PermissionRequired,
            BleDeviceSnapshot.Connection.BluetoothUnavailable,
            -> bluetooth.connect()
            else -> Unit
        }
    }

    // ------------------------------------------------------------- derived state

    val isGatewayConfigured: Boolean get() = GatewayConfiguration.isValid(gatewayBaseUrl)

    /** Routing straight from OpenStreetMap services on the phone, with no gateway server. */
    val isBuiltinRouting: Boolean get() = gatewayBaseUrl == GatewayConfiguration.BUILTIN_OSM
    val deviceReady: Boolean get() = device.isReady

    /** Navigation can start before BLE is ready; the link resynchronizes on reconnect. */
    val canStartNavigation: Boolean
        get() = selectedPlace != null && selectedRoutePreview != null && !isPlanningRoutePreview

    val selectedRoutePreview: RoutePreviewCandidate?
        get() = routePreviewCandidates.firstOrNull { it.id == selectedRoutePreviewId }

    val mapDownloadRoute: List<GCJ02Point>
        get() = if (isNavigationActive) runtime?.activeRoutePolyline.orEmpty() else selectedRoutePreview?.route?.polyline.orEmpty()

    val hasRoutePreview: Boolean get() = routePreviewCandidates.isNotEmpty()

    val remainingDistanceText: String get() = formatDistance(navigation.remainingDistanceM)
    val remainingDurationText: String get() = formatDuration(navigation.remainingDurationS)

    val primaryActionTitle: String
        get() = when {
            isNavigationActive -> str(R.string.end_navigation)
            isPlanningRoutePreview -> str(R.string.planning_route)
            selectedPlace == null -> str(R.string.choose_destination_first)
            selectedRoutePreview == null -> str(R.string.replan_route)
            else -> str(R.string.start_navigation)
        }

    val activeDestinationName: String
        get() = if (isDemoActive) str(R.string.demo_route_name) else selectedPlace?.name ?: str(R.string.destination)

    val phaseDetail: String
        get() {
            navigationFailure?.let { return it }
            if (isDemoActive && navigation.stateName == "navigating") {
                return if (deviceReady) str(R.string.demo_syncing, JinanDemoFixture.ROAD_ATTRIBUTION)
                else str(R.string.demo_running, JinanDemoFixture.ROAD_ATTRIBUTION)
            }
            return when (navigation.stateName) {
                "acquiring" -> str(R.string.phase_acquiring)
                "planning" -> str(R.string.phase_planning)
                "navigating" -> if (deviceReady) str(R.string.phase_navigating_ready) else str(R.string.phase_navigating_waiting)
                "rerouting" -> str(R.string.phase_rerouting)
                "arrived" -> str(R.string.phase_arrived)
                else -> str(R.string.phase_idle)
            }
        }

    val searchScopeText: String
        get() = when (searchLocationStatus) {
            SearchLocationStatus.AVAILABLE -> str(R.string.search_scope_available)
            SearchLocationStatus.PREPARING -> str(R.string.search_scope_preparing)
            SearchLocationStatus.PERMISSION_DENIED -> str(R.string.search_scope_denied)
            SearchLocationStatus.UNAVAILABLE -> str(R.string.search_scope_unavailable)
        }

    // ------------------------------------------------------------- gateway

    suspend fun saveGatewayAddress(address: String) {
        if (isNavigationActive || isUpdatingGateway) throw IllegalStateException(str(R.string.end_nav_before_gateway))
        val url = GatewayConfiguration.normalizedUrl(address)
        isUpdatingGateway = true
        try {
            clearDestination()
            surroundingMap.changeGateway(url)
            gatewayClient = GatewayClient.create(url)
            gatewayBaseUrl = url
            GatewayConfiguration.save(url, preferences)
        } finally {
            isUpdatingGateway = false
        }
    }

    suspend fun checkGateway(address: String): String {
        val url = GatewayConfiguration.normalizedUrl(address)
        return try {
            val health = GatewayClient.create(url).health()
            if (health.status != "ok") throw IllegalStateException()
            if (health.readyForLiveNavigation) str(R.string.gateway_ok_live) else str(R.string.gateway_ok_not_live)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            str(R.string.gateway_connect_failed)
        }
    }

    fun gatewayClientOrNull(): GatewayClient? = gatewayClient

    // ------------------------------------------------------------- destination search

    fun updateDestinationQuery(value: String) {
        if (isNavigationActive || isUpdatingGateway) return
        val wasEmpty = destinationQuery.isBlank()
        destinationQuery = value
        navigationFailure = null
        val query = value.trim()
        if (wasEmpty && query.isNotEmpty()) searchLocation.warmUpForRoutePlanning()
        if (selectedPlace?.name == query) {
            placeSearchJob?.cancel()
            placeResults = emptyList()
            isSearchingPlaces = false
            return
        }
        if (selectedPlace?.name != query) {
            selectedPlace = null
            gpxRoute = null
        stopover = null
        stopReached = false
        fuelStops = emptyList()
            clearRoutePreviewState()
        }
        schedulePlaceSearch(query, delayMs = 480)
    }

    fun submitDestinationSearch() {
        if (isNavigationActive || isUpdatingGateway) return
        searchLocation.refresh()
        schedulePlaceSearch(destinationQuery.trim(), delayMs = 0)
    }

    fun selectPlace(place: PlaceSearchResult) {
        if (isUpdatingGateway) return
        placeSearchJob?.cancel()
        isSearchingPlaces = false
        placeSearchFailure = null
        navigationFailure = null
        gpxRoute = null
        stopover = null
        stopReached = false
        fuelStops = emptyList()
        selectedPlace = place
        destinationQuery = place.name
        placeResults = emptyList()
        remember(place)
        planRoutePreview()
    }

    fun clearDestination() {
        if (isNavigationActive) return
        placeSearchJob?.cancel()
        destinationQuery = ""
        selectedPlace = null
        gpxRoute = null
        stopover = null
        stopReached = false
        fuelStops = emptyList()
        placeResults = emptyList()
        isSearchingPlaces = false
        placeSearchFailure = null
        navigationFailure = null
        clearRoutePreviewState()
    }

    /** Home and work, one tap from the home screen. */
    var favorites by mutableStateOf(loadFavorites())
        private set

    fun favorite(slot: FavoriteSlot): PlaceSearchResult? = favorites[slot]

    fun setFavorite(slot: FavoriteSlot, place: PlaceSearchResult?) {
        favorites = if (place == null) favorites - slot else favorites + (slot to place.copy(distanceM = null))
        preferences.putString(
            FAVORITES_KEY,
            gatewayJson.encodeToString(
                MapSerializer(String.serializer(), PlaceSearchResult.serializer()),
                favorites.mapKeys { it.key.key },
            ),
        )
    }

    fun isFavorite(slot: FavoriteSlot, place: PlaceSearchResult): Boolean =
        favorites[slot]?.let { placeIdentity(it) == placeIdentity(place) } == true

    private fun loadFavorites(): Map<FavoriteSlot, PlaceSearchResult> = runCatching {
        val raw = preferences.getString(FAVORITES_KEY) ?: return emptyMap()
        gatewayJson.decodeFromString(MapSerializer(String.serializer(), PlaceSearchResult.serializer()), raw)
            .mapNotNull { (key, place) -> FavoriteSlot.entries.firstOrNull { it.key == key }?.let { it to place } }
            .toMap()
    }.getOrDefault(emptyMap())

    // ------------------------------------------------------------- GPX

    /** Set while the destination is a GPX ride instead of a searched place. */
    var gpxRoute by mutableStateOf<GpxRoutePlanner?>(null)
        private set

    /** Shown on the home screen when a GPX file cannot be used. */
    var gpxFailure by mutableStateOf<String?>(null)
        private set

    fun importGpx(uri: Uri) {
        if (isNavigationActive || isUpdatingGateway) return
        gpxFailure = null
        val client = gatewayClient as? DirectOsmClient ?: run {
            gpxFailure = str(R.string.gpx_needs_builtin)
            return
        }
        scope.launch {
            val track = try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { Gpx.parse(it, displayName(uri)) }
                } ?: throw GpxException("unreadable")
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                gpxFailure = str(R.string.gpx_unreadable)
                return@launch
            }
            placeSearchJob?.cancel()
            isSearchingPlaces = false
            placeResults = emptyList()
            navigationFailure = null
            gpxRoute = GpxRoutePlanner(client, track) { routeAvoidance }
            val end = track.points.last()
            selectedPlace = PlaceSearchResult(
                id = "gpx:${track.name.hashCode()}:${track.points.size}",
                name = track.name,
                displayArea = str(R.string.gpx_route_subtitle, formatDistance(gpxLengthM(track))),
                location = end,
            )
            destinationQuery = track.name
            planRoutePreview()
        }
    }

    fun exportGpx(uri: Uri) {
        val plan = runtime?.activePlan ?: selectedRoutePreview?.route ?: return
        val name = if (isNavigationActive) activeDestinationName else selectedPlace?.name ?: "Glimpse"
        scope.launch {
            val ok = runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(Gpx.write(plan, name).toByteArray()) }
                        ?: error("no output")
                }
            }.isSuccess
            if (!ok) navigationFailure = str(R.string.gpx_export_failed)
        }
    }

    fun dismissGpxFailure() {
        gpxFailure = null
    }

    private fun gpxLengthM(track: GpxTrack): Double = track.points.zipWithNext { a, b -> Gpx.distanceM(a, b) }.sum()

    private fun displayName(uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "GPX"

    // ------------------------------------------------------------- rain radar

    var rainOutlook by mutableStateOf<RainOutlook?>(null)
        private set
    var isCheckingRain by mutableStateOf(false)
        private set
    private val rainForecast = RainForecast()
    private var rainJob: Job? = null
    private var rainLoopJob: Job? = null
    private var rainAnnounced = false

    private fun checkRainForPreview() {
        val plan = selectedRoutePreview?.route ?: return
        rainJob?.cancel()
        isCheckingRain = true
        rainOutlook = null
        rainJob = scope.launch {
            val outlook = runCatching { rainForecast.alongRoute(plan) }.getOrNull()
            if (selectedRoutePreview?.route?.routeId == plan.routeId) {
                rainOutlook = outlook
                isCheckingRain = false
            }
        }
    }

    /** Re-checks the radar every 10 minutes while riding; warns once by voice. */
    private fun startRainLoop() {
        rainLoopJob?.cancel()
        rainAnnounced = false
        rainLoopJob = scope.launch {
            delay(20_000) // Let the first route arrive.
            while (true) {
                val active = runtime
                val plan = active?.activePlan
                if (plan != null) {
                    val nav = active.snapshot
                    val outlook = runCatching {
                        rainForecast.alongRoute(plan, nav.routeProgressM, nav.remainingDurationS.takeIf { it > 0 })
                    }.getOrNull()
                    rainOutlook = outlook
                    val minutes = outlook?.firstRainInMinutes
                    if (!rainAnnounced && minutes != null && minutes <= RAIN_WARNING_MINUTES && voiceGuidance) {
                        rainAnnounced = true
                        speaker().speak(
                            if (minutes < 5) str(R.string.voice_rain_now) else str(R.string.voice_rain_ahead, minutes),
                        )
                    }
                }
                delay(10 * 60_000L)
            }
        }
    }

    private fun stopRainLoop() {
        rainLoopJob?.cancel()
        rainLoopJob = null
        rainOutlook = null
    }

    /** One line for the route and ride screens, or null when there is no radar here. */
    val rainText: String?
        get() {
            if (isCheckingRain) return str(R.string.rain_checking)
            val outlook = rainOutlook ?: return null
            val minutes = outlook.firstRainInMinutes ?: return str(R.string.rain_dry)
            val level = str(
                when (outlook.level) {
                    RainLevel.HEAVY -> R.string.rain_heavy
                    RainLevel.MODERATE -> R.string.rain_moderate
                    else -> R.string.rain_light
                },
            )
            return if (minutes < 5) str(R.string.rain_now, level)
            else str(R.string.rain_ahead, level, minutes, formatDistance((outlook.firstRainAtM ?: 0.0) - navigation.routeProgressM.takeIf { isNavigationActive }.let { it ?: 0.0 }))
        }

    val rainIsWet: Boolean get() = rainOutlook?.isDry == false

    // ------------------------------------------------------------- live traffic

    /** The rider's own TomTom API key; empty when not set. */
    var tomTomKey by mutableStateOf(preferences.getString(TOMTOM_KEY).orEmpty().also { TrafficKeys.tomTom = it.ifEmpty { null } })
        private set
    var isCheckingTomTomKey by mutableStateOf(false)
        private set
    var tomTomKeyMessage by mutableStateOf<String?>(null)
        private set

    val hasLiveTraffic: Boolean get() = isBuiltinRouting && tomTomKey.isNotEmpty()

    fun saveTomTomKey(value: String) {
        val key = value.trim()
        if (key.isEmpty()) {
            tomTomKey = ""
            TrafficKeys.tomTom = null
            preferences.remove(TOMTOM_KEY)
            tomTomKeyMessage = null
            return
        }
        isCheckingTomTomKey = true
        tomTomKeyMessage = str(R.string.tomtom_checking)
        scope.launch {
            val ok = TomTomTraffic({ key }).test(key)
            isCheckingTomTomKey = false
            if (ok) {
                tomTomKey = key
                TrafficKeys.tomTom = key
                preferences.putString(TOMTOM_KEY, key)
                tomTomKeyMessage = str(R.string.tomtom_saved)
                if (selectedPlace != null && !isNavigationActive) planRoutePreview()
            } else {
                tomTomKeyMessage = str(R.string.tomtom_rejected)
            }
        }
    }

    // ------------------------------------------------------------- fuel stops

    var fuelStops by mutableStateOf<List<FuelStop>>(emptyList())
        private set
    var isSearchingFuel by mutableStateOf(false)
        private set
    var fuelFailure by mutableStateOf<String?>(null)
        private set
    /** The planned petrol stop, if any. */
    var stopover by mutableStateOf<StopoverRouteProvider?>(null)
        private set
    private var fuelJob: Job? = null
    /** Compose-visible copy of [StopoverRouteProvider.reached]. */
    var stopReached by mutableStateOf(false)
        private set

    val canSearchFuel: Boolean get() = hasLiveTraffic && !isDemoActive

    fun searchFuel() {
        val client = gatewayClient as? DirectOsmClient ?: return
        val plan = (if (isNavigationActive) runtime?.activePlan else selectedRoutePreview?.route) ?: return
        val from = if (isNavigationActive) navigation.routeProgressM else 0.0
        fuelJob?.cancel()
        isSearchingFuel = true
        fuelFailure = null
        fuelJob = scope.launch {
            try {
                fuelStops = client.fuelAlong(plan, from)
                if (fuelStops.isEmpty()) fuelFailure = str(R.string.fuel_none)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                fuelStops = emptyList()
                fuelFailure = str(R.string.fuel_failed)
            } finally {
                isSearchingFuel = false
            }
        }
    }

    /** Rides via [stop], then on to the destination; works before and during a ride. */
    fun addFuelStop(stop: FuelStop) {
        val client = gatewayClient as? DirectOsmClient ?: return
        val place = selectedPlace ?: return
        val provider = StopoverRouteProvider(
            client, stop.location, stop.name, baseRouteProvider(client),
            arrivalNote = str(R.string.fuel_stop_arrival, stop.name),
        ) { routeAvoidance }
        fuelStops = emptyList()
        if (!isNavigationActive) {
            stopover = provider
            planRoutePreview()
            return
        }
        val origin = navigation.takeIf { it.hasUsableFix }
            ?.let { WGS84Point(longitudeDeg = it.positionLongitudeDeg, latitudeDeg = it.positionLatitudeDeg) }
            ?: searchLocation.latestPoint ?: return
        isSearchingFuel = true
        scope.launch {
            try {
                val plan = provider.plan(RouteRequest(requestId = 1, origin = origin, destination = place.location, avoid = routeAvoidance))
                if (!isNavigationActive) return@launch
                stopover = provider
                isNavigationActive = launchRuntime(client, place, plan, origin, provider)
                if (!isNavigationActive) NavigationForegroundService.stop(context)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                fuelFailure = str(R.string.fuel_failed)
            } finally {
                isSearchingFuel = false
            }
        }
    }

    /** Drops the planned stop and routes straight to the destination again. */
    fun removeFuelStop() {
        val client = gatewayClient ?: return
        stopover = null
        if (!isNavigationActive) {
            planRoutePreview()
            return
        }
        val place = selectedPlace ?: return
        val origin = navigation.takeIf { it.hasUsableFix }
            ?.let { WGS84Point(longitudeDeg = it.positionLongitudeDeg, latitudeDeg = it.positionLatitudeDeg) } ?: return
        scope.launch {
            val live = baseRouteProvider(client)
            val plan = runCatching {
                live.route(RouteRequest(requestId = 1, origin = origin, destination = place.location, isReroute = true, avoid = routeAvoidance)).route
            }.getOrNull() ?: return@launch
            if (!isNavigationActive) return@launch
            isNavigationActive = launchRuntime(client, place, plan, origin, live)
            if (!isNavigationActive) NavigationForegroundService.stop(context)
        }
    }

    fun dismissFuelStops() {
        fuelJob?.cancel()
        fuelStops = emptyList()
        fuelFailure = null
        isSearchingFuel = false
    }

    /** What route planning is waiting for, shown while it loads. */
    var planningStep by mutableStateOf(PlanningStep.LOCATION)
        private set

    fun clearRecentPlaces() {
        recentPlaces = emptyList()
        preferences.remove(RECENT_PLACES_KEY)
    }

    private fun schedulePlaceSearch(query: String, delayMs: Long) {
        placeSearchJob?.cancel()
        placeSearchFailure = null
        val client = gatewayClient
        if (isUpdatingGateway || client == null || !isGatewayConfigured) {
            placeResults = emptyList()
            isSearchingPlaces = false
            if (query.length >= 2) placeSearchFailure = str(R.string.gateway_missing)
            return
        }
        if (query.length < 2 || selectedPlace?.name == query) {
            placeResults = emptyList()
            isSearchingPlaces = false
            return
        }
        // Never leave a previous query tappable while the next is in flight;
        // selecting a stale row could start navigation to the wrong POI.
        placeResults = emptyList()
        isSearchingPlaces = true
        placeSearchJob = scope.launch {
            try {
                if (delayMs > 0) delay(delayMs)
                val places = client.searchPlaces(query, searchLocation.latestPoint)
                if (destinationQuery.trim() != query) return@launch
                placeResults = deduplicated(places)
                isSearchingPlaces = false
                placeSearchFailure = if (placeResults.isEmpty()) str(R.string.search_no_results) else null
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                placeResults = emptyList()
                isSearchingPlaces = false
                placeSearchFailure = str(R.string.search_failed)
            }
        }
    }

    // ------------------------------------------------------------- route preview

    fun selectRoutePreview(id: String) {
        if (routePreviewCandidates.none { it.id == id }) return
        selectedRoutePreviewId = id
        checkRainForPreview()
        navigationFailure = null
    }

    fun planRoutePreview() {
        if (isNavigationActive || isUpdatingGateway || selectedPlace == null) return
        if (!isGatewayConfigured) {
            failRoutePreview(str(R.string.gateway_missing))
            return
        }
        routePreviewGeneration += 1
        routePreviewJob?.cancel()
        routePreviewJob = null
        routePreviewCandidates = emptyList()
        selectedRoutePreviewId = null
        routePreviewOrigin = null
        routePreviewFailure = null
        navigationFailure = null
        isPlanningRoutePreview = true
        planningStep = PlanningStep.LOCATION

        if (searchLocationStatus == SearchLocationStatus.PERMISSION_DENIED) {
            failRoutePreview(str(R.string.err_location_required_plan))
            return
        }
        // Always wait for a new fix: reusing the search-bias location can build
        // a route from home after the rider has already moved elsewhere.
        if (searchLocation.refreshForRoutePlanning()) return
        beginRoutePreviewRequestIfPossible()
    }

    private fun beginRoutePreviewRequestIfPossible() {
        val place = selectedPlace ?: return
        val origin = searchLocation.latestPoint ?: return
        val client = gatewayClient ?: return
        if (routePreviewJob != null || !isPlanningRoutePreview) return
        val placeIdentity = placeIdentity(place)
        routePreviewRequestId = (routePreviewRequestId + 1) and 0xFFFF_FFFFL
        if (routePreviewRequestId == 0L) routePreviewRequestId = 1
        val request = RouteRequest(
            requestId = routePreviewRequestId,
            origin = origin,
            destination = place.location,
            destinationPoiId = place.id.ifEmpty { null },
            avoid = routeAvoidance,
        )
        val generation = routePreviewGeneration
        routePreviewJob = scope.launch {
            try {
                planningStep = PlanningStep.ROUTES
                val routes = stopover?.let { listOf(it.plan(request)) }
                    ?: gpxRoute?.let { listOf(it.plan(origin)) }
                    ?: (client as? DirectOsmClient)?.let { osm ->
                        val plain = osm.routeOptionsWithoutTraffic(request)
                        if (hasLiveTraffic) planningStep = PlanningStep.TRAFFIC
                        osm.withTraffic(plain)
                    }
                    ?: client.routeOptions(request)
                val current = selectedPlace
                if (current == null || placeIdentity(current) != placeIdentity) return@launch
                val candidates = routes.mapIndexed { index, route -> RoutePreviewCandidate(index, route) }
                val first = candidates.firstOrNull()
                if (first == null) {
                    failRoutePreview(str(R.string.amap_no_route))
                    return@launch
                }
                routePreviewCandidates = candidates
                selectedRoutePreviewId = first.id
                routePreviewOrigin = origin
                routePreviewFailure = null
                isPlanningRoutePreview = false
                checkRainForPreview()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                failRoutePreview(str(R.string.route_failed_network))
            } finally {
                if (routePreviewGeneration == generation) routePreviewJob = null
            }
        }
    }

    private fun failRoutePreview(message: String) {
        routePreviewJob?.cancel()
        routePreviewJob = null
        routePreviewCandidates = emptyList()
        selectedRoutePreviewId = null
        routePreviewOrigin = null
        isPlanningRoutePreview = false
        routePreviewFailure = message
    }

    private fun clearRoutePreviewState() {
        rainJob?.cancel()
        rainOutlook = null
        isCheckingRain = false
        routePreviewGeneration += 1
        routePreviewJob?.cancel()
        routePreviewJob = null
        routePreviewCandidates = emptyList()
        selectedRoutePreviewId = null
        routePreviewOrigin = null
        isPlanningRoutePreview = false
        routePreviewFailure = null
    }

    // ------------------------------------------------------------- navigation

    fun toggleNavigation() {
        when {
            isNavigationActive -> stopNavigation()
            selectedRoutePreview == null -> planRoutePreview()
            else -> startNavigation()
        }
    }

    fun startNavigation() {
        val client = gatewayClient
        if (isUpdatingGateway || client == null || !isGatewayConfigured) {
            navigationFailure = str(R.string.gateway_missing)
            return
        }
        val place = selectedPlace ?: run {
            navigationFailure = str(R.string.pick_destination_from_results)
            return
        }
        val preview = selectedRoutePreview ?: run {
            navigationFailure = str(R.string.plan_and_pick_route)
            return
        }
        val origin = routePreviewOrigin ?: run {
            navigationFailure = str(R.string.route_origin_stale)
            planRoutePreview()
            return
        }
        routePreviewJob?.cancel()
        routePreviewJob = null
        surroundingMap.reset()
        val live = stopover ?: baseRouteProvider(client)
        val started = launchRuntime(client, place, preview.route, origin, live)
        isNavigationActive = started
        if (started) {
            if (voiceGuidance) speaker() // Text-to-speech takes a moment to start.
            NavigationForegroundService.start(context)
        } else {
            closeRuntime()
        }
    }

    /** Normal routing, or the GPX ride when one is loaded. */
    private fun baseRouteProvider(client: GatewayClient): NavigationRouteProviding =
        gpxRoute ?: GatewayRouteProvider(client) { routeAvoidance }

    private fun launchRuntime(
        client: GatewayClient,
        place: PlaceSearchResult,
        firstRoute: RoutePlan,
        origin: WGS84Point,
        live: NavigationRouteProviding,
    ): Boolean {
        closeRuntime()
        val runtime = SharedNavigationRuntime(
            scope = scope,
            locationSource = liveLocation,
            routeProvider = PreviewSelectedRouteProvider(firstRoute, origin, live),
            speedLimitProvider = client::speedLimits,
        )
        bind(runtime)
        this.runtime = runtime
        isDemoActive = false
        navigationFailure = null
        val started = runtime.start(place.location, place.id.ifEmpty { null })
        if (started) startRainLoop()
        return started
    }

    fun startDemoNavigation() {
        if (isNavigationActive || isUpdatingGateway) return
        surroundingMap.reset()
        closeRuntime()
        val session = DemoNavigationSession(demoFixture)
        val runtime = SharedNavigationRuntime(
            scope = scope,
            locationSource = DemoNavigationLocationSource(scope, session, demoFixture),
            routeProvider = DemoNavigationRouteProvider(gatewayClient?.let(::GatewayRouteProvider), session, demoFixture),
        )
        bind(runtime)
        this.runtime = runtime
        navigationFailure = null
        isDemoActive = true
        val started = runtime.start(demoFixture.requestedDestinationWgs84, demoFixture.destinationPoiId)
        isNavigationActive = started
        if (started) {
            NavigationForegroundService.start(context)
        } else {
            isDemoActive = false
            closeRuntime()
        }
    }

    fun stopNavigation() {
        closeRuntime()
        isNavigationActive = false
        isDemoActive = false
        navigationFailure = null
        surroundingMap.reset()
        NavigationForegroundService.stop(context)
        // Ending navigation returns to destination search, like the web shell.
        clearDestination()
    }

    fun setDisplayPage(page: RoundDisplayPage, visible: Boolean) {
        saveDisplayPages(displayPages.map { if (it.page == page) it.copy(visible = visible) else it })
    }

    fun moveDisplayPage(page: RoundDisplayPage, offset: Int) {
        val index = displayPages.indexOfFirst { it.page == page }
        if (index < 0 || index + offset !in displayPages.indices) return
        val updated = displayPages.toMutableList()
        val moved = updated.removeAt(index)
        updated.add(index + offset, moved)
        saveDisplayPages(updated.toList())
    }

    private fun saveDisplayPages(pages: List<RoundDisplayPage.Entry>) {
        displayPages = pages
        preferences.putString("round_display_pages_v1", pages.joinToString(",") {
            (if (it.visible) it.page.wireId else -it.page.wireId).toString()
        })
        syncSettings()
    }

    fun toggleDeviceConnection() = bluetooth.toggleConnection()

    fun forgetDevice() {
        bluetooth.disconnect()
        bluetooth.forgetKnownDevice()
        bluetooth.connect()
    }

    private fun closeRuntime() {
        stopRainLoop()
        runtime?.close()
        runtime = null
        voicePlanner.reset()
        releaseSpeaker()
    }

    private fun bind(runtime: SharedNavigationRuntime) {
        runtime.onSnapshot = { snapshot ->
            if (this.runtime === runtime || this.runtime == null) {
                navigation = snapshot
                if (snapshot.stateName == "navigating" || snapshot.stateName == "arrived") navigationFailure = null
                bluetooth.sendNavigationSnapshot(snapshot)
                stopover?.let { stop ->
                    stop.observe(snapshot)
                    if (stop.reached != stopReached) stopReached = stop.reached
                }
                voicePlanner.next(snapshot, runtime.activePlan)?.let { if (voiceGuidance) speaker().speak(it) }
                if (snapshot.hasRouteView) {
                    surroundingMap.update(snapshot.routeViewOriginLatitudeDeg, snapshot.routeViewOriginLongitudeDeg)
                }
            }
        }
        runtime.onFailure = { message -> if (this.runtime === runtime) navigationFailure = message }
    }

    // ------------------------------------------------------------- recent places

    private fun remember(place: PlaceSearchResult) {
        val key = placeIdentity(place)
        // Distance belongs to one fix, not to the place itself.
        val updated = listOf(place.copy(distanceM = null)) + recentPlaces.filter { placeIdentity(it) != key }
        recentPlaces = updated.take(8)
        preferences.putString(RECENT_PLACES_KEY, gatewayJson.encodeToString(ListSerializer(PlaceSearchResult.serializer()), recentPlaces))
    }

    private fun loadRecentPlaces(): List<PlaceSearchResult> = runCatching {
        val raw = preferences.getString(RECENT_PLACES_KEY) ?: return emptyList()
        deduplicated(gatewayJson.decodeFromString(ListSerializer(PlaceSearchResult.serializer()), raw)).take(8)
    }.getOrDefault(emptyList())

    companion object {
        private const val RECENT_PLACES_KEY = "MotoGPS.RecentPlaces.v1"
        private const val VOICE_KEY = "voice-guidance-v1"
        private const val FAVORITES_KEY = "favorites-v1"
        private const val RAIN_WARNING_MINUTES = 30
        private const val TOMTOM_KEY = "tomtom-key-v1"

        fun deduplicated(places: List<PlaceSearchResult>): List<PlaceSearchResult> {
            val seen = HashSet<String>()
            return places.filter { seen.add(placeIdentity(it)) }
        }

        fun placeIdentity(place: PlaceSearchResult): String =
            if (place.id.isNotEmpty()) "id:${place.id}" else "geo:${place.name}|${place.location.longitudeDeg}|${place.location.latitudeDeg}"
    }
}

enum class FavoriteSlot(val key: String) { HOME("home"), WORK("work") }

enum class PlanningStep { LOCATION, ROUTES, TRAFFIC }
