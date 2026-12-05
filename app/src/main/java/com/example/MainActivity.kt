package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.example.core.DhootaStateRepository
import com.example.core.EXTRA_ALERT_SOS_ID
import com.example.core.EXTRA_FROM_NOTIFICATION
import com.example.core.EmergencyCategory
import com.example.core.LaunchDebugInfo
import com.example.core.LocationFix
import com.example.core.SosPhase
import com.example.service.CarrierForegroundService
import com.example.service.DeviceLocationProvider
import com.example.service.PermissionAndRadioHelper
import com.example.service.SideKeyLaunchEvaluator
import com.example.ui.screens.BystanderReportScreen
import com.example.ui.screens.CarrierHomeScreen
import com.example.ui.screens.MyAlertsScreen
import com.example.ui.screens.SosHomeScreen
import com.example.ui.screens.SosScreen
import com.example.ui.theme.AppBackground
import com.example.ui.theme.DhootaTheme
import kotlinx.coroutines.launch

private enum class MainRoute {
    SOS_HOME,
    CARRIER_HOME,
    SOS,
    BYSTANDER_REPORT,
    MY_ALERTS
}

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_START_SOS_COUNTDOWN = "org.dhoota.sos.EXTRA_START_SOS_COUNTDOWN"
    }

    private var isFreshLaunch = false
    private var sideKeyEvaluated = false
    private var autoResumeAttempted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        DhootaStateRepository.init(applicationContext)
        isFreshLaunch = (savedInstanceState == null)
        refreshRadioReadiness()
        recordLaunchDebug(intent, triggeredSideKey = false)

        setContent {
            DhootaTheme {
                val appState by DhootaStateRepository.state.collectAsStateWithLifecycle()
                var route by rememberSaveable { mutableStateOf(MainRoute.SOS_HOME) }
                var pendingCategoryName by rememberSaveable { mutableStateOf(EmergencyCategory.MEDICAL.name) }
                var pendingLocationNote by rememberSaveable { mutableStateOf("") }

                val locationFixFlow = remember(appState.radioReadiness.hasFineLocation, appState.radioReadiness.locationOn) {
                    DeviceLocationProvider.observeLocationFixes(applicationContext, minTimeMs = 5_000L)
                }
                val currentLocationFix: LocationFix? by locationFixFlow.collectAsStateWithLifecycle(
                    initialValue = remember(appState.radioReadiness.hasFineLocation) {
                        DeviceLocationProvider.getLastKnownFix(applicationContext)
                    }
                )
                val locationUnavailableReason = if (currentLocationFix == null) {
                    PermissionAndRadioHelper.resolveLocationUnavailableReason(this@MainActivity)
                } else {
                    null
                }

                val locationPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) { refreshRadioReadiness() }

                // Only resume CarrierForegroundService automatically if user previously EXPLICITLY opted in,
                // or if an own active SOS recovered across process recreation.
                LaunchedEffect(appState.prefsLoaded, appState.carrierOptedIn, appState.ownSos?.phase) {
                    if (!appState.prefsLoaded) return@LaunchedEffect

                    val readiness = PermissionAndRadioHelper.checkRadioReadiness(this@MainActivity)
                    DhootaStateRepository.updateRadioReadiness(readiness)

                    if (!autoResumeAttempted && readiness.hasNearbyPermissions) {
                        if (appState.carrierOptedIn) {
                            autoResumeAttempted = true
                            CarrierForegroundService.start(this@MainActivity, fromVisibleScreen = true)
                        } else if (appState.ownSos?.phase == SosPhase.ACTIVE) {
                            autoResumeAttempted = true
                            CarrierForegroundService.startForSos(this@MainActivity, fromVisibleScreen = true)
                        }
                    }

                    if (appState.ownSos?.phase == SosPhase.ACTIVE && route == MainRoute.SOS_HOME && isFreshLaunch) {
                        route = MainRoute.SOS
                    }

                    if (!sideKeyEvaluated) {
                        sideKeyEvaluated = true
                        val fromNotif = intent?.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false) == true
                        val explicitSos = intent?.getBooleanExtra(EXTRA_START_SOS_COUNTDOWN, false) == true
                        val triggerSideKey = SideKeyLaunchEvaluator.shouldTriggerSideKeySos(
                            sideKeyModeEnabled = appState.sideKeyModeEnabled,
                            setupCompleted = true,
                            isFreshLaunch = isFreshLaunch,
                            fromNotification = fromNotif,
                            hasSourceBounds = intent?.sourceBounds != null
                        )
                        recordLaunchDebug(intent, triggeredSideKey = triggerSideKey)
                        if (triggerSideKey || explicitSos) {
                            CarrierForegroundService.startForSos(this@MainActivity, fromVisibleScreen = true)
                            DhootaStateRepository.beginSosCountdown()
                            route = MainRoute.SOS
                        }
                    }
                }

                when {
                    !appState.prefsLoaded -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(AppBackground)
                        )
                    }

                    route == MainRoute.SOS -> {
                        BackHandler {
                            route = MainRoute.SOS_HOME
                        }
                        SosScreen(
                            ownSos = appState.ownSos,
                            connectedPeerCount = appState.connectedPeers.size,
                            onStartCountdown = {
                                CarrierForegroundService.startForSos(this@MainActivity, fromVisibleScreen = true)
                                DhootaStateRepository.beginSosCountdown()
                            },
                            onCountdownTick = { seconds ->
                                DhootaStateRepository.updateCountdownSeconds(seconds)
                            },
                            onAbortCountdown = {
                                DhootaStateRepository.abortCountdown()
                            },
                            onTriggerSendNow = {
                                val category = runCatching {
                                    EmergencyCategory.valueOf(pendingCategoryName)
                                }.getOrDefault(EmergencyCategory.MEDICAL)
                                triggerSosBroadcast(category, pendingLocationNote)
                            },
                            onCancelActiveSos = {
                                DhootaStateRepository.cancelOwnSos()
                            },
                            onBack = {
                                route = MainRoute.SOS_HOME
                            },
                            localStorageError = appState.localStorageError
                        )
                    }

                    route == MainRoute.BYSTANDER_REPORT -> {
                        BackHandler {
                            route = MainRoute.SOS_HOME
                        }
                        BystanderReportScreen(
                            readiness = appState.radioReadiness,
                            currentLocationFix = currentLocationFix,
                            locationUnavailableReason = locationUnavailableReason,
                            duplicateWarningActive = appState.lastBystanderDuplicateBlocked,
                            onRequestLocationPermission = {
                                DhootaStateRepository.markPermissionScopeRequested("location")
                                locationPermissionLauncher.launch(PermissionAndRadioHelper.fineLocationPermissions())
                            },
                            onSubmitReport = { cat, affectedId, affectedCount, notes, locNote, overrideDup ->
                                lifecycleScope.launch {
                                    val fix = DeviceLocationProvider.requestBestFixForSos(
                                        context = applicationContext,
                                        timeoutMs = 3_000L
                                    )
                                    val unavailable = if (fix == null) {
                                        PermissionAndRadioHelper.resolveLocationUnavailableReason(this@MainActivity)
                                    } else {
                                        null
                                    }
                                    val submitted = DhootaStateRepository.submitBystanderReport(
                                        category = cat,
                                        affectedIdentity = affectedId,
                                        affectedCount = affectedCount,
                                        notes = notes,
                                        userProvidedLocationNote = locNote,
                                        fix = fix,
                                        locationUnavailableReason = unavailable,
                                        allowDuplicateOverride = overrideDup
                                    )
                                    if (submitted) {
                                        CarrierForegroundService.startForSos(this@MainActivity, fromVisibleScreen = true)
                                        route = MainRoute.SOS
                                    }
                                }
                            },
                            onDismissDuplicateWarning = {
                                DhootaStateRepository.clearBystanderDuplicateWarning()
                            },
                            onBack = {
                                route = MainRoute.SOS_HOME
                            }
                        )
                    }

                    route == MainRoute.MY_ALERTS -> {
                        BackHandler {
                            route = MainRoute.SOS_HOME
                        }
                        MyAlertsScreen(
                            activeOwnSos = appState.ownSos,
                            history = appState.myLocalEmergencyHistory,
                            onOpenActiveSos = { route = MainRoute.SOS },
                            onNewSos = { route = MainRoute.SOS_HOME },
                            onBack = { route = MainRoute.SOS_HOME }
                        )
                    }

                    route == MainRoute.CARRIER_HOME -> {
                        BackHandler {
                            route = MainRoute.SOS_HOME
                        }
                        CarrierHomeScreen(
                            state = appState,
                            onToggleCarrying = { enabled ->
                                if (enabled) {
                                    DhootaStateRepository.setCarrierOptedIn(true)
                                    CarrierForegroundService.start(this@MainActivity, fromVisibleScreen = true)
                                } else {
                                    DhootaStateRepository.pauseCarrierWithoutDeletingPendingCustody()
                                    if (appState.ownSos?.phase != SosPhase.ACTIVE) {
                                        CarrierForegroundService.stop(this@MainActivity)
                                    }
                                }
                            },
                            onUpdateUserName = { newName ->
                                DhootaStateRepository.updateUserName(newName)
                                CarrierForegroundService.notifyNameChanged(this@MainActivity)
                            },
                            onToggleSideKeyMode = { enabled ->
                                DhootaStateRepository.setSideKeyMode(enabled)
                            },
                            onOpenSos = {
                                // Initiating SOS NEVER disables Carrier mode
                                route = if (appState.ownSos != null) MainRoute.SOS else MainRoute.SOS_HOME
                            },
                            onOpenAlert = { sosId ->
                                openAlertScreen(sosId)
                            },
                            onRefreshReadiness = {
                                refreshRadioReadiness()
                            },
                            onConfirmPeerVerification = { endpointId ->
                                DhootaStateRepository.confirmPendingPeerVerification(endpointId)
                            },
                            onRejectPeerVerification = { endpointId ->
                                DhootaStateRepository.rejectPendingPeerVerification(endpointId)
                            },
                            onPermissionRequested = { scopeKey ->
                                DhootaStateRepository.markPermissionScopeRequested(scopeKey)
                            },
                            onOpenAppSettings = {
                                startActivity(PermissionAndRadioHelper.createAppSettingsIntent(this@MainActivity))
                            },
                            onOpenBystanderReport = {
                                route = MainRoute.BYSTANDER_REPORT
                            }
                        )
                    }

                    else -> {
                        SosHomeScreen(
                            state = appState,
                            currentLocationFix = currentLocationFix,
                            locationUnavailableReason = locationUnavailableReason,
                            onStartSelfSos = { category, note ->
                                pendingCategoryName = category.name
                                pendingLocationNote = note
                                CarrierForegroundService.startForSos(this@MainActivity, fromVisibleScreen = true)
                                DhootaStateRepository.beginSosCountdown()
                                route = MainRoute.SOS
                            },
                            onOpenBystanderReport = {
                                route = MainRoute.BYSTANDER_REPORT
                            },
                            onOpenMyAlerts = {
                                route = MainRoute.MY_ALERTS
                            },
                            onOpenActiveSos = {
                                route = MainRoute.SOS
                            },
                            onOpenCarrierMode = {
                                route = MainRoute.CARRIER_HOME
                            },
                            onRefreshReadiness = {
                                refreshRadioReadiness()
                            },
                            onPermissionRequested = { scopeKey ->
                                DhootaStateRepository.markPermissionScopeRequested(scopeKey)
                            },
                            onOpenAppSettings = {
                                startActivity(PermissionAndRadioHelper.createAppSettingsIntent(this@MainActivity))
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshRadioReadiness()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recordLaunchDebug(intent, triggeredSideKey = false)
    }

    private fun refreshRadioReadiness() {
        DhootaStateRepository.updateRadioReadiness(
            PermissionAndRadioHelper.checkRadioReadiness(this)
        )
    }

    private fun triggerSosBroadcast(
        category: EmergencyCategory = EmergencyCategory.MEDICAL,
        userProvidedLocationNote: String = ""
    ) {
        lifecycleScope.launch {
            val fix = DeviceLocationProvider.requestBestFixForSos(
                context = applicationContext,
                timeoutMs = 5_000L
            )
            val unavailableReason = if (fix == null) {
                PermissionAndRadioHelper.resolveLocationUnavailableReason(this@MainActivity)
            } else {
                null
            }
            DhootaStateRepository.activateAndBroadcastOwnSos(
                fix = fix,
                category = category,
                userProvidedLocationNote = userProvidedLocationNote,
                locationUnavailableReason = unavailableReason
            )
        }
    }

    private fun openAlertScreen(sosId: String) {
        val alertIntent = Intent(this, AlertActivity::class.java).apply {
            putExtra(EXTRA_ALERT_SOS_ID, sosId)
        }
        startActivity(alertIntent)
    }

    private fun recordLaunchDebug(intent: Intent?, triggeredSideKey: Boolean) {
        DhootaStateRepository.recordLaunchDebug(
            LaunchDebugInfo(
                action = intent?.action,
                flags = intent?.flags ?: 0,
                sourceBounds = intent?.sourceBounds?.toShortString(),
                triggeredSideKey = triggeredSideKey,
                timestampMs = System.currentTimeMillis()
            )
        )
    }
}
