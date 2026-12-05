package com.example

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.DhootaStateRepository
import com.example.core.EXTRA_ALERT_SOS_ID
import com.example.core.LocationFix
import com.example.service.CompassSensorTracker
import com.example.service.DeviceLocationProvider
import com.example.ui.screens.AlertScreen
import com.example.ui.theme.DhootaTheme

/**
 * Full-screen incoming SOS alert Activity shown over the lock screen.
 * Alarm audio/vibration is owned by CarrierForegroundService; tapping I'm going or Dismiss
 * tells the repository to silence the alarm and update relay/response state.
 */
class AlertActivity : ComponentActivity() {

    private var targetSosIdState by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureLockScreenDisplay()
        enableEdgeToEdge()

        DhootaStateRepository.init(applicationContext)
        targetSosIdState = intent?.getStringExtra(EXTRA_ALERT_SOS_ID)
            ?: DhootaStateRepository.state.value.activeAlertSosId

        setContent {
            DhootaTheme {
                val appState by DhootaStateRepository.state.collectAsStateWithLifecycle()
                val sosId = targetSosIdState ?: appState.activeAlertSosId
                val alert = remember(appState.heldAlerts, sosId) {
                    appState.heldAlerts.firstOrNull { it.sosId == sosId }
                }

                // Close automatically when victim sends CANCEL and alert is removed
                LaunchedEffect(alert == null) {
                    if (alert == null) {
                        finish()
                    }
                }

                if (alert != null) {
                    val carrierLocationFlow = remember {
                        DeviceLocationProvider.observeLocationFixes(applicationContext)
                    }
                    val headingFlow = remember {
                        CompassSensorTracker.observeHeadingDegrees(applicationContext)
                    }

                    val carrierLocation: LocationFix? by carrierLocationFlow.collectAsStateWithLifecycle(
                        initialValue = remember { DeviceLocationProvider.getLastKnownFix(applicationContext) }
                    )
                    val headingDegrees: Float by headingFlow.collectAsStateWithLifecycle(initialValue = 0f)

                    AlertScreen(
                        alert = alert,
                        carrierLocation = carrierLocation,
                        headingDegrees = headingDegrees,
                        onImGoing = {
                            DhootaStateRepository.markCarrierGoing(alert.sosId)
                        },
                        onDismiss = {
                            DhootaStateRepository.dismissCarrierAlert(alert.sosId)
                            finish()
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val incomingId = intent.getStringExtra(EXTRA_ALERT_SOS_ID)
        if (!incomingId.isNullOrBlank()) {
            targetSosIdState = incomingId
        }
    }

    @Suppress("DEPRECATION")
    private fun configureLockScreenDisplay() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
