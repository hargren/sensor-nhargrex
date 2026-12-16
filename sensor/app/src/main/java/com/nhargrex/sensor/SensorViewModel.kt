package com.nhargrex.sensor

import android.util.Log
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
import com.nhargrex.sensor.data.Sharing
import com.nhargrex.sensor.data.defaultName
import com.nhargrex.sensor.ui.degrees
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The app's screens: home (each site's Pi and locations) -> a location's sensors -> one sensor.
 *  [owner] is the uid of the site the screen belongs to. */
sealed interface Screen {
    data object Home : Screen
    data class Location(val owner: String, val id: String) : Screen
    data class Sensor(val owner: String, val id: String) : Screen
    data class Pi(val owner: String) : Screen
    data object Sharing : Screen
}

/** Whether a site's Pi answered the last refresh request (its sensor-bridge echoes the request).
 *  NoConnection: the request never reached Firebase (the phone is offline), so the Pi wasn't asked. */
enum class PiStatus { Unknown, Checking, Online, NotResponding, NoConnection }

/** One set of sensors and its Pi: the user's own ([mine]), or someone else's shared with them.
 *  [notify]: for a shared site, whether its alerts come to this phone. [admin]: for a shared site,
 *  whether the owner lets this user reboot and shut down its hub. */
data class Site(
    val owner: String,
    val mine: Boolean,
    val name: String,
    val devices: List<Device> = emptyList(),
    val hub: Hub? = null,
    val piStatus: PiStatus = PiStatus.Unknown,
    val notify: Boolean = false,
    val admin: Boolean = false,
) {
    /** Whether this user may reboot and shut down the site's hub. */
    val controlsHub: Boolean get() = mine || admin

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

data class UiState(
    val signedIn: Boolean = false,
    val email: String = "",
    val sites: List<Site> = emptyList(), // the user's own first, then shared ones by name
    val sharing: Sharing? = null, // who the user's own sensors are shared with
    val refreshing: Boolean = false,
    val message: String? = null,
) {
    fun site(owner: String): Site? = sites.firstOrNull { it.owner == owner }
    val mine: Site? get() = sites.firstOrNull { it.mine }
}

class SensorViewModel(private val repo: SensorRepository = SensorRepository()) : ViewModel() {
    private val auth = FirebaseAuth.getInstance()
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    /** Open screens, the current one last. Lives in the ViewModel, so it survives rotation. */
    val backStack = mutableStateListOf<Screen>(Screen.Home)

    private var listeners: Job? = null
    private val sharedListeners = mutableMapOf<String, Job>() // owner -> its devices and hub listeners
    private var refreshJob: Job? = null
    private var lastRefresh = 0L
    private val uid: String? get() = auth.currentUser?.uid
    private val myEmail: String? get() = auth.currentUser?.email?.trim()?.lowercase()

    init {
        start()
    }

    /** Starts listening to the signed-in user's sensors and those shared with them (again, after
     *  signing in). */
    fun start() {
        listeners?.cancel()
        sharedListeners.values.forEach { it.cancel() }
        sharedListeners.clear()
        val user = auth.currentUser
        if (user == null) {
            _ui.value = UiState()
            return
        }
        val me = user.uid
        _ui.update {
            it.copy(signedIn = true, email = user.email ?: "", sites = listOf(Site(me, mine = true, name = "Your sensors")))
        }
        listeners = viewModelScope.launch {
            watchSite(me)
            launch { repo.sharing(me).collect { s -> _ui.update { it.copy(sharing = s) } } }
            myEmail?.let { email -> launch { repo.sharedWith(email).collect { onShared(it, email) } } }
        }
        // So the Pi's notifications reach this phone (the token changes on reinstall).
        viewModelScope.launch {
            try {
                repo.saveFcmToken(me)
            } catch (e: Exception) {
                Log.w("SensorViewModel", "couldn't save the FCM token: $e")
            }
        }
    }

    private fun kotlinx.coroutines.CoroutineScope.watchSite(owner: String) {
        launch { repo.devices(owner).collect { devices -> updateSite(owner) { it.copy(devices = devices) } } }
        launch { repo.hub(owner).collect { hub -> updateSite(owner) { it.copy(hub = hub) } } }
    }

    private fun updateSite(owner: String, change: (Site) -> Site) =
        _ui.update { s -> s.copy(sites = s.sites.map { if (it.owner == owner) change(it) else it }) }

    /** The sites shared with this user changed: add the new ones (and check their Pis), update the
     *  others' names and alert switches, and drop any no longer shared. */
    private fun onShared(shared: List<Sharing>, email: String) {
        val me = uid ?: return
        val others = shared.filter { it.owner != me }
        val added = others.map { it.owner }.filter { it !in sharedListeners }
        for (owner in sharedListeners.keys - others.map { it.owner }.toSet()) sharedListeners.remove(owner)?.cancel()
        _ui.update { s ->
            val mine = s.sites.filter { it.mine }
            val sharedSites = others.map { sh ->
                val site = s.site(sh.owner) ?: Site(sh.owner, mine = false, name = "")
                site.copy(name = sh.name.ifBlank { "Shared sensors" }, notify = email in sh.notify, admin = email in sh.admins)
            }.sortedBy { it.name }
            s.copy(sites = mine + sharedSites)
        }
        for (owner in added) {
            sharedListeners[owner] = viewModelScope.launch { watchSite(owner) }
            viewModelScope.launch { checkPi(owner) }
        }
    }

    /** Asks each site's Pi for fresh readings. A Pi is online if its bridge answers within a few
     *  seconds. Automatic refreshes (the app coming to the front) are skipped if one ran in the last 30 s. */
    fun refresh(force: Boolean = false) {
        if (uid == null) return
        if (refreshJob?.isActive == true) return
        val now = System.currentTimeMillis()
        if (!force && now - lastRefresh < MIN_AUTO_REFRESH_MS) return
        lastRefresh = now
        refreshJob = viewModelScope.launch {
            _ui.update { it.copy(refreshing = true) }
            _ui.value.sites.map { site -> async { checkPi(site.owner) } }.awaitAll()
            _ui.update { it.copy(refreshing = false) }
        }
    }

    private suspend fun checkPi(owner: String) {
        updateSite(owner) { it.copy(piStatus = PiStatus.Checking) }
        val status = try {
            // The write waits for Firebase to accept it, which never happens while the phone is
            // offline. (Firebase sends it later; the Pi ignores requests over 15 s old.)
            val rTs = withTimeoutOrNull(ANSWER_TIMEOUT_MS) { repo.requestRefresh(owner) }
            when {
                rTs == null -> PiStatus.NoConnection
                withTimeoutOrNull(ANSWER_TIMEOUT_MS) { ui.first { it.site(owner)?.hub?.answered == rTs } } != null ->
                    PiStatus.Online
                else -> PiStatus.NotResponding
            }
        } catch (e: Exception) {
            Log.w("SensorViewModel", "refresh request failed: $e")
            PiStatus.NoConnection
        }
        updateSite(owner) { it.copy(piStatus = status) }
    }

    /** Reboots a site's hub: the user's own, or one whose owner made them an admin. */
    fun reboot(owner: String) {
        if (uid == null) return
        viewModelScope.launch {
            message(
                try {
                    repo.requestReboot(owner)
                    "Reboot requested: the hub is back in a minute or two"
                } catch (e: Exception) {
                    "Couldn't send the reboot request"
                }
            )
        }
    }

    /** Shuts a site's hub down (as [reboot]): it stays off until its power is cycled. */
    fun shutdown(owner: String) {
        if (uid == null) return
        viewModelScope.launch {
            message(
                try {
                    repo.requestShutdown(owner)
                    "Shutdown requested: unplug the hub and plug it back in to start it again"
                } catch (e: Exception) {
                    "Couldn't send the shutdown request"
                }
            )
        }
    }

    // ----- Alerts: a sensor's own thresholds (the owner's or a viewer's), else the Pi's defaults

    /** Saves a sensor's alert thresholds; the Pi picks them up within seconds. */
    fun setAlerts(owner: String, deviceId: String, lowF: Double, highF: Double) {
        viewModelScope.launch {
            message(
                try {
                    repo.setAlertThresholds(owner, deviceId, lowF, highF)
                    "Alerts below ${degrees(lowF)} or above ${degrees(highF)}"
                } catch (e: Exception) {
                    Log.w("SensorViewModel", "set alerts failed: $e")
                    "Couldn't save the alerts: ${e.message}"
                }
            )
        }
    }

    fun resetAlerts(owner: String, deviceId: String) {
        viewModelScope.launch {
            message(
                try {
                    repo.resetAlertThresholds(owner, deviceId)
                    "Back to the hub's default alerts"
                } catch (e: Exception) {
                    "Couldn't reset the alerts: ${e.message}"
                }
            )
        }
    }

    // ----- Sharing

    /** Shares the user's sensors with the owner of a Google account, by its email. */
    fun share(input: String) {
        val me = uid ?: return
        val email = input.trim().lowercase()
        if (!EMAIL.matches(email)) return message("That doesn't look like an email address")
        if (email == myEmail) return message("That's your own account")
        // The name the people it's shared with see; the owner can change it on the Sharing screen.
        val name = if (_ui.value.sharing == null) defaultSharedName() else null
        viewModelScope.launch {
            message(
                try {
                    repo.share(me, email, name)
                    "Shared with $email"
                } catch (e: Exception) {
                    Log.w("SensorViewModel", "share failed: $e")
                    "Couldn't share: ${e.message}"
                }
            )
        }
    }

    fun unshare(email: String) {
        val me = uid ?: return
        viewModelScope.launch {
            message(
                try {
                    repo.unshare(me, email)
                    "No longer shared with $email"
                } catch (e: Exception) {
                    "Couldn't stop sharing: ${e.message}"
                }
            )
        }
    }

    /** Lets someone the user's sensors are shared with reboot and shut down the user's hub, or stops them. */
    fun setAdmin(email: String, on: Boolean) {
        val me = uid ?: return
        viewModelScope.launch {
            try {
                repo.setAdmin(me, email, on)
            } catch (e: Exception) {
                message("Couldn't change that: ${e.message}")
            }
        }
    }

    fun renameShared(name: String) {
        val me = uid ?: return
        val trimmed = name.trim().take(MAX_NAME)
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            message(
                try {
                    repo.renameShared(me, trimmed)
                    "Saved"
                } catch (e: Exception) {
                    "Couldn't save the name: ${e.message}"
                }
            )
        }
    }

    /** Turns a shared site's alerts on or off for this phone's user. */
    fun setNotify(owner: String, on: Boolean) {
        val email = myEmail ?: return
        updateSite(owner) { it.copy(notify = on) }
        viewModelScope.launch {
            try {
                repo.setNotify(owner, email, on)
            } catch (e: Exception) {
                updateSite(owner) { it.copy(notify = !on) }
                message("Couldn't change the alerts: ${e.message}")
            }
        }
    }

    /** "Nicholas's sensors", from the account's name (or "Shared sensors"). */
    private fun defaultSharedName(): String =
        auth.currentUser?.displayName?.trim()?.substringBefore(' ')?.takeIf { it.isNotEmpty() }
            ?.let { "$it's sensors" } ?: "Shared sensors"

    // ----- Navigation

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
        sharedListeners.values.forEach { it.cancel() }
        sharedListeners.clear()
        auth.signOut()
        backStack.clear()
        backStack.add(Screen.Home)
        _ui.value = UiState()
    }

    fun message(text: String?) = _ui.update { it.copy(message = text) }

    // ----- History and the camera (the camera only on the user's own site)

    suspend fun hourly(owner: String, deviceId: String, hours: Int): List<HourSummary> =
        repo.hourly(owner, deviceId, hours)

    suspend fun clips(): List<Clip> = uid?.let { repo.clips(it) } ?: emptyList()

    suspend fun clipUrl(clip: Clip): String? = uid?.let { repo.clipUrl(it, clip.name) }

    /** The newest clip's download URL (the camera document names it; otherwise the newest in
     *  Storage), or null with a message. */
    suspend fun latestClipUrl(camera: Device): String? {
        val uid = uid ?: return null
        return try {
            val name = camera.lastClip?.takeIf { it.error == null }?.name ?: repo.clips(uid, max = 1).firstOrNull()?.name
            if (name == null) {
                message("No clips yet")
                null
            } else {
                repo.clipUrl(uid, name)
            }
        } catch (e: Exception) {
            message("Couldn't open the clip")
            null
        }
    }

    /** Asks the Pi to record a clip, waits until it's uploaded, and returns its download URL
     *  (or null with a message). Takes the clip's length plus a few seconds. */
    suspend fun recordClip(camera: Device): String? {
        val uid = uid ?: return null
        val rTs = try {
            repo.requestRecording(uid)
        } catch (e: Exception) {
            message("Couldn't ask the hub to record")
            return null
        }
        val clip = withTimeoutOrNull(RECORD_TIMEOUT_MS) {
            ui.mapNotNull { s -> s.mine?.devices?.firstOrNull { it.id == camera.id }?.lastClip?.takeIf { it.request == rTs } }
                .first()
        }
        return when {
            clip == null -> {
                message("The hub didn't send a clip")
                null
            }
            clip.error != null || clip.name == null -> {
                message("Recording failed: ${clip.error ?: "no clip"}")
                null
            }
            else -> try {
                repo.clipUrl(uid, clip.name)
            } catch (e: Exception) {
                message("Couldn't open the clip")
                null
            }
        }
    }

    companion object {
        const val ANSWER_TIMEOUT_MS = 8_000L
        const val MIN_AUTO_REFRESH_MS = 30_000L
        const val RECORD_TIMEOUT_MS = 60_000L // 10 s clip, upload, and maybe a door clip first
        const val MAX_NAME = 60 // the rules' limit on the shared name
        private val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
    }
}
