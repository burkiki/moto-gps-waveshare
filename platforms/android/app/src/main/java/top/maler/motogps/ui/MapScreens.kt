package top.maler.motogps.ui

import top.maler.motogps.R
import top.maler.motogps.core.str
import android.text.format.Formatter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.automirrored.outlined.AltRoute
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.LocationCity
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.maler.motogps.app.AppModel
import top.maler.motogps.gateway.MapCity
import top.maler.motogps.map.MapTileId
import top.maler.motogps.map.MapTilePlanner
import top.maler.motogps.map.SurroundingMapStore

private sealed interface MapPage {
    data object Overview : MapPage
    data object CitySearch : MapPage
    data class CityDownload(val city: MapCity) : MapPage
}

@Composable
fun MapDownloadsScreen(model: AppModel, onBack: () -> Unit) {
    var page by remember { mutableStateOf<MapPage>(MapPage.Overview) }
    androidx.activity.compose.BackHandler(enabled = page != MapPage.Overview) {
        page = if (page is MapPage.CityDownload) MapPage.CitySearch else MapPage.Overview
    }
    when (val current = page) {
        MapPage.Overview -> MapOverview(model, onBack, openCitySearch = { page = MapPage.CitySearch })
        MapPage.CitySearch -> CitySearchPage(model, onBack = { page = MapPage.Overview }) { page = MapPage.CityDownload(it) }
        is MapPage.CityDownload -> CityDownloadPage(model.surroundingMap, current.city) { page = MapPage.CitySearch }
    }
}

@Composable
private fun MapOverview(model: AppModel, onBack: () -> Unit, openCitySearch: () -> Unit) {
    val store = model.surroundingMap
    val route = model.mapDownloadRoute
    val destinationName = if (model.isDemoActive) str(R.string.demo_route_short) else model.selectedPlace?.name
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    var planningRoute by remember { mutableStateOf(false) }
    var planningError by remember { mutableStateOf<String?>(null) }

    DetailScaffold(str(R.string.maps), onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize().testTag("map-downloads-sheet"), contentPadding = padding) {
            section("auto", footer = str(R.string.maps_auto_footer)) {
                ActionRow(str(R.string.maps_auto_load), Icons.Outlined.Language, subtitle = store.statusText, showChevron = false)
            }
            section("download", footer = str(R.string.maps_download_footer)) {
                ActionRow(
                    str(R.string.download_city_map),
                    Icons.Outlined.LocationCity,
                    enabled = model.hasMapGateway,
                    subtitle = when {
                        model.isBuiltinRouting -> str(R.string.needs_own_gateway_maps)
                        model.isGatewayConfigured -> null
                        else -> str(R.string.needs_gateway_first)
                    },
                    onClick = openCitySearch,
                )
                if (route.size >= 2) {
                    SectionDivider()
                    ActionRow(
                        if (planningRoute) str(R.string.calculating_download_area) else str(R.string.download_route_area),
                        Icons.AutoMirrored.Outlined.AltRoute,
                        subtitle = if (model.isBuiltinRouting) str(R.string.needs_own_gateway_maps) else destinationName ?: str(R.string.current_route),
                        enabled = model.hasMapGateway && !store.isDownloading && !planningRoute,
                        showChevron = false,
                        onClick = {
                            planningRoute = true
                            planningError = null
                            scope.launch {
                                try {
                                    val tiles = withContext(Dispatchers.Default) { MapTilePlanner.corridorGcj02(route) }
                                    store.download(str(R.string.pack_route_title, destinationName ?: str(R.string.destination)), str(R.string.pack_route_detail), tiles)
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Exception) {
                                    planningError = error.message
                                }
                                planningRoute = false
                            }
                        },
                    )
                }
            }
            downloadStatus(store)
            planningError?.let { section("planning-error") { BodyText(it) } }
            section("saved", header = str(R.string.saved)) {
                if (store.packs.isEmpty()) {
                    BodyText(str(R.string.no_saved_maps))
                    SectionDivider()
                }
                store.packs.forEach { pack ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(pack.name, style = MaterialTheme.typography.titleSmall)
                                Icon(
                                    if (pack.isComplete) Icons.Default.CheckCircle else Icons.Default.PauseCircle,
                                    contentDescription = if (pack.isComplete) str(R.string.downloaded) else str(R.string.incomplete),
                                    tint = if (pack.isComplete) MotoColors.Green else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            Text(pack.detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                "${Formatter.formatShortFileSize(context, pack.byteCount)} · ${if (pack.isComplete) str(R.string.downloaded) else str(R.string.not_fully_downloaded)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!pack.isComplete && !store.isDownloading) {
                                TextButton(onClick = { store.resume(pack) }) { Text(str(R.string.resume_download)) }
                            }
                        }
                        IconButton(onClick = { store.delete(pack) }, enabled = !store.isDownloading) { DeleteIcon() }
                    }
                    SectionDivider()
                }
                ActionRow(str(R.string.jinan_bundled_map), Icons.Outlined.Storage, iconTint = MaterialTheme.colorScheme.onSurfaceVariant, showChevron = false)
            }
            section("cache", footer = str(R.string.maps_cache_footer)) {
                ActionRow(str(R.string.clear_auto_cache), Icons.Outlined.CleaningServices, enabled = !store.isDownloading, showChevron = false, onClick = store::clearTemporaryCache)
            }
            section("attribution", footer = str(R.string.maps_attribution_footer)) {
                ActionRow("© OpenStreetMap contributors", onClick = { uriHandler.openUri("https://www.openstreetmap.org/copyright") })
                SectionDivider()
                ActionRow(str(R.string.protomaps_data), onClick = { uriHandler.openUri("https://protomaps.com") })
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.downloadStatus(store: SurroundingMapStore) {
    if (store.isDownloading) {
        section("download-progress") {
            LinearProgressIndicator(
                progress = { store.downloadProgress.toFloat() },
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            )
            BodyText(store.downloadMessage ?: str(R.string.downloading))
            SectionDivider()
            ActionRow(str(R.string.pause_download), showChevron = false, onClick = store::cancelDownload)
        }
    } else {
        store.downloadMessage?.let { message -> section("download-message") { BodyText(message) } }
    }
}

@Composable
private fun CitySearchPage(model: AppModel, onBack: () -> Unit, openCity: (MapCity) -> Unit) {
    var query by remember { mutableStateOf("") }
    var cities by remember { mutableStateOf<List<MapCity>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf(0) }

    LaunchedEffect(query, attempt) {
        cities = emptyList()
        error = null
        val keywords = query.trim()
        val client = model.gatewayClientOrNull()
        if (keywords.length !in 2..80 || client == null) {
            searching = false
            return@LaunchedEffect
        }
        searching = true
        delay(350)
        try {
            cities = client.searchCities(keywords)
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            error = str(R.string.city_search_failed)
        }
        searching = false
    }

    DetailScaffold(str(R.string.download_city_map), onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = padding) {
            item(key = "search") {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(str(R.string.search_city_district)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            when {
                searching -> item(key = "searching") {
                    Row(Modifier.padding(24.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(str(R.string.searching_cities), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                error != null -> section("error") {
                    BodyText(error.orEmpty())
                    SectionDivider()
                    ActionRow(str(R.string.retry), showChevron = false, onClick = { attempt += 1 })
                }
                cities.isEmpty() -> item(key = "empty") {
                    EmptyState(
                        Icons.Outlined.LocationCity,
                        if (query.trim().length >= 2) str(R.string.city_not_found) else str(R.string.add_common_city),
                        str(R.string.city_search_hint),
                    )
                }
                else -> section("cities") {
                    cities.forEachIndexed { index, city ->
                        if (index > 0) SectionDivider()
                        ActionRow(city.name, subtitle = city.detail, onClick = { openCity(city) })
                    }
                }
            }
        }
    }
}

@Composable
private fun CityDownloadPage(store: SurroundingMapStore, city: MapCity, onBack: () -> Unit) {
    var tiles by remember { mutableStateOf<List<MapTileId>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(city) {
        try {
            tiles = withContext(Dispatchers.Default) { MapTilePlanner.boundsWgs84(city.boundsWgs84) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            error = failure.message
        }
    }
    val boxColor = MaterialTheme.colorScheme.primary
    DetailScaffold(city.name, onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            section("bounds", footer = str(R.string.bounds_footer)) {
                Canvas(Modifier.fillMaxWidth().height(180.dp).padding(24.dp)) {
                    val b = city.boundsWgs84
                    val aspect = ((b[2] - b[0]) * kotlin.math.cos(Math.toRadians((b[1] + b[3]) / 2)) / (b[3] - b[1])).toFloat()
                    val height = minOf(size.height, size.width / aspect.coerceAtLeast(0.01f))
                    val width = height * aspect
                    val topLeft = Offset((size.width - width) / 2, (size.height - height) / 2)
                    drawRect(boxColor.copy(alpha = 0.1f), topLeft, Size(width, height))
                    drawRect(boxColor, topLeft, Size(width, height), style = Stroke(2.dp.toPx()))
                }
                SectionDivider()
                StatusRow(str(R.string.download_area), Icons.Outlined.LocationCity, city.detail)
                if (tiles.isNotEmpty()) {
                    SectionDivider()
                    StatusRow(str(R.string.map_tiles), Icons.Outlined.Storage, str(R.string.tile_count, tiles.size))
                }
            }
            section("start", footer = str(R.string.download_start_footer)) {
                error?.let {
                    BodyText(it)
                    SectionDivider()
                }
                ActionRow(
                    str(R.string.download_map),
                    enabled = tiles.isNotEmpty() && !store.isDownloading,
                    showChevron = false,
                    onClick = { store.download(city.name, city.detail, tiles) },
                )
            }
            downloadStatus(store)
        }
    }
}
