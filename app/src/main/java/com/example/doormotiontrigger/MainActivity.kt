package com.example.doormotiontrigger

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private data class ShortcutOption(val label: String, val key: String)

    private val shortcutOptions = listOf(
        ShortcutOption("Ctrl + Tab (Next Tab)", "ctrl_tab"),
        ShortcutOption("Alt + Tab (Switch Window)", "alt_tab"),
        ShortcutOption("Win + D (Show Desktop)", "win_d"),
        ShortcutOption("Mute / Unmute Audio", "mute_audio"),
        ShortcutOption("Mute Mic (Win + Alt + K)", "mute_mic"),
        ShortcutOption("Play / Pause Media", "play_pause"),
        ShortcutOption("Alert Beep Only (No Keys)", "alert_beep"),
        ShortcutOption("Lock Laptop Screen", "lock_pc"),
        ShortcutOption("Custom Shortcut (Python)", "custom")
    )

    private lateinit var pulseRing: View
    private lateinit var statusDot: View
    private lateinit var tvStatus: TextView
    private lateinit var tvLiveTelemetry: TextView

    private lateinit var etLaptopIp: EditText
    private lateinit var etToken: EditText
    private lateinit var tvCooldown: TextView
    private lateinit var seekCooldown: SeekBar

    private lateinit var cardMotion: MaterialCardView
    private lateinit var switchMotion: MaterialSwitch
    private lateinit var progressMotionLive: ProgressBar
    private lateinit var tvMotionThreshold: TextView
    private lateinit var seekMotionThreshold: SeekBar
    private lateinit var spinnerMotionAction: Spinner

    private lateinit var cardProximity: MaterialCardView
    private lateinit var switchProximity: MaterialSwitch
    private lateinit var spinnerProximityAction: Spinner

    private lateinit var cardLight: MaterialCardView
    private lateinit var switchLight: MaterialSwitch
    private lateinit var tvLightThreshold: TextView
    private lateinit var seekLightThreshold: SeekBar
    private lateinit var spinnerLightAction: Spinner

    private lateinit var cardBattery: MaterialCardView
    private lateinit var switchBattery: MaterialSwitch
    private lateinit var tvBatteryLevel: TextView
    private lateinit var seekBatteryLevel: SeekBar
    private lateinit var spinnerBatteryAction: Spinner

    private lateinit var btnTestPing: MaterialButton
    private lateinit var btnStart: MaterialButton
    private lateinit var btnStop: MaterialButton

    private var pulseAnimator: ObjectAnimator? = null

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startSensorHubService()
        } else {
            Toast.makeText(
                this,
                "Notification permission is needed to run while the screen is off.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupSpinners()
        setupListeners()
        loadSettings()
    }

    private fun bindViews() {
        pulseRing = findViewById(R.id.pulseRing)
        statusDot = findViewById(R.id.statusDot)
        tvStatus = findViewById(R.id.tvStatus)
        tvLiveTelemetry = findViewById(R.id.tvLiveTelemetry)

        etLaptopIp = findViewById(R.id.etLaptopIp)
        etToken = findViewById(R.id.etToken)
        tvCooldown = findViewById(R.id.tvCooldown)
        seekCooldown = findViewById(R.id.seekCooldown)

        cardMotion = findViewById(R.id.cardMotion)
        switchMotion = findViewById(R.id.switchMotion)
        progressMotionLive = findViewById(R.id.progressMotionLive)
        tvMotionThreshold = findViewById(R.id.tvMotionThreshold)
        seekMotionThreshold = findViewById(R.id.seekMotionThreshold)
        spinnerMotionAction = findViewById(R.id.spinnerMotionAction)

        cardProximity = findViewById(R.id.cardProximity)
        switchProximity = findViewById(R.id.switchProximity)
        spinnerProximityAction = findViewById(R.id.spinnerProximityAction)

        cardLight = findViewById(R.id.cardLight)
        switchLight = findViewById(R.id.switchLight)
        tvLightThreshold = findViewById(R.id.tvLightThreshold)
        seekLightThreshold = findViewById(R.id.seekLightThreshold)
        spinnerLightAction = findViewById(R.id.spinnerLightAction)

        cardBattery = findViewById(R.id.cardBattery)
        switchBattery = findViewById(R.id.switchBattery)
        tvBatteryLevel = findViewById(R.id.tvBatteryLevel)
        seekBatteryLevel = findViewById(R.id.seekBatteryLevel)
        spinnerBatteryAction = findViewById(R.id.spinnerBatteryAction)

        btnTestPing = findViewById(R.id.btnTestPing)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
    }

    private fun setupSpinners() {
        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            shortcutOptions.map { it.label }
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

        spinnerMotionAction.adapter = adapter
        spinnerProximityAction.adapter = adapter
        spinnerLightAction.adapter = adapter
        spinnerBatteryAction.adapter = adapter
    }

    private fun setupListeners() {
        seekCooldown.setOnSeekBarChangeListener(simpleSeekListener { p ->
            tvCooldown.text = "Cooldown Between Signals: ${p + 1}.0 sec"
        })

        seekMotionThreshold.setOnSeekBarChangeListener(simpleSeekListener { p ->
            val value = (p + 2) / 10.0f
            tvMotionThreshold.text = String.format(
                Locale.US,
                "Sensitivity Threshold: %.1f m/s² (Lower = more sensitive)",
                value
            )
        })

        seekLightThreshold.setOnSeekBarChangeListener(simpleSeekListener { p ->
            val lux = (p + 1) * 10
            tvLightThreshold.text = "Light Spike Threshold: +$lux lux"
        })

        seekBatteryLevel.setOnSeekBarChangeListener(simpleSeekListener { p ->
            val pct = p + 5
            tvBatteryLevel.text = "Low Battery Alert Below: $pct%"
        })

        switchMotion.setOnCheckedChangeListener { _, checked -> animateCardToggle(cardMotion, checked) }
        switchProximity.setOnCheckedChangeListener { _, checked -> animateCardToggle(cardProximity, checked) }
        switchLight.setOnCheckedChangeListener { _, checked -> animateCardToggle(cardLight, checked) }
        switchBattery.setOnCheckedChangeListener { _, checked -> animateCardToggle(cardBattery, checked) }

        btnTestPing.setOnClickListener {
            bounceView(it)
            testPing()
        }

        btnStart.setOnClickListener {
            bounceView(it)
            if (!saveSettings()) return@setOnClickListener
            checkPermissionAndStart()
        }

        btnStop.setOnClickListener {
            bounceView(it)
            stopService(Intent(this, MotionDetectorService::class.java))
            updateUiState(false, "Stopped")
        }
    }

    override fun onStart() {
        super.onStart()
        updateUiState(
            MotionDetectorService.isRunning,
            if (MotionDetectorService.isRunning) "Monitoring active" else "Stopped • Ready to connect"
        )

        MotionDetectorService.onStateChanged = { running, message ->
            runOnUiThread { updateUiState(running, message) }
        }

        MotionDetectorService.onTelemetry = { motion, lux, isNear, batPct, charging ->
            runOnUiThread {
                val luxText = if (lux >= 0f) "${lux.toInt()} lx" else "--"
                val proxText = if (isNear) "NEAR" else "FAR"
                val batText = if (batPct >= 0) "$batPct%${if (charging) " ⚡" else ""}" else "--"
                tvLiveTelemetry.text = String.format(
                    Locale.US,
                    "Motion: %.2f m/s²  |  Light: %s  |  Prox: %s  |  Bat: %s",
                    motion, luxText, proxText, batText
                )
                val barVal = (motion * 10f).toInt().coerceIn(0, 50)
                ObjectAnimator.ofInt(progressMotionLive, "progress", barVal).setDuration(120).start()
            }
        }

        MotionDetectorService.onTriggerEvent = { source, _ ->
            runOnUiThread {
                when (source) {
                    "motion" -> bounceView(cardMotion)
                    "proximity" -> bounceView(cardProximity)
                    "light" -> bounceView(cardLight)
                    "battery" -> bounceView(cardBattery)
                }
            }
        }
    }

    override fun onStop() {
        MotionDetectorService.onStateChanged = null
        MotionDetectorService.onTelemetry = null
        MotionDetectorService.onTriggerEvent = null
        stopPulseAnimation()
        super.onStop()
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences(MotionDetectorService.PREFS_NAME, Context.MODE_PRIVATE)
        etLaptopIp.setText(prefs.getString(MotionDetectorService.KEY_IP, ""))
        etToken.setText(prefs.getString(MotionDetectorService.KEY_TOKEN, "door1234"))

        val cooldownSec = prefs.getInt(MotionDetectorService.KEY_COOLDOWN_SEC, 5).coerceIn(1, 15)
        seekCooldown.progress = cooldownSec - 1
        tvCooldown.text = "Cooldown Between Signals: $cooldownSec.0 sec"

        val motionOn = prefs.getBoolean(MotionDetectorService.KEY_MOTION_ENABLED, true)
        switchMotion.isChecked = motionOn
        animateCardToggle(cardMotion, motionOn)
        val motionThresh = prefs.getFloat(MotionDetectorService.KEY_MOTION_THRESHOLD, 0.8f)
        seekMotionThreshold.progress = ((motionThresh * 10f).toInt() - 2).coerceIn(0, 48)
        tvMotionThreshold.text = String.format(
            Locale.US,
            "Sensitivity Threshold: %.1f m/s² (Lower = more sensitive)",
            motionThresh
        )
        selectSpinnerByKey(spinnerMotionAction, prefs.getString(MotionDetectorService.KEY_MOTION_ACTION, "ctrl_tab"))

        val proxOn = prefs.getBoolean(MotionDetectorService.KEY_PROX_ENABLED, true)
        switchProximity.isChecked = proxOn
        animateCardToggle(cardProximity, proxOn)
        selectSpinnerByKey(spinnerProximityAction, prefs.getString(MotionDetectorService.KEY_PROX_ACTION, "mute_audio"))

        val lightOn = prefs.getBoolean(MotionDetectorService.KEY_LIGHT_ENABLED, false)
        switchLight.isChecked = lightOn
        animateCardToggle(cardLight, lightOn)
        val lightThresh = prefs.getFloat(MotionDetectorService.KEY_LIGHT_THRESHOLD, 60f).toInt()
        seekLightThreshold.progress = ((lightThresh / 10) - 1).coerceIn(0, 29)
        tvLightThreshold.text = "Light Spike Threshold: +$lightThresh lux"
        selectSpinnerByKey(spinnerLightAction, prefs.getString(MotionDetectorService.KEY_LIGHT_ACTION, "alert_beep"))

        val batOn = prefs.getBoolean(MotionDetectorService.KEY_BATTERY_ENABLED, true)
        switchBattery.isChecked = batOn
        animateCardToggle(cardBattery, batOn)
        val batLow = prefs.getInt(MotionDetectorService.KEY_BATTERY_LOW_PCT, 20).coerceIn(5, 50)
        seekBatteryLevel.progress = batLow - 5
        tvBatteryLevel.text = "Low Battery Alert Below: $batLow%"
        selectSpinnerByKey(spinnerBatteryAction, prefs.getString(MotionDetectorService.KEY_BATTERY_ACTION, "alert_beep"))
    }

    private fun saveSettings(): Boolean {
        val cleanIp = sanitizeIp(etLaptopIp.text.toString())
        val token = etToken.text.toString().trim()

        if (cleanIp.isEmpty()) {
            etLaptopIp.error = "Enter your laptop's local IP"
            return false
        }
        if (token.isEmpty()) {
            etToken.error = "Enter a secret token"
            return false
        }

        etLaptopIp.setText(cleanIp)

        getSharedPreferences(MotionDetectorService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(MotionDetectorService.KEY_IP, cleanIp)
            .putString(MotionDetectorService.KEY_TOKEN, token)
            .putInt(MotionDetectorService.KEY_COOLDOWN_SEC, seekCooldown.progress + 1)
            .putBoolean(MotionDetectorService.KEY_MOTION_ENABLED, switchMotion.isChecked)
            .putFloat(MotionDetectorService.KEY_MOTION_THRESHOLD, (seekMotionThreshold.progress + 2) / 10.0f)
            .putString(MotionDetectorService.KEY_MOTION_ACTION, selectedKey(spinnerMotionAction))
            .putBoolean(MotionDetectorService.KEY_PROX_ENABLED, switchProximity.isChecked)
            .putString(MotionDetectorService.KEY_PROX_ACTION, selectedKey(spinnerProximityAction))
            .putBoolean(MotionDetectorService.KEY_LIGHT_ENABLED, switchLight.isChecked)
            .putFloat(MotionDetectorService.KEY_LIGHT_THRESHOLD, ((seekLightThreshold.progress + 1) * 10).toFloat())
            .putString(MotionDetectorService.KEY_LIGHT_ACTION, selectedKey(spinnerLightAction))
            .putBoolean(MotionDetectorService.KEY_BATTERY_ENABLED, switchBattery.isChecked)
            .putInt(MotionDetectorService.KEY_BATTERY_LOW_PCT, seekBatteryLevel.progress + 5)
            .putString(MotionDetectorService.KEY_BATTERY_ACTION, selectedKey(spinnerBatteryAction))
            .apply()

        return true
    }

    private fun sanitizeIp(raw: String): String {
        return raw.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore(":")
            .substringBefore("/")
    }

    private fun selectSpinnerByKey(spinner: Spinner, key: String?) {
        val idx = shortcutOptions.indexOfFirst { it.key == key }.takeIf { it >= 0 } ?: 0
        spinner.setSelection(idx)
    }

    private fun selectedKey(spinner: Spinner): String {
        val idx = spinner.selectedItemPosition.coerceIn(0, shortcutOptions.lastIndex)
        return shortcutOptions[idx].key
    }

    private fun checkPermissionAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        startSensorHubService()
    }

    private fun startSensorHubService() {
        val intent = Intent(this, MotionDetectorService::class.java).apply {
            action = MotionDetectorService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun testPing() {
        val cleanIp = sanitizeIp(etLaptopIp.text.toString())
        if (cleanIp.isEmpty()) {
            etLaptopIp.error = "Enter your laptop's local IP first"
            return
        }
        etLaptopIp.setText(cleanIp)
        tvStatus.text = "Pinging $cleanIp:8080..."

        Thread {
            var connection: HttpURLConnection? = null
            try {
                val url = URL("http://$cleanIp:8080/ping")
                connection = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 2500
                    readTimeout = 2500
                }
                val code = connection.responseCode
                val body = connection.inputStream.bufferedReader().use { it.readText().trim() }
                runOnUiThread { tvStatus.text = "Connected! Ping OK ($code) - $body" }
            } catch (e: Exception) {
                runOnUiThread { tvStatus.text = "Ping failed: ${e.message}" }
            } finally {
                connection?.disconnect()
            }
        }.start()
    }

    private fun updateUiState(running: Boolean, message: String) {
        tvStatus.text = message
        btnStop.isEnabled = running
        val dotColor = ContextCompat.getColor(
            this,
            if (running) R.color.status_active else R.color.status_idle
        )
        statusDot.backgroundTintList = ColorStateList.valueOf(dotColor)

        if (running) {
            startPulseAnimation()
        } else {
            stopPulseAnimation()
            progressMotionLive.progress = 0
        }
    }

    private fun startPulseAnimation() {
        if (pulseAnimator?.isRunning == true) return
        pulseRing.alpha = 0.8f
        val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.7f, 1.55f)
        val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.7f, 1.55f)
        val alpha = PropertyValuesHolder.ofFloat(View.ALPHA, 0.85f, 0f)
        pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(pulseRing, scaleX, scaleY, alpha).apply {
            duration = 1400
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopPulseAnimation() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        pulseRing.alpha = 0f
        pulseRing.scaleX = 1f
        pulseRing.scaleY = 1f
    }

    private fun animateCardToggle(card: MaterialCardView, enabled: Boolean) {
        card.animate()
            .alpha(if (enabled) 1.0f else 0.55f)
            .setDuration(180)
            .start()
    }

    private fun bounceView(view: View) {
        val sx = ObjectAnimator.ofFloat(view, View.SCALE_X, 1f, 0.96f, 1.02f, 1f)
        val sy = ObjectAnimator.ofFloat(view, View.SCALE_Y, 1f, 0.96f, 1.02f, 1f)
        AnimatorSet().apply {
            playTogether(sx, sy)
            duration = 260
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun simpleSeekListener(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = onChange(progress)
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }
}