package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.example.AlertActivity
import com.example.MainActivity
import com.example.R
import com.example.core.EXTRA_ALERT_SOS_ID
import com.example.core.EXTRA_FROM_NOTIFICATION
import com.example.core.HeldAlert

/**
 * Creates persistent carrier and incoming SOS full-screen/heads-up notifications.
 * Every PendingIntent created here attaches EXTRA_FROM_NOTIFICATION = true so side-key
 * launch fallback never misinterprets a notification tap as a hardware side-key press.
 */
object AlertNotificationHelper {

    const val CARRIER_CHANNEL_ID = "dhoota_carrier_channel"
    const val SOS_ALERT_CHANNEL_ID = "dhoota_sos_alert_channel"
    const val CARRIER_NOTIFICATION_ID = 1001

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        val carrierChannel = NotificationChannel(
            CARRIER_CHANNEL_ID,
            context.getString(R.string.notif_channel_carrier_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.notif_channel_carrier_desc)
            setShowBadge(false)
        }

        // Silent channel sound because AlarmFeedbackController owns USAGE_ALARM max-volume ringing.
        // VISIBILITY_PRIVATE protects sensitive emergency metadata on locked screens.
        val sosChannel = NotificationChannel(
            SOS_ALERT_CHANNEL_ID,
            context.getString(R.string.notif_channel_sos_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.notif_channel_sos_desc)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            enableVibration(false)
            setSound(null, null)
            setBypassDnd(true)
        }

        nm.createNotificationChannel(carrierChannel)
        nm.createNotificationChannel(sosChannel)
    }

    fun buildCarrierForegroundNotification(
        context: Context,
        peerCount: Int,
        heldAlertCount: Int,
        statusLine: String,
        carryingEnabled: Boolean = true,
        sosActive: Boolean = false
    ): Notification {
        ensureChannels(context)
        val openHomeIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_FROM_NOTIFICATION, true)
        }
        val contentPi = PendingIntent.getActivity(
            context,
            CARRIER_NOTIFICATION_ID,
            openHomeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = when {
            sosActive && carryingEnabled -> "DHOOTA SOS & Carrying Active"
            sosActive -> "DHOOTA SOS Broadcast Active"
            carryingEnabled -> "DHOOTA Carrying Active"
            else -> "DHOOTA Emergency Radio"
        }

        val summary = buildString {
            append(if (peerCount == 1) "1 nearby phone" else "$peerCount nearby phones")
            if (heldAlertCount > 0) {
                append(" · ")
                append(if (heldAlertCount == 1) "1 alert held" else "$heldAlertCount alerts held")
            }
            if (statusLine.isNotBlank()) {
                append(" · ")
                append(statusLine)
            }
        }

        return NotificationCompat.Builder(context, CARRIER_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentPi)
            .build()
    }

    fun postIncomingSosNotification(context: Context, alert: HeldAlert) {
        ensureChannels(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val notifId = alertNotificationId(alert.sosId)

        val alertIntent = Intent(context, AlertActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_ALERT_SOS_ID, alert.sosId)
            putExtra(EXTRA_FROM_NOTIFICATION, true)
        }
        val fullScreenPi = PendingIntent.getActivity(
            context,
            notifId,
            alertIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isEncryptedEnvelope = alert.payloadEncryptedForOthers
        val contentTitle = if (isEncryptedEnvelope) {
            "Encrypted DHOOTA Alert"
        } else {
            "DHOOTA Emergency Alert"
        }
        val locationSummary = when {
            isEncryptedEnvelope -> "Encrypted emergency packet held for forwarding · Victim details protected"
            alert.hasCoordinates -> {
                val tag = if (alert.live) "LIVE" else "LAST KNOWN"
                "$tag location attached · Open app to view details & respond"
            }
            else -> "Location unavailable · Open app to view alert & respond"
        }

        // Redacted lock-screen version: NEVER reveals victim names, categories, or coordinates when locked.
        val publicLockScreenNotification = NotificationCompat.Builder(context, SOS_ALERT_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("DHOOTA Emergency Alert")
            .setContentText("Unlock device to view details")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        val builder = NotificationCompat.Builder(context, SOS_ALERT_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(contentTitle)
            .setContentText(locationSummary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(locationSummary))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicLockScreenNotification)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(fullScreenPi)

        if (PermissionAndRadioHelper.canUseFullScreenIntent(context)) {
            builder.setFullScreenIntent(fullScreenPi, true)
        }

        runCatching { nm.notify(notifId, builder.build()) }

        // If device screen is unlocked or full-screen intent is permitted, launch AlertActivity only for plaintext/authorized alerts
        if (!isEncryptedEnvelope && PermissionAndRadioHelper.canUseFullScreenIntent(context)) {
            runCatching { context.startActivity(alertIntent) }
        }
    }

    fun cancelSosNotification(context: Context, sosId: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(alertNotificationId(sosId)) }
    }

    fun alertNotificationId(sosId: String): Int = 2000 + (sosId.hashCode() and 0x7FFF)
}
