package com.cockpit.launcher

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Base64
import android.view.KeyEvent
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class ApexMediaListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) {
            instance = null
        }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var instance: ApexMediaListenerService? = null

        fun hasNotificationAccess(context: Context): Boolean {
            return try {
                val flat = Settings.Secure.getString(
                    context.contentResolver,
                    "enabled_notification_listeners"
                ) ?: return false
                val target = ComponentName(context, ApexMediaListenerService::class.java)
                flat.split(":").any { entry ->
                    ComponentName.unflattenFromString(entry) == target
                }
            } catch (_: Throwable) {
                false
            }
        }

        private fun getActiveController(context: Context): MediaController? {
            if (!hasNotificationAccess(context)) return null
            return try {
                val mgr = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
                    ?: return null
                val component = ComponentName(context, ApexMediaListenerService::class.java)
                val controllers = mgr.getActiveSessions(component)
                controllers.firstOrNull {
                    it.playbackState?.state == PlaybackState.STATE_PLAYING
                } ?: controllers.firstOrNull()
            } catch (_: Throwable) {
                null
            }
        }

        fun getSessionSnapshotJson(context: Context): String {
            val accessGranted = hasNotificationAccess(context)
            val controller = getActiveController(context)
            val metadata = controller?.metadata
            val pbState = controller?.playbackState

            val isPlaying = pbState?.state == PlaybackState.STATE_PLAYING
            val hasSession = controller != null
            val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                ?: ""
            val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?: ""
            val album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
            val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            val positionMs = pbState?.position ?: 0L

            var artworkDataUrl = ""
            if (metadata != null) {
                try {
                    val bmp = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                        ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
                        ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
                    if (bmp != null) {
                        val scaled = Bitmap.createScaledBitmap(bmp, 128, 128, true)
                        val out = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 76, out)
                        if (scaled !== bmp) scaled.recycle()
                        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                        artworkDataUrl = "data:image/jpeg;base64,$b64"
                    }
                } catch (_: Throwable) {
                    artworkDataUrl = ""
                }
            }

            return JSONObject().apply {
                put("accessGranted", accessGranted)
                put("hasSession", hasSession)
                put("isPlaying", isPlaying)
                put("title", title)
                put("artist", artist)
                put("album", album)
                put("durationMs", durationMs.coerceAtLeast(0L))
                put("positionMs", positionMs.coerceAtLeast(0L))
                put("artwork", artworkDataUrl)
                put("sourceLabel", resolveSourceLabel(context, controller?.packageName))
                put("projectionMode", resolveProjectionMode(controller?.packageName))
            }.toString()
        }

        private fun resolveProjectionMode(packageName: String?): String {
            return when (packageName) {
                "com.shihab.diplay" -> "carplay"
                "gb.xxy.hr", "gb.xxy.trial", "com.google.android.projection.gearhead" -> "android_auto"
                else -> ""
            }
        }

        private fun resolveSourceLabel(context: Context, packageName: String?): String {
            if (packageName.isNullOrBlank()) return ""
            return try {
                val pm = context.packageManager
                val info = pm.getApplicationInfo(packageName, 0)
                pm.getApplicationLabel(info)?.toString()?.trim() ?: ""
            } catch (_: Throwable) {
                ""
            }
        }

        fun sendCommand(context: Context, action: String): Boolean {
            val controller = getActiveController(context)
            if (controller != null) {
                try {
                    val controls = controller.transportControls
                    when (action) {
                        "next" -> controls.skipToNext()
                        "previous" -> controls.skipToPrevious()
                        "play" -> controls.play()
                        "pause" -> controls.pause()
                        "play_pause" -> {
                            val playing = controller.playbackState?.state == PlaybackState.STATE_PLAYING
                            if (playing) controls.pause() else controls.play()
                        }
                        else -> return false
                    }
                    return true
                } catch (_: Throwable) {
                }
            }

            val keyCode = when (action) {
                "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                else -> return false
            }
            return try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    ?: return false
                val t = SystemClock.uptimeMillis()
                am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, keyCode, 0))
                am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, keyCode, 0))
                true
            } catch (_: Throwable) {
                false
            }
        }
    }
}
