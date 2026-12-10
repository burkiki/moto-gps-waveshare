package top.maler.motogps.ui

import top.maler.motogps.R
import top.maler.motogps.core.str
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.remember
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.automirrored.outlined.BluetoothSearching
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.LocalGasStation
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.outlined.WaterDrop
import androidx.compose.material.icons.outlined.Air
import androidx.compose.material.icons.outlined.Loop
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import top.maler.motogps.model.RoadStyle
import top.maler.motogps.nav.formatDuration
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Work
import top.maler.motogps.app.FavoriteSlot
import top.maler.motogps.app.PlanningStep
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.PrivacyTip
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Slider
import top.maler.motogps.gateway.RoadMix
import top.maler.motogps.model.CustomRoadMix
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.outlined.Info
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import top.maler.motogps.app.AppModel
import top.maler.motogps.ble.BleDeviceSnapshot
import top.maler.motogps.location.SearchLocationStatus
import top.maler.motogps.model.PlaceSearchResult
import top.maler.motogps.nav.JinanDemoFixture
import top.maler.motogps.nav.RoutePreviewCandidate
import top.maler.motogps.nav.TrafficSummary
import top.maler.motogps.nav.formatDistance

class ScreenActions(
    val openDevice: () -> Unit,
    val openCamera: () -> Unit,
    val openMaps: () -> Unit,
    val openGateway: () -> Unit,
    val openDataUse: () -> Unit,
    val openAppSettings: () -> Unit,
    val requestLocation: () -> Unit,
    val importGpx: () -> Unit = {},
    val exportGpx: () -> Unit = {},
    val openRides: () -> Unit = {},
    val openRoadTypes: () -> Unit = {},
)

// ------------------------------------------------------------- home

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(model: AppModel, actions: ScreenActions, searchFocus: FocusRequester) {
    val focusManager = LocalFocusManager.current
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(str(R.string.go_title), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = actions.openGateway, modifier = Modifier.testTag("gateway-settings-toolbar")) {
                        Icon(Icons.Default.Settings, contentDescription = str(R.string.gateway_settings))
                    }
                },
                actions = { RecordingIndicator(model, actions.openCamera); DeviceToolbarButton(model, actions.openDevice) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 24.dp),
        ) {
            if (!model.isGatewayConfigured) {
                section("gateway-setup", footer = str(R.string.gateway_setup_footer)) {
                    ActionRow(str(R.string.set_up_gateway), Icons.Outlined.Language, onClick = actions.openGateway)
                }
            }
            item(key = "search") {
                SearchField(
                    query = model.destinationQuery,
                    onQueryChange = model::updateDestinationQuery,
                    onSearch = {
                        model.submitDestinationSearch()
                        focusManager.clearFocus()
                    },
                    onClear = {
                        model.clearDestination()
                        searchFocus.requestFocus()
                    },
                    focusRequester = searchFocus,
                )
            }
            if (model.destinationQuery.isNotEmpty()) {
                section(
                    "results",
                    header = str(R.string.search_results),
                    footer = model.searchScopeText,
                ) {
                    when {
                        model.isSearchingPlaces -> Row(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text(str(R.string.searching), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }

                        model.placeResults.isNotEmpty() -> model.placeResults.forEachIndexed { index, place ->
                            if (index > 0) SectionDivider()
                            PlaceRow(place, recent = false, modifier = Modifier.testTag("place-result-$index")) {
                                focusManager.clearFocus()
                                model.selectPlace(place)
                            }
                        }

                        else -> EmptyState(
                            Icons.Default.Search,
                            if (model.placeSearchFailure == null) str(R.string.enter_place_name) else str(R.string.no_results),
                            model.placeSearchFailure ?: str(R.string.search_hint_min_chars),
                        ) {
                            if (model.placeSearchFailure != null) {
                                TextButton(onClick = model::submitDestinationSearch) { Text(str(R.string.search_again)) }
                            }
                        }
                    }
                }
                if (model.searchLocationStatus == SearchLocationStatus.PERMISSION_DENIED) {
                    item(key = "location-permission") {
                        TextButton(onClick = actions.requestLocation, modifier = Modifier.padding(horizontal = 20.dp)) {
                            Text(str(R.string.enable_location_sort))
                        }
                    }
                }
            } else {
                section("favorites", header = str(R.string.favorites)) {
                    FavoriteSlot.entries.forEachIndexed { index, slot ->
                        if (index > 0) SectionDivider()
                        val place = model.favorite(slot)
                        ActionRow(
                            title = favoriteName(slot),
                            icon = if (slot == FavoriteSlot.HOME) Icons.Outlined.Home else Icons.Outlined.Work,
                            subtitle = place?.name ?: str(R.string.favorite_unset_hint),
                            enabled = true,
                            showChevron = place != null,
                            onClick = if (place != null) {
                                { focusManager.clearFocus(); model.selectPlace(place) }
                            } else {
                                { searchFocus.requestFocus() }
                            },
                        )
                    }
                }
                if (model.recentPlaces.isEmpty()) {
                    item(key = "empty") {
                        EmptyState(Icons.Outlined.Map, str(R.string.choose_destination), str(R.string.choose_destination_hint))
                    }
                } else {
                    section(
                        "recent",
                        header = str(R.string.recent_searches),
                        headerAction = { TextButton(onClick = model::clearRecentPlaces) { Text(str(R.string.clear)) } },
                    ) {
                        model.recentPlaces.forEachIndexed { index, place ->
                            if (index > 0) SectionDivider()
                            PlaceRow(place, recent = true, modifier = Modifier.testTag("recent-place-$index")) {
                                focusManager.clearFocus()
                                model.selectPlace(place)
                            }
                        }
                    }
                }
                if (model.isBuiltinRouting) roundTripSection(model, actions.openRoadTypes)
                section("tools", footer = str(R.string.tools_footer)) {
                    DeviceSummaryRow(model, actions.openDevice)
                    SectionDivider()
                    if (model.isBuiltinRouting) {
                        ActionRow(
                            str(R.string.gpx_import),
                            Icons.Outlined.Route,
                            subtitle = model.gpxFailure ?: str(R.string.gpx_import_subtitle),
                            onClick = actions.importGpx,
                        )
                        SectionDivider()
                    }
                    ActionRow(
                        str(R.string.maps_offline),
                        Icons.Outlined.Map,
                        subtitle = str(R.string.maps_offline_subtitle),
                        onClick = actions.openMaps,
                    )
                    SectionDivider()
                    ActionRow(str(R.string.ride_log), Icons.Outlined.Timeline, subtitle = str(R.string.ride_log_subtitle), onClick = actions.openRides)
                    SectionDivider()
                    ActionRow(
                        str(R.string.connect_action_camera),
                        Icons.Outlined.Videocam,
                        subtitle = model.cameras.status.name.ifBlank { "DJI Osmo · Insta360" },
                        onClick = actions.openCamera,
                    )
                }
                section("settings") {
                    if (model.isBuiltinRouting) {
                        ActionRow(str(R.string.road_types_menu), Icons.Outlined.Route, subtitle = roadStyleSummary(model), onClick = actions.openRoadTypes)
                        SectionDivider()
                    }
                    ActionRow(str(R.string.gateway_settings), Icons.Outlined.Language, onClick = actions.openGateway)
                    SectionDivider()
                    ActionRow(str(R.string.privacy_data), Icons.Outlined.PrivacyTip, onClick = actions.openDataUse)
                }
            }
        }
    }
}

@Composable
private fun SearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    onClear: () -> Unit,
    focusRequester: FocusRequester,
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = { Text(str(R.string.search_place_or_address)) },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = onClear) { Icon(Icons.Default.Close, contentDescription = str(R.string.clear_search)) }
            }
        },
        singleLine = true,
        shape = RoundedCornerShape(14.dp),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch() }),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
            unfocusedBorderColor = Color.Transparent,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .focusRequester(focusRequester)
            .testTag("destination-search-field"),
    )
}

private fun favoriteName(slot: FavoriteSlot): String =
    str(if (slot == FavoriteSlot.HOME) R.string.favorite_home else R.string.favorite_work)

@Composable
private fun PlaceRow(place: PlaceSearchResult, recent: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    ActionRow(
        title = place.name,
        icon = if (recent) Icons.Outlined.History else Icons.Default.Place,
        iconTint = if (recent) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
        subtitle = placeSubtitle(place),
        onClick = onClick,
    )
}

fun placeSubtitle(place: PlaceSearchResult): String {
    val area = place.displayArea.ifEmpty { listOf(place.city, place.district).filter { it.isNotEmpty() }.joinToString(" · ") }
    val parts = listOf(area, place.address).filter { it.isNotEmpty() }.toMutableList()
    place.distanceM?.takeIf { it >= 0 }?.let { parts += str(R.string.distance_from_you, formatDistance(it)) }
    return if (parts.isEmpty()) str(R.string.view_route) else parts.joinToString(" · ")
}

// ------------------------------------------------------------- route preview

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoutePreviewScreen(model: AppModel, actions: ScreenActions, onChangeDestination: () -> Unit) {
    val place = model.selectedPlace ?: return
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(str(R.string.route)) },
                navigationIcon = {
                    IconButton(onClick = model::clearDestination) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = str(R.string.back))
                    }
                },
                actions = {
                    TextButton(onClick = onChangeDestination, modifier = Modifier.testTag("destination-change-button")) { Text(str(R.string.change)) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        bottomBar = { NavigationActionBar(model) },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            section("destination", header = str(R.string.from_my_location)) {
                ActionRow(place.name, Icons.Default.LocationOn, iconTint = MotoColors.Red, subtitle = placeSubtitle(place), showChevron = false)
                model.rainText?.let { rain ->
                    SectionDivider()
                    StatusRow(str(R.string.rain_radar), Icons.Outlined.WaterDrop, rain, if (model.rainIsWet) MotoColors.Red else MotoColors.Green)
                }
                model.weatherText?.let { weather ->
                    SectionDivider()
                    StatusRow(str(R.string.weather_along_route), Icons.Outlined.Air, weather, if (model.weatherIsWarning) MotoColors.Orange else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (model.hasRoutePreview) {
                    SectionDivider()
                    ActionRow(str(R.string.gpx_export), Icons.Outlined.FileDownload, onClick = actions.exportGpx)
                }
                val canSave = model.gpxRoute == null && model.roundTrip == null
                if (canSave) SectionDivider()
                if (canSave) FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).testTag("save-favorite"),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FavoriteSlot.entries.forEach { slot ->
                        val saved = model.isFavorite(slot, place)
                        FilterChip(
                            selected = saved,
                            onClick = { model.setFavorite(slot, if (saved) null else place) },
                            label = { Text(str(if (saved) R.string.saved_as else R.string.save_as, favoriteName(slot))) },
                            leadingIcon = {
                                Icon(
                                    if (slot == FavoriteSlot.HOME) Icons.Outlined.Home else Icons.Outlined.Work,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                        )
                    }
                }
            }
            fuelSection(model)
            if (model.supportsRouteAvoidance) {
                section("avoid", header = str(R.string.route_avoid)) {
                    val avoid = model.routeAvoidance
                    FlowRow(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).testTag("route-avoid"),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AvoidChip(str(R.string.avoid_motorways), avoid.motorways) { model.changeRouteAvoidance(avoid.copy(motorways = it)) }
                        AvoidChip(str(R.string.avoid_tolls), avoid.tolls) { model.changeRouteAvoidance(avoid.copy(tolls = it)) }
                        AvoidChip(str(R.string.avoid_ferries), avoid.ferries) { model.changeRouteAvoidance(avoid.copy(ferries = it)) }
                    }
                    SectionDivider()
                    if (model.roundTrip != null) {
                        RoadStyleLink(model, actions.openRoadTypes)
                        SectionDivider()
                    }
                    VoiceGuidanceRow(model)
                }
            }
            when {
                model.isPlanningRoutePreview -> section("loading") {
                    Row(
                        Modifier.fillMaxWidth().padding(16.dp).testTag("route-preview-loading"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp)
                        Column {
                            Text(str(R.string.planning_route))
                            Text(
                                str(
                                    when {
                                        !model.isBuiltinRouting -> R.string.getting_location_traffic
                                        model.planningStep == PlanningStep.LOCATION -> R.string.getting_location
                                        model.planningStep == PlanningStep.ROUTES -> R.string.planning_step_routes
                                        else -> R.string.planning_step_traffic
                                    },
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("planning-step"),
                            )
                        }
                    }
                }

                model.hasRoutePreview -> {
                    section("map") {
                        val osmRoutes = model.routePreviewCandidates.all { it.route.provider == "osm" }
                        if (osmRoutes) {
                            OsmRouteMap(
                                candidates = model.routePreviewCandidates,
                                selectedId = model.selectedRoutePreviewId,
                                origin = model.routePreviewOrigin,
                                destination = place.location,
                                description = str(R.string.route_overview_to, place.name),
                                onSelect = model::selectRoutePreview,
                                modifier = Modifier.fillMaxWidth().height(340.dp).testTag("route-preview-map"),
                            )
                        } else {
                            RouteOverviewMap(
                                candidates = model.routePreviewCandidates,
                                selectedId = model.selectedRoutePreviewId,
                                origin = model.routePreviewOrigin,
                                destination = place.location,
                                description = str(R.string.route_overview_to, place.name),
                                modifier = Modifier.fillMaxWidth().height(260.dp).testTag("route-preview-map"),
                            )
                        }
                    }
                    section("options", header = str(R.string.choose_route), footer = str(if (model.isBuiltinRouting && !model.hasLiveTraffic) R.string.choose_route_footer_builtin else if (model.isBuiltinRouting) R.string.choose_route_footer_tomtom else R.string.choose_route_footer)) {
                        model.routePreviewCandidates.forEachIndexed { index, candidate ->
                            if (index > 0) SectionDivider()
                            // OpenStreetMap routes never carry traffic; the footer says so once.
                            val showTraffic = candidate.route.provider != "osm" || model.hasLiveTraffic
                            RouteOptionRow(
                                candidate,
                                selected = candidate.id == model.selectedRoutePreviewId,
                                showTraffic = showTraffic,
                                mixText = model.roadMixes[candidate.route.routeId]?.takeIf { model.roundTrip != null }?.let { str(R.string.road_mix_short, Math.round(it.fast * 100).toInt(), Math.round(it.medium * 100).toInt(), Math.round(it.slow * 100).toInt()) },
                            ) {
                                model.selectRoutePreview(candidate.id)
                            }
                        }
                    }
                    if (model.isBuiltinRouting && model.roundTrip != null) {
                        section("road-mix", header = str(R.string.road_mix), footer = str(R.string.road_mix_footer)) {
                            val mix = model.selectedRoadMix
                            if (mix != null) RoadMixView(mix) else Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                Text(str(R.string.road_mix_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    section("downloads") {
                        ActionRow(str(R.string.maps_offline), Icons.Outlined.Map, subtitle = str(R.string.save_route_maps), onClick = actions.openMaps)
                    }
                }

                model.routePreviewFailure != null -> section("failure") {
                    EmptyState(Icons.Default.Warning, str(R.string.cant_plan_route), model.routePreviewFailure.orEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (model.searchLocationStatus == SearchLocationStatus.PERMISSION_DENIED) {
                                TextButton(onClick = actions.requestLocation) { Text(str(R.string.enable_location)) }
                            } else {
                                TextButton(onClick = model::planRoutePreview) { Text(str(R.string.replan)) }
                            }
                        }
                    }
                }
            }
            model.navigationFailure?.let { failure ->
                section("navigation-failure") { FailureMessage(failure) }
            }
        }
    }
}

@Composable
private fun AvoidChip(label: String, selected: Boolean, onChange: (Boolean) -> Unit) {
    FilterChip(
        selected = selected,
        onClick = { onChange(!selected) },
        label = { Text(label) },
        leadingIcon = if (selected) {
            { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
        } else {
            null
        },
    )
}

@Composable
private fun RouteOptionRow(candidate: RoutePreviewCandidate, selected: Boolean, showTraffic: Boolean = true, mixText: String? = null, onClick: () -> Unit) {
    val trafficColor = when (candidate.trafficSummary) {
        TrafficSummary.HEAVY -> MotoColors.Red
        TrafficSummary.PARTIAL -> MotoColors.Orange
        TrafficSummary.CLEAR -> MotoColors.Green
        TrafficSummary.NONE -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("route-option-${candidate.ordinal}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                candidate.title,
                style = MaterialTheme.typography.bodyMedium,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(candidate.durationText, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text(candidate.distanceText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            mixText?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (showTraffic) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Default.DirectionsCar, contentDescription = null, tint = trafficColor, modifier = Modifier.size(16.dp))
                    Text(candidate.trafficSummary.text, style = MaterialTheme.typography.bodyMedium, color = trafficColor)
                }
            }
        }
        Icon(
            if (selected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
            contentDescription = if (selected) str(R.string.selected) else null,
            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
            modifier = Modifier.size(28.dp),
        )
    }
}

@Composable
private fun NavigationActionBar(model: AppModel) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shadowElevation = 4.dp) {
        Button(
            onClick = model::toggleNavigation,
            enabled = model.isNavigationActive || (model.selectedPlace != null && !model.isPlanningRoutePreview),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (model.isNavigationActive) MotoColors.Red else MaterialTheme.colorScheme.primary,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .height(54.dp)
                .testTag("primary-navigation-action"),
        ) {
            if (model.isPlanningRoutePreview) {
                CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
            } else {
                Icon(if (model.isNavigationActive) Icons.Default.Stop else Icons.Default.Navigation, contentDescription = null)
            }
            Spacer(Modifier.width(8.dp))
            Text(model.primaryActionTitle, style = MaterialTheme.typography.titleMedium)
        }
    }
}

// ------------------------------------------------------------- active ride

/** Planned petrol stop, or a search for stations along the route (TomTom key needed). */
private fun LazyListScope.fuelSection(model: AppModel) {
    val stop = model.stopover
    if (stop == null && !(model.canSearchFuel && (model.hasRoutePreview || model.isNavigationActive))) return
    section("fuel", header = str(R.string.fuel), footer = if (stop == null) str(R.string.fuel_footer) else null) {
        when {
            stop != null -> ActionRow(
                str(R.string.fuel_stop_at, stop.stopName),
                Icons.Outlined.LocalGasStation,
                subtitle = str(if (model.stopReached) R.string.fuel_stop_reached else R.string.fuel_stop_planned),
                showChevron = false,
                trailing = {
                    IconButton(onClick = model::removeFuelStop) {
                        Icon(Icons.Default.Close, contentDescription = str(R.string.fuel_remove_stop))
                    }
                },
            )
            model.isSearchingFuel -> Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(str(R.string.fuel_searching), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            model.fuelStops.isNotEmpty() -> {
                val progressM = if (model.isNavigationActive) model.navigation.routeProgressM else 0.0
                model.fuelStops.take(12).forEachIndexed { index, station ->
                    if (index > 0) SectionDivider()
                    ActionRow(
                        station.name,
                        Icons.Outlined.LocalGasStation,
                        subtitle = str(
                            R.string.fuel_station_detail,
                            formatDistance((station.offsetM - progressM).coerceAtLeast(0.0)),
                            ((station.detourS + 30) / 60).coerceAtLeast(0),
                        ) + if (station.address.isNotEmpty()) " · " + station.address else "",
                        onClick = { model.addFuelStop(station) },
                    )
                }
                SectionDivider()
                ActionRow(str(R.string.fuel_hide), Icons.Default.Close, showChevron = false, onClick = model::dismissFuelStops)
            }
            else -> ActionRow(
                str(R.string.fuel_along_route),
                Icons.Outlined.LocalGasStation,
                subtitle = model.fuelFailure,
                onClick = model::searchFuel,
            )
        }
    }
}

/** Single choice: which roads a route (and a round trip) prefers. */
/** One line on the route and round-trip screens; the choice itself lives on its own screen. */
@Composable
private fun RoadStyleLink(model: AppModel, open: () -> Unit) {
    ActionRow(str(R.string.road_style), Icons.Outlined.Route, subtitle = roadStyleSummary(model), onClick = open)
}

internal fun roadStyleSummary(model: AppModel): String {
    val avoid = model.routeAvoidance
    val name = roadStyleName(avoid.roadStyle)
    return if (avoid.roadStyle == RoadStyle.CUSTOM) str(R.string.road_style_custom_summary, name, avoid.custom.motorwayPercent) else name
}

/** The road type choice, with the custom target; on the Road types screen. */
@Composable
internal fun RoadStyleChips(model: AppModel) {
    val avoid = model.routeAvoidance
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).testTag("road-style")) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RoadStyle.entries.forEach { style ->
                AvoidChip(roadStyleName(style), avoid.roadStyle == style) { model.changeRouteAvoidance(avoid.copy(roadStyle = style)) }
            }
        }
        if (avoid.roadStyle == RoadStyle.CUSTOM) {
            // Applied when the finger lifts: every change plans the route again.
            var percent by remember(avoid.custom.motorwayPercent) { mutableFloatStateOf(avoid.custom.motorwayPercent.toFloat()) }
            Text(
                str(R.string.custom_mix_target, percent.toInt()),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp),
            )
            Slider(
                value = percent,
                onValueChange = { percent = (it / 10).toInt() * 10f },
                onValueChangeFinished = { model.changeRouteAvoidance(avoid.copy(custom = CustomRoadMix(percent.toInt()))) },
                valueRange = 0f..100f,
                steps = 9,
                modifier = Modifier.testTag("custom-mix-slider"),
            )
            Text(str(R.string.custom_mix_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private val MIX_SLOW = Color(0xFF34C759)
private val MIX_MEDIUM = Color(0xFFFF9F0A)
private val MIX_FAST = Color(0xFF0A84FF)

/** Green for slow roads, orange for 60–80, blue for 90+; darker the faster within a group. */
private fun limitColor(kph: Int): Color = when {
    kph <= RoadMix.SLOW_MAX_KPH -> if (kph <= 30) Color(0xFF7ED99A) else MIX_SLOW
    kph < RoadMix.FAST_MIN_KPH -> if (kph <= 60) Color(0xFFFFC266) else if (kph <= 70) Color(0xFFFFB03B) else MIX_MEDIUM
    else -> if (kph <= 100) Color(0xFF5AB0FF) else if (kph <= 120) MIX_FAST else Color(0xFF0060C7)
}

/** Bar and legend: how much of the route is on which kind of road. */
@Composable
private fun RoadMixView(mix: RoadMix) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).testTag("road-mix"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(6.dp))) {
            (mix.byLimit.reversed().map { (kph, share) -> share to limitColor(kph) } + (mix.unknown to MaterialTheme.colorScheme.outlineVariant))
                .filter { it.first > 0.004 }
                .forEach { (share, color) -> Box(Modifier.weight(share.toFloat()).fillMaxHeight().background(color)) }
        }
        // Every limit on the route, slowest first; shares under 1 % are left out.
        mix.byLimit.filter { it.second >= 0.01 }.forEach { (kph, share) ->
            RoadMixLegend(limitColor(kph), str(R.string.road_mix_limit, kph), share)
        }
        if (mix.unknown >= 0.02) RoadMixLegend(MaterialTheme.colorScheme.outlineVariant, str(R.string.road_mix_unknown), mix.unknown)
    }
}

@Composable
private fun RoadMixLegend(color: Color, label: String, share: Double) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(color))
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text("${Math.round(share * 100)} %", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}

internal fun roadStyleName(style: RoadStyle): String = str(
    when (style) {
        RoadStyle.FAST -> R.string.road_style_fast
        RoadStyle.MAIN -> R.string.road_style_main
        RoadStyle.QUIET -> R.string.road_style_quiet
        RoadStyle.CUSTOM -> R.string.road_style_custom
    },
)

private val ROUND_TRIP_MINUTES = listOf(60, 90, 120, 180)
private val ROUND_TRIP_DIRECTIONS: List<Pair<Int, Double?>> = listOf(
    R.string.direction_any to null,
    R.string.direction_n to 0.0, R.string.direction_ne to 45.0, R.string.direction_e to 90.0, R.string.direction_se to 135.0,
    R.string.direction_s to 180.0, R.string.direction_sw to 225.0, R.string.direction_w to 270.0, R.string.direction_nw to 315.0,
)

/** "Ride about this long, that way, and come back." */
private fun LazyListScope.roundTripSection(model: AppModel, openRoadTypes: () -> Unit) {
    section("round-trip", header = str(R.string.round_trip), footer = str(R.string.round_trip_footer)) {
        var minutes by rememberSaveable { mutableStateOf(90) }
        var direction by rememberSaveable { mutableStateOf(0) }
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).testTag("round-trip"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(str(R.string.round_trip_duration), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ROUND_TRIP_MINUTES.forEach { value ->
                    AvoidChip(formatDuration(value * 60L), minutes == value) { minutes = value }
                }
            }
            Text(str(R.string.round_trip_direction), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ROUND_TRIP_DIRECTIONS.forEachIndexed { index, (label, _) ->
                    AvoidChip(str(label), direction == index) { direction = index }
                }
            }
        }
        SectionDivider()
        RoadStyleLink(model, openRoadTypes)
        SectionDivider()
        ActionRow(
            str(R.string.round_trip_plan),
            Icons.Outlined.Loop,
            onClick = { model.planRoundTrip(minutes, ROUND_TRIP_DIRECTIONS[direction].second) },
        )
    }
}

@Composable
private fun VoiceGuidanceRow(model: AppModel) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).testTag("voice-guidance"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            if (model.voiceGuidance) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(Modifier.weight(1f)) {
            Text(str(R.string.voice_guidance))
            Text(str(R.string.voice_guidance_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(
            checked = model.voiceGuidance,
            onCheckedChange = model::changeVoiceGuidance,
            modifier = Modifier.semantics { contentDescription = str(R.string.voice_guidance) },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActiveNavigationScreen(model: AppModel, actions: ScreenActions) {
    val nav = model.navigation
    val hasEstimate = nav.stateName in setOf("navigating", "rerouting", "arrived")
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(if (model.isDemoActive) str(R.string.demo_navigation) else str(R.string.navigating)) },
                actions = { RecordingIndicator(model,actions.openCamera); DeviceToolbarButton(model, actions.openDevice) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        bottomBar = { NavigationActionBar(model) },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            item(key = "hero") { RideHero(model) }
            section("destination") {
                ActionRow(
                    title = model.activeDestinationName,
                    icon = Icons.Default.Flag,
                    subtitle = if (model.isDemoActive) str(R.string.demo_destination) else str(R.string.destination),
                    showChevron = false,
                )
                SectionDivider()
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    RideMetric(str(R.string.time_left), if (hasEstimate) model.remainingDurationText else "—", Modifier.weight(1f))
                    RideMetric(str(R.string.distance_left), if (hasEstimate) model.remainingDistanceText else "—", Modifier.weight(1f))
                }
            }
            section("status", header = str(R.string.nav_status)) {
                DeviceSummaryRow(model, actions.openDevice)
                SectionDivider()
                StatusRow(
                    str(R.string.phone_location),
                    Icons.Default.MyLocation,
                    when {
                        model.isDemoActive -> str(R.string.demo_location)
                        nav.hasUsableFix -> str(R.string.acquired)
                        else -> str(R.string.acquiring)
                    },
                    if (nav.hasUsableFix) MotoColors.Green else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SectionDivider()
                StatusRow(
                    // Built-in routes have no traffic feed: this row is just the connection.
                    str(if (model.isBuiltinRouting && !model.hasLiveTraffic) R.string.internet else R.string.traffic),
                    if (model.isBuiltinRouting && !model.hasLiveTraffic) Icons.Outlined.Language else Icons.Default.DirectionsCar,
                    when {
                        model.isDemoActive -> str(R.string.demo_running_short)
                        nav.trafficRequestInFlight -> str(R.string.updating)
                        nav.networkName == "online" -> str(R.string.online)
                        else -> str(R.string.offline)
                    },
                )
                SectionDivider()
                VoiceGuidanceRow(model)
                model.rainText?.let { rain ->
                    SectionDivider()
                    StatusRow(str(R.string.rain_radar), Icons.Outlined.WaterDrop, rain, if (model.rainIsWet) MotoColors.Red else MotoColors.Green)
                }
                model.weatherText?.let { weather ->
                    SectionDivider()
                    StatusRow(str(R.string.weather_along_route), Icons.Outlined.Air, weather, if (model.weatherIsWarning) MotoColors.Orange else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                model.speedCameraText?.let { camera ->
                    SectionDivider()
                    StatusRow(str(R.string.speed_cameras), Icons.Outlined.Speed, camera)
                }
                model.fuelRangeText?.let { range ->
                    SectionDivider()
                    ActionRow(
                        str(R.string.fuel_range),
                        Icons.Outlined.LocalGasStation,
                        subtitle = range,
                        iconTint = if (model.fuelRange.isLow) MotoColors.Red else MaterialTheme.colorScheme.primary,
                        showChevron = false,
                        trailing = { TextButton(onClick = model::filledUp) { Text(str(R.string.fuel_filled_up)) } },
                    )
                }
                SectionDivider()
                StatusRow(str(R.string.surrounding_map), Icons.Outlined.Map, model.surroundingMap.statusText)
                SectionDivider()
                ActionRow(str(R.string.manage_offline_maps), Icons.Outlined.TravelExplore, onClick = actions.openMaps)
            }
            fuelSection(model)
            if (model.isDemoActive) {
                section("demo", footer = str(R.string.demo_road_data_footer)) {
                    ActionRow(str(R.string.demo_simulated), Icons.Default.Info, showChevron = false)
                }
            }
        }
    }
}

@Composable
private fun RideHero(model: AppModel) {
    val nav = model.navigation
    val failure = model.navigationFailure
    val title = when {
        failure != null -> str(R.string.nav_needs_attention)
        nav.stateName == "acquiring" -> str(R.string.getting_location)
        nav.stateName == "planning" -> str(R.string.planning_route)
        nav.stateName == "rerouting" -> str(R.string.rerouting)
        nav.stateName == "arrived" -> str(R.string.arrived)
        nav.stateName == "navigating" -> if (model.isDemoActive) str(R.string.demo_in_progress) else str(R.string.navigating_now)
        else -> str(R.string.ready_to_go)
    }
    val detail = when {
        failure != null -> failure
        nav.stateName == "navigating" && model.isDemoActive -> str(R.string.demo_preview_hint)
        nav.stateName == "navigating" -> if (model.deviceReady) str(R.string.nav_display_connected_hint) else str(R.string.nav_display_waiting_hint)
        else -> model.phaseDetail
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (nav.stateName == "navigating" && nav.hasNextManeuver && failure == null) {
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    ManeuverBadge(nav.maneuverTypeName)
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(formatDistance(nav.distanceToManeuverM), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            nav.instructionText.ifEmpty { nav.roadName },
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (nav.roadName.isNotEmpty() && nav.instructionText.isNotEmpty()) {
                            Text(nav.roadName, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        } else {
            Box(
                Modifier.size(76.dp).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.1f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (nav.stateName in setOf("acquiring", "planning", "rerouting") && failure == null) {
                    CircularProgressIndicator(Modifier.size(36.dp), strokeWidth = 3.dp)
                } else {
                    Icon(
                        when {
                            failure != null -> Icons.Default.Warning
                            nav.stateName == "arrived" -> Icons.Default.Flag
                            else -> Icons.Default.Navigation
                        },
                        contentDescription = null,
                        tint = if (failure == null) MaterialTheme.colorScheme.primary else MotoColors.Orange,
                        modifier = Modifier.size(36.dp),
                    )
                }
            }
        }
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (model.isDemoActive && nav.stateName == "navigating") {
            Text(JinanDemoFixture.ROAD_ATTRIBUTION, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun RideMetric(title: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(value, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Text(title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun FailureMessage(message: String) {
    ActionRow(message, Icons.Default.Warning, iconTint = MotoColors.Orange, showChevron = false)
}

// ------------------------------------------------------------- device summary

@Composable
fun DeviceToolbarButton(model: AppModel, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.testTag("device-details-button")) {
        Box {
            Icon(Icons.AutoMirrored.Outlined.BluetoothSearching, contentDescription = str(R.string.my_display_status, deviceStatusText(model.device)))
            if (model.deviceReady) {
                Box(Modifier.size(8.dp).background(MotoColors.Green, CircleShape).align(Alignment.TopEnd))
            }
        }
    }
}

@Composable
fun DeviceSummaryRow(model: AppModel, onClick: () -> Unit) {
    ActionRow(
        title = str(R.string.my_display),
        icon = Icons.AutoMirrored.Outlined.BluetoothSearching,
        subtitle = deviceStatusText(model.device),
        trailing = {
            if (model.deviceReady) {
                Icon(Icons.Default.CheckCircle, contentDescription = null, tint = MotoColors.Green, modifier = Modifier.padding(end = 4.dp))
            }
        },
        onClick = onClick,
    )
}

fun deviceStatusText(device: BleDeviceSnapshot): String = when (val connection = device.connection) {
    is BleDeviceSnapshot.Connection.Connected -> if (device.isReady) str(R.string.connected) else str(R.string.preparing)
    BleDeviceSnapshot.Connection.Scanning -> str(R.string.finding_display)
    is BleDeviceSnapshot.Connection.Connecting -> connection.detail ?: str(R.string.cam_connecting)
    is BleDeviceSnapshot.Connection.Failed -> str(R.string.connection_failed)
    BleDeviceSnapshot.Connection.BluetoothUnavailable -> str(R.string.bt_unavailable)
    BleDeviceSnapshot.Connection.PermissionRequired -> str(R.string.bt_permission_needed)
    BleDeviceSnapshot.Connection.Idle -> str(R.string.not_connected)
}
