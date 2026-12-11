package dev.fanworld.halolite

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.Visualizer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow

/** Настройки собственного ритма для Bluetooth-наушников. */
object BtRhythmPrefs {
    private const val FILE = "halolite"
    private const val KEY_ENABLED = "bt_rhythm_enabled"
    private const val KEY_DELAY = "bt_rhythm_delay_ms"
    private const val KEY_SUSPENDED = "bt_rhythm_suspended"

    const val DEFAULT_DELAY_MS = 400
    const val MIN_DELAY_MS = 0
    const val MAX_DELAY_MS = 1500
    const val STEP_MS = 50

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    fun delayMs(ctx: Context): Int =
        sp(ctx).getInt(KEY_DELAY, DEFAULT_DELAY_MS).coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)

    fun setDelayMs(ctx: Context, ms: Int) {
        sp(ctx).edit().putInt(KEY_DELAY, ms.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)).apply()
    }

    /** Приложения, у которых мы на время отключили вендорный ритм (чтобы вернуть обратно). */
    fun suspended(ctx: Context): Set<String> =
        (sp(ctx).getStringSet(KEY_SUSPENDED, emptySet()) ?: emptySet()).toSet()

    fun setSuspended(ctx: Context, pkgs: Set<String>) {
        sp(ctx).edit().putStringSet(KEY_SUSPENDED, HashSet(pkgs)).apply()
    }
}

object BtRhythm {
    /** Выдаёт RECORD_AUDIO через Shizuku (нужен для Visualizer). Вызывать вне main-потока. */
    fun prepare(ctx: Context): Boolean {
        fun granted() = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted()) return true
        if (!LightsBinder.hasPermission()) return false
        StripLight.shell(arrayOf("pm", "grant", ctx.packageName, Manifest.permission.RECORD_AUDIO))
        return granted()
    }
}

/**
 * Свой ритм для Bluetooth-наушников.
 *
 * Системный (вендорный) ритм на A2DP-маршруте залипает и лечится только ребутом, поэтому здесь
 * мы сами снимаем спектр общего микса через [Visualizer] (сессия 0) и красим кольцо через
 * [LightsBinder]. Работает, только пока музыка играет И маршрут музыки идёт на Bluetooth;
 * на динамике и проводных наушниках остаётся родной вендорный ритм.
 *
 * На время работы вендорный whitelist включённых приложений снимается (чтобы не дрались за зону)
 * и возвращается при остановке.
 *
 * A2DP даёт задержку звука ~0.4–0.6 с, поэтому кадры кольца кладутся в буфер и отдаются с
 * настраиваемой задержкой.
 */
class BtRhythmService : Service() {

    companion object {
        private const val CHANNEL_ID = "halolite_bt"
        private const val NOTIF_ID = 2
        private const val FRAME_MS = 25L
        private const val CHECK_MS = 500L
        private const val IDLE_MS = 500L
        private const val STOP_GRACE_MS = 1500L
        private const val SILENCE_MS = 1500L
        private const val FAIL_BACKOFF_MS = 15_000L
        private const val CAPTURE_SIZE = 1024

        /** Запускает сервис, если фича включена. Вызывать, пока приложение на переднем плане. */
        fun ensure(ctx: Context) {
            if (!BtRhythmPrefs.enabled(ctx)) return
            try {
                ctx.startForegroundService(Intent(ctx, BtRhythmService::class.java))
            } catch (_: Throwable) {
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, BtRhythmService::class.java))
        }
    }

    private class Frame(val t: Long, val color: Int)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var viz: Visualizer? = null
    private var rateHz = 44100
    private var delayMs = BtRhythmPrefs.DEFAULT_DELAY_MS

    private var lastCheck = 0L
    private var offSince = 0L
    private var vizFailedUntil = 0L
    private var failToasted = false
    private var vendorSuspended = false

    private var peak = 0.03f
    private var env = 0f
    private var hue = 0f
    private var lastLoudAt = 0L
    private var lastSent = Int.MIN_VALUE
    private var zeroSince = 0L
    private var zeroToasted = false

    private val fft = ByteArray(CAPTURE_SIZE)
    private val frames = ArrayDeque<Frame>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        if (!BtRhythmPrefs.enabled(this)) {
            finishSelf()
            return START_NOT_STICKY
        }
        if (thread == null) {
            val t = HandlerThread("halolite-bt").also { it.start() }
            val h = Handler(t.looper)
            thread = t
            handler = h
            // вдруг после падения остался выключенный вендорный ритм
            h.post { restoreVendor() }
            h.post(tick)
        }
        return START_STICKY
    }

    private val tick = object : Runnable {
        override fun run() {
            val h = handler ?: return
            val now = SystemClock.uptimeMillis()
            try {
                if (now - lastCheck >= CHECK_MS) {
                    lastCheck = now
                    evaluate(now)
                }
                if (viz != null) frame(now)
            } catch (_: Throwable) {
                stopViz()
            }
            h.postDelayed(this, if (viz != null) FRAME_MS else IDLE_MS)
        }
    }

    // -----------------------------------------------------------------------

    private fun evaluate(now: Long) {
        delayMs = BtRhythmPrefs.delayMs(this)
        val am = getSystemService(AudioManager::class.java)
        val want = am.isMusicActive && onBluetoothOutput(am)
        if (want) {
            offSince = 0L
            if (viz == null && now >= vizFailedUntil) startViz(now)
        } else if (viz != null) {
            if (offSince == 0L) {
                offSince = now
            } else if (now - offSince >= STOP_GRACE_MS) {
                stopViz()
            }
        }
    }

    private fun onBluetoothOutput(am: AudioManager): Boolean {
        val devices: List<AudioDeviceInfo> = if (Build.VERSION.SDK_INT >= 33) {
            // реальный маршрут музыки, а не просто «подключённые» устройства
            am.getAudioDevicesForAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
        } else {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        }
        return devices.any { isBluetooth(it.type) }
    }

    private fun isBluetooth(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_HEARING_AID ||
            (Build.VERSION.SDK_INT >= 31 &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER))

    // -----------------------------------------------------------------------

    private fun startViz(now: Long) {
        if (!LightsBinder.hasPermission()) {
            failViz("Ритм для Bluetooth: Shizuku не запущен или нет доступа")
            return
        }
        if (!BtRhythm.prepare(this)) {
            failViz("Ритм для Bluetooth: нет доступа к записи звука (RECORD_AUDIO)")
            return
        }
        val v: Visualizer = try {
            Visualizer(0)
        } catch (e: Throwable) {
            failViz("Ритм для Bluetooth: Visualizer недоступен (${e.javaClass.simpleName})")
            return
        }
        try {
            v.setCaptureSize(CAPTURE_SIZE)
            if (v.setEnabled(true) != Visualizer.SUCCESS) {
                throw IllegalStateException("enable failed")
            }
        } catch (e: Throwable) {
            try { v.release() } catch (_: Throwable) {}
            failViz("Ритм для Bluetooth: Visualizer недоступен (${e.javaClass.simpleName})")
            return
        }
        // getSamplingRate() — метод экземпляра, отдаёт миллигерцы
        val rate = v.getSamplingRate() / 1000
        rateHz = if (rate > 0) rate else 44100
        viz = v
        frames.clear()
        lastSent = Int.MIN_VALUE
        peak = 0.03f
        env = 0f
        lastLoudAt = now
        zeroSince = 0L
        suspendVendor()
    }

    private fun stopViz() {
        try {
            viz?.setEnabled(false)
            viz?.release()
        } catch (_: Throwable) {
        }
        viz = null
        frames.clear()
        offSince = 0L
        try { LightsBinder.setColor(0, packageName) } catch (_: Throwable) {}
        lastSent = Int.MIN_VALUE
        restoreVendor()
    }

    private fun failViz(msg: String) {
        vizFailedUntil = SystemClock.uptimeMillis() + FAIL_BACKOFF_MS
        if (!failToasted) {
            failToasted = true
            toast(msg)
        }
    }

    // -----------------------------------------------------------------------

    private fun frame(now: Long) {
        val v = viz ?: return
        if (v.getFft(fft) != Visualizer.SUCCESS) return

        val n = CAPTURE_SIZE
        val binHz = rateHz.toFloat() / n
        var bass = 0f; var bassN = 0
        var mid = 0f; var midN = 0
        var high = 0f; var highN = 0
        var any = fft[0].toInt() != 0 || fft[1].toInt() != 0

        var k = 1
        while (k < n / 2) {
            val re = fft[2 * k].toInt()
            val im = fft[2 * k + 1].toInt()
            if (re != 0 || im != 0) any = true
            val mag = hypot(re.toFloat(), im.toFloat())
            val f = k * binHz
            when {
                f < 30f -> {}
                f < 160f -> { bass += mag; bassN++ }
                f < 2000f -> { mid += mag; midN++ }
                f < 8000f -> { high += mag; highN++ }
            }
            k++
        }
        bass /= max(bassN, 1) * 128f
        mid /= max(midN, 1) * 128f
        high /= max(highN, 1) * 128f

        // Visualizer отдаёт сплошные нули — Android не пускает к общему миксу
        if (any) {
            zeroSince = 0L
        } else if (zeroSince == 0L) {
            zeroSince = now
        } else if (!zeroToasted && now - zeroSince > 3000L) {
            zeroToasted = true
            toast("Ритм для Bluetooth: Visualizer отдаёт тишину (захват звука заблокирован)")
        }

        val level = bass * 0.6f + mid * 0.3f + high * 0.1f
        peak = max(level, peak * 0.9985f).coerceAtLeast(0.03f)
        val norm = (level / peak).coerceIn(0f, 1f)
        if (level > 0.01f) lastLoudAt = now

        env = if (norm > env) norm else env * 0.82f
        hue = (hue + 0.6f + 2.2f * env) % 360f
        val value = (0.10f + 0.90f * env.pow(1.4f)).coerceIn(0f, 1f)

        val color = if (now - lastLoudAt > SILENCE_MS) {
            0
        } else {
            Color.HSVToColor(floatArrayOf(hue, 1f, value))
        }

        // задержка под A2DP: отдаём кадр, которому уже исполнилось delayMs
        frames.addLast(Frame(now, color))
        var ready: Frame? = null
        while (frames.isNotEmpty() && frames.first().t <= now - delayMs) {
            ready = frames.removeFirst()
        }
        if (ready != null && ready.color != lastSent) {
            LightsBinder.setColor(ready.color, packageName)
            lastSent = ready.color
        }
    }

    // -----------------------------------------------------------------------

    private fun suspendVendor() {
        if (vendorSuspended) return
        val on = MusicLightManager.readStates(this).filterValues { it }.keys.toSet()
        if (on.isEmpty()) return
        BtRhythmPrefs.setSuspended(this, on)
        on.forEach { MusicLightManager.setEnabled(this, it, false) }
        vendorSuspended = true
    }

    private fun restoreVendor() {
        val pending = BtRhythmPrefs.suspended(this)
        if (pending.isNotEmpty()) {
            pending.forEach { MusicLightManager.setEnabled(this, it, true) }
            BtRhythmPrefs.setSuspended(this, emptySet())
        }
        vendorSuspended = false
    }

    private fun toast(msg: String) {
        val ctx = applicationContext
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun finishSelf() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        val h = handler
        val t = thread
        handler = null
        thread = null
        if (h != null) {
            h.removeCallbacksAndMessages(null)
            h.post { stopViz() }
        }
        t?.quitSafely()
        super.onDestroy()
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "HaloLight Bluetooth", NotificationManager.IMPORTANCE_NONE)
                    .apply { setShowBadge(false) }
            )
        }
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("HaloLight")
            .setContentText("Ритм для Bluetooth-наушников")
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }
}
