package com.quranlite

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.widget.Toast

class PlayerService : Service(), AudioManager.OnAudioFocusChangeListener {

    interface Listener { fun onStateChanged() }
    inner class LocalBinder : Binder() { val service: PlayerService get() = this@PlayerService }

    private val binder = LocalBinder()
    var listener: Listener? = null

    private var player: MediaPlayer? = null
    private var prepared = false
    private var playWhenReady = false
    private var pendingSeek = 0
    private var resumeOnFocusGain = false
    private var foreground = false

    private lateinit var prefs: SharedPreferences
    private lateinit var session: MediaSession
    private lateinit var am: AudioManager
    private lateinit var nm: NotificationManager
    private lateinit var focusRequest: AudioFocusRequest

    var uris: List<Uri> = emptyList(); private set
    var names: List<String> = emptyList(); private set
    var index = -1; private set
    /** إجمالي مرات التشغيل، 0 = تكرار مستمر */
    var repeatTotal = 1; private set
    var repeatLeft = 1; private set

    val isPlaying get() = try { player?.isPlaying == true } catch (e: IllegalStateException) { false }
    val position get() = if (prepared) try { player!!.currentPosition } catch (e: Exception) { 0 } else pendingSeek
    val duration get() = if (prepared) try { player!!.duration } catch (e: Exception) { 0 } else 0
    val currentName get() = names.getOrNull(index) ?: ""

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { pause() }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("ql", MODE_PRIVATE)
        am = getSystemService(AUDIO_SERVICE) as AudioManager
        nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(ATTRS).setOnAudioFocusChangeListener(this).build()

        session = MediaSession(this, "QuranLite").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onSkipToNext() = next()
                override fun onSkipToPrevious() = previous()
                override fun onSeekTo(pos: Long) = seekTo(pos.toInt())
                override fun onStop() = pause()
            })
            isActive = true
        }

        val f = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisyReceiver, f, RECEIVER_NOT_EXPORTED)
        else registerReceiver(noisyReceiver, f)

        // استعادة آخر قائمة وآخر ملف
        repeatTotal = prefs.getInt("repeat", 1); repeatLeft = repeatTotal
        val u = prefs.getString("uris", "")!!
        if (u.isNotEmpty()) {
            uris = u.split('\n').map(Uri::parse)
            names = prefs.getString("names", "")!!.split('\n')
            if (names.size != uris.size) names = uris.map { it.lastPathSegment ?: "" }
            val i = prefs.getInt("index", 0).coerceIn(0, uris.size - 1)
            load(i, prefs.getInt("pos", 0), false)
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACT_TOGGLE -> if (isPlaying) pause() else play()
            ACT_NEXT -> next()
            ACT_PREV -> previous()
        }
        return START_NOT_STICKY
    }

    // ---------------- القائمة ----------------
    fun setPlaylist(newUris: List<Uri>, newNames: List<String>) {
        uris = newUris; names = newNames
        prefs.edit().putString("uris", uris.joinToString("\n"))
            .putString("names", names.joinToString("\n")).apply()
        repeatLeft = repeatTotal
        if (uris.isNotEmpty()) load(0, 0, true)
    }

    fun playAt(i: Int) { repeatLeft = repeatTotal; load(i, 0, true) }

    private fun load(i: Int, startPos: Int, autoplay: Boolean) {
        if (i !in uris.indices) return
        releasePlayer()
        index = i; prepared = false; pendingSeek = startPos; playWhenReady = autoplay
        prefs.edit().putInt("index", i).putInt("pos", startPos).apply()
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(ATTRS)
            mp.setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
            mp.setDataSource(this, uris[i])
            mp.setOnPreparedListener {
                prepared = true
                if (pendingSeek > 0) it.seekTo(pendingSeek)
                if (playWhenReady) play() else updateAll()
            }
            mp.setOnCompletionListener { onCompleted() }
            mp.setOnErrorListener { _, _, _ -> onFailed(); true }
            mp.prepareAsync()
        } catch (e: Exception) { onFailed() }
        updateAll()
    }

    private fun onFailed() {
        releasePlayer()
        Toast.makeText(this, R.string.cannot_play, Toast.LENGTH_SHORT).show()
        stopFg(); updateAll()
    }

    // ---------------- التكرار ----------------
    fun setRepeat(total: Int) {
        repeatTotal = total.coerceAtLeast(0); repeatLeft = repeatTotal
        prefs.edit().putInt("repeat", repeatTotal).apply()
        updateAll()
    }

    private fun onCompleted() {
        val mp = player ?: return
        if (repeatTotal == 0 || --repeatLeft > 0) {
            mp.seekTo(0); mp.start()                 // إعادة تلقائية دون تدخل
        } else {
            repeatLeft = repeatTotal                 // انتهى العدد: توقف
            mp.seekTo(0)
            prefs.edit().putInt("pos", 0).apply()
            abandonFocus(); stopFg()
        }
        updateAll()
    }

    // ---------------- التحكم ----------------
    fun play() {
        val mp = player
        if (mp == null) { if (index in uris.indices) load(index, pendingSeek, true); return }
        if (!prepared) { playWhenReady = true; return }
        if (am.requestAudioFocus(focusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        mp.start()
        startFg()
        updateAll()
    }

    fun pause() {
        playWhenReady = false
        if (isPlaying) player?.pause()
        savePosition()
        stopFg()
        updateAll()
    }

    fun next() { if (uris.isNotEmpty()) playAt((index + 1) % uris.size) }
    fun previous() {
        if (uris.isEmpty()) return
        if (position > 3000) { seekTo(0); return }
        playAt((index - 1 + uris.size) % uris.size)
    }

    fun seekTo(ms: Int) {
        if (prepared) player?.seekTo(ms) else pendingSeek = ms
        updateAll()
    }

    fun savePosition() {
        if (index >= 0) prefs.edit().putInt("index", index).putInt("pos", position).apply()
    }

    override fun onAudioFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> { resumeOnFocusGain = false; pause() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { if (isPlaying) { resumeOnFocusGain = true; pause() } }
            AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocusGain) { resumeOnFocusGain = false; play() }
        }
    }

    private fun abandonFocus() { am.abandonAudioFocusRequest(focusRequest) }

    // ---------------- الإشعار والجلسة ----------------
    private fun startFg() {
        if (!foreground) startForegroundService(Intent(this, PlayerService::class.java))
        val n = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 29)
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(NOTIF_ID, n)
            foreground = true
        } catch (e: Exception) { nm.notify(NOTIF_ID, n) }
    }

    private fun stopFg() {
        if (foreground) { stopForeground(STOP_FOREGROUND_DETACH); foreground = false }
    }

    private fun updateAll() {
        val playing = isPlaying
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO or
                        PlaybackState.ACTION_STOP)
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    position.toLong(), 1f)
                .build()
        )
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, currentName)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, getString(R.string.app_name))
                .putLong(MediaMetadata.METADATA_KEY_DURATION, duration.toLong())
                .build()
        )
        if (index >= 0 && (foreground || nm.activeNotifications.any { it.id == NOTIF_ID }))
            nm.notify(NOTIF_ID, buildNotification())
        listener?.onStateChanged()
    }

    fun repeatText(): String =
        if (repeatTotal == 0) getString(R.string.repeat_infinite_status)
        else getString(R.string.repeat_left, repeatLeft, repeatTotal)

    private fun buildNotification(): Notification {
        val playing = isPlaying
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle(currentName)
            .setContentText(repeatText())
            .setContentIntent(open)
            .setOngoing(playing)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(action(R.drawable.ic_prev, R.string.prev, ACT_PREV, 1))
            .addAction(action(if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                if (playing) R.string.pause else R.string.play, ACT_TOGGLE, 2))
            .addAction(action(R.drawable.ic_next, R.string.next, ACT_NEXT, 3))
            .setStyle(Notification.MediaStyle()
                .setMediaSession(session.sessionToken)
                .setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    private fun action(icon: Int, title: Int, act: String, code: Int): Notification.Action {
        val pi = PendingIntent.getService(this, code,
            Intent(this, PlayerService::class.java).setAction(act),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(Icon.createWithResource(this, icon), getString(title), pi).build()
    }

    // ---------------- الإنهاء ----------------
    private fun releasePlayer() {
        player?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        player = null; prepared = false
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!isPlaying) { savePosition(); nm.cancel(NOTIF_ID); stopSelf() }
    }

    override fun onDestroy() {
        savePosition()
        try { unregisterReceiver(noisyReceiver) } catch (_: Exception) {}
        abandonFocus()
        releasePlayer()
        session.release()
        nm.cancel(NOTIF_ID)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "playback"
        private const val NOTIF_ID = 1
        const val ACT_TOGGLE = "com.quranlite.TOGGLE"
        const val ACT_NEXT = "com.quranlite.NEXT"
        const val ACT_PREV = "com.quranlite.PREV"
        private val ATTRS: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}
