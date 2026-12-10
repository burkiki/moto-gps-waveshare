package top.maler.motogps.ui

import top.maler.motogps.R
import top.maler.motogps.gateway.GatewayConfiguration
import top.maler.motogps.core.str
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.automirrored.outlined.BluetoothSearching
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import top.maler.motogps.app.AppModel
import top.maler.motogps.ble.BleDeviceSnapshot
import top.maler.motogps.location.SearchLocationStatus
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.LocalGasStation
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.runtime.LaunchedEffect
import java.text.DateFormat
import java.util.Date
import top.maler.motogps.nav.Ride
import top.maler.motogps.nav.formatDistance
import top.maler.motogps.nav.formatDuration

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScaffold(
    title: String,
    onBack: () -> Unit,
    actions: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = str(R.string.back)) }
                },
                actions = { actions() },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        content = content,
    )
}

// ------------------------------------------------------------- round screen

class DeviceActions(
    val requestBluetooth: () -> Unit,
    val openBluetoothSettings: () -> Unit,
    val requestLocation: () -> Unit,
    val openNotificationAccess: () -> Unit,
)

@Composable
fun DeviceScreen(model: AppModel, actions: DeviceActions, onBack: () -> Unit) {
    val device = model.device
    val name = when (val c = device.connection) {
        is BleDeviceSnapshot.Connection.Connected -> c.name
        is BleDeviceSnapshot.Connection.Connecting -> c.name
        else -> "Glimpse"
    }
    val detail = when (val c = device.connection) {
        is BleDeviceSnapshot.Connection.Connected ->
            if (device.isReady) str(R.string.display_ready_hint) else str(R.string.display_preparing_hint)
        is BleDeviceSnapshot.Connection.Failed ->
            if (c.message in selfExplanatoryFailures()) c.message else str(R.string.display_failed_hint, c.message)
        BleDeviceSnapshot.Connection.BluetoothUnavailable -> str(R.string.enable_phone_bt)
        BleDeviceSnapshot.Connection.PermissionRequired -> str(R.string.allow_nearby_devices_hint)
        BleDeviceSnapshot.Connection.Scanning -> str(R.string.place_display_near)
        is BleDeviceSnapshot.Connection.Connecting -> c.detail ?: str(R.string.place_display_near)
        BleDeviceSnapshot.Connection.Idle -> str(R.string.connect_display_hint)
    }
    val connectionActionTitle = when (device.connection) {
        is BleDeviceSnapshot.Connection.Connected -> str(R.string.disconnect)
        BleDeviceSnapshot.Connection.Scanning -> str(R.string.stop_searching)
        is BleDeviceSnapshot.Connection.Connecting -> str(R.string.cancel_connecting)
        is BleDeviceSnapshot.Connection.Failed -> str(R.string.reconnect)
        else -> str(R.string.connect_display)
    }
    DetailScaffold(str(R.string.my_display), onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize().testTag("device-details-sheet"), contentPadding = padding) {
            item(key = "header") {
                Column(
                    Modifier.fillMaxWidth().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(Icons.AutoMirrored.Outlined.BluetoothSearching, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(64.dp))
                    Text(name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
            }
            section("connection", footer = str(R.string.connection_footer)) {
                StatusRow(
                    str(R.string.connection_status),
                    Icons.Default.Bluetooth,
                    deviceStatusText(device),
                    if (device.isReady) MotoColors.Green else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SectionDivider()
                when (device.connection) {
                    BleDeviceSnapshot.Connection.PermissionRequired ->
                        ActionRow(str(R.string.allow_nearby_devices), Icons.Default.Bluetooth, onClick = actions.requestBluetooth)
                    BleDeviceSnapshot.Connection.BluetoothUnavailable ->
                        ActionRow(str(R.string.open_bt_settings), Icons.Outlined.Settings, onClick = actions.openBluetoothSettings)
                    else -> ActionRow(connectionActionTitle, Icons.Default.Bluetooth, showChevron = false, onClick = model::toggleDeviceConnection)
                }
            }
            section("brightness",header=str(R.string.screen_brightness),footer=when {
                !device.isReady -> str(R.string.sync_after_connect)
                !device.supportsSettings -> str(R.string.update_fw_brightness)
                else -> null
            }) {
                Column(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=10.dp)) {
                    var slider by remember(model.brightness) { mutableStateOf(model.brightness.toFloat()) }
                    Text("${slider.toInt()}%")
                    androidx.compose.material3.Slider(value=slider, onValueChange={ slider=it },
                        onValueChangeFinished={ model.changeBrightness(slider.toInt()) }, valueRange=1f..100f,
                        modifier=Modifier.semantics { contentDescription=str(R.string.display_brightness) })
                }
            }
            section("display-pages", header = str(R.string.display_pages), footer =
                str(R.string.display_pages_footer) + when {
                    !device.isReady -> str(R.string.auto_sync_after_connect)
                    !device.supportsDisplayPageOrder -> str(R.string.update_fw_pages)
                    else -> ""
                }) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(str(R.string.navigation))
                    Text(str(R.string.fixed_page_1), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                model.displayPages.forEachIndexed { index, entry ->
                    SectionDivider()
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(entry.page.title, Modifier.weight(1f))
                        Switch(checked = entry.visible, onCheckedChange = { model.setDisplayPage(entry.page, it) },
                            modifier = Modifier.semantics { contentDescription = entry.page.title })
                        IconButton(onClick = { model.moveDisplayPage(entry.page, -1) }, enabled = index > 0) {
                            Icon(Icons.Default.ArrowUpward, contentDescription = str(R.string.move_up, entry.page.title))
                        }
                        IconButton(onClick = { model.moveDisplayPage(entry.page, 1) }, enabled = index < model.displayPages.lastIndex) {
                            Icon(Icons.Default.ArrowDownward, contentDescription = str(R.string.move_down, entry.page.title))
                        }
                    }
                }
            }
            section(
                "forget",
                footer = str(R.string.forget_footer),
            ) {
                ActionRow(str(R.string.forget_display), Icons.Outlined.LinkOff, showChevron = false, onClick = model::forgetDevice)
            }
            section("location", header = str(R.string.location)) {
                StatusRow(
                    str(R.string.search_location),
                    Icons.Default.MyLocation,
                    when (model.searchLocationStatus) {
                        SearchLocationStatus.AVAILABLE -> str(R.string.acquired)
                        SearchLocationStatus.PREPARING -> str(R.string.acquiring)
                        SearchLocationStatus.PERMISSION_DENIED -> str(R.string.not_authorized)
                        SearchLocationStatus.UNAVAILABLE -> str(R.string.temporarily_unavailable)
                    },
                )
                if (model.searchLocationStatus == SearchLocationStatus.PERMISSION_DENIED) {
                    SectionDivider()
                    ActionRow(str(R.string.enable_location), Icons.Outlined.Settings, onClick = actions.requestLocation)
                }
            }
            section(
                "music",
                header = str(R.string.music_control),
                footer = str(R.string.music_control_footer),
            ) {
                StatusRow(
                    str(R.string.display_controls_music),
                    Icons.Default.MusicNote,
                    if (model.hasMediaAccess) str(R.string.enabled) else str(R.string.disabled),
                    if (model.hasMediaAccess) MotoColors.Green else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SectionDivider()
                ActionRow(if (model.hasMediaAccess) str(R.string.manage_notification_access) else str(R.string.enable_music_control), Icons.Outlined.Settings, onClick = actions.openNotificationAccess)
            }
        }
    }
}

// ------------------------------------------------------------- gateway

@Composable
fun GatewaySettingsScreen(model: AppModel, onBack: () -> Unit) {
    var address by remember { mutableStateOf(if (model.isGatewayConfigured && !model.isBuiltinRouting) model.gatewayBaseUrl.orEmpty() else "") }
    var message by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    var checkJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()

    fun save(target: String = address) {
        checkJob?.cancel()
        checking = false
        scope.launch {
            try {
                model.saveGatewayAddress(target)
                onBack()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                message = error.message
            }
        }
    }

    DetailScaffold(
        str(R.string.gateway_settings),
        onBack = { if (!model.isUpdatingGateway) onBack() },
        actions = {
            TextButton(
                onClick = { save() },
                enabled = !model.isNavigationActive && !model.isUpdatingGateway && address.isNotBlank(),
                modifier = Modifier.testTag("gateway-save-button"),
            ) { Text(str(R.string.save)) }
        },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = padding) {
            section("route-service", header = str(R.string.route_service), footer = str(R.string.builtin_routing_footer)) {
                ActionRow(
                    str(R.string.builtin_routing),
                    Icons.Outlined.Language,
                    subtitle = if (model.isBuiltinRouting) str(R.string.builtin_in_use) else null,
                    enabled = !model.isNavigationActive && !model.isUpdatingGateway && !model.isBuiltinRouting,
                    showChevron = false,
                    onClick = { save(GatewayConfiguration.BUILTIN_OSM) },
                )
            }
            if (model.isBuiltinRouting) {
                section("tomtom", header = str(R.string.live_traffic), footer = model.tomTomKeyMessage ?: str(R.string.tomtom_footer)) {
                    var key by remember { mutableStateOf(model.tomTomKey) }
                    OutlinedTextField(
                        value = key,
                        onValueChange = { key = it.trim() },
                        placeholder = { Text(str(R.string.tomtom_key_placeholder)) },
                        singleLine = true,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().padding(12.dp).testTag("tomtom-key-field"),
                    )
                    SectionDivider()
                    ActionRow(
                        str(if (key.isBlank()) R.string.tomtom_remove else R.string.tomtom_save),
                        Icons.Outlined.Language,
                        enabled = !model.isCheckingTomTomKey && key != model.tomTomKey,
                        showChevron = false,
                        onClick = { model.saveTomTomKey(key) },
                    )
                }
            }
            if (model.isBuiltinRouting) {
                section("ride-aids", header = str(R.string.ride_aids), footer = str(R.string.ride_aids_footer)) {
                    var range by remember { mutableStateOf(model.fuelRange.tankRangeKm.takeIf { it > 0 }?.toString().orEmpty()) }
                    OutlinedTextField(
                        value = range,
                        onValueChange = { value ->
                            range = value.filter(Char::isDigit).take(4)
                            model.changeTankRange(range.toIntOrNull() ?: 0)
                        },
                        label = { Text(str(R.string.tank_range_km)) },
                        placeholder = { Text(str(R.string.tank_range_placeholder)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().padding(12.dp).testTag("tank-range-field"),
                    )
                    SectionDivider()
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Icon(Icons.Outlined.Speed, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            Text(str(R.string.speed_cameras))
                            Text(str(R.string.speed_cameras_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = model.speedCameraWarnings,
                            onCheckedChange = model::changeSpeedCameraWarnings,
                            modifier = Modifier.semantics { contentDescription = str(R.string.speed_cameras) },
                        )
                    }
                }
            }
            section("address", header = str(R.string.gateway_address), footer = str(R.string.gateway_address_footer)) {
                OutlinedTextField(
                    value = address,
                    onValueChange = {
                        address = it
                        checkJob?.cancel()
                        checking = false
                        message = null
                    },
                    placeholder = { Text(str(R.string.gateway_placeholder)) },
                    enabled = !model.isUpdatingGateway,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth().padding(12.dp).testTag("gateway-address-field"),
                )
            }
            section("check", footer = str(R.string.gateway_check_footer)) {
                ActionRow(
                    str(R.string.test_connection),
                    Icons.Outlined.Language,
                    enabled = !checking && !model.isUpdatingGateway && address.isNotBlank(),
                    showChevron = false,
                    trailing = { if (checking) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) },
                    onClick = {
                        checkJob?.cancel()
                        message = null
                        checking = true
                        checkJob = scope.launch {
                            message = try {
                                model.checkGateway(address)
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                error.message
                            }
                            checking = false
                        }
                    },
                )
                message?.let {
                    SectionDivider()
                    BodyText(it, Modifier.testTag("gateway-status-message"))
                }
            }
            section("notes") {
                BodyText(str(R.string.gateway_save_hint))
                SectionDivider()
                BodyText(str(R.string.gateway_trust_hint))
            }
            if (model.isNavigationActive) {
                section("navigation-active") { BodyText(str(R.string.end_nav_before_gateway)) }
            }
        }
    }
}

// ------------------------------------------------------------- road types

/** Which roads routes and round trips prefer, and what the percentages mean. */
@Composable
fun RoadTypesScreen(model: AppModel, onBack: () -> Unit) {
    DetailScaffold(str(R.string.road_types_menu), onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            section("road-type", header = str(R.string.road_style), footer = str(R.string.road_types_footer)) {
                RoadStyleChips(model)
            }
            section("explained", header = str(R.string.road_types_explained)) {
                BodyText(str(R.string.road_style_info_1))
                SectionDivider()
                BodyText(str(R.string.road_style_info_2))
                SectionDivider()
                BodyText(str(R.string.road_style_info_3))
            }
        }
    }
}

// ------------------------------------------------------------- ride log

@Composable
fun RidesScreen(model: AppModel, onExport: (Ride) -> Unit, onBack: () -> Unit) {
    LaunchedEffect(Unit) { model.loadRides() }
    DetailScaffold(str(R.string.ride_log), onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            if (model.rides.isEmpty()) {
                section("empty") { BodyText(str(R.string.ride_log_empty)) }
            }
            model.rides.forEach { ride ->
                section("ride-${ride.id}") {
                    val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ride.startedAtMs))
                    ActionRow(ride.name, Icons.Outlined.Timeline, subtitle = date, showChevron = false)
                    SectionDivider()
                    BodyText(
                        str(
                            R.string.ride_summary,
                            formatDistance(ride.distanceM),
                            formatDuration(ride.movingS),
                            ride.averageMovingKph.toInt(),
                            ride.maxSpeedKph.toInt(),
                        ),
                    )
                    SectionDivider()
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { onExport(ride) }) {
                            Icon(Icons.Outlined.FileDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(" " + str(R.string.gpx_export))
                        }
                        TextButton(onClick = { model.deleteRide(ride) }) {
                            Icon(Icons.Outlined.DeleteOutline, contentDescription = null, tint = MotoColors.Red, modifier = Modifier.size(18.dp))
                            Text(" " + str(R.string.delete), color = MotoColors.Red)
                        }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------- data use

@Composable
fun DataUseScreen(builtinRouting: Boolean, liveTraffic: Boolean = false, onBack: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    DetailScaffold(str(R.string.privacy_data), onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            section("location", header = str(R.string.location_and_routes)) {
                BodyText(str(if (builtinRouting) R.string.privacy_location_builtin else R.string.privacy_location_1))
                if (builtinRouting) {
                    SectionDivider()
                    BodyText(str(R.string.privacy_weather_traffic) + if (liveTraffic) " " + str(R.string.privacy_tomtom) else "")
                    SectionDivider()
                    BodyText(str(R.string.privacy_open_meteo_overpass))
                    SectionDivider()
                    BodyText(str(R.string.privacy_ride_log))
                }
                SectionDivider()
                BodyText(str(R.string.privacy_location_2))
            }
            section("bluetooth", header = str(R.string.bluetooth_and_music)) {
                BodyText(str(R.string.privacy_bt_1))
                SectionDivider()
                BodyText(str(R.string.privacy_bt_2))
            }
            section("storage", header = str(R.string.storage_cleanup)) {
                BodyText(str(R.string.privacy_storage_1))
                SectionDivider()
                BodyText(str(R.string.privacy_storage_2))
            }
            section("third-party", header = str(R.string.third_party_services), footer = str(R.string.third_party_footer)) {
                ActionRow(str(R.string.amap_privacy), onClick = { uriHandler.openUri("https://lbs.amap.com/home/privacy/") })
                SectionDivider()
                ActionRow(str(R.string.osm_license), onClick = { uriHandler.openUri("https://www.openstreetmap.org/copyright") })
                SectionDivider()
                ActionRow(str(R.string.protomaps_data), onClick = { uriHandler.openUri("https://protomaps.com") })
            }
        }
    }
}

@Composable
fun DeleteIcon() = Icon(Icons.Outlined.DeleteOutline, contentDescription = str(R.string.delete), tint = MotoColors.Red)

/** Failure messages that already tell the rider what to do. */
private fun selfExplanatoryFailures(): Set<String> = setOf(
    str(R.string.ble_encryption_required),
    str(R.string.ble_pair_incomplete),
    str(R.string.ble_pair_failed),
    str(R.string.ble_tap_pair),
)
