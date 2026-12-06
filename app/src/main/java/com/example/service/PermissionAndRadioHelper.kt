package com.example.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.example.core.RadioReadiness

object PermissionAndRadioHelper {

    fun nearbyRadioPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.NEARBY_WIFI_DEVICES
        )
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        else -> arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
    }

    fun fineLocationPermissions(): Array<String> = arrayOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION
    )

    fun notificationPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            emptyArray()
        }

    fun hasNearbyPermissions(context: Context): Boolean {
        val perms = nearbyRadioPermissions()
        val radioGranted = perms.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        // Nearby Connections on Android < 13 also requires location permission for BLE/Wi-Fi scan
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            radioGranted
        } else {
            radioGranted && hasAnyLocationPermission(context)
        }
    }

    fun hasFineLocation(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun hasCoarseLocation(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun hasAnyLocationPermission(context: Context): Boolean =
        hasFineLocation(context) || hasCoarseLocation(context)

    fun hasNotificationPermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    fun canUseFullScreenIntent(context: Context): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            nm.canUseFullScreenIntent()
        } else {
            true
        }
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun isBluetoothEnabled(context: Context): Boolean {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return runCatching { bm?.adapter?.isEnabled == true }.getOrDefault(false)
    }

    fun isWifiEnabled(context: Context): Boolean {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        return runCatching { wm?.isWifiEnabled == true }.getOrDefault(false)
    }

    fun isLocationEnabled(context: Context): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                lm.isLocationEnabled
            } else {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }
        }.getOrDefault(false)
    }

    fun checkRadioReadiness(context: Context): RadioReadiness = RadioReadiness(
        bluetoothOn = isBluetoothEnabled(context),
        wifiOn = isWifiEnabled(context),
        locationOn = isLocationEnabled(context),
        hasNearbyPermissions = hasNearbyPermissions(context),
        hasFineLocation = hasFineLocation(context),
        hasNotificationPermission = hasNotificationPermission(context),
        canUseFullScreenIntent = canUseFullScreenIntent(context),
        isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations(context)
    )

    fun resolveLocationUnavailableReason(context: Context): String = when {
        !hasAnyLocationPermission(context) -> "Location permission denied — grant permission or type a landmark"
        !isLocationEnabled(context) -> "Location services are turned off — enable GPS or type a landmark"
        else -> "GPS fix unavailable yet — SOS sent safely without fabricated coordinates"
    }

    fun isPermissionGroupPermanentlyDenied(
        activity: Activity?,
        permissions: Array<String>,
        allGranted: Boolean,
        wasRequestedBefore: Boolean
    ): Boolean {
        if (allGranted || !wasRequestedBefore || permissions.isEmpty() || activity == null) return false
        return permissions.none { perm ->
            ContextCompat.checkSelfPermission(activity, perm) == PackageManager.PERMISSION_GRANTED
        } && permissions.none { perm ->
            ActivityCompat.shouldShowRequestPermissionRationale(activity, perm)
        }
    }

    fun createAppSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
}

/**
 * Pure, unit-testable evaluator for the optional Side-key fallback trigger.
 */
object SideKeyLaunchEvaluator {
    fun shouldTriggerSideKeySos(
        sideKeyModeEnabled: Boolean,
        setupCompleted: Boolean,
        isFreshLaunch: Boolean,
        fromNotification: Boolean,
        hasSourceBounds: Boolean
    ): Boolean {
        if (!sideKeyModeEnabled) return false
        if (!setupCompleted) return false
        if (!isFreshLaunch) return false
        if (fromNotification) return false
        return !hasSourceBounds
    }
}

/**
 * Pure, unit-testable foreground service type selector and SecurityException fallback.
 * Adds FOREGROUND_SERVICE_TYPE_LOCATION only when started from a visible screen AND location
 * permission is granted; falls back cleanly to connectedDevice-only on SecurityException.
 */
@SuppressLint("InlinedApi")
object ForegroundServiceTypeResolver {
    const val TYPE_CONNECTED_DEVICE: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
    const val TYPE_LOCATION: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION

    fun resolveDesiredTypes(
        fromVisibleScreen: Boolean,
        hasLocationPermission: Boolean
    ): Int {
        return if (fromVisibleScreen && hasLocationPermission) {
            TYPE_CONNECTED_DEVICE or TYPE_LOCATION
        } else {
            TYPE_CONNECTED_DEVICE
        }
    }

    fun startForegroundWithFallback(
        desiredTypes: Int,
        startFn: (Int) -> Unit
    ): Int {
        return try {
            startFn(desiredTypes)
            desiredTypes
        } catch (se: SecurityException) {
            if (desiredTypes != TYPE_CONNECTED_DEVICE) {
                startFn(TYPE_CONNECTED_DEVICE)
                TYPE_CONNECTED_DEVICE
            } else {
                throw se
            }
        }
    }
}
