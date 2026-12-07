package com.example.universalsensorbridge

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioManager
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCallback
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.KeyEvent
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

class SensorBridgeService : Service(), SensorEventListener, TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_START = "com.example.universalsensorbridge.ACTION_START"
        const val ACTION_STOP = "com.example.universalsensorbridge.ACTION_STOP"
        const val ACTION_LISTEN_VOICE = "com.example.universalsensorbridge.ACTION_LISTEN_VOICE"
        const val ACTION_KEY_EVENT = "com.example.universalsensorbridge.ACTION_KEY_EVENT"
        const val ACTION_TOUCH_EVENT = "com.example.universalsensorbridge.ACTION_TOUCH_EVENT"
        const val EXTRA_KEY_NAME = "key_name"
        const val EXTRA_TOUCH_DX = "touch_dx"
        const val EXTRA_TOUCH_DY = "touch_dy"
        const val EXTRA_TOUCH_TAP = "touch_tap"

        const val PREFS_NAME = "universal_bridge_prefs"
        const val KEY_IP = "laptop_ip"
        const val KEY_TOKEN = "secret_token"
        const val KEY_INTERVAL_MS = "interval_ms"
        const val KEY_WAVE_VOICE = "wave_voice_enabled"

        private const val CHANNEL_ID = "universal_sensor_bridge_channel"
        private const val NOTIFICATION_ID = 2001
        private const val MAX_CONSECUTIVE_FAILURES = 5

        @Volatile
        var isConnected: Boolean = false

        var onConnectionChanged: ((Boolean, String) -> Unit)? = null
        var onPayloadPreview: ((String) -> Unit)? = null
        var onVoiceStatus: ((String) -> Unit)? = null
    }

    private lateinit var sensorManager: SensorManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var scheduler: ScheduledExecutorService? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListeningVoice = false
    private var lastWaveListenTime = 0L

    private var laptopIp = ""
    private var token = ""
    private var intervalMs = 200L
    private var waveVoiceEnabled = true
    private var consecutiveFailures = 0

    // Sensor values
    private val gravity = FloatArray(3)
    private var hasInitialGravity = false
    @Volatile private var accelRaw = floatArrayOf(0f, 0f, 0f)
    @Volatile private var linearAccel = floatArrayOf(0f, 0f, 0f)
    @Volatile private var motionMag = 0f
    @Volatile private var gyro = floatArrayOf(0f, 0f, 0f)
    @Volatile private var magnet = floatArrayOf(0f, 0f, 0f)
    @Volatile private var proxDist = -1f
    @Volatile private var proxNear = false
    private var wasProxNear = false
    @Volatile private var lightLux = -1f
    @Volatile private var pressureHpa = -1f
    @Volatile private var stepCount = -1f

    // Touchpad accumulator
    @Volatile private var touchDxAccum = 0f
    @Volatile private var touchDyAccum = 0f
    @Volatile private var touchTapPending = false

    // Device state & voice
    @Volatile private var batteryPct = -1
    @Volatile private var isCharging = false
    @Volatile private var chargeType = "none"
    @Volatile private var batteryTempC = 0f
    @Volatile private var isScreenOn = true
    @Volatile private var lastButtonPressed = ""
    @Volatile private var pendingVoiceCommand = ""
    @Volatile private var lastCommandResult = "none"
    @Volatile private var torchEnabled = false

    private var isReceiverRegistered = false

    private val deviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                    val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                    val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)

                    batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
                    isCharging = plugged != 0
                    chargeType = when (plugged) {
                        BatteryManager.BATTERY_PLUGGED_AC -> "ac"
                        BatteryManager.BATTERY_PLUGGED_USB -> "usb"
                        BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                        else -> "unplugged"
                    }
                    batteryTempC = temp / 10f
                }
                Intent.ACTION_SCREEN_ON -> isScreenOn = true
                Intent.ACTION_SCREEN_OFF -> isScreenOn = false
            }
        }
    }

    private val usbTetheringReceiver = object : BroadcastReceiver() {
        private var retryCount = 0
        private val maxRetries = 3

        private fun attemptConnect() {
            if (laptopIp.isNotEmpty() && token.isNotEmpty()) {
                verifyAndStartBridge()
            } else {
                onConnectionChanged?.invoke(false, "Disconnected • Enter IP and Token first")
            }
        }

        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ConnectivityManager.CONNECTIVITY_ACTION) return
            val networkInfo = intent.getParcelableExtra(ConnectivityManager.EXTRA_NETWORK_INFO)
            retryCount = 0
            if (networkInfo != null && networkInfo.type == ConnectivityManager.TYPE_RNDIS) {
                if (networkInfo.isConnected) {
                    onConnectionChanged?.invoke(true, "USB tethering connected • Connecting to laptop")
                    attemptConnect()
                    maybeScheduleRetry()
                } else {
                    onConnectionChanged?.invoke(false, "USB tethering disconnected • Disconnecting")
                    disconnectAndStop("USB tethering removed")
                }
            }
        }

        fun retryConnect() {
            if (retryCount < maxRetries) {
                retryCount++
                mainHandler.postDelayed {
                    attemptConnect()
                }, 2000L * retryCount // short backoff: 2s, 4s, 6s
            } else {
                onConnectionChanged?.invoke(false, "Failed to connect after $maxRetries retries")
            }
        }

        private fun maybeScheduleRetry() {
            retryCount++
            mainHandler.postDelayed({
                if (retryCount <= maxRetries) {
                    attemptConnect()
                }
            }, 2000L * retryCount) // short backoff: 2s, 4s, 6s
        }
    }

    private val usbTetheringNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        private var retryCount = 0
        private val maxRetries = 3

        private fun attemptConnect() {
            if (laptopIp.isNotEmpty() && token.isNotEmpty()) {
                verifyAndStartBridge()
            } else {
                onConnectionChanged?.invoke(false, "Disconnected • Enter IP and Token first")
            }
        }

        private fun retryConnect() {
            if (retryCount < maxRetries) {
                retryCount++
                mainHandler.postDelayed {
                    attemptConnect()
                }, 2000L * retryCount // short backoff: 2s, 4s, 6s
            } else {
                onConnectionChanged?.invoke(false, "Failed to connect after $maxRetries retries")
            }
        }

        override fun onAvailable(network: Network) {
            super.onAvailable(network)
            val caps = getSystemService(ConnectivityManager::class.java).getNetworkCapabilities(network)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_RNDIS) == true) {
                onConnectionChanged?.invoke(true, "USB tethering connected • Connecting to laptop")
                attemptConnect()
            }
        }

        override fun onLost(network: Network) {
            super.onLost(network)
            onConnectionChanged?.invoke(false, "USB tethering disconnected • Disconnecting")
            disconnectAndStop("USB tethering removed")
        }
    }

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        isScreenOn = pm.isInteractive

        cameraThread = HandlerThread("BridgeCameraThread").apply { start() }
        cameraHandler = Handler(cameraThread!!.looper)

        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "UniversalBridge::SensorWakeLock"
        )

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiLock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "UniversalBridge::WifiLock")
            } else {
                @Suppress("DEPRECATION")
                wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "UniversalBridge::WifiLock")
            }
        } catch (_: Exception) {
            wifiLock = null
        }

        tts = TextToSpeech(this, this)
        setupSpeechRecognizer()

        // Register USB tethering connectivity change receiver
        val tetherFilter = IntentFilter().apply {
            addAction(ConnectivityManager.CONNECTIVITY_ACTION)
        }
        registerReceiver(usbTetheringReceiver, tetherFilter, Context.RECEIVER_EXPORTED, null)

        // Register NetworkCallback for USB tethering
        val cm = getSystemService(ConnectivityManager::class.java)
        if (cm != null) {
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_RNDIS).build(),
                usbTetheringNetworkCallback
            )
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.US
            ttsReady = true
        }
    }

    private fun setupSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListeningVoice = true
                    onVoiceStatus?.invoke("Listening... Speak your command now")
                }
                override fun onBeginningOfSpeech() {
                    onVoiceStatus?.invoke("Hearing voice...")
                }
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    onVoiceStatus?.invoke("Processing speech...")
                }
                override fun onError(error: Int) {
                    isListeningVoice = false
                    onVoiceStatus?.invoke("Mic idle (Code $error)")
                }
                override fun onResults(results: Bundle?) {
                    isListeningVoice = false
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val spoken = matches?.firstOrNull()?.trim().orEmpty()
                    if (spoken.isNotEmpty()) {
                        pendingVoiceCommand = spoken
                        onVoiceStatus?.invoke("Sent: \"$spoken\"")
                    } else {
                        onVoiceStatus?.invoke("No speech detected")
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
    }

    private fun startVoiceListening() {
        mainHandler.post {
            if (!isConnected) {
                onVoiceStatus?.invoke("Connect to laptop first before speaking")
                return@post
            }
            if (isListeningVoice) return@post
            if (speechRecognizer == null) setupSpeechRecognizer()
            if (speechRecognizer == null) {
                onVoiceStatus?.invoke("Speech recognition unavailable on this phone")
                return@post
            }
            tts?.stop()
            vibratePhone(90)

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            try {
                speechRecognizer?.startListening(intent)
            } catch (e: Exception) {
                isListeningVoice = false
                onVoiceStatus?.invoke("Mic error: ${e.message}")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                disconnectAndStop("Disconnected by user")
                return START_NOT_STICKY
            }
            ACTION_LISTEN_VOICE -> {
                startVoiceListening()
                return START_STICKY
            }
            ACTION_KEY_EVENT -> {
                val keyName = intent.getStringExtra(EXTRA_KEY_NAME).orEmpty()
                if (keyName.isNotEmpty()) lastButtonPressed = keyName
                return START_STICKY
            }
            ACTION_TOUCH_EVENT -> {
                touchDxAccum += intent.getFloatExtra(EXTRA_TOUCH_DX, 0f)
                touchDyAccum += intent.getFloatExtra(EXTRA_TOUCH_DY, 0f)
                if (intent.getBooleanExtra(EXTRA_TOUCH_TAP, false)) touchTapPending = true
                return START_STICKY
            }
        }

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        laptopIp = prefs.getString(KEY_IP, "")?.trim().orEmpty()
        token = prefs.getString(KEY_TOKEN, "")?.trim().orEmpty()
        intervalMs = prefs.getLong(KEY_INTERVAL_MS, 200L).coerceIn(50L, 2000L)
        waveVoiceEnabled = prefs.getBoolean(KEY_WAVE_VOICE, true)

        if (laptopIp.isEmpty() || token.isEmpty()) {
            onConnectionChanged?.invoke(false, "Disconnected • Enter IP and Token")
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundNotification("Connecting to $laptopIp...")
        verifyAndStartBridge()

        return START_NOT_STICKY
    }

    private fun verifyAndStartBridge() {
        val singleExec = Executors.newSingleThreadExecutor()
        singleExec.execute {
            val reachable = checkLaptopPing()
            if (!reachable) {
                disconnectAndStop("Disconnected • Laptop unreachable at $laptopIp:8080")
            } else {
                consecutiveFailures = 0
                isConnected = true
                acquireLocks()
                registerAllSensors()
                updateNotification("Connected to $laptopIp • Full I/O Bridge Active")
                onConnectionChanged?.invoke(true, "Connected to $laptopIp (${1000 / intervalMs} Hz)")
                startStreamingLoop()
            }
            singleExec.shutdown()
        }
    }

    private fun checkLaptopPing(): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("http://$laptopIp:8080/ping?token=$token")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 2500
            }
            conn.responseCode == 200
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    private fun startStreamingLoop() {
        scheduler?.shutdownNow()
        scheduler = Executors.newSingleThreadScheduledExecutor()
        scheduler?.scheduleWithFixedDelay({
            if (!isConnected) return@scheduleWithFixedDelay
            sendTelemetryAndPollCommands()
        }, 0L, intervalMs, TimeUnit.MILLISECONDS)
    }

    private fun sendTelemetryAndPollCommands() {
        var conn: HttpURLConnection? = null
        try {
            val payload = buildTelemetryJson()
            onPayloadPreview?.invoke(payload.toString(2))

            val url = URL("http://$laptopIp:8080/stream?token=$token")
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)

            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setFixedLengthStreamingMode(bytes.size)
                connectTimeout = 2000
                readTimeout = 2000
            }

            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode

            if (code == 403) {
                disconnectAndStop("Disconnected • Invalid Token (403)")
                return
            }

            if (code == 200) {
                consecutiveFailures = 0
                val responseBody = conn.inputStream.bufferedReader().use { it.readText() }
                handleLaptopResponse(responseBody)
            } else {
                registerFailure("HTTP $code")
            }
        } catch (e: Exception) {
            registerFailure(e.message ?: "Connection lost")
        } finally {
            conn?.disconnect()
        }
    }

    private fun registerFailure(reason: String) {
        consecutiveFailures++
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            disconnectAndStop("Disconnected • Lost connection ($reason)")
        }
    }

    private fun handleLaptopResponse(body: String) {
        if (body.isBlank()) return
        try {
            val json = JSONObject(body)
            val commands: JSONArray = json.optJSONArray("commands") ?: return
            for (i in 0 until commands.length()) {
                val cmdObj = commands.getJSONObject(i)
                val cmd = cmdObj.optString("cmd")
                val arg = cmdObj.optString("arg")
                mainHandler.post { executePhoneCommand(cmd, arg) }
            }
        } catch (_: Exception) {
        }
    }

    private fun executePhoneCommand(cmd: String, arg: String) {
        lastCommandResult = when (cmd) {
            "listen" -> {
                startVoiceListening()
                "listen"
            }
            "photo" -> {
                val useFront = arg.equals("front", ignoreCase = true)
                captureAndUploadPhoto(useFront)
                "photo(${if (useFront) "front" else "back"})"
            }
            "record" -> {
                val sec = arg.toIntOrNull()?.coerceIn(1, 30) ?: 5
                recordAndUploadAudio(sec)
                "record(${sec}s)"
            }
            "vibrate" -> {
                val ms = arg.toLongOrNull()?.coerceIn(50L, 5000L) ?: 400L
                vibratePhone(ms)
                "vibrate(${ms}ms)"
            }
            "torch" -> {
                val turnOn = when (arg.lowercase(Locale.US)) {
                    "on", "true", "1" -> true
                    "off", "false", "0" -> false
                    else -> !torchEnabled
                }
                setTorch(turnOn)
                "torch(${if (torchEnabled) "on" else "off"})"
            }
            "alarm" -> {
                playAlarmBeep()
                "alarm"
            }
            "speak" -> {
                val text = arg.ifBlank { "Alert from laptop" }
                if (ttsReady) {
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "bridge_tts")
                }
                "speak($text)"
            }
            "volume" -> {
                val pct = arg.toIntOrNull()?.coerceIn(0, 100) ?: 50
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, (max * pct) / 100, 0)
                "volume($pct%)"
            }
            "media" -> {
                sendMediaKey(arg)
                "media($arg)"
            }
            "clip" -> {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("BridgeClip", arg))
                "clip_set"
            }
            "toast" -> {
                Toast.makeText(applicationContext, arg.ifBlank { "Ping from Laptop" }, Toast.LENGTH_LONG).show()
                "toast"
            }
            "wake" -> {
                wakeScreenBriefly()
                "wake"
            }
            "disconnect" -> {
                disconnectAndStop("Disconnected by laptop command")
                "disconnect"
            }
            else -> "unknown($cmd)"
        }
    }

    private fun sendMediaKey(action: String) {
        val code = when (action.lowercase(Locale.US)) {
            "play", "pause", "playpause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun captureAndUploadPhoto(useFront: Boolean) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            lastCommandResult = "photo_denied_permission"
            return
        }
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val targetFacing = if (useFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
            } ?: cm.cameraIdList.firstOrNull() ?: return

            if (torchEnabled) setTorch(false)

            val reader = ImageReader.newInstance(1280, 720, ImageFormat.JPEG, 1)
            cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    reader.setOnImageAvailableListener({ r ->
                        val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        image.close()
                        camera.close()
                        reader.close()
                        uploadBinaryToLaptop("/upload?type=jpg", bytes, "image/jpeg")
                    }, cameraHandler)

                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                addTarget(reader.surface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            }
                            session.capture(req.build(), null, cameraHandler)
                        }
                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            camera.close()
                            reader.close()
                        }
                    }, cameraHandler)
                }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); reader.close() }
                override fun onError(camera: CameraDevice, error: Int) { camera.close(); reader.close() }
            }, cameraHandler)
        } catch (e: Exception) {
            lastCommandResult = "photo_err:${e.message}"
        }
    }

    private fun recordAndUploadAudio(seconds: Int) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            lastCommandResult = "record_denied_permission"
            return
        }
        ioExecutor.execute {
            val outFile = File(cacheDir, "bridge_clip.m4a")
            try {
                @Suppress("DEPRECATION")
                val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else MediaRecorder()
                recorder.apply {
                    setAudioSource(MediaRecorder.AudioSource.MIC)
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setOutputFile(outFile.absolutePath)
                    prepare()
                    start()
                }
                Thread.sleep(seconds * 1000L)
                recorder.stop()
                recorder.release()

                val bytes = outFile.readBytes()
                uploadBinaryToLaptop("/upload?type=m4a", bytes, "audio/mp4")
            } catch (e: Exception) {
                lastCommandResult = "record_err:${e.message}"
            } finally {
                outFile.delete()
            }
        }
    }

    private fun uploadBinaryToLaptop(pathAndQuery: String, data: ByteArray, mimeType: String) {
        ioExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("http://$laptopIp:8080$pathAndQuery&token=$token")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", mimeType)
                    setFixedLengthStreamingMode(data.size)
                    connectTimeout = 4000
                    readTimeout = 4000
                }
                conn.outputStream.use { it.write(data) }
                val code = conn.responseCode
                lastCommandResult = "uploaded(${data.size}B,HTTP $code)"
            } catch (e: Exception) {
                lastCommandResult = "upload_err:${e.message}"
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun vibratePhone(ms: Long) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) {
        }
    }

    private fun setTorch(enable: Boolean) {
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull() ?: return
            cm.setTorchMode(cameraId, enable)
            torchEnabled = enable
        } catch (_: Exception) {
        }
    }

    private fun playAlarmBeep() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = RingtoneManager.getRingtone(applicationContext, uri)
            ringtone?.play()
        } catch (_: Exception) {
        }
    }

    private fun wakeScreenBriefly() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val screenLock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "UniversalBridge::ScreenWake"
            )
            screenLock.acquire(5000L)
        } catch (_: Exception) {
        }
    }

    private fun buildTelemetryJson(): JSONObject {
        val btn = lastButtonPressed
        lastButtonPressed = ""

        val voiceText = pendingVoiceCommand
        pendingVoiceCommand = ""

        val dx = touchDxAccum
        val dy = touchDyAccum
        val tap = touchTapPending
        touchDxAccum = 0f
        touchDyAccum = 0f
        touchTapPending = false

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val rssi = wm?.connectionInfo?.rssi ?: 0

        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = try {
            if (isScreenOn) cm?.primaryClip?.getItemAt(0)?.text?.toString()?.take(200) ?: "" else ""
        } catch (_: Exception) {
            ""
        }

        return JSONObject().apply {
            put("timestamp_ms", System.currentTimeMillis())
            put("screen_on", isScreenOn)
            put("wifi_rssi", rssi)
            put("torch_on", torchEnabled)
            put("button_pressed", btn)
            put("voice_command", voiceText)
            put("is_listening", isListeningVoice)
            put("touch_dx", round2(dx))
            put("touch_dy", round2(dy))
            put("touch_tap", tap)
            put("last_cmd", lastCommandResult)
            put("clipboard", clipText)

            put("motion_mag", round2(motionMag))
            put("accel", JSONArray(listOf(round2(accelRaw[0]), round2(accelRaw[1]), round2(accelRaw[2]))))
            put("linear_accel", JSONArray(listOf(round2(linearAccel[0]), round2(linearAccel[1]), round2(linearAccel[2]))))
            put("gyro", JSONArray(listOf(round2(gyro[0]), round2(gyro[1]), round2(gyro[2]))))
            put("magnet", JSONArray(listOf(round2(magnet[0]), round2(magnet[1]), round2(magnet[2]))))

            put("proximity_cm", round2(proxDist))
            put("proximity_near", proxNear)
            put("light_lux", round2(lightLux))
            put("pressure_hpa", round2(pressureHpa))
            put("steps", stepCount.toInt())

            put("battery_pct", batteryPct)
            put("charging", isCharging)
            put("charge_type", chargeType)
            put("battery_temp_c", round2(batteryTempC))
        }
    }

    private fun round2(v: Float): Double = Math.round(v * 100.0) / 100.0

    private fun registerAllSensors() {
        sensorManager.unregisterListener(this)
        hasInitialGravity = false
        wasProxNear = false

        val types = intArrayOf(
            Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_MAGNETIC_FIELD,
            Sensor.TYPE_PROXIMITY,
            Sensor.TYPE_LIGHT,
            Sensor.TYPE_PRESSURE,
            Sensor.TYPE_STEP_COUNTER
        )
        for (type in types) {
            sensorManager.getDefaultSensor(type)?.let { sensor ->
                val rate = if (type == Sensor.TYPE_ACCELEROMETER) SensorManager.SENSOR_DELAY_GAME else SensorManager.SENSOR_DELAY_NORMAL
                sensorManager.registerListener(this, sensor, rate)
            }
        }

        if (!isReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            ContextCompat.registerReceiver(this, deviceReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            isReceiverRegistered = true
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                accelRaw = floatArrayOf(event.values[0], event.values[1], event.values[2])
                val alpha = 0.85f
                if (!hasInitialGravity) {
                    gravity[0] = event.values[0]
                    gravity[1] = event.values[1]
                    gravity[2] = event.values[2]
                    hasInitialGravity = true
                    return
                }
                gravity[0] = alpha * gravity[0] + (1f - alpha) * event.values[0]
                gravity[1] = alpha * gravity[1] + (1f - alpha) * event.values[1]
                gravity[2] = alpha * gravity[2] + (1f - alpha) * event.values[2]

                val lx = event.values[0] - gravity[0]
                val ly = event.values[1] - gravity[1]
                val lz = event.values[2] - gravity[2]
                linearAccel = floatArrayOf(lx, ly, lz)
                motionMag = sqrt(lx * lx + ly * ly + lz * lz)
            }
            Sensor.TYPE_GYROSCOPE -> {
                gyro = floatArrayOf(event.values[0], event.values[1], event.values[2])
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                magnet = floatArrayOf(event.values[0], event.values[1], event.values[2])
            }
            Sensor.TYPE_PROXIMITY -> {
                proxDist = event.values[0]
                val maxR = event.sensor.maximumRange
                val thresh = if (maxR > 0f) minOf(maxR * 0.5f, 4.5f) else 3.0f
                val nearNow = proxDist < thresh
                proxNear = nearNow

                val now = SystemClock.elapsedRealtime()
                if (waveVoiceEnabled && isConnected && nearNow && !wasProxNear && (now - lastWaveListenTime) > 4000L) {
                    lastWaveListenTime = now
                    wakeScreenBriefly()
                    startVoiceListening()
                }
                wasProxNear = nearNow
            }
            Sensor.TYPE_LIGHT -> {
                lightLux = event.values[0]
            }
            Sensor.TYPE_PRESSURE -> {
                pressureHpa = event.values[0]
            }
            Sensor.TYPE_STEP_COUNTER -> {
                stepCount = event.values[0]
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun startForegroundNotification(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Universal Sensor Bridge",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("Universal Full I/O Bridge")
        .setContentText(text)
        .setSmallIcon(R.drawable.ic_notification)
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        .addAction(
            android.R.drawable.ic_btn_speak_now,
            "Speak",
            PendingIntent.getService(
                this,
                2,
                Intent(this, SensorBridgeService::class.java).apply { action = ACTION_LISTEN_VOICE },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        .addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Disconnect",
            PendingIntent.getService(
                this,
                1,
                Intent(this, SensorBridgeService::class.java).apply { action = ACTION_STOP },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        .build()

    private fun acquireLocks() {
        wakeLock?.let { if (!it.isHeld) it.acquire(12 * 60 * 60 * 1000L) }
        try {
            wifiLock?.let { if (!it.isHeld) it.acquire() }
        } catch (_: Exception) {
        }
    }

    private fun disconnectAndStop(reason: String) {
        isConnected = false
        scheduler?.shutdownNow()
        scheduler = null
        sensorManager.unregisterListener(this)
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(deviceReceiver)
            } catch (_: Exception) {
            }
            isReceiverRegistered = false
        }
        if (torchEnabled) setTorch(false)
        wakeLock?.let { if (it.isHeld) it.release() }
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        onConnectionChanged?.invoke(false, reason)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isConnected = false
        scheduler?.shutdownNow()
        ioExecutor.shutdownNow()
        cameraThread?.quitSafely()
        sensorManager.unregisterListener(this)
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(deviceReceiver)
            } catch (_: Exception) {
            }
        }
        try {
            unregisterReceiver(usbTetheringReceiver)
        } catch (_: Exception) {
        }
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            if (cm != null) {
                cm.unregisterNetworkCallback(usbTetheringNetworkCallback)
            }
        } catch (_: Exception) {
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        mainHandler.post { speechRecognizer?.destroy() }
        tts?.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}