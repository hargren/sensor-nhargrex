@file:OptIn(ExperimentalMaterial3Api::class)

package com.nhargrex.sensor.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.RestartAlt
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nhargrex.sensor.PiStatus
import com.nhargrex.sensor.R
import com.nhargrex.sensor.Screen
import com.nhargrex.sensor.SensorViewModel
import com.nhargrex.sensor.UiState
import com.nhargrex.sensor.data.Board
import com.nhargrex.sensor.data.Clip
import com.nhargrex.sensor.data.Device
import com.nhargrex.sensor.data.HourSummary
import com.nhargrex.sensor.data.LowHigh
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
                actions = { AccountMenu(ui, onSignIn, onSignOut = { vm.signOut() }) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.primary,
                ),
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                !ui.signedIn -> SignedOut(onSignIn)
                screen is Screen.Home -> HomeScreen(ui, onRefresh = { vm.refresh(force = true) }, onOpen = vm::open)
                screen is Screen.Location -> LocationScreen(ui, screen.id, vm, onOpen = vm::open, onPlayClip)
                screen is Screen.Sensor -> SensorScreen(ui, screen.id, vm, onPlayClip)
                screen is Screen.Pi -> PiScreen(ui, onRefresh = { vm.refresh(force = true) }, onReboot = { vm.reboot() })
            }
        }
    }
}

@Composable
private fun titleOf(screen: Screen, ui: UiState): String = when (screen) {
    is Screen.Home -> stringResource(R.string.app_name)
    is Screen.Location -> ui.place(screen.id).name
    is Screen.Sensor -> ui.devices.firstOrNull { it.id == screen.id }
        ?.let { "${ui.place(it.location).name} · ${it.name}" } ?: ""
    is Screen.Pi -> ui.hub?.name ?: "Raspberry Pi"
}

@Composable
private fun AccountMenu(ui: UiState, onSignIn: () -> Unit, onSignOut: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Menu") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (ui.signedIn) {
                DropdownMenuItem(text = { Text(ui.email) }, onClick = {}, enabled = false)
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

// ----- Home: the System (Pi) card and one card per location, no readings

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
            item(key = "system") {
                Tile(Icons.Filled.Memory, "System", piLook(ui)) { onOpen(Screen.Pi) }
            }
            items(ui.places, key = { it.id }) { place ->
                // a location with a barometer shows its pressure and trend arrow
                val pressure = ui.devicesAt(place.id).firstNotNullOfOrNull { pressureWithArrow(it) }
                Tile(placeIcon(place), place.name, status = null, subtitle = pressure) {
                    onOpen(Screen.Location(place.id))
                }
            }
        }
    }
}

private fun piLook(ui: UiState): Look = when (ui.piStatus) {
    PiStatus.Online -> Look("Pi online", OK)
    PiStatus.Checking -> Look("Checking…", UNKNOWN)
    PiStatus.NotResponding -> Look("Pi not responding", BAD)
    PiStatus.NoConnection -> Look("No connection (phone offline?)", WARN)
    PiStatus.Unknown -> Look("Pull down to check", UNKNOWN)
}

@Composable
private fun Tile(icon: ImageVector, title: String, status: Look?, subtitle: String? = null, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(96.dp),
        shape = RoundedCornerShape(16.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
    ) {
        Row(Modifier.fillMaxSize().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp))
            Spacer(Modifier.width(20.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (status != null) StatusLine(status)
                if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyMedium)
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
    ui: UiState,
    id: String,
    vm: SensorViewModel,
    onOpen: (Screen) -> Unit,
    onPlayClip: (String) -> Unit,
) {
    val devices = ui.devicesAt(id)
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
            DeviceCard(d, onClick = { onOpen(Screen.Sensor(d.id)) }) {
                if (isCamera(d)) CameraControls(d, vm, onPlayClip)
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
        recordingAsked -> "Asking the Pi…"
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
            extra()
            Spacer(Modifier.height(4.dp))
            StatusLine(deviceLook(d), statusExtra(d))
        }
    }
}

/** The last 24 hours' highs (↑) and lows (↓), each value next to its reading's icon, lined up in
 *  columns. Nothing for a door or camera. */
@Composable
private fun HighsLows(d: Device) {
    val items = highsLows(d)
    if (items.isEmpty()) return
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for ((arrow, label, pick) in listOf(
            Triple(Icons.Filled.ArrowUpward, "24-hour highs", { r: LowHigh -> r.high }),
            Triple(Icons.Filled.ArrowDownward, "24-hour lows", { r: LowHigh -> r.low }),
        )) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(arrow, contentDescription = label, modifier = Modifier.size(18.dp), tint = muted)
                Spacer(Modifier.width(12.dp))
                for ((key, range) in items) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            readingIcon(key),
                            contentDescription = readingFormat(key).label,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(formatCompact(key, pick(range)), style = MaterialTheme.typography.bodyLarge)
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
)

private fun chartSpecs(d: Device): List<ChartSpec> = buildList {
    if (isDoor(d)) add(ChartSpec("open", "Open (% of each hour)", 100.0, 0.0..100.0))
    for ((key, _) in shownReadings(d.readings)) {
        val f = readingFormat(key)
        add(ChartSpec(key, if (f.unit.isEmpty()) f.label else "${f.label} (${f.unit})"))
    }
}

private val RANGES = listOf(24 to "24 h", 7 * 24 to "7 days", 30 * 24 to "30 days")

@Composable
private fun SensorScreen(ui: UiState, id: String, vm: SensorViewModel, onPlayClip: (String) -> Unit) {
    val d = ui.devices.firstOrNull { it.id == id }
    if (d == null) {
        Message("This sensor isn't reporting any more.")
        return
    }
    val charts = chartSpecs(d)
    var hoursBack by rememberSaveable(id) { mutableStateOf(24) }
    var history by remember(id) { mutableStateOf<List<HourSummary>?>(null) }
    LaunchedEffect(id, hoursBack, charts.isEmpty()) {
        if (charts.isEmpty()) return@LaunchedEffect // the camera: nothing to chart
        history = null
        history = try {
            vm.hourly(id, hoursBack)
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
            if (isCamera(d)) CameraControls(d, vm, onPlayClip)
        }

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
                    for (spec in charts) HourlyChart(h, spec.key, spec.title, spec.scale, spec.range)
                }
            }
        }

        if (isCamera(d)) Clips(vm, onPlayClip)
        BoardSection(d, ui.hub?.boards?.get(d.board))
    }
}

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

// ----- The Pi: whether it answered, its services, health and boards; reboot

@Composable
private fun PiScreen(ui: UiState, onRefresh: () -> Unit, onReboot: () -> Unit) {
    val hub = ui.hub
    var confirm by remember { mutableStateOf(false) }

    PullToRefreshBox(isRefreshing = ui.refreshing, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Section("Status") {
                StatusLine(piLook(ui))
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
                    for ((name, b) in hub.boards.toSortedMap()) {
                        LabelValue(name, if (b.online == true) "online" else if (b.online == false) "offline" else "—")
                    }
                }
            }
            OutlinedButton(
                onClick = { confirm = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Icon(Icons.Filled.RestartAlt, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Reboot the Pi")
            }
            Text("Pull down to check the Pi again.", style = MaterialTheme.typography.bodySmall)
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Reboot the Pi?") },
            text = { Text("The sensors stop reporting for a minute or two while it restarts.") },
            confirmButton = { TextButton(onClick = { confirm = false; onReboot() }) { Text("Reboot") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}
