package com.mute.micguard

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread

/**
 * 通过硬件静音 + 音频焦点 + MODE_IN_COMMUNICATION + 常驻 AudioRecord 的组合，
 * 独占麦克风，让后台应用拿到静音数据。
 */
class MicHogService : Service() {

    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    private var muteWatchdog: Thread? = null
    @Volatile private var capturing = false
    @Volatile private var pausedForCall = false

    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var wakeLock: PowerLock? = null

    private var tm: TelephonyManager? = null
    private var callCallback: Any? = null
    private var phoneStateListener: PhoneStateListener? = null

    private var savedMode = AudioManager.MODE_NORMAL
    private var savedSpeaker = false
    private var savedMute = false
    @Volatile private var muteApplied = false

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopHogging()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PHONE -> {
                updatePhoneOption(intent.getBooleanExtra(EXTRA_ALLOW_PHONE, true))
                return START_STICKY
            }
            else -> {
                // 前台服务必须在 5 秒内进入前台，先起通知再校验权限
                startForeground(NOTIF_ID, buildNotification())
                if (hasRecordPermission()) {
                    startHogging()
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_STICKY
            }
        }
    }

    private var allowPhone: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_PHONE, true)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_PHONE, value).apply()

    // ---------------------------------------------------------------- 抢占

    @SuppressLint("MissingPermission")
    private fun startHogging() {
        if (capturing) return

        prefs.edit().putBoolean(KEY_ENABLED, true).apply()
        startForeground(NOTIF_ID, buildNotification())
        StateBus.setRunning(true)

        wakeLock = PowerLock(this).also { it.acquire() }

        savedMode = audioManager.mode
        @Suppress("DEPRECATION")
        savedSpeaker = audioManager.isSpeakerphoneOn
        savedMute = runCatching { audioManager.isMicrophoneMute }.getOrDefault(false)

        requestFocus()

        // 硬件级静音：所有应用（含微信）再录音只能得到静音
        setMute(true)

        // 进入通话模式，进一步把采集通路切到本应用
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = true

        capturing = true
        startMuteWatchdog()
        registerCallListener()
        startCaptureLoop()
    }

    private fun stopHogging() {
        capturing = false
        pausedForCall = false
        prefs.edit().putBoolean(KEY_ENABLED, false).apply()

        unregisterCallListener()
        stopCaptureLoop()
        stopMuteWatchdog()

        abandonFocus()

        runCatching {
            audioManager.mode = savedMode
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = savedSpeaker
        }
        setMute(savedMute)

        wakeLock?.release()
        wakeLock = null

        StateBus.setRunning(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    // ------------------------------------------------------------ 硬件静音

    private fun setMute(on: Boolean) {
        muteApplied = true
        runCatching { audioManager.isMicrophoneMute = on }
    }

    /**
     * setMicrophoneMute 是全局开关，其它应用（或系统超时）可能把它改回去，
     * 这里持续校正，保证抢占期间麦克风始终处于静音。
     */
    private fun startMuteWatchdog() {
        if (muteWatchdog != null) return
        muteWatchdog = thread(name = "mute-watchdog", isDaemon = true) {
            while (capturing) {
                sleep(WATCHDOG_INTERVAL)
                if (!capturing || pausedForCall) continue
                if (!runCatching { audioManager.isMicrophoneMute }.getOrDefault(true)) {
                    setMute(true)
                }
            }
        }
    }

    private fun stopMuteWatchdog() {
        muteWatchdog?.let { runCatching { it.join(600) } }
        muteWatchdog = null
    }

    private fun startCaptureLoop() {
        if (captureThread != null) return
        captureThread = thread(name = "mic-hog", isDaemon = true) {
            while (capturing) {
                if (pausedForCall) {
                    sleep(150)
                    continue
                }
                val record = openRecorder()
                if (record == null) {
                    sleep(500)
                    continue
                }
                val buf = ByteArray(CHUNK)
                try {
                    record.startRecording()
                    while (capturing && !pausedForCall) {
                        val n = record.read(buf, 0, buf.size)
                        if (n < 0) break
                    }
                } catch (_: Exception) {
                    // 重开
                } finally {
                    runCatching { record.stop() }
                    runCatching { record.release() }
                    audioRecord = null
                }
            }
        }
    }

    private fun stopCaptureLoop() {
        captureThread?.let { t ->
            runCatching { t.join(1200) }
        }
        captureThread = null
        audioRecord?.let {
            runCatching {
                if (it.state == AudioRecord.STATE_INITIALIZED) it.stop()
            }
            runCatching { it.release() }
            audioRecord = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRecorder(): AudioRecord? {
        val min = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (min <= 0) return null
        val size = maxOf(min, CHUNK)

        for (source in SOURCES) {
            val rec = runCatching {
                AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    size
                )
            }.getOrNull() ?: continue
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                audioRecord = rec
                return rec
            }
            runCatching { rec.release() }
        }
        return null
    }

    // ---------------------------------------------------------------- 电话

    private fun registerCallListener() {
        if (!allowPhone) return
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) return

        tm = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) = onCallState(state)
            }
            callCallback = cb
            runCatching { tm?.registerTelephonyCallback(mainExecutor, cb) }
        } else {
            @Suppress("DEPRECATION")
            val l = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    onCallState(state)
                }
            }
            phoneStateListener = l
            @Suppress("DEPRECATION")
            runCatching { tm?.listen(l, PhoneStateListener.LISTEN_CALL_STATE) }
        }
    }

    private fun unregisterCallListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (callCallback as? TelephonyCallback)?.let {
                runCatching { tm?.unregisterTelephonyCallback(it) }
            }
        } else {
            @Suppress("DEPRECATION")
            phoneStateListener?.let {
                runCatching { tm?.listen(it, PhoneStateListener.LISTEN_NONE) }
            }
        }
        callCallback = null
        phoneStateListener = null
        tm = null
    }

    private fun onCallState(state: Int) {
        val shouldPause = allowPhone && state != TelephonyManager.CALL_STATE_IDLE
        if (shouldPause == pausedForCall) return
        pausedForCall = shouldPause

        runCatching {
            if (pausedForCall) {
                audioManager.mode = AudioManager.MODE_NORMAL
                // 让出麦克风给通话，必须先解除静音
                setMute(false)
            } else {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = true
                setMute(true)
            }
        }
        syncNotification()
    }

    private fun updatePhoneOption(enabled: Boolean) {
        allowPhone = enabled
        if (!capturing) return
        if (enabled) {
            registerCallListener()
            // 切换时若正在通话，立即让出
            val state = runCatching { tm?.callState }.getOrNull()
            if (state != null) onCallState(state)
        } else {
            unregisterCallListener()
            if (pausedForCall) {
                pausedForCall = false
                runCatching {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                }
                setMute(true)
            }
        }
        syncNotification()
    }

    // ---------------------------------------------------------------- 焦点

    private fun requestFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener { }
                .build()
            focusRequest = req
            runCatching { audioManager.requestAudioFocus(req) }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                audioManager.requestAudioFocus(
                    {},
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.AUDIOFOCUS_GAIN
                )
            }
        }
    }

    private fun abandonFocus() {
        focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        focusRequest = null
    }

    // ------------------------------------------------------------ 通知

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    setShowBadge(false)
                    description = getString(R.string.channel_desc)
                }
            )
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, MicHogService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val phoneLabel = if (allowPhone) getString(R.string.notif_phone_on)
        else getString(R.string.notif_phone_off)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(
                if (pausedForCall) getString(R.string.notif_paused)
                else getString(R.string.notif_text, phoneLabel)
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.notif_stop), stop)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun syncNotification() {
        if (!capturing) return
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    override fun onDestroy() {
        capturing = false
        unregisterCallListener()
        stopCaptureLoop()
        stopMuteWatchdog()
        abandonFocus()
        // 只有本服务真正改过静音才回写，避免权限缺失直接退出时污染原状态
        if (muteApplied) setMute(savedMute)
        wakeLock?.release()
        StateBus.setRunning(false)
        super.onDestroy()
    }

    private fun hasRecordPermission() =
        ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun sleep(ms: Long) = runCatching { Thread.sleep(ms) }

    /** 保持 CPU 常驻，避免灭屏后采集被冻结。 */
    private class PowerLock(ctx: Context) {
        private val lock = (ctx.getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MicGuard::hog").apply {
                setReferenceCounted(false)
            }

        fun acquire() = runCatching { lock.acquire() }

        fun release() = runCatching { if (lock.isHeld) lock.release() }
    }

    companion object {
        const val ACTION_START = "com.mute.micguard.START"
        const val ACTION_STOP = "com.mute.micguard.STOP"
        const val ACTION_TOGGLE_PHONE = "com.mute.micguard.TOGGLE_PHONE"

        const val KEY_ENABLED = "enabled"
        const val KEY_ALLOW_PHONE = "allow_phone"
        const val EXTRA_ALLOW_PHONE = "extra_allow_phone"

        private const val PREFS = "micguard"
        private const val CHANNEL_ID = "mic_guard"
        private const val NOTIF_ID = 1001
        private const val SAMPLE_RATE = 16000
        private const val CHUNK = 3200
        private const val WATCHDOG_INTERVAL = 800L

        private val SOURCES = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC
        )

        fun start(ctx: Context) {
            val i = Intent(ctx, MicHogService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, MicHogService::class.java).setAction(ACTION_STOP))
        }

        fun updatePhoneOption(ctx: Context, enabled: Boolean) {
            ctx.startService(
                Intent(ctx, MicHogService::class.java)
                    .setAction(ACTION_TOGGLE_PHONE)
                    .putExtra(EXTRA_ALLOW_PHONE, enabled)
            )
        }
    }
}
