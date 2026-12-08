package com.nhargrex.sensor

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
