package com.example

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.example.core.DhootaStateRepository
import com.example.service.CarrierForegroundService
import com.example.service.DeviceLocationProvider
import com.example.service.PermissionAndRadioHelper
import com.example.ui.screens.SosScreen
import com.example.ui.theme.DhootaTheme
import kotlinx.coroutines.launch

/**
 * Dedicated launcher target for the static "Send SOS" App Shortcut (Samsung Side button).
 * Wakes the screen over the lock screen and starts the 5-second SOS countdown immediately.
 * Never starts a second SOS if one is already counting down or active.
 */
class SosLaunchActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureLockScreenDisplay()
        enableEdgeToEdge()

        DhootaStateRepository.init(applicationContext)
        DhootaStateRepository.updateRadioReadiness(
            PermissionAndRadioHelper.checkRadioReadiness(this)
        )

        // Start/refresh foreground service in SOS-only transport mode unless user opted into Carrier mode
        CarrierForegroundService.startForSos(this, fromVisibleScreen = true)
        DhootaStateRepository.beginSosCountdown()

        setContent {
            DhootaTheme {
                val appState by DhootaStateRepository.state.collectAsStateWithLifecycle()

                BackHandler {
                    openHomeAndFinish()
                }

                SosScreen(
                    ownSos = appState.ownSos,
                    connectedPeerCount = appState.connectedPeers.size,
                    onStartCountdown = {
                        CarrierForegroundService.startForSos(this@SosLaunchActivity, fromVisibleScreen = true)
                        DhootaStateRepository.beginSosCountdown()
                    },
                    onCountdownTick = { seconds ->
                        DhootaStateRepository.updateCountdownSeconds(seconds)
                    },
                    onAbortCountdown = {
                        DhootaStateRepository.abortCountdown()
                    },
                    onTriggerSendNow = {
                        lifecycleScope.launch {
                            val fix = DeviceLocationProvider.requestBestFixForSos(
                                context = applicationContext,
                                timeoutMs = 5_000L
                            )
                            val unavailableReason = if (fix == null) {
                                PermissionAndRadioHelper.resolveLocationUnavailableReason(this@SosLaunchActivity)
                            } else {
                                null
                            }
                            DhootaStateRepository.activateAndBroadcastOwnSos(
                                fix = fix,
                                locationUnavailableReason = unavailableReason
                            )
                        }
                    },
                    onCancelActiveSos = {
                        DhootaStateRepository.cancelOwnSos()
                    },
                    onBack = {
                        openHomeAndFinish()
                    },
                    localStorageError = appState.localStorageError
                )
            }
        }
    }

    private fun openHomeAndFinish() {
        val homeIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        startActivity(homeIntent)
        finish()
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
