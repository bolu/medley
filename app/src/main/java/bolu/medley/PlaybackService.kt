package bolu.medley

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import java.io.File

class PlaybackService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): PlaybackService = this@PlaybackService
    }

    private val binder = LocalBinder()
    private var mediaPlayer: MediaPlayer? = null
    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var audioManager: AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if ((focusChange == AudioManager.AUDIOFOCUS_LOSS) ||
            (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        ) {
            pause()
        }
    }

    var onCompletionCallback: (() -> Unit)? = null
    private var currentSpeed: Float = 1.0f

    companion object {
        const val CHANNEL_ID = "medley_channel"
        const val NOTIF_ID = 1
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager

        val channel = NotificationChannel(
            CHANNEL_ID,
            "Medley",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        mediaSession = MediaSessionCompat(this, "MedleySession").apply {
            isActive = true
        }

        startForeground(NOTIF_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("from_notification", true)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Sing a theme")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun requestFocus(): Boolean {
        if (audioFocusRequest == null) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()
        }
        return audioManager.requestAudioFocus(audioFocusRequest!!) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun updatePlaybackState(state: Int, pos: Long) {
        mediaSession.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setState(state, pos, 1f)
                .build()
        )
    }

    fun setSpeed(speed: Float) {
        currentSpeed = speed
        mediaPlayer?.let { mp ->
            try {
                if (mp.isPlaying) {
                    val params = mp.playbackParams
                    params.speed = speed
                    mp.playbackParams = params
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun playUri(context: Context, uri: Uri, startPositionMs: Int = 0, startPositionFraction: Float? = null) {
        stop()
        if (!requestFocus()) return

        try {
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                if (uri.scheme == "file" || uri.scheme == null) {
                    val path = uri.path
                    if (path != null && File(path).exists()) {
                        setDataSource(path)
                    } else {
                        setDataSource(context, uri)
                    }
                } else {
                    setDataSource(context, uri)
                }
                prepare()

                val dur = duration
                val targetMs = when {
                    (startPositionFraction != null) && (dur > 0) -> (startPositionFraction * dur).toInt()
                    startPositionMs > 0 -> startPositionMs
                    else -> 0
                }

                if (targetMs > 0) {
                    seekTo(targetMs)
                }
                setOnCompletionListener {
                    val durLong = try { duration.toLong() } catch (_: Exception) { 0L }
                    updatePlaybackState(PlaybackStateCompat.STATE_STOPPED, durLong)
                    onCompletionCallback?.invoke()
                }
                setOnErrorListener { _, _, _ ->
                    true
                }
                start()
                if (currentSpeed != 1.0f) {
                    try {
                        val params = playbackParams
                        params.speed = currentSpeed
                        playbackParams = params
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
                updatePlaybackState(PlaybackStateCompat.STATE_PLAYING, currentPosition.toLong())
            }
        } catch (e: Exception) {
            e.printStackTrace()
            stop()
        }
    }

    fun playFile(file: File, startPositionMs: Int = 0, startPositionFraction: Float? = null) {
        playUri(this, Uri.fromFile(file), startPositionMs, startPositionFraction)
    }

    fun seekAndPlay(positionMs: Int) {
        mediaPlayer?.let { mp ->
            if (!requestFocus()) return
            mp.seekTo(positionMs)
            if (!mp.isPlaying) {
                mp.start()
            }
            if (currentSpeed != 1.0f) {
                try {
                    val params = mp.playbackParams
                    params.speed = currentSpeed
                    mp.playbackParams = params
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            updatePlaybackState(PlaybackStateCompat.STATE_PLAYING, positionMs.toLong())
        }
    }

    fun pause() {
        mediaPlayer?.let { mp ->
            if (mp.isPlaying) {
                mp.pause()
                updatePlaybackState(PlaybackStateCompat.STATE_PAUSED, mp.currentPosition.toLong())
            }
        }
    }

    fun stop() {
        mediaPlayer?.let { mp ->
            if (mp.isPlaying) {
                mp.stop()
            }
            mp.release()
        }
        mediaPlayer = null
        updatePlaybackState(PlaybackStateCompat.STATE_STOPPED, 0L)
    }

    fun getCurrentPosition(): Int = mediaPlayer?.currentPosition ?: 0
    fun getDuration(): Int = mediaPlayer?.duration ?: 0
    fun isPlaying(): Boolean = mediaPlayer?.isPlaying == true

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        stop()
        audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        mediaSession.release()
        super.onDestroy()
    }
}