package com.example

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import com.example.core.ActiveSosState
import com.example.core.DhootaAppState
import com.example.core.HeldAlert
import com.example.core.LocationFix
import com.example.core.RadioReadiness
import com.example.core.SosPhase
import com.example.ui.screens.AlertScreen
import com.example.ui.screens.CarrierHomeScreen
import com.example.ui.screens.SetupScreen
import com.example.ui.screens.SosScreen
import com.example.ui.theme.DhootaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DhootaUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun setupScreen_requiresNameAndCompletesSetup() {
        var savedName: String? = null
        composeRule.setContent {
            DhootaTheme {
                SetupScreen(
                    initialName = "",
                    readiness = RadioReadiness(),
                    onRefreshReadiness = {},
                    onCompleteSetup = { savedName = it }
                )
            }
        }

        // Submitting empty name shows validation error and does not complete
        composeRule.onNodeWithTag("setup_continue_button").performScrollTo().performClick()
        assertEquals(null, savedName)
        composeRule.onNodeWithText("Please enter your name to continue.")
            .performScrollTo()
            .assertIsDisplayed()

        // Entering a name completes setup
        composeRule.onNodeWithTag("setup_name_input").performScrollTo().performTextInput("Asha")
        composeRule.onNodeWithTag("setup_continue_button").performScrollTo().performClick()
        assertEquals("Asha", savedName)
    }

    @Test
    fun carrierHome_showsEmptyStatesNoDemoCopyAndTurnOnButtonsWhenRadiosOff() {
        var appState by mutableStateOf(
            DhootaAppState(
                prefsLoaded = true,
                userName = "Asha",
                setupCompleted = true,
                carryingEnabled = false,
                nearbyStatusText = "Turn on Bluetooth and Wi-Fi to connect",
                radioReadiness = RadioReadiness(
                    bluetoothOn = false,
                    wifiOn = false,
                    locationOn = false,
                    hasNearbyPermissions = true
                )
            )
        )

        composeRule.setContent {
            DhootaTheme {
                CarrierHomeScreen(
                    state = appState,
                    onToggleCarrying = {},
                    onUpdateUserName = { updated -> appState = appState.copy(userName = updated) },
                    onToggleSideKeyMode = {},
                    onOpenSos = {},
                    onOpenAlert = {},
                    onRefreshReadiness = {},
                    onPreviewIncomingSos = {}
                )
            }
        }

        // Plain-language Nearby status displayed
        composeRule.onNodeWithTag("home_nearby_status")
            .assertTextContains("Turn on Bluetooth and Wi-Fi to connect")

        // Turn on buttons shown for all three radios with zero crash
        composeRule.onNodeWithTag("radio_turn_on_bluetooth").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("radio_turn_on_wifi").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("radio_turn_on_location").performScrollTo().assertIsDisplayed()

        // Empty states for peers and alerts
        composeRule.onNodeWithTag("home_empty_peers").performScrollTo().assertTextContains("No nearby devices yet")
        composeRule.onNodeWithTag("home_empty_alerts").performScrollTo().assertTextContains("No alerts held")

        // Acceptance #8: zero "Demo" strings anywhere on Home
        assertEquals(0, composeRule.onAllNodesWithText("Demo", substring = true, ignoreCase = true).fetchSemanticsNodes().size)

        // Tap name chip to edit name inline
        composeRule.onNodeWithTag("home_name_chip").performClick()
        composeRule.onNodeWithTag("edit_name_input").performTextClearance()
        composeRule.onNodeWithTag("edit_name_input").performTextInput("Dr. Asha")
        composeRule.onNodeWithTag("edit_name_save_button").performClick()
        assertEquals("Dr. Asha", appState.userName)
    }

    @Test
    fun sosScreen_showsWaitingThenSentReceivedAndHelpIsComing() {
        var sosState by mutableStateOf<ActiveSosState?>(
            ActiveSosState(
                sosId = "sos_ui_1",
                phase = SosPhase.ACTIVE,
                countdownSeconds = 0,
                locationChecked = true,
                locationFix = LocationFix(12.9716, 77.5946, 10f, 1_000L, live = true),
                sentMs = 2_000L
            )
        )
        var cancelled = false

        composeRule.setContent {
            DhootaTheme {
                SosScreen(
                    ownSos = sosState,
                    connectedPeerCount = 0,
                    onStartCountdown = {},
                    onCountdownTick = {},
                    onAbortCountdown = {},
                    onTriggerSendNow = {},
                    onCancelActiveSos = { cancelled = true },
                    onBack = {}
                )
            }
        }

        // 1. Initially waiting for a nearby phone
        composeRule.onNodeWithText("Waiting for a nearby phone").assertIsDisplayed()

        // 2. Sending (PENDING / TRANSPORT_IN_PROGRESS)
        sosState = sosState!!.copy(pendingNodeIds = setOf("car00002"))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Sending to nearby phone").performScrollTo().assertIsDisplayed()

        // 3. Transfer failed -> retry eligible
        sosState = sosState!!.copy(pendingNodeIds = emptySet(), retryEligibleNodeIds = setOf("car00002"))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Transfer failed — will retry").performScrollTo().assertIsDisplayed()

        // 4. Genuine transport completion + volatile application receipt + I'm going
        sosState = sosState!!.copy(
            retryEligibleNodeIds = emptySet(),
            transportCompletedNodeIds = setOf("car00002"),
            receiptSenderIds = setOf("car00002"),
            goingHelpers = mapOf("car00002" to "Rohan")
        )
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Transfer completed (1 nearby phone)").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Received by 1 nearby phone").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Received by the nearby app — storage not yet confirmed")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Peer responded: Rohan").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Reported heading over — arrival & healthcare role unverified")
            .performScrollTo()
            .assertIsDisplayed()

        composeRule.onNodeWithTag("sos_cancel_active_button").performScrollTo().performClick()
        assertTrue(cancelled)
    }

    @Test
    fun alertScreen_displaysVictimDetailsRadarAndActions() {
        var goingClicked = false
        var dismissClicked = false
        val alert = HeldAlert(
            sosId = "sos_alert_1",
            originNodeId = "vic00001",
            victimName = "Meera",
            lat = 12.9720,
            lon = 77.5946,
            accM = 9f,
            fixTimeMs = System.currentTimeMillis() - 3_000L,
            live = true,
            sentMs = System.currentTimeMillis() - 5_000L,
            receivedAtMs = System.currentTimeMillis() - 2_000L,
            hops = 1
        )
        val carrierFix = LocationFix(12.9716, 77.5946, 8f, System.currentTimeMillis(), live = true)

        composeRule.setContent {
            DhootaTheme {
                AlertScreen(
                    alert = alert,
                    carrierLocation = carrierFix,
                    headingDegrees = 0f,
                    onImGoing = { goingClicked = true },
                    onDismiss = { dismissClicked = true }
                )
            }
        }

        composeRule.onNodeWithTag("alert_victim_name").assertTextContains("Meera")
        composeRule.onNodeWithTag("alert_fix_freshness_badge").assertIsDisplayed()
        composeRule.onNodeWithText("LIVE").assertIsDisplayed()
        composeRule.onNodeWithTag("alert_radar_canvas").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("alert_going_button").performScrollTo().performClick()
        assertTrue(goingClicked)
        composeRule.onNodeWithTag("alert_dismiss_button").performScrollTo().performClick()
        assertTrue(dismissClicked)
        composeRule.onNodeWithTag("alert_open_maps_button").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun sosScreen_distinguishesLocalSavedAwaitingCustodyCustodyConfirmedAndStorageError() {
        var sosState by mutableStateOf<ActiveSosState?>(
            ActiveSosState(
                sosId = "sos_m2_ui",
                phase = SosPhase.ACTIVE,
                countdownSeconds = 0,
                locationChecked = true,
                locationFix = LocationFix(12.9716, 77.5946, 10f, 1_000L, live = true),
                sentMs = 2_000L,
                savedLocally = true,
                transportCompletedNodeIds = setOf("car00002")
            )
        )
        var storageError by mutableStateOf<String?>("Local key invalidated; records preserved")

        composeRule.setContent {
            DhootaTheme {
                SosScreen(
                    ownSos = sosState,
                    connectedPeerCount = 1,
                    onStartCountdown = {},
                    onCountdownTick = {},
                    onAbortCountdown = {},
                    onTriggerSendNow = {},
                    onCancelActiveSos = {},
                    onBack = {},
                    localStorageError = storageError
                )
            }
        }

        // Local storage error banner, Saved on this phone, and Awaiting custody acknowledgement shown
        composeRule.onNodeWithTag("sos_storage_error_banner").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Saved on this phone").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Transport transfer completed — awaiting custody acknowledgement", substring = true)
            .performScrollTo()
            .assertIsDisplayed()

        // Once matching CUSTODY_ACK arrives, distinct durable custody row appears with honest scope copy
        storageError = null
        sosState = sosState!!.copy(custodyConfirmedNodeIds = setOf("car00002"))
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Custody acknowledgement received (1 nearby phone)")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Stored by nearby app (unauthenticated peer) — not a healthcare responder")
            .performScrollTo()
            .assertIsDisplayed()
    }
}
