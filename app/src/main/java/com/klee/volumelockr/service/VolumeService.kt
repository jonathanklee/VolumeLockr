package com.klee.volumelockr.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.media.AudioManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.annotation.WorkerThread
import androidx.preference.PreferenceManager
import com.klee.volumelockr.R
import com.klee.volumelockr.ui.MainActivity
import com.klee.volumelockr.ui.SettingsFragment.Companion.ALLOW_LOWER_PREFERENCE
import com.klee.volumelockr.ui.SettingsFragment.Companion.DISABLE_NOTIFICATION_TAP_PREFERENCE
import com.klee.volumelockr.ui.Volume

class VolumeService : Service() {

    companion object {
        private const val TAG = "VolumeService"
        private const val LOCKING_THREAD_NAME = "VolumeLocking"
        const val NOTIFICATION_TITLE = "VolumeLockr"
        const val NOTIFICATION_DESCRIPTION = "Service is running in background"
        const val NOTIFICATION_CHANNEL_ID = "VolumeService"
        const val NOTIFICATION_ID = 4455

        const val VOLUME_MUSIC_SPEAKER_SETTING = "volume_music_speaker"
        const val VOLUME_MUSIC_HEADSET_SETTING = "volume_music_headset"
        const val VOLUME_MUSIC_BT_SETTING = "volume_music_bt_a2dp"
        const val VOLUME_ALARM_SETTING = "volume_alarm"
        const val VOLUME_ALARM_SPEAKER_SETTING = "volume_alarm_speaker"
        const val VOLUME_RING_SPEAKER_SETTING = "volume_ring_speaker"
        const val VOLUME_RING_EARPIECE_SETTING = "volume_ring_earpiece"
        const val VOLUME_RING_BT_SETTING = "volume_ring_bt_ad2p"
        const val VOLUME_VOICE_EARPIECE_SETTING = "volume_voice_earpiece"
        const val VOLUME_VOICE_HEADSET_SETTING = "volume_voice_headset"
        const val VOLUME_VOICE_BT_SETTING = "volume_voice_bt_a2dp"

        const val MODE_RINGER_SETTING = "mode_ringer"

        const val PERIOD_IN_MS = 25L

        fun start(context: Context) {
            val service = Intent(context, VolumeService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(service)
                } else {
                    context.startService(service)
                }
            } catch (error: IllegalStateException) {
                Log.w(TAG, "Cannot start the service while in background", error)
            }
        }
    }

    private lateinit var mAudioManager: AudioManager
    private lateinit var mVolumeProvider: VolumeProvider
    private lateinit var mLockStore: VolumeLockStore
    private var mVolumeListenerHandler: Handler? = null
    private var mVolumeListener: (() -> Unit)? = null
    private var mModeListener: (() -> Unit)? = null
    private val mBinder = LocalBinder()
    private var mVolumeLock = HashMap<Int, Int>()
    private var mMode: Int = 2
    private var mLockingThread: HandlerThread? = null
    private var mLockingHandler: Handler? = null
    private var mIsForegroundStartPending = false
    private var mAllowLower = false
    private var mAllowLowerListener: (() -> Unit)? = null

    override fun onCreate() {
        super.onCreate()

        mAudioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        mVolumeProvider = VolumeProvider(this)
        mLockStore = VolumeLockStore(this)
        mVolumeLock = mLockStore.load()

        registerObservers()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            tryShowNotification()
        }

        if (mVolumeLock.isEmpty()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
            }
            stopSelf()
            return
        }

        startLocking()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
        mAllowLower = sharedPreferences.getBoolean(ALLOW_LOWER_PREFERENCE, false)

        mMode = Settings.Global.getInt(contentResolver, MODE_RINGER_SETTING)

        if (shouldRefreshNotification() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            tryShowNotification()
        }

        return START_STICKY
    }

    private fun shouldRefreshNotification(): Boolean {
        return mIsForegroundStartPending || mVolumeLock.isNotEmpty()
    }

    fun getVolumes(): List<Volume> = mVolumeProvider.getVolumes()

    @Synchronized
    fun startLocking() {
        if (mLockingHandler != null) {
            return
        }

        val thread = HandlerThread(LOCKING_THREAD_NAME)
        thread.start()
        mLockingThread = thread

        val handler = Handler(thread.looper)
        mLockingHandler = handler
        handler.post { runLockingPass(handler) }
    }

    @Synchronized
    fun stopLocking() {
        mLockingHandler?.removeCallbacksAndMessages(null)
        mLockingHandler = null

        mLockingThread?.quitSafely()
        mLockingThread = null
    }

    private fun runLockingPass(handler: Handler) {
        runCatching {
            checkVolumes()
        }.onFailure {
            Log.w(TAG, "Volume enforcement pass failed", it)
        }

        if (isCurrentLockingHandler(handler)) {
            handler.postDelayed({ runLockingPass(handler) }, PERIOD_IN_MS)
        }
    }

    @Synchronized
    private fun isCurrentLockingHandler(handler: Handler): Boolean = mLockingHandler === handler

    fun registerOnVolumeChangeListener(handler: Handler, listener: () -> Unit) {
        mVolumeListenerHandler = handler
        mVolumeListener = listener
    }

    fun unregisterOnVolumeChangeListener() {
        mVolumeListener = null
    }

    fun unregisterOnModeChangeListener() {
        mModeListener = null
    }

    fun unregisterOnAllowLowerChangeListener() {
        mAllowLowerListener = null
    }

    @Synchronized
    fun addLock(stream: Int, volume: Int) {
        mVolumeLock[stream] = volume
        savePreferences()
    }

    @Synchronized
    fun removeLock(stream: Int) {
        mVolumeLock.remove(stream)
        savePreferences()
    }

    @Synchronized
    fun getLocks(): HashMap<Int, Int> {
        return mVolumeLock
    }

    fun getMode(): Int {
        return mMode
    }

    private fun savePreferences() {
        mLockStore.save(mVolumeLock)
    }

    @WorkerThread
    @Synchronized
    private fun checkVolumes() {
        for ((stream, volume) in mVolumeLock) {
            if (isRingerAffectedStream(stream) && mMode != AudioManager.RINGER_MODE_NORMAL) {
                continue
            }
            val current = mAudioManager.getStreamVolume(stream)
            if ((current > volume) || (!mAllowLower && current != volume)) {
                try {
                    mAudioManager.setStreamVolume(stream, volume, 0)
                    invokeVolumeListenerCallback()
                } catch (_: SecurityException) {
                }
            }
        }
    }

    private fun isRingerAffectedStream(stream: Int): Boolean {
        return stream == AudioManager.STREAM_RING || stream == AudioManager.STREAM_NOTIFICATION
    }

    private val mVolumeObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            super.onChange(selfChange)
            invokeVolumeListenerCallback()
        }
    }

    private fun invokeVolumeListenerCallback() {
        mVolumeListenerHandler?.removeCallbacksAndMessages(null)
        mVolumeListenerHandler?.post {
            mVolumeListener?.invoke()
        }
    }

    private val mModeObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            super.onChange(selfChange)

            mMode = Settings.Global.getInt(contentResolver, MODE_RINGER_SETTING)

            mModeListener?.invoke()
        }
    }

    private fun fetchUri(setting: String): Uri = Settings.System.getUriFor(setting)

    private fun registerObservers() {
        registerObserver(VOLUME_MUSIC_SPEAKER_SETTING)
        registerObserver(VOLUME_MUSIC_HEADSET_SETTING)
        registerObserver(VOLUME_MUSIC_BT_SETTING)

        registerObserver(VOLUME_ALARM_SETTING)
        registerObserver(VOLUME_ALARM_SPEAKER_SETTING)

        registerObserver(VOLUME_RING_SPEAKER_SETTING)
        registerObserver(VOLUME_RING_EARPIECE_SETTING)
        registerObserver(VOLUME_RING_BT_SETTING)

        registerObserver(VOLUME_VOICE_EARPIECE_SETTING)
        registerObserver(VOLUME_VOICE_HEADSET_SETTING)
        registerObserver(VOLUME_VOICE_BT_SETTING)

        contentResolver.registerContentObserver(
            Settings.Global.getUriFor(MODE_RINGER_SETTING),
            true,
            mModeObserver
        )
    }

    private fun registerObserver(setting: String) {
        contentResolver.registerContentObserver(fetchUri(setting), true, mVolumeObserver)
    }

    private fun unregisterObservers() {
        runCatching {
            contentResolver.unregisterContentObserver(mVolumeObserver)
        }
        runCatching {
            contentResolver.unregisterContentObserver(mModeObserver)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @Synchronized
    fun tryShowNotification() {
        createNotificationChannel()

        try {
            startForeground(NOTIFICATION_ID, buildNotification())
            mIsForegroundStartPending = false
        } catch (error: IllegalStateException) {
            if (!isForegroundStartRestriction(error)) {
                throw error
            }

            Log.w(TAG, "Foreground start refused, retrying when the app comes back", error)
            mIsForegroundStartPending = true
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun buildNotification(): Notification {
        val builder = Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(NOTIFICATION_TITLE)
            .setContentText(NOTIFICATION_DESCRIPTION)
            .setSmallIcon(R.drawable.ic_volumelockr_foreground)
            .setOngoing(true)

        if (!isNotificationTapDisabled()) {
            builder.setContentIntent(createNotificationContentIntent())
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

        return builder.build()
    }

    private fun isNotificationTapDisabled(): Boolean {
        val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
        return sharedPreferences.getBoolean(DISABLE_NOTIFICATION_TAP_PREFERENCE, false)
    }

    @RequiresApi(Build.VERSION_CODES.N)
    @Synchronized
    fun tryHideNotification() {
        if (mVolumeLock.isNotEmpty()) {
            return
        }

        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationContentIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

        return PendingIntent.getActivity(this, NOTIFICATION_ID, intent, flags)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "VolumeLockr service",
            NotificationManager.IMPORTANCE_LOW
        )

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(channel)
    }

    private fun isForegroundStartRestriction(error: IllegalStateException): Boolean {
        return error.javaClass.name == "android.app.ForegroundServiceStartNotAllowedException"
    }

    inner class LocalBinder : Binder() {
        fun getService(): VolumeService = this@VolumeService
    }

    override fun onBind(p0: Intent?): IBinder {
        return mBinder
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterObservers()
        stopLocking()
    }
}
