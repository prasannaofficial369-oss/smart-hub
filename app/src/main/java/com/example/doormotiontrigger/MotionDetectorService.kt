package com.example.doormotiontrigger

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.sqrt

class MotionDetectorService : Service(), SensorEventListener {

    companion object {
        const val ACTION_START = "com.example.doormotiontrigger.ACTION_START"
        const val ACTION_STOP = "com.example.doormotiontrigger.ACTION_STOP"

        const val PREFS_NAME = "smart_sensor_hub_prefs"
        const val KEY_IP = "laptop_ip"
        const val KEY_TOKEN = "secret_token"
        const val KEY_COOLDOWN_SEC = "cooldown_sec"

        const val KEY_MOTION_ENABLED = "motion_enabled"
        const val KEY_MOTION_THRESHOLD = "motion_threshold"
        const val KEY_MOTION_ACTION = "motion_action"

        const val KEY_PROX_ENABLED = "prox_enabled"
        const val KEY_PROX_ACTION = "prox_action"

        const val KEY_LIGHT_ENABLED = "light_enabled"
        const val KEY_LIGHT_THRESHOLD = "light_threshold"
        const val KEY_LIGHT_ACTION = "light_action"

        const val KEY_BATTERY_ENABLED = "battery_enabled"
        const val KEY_BATTERY_LOW_PCT = "battery_low_pct"
        const val KEY_BATTERY_ACTION = "battery_action"

        const val WARMUP_MS = 2000L

        private const val CHANNEL_ID = "smart_sensor_hub_channel"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isRunning: Boolean = false

        var onStateChanged: ((Boolean, String) -> Unit)? = null
        var onTelemetry: ((Float, Float, Boolean, Int, Boolean) -> Unit)? = null
        var onTriggerEvent: ((String, String) -> Unit)? = null
    }

    private lateinit var sensorManager: SensorManager
    private var accelerometer: Sensor? = null
    private var proximitySensor: Sensor? = null
    private var lightSensor: Sensor? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val networkExecutor = Executors.newSingleThreadExecutor()

    private var laptopIp = ""
    private var token = ""
    private var cooldownMs = 5000L

    private var motionEnabled = true
    private var motionThreshold = 0.8f
    private var motionAction = "ctrl_tab"

    private var proxEnabled = true
    private var proxAction = "mute_audio"

    private var lightEnabled = false
    private var lightThreshold = 60f
    private var lightAction = "alert_beep"

    private var batteryEnabled = true
    private var batteryLowPct = 20
    private var batteryAction = "alert_beep"

    private val gravity = FloatArray(3)
    private var hasInitialGravity = false
    private var serviceStartTime = 0L

    private var lastMotionTrigger = 0L
    private var lastProxTrigger = 0L
    private var lastLightTrigger = 0L

    private var wasNear = false
    private var baselineLux = -1f

    private var lastTelemetryTime = 0L
    private var latestMotion = 0f
    private var latestLux = -1f
    private var latestNear = false
    private var latestBatteryPct = -1
    private var latestCharging = false

    private var hasInitialBatteryState = false
    private var wasCharging = false
    private var lowBatteryAlertSent = false
    private var isBatteryReceiverRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)

            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
            val chargingNow = plugged != 0

            latestBatteryPct = pct
            latestCharging = chargingNow
            emitTelemetry(force = true)

            if (!batteryEnabled) return

            if (!hasInitialBatteryState) {
                hasInitialBatteryState = true
                wasCharging = chargingNow
                lowBatteryAlertSent = (pct in 0..batteryLowPct && !chargingNow)
                return
            }

            // Charger unplugged event
            if (wasCharging && !chargingNow) {
                sendTrigger("battery", batteryAction, "Charger unplugged (${pct}%)")
            }
            wasCharging = chargingNow

            // Low battery threshold crossed
            if (chargingNow || pct > batteryLowPct + 5) {
                lowBatteryAlertSent = false
            } else if (pct in 0..batteryLowPct && !lowBatteryAlertSent) {
                lowBatteryAlertSent = true
                sendTrigger("battery", batteryAction, "Low battery (${pct}%)")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        proximitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        lightSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SmartSensorHub::SensorWakeLock"
        )

        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiLock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                wifiManager?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "SmartSensorHub::WifiLock")
            } else {
                @Suppress("DEPRECATION")
                wifiManager?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SmartSensorHub::WifiLock")
            }
        } catch (_: Exception) {
            wifiLock = null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMonitoring()
            return START_NOT_STICKY
        }

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        laptopIp = prefs.getString(KEY_IP, "")?.trim().orEmpty()
        token = prefs.getString(KEY_TOKEN, "")?.trim().orEmpty()
        cooldownMs = (prefs.getInt(KEY_COOLDOWN_SEC, 5) * 1000L).coerceAtLeast(1000L)

        motionEnabled = prefs.getBoolean(KEY_MOTION_ENABLED, true)
        motionThreshold = prefs.getFloat(KEY_MOTION_THRESHOLD, 0.8f)
        motionAction = prefs.getString(KEY_MOTION_ACTION, "ctrl_tab") ?: "ctrl_tab"

        proxEnabled = prefs.getBoolean(KEY_PROX_ENABLED, true)
        proxAction = prefs.getString(KEY_PROX_ACTION, "mute_audio") ?: "mute_audio"

        lightEnabled = prefs.getBoolean(KEY_LIGHT_ENABLED, false)
        lightThreshold = prefs.getFloat(KEY_LIGHT_THRESHOLD, 60f)
        lightAction = prefs.getString(KEY_LIGHT_ACTION, "alert_beep") ?: "alert_beep"

        batteryEnabled = prefs.getBoolean(KEY_BATTERY_ENABLED, true)
        batteryLowPct = prefs.getInt(KEY_BATTERY_LOW_PCT, 20)
        batteryAction = prefs.getString(KEY_BATTERY_ACTION, "alert_beep") ?: "alert_beep"

        if (laptopIp.isEmpty() || token.isEmpty()) {
            onStateChanged?.invoke(false, "Missing laptop IP or token")
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundNotification()
        acquireLocks()
        registerSensorsAndReceivers()

        isRunning = true
        val activeList = buildList {
            if (motionEnabled) add("Motion")
            if (proxEnabled) add("Prox")
            if (lightEnabled) add("Light")
            if (batteryEnabled) add("Battery")
        }.joinToString(", ").ifEmpty { "None" }

        onStateChanged?.invoke(true, "Active: $activeList")
        return START_STICKY
    }

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Smart Sensor Hub Monitoring",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps sensors active while the phone screen is off"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MotionDetectorService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Smart Sensor Hub Active")
            .setContentText("Connected to $laptopIp • Cooldown ${cooldownMs / 1000}s")
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setContentIntent(openPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPendingIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun acquireLocks() {
        wakeLock?.let { lock ->
            if (!lock.isHeld) lock.acquire(12 * 60 * 60 * 1000L)
        }
        try {
            wifiLock?.let { lock ->
                if (!lock.isHeld) lock.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun registerSensorsAndReceivers() {
        sensorManager.unregisterListener(this)
        hasInitialGravity = false
        wasNear = false
        baselineLux = -1f
        hasInitialBatteryState = false
        serviceStartTime = SystemClock.elapsedRealtime()

        if (motionEnabled) {
            accelerometer?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        }
        if (proxEnabled) {
            proximitySensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        }
        if (lightEnabled) {
            lightSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        }

        if (!isBatteryReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                batteryReceiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isBatteryReceiverRegistered = true
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val now = SystemClock.elapsedRealtime()
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> handleAccelerometer(event.values, now)
            Sensor.TYPE_PROXIMITY -> handleProximity(event.values[0], event.sensor.maximumRange, now)
            Sensor.TYPE_LIGHT -> handleLight(event.values[0], now)
        }
    }

    private fun handleAccelerometer(values: FloatArray, now: Long) {
        val alpha = 0.85f
        if (!hasInitialGravity) {
            gravity[0] = values[0]
            gravity[1] = values[1]
            gravity[2] = values[2]
            hasInitialGravity = true
            return
        }

        gravity[0] = alpha * gravity[0] + (1f - alpha) * values[0]
        gravity[1] = alpha * gravity[1] + (1f - alpha) * values[1]
        gravity[2] = alpha * gravity[2] + (1f - alpha) * values[2]

        val lx = values[0] - gravity[0]
        val ly = values[1] - gravity[1]
        val lz = values[2] - gravity[2]
        val mag = sqrt(lx * lx + ly * ly + lz * lz)

        latestMotion = mag
        emitTelemetry(force = false)

        if (!motionEnabled || (now - serviceStartTime) < WARMUP_MS) return

        if (mag >= motionThreshold && (now - lastMotionTrigger) >= cooldownMs) {
            lastMotionTrigger = now
            val formatted = String.format(Locale.US, "%.2f m/s²", mag)
            sendTrigger("motion", motionAction, "Door motion ($formatted)")
        }
    }

    private fun handleProximity(distance: Float, maxRange: Float, now: Long) {
        val nearThreshold = if (maxRange > 0f) minOf(maxRange * 0.5f, 4.5f) else 3.0f
        val isNearNow = distance < nearThreshold
        latestNear = isNearNow
        emitTelemetry(force = true)

        if (!proxEnabled) return

        // Edge trigger: fire once when hand enters proximity zone
        if (isNearNow && !wasNear && (now - serviceStartTime) >= 1000L && (now - lastProxTrigger) >= cooldownMs) {
            lastProxTrigger = now
            sendTrigger("proximity", proxAction, "Hand wave detected")
        }
        wasNear = isNearNow
    }

    private fun handleLight(lux: Float, now: Long) {
        latestLux = lux
        emitTelemetry(force = true)

        if (!lightEnabled) return

        if (baselineLux < 0f) {
            baselineLux = lux
            return
        }

        val jump = lux - baselineLux
        if (jump >= lightThreshold && (now - serviceStartTime) >= WARMUP_MS && (now - lastLightTrigger) >= cooldownMs) {
            lastLightTrigger = now
            baselineLux = lux
            sendTrigger("light", lightAction, "Light jumped +${jump.toInt()} lux (${lux.toInt()} lx)")
        } else if (lux < baselineLux) {
            // Room darkened: drop baseline right away to catch the next light turn-on
            baselineLux = lux
        } else {
            // Slowly track gradual ambient daylight drift
            baselineLux = baselineLux * 0.85f + lux * 0.15f
        }
    }

    private fun emitTelemetry(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && (now - lastTelemetryTime) < 200L) return
        lastTelemetryTime = now
        onTelemetry?.invoke(latestMotion, latestLux, latestNear, latestBatteryPct, latestCharging)
    }

    private fun sendTrigger(source: String, action: String, detail: String) {
        onTriggerEvent?.invoke(source, detail)
        networkExecutor.execute {
            var connection: HttpURLConnection? = null
            try {
                val encToken = URLEncoder.encode(token, "UTF-8")
                val encAction = URLEncoder.encode(action, "UTF-8")
                val encSource = URLEncoder.encode(source, "UTF-8")
                val encInfo = URLEncoder.encode(detail, "UTF-8")
                val url = URL("http://$laptopIp:8080/trigger?token=$encToken&action=$encAction&source=$encSource&info=$encInfo")

                connection = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 2500
                    readTimeout = 2500
                }
                val code = connection.responseCode
                onStateChanged?.invoke(true, "$detail -> $action (HTTP $code)")
            } catch (e: Exception) {
                onStateChanged?.invoke(true, "$detail failed: ${e.message}")
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun stopMonitoring() {
        cleanupResources()
        isRunning = false
        onStateChanged?.invoke(false, "Stopped")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupResources() {
        sensorManager.unregisterListener(this)
        if (isBatteryReceiverRegistered) {
            try {
                unregisterReceiver(batteryReceiver)
            } catch (_: Exception) {
            }
            isBatteryReceiverRegistered = false
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDestroy() {
        cleanupResources()
        isRunning = false
        networkExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}