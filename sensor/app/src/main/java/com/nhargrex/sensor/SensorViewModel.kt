package com.nhargrex.sensor

import androidx.compose.runtime.mutableStateListOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.auth.FirebaseAuth
import com.nhargrex.sensor.data.Clip
import com.nhargrex.sensor.data.Device
import com.nhargrex.sensor.data.HourSummary
import com.nhargrex.sensor.data.Hub
import com.nhargrex.sensor.data.Place
import com.nhargrex.sensor.data.SensorRepository
import com.nhargrex.sensor.data.defaultName
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The app's screens: home (the Pi and the locations) -> a location's sensors -> one sensor. */
sealed interface Screen {
    data object Home : Screen
    data class Location(val id: String) : Screen
    data class Sensor(val id: String) : Screen
    data object Pi : Screen
}

/** Whether the Pi answered the last refresh request (its sensor-bridge echoes the request). */
enum class PiStatus { Unknown, Checking, Online, NotResponding }

data class UiState(
    val signedIn: Boolean = false,
    val email: String = "",
    val devices: List<Device> = emptyList(),
    val hub: Hub? = null,
    val piStatus: PiStatus = PiStatus.Unknown,
    val refreshing: Boolean = false,
    val message: String? = null,
) {
    /** Locations from the Pi's config plus any a sensor reports from, by name. */
    val places: List<Place>
        get() {
            val configured = hub?.places ?: emptyMap()
            return (configured.keys + devices.map { it.location }).filter { it.isNotEmpty() }.distinct()
                .map { configured[it] ?: Place(it, defaultName(it), null) }
                .sortedBy { it.name }
        }

    fun place(id: String): Place = places.firstOrNull { it.id == id } ?: Place(id, defaultName(id), null)

    fun devicesAt(location: String): List<Device> = devices.filter { it.location == location }.sortedBy { it.name }
}

class SensorViewModel(private val repo: SensorRepository = SensorRepository()) : ViewModel() {
    private val auth = FirebaseAuth.getInstance()
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    /** Open screens, the current one last. Lives in the ViewModel, so it survives rotation. */
    val backStack = mutableStateListOf<Screen>(Screen.Home)

    private var listeners: Job? = null
    private var refreshJob: Job? = null
    private var lastRefresh = 0L
    private val uid: String? get() = auth.currentUser?.uid

    init {
        start()
    }

    /** Starts listening to the signed-in user's sensors (again, after signing in). */
    fun start() {
        listeners?.cancel()
        val user = auth.currentUser
        if (user == null) {
            _ui.value = UiState()
            return
        }
        _ui.update { it.copy(signedIn = true, email = user.email ?: "") }
        listeners = viewModelScope.launch {
            launch { repo.devices(user.uid).collect { devices -> _ui.update { it.copy(devices = devices) } } }
            launch { repo.hub(user.uid).collect { hub -> _ui.update { it.copy(hub = hub) } } }
        }
    }

    /** Asks the Pi for fresh readings. It's online if its bridge answers within a few seconds.
     *  Automatic refreshes (the app coming to the front) are skipped if one ran in the last 30 s. */
    fun refresh(force: Boolean = false) {
        val uid = uid ?: return
        if (refreshJob?.isActive == true) return
        val now = System.currentTimeMillis()
        if (!force && now - lastRefresh < MIN_AUTO_REFRESH_MS) return
        lastRefresh = now
        refreshJob = viewModelScope.launch {
            _ui.update { it.copy(refreshing = true, piStatus = PiStatus.Checking) }
            val answered = try {
                val rTs = repo.requestRefresh(uid)
                withTimeoutOrNull(ANSWER_TIMEOUT_MS) { ui.first { it.hub?.answered == rTs } } != null
            } catch (e: Exception) {
                false
            }
            _ui.update {
                it.copy(refreshing = false, piStatus = if (answered) PiStatus.Online else PiStatus.NotResponding)
            }
        }
    }

    fun reboot() {
        val uid = uid ?: return
        viewModelScope.launch {
            message(
                try {
                    repo.requestReboot(uid)
                    "Reboot requested: the Pi is back in a minute or two"
                } catch (e: Exception) {
                    "Couldn't send the reboot request"
                }
            )
        }
    }

    fun open(screen: Screen) {
        backStack.add(screen)
    }

    /** Back to the previous screen; false when already home. */
    fun back(): Boolean {
        if (backStack.size <= 1) return false
        backStack.removeAt(backStack.lastIndex)
        return true
    }

    fun signOut() {
        listeners?.cancel()
        auth.signOut()
        backStack.clear()
        backStack.add(Screen.Home)
        _ui.value = UiState()
    }

    fun message(text: String?) = _ui.update { it.copy(message = text) }

    suspend fun hourly(deviceId: String, hours: Int): List<HourSummary> =
        uid?.let { repo.hourly(it, deviceId, hours) } ?: emptyList()

    suspend fun clips(): List<Clip> = uid?.let { repo.clips(it) } ?: emptyList()

    suspend fun clipUrl(clip: Clip): String? = uid?.let { repo.clipUrl(it, clip) }

    companion object {
        const val ANSWER_TIMEOUT_MS = 8_000L
        const val MIN_AUTO_REFRESH_MS = 30_000L
    }
}
