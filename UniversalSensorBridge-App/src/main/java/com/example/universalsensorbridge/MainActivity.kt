package com.example.universalsensorbridge

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.EditText
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var mainScrollView: ScrollView
    private lateinit var pulseRing: View
    private lateinit var statusDot: View
    private lateinit var tvConnectionStatus: TextView
    private lateinit var tvDetectedSensors: TextView
    private lateinit var tvVoiceStatus: TextView
    private lateinit var btnVoiceSpeak: MaterialButton
    private lateinit var switchWaveVoice: MaterialSwitch
    private lateinit var touchpadArea: TextView
    private lateinit var etLaptopIp: EditText
    private lateinit var etToken: EditText
    private lateinit var tvStreamRate: TextView
    private lateinit var seekStreamRate: SeekBar
    private lateinit var btnConnect: MaterialButton
    private lateinit var btnDisconnect: MaterialButton
    private lateinit var tvLiveJson: TextView

    private var pulseAnimator: ObjectAnimator? = null
    private var pendingVoiceAfterPermission = false

    private val requestPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (pendingVoiceAfterPermission) {
            pendingVoiceAfterPermission = false
            triggerVoiceListen()
        } else {
            startBridgeService()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        mainScrollView = findViewById(R.id.mainScrollView)
        pulseRing = findViewById(R.id.pulseRing)
        statusDot = findViewById(R.id.statusDot)
        tvConnectionStatus = findViewById(R.id.tvConnectionStatus)
        tvDetectedSensors = findViewById(R.id.tvDetectedSensors)
        tvVoiceStatus = findViewById(R.id.tvVoiceStatus)
        btnVoiceSpeak = findViewById(R.id.btnVoiceSpeak)
        switchWaveVoice = findViewById(R.id.switchWaveVoice)
        touchpadArea = findViewById(R.id.touchpadArea)
        etLaptopIp = findViewById(R.id.etLaptopIp)
        etToken = findViewById(R.id.etToken)
        tvStreamRate = findViewById(R.id.tvStreamRate)
        seekStreamRate = findViewById(R.id.seekStreamRate)
        btnConnect = findViewById(R.id.btnConnect)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        tvLiveJson = findViewById(R.id.tvLiveJson)

        detectAvailableHardware()
        loadPrefs()
        setupTouchpad()

        seekStreamRate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val hz = progress + 1
                val ms = 1000L / hz
                tvStreamRate.text = "Stream Rate: $hz updates/sec ($ms ms)"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        switchWaveVoice.setOnCheckedChangeListener { _, checked ->
            getSharedPreferences(SensorBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(SensorBridgeService.KEY_WAVE_VOICE, checked)
                .apply()
        }

        btnVoiceSpeak.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                pendingVoiceAfterPermission = true
                requestPermissionsLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            } else {
                triggerVoiceListen()
            }
        }

        btnConnect.setOnClickListener {
            if (!savePrefs()) return@setOnClickListener
            checkPermissionsAndConnect()
        }

        btnDisconnect.setOnClickListener {
            val stopIntent = Intent(this, SensorBridgeService::class.java).apply {
                action = SensorBridgeService.ACTION_STOP
            }
            startService(stopIntent)
            updateUi(false, "Disconnected • Stopped")
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchpad() {
        var lastX = 0f
        var lastY = 0f
        var downX = 0f
        var downY = 0f

        touchpadArea.setOnTouchListener { v, event ->
            mainScrollView.requestDisallowInterceptTouchEvent(true)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    downX = event.x
                    downY = event.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    lastX = event.x
                    lastY = event.y
                    if (SensorBridgeService.isConnected) {
                        val i = Intent(this, SensorBridgeService::class.java).apply {
                            action = SensorBridgeService.ACTION_TOUCH_EVENT
                            putExtra(SensorBridgeService.EXTRA_TOUCH_DX, dx)
                            putExtra(SensorBridgeService.EXTRA_TOUCH_DY, dy)
                        }
                        startService(i)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    mainScrollView.requestDisallowInterceptTouchEvent(false)
                    if (abs(event.x - downX) < 12f && abs(event.y - downY) < 12f && SensorBridgeService.isConnected) {
                        val i = Intent(this, SensorBridgeService::class.java).apply {
                            action = SensorBridgeService.ACTION_TOUCH_EVENT
                            putExtra(SensorBridgeService.EXTRA_TOUCH_TAP, true)
                        }
                        startService(i)
                    }
                    v.performClick()
                }
            }
            true
        }
    }

    override fun onStart() {
        super.onStart()
        updateUi(
            SensorBridgeService.isConnected,
            if (SensorBridgeService.isConnected) "Connected • Full I/O Active" else "Disconnected • Idle"
        )
        SensorBridgeService.onConnectionChanged = { connected, msg ->
            runOnUiThread { updateUi(connected, msg) }
        }
        SensorBridgeService.onPayloadPreview = { jsonText ->
            runOnUiThread { tvLiveJson.text = jsonText }
        }
        SensorBridgeService.onVoiceStatus = { status ->
            runOnUiThread { tvVoiceStatus.text = status }
        }
    }

    override fun onStop() {
        SensorBridgeService.onConnectionChanged = null
        SensorBridgeService.onPayloadPreview = null
        SensorBridgeService.onVoiceStatus = null
        stopPulse()
        super.onStop()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (SensorBridgeService.isConnected &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            val name = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) "volume_up" else "volume_down"
            val i = Intent(this, SensorBridgeService::class.java).apply {
                action = SensorBridgeService.ACTION_KEY_EVENT
                putExtra(SensorBridgeService.EXTRA_KEY_NAME, name)
            }
            startService(i)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun triggerVoiceListen() {
        val intent = Intent(this, SensorBridgeService::class.java).apply {
            action = SensorBridgeService.ACTION_LISTEN_VOICE
        }
        startService(intent)
    }

    private fun detectAvailableHardware() {
        val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val list = buildList {
            add("Camera")
            add("Mic")
            add("Touchpad")
            if (sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null) add("Accel")
            if (sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null) add("Gyro")
            if (sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null) add("Magnet")
            if (sm.getDefaultSensor(Sensor.TYPE_PROXIMITY) != null) add("Prox")
            if (sm.getDefaultSensor(Sensor.TYPE_LIGHT) != null) add("Light")
            add("Battery/Torch/Vibe/TTS")
        }
        tvDetectedSensors.text = "Full I/O Modules: ${list.joinToString(" • ")}"
    }

    private fun loadPrefs() {
        val prefs = getSharedPreferences(SensorBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
        etLaptopIp.setText(prefs.getString(SensorBridgeService.KEY_IP, ""))
        etToken.setText(prefs.getString(SensorBridgeService.KEY_TOKEN, "door1234"))
        switchWaveVoice.isChecked = prefs.getBoolean(SensorBridgeService.KEY_WAVE_VOICE, true)
        val intervalMs = prefs.getLong(SensorBridgeService.KEY_INTERVAL_MS, 200L)
        val hz = (1000L / intervalMs).toInt().coerceIn(1, 20)
        seekStreamRate.progress = hz - 1
        tvStreamRate.text = "Stream Rate: $hz updates/sec ($intervalMs ms)"
    }

    private fun savePrefs(): Boolean {
        val ip = etLaptopIp.text.toString().trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore(":")
            .substringBefore("/")
        val token = etToken.text.toString().trim()

        if (ip.isEmpty()) {
            etLaptopIp.error = "Enter your laptop's local IP"
            return false
        }
        if (token.isEmpty()) {
            etToken.error = "Enter a secret token"
            return false
        }
        etLaptopIp.setText(ip)

        val hz = seekStreamRate.progress + 1
        val intervalMs = 1000L / hz

        getSharedPreferences(SensorBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(SensorBridgeService.KEY_IP, ip)
            .putString(SensorBridgeService.KEY_TOKEN, token)
            .putLong(SensorBridgeService.KEY_INTERVAL_MS, intervalMs)
            .putBoolean(SensorBridgeService.KEY_WAVE_VOICE, switchWaveVoice.isChecked)
            .apply()
        return true
    }

    private fun checkPermissionsAndConnect() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.ACTIVITY_RECOGNITION)
        }

        if (needed.isNotEmpty()) {
            requestPermissionsLauncher.launch(needed.toTypedArray())
        } else {
            startBridgeService()
        }
    }

    private fun startBridgeService() {
        tvConnectionStatus.text = "Connecting to laptop..."
        val intent = Intent(this, SensorBridgeService::class.java).apply {
            action = SensorBridgeService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun updateUi(connected: Boolean, msg: String) {
        tvConnectionStatus.text = msg
        btnDisconnect.isEnabled = connected
        val colorRes = if (connected) R.color.status_connected else R.color.status_idle
        statusDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))

        if (connected) {
            startPulse()
        } else {
            stopPulse()
            tvLiveJson.text = "Disconnected. Bridge stopped to save battery."
        }
    }

    private fun startPulse() {
        if (pulseAnimator?.isRunning == true) return
        pulseRing.alpha = 0.85f
        val sx = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.7f, 1.6f)
        val sy = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.7f, 1.6f)
        val al = PropertyValuesHolder.ofFloat(View.ALPHA, 0.85f, 0f)
        pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(pulseRing, sx, sy, al).apply {
            duration = 1300
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        pulseRing.alpha = 0f
        pulseRing.scaleX = 1f
        pulseRing.scaleY = 1f
    }
}