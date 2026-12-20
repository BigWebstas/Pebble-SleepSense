package net.webstas.sleepsense

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log

private const val TAG = "WhiteNoiseMedia"
private const val CHANNEL = "sound_player"
private const val NOTIFICATION_ID = 7
private const val ACTION_TOGGLE = "net.webstas.sleepsense.SOUND_TOGGLE"
private const val ACTION_DISMISS = "net.webstas.sleepsense.SOUND_DISMISS"

/**
 * Makes the sleep sound behave like any music player: a media session (so headphone and Bluetooth buttons,
 * the lock screen and the quick settings player can play and pause it), a media notification, and audio
 * focus (another player starting pauses it, a phone call pauses it until the call ends).
 */
object WhiteNoiseMedia {
    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var session: MediaSession? = null
    private var focus: AudioFocusRequest? = null
    private var resumeOnFocus = false // paused by a call or similar, to play again when it ends

    private val listener: (Boolean) -> Unit = { playing -> main.post { onPlayingChanged(playing) } }

    /** Hooks up to the player; safe to call every time it starts. */
    fun attach(context: Context) {
        if (app != null) return
        app = context.applicationContext
        WhiteNoisePlayer.addListener(listener)
    }

    private fun ensureSession(context: Context): MediaSession =
        session ?: MediaSession(context, "SleepSense sound").also { s ->
            s.setCallback(object : MediaSession.Callback() {
                override fun onPlay() = WhiteNoisePlayer.start(context)
                override fun onPause() = WhiteNoisePlayer.stop()
                override fun onStop() = WhiteNoisePlayer.stop()
            }, main)
            s.setSessionActivity(
                PendingIntent.getActivity(
                    context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            session = s
        }

    private fun onPlayingChanged(playing: Boolean) {
        val context = app ?: return
        if (!playing && session == null) return // never played yet: nothing to show
        val s = ensureSession(context)
        if (playing) {
            resumeOnFocus = false
            requestFocus(context)
        } else if (!resumeOnFocus) {
            abandonFocus(context)
        }
        s.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title(context))
                .putString(MediaMetadata.METADATA_KEY_ARTIST, context.getString(R.string.app_name))
                .build(),
        )
        s.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP)
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build(),
        )
        s.isActive = true
        showNotification(context, s, playing)
    }

    private fun title(context: Context): String =
        if (WhiteNoisePrefs.useFiles(context) && WhiteNoisePrefs.files(context).isNotEmpty()) {
            context.getString(R.string.white_noise_section)
        } else {
            context.getString(WhiteNoisePrefs.sound(context).titleRes)
        }

    private fun showNotification(context: Context, s: MediaSession, playing: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.white_noise_section), NotificationManager.IMPORTANCE_LOW),
        )
        val toggle = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(context, if (playing) R.drawable.ic_pause else R.drawable.ic_play_arrow),
            context.getString(if (playing) R.string.white_noise_stop_button else R.string.white_noise_play_button),
            broadcast(context, ACTION_TOGGLE, 1),
        ).build()
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_graphic_eq)
            .setContentTitle(title(context))
            .setContentText(context.getString(R.string.app_name))
            .setContentIntent(s.controller.sessionActivity)
            .setDeleteIntent(broadcast(context, ACTION_DISMISS, 2))
            .setOngoing(playing)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(toggle)
            .setStyle(Notification.MediaStyle().setMediaSession(s.sessionToken).setShowActionsInCompactView(0))
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "no notification permission: $e")
        }
    }

    private fun broadcast(context: Context, action: String, code: Int) = PendingIntent.getBroadcast(
        context, code, Intent(action).setClass(context, WhiteNoiseMediaReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    /** The paused notification was swiped away: let go of the media controls until the next play. */
    internal fun dismiss(context: Context) {
        if (WhiteNoisePlayer.isPlaying) return
        resumeOnFocus = false
        abandonFocus(context)
        session?.release()
        session = null
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    private val focusChange = AudioManager.OnAudioFocusChangeListener { change ->
        val context = app ?: return@OnAudioFocusChangeListener
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                Log.i(TAG, "another player took the audio, pausing")
                resumeOnFocus = false
                WhiteNoisePlayer.stop()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (WhiteNoisePlayer.isPlaying) {
                Log.i(TAG, "audio interrupted, pausing until it ends")
                resumeOnFocus = true
                WhiteNoisePlayer.stop()
            }
            AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocus) {
                resumeOnFocus = false
                WhiteNoisePlayer.start(context)
            }
            // Ducking (a notification sound) is done by the system on its own
        }
    }

    private fun requestFocus(context: Context) {
        if (focus != null) return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusChange, main)
            .build()
        val result = context.getSystemService(AudioManager::class.java).requestAudioFocus(request)
        Log.i(TAG, "audio focus -> $result")
        focus = request
    }

    private fun abandonFocus(context: Context) {
        focus?.let { context.getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }
        focus = null
    }
}

/** The play/pause button on the media notification, and swiping the paused notification away. */
class WhiteNoiseMediaReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_TOGGLE -> if (WhiteNoisePlayer.isPlaying) WhiteNoisePlayer.stop() else WhiteNoisePlayer.start(context.applicationContext)
            ACTION_DISMISS -> WhiteNoiseMedia.dismiss(context.applicationContext)
        }
    }
}
