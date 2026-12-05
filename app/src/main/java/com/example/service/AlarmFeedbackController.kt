package com.example.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Service-owned emergency alarm & vibration controller.
 * - Uses AudioAttributes.USAGE_ALARM on STREAM_ALARM so it rings even on a silent phone.
 * - Temporarily raises STREAM_ALARM to maximum volume while ringing and restores it afterward.
 * - Keeps sounding until I'm going, Dismiss, CANCEL, victim cancel, or service destroy.
 */
class AlarmFeedbackController(private val context: Context) {

    private val lock = Any()
    private val activeAlertIds = LinkedHashSet<String>()
    private var mediaPlayer: MediaPlayer? = null
    private var savedAlarmVolume: Int? = null

    fun startForAlert(sosId: String) {
        synchronized(lock) {
            val wasEmpty = activeAlertIds.isEmpty()
            activeAlertIds.add(sosId)
            if (wasEmpty) {
                raiseAlarmVolumeToMax()
                startAlarmAudio()
                startVibration()
            }
        }
    }

    fun stopForAlert(sosId: String) {
        synchronized(lock) {
            activeAlertIds.remove(sosId)
            if (activeAlertIds.isEmpty()) {
                stopAllInternal()
            }
        }
    }

    fun stopAll() {
        synchronized(lock) {
            activeAlertIds.clear()
            stopAllInternal()
        }
    }

    private fun raiseAlarmVolumeToMax() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (savedAlarmVolume == null) {
                savedAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
            }
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            am.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
        }
    }

    private fun restoreAlarmVolume() {
        val prev = savedAlarmVolume ?: return
        savedAlarmVolume = null
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            am.setStreamVolume(AudioManager.STREAM_ALARM, prev, 0)
        }
    }

    private fun startAlarmAudio() {
        stopMediaPlayer()
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ?: return

        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val player = MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(context, uri)
                isLooping = true
                prepare()
                start()
            }
            mediaPlayer = player
        }
    }

    private fun startVibration() {
        val vibrator = getVibrator() ?: return
        if (!vibrator.hasVibrator()) return
        val pattern = longArrayOf(0L, 600L, 300L, 600L, 300L, 900L, 600L)
        runCatching {
            val effect = VibrationEffect.createWaveform(pattern, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = android.os.VibrationAttributes.Builder()
                    .setUsage(android.os.VibrationAttributes.USAGE_ALARM)
                    .build()
                vibrator.vibrate(effect, attrs)
            } else {
                @Suppress("DEPRECATION")
                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, audioAttrs)
            }
        }
    }

    private fun stopAllInternal() {
        stopMediaPlayer()
        runCatching { getVibrator()?.cancel() }
        restoreAlarmVolume()
    }

    private fun stopMediaPlayer() {
        val player = mediaPlayer
        mediaPlayer = null
        if (player != null) {
            runCatching { if (player.isPlaying) player.stop() }
            runCatching { player.release() }
        }
    }

    private fun getVibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
}
