package com.nhargrex.sensor

import android.Manifest
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.firebase.ui.auth.AuthUI
import com.firebase.ui.auth.FirebaseAuthUIActivityResultContract
import com.nhargrex.sensor.ui.SensorAppScreen
import com.nhargrex.sensor.ui.theme.SensorTheme

/** Hosts the app's screens (ui/Screens.kt); signs in with Google and plays camera clips. */
class MainActivity : ComponentActivity() {

    private val viewModel: SensorViewModel by viewModels()

    private val signInLauncher = registerForActivityResult(FirebaseAuthUIActivityResultContract()) {
        viewModel.start()
        viewModel.refresh(force = true)
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) viewModel.message("Notifications are off, so door alerts won't show")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Android 15+ draws apps behind the status and navigation bars. The top bar extends under the
        // status bar and Scaffold pads the content clear of both; this makes the bars transparent
        // with icons that suit the system's light or dark mode.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Android 13+ shows an app's notifications only after it asks (once; then it's in Settings).
        if (savedInstanceState == null && !Notifications.allowed(this)) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            SensorTheme {
                SensorAppScreen(viewModel, onSignIn = ::signIn, onPlayClip = ::playClip)
            }
        }
    }

    /** Each time the app comes to the front, ask the Pi for fresh readings. */
    override fun onStart() {
        super.onStart()
        viewModel.refresh()
    }

    private fun signIn() {
        signInLauncher.launch(
            AuthUI.getInstance()
                .createSignInIntentBuilder()
                .setAvailableProviders(listOf(AuthUI.IdpConfig.GoogleBuilder().build()))
                .build()
        )
    }

    private fun playClip(url: String) {
        startActivity(Intent(this, VideoPlayerActivity::class.java).putExtra("videoUrl", url))
    }
}
