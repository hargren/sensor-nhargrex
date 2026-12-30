@file:OptIn(ExperimentalMaterial3Api::class)

package com.nhargrex.sensor.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nhargrex.sensor.PiStatus
import com.nhargrex.sensor.R
import com.nhargrex.sensor.Screen
import com.nhargrex.sensor.SensorViewModel
import com.nhargrex.sensor.Site
import com.nhargrex.sensor.UiState
import com.nhargrex.sensor.data.Board
import com.nhargrex.sensor.data.Clip
import com.nhargrex.sensor.data.Device
import com.nhargrex.sensor.data.HourSummary
import com.nhargrex.sensor.data.defaultName
import kotlinx.coroutines.launch

/** The whole app: a top bar with back and the account menu, and the current screen. */
@Composable
fun SensorAppScreen(vm: SensorViewModel, onSignIn: () -> Unit, onPlayClip: (String) -> Unit) {
    val ui by vm.ui.collectAsState()
    val screen = vm.backStack.last()
    BackHandler(enabled = vm.backStack.size > 1) { vm.back() }

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(ui.message) {
        ui.message?.let {
            snackbar.showSnackbar(it)
            vm.message(null)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(titleOf(screen, ui), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    if (vm.backStack.size > 1) {
                        IconButton(onClick = { vm.back() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                actions = {
                    AccountMenu(ui, onSignIn, onSignOut = { vm.signOut() }, onSharing = { vm.open(Screen.Sharing) })
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.primary,
                ),
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            val site = when (screen) {
                is Screen.Location -> ui.site(screen.owner)
                is Screen.Sensor -> ui.site(screen.owner)
                is Screen.Pi -> ui.site(screen.owner)
                else -> null
            }
            when {
                !ui.signedIn -> SignedOut(onSignIn)
                screen is Screen.Home -> HomeScreen(ui, onRefresh = { vm.refresh(force = true) }, onOpen = vm::open)
                screen is Screen.Sharing -> SharingScreen(ui, vm)
                site == null -> Message("These sensors are no longer shared with you.")
                screen is Screen.Location -> LocationScreen(site, screen.id, vm, onOpen = vm::open, onPlayClip)
                screen is Screen.Sensor -> SensorScreen(site, screen.id, vm, onPlayClip)
                screen is Screen.Pi -> PiScreen(site, onRefresh = { vm.refresh(force = true) }, onReboot = { vm.reboot(site.owner) }, onShutdown = { vm.shutdown(site.owner) })
            }
        }
    }
}

/** The top bar's title. With sensors shared from others, a shared site's screens say whose they are. */
@Composable
private fun titleOf(screen: Screen, ui: UiState): String {
    fun whose(owner: String, title: String) =
        ui.site(owner)?.takeIf { !it.mine }?.let { "${it.name} · $title" } ?: title
    return when (screen) {
        is Screen.Home -> stringResource(R.string.app_name)
        is Screen.Sharing -> "Sharing"
        is Screen.Location -> whose(screen.owner, ui.site(screen.owner)?.place(screen.id)?.name ?: "")
        is Screen.Sensor -> ui.site(screen.owner)?.let { site ->
            site.devices.firstOrNull { it.id == screen.id }
                ?.let { whose(screen.owner, "${site.place(it.location).name} · ${it.name}") }
        } ?: ""
        is Screen.Pi -> whose(screen.owner, ui.site(screen.owner)?.hub?.name ?: "Hub")
    }
}

@Composable
private fun AccountMenu(ui: UiState, onSignIn: () -> Unit, onSignOut: () -> Unit, onSharing: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Menu") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (ui.signedIn) {
                DropdownMenuItem(text = { Text(ui.email) }, onClick = {}, enabled = false)
                DropdownMenuItem(text = { Text("Sharing") }, onClick = { open = false; onSharing() })
                DropdownMenuItem(text = { Text("Sign out") }, onClick = { open = false; onSignOut() })
            } else {
                DropdownMenuItem(text = { Text("Sign in") }, onClick = { open = false; onSignIn() })
            }
        }
    }
}

@Composable
private fun SignedOut(onSignIn: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Sign in to see your sensors.", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(16.dp))
        Button(onClick = onSignIn) { Text("Sign in") }
    }
}

// ----- Home: each site's System (Pi) card and one card per location, no readings. With sensors
// shared from others, each site gets a heading.

@Composable
private fun HomeScreen(ui: UiState, onRefresh: () -> Unit, onOpen: (Screen) -> Unit) {
    PullToRefreshBox(isRefreshing = ui.refreshing, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(1), // full-width cards, one above the other
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            for (site in ui.sites) {
                if (ui.sites.size > 1) {
                    item(key = "heading-${site.owner}") {
                        Text(
                            site.name,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                        )
                    }
                }
                item(key = "system-${site.owner}") {
                    Tile(Icons.Filled.Memory, "System", listOf(piLook(site))) { onOpen(Screen.Pi(site.owner)) }
                }
                items(site.places, key = { "${site.owner}-${it.id}" }) { place ->
                    // how many of its sensors are online and offline, and any alert as an icon by its name
                    val devices = site.devicesAt(place.id)
                    Tile(placeIcon(place), place.name, placeLooks(devices), placeAlerts(devices)) {
                        onOpen(Screen.Location(site.owner, place.id))
                    }
                }
            }
        }
    }
}

private fun piLook(site: Site): Look = when (site.piStatus) {
    PiStatus.Online -> Look("Hub online", OK)
    PiStatus.Checking -> Look("Checking…", UNKNOWN)
    PiStatus.NotResponding -> Look("Hub not responding", BAD)
    PiStatus.NoConnection -> Look("No connection (phone offline?)", WARN)
    PiStatus.Unknown -> Look("Pull down to check", UNKNOWN)
}

/** A home-screen card: an icon, a title, a status line each (a coloured dot and text), then a line
 *  for each active alert (a thermometer, red too hot or blue too cold, and the temperature). At
 *  least 96 dp high, taller when there are more lines. */
@Composable
private fun Tile(
    icon: ImageVector,
    title: String,
    statuses: List<Look>,
    alerts: List<ActiveAlert> = emptyList(),
    onClick: () -> Unit,
) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
        shape = RoundedCornerShape(16.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 96.dp).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp))
            Spacer(Modifier.width(20.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                for (look in statuses) StatusLine(look)
                for (a in alerts) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Filled.Thermostat,
                            contentDescription = if (a.hot) "Too hot" else "Too cold",
                            tint = if (a.hot) BAD else COLD,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(a.temp, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusLine(look: Look, extra: String? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(look.color))
        Spacer(Modifier.width(6.dp))
        Text(
            if (extra.isNullOrEmpty()) look.text else "${look.text} · $extra",
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun Message(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}

// ----- A location: its sensors as cards with their readings

@Composable
private fun LocationScreen(
    site: Site,
    id: String,
    vm: SensorViewModel,
    onOpen: (Screen) -> Unit,
    onPlayClip: (String) -> Unit,
) {
    val devices = site.devicesAt(id)
    if (devices.isEmpty()) {
        Message("No sensors are reporting here yet.")
        return
    }
    LazyColumn(
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(devices, key = { it.id }) { d ->
            DeviceCard(d, onClick = { onOpen(Screen.Sensor(site.owner, d.id)) }) {
                // the camera's clips are only for its owner
                if (isCamera(d) && site.mine) CameraControls(d, vm, onPlayClip)
            }
        }
    }
}

/** The camera's last clip and its Play (the newest clip) and Record (a new 10 s clip) buttons. */
@Composable
private fun CameraControls(d: Device, vm: SensorViewModel, onPlayClip: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var opening by remember { mutableStateOf(false) }
    var recordingAsked by remember { mutableStateOf(false) }
    var sawRecording by remember { mutableStateOf(false) }
    val recordingNow = isRecording(d)
    LaunchedEffect(recordingNow) {
        if (recordingAsked && recordingNow) sawRecording = true
    }
    val progress = when {
        recordingAsked && recordingNow -> "Recording…"
        recordingAsked && sawRecording -> "Uploading…"
        recordingAsked -> "Asking the hub…"
        opening -> "Getting the clip…"
        recordingNow -> "Recording…"
        else -> null
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            progress ?: (d.lastClip?.time?.let { "Last clip ${clock(it)}" } ?: "No clips yet"),
            style = MaterialTheme.typography.bodyLarge,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = {
                    scope.launch {
                        opening = true
                        val url = vm.latestClipUrl(d)
                        opening = false
                        url?.let(onPlayClip)
                    }
                },
                enabled = progress == null,
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Play")
            }
            OutlinedButton(
                onClick = {
                    scope.launch {
                        recordingAsked = true
                        sawRecording = false
                        val url = vm.recordClip(d)
                        recordingAsked = false
                        url?.let(onPlayClip)
                    }
                },
                enabled = progress == null,
            ) {
                Icon(Icons.Filled.FiberManualRecord, contentDescription = null, tint = BAD)
                Spacer(Modifier.width(6.dp))
                Text("Record 10 s")
            }
        }
    }
}

@Composable
private fun DeviceCard(d: Device, onClick: () -> Unit, extra: @Composable () -> Unit = {}) {
    val valueColor =
        if (d.status == "ok") MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(deviceIcon(d), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text(d.name, style = MaterialTheme.typography.titleMedium)
            }
            if (isDoor(d)) {
                Text(doorText(d), style = MaterialTheme.typography.headlineMedium, color = valueColor)
                d.changed["open"]?.let { Text("since ${clock(it)}", style = MaterialTheme.typography.bodyMedium) }
            }
            val shown = shownReadings(d.readings)
            if (shown.isNotEmpty()) {
                val (key, value) = shown.first()
                Text(formatReading(key, value), style = MaterialTheme.typography.headlineMedium, color = valueColor)
                if (shown.size > 1) {
                    Text(
                        shown.drop(1).joinToString("   ") { (k, v) -> readingText(d, k, v) },
                        style = MaterialTheme.typography.bodyLarge,
                        color = valueColor,
                    )
                }
                HighsLows(d)
                pressureTrend(d)?.takeIf { it.change != null }?.let {
                    Text(pressureTrendText(it), style = MaterialTheme.typography.bodySmall)
                }
            }
            AlertLine(d)
            extra()
            Spacer(Modifier.height(4.dp))
            StatusLine(deviceLook(d), statusExtra(d))
        }
    }
}

/** A sensor's active alert: a thermometer (red too hot, blue too cold) and the threshold it's beyond. */
@Composable
private fun AlertLine(d: Device) {
    val a = d.alert ?: return
    val hot = a.state == "high"
    if (!hot && a.state != "low") return
    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Filled.Thermostat,
            contentDescription = if (hot) "Too hot" else "Too cold",
            tint = if (hot) BAD else COLD,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(4.dp))
        Text(if (hot) "above ${degrees(a.highF)}" else "below ${degrees(a.lowF)}", style = MaterialTheme.typography.bodyLarge)
    }
}

/** The last 24 hours' highs (↑) and lows (↓): a column per reading, its icon beside its high over its
 *  low. Each column is as wide as its values, which never break across lines; with large text, the
 *  columns that don't fit go on to a second line. Nothing for a door or camera. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HighsLows(d: Device) {
    val items = highsLows(d)
    if (items.isEmpty()) return
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val style = MaterialTheme.typography.bodyLarge
    Row(Modifier.padding(top = 8.dp).fillMaxWidth()) {
        // The arrows, in the same text style as the values so their lines match up at any text size
        Column {
            Text("↑", style = style, color = muted, modifier = Modifier.semantics { contentDescription = "24-hour highs" })
            Text("↓", style = style, color = muted, modifier = Modifier.semantics { contentDescription = "24-hour lows" })
        }
        Spacer(Modifier.width(12.dp))
        FlowRow(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for ((key, range) in items) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        readingIcon(key),
                        contentDescription = readingFormat(key).label,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(4.dp))
                    Column {
                        Text(formatCompact(key, range.high), style = style, maxLines = 1, softWrap = false)
                        Text(formatCompact(key, range.low), style = style, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

/** A reading for display; the pressure gets its trend arrow (a dash for the first 3 hours). */
private fun readingText(d: Device, key: String, value: Double): String =
    if (key == "pressure_hpa") pressureWithArrow(d) ?: formatReading(key, value) else formatReading(key, value)

/** "5 min ago" when all is well, otherwise what's wrong. */
private fun statusExtra(d: Device): String =
    if (d.status == "ok") ago(d.readingTime) else d.statusDetail.ifEmpty { "since ${clock(d.statusSince)}" }

// ----- A sensor: its readings, hourly charts, clips (door) and board

private data class ChartSpec(
    val key: String,
    val title: String,
    val scale: Double = 1.0,
    val range: ClosedFloatingPointRange<Double>? = null,
    val step: Double = 1.0,
)

private fun chartSpecs(d: Device): List<ChartSpec> = buildList {
    if (isDoor(d)) add(ChartSpec("open", "Open (% of each hour)", 100.0, 0.0..100.0))
    for ((key, _) in shownReadings(d.readings)) {
        val f = readingFormat(key)
        add(ChartSpec(key, if (f.unit.isEmpty()) f.label else "${f.label} (${f.unit})", f.scale, step = f.chartStep))
    }
}

private val RANGES = listOf(24 to "24 h", 7 * 24 to "7 days", 30 * 24 to "30 days")

@Composable
private fun SensorScreen(site: Site, id: String, vm: SensorViewModel, onPlayClip: (String) -> Unit) {
    val d = site.devices.firstOrNull { it.id == id }
    if (d == null) {
        Message("This sensor isn't reporting any more.")
        return
    }
    val charts = chartSpecs(d)
    var hoursBack by rememberSaveable(site.owner, id) { mutableStateOf(24) }
    var history by remember(site.owner, id) { mutableStateOf<List<HourSummary>?>(null) }
    LaunchedEffect(site.owner, id, hoursBack, charts.isEmpty()) {
        if (charts.isEmpty()) return@LaunchedEffect // the camera: nothing to chart
        history = null
        history = try {
            vm.hourly(site.owner, id, hoursBack)
        } catch (e: Exception) {
            emptyList()
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Section("Now") {
            StatusLine(deviceLook(d), if (d.status == "ok") "reading at ${clock(d.readingTime)}" else d.statusDetail)
            if (d.status != "ok") Text("since ${clock(d.statusSince)}", style = MaterialTheme.typography.bodySmall)
            if (isDoor(d)) {
                LabelValue("Door", doorText(d) + (d.changed["open"]?.let { " since ${clock(it)}" } ?: ""))
            }
            for ((key, value) in shownReadings(d.readings)) LabelValue(readingFormat(key).label, readingText(d, key, value))
            HighsLows(d)
            pressureTrend(d)?.let { Text(pressureTrendText(it), style = MaterialTheme.typography.bodySmall) }
            if (isCamera(d) && site.mine) CameraControls(d, vm, onPlayClip)
        }

        if (d.alert != null) AlertsSection(site.owner, d, vm)

        if (charts.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("History", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((hours, label) in RANGES) {
                        FilterChip(selected = hoursBack == hours, onClick = { hoursBack = hours }, label = { Text(label) })
                    }
                }
                val h = history
                if (h == null) {
                    CircularProgressIndicator()
                } else {
                    for (spec in charts) HourlyChart(h, spec.key, spec.title, spec.scale, spec.range, spec.step)
                }
            }
        }

        if (isCamera(d) && site.mine) Clips(vm, onPlayClip)
        BoardSection(d, site.hub?.boards?.get(d.board))
    }
}

/** A temperature sensor's alerts: the thresholds, whether it's beyond one now, and a form to change
 *  them (for the owner and the people it's shared with) or go back to the Pi's defaults. The Pi
 *  picks up a change within seconds and reports the thresholds back, which refills the form. */
@Composable
private fun AlertsSection(owner: String, d: Device, vm: SensorViewModel) {
    val a = d.alert ?: return
    var low by rememberSaveable(d.id, a.lowF) { mutableStateOf(plainNumber(a.lowF)) }
    var high by rememberSaveable(d.id, a.highF) { mutableStateOf(plainNumber(a.highF)) }
    val lowF = low.trim().toDoubleOrNull()?.takeIf { it in ALERT_LIMITS }
    val highF = high.trim().toDoubleOrNull()?.takeIf { it in ALERT_LIMITS }
    val valid = lowF != null && highF != null && lowF < highF
    val changed = lowF != a.lowF || highF != a.highF

    Section("Alerts") {
        Text(
            "A notification when it goes below ${degrees(a.lowF)} or above ${degrees(a.highF)}, and again " +
                "when it's back." + if (a.custom) "" else " These are the hub's defaults.",
            style = MaterialTheme.typography.bodyMedium,
        )
        alertText(d)?.let {
            Text(
                it + (a.since?.let { t -> " since ${clock(t)}" } ?: ""),
                style = MaterialTheme.typography.bodyLarge,
                color = BAD,
                fontWeight = FontWeight.Bold,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                value = low,
                onValueChange = { low = it },
                label = { Text("Below °F") },
                singleLine = true,
                isError = lowF == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = high,
                onValueChange = { high = it },
                label = { Text("Above °F") },
                singleLine = true,
                isError = highF == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f),
            )
        }
        if (!valid) {
            Text(
                "Both between −60 and 200°F, the first below the second.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { vm.setAlerts(owner, d.id, lowF!!, highF!!) }, enabled = valid && changed) { Text("Save") }
            if (a.custom) TextButton(onClick = { vm.resetAlerts(owner, d.id) }) { Text("Reset to defaults") }
        }
    }
}

/** 110.0 -> "110", 32.5 -> "32.5": for editing. */
private fun plainNumber(x: Double): String = if (x % 1.0 == 0.0) x.toLong().toString() else x.toString()

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
        }
    }
}

@Composable
private fun LabelValue(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.width(12.dp))
        Text(value, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun Clips(vm: SensorViewModel, onPlayClip: (String) -> Unit) {
    var clips by remember { mutableStateOf<List<Clip>?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        clips = try {
            vm.clips()
        } catch (e: Exception) {
            emptyList()
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Camera clips", style = MaterialTheme.typography.titleMedium)
        val list = clips
        when {
            list == null -> CircularProgressIndicator()
            list.isEmpty() -> Text("No clips yet.", style = MaterialTheme.typography.bodySmall)
            else -> Card(Modifier.fillMaxWidth()) {
                for (clip in list) {
                    ListItem(
                        headlineContent = { Text(clip.time?.let { clock(it) } ?: clip.name) },
                        leadingContent = { Icon(Icons.Filled.PlayCircle, contentDescription = null) },
                        modifier = Modifier.clickable {
                            scope.launch {
                                try {
                                    vm.clipUrl(clip)?.let(onPlayClip)
                                } catch (e: Exception) {
                                    vm.message("Couldn't open the clip")
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun BoardSection(d: Device, board: Board?) {
    Section("Board") {
        LabelValue("Name", d.board)
        if (board != null) {
            val connection = when (board.online) {
                true -> "online"
                false -> "offline"
                null -> "—"
            }
            LabelValue("Connection", connection + (board.since?.let { " since ${clock(it)}" } ?: ""))
            for ((key, value) in board.info) LabelValue(infoLabel(key), value)
        }
        d.rssi?.let { LabelValue("Wi-Fi signal", "$it dBm") }
    }
}

private fun infoLabel(key: String): String = when (key) {
    "mac" -> "MAC address"
    "ip" -> "IP address"
    else -> defaultName(key)
}

// ----- The Pi: whether it answered, its services, health and boards; reboot and shut down

@Composable
private fun PiScreen(site: Site, onRefresh: () -> Unit, onReboot: () -> Unit, onShutdown: () -> Unit) {
    val hub = site.hub
    var confirm by remember { mutableStateOf(false) }
    var confirmShutdown by remember { mutableStateOf(false) }

    PullToRefreshBox(isRefreshing = site.piStatus == PiStatus.Checking, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Section("Status") {
                StatusLine(piLook(site))
                LabelValue("Last heard from", clock(hub?.lastSeen))
                LabelValue("Bridge running since", clock(hub?.started))
            }
            if (hub != null && hub.services.isNotEmpty()) {
                Section("Services") {
                    for ((name, state) in hub.services.toSortedMap()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(if (state == "active") OK else BAD))
                            Spacer(Modifier.width(8.dp))
                            LabelValue(name, state)
                        }
                    }
                }
            }
            if (hub != null && hub.stats.isNotEmpty()) {
                Section("Health") {
                    hub.stats["cpu_temp_c"]?.let {
                        LabelValue("CPU temperature", "%.0f°C (%.0f°F)".format(it, it * 9 / 5 + 32))
                    }
                    hub.stats["disk_free_gb"]?.let { LabelValue("Free disk space", "%.1f GB".format(it)) }
                    hub.stats["mem_used_mb"]?.let { LabelValue("Memory in use", "%.0f MB".format(it)) }
                    hub.stats["uptime_s"]?.let { LabelValue("Up for", duration(it)) }
                }
            }
            if (hub != null && hub.boards.isNotEmpty()) {
                Section("Boards") {
                    // Like the services: a dot for online (green) or not (red), then the firmware version.
                    for ((name, b) in hub.boards.toSortedMap()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(if (b.online == true) OK else BAD))
                            Spacer(Modifier.width(8.dp))
                            LabelValue(name, b.info["firmware"]?.takeIf { it.isNotBlank() } ?: "—")
                        }
                    }
                }
            }
            if (site.controlsHub) { // the owner, or someone they made an admin
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { confirm = true },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Icon(Icons.Filled.RestartAlt, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Reboot")
                    }
                    OutlinedButton(
                        onClick = { confirmShutdown = true },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Icon(Icons.Filled.PowerSettingsNew, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Shut down")
                    }
                }
            }
            Text("Pull down to check the hub again.", style = MaterialTheme.typography.bodySmall)
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Reboot the hub?") },
            text = { Text("The sensors stop reporting for a minute or two while it restarts.") },
            confirmButton = { TextButton(onClick = { confirm = false; onReboot() }) { Text("Reboot") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
    if (confirmShutdown) {
        AlertDialog(
            onDismissRequest = { confirmShutdown = false },
            title = { Text("Shut down the hub?") },
            text = {
                Text(
                    "It shuts down safely and stays off: the sensors stop reporting and no alerts are sent. " +
                        "To start it again, unplug its power, wait a few seconds and plug it back in."
                )
            },
            confirmButton = { TextButton(onClick = { confirmShutdown = false; onShutdown() }) { Text("Shut down") } },
            dismissButton = { TextButton(onClick = { confirmShutdown = false }) { Text("Cancel") } },
        )
    }
}

// ----- Sharing: who the user's sensors are shared with, and the sites shared with them

@Composable
private fun SharingScreen(ui: UiState, vm: SensorViewModel) {
    val sharing = ui.sharing
    var email by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable(sharing?.name) { mutableStateOf(sharing?.name ?: "") }
    var removing by remember { mutableStateOf<String?>(null) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Section("Your sensors are shared with") {
            val viewers = sharing?.viewers.orEmpty()
            if (viewers.isEmpty()) Text("No one yet.", style = MaterialTheme.typography.bodyMedium)
            for (v in viewers) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(v, style = MaterialTheme.typography.bodyLarge)
                        Text("Admin: can reboot and shut down the hub", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = v in sharing?.admins.orEmpty(), onCheckedChange = { vm.setAdmin(v, it) })
                    IconButton(onClick = { removing = v }) {
                        Icon(Icons.Filled.Close, contentDescription = "Stop sharing with $v")
                    }
                }
            }
            OutlinedTextField(
                value = email,
                onValueChange = { email = it },
                label = { Text("Their Google email") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = { vm.share(email); email = "" }, enabled = email.isNotBlank()) { Text("Share") }
            Text(
                "They sign in to this app with that Google account and see your sensors, their history " +
                    "and alerts, and can change alert levels. They can't see camera clips, record " +
                    "or share it with anyone else, and only admins can reboot or shut down your hub.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        if (sharing != null) {
            Section("The name they see") {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(SensorViewModel.MAX_NAME) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(onClick = { vm.renameShared(name) }, enabled = name.isNotBlank() && name.trim() != sharing.name) {
                    Text("Save")
                }
            }
        }

        val shared = ui.sites.filter { !it.mine }
        if (shared.isNotEmpty()) {
            Section("Shared with you") {
                for (site in shared) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(site.name, style = MaterialTheme.typography.bodyLarge)
                            Text("Alerts on this phone", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = site.notify, onCheckedChange = { vm.setNotify(site.owner, it) })
                    }
                }
            }
        }
    }

    removing?.let { v ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Stop sharing?") },
            text = { Text("$v will no longer see your sensors or get their alerts.") },
            confirmButton = { TextButton(onClick = { removing = null; vm.unshare(v) }) { Text("Stop sharing") } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }
}
