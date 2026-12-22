package uk.mark.obddash

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity(), ObdConnection.Listener, DashCam.Listener {

    private lateinit var tempGauge: CoolantBarView
    private lateinit var rpmGauge: GaugeView
    private lateinit var rustyView: RustyView
    private lateinit var rusty: Rusty
    private lateinit var idleText: TextView
    private lateinit var fuelTank: FuelTankView
    private lateinit var costText: TextView
    private var todayLitres = 0.0
    /** Fuel put in today (£), from Add fuel, for the stats page. */
    private var todayFuelBought = 0.0
    /** Today's work day: first and last time the car was running (wall-clock ms, 0 = not yet). */
    private var shiftStart = 0L
    private var shiftEnd = 0L
    private lateinit var timerText: TextView
    private lateinit var timerLabel: TextView

    // Stopwatch: running since timerStart (elapsedRealtime), plus time banked from earlier runs.
    private var timerStart = 0L
    private var timerBanked = 0L
    private val timerRunning get() = timerStart != 0L
    private val timerTick = object : Runnable {
        override fun run() {
            showTimer()
            if (timerRunning) timerText.postDelayed(this, 500)
        }
    }
    private lateinit var voltsText: TextView
    private lateinit var todayText: TextView
    private lateinit var statusText: TextView
    private lateinit var voiceButton: Button
    private lateinit var hotspotButton: Button
    private lateinit var iphoneButton: Button
    private lateinit var wifiIcon: WifiIconDrawable
    private lateinit var batteryText: TextView
    private lateinit var limitText: TextView
    private var wifiUp = false
    private var netCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val hotspotTimeout = Runnable { hotspotGaveUp() }

    private var obd: ObdConnection? = null
    private var connected = false

    // Today's mileage, worked out from speed × time.
    private var todayKm = 0.0
    private var todayDate = ""
    private var lastSpeedTime = 0L
    private var idleSec = 0.0
    private var driveSec = 0.0
    private lateinit var driveText: TextView

    // Throttle sensors never read 0% when shut (the C1 sits around 12%), so we learn the
    // lowest value seen and count from there.
    private var throttleMin = 100

    private lateinit var fuel: FuelTracker
    private var tts: android.speech.tts.TextToSpeech? = null
    private var ttsReady = false
    private val lastSaid = HashMap<String, Long>()
    private var lastRpm = 0
    private var lastBeep = 0L
    /** Loud double beep at full volume, made in code so it isn't limited like the system beep. */
    private val beeper: android.media.AudioTrack? by lazy {
        try {
            val rate = 44100
            fun beep(ms: Int) = ShortArray(rate * ms / 1000) { i ->
                // Square-ish wave at 2 kHz: cuts through road noise much better than a soft sine.
                val v = Math.sin(2 * Math.PI * 2000 * i / rate)
                val edge = minOf(i, rate * ms / 1000 - i).coerceAtMost(200) / 200.0  // tiny fade, no clicks
                ((if (v >= 0) 1.0 else -1.0) * 32000 * edge).toInt().toShort()
            }
            val gap = ShortArray(rate * 80 / 1000)
            val pcm = beep(180) + gap + beep(180)
            android.media.AudioTrack.Builder()
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(android.media.AudioFormat.Builder()
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build().apply { write(pcm, 0, pcm.size); setVolume(1f) }
        } catch (e: Exception) { null }
    }

    private lateinit var clockText: TextView
    private lateinit var xmasText: TextView
    private lateinit var printerText: TextView
    private var printerTicks = 0
    private var printerWas = ""
    private var printerEndedAt = 0L
    private val clockHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val clockTick = object : Runnable {
        override fun run() {
            clockText.text = SimpleDateFormat("HH:mm", Locale.UK).format(Date())
            showXmas()
            refreshBattery()
            addGpsGap()
            obdWatchdog()
            if (printerTicks++ % 3 == 0) checkPrinter()   // every 30 s
            clockHandler.postDelayed(this, 10_000)
        }
    }
    private lateinit var updater: Updater
    private var lastSave = 0L
    private val engine = EngineSound()
    private val radio by lazy { Radio(this, prefs) }
    private lateinit var radioButton: Button
    private lateinit var turboButton: Button
    private lateinit var scanButton: Button
    private var scanner: AddressScanner? = null
    private lateinit var camButton: Button
    private lateinit var speedText: TextView
    private lateinit var tempText: TextView
    private var camPage: android.widget.FrameLayout? = null
    private var camImage: android.widget.ImageView? = null
    private var camInfo: TextView? = null
    private var clipView: android.widget.FrameLayout? = null
    private val scanTicker by lazy {
        try { android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 100) } catch (_: Exception) { null }
    }
    private var lastStatsSend = 0L
    private var lastSentKm = -1.0

    private val prefs by lazy { getSharedPreferences("dash", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SettingsServer.start(prefs)   // companion's settings page on port 8080
        // Always landscape, even when opened over the lock screen or with the phone lying flat.
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Use the whole screen, including the strip beside the camera notch, so the dash fills
        // as much of the car screen as possible.
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        Power.dimPanel(this)
        Power.applyDimAll(this)
        // Ask once for "Modify system settings" so the whole phone can be dimmed in the car.
        if (!Power.canDimAll(this) && !prefs.getBoolean("dimAllAsked", false)) {
            prefs.edit().putBoolean("dimAllAsked", true).apply()
            Power.askDimAllPermission(this)
        }
        // Show the dash over the lock screen and switch the screen on, so it comes up in the car
        // without typing the phone's code. Other apps still need unlocking.
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        buildUi()
        startPhotoWatch()
        Hotspot.load(prefs)
        JustEat.load(prefs)
        watchWifi()
        val bat = registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        // Battery-level updates can be held back while the screen is off, so also listen for the
        // charger actually being pulled (car switched off) – that one always comes through.
        registerReceiver(unplugReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_POWER_CONNECTED)
        })
        // Don't give up on the dongle: retry when Bluetooth comes on, and try straight away
        // when Android sees the dongle connect.
        registerReceiver(btReceiver, IntentFilter().apply {
            addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED)
        })
        if (!Power.charging(this)) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        bat?.let { showBattery(it) }

        todayDate = prefs.getString("todayDate", "") ?: ""
        todayKm = prefs.getFloat("todayKm", 0f).toDouble()
        idleSec = prefs.getFloat("idleSec", 0f).toDouble()
        driveSec = prefs.getFloat("driveSec", 0f).toDouble()
        todayLitres = prefs.getFloat("todayLitres", 0f).toDouble()
        todayFuelBought = prefs.getFloat("todayFuelBought", 0f).toDouble()
        shiftStart = prefs.getLong("shiftStart", 0L)
        shiftEnd = prefs.getLong("shiftEnd", 0L)
        throttleMin = prefs.getInt("throttleMin", 100)
        fuel = FuelTracker(prefs)
        showFuel()
        tts = android.speech.tts.TextToSpeech(this) { status ->
            if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                tts?.language = Locale.UK
                ttsReady = true
            }
        }
        checkNewDay()
        showToday()
        if (prefs.getBoolean("turbo", false)) setTurbo(true)
        // Radio was on when the car was switched off (or a note had it paused): bring it back.
        if (prefs.getBoolean(KEY_RADIO_RESUME, false) && radio.station != null) holdRadio(5_000L)
        uiHandler.post(radioGuard)

        // Keep the whole app running (dongle, warnings, beeps) when the phone locks or the dash is behind Maps.
        DashService.start(this)
        // Dash cam: records the back camera while the car's on (asks for the camera first time).
        DashCam.listener = this
        DashCam.start(this)
        uiHandler.post(camTick)

        updater = Updater(this)
        val filter = IntentFilter(Updater.ACTION_INSTALL)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(installReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(installReceiver, filter)
        checkForUpdate(quiet = true)

        val needBt = Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        val ask = ArrayList<String>()
        if (needBt) ask.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (DashCam.isOn(this) && !DashCam.hasCamera(this)) ask.add(Manifest.permission.CAMERA)
        if (!Places.hasPermission(this)) {
            ask.add(Manifest.permission.ACCESS_FINE_LOCATION)
            ask.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (ask.isNotEmpty()) requestPermissions(ask.toTypedArray(), 1)
        if (!needBt) startObd()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == Rusty.REQ_MIC) {
            if (::rusty.isInitialized) rusty.onMicPermission(grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED)
            return
        }
        if (requestCode == REQ_CAMERA_DASH) {
            if (DashCam.hasCamera(this)) { DashCam.start(this); showCamPage() }
            else statusText.text = "The dash cam needs the camera – allow it for C1 Dash"
            return
        }
        if (requestCode == REQ_CAMERA) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startScan()
            else statusText.text = "Scan needs the camera – allow it for C1 Dash"
            return
        }
        if (requestCode == REQ_CONTACTS) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) callLaura()
            else statusText.text = "Can't ring Laura without contacts access"
            return
        }
        if (requestCode == 2) {
            updateVoiceButton()
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) voiceSettings()
            return
        }
        if (Manifest.permission.BLUETOOTH_CONNECT in permissions) {
            if (Build.VERSION.SDK_INT < 31 ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) startObd()
            else statusText.text = "Bluetooth permission is needed to talk to the dongle"
        }
        checkPlaces()
        DashCam.start(this)
    }

    override fun onResume() {
        super.onResume()
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        releaseLandscape()
        clockHandler.removeCallbacks(clockTick)
        clockTick.run()
        hideSystemBars()
        updateVoiceButton()
        reviveListener()
        if (::rusty.isInitialized) rusty.onResume()
        DashCam.start(this)
    }

    override fun onPause() {
        if (::rusty.isInitialized) rusty.onPause()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) { hideSystemBars(); dismissLockIfTrusted() }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(camTick)
        if (DashCam.listener === this) DashCam.listener = null
        DashCam.previewWanted = false
        DashCam.stop(this)
        scanner?.close(); scanner = null
        scanTicker?.release()
        if (::rusty.isInitialized) rusty.onDestroy()
        releaseLandscape()
        if (::fuel.isInitialized) fuel.save()
        tts?.shutdown()
        engine.stop()
        uiHandler.removeCallbacks(radioGuard)
        radio.stop()
        clockHandler.removeCallbacks(clockTick)
        obd?.stop()
        SettingsServer.stop()
        Places.stop()
        DashService.stop(this)
        saveToday()
        try { unregisterReceiver(installReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(unplugReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(btReceiver) } catch (_: Exception) {}
        netCallback?.let {
            try { (getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
        uiHandler.removeCallbacks(hotspotTimeout)
        uiHandler.removeCallbacks(photoTick)
        uiHandler.removeCallbacks(photoHide)
        photoWorker.shutdownNow()
        super.onDestroy()
    }

    // ---------- Bluetooth ----------

    private fun adapter(): BluetoothAdapter? =
        (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private fun startObd() {
        val ad = adapter()
        if (ad == null) {
            statusText.text = "This phone has no Bluetooth"
            return
        }
        if (!ad.isEnabled) {
            statusText.text = "Bluetooth is off – turn it on, then tap Dongle"
            return
        }
        val addr = prefs.getString("device", null)
        if (addr == null) {
            pickDevice()
            return
        }
        ObdConnection.init(prefs)
        obd?.stop()
        obd = ObdConnection(ad, addr, this) { isCharging() }.also { it.fastRevs = turboRevs(); it.cycleMs = if (saverOn) 1000L else 500L; it.start() }
    }

    @SuppressLint("MissingPermission")
    private fun pickDevice() {
        val ad = adapter() ?: return
        val devices = try { ad.bondedDevices.toList() } catch (e: SecurityException) { emptyList() }
        if (devices.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("No paired dongle")
                .setMessage("Plug the ELM327 into the car, turn the ignition on, then pair it in Bluetooth settings (it's usually called OBDII, PIN 1234 or 0000). Then come back and tap Dongle.")
                .setPositiveButton("Bluetooth settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        // Put anything that looks like an OBD dongle at the top.
        val sorted = devices.sortedByDescending {
            val n = (it.name ?: "").uppercase()
            n.contains("OBD") || n.contains("ELM") || n.contains("V-LINK")
        }
        val names = sorted.map { "${it.name ?: "Unknown"}  (${it.address})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Which one is the OBD dongle?")
            .setItems(names) { _, i ->
                prefs.edit().putString("device", sorted[i].address).apply()
                startObd()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- OBD callbacks ----------

    override fun onStatus(text: String, connected: Boolean) {
        if (connected && !this.connected) unlockIfTrusted()
        if (!connected && this.connected) {
            engine.rpm = 0f
            sendStats(force = true)   // engine off / end of a drive: send the day's miles
        }
        this.connected = connected
        CarState.connected = connected
        statusText.text = if (connected && text == "Connected") "Connected  ●" else text
        statusText.setTextColor(if (connected) GREEN else GaugeView.GREY)
    }

    override fun onReading(r: ObdConnection.Reading) {
        CarState.rpm = r.rpm
        CarState.speedKmh = r.speedKmh
        showLimit()
        CarState.coolantC = r.coolantC
        CarState.intakeC = r.intakeC
        CarState.loadPct = r.loadPct
        CarState.volts = r.volts
        tempGauge.value = r.coolantC?.toFloat()
        fuelTank.onSpeed(r.speedKmh)
        rpmGauge.value = r.rpm?.toFloat()

        val v = r.volts
        setTile(voltsText, v?.let { String.format(Locale.UK, "%.1fV", it) }, warn = v != null && v < 11.8f)

        // Add up distance from speed. Gaps over ~30 s (dropouts) are ignored.
        checkNewDay()
        val now = SystemClock.elapsedRealtime()
        val sp = r.speedKmh
        if (sp != null) {
            CarState.obdSpeedAt = now
            if (lastSpeedTime != 0L) {
                val hours = (now - lastSpeedTime) / 3_600_000.0
                if (hours > 0 && hours < 30.0 / 3600) {
                    todayKm += sp * hours
                    todayLitres += fuel.tick(r.rpm, r.loadPct, sp, hours)
                    // Engine running but not moving = idling.
                    if (sp == 0 && (r.rpm ?: 0) > 300) idleSec += hours * 3600
                    // Moving = driving time.
                    if (sp > 0) driveSec += hours * 3600
                }
            }
            lastSpeedTime = now
        } else {
            lastSpeedTime = 0L
        }
        showToday()
        showFuel()
        if (now - lastSave > 10_000) {
            saveToday()
            fuel.save()
            lastSave = now
        }
        // Work day: from the first time the car runs today to the last.
        if ((r.rpm ?: 0) > 300) {
            val wall = System.currentTimeMillis()
            if (shiftStart == 0L) shiftStart = wall
            shiftEnd = wall
        }
        checkWarnings(r)
        shiftBeep(r)
        engine.update(r.rpm, r.loadPct, r.throttlePct)
        if (now - lastStatsSend > 10 * 60_000) sendStats(force = false)
    }

    /**
     * Once the dongle is connected, Smart Lock treats the phone as being with a trusted device,
     * so the lock screen can be dismissed without the code. Huawei blanks mirrored video while
     * locked, so this is what makes the dash actually show on the radio.
     */
    private var unlockTries = 0
    private val unlockTick = object : Runnable {
        override fun run() {
            if (Build.VERSION.SDK_INT < 26) return
            val km = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
            if (!km.isKeyguardLocked) return            // unlocked – done
            if (!km.isDeviceLocked) {
                // Smart Lock trusts the dongle: the lock screen can go without the code.
                try { km.requestDismissKeyguard(this@MainActivity, null) } catch (_: Exception) {}
            } else if (unlockTries == 6) {
                statusText.text = "Phone still locked – Smart Lock isn't trusting the dongle yet"
            }
            if (++unlockTries < 20) statusText.postDelayed(this, 3000)  // keep trying for a minute
        }
    }

    /**
     * Once the dongle is connected, Smart Lock treats the phone as being with a trusted device,
     * so the lock screen can be dismissed without the code. Huawei blanks mirrored video while
     * locked, so this is what makes the dash actually show on the radio. Smart Lock can take a
     * little while to notice the dongle, so keep trying for about a minute.
     */
    /** If Smart Lock already trusts the phone, swipe the lock screen away now (the dash is showing). */
    private fun dismissLockIfTrusted() {
        if (Build.VERSION.SDK_INT < 26) return
        val km = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        if (km.isKeyguardLocked && !km.isDeviceLocked) {
            try {
                km.requestDismissKeyguard(this, object : android.app.KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() { statusText.text = "Unlocked by Smart Lock" }
                    override fun onDismissError() { statusText.text = "Unlock refused by the phone" }
                })
            } catch (_: Exception) {}
        }
    }

    private fun unlockIfTrusted() {
        statusText.removeCallbacks(unlockTick)
        unlockTries = 0
        statusText.postDelayed(unlockTick, 1500)
    }

    // ---------- Companion ----------


    // ---------- Maps button ----------

    private fun openMaps() {
        val i = packageManager.getLaunchIntentForPackage("com.google.android.apps.maps")
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q="))
        holdLandscape()
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            releaseLandscape()
            statusText.text = "Couldn't find Google Maps on this phone – is it installed?"
        }
    }

    // ---------- Just Eat button ----------

    private fun openJustEat() {
        if (!JustEat.hasLogin) {
            justEatLogin(openAfter = true)
            return
        }
        val i = JustEat.launchIntent(this)
        if (i == null) {
            statusText.text = "Couldn't find the Just Eat Courier app on this phone – is it installed on this profile?"
            return
        }
        UsbPopupService.armJustEat()
        holdLandscape()
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            statusText.text = if (UsbPopupService.isOn(this)) "Just Eat: signing you in…"
                else "Turn on the auto-tap helper in Setup so Just Eat can sign in for you"
        } catch (_: Exception) {
            JustEat.disarm()
            releaseLandscape()
            statusText.text = "Couldn't open Just Eat"
        }
    }

    private fun justEatLogin(openAfter: Boolean) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(8f), dp(20f), 0)
        }
        val email = android.widget.EditText(this).apply {
            setText(JustEat.email)
            hint = "Email"
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val pass = android.widget.EditText(this).apply {
            setText(JustEat.password)
            hint = "Password"
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(TextView(this).apply { text = "Just Eat Courier email" })
        box.addView(email)
        box.addView(TextView(this).apply { text = "Password (kept encrypted on this phone only)" })
        box.addView(pass)
        AlertDialog.Builder(this)
            .setTitle("Just Eat login")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val e = email.text.toString().trim()
                val p = pass.text.toString()
                if (e.isEmpty() || p.isEmpty()) return@setPositiveButton
                JustEat.save(prefs, e, p)
                statusText.text = "Just Eat login saved"
                if (openAfter) openJustEat()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- Scan an address off the iPhone ----------

    private fun scanPressed() {
        if (scanner?.isRunning == true) {
            scanner?.stop()
            scanEnded()
            scanBeep(false)
            return
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            return
        }
        startScan()
    }

    private fun startScan() {
        val s = scanner ?: AddressScanner(this, object : AddressScanner.Listener {
            override fun onAddress(query: String, spoken: String, postcodeOnly: Boolean) {
                scanEnded()
                beeper?.let { b -> try { b.stop(); b.reloadStaticData(); b.play() } catch (_: Exception) {} }
                buzz(0, 150, 100, 150)   // double buzz = got it
                statusText.text = "Address: $query"
                // Beeps only, no talking: the double beep above = got it.
                navigateTo(query)
            }
            override fun onLooking(seesText: Boolean) {
                // Quick pip when it can see writing, slower low tick when it can't: aim by ear.
                try {
                    if (seesText) scanTicker?.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 80)
                    else scanTicker?.startTone(android.media.ToneGenerator.TONE_CDMA_PIP, 60)
                    // Feel it too: firmer tap when it can see writing, faint one when it can't.
                    if (seesText) buzz(0, 60) else buzz(0, 20)
                } catch (_: Exception) {}
            }
            override fun onGaveUp(why: String) {
                scanEnded()
                statusText.text = "Scan: $why"
                scanBeep(false)
            }
        }).also { scanner = it }
        // Keep the screen (and camera) on even when he unplugs the phone to point it.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The dash cam lets go of the camera while scanning, and picks up again after.
        val camBusy = DashCam.recording
        DashCam.pause(this)
        if (camBusy) uiHandler.postDelayed({ s.start() }, 1_500) else s.start()
        scanButton.text = "Stop"
        statusText.text = "Scanning – point the camera at the address"
        scanBeep(true)
    }

    /** Short high beep = scanning started, long low one = stopped / gave up. */
    private fun scanBeep(start: Boolean) {
        try {
            if (start) scanTicker?.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 200)
            else scanTicker?.startTone(android.media.ToneGenerator.TONE_CDMA_LOW_L, 700)
        } catch (_: Exception) {}
        if (start) buzz(0, 100) else buzz(0, 600)
    }

    /** Vibrate: off/on times in ms, like 0, 150, 100, 150 = two buzzes. */
    private fun buzz(vararg pattern: Long) {
        try {
            val v = getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
            if (!v.hasVibrator()) return
            v.vibrate(android.os.VibrationEffect.createWaveform(pattern, -1))
        } catch (_: Exception) {}
    }

    private fun scanEnded() {
        scanButton.text = "Scan"
        DashCam.resume(this)
        if (!isCharging()) {
            // Still unplugged: back to the usual battery saving once he's had time to plug in.
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            uiHandler.postDelayed({
                if (!isCharging() && !AddressScanner.active) UsbPopupService.lockScreen()
            }, 30_000)
        }
    }

    private fun say(line: String) {
        if (ttsReady) tts?.speak(line, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "scan")
    }

    /** Straight into Google Maps turn-by-turn for [query]; it shows on the radio once he plugs back in. */
    private fun navigateTo(query: String) {
        val nav = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(query) + "&mode=d"))
            .setPackage("com.google.android.apps.maps")
        val search = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(query)))
        holdLandscape()
        for (i in listOf(nav, search)) {
            try { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (_: Exception) {}
        }
        releaseLandscape()
        statusText.text = "Couldn't open Google Maps for $query"
    }

    // An invisible 1-pixel overlay that asks for landscape keeps the whole phone sideways,
    // so other apps opened from the dash (like Google Maps) stay in landscape too.
    private var landscapeHold: View? = null

    private fun holdLandscape() {
        if (landscapeHold != null || !Settings.canDrawOverlays(this)) return
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(1, 1, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            android.graphics.PixelFormat.TRANSLUCENT).apply {
            screenOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        val v = View(applicationContext)
        try {
            (applicationContext.getSystemService(WINDOW_SERVICE) as WindowManager).addView(v, lp)
            landscapeHold = v
        } catch (_: Exception) { }
    }

    private fun releaseLandscape() {
        val v = landscapeHold ?: return
        landscapeHold = null
        try { (applicationContext.getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Exception) { }
    }

    /** Days until Christmas, next to the clock. Only shown in the last 60 days before it. */
    private fun showXmas() {
        val today = java.time.LocalDate.now()
        var xmas = java.time.LocalDate.of(today.year, 12, 25)
        if (today.isAfter(xmas)) xmas = xmas.plusYears(1)
        val days = java.time.temporal.ChronoUnit.DAYS.between(today, xmas)
        xmasText.text = when {
            days == 0L -> "\uD83C\uDF84 Merry Christmas!"
            days == 1L -> "\uD83C\uDF84 1 day"
            else -> "\uD83C\uDF84 $days days"
        }
        xmasText.visibility = if (days <= 60) View.VISIBLE else View.GONE
    }

    /**
     * If the car's on (charging) but the dongle hasn't said a word for 30 s, the connection is
     * stuck – throw it away and start again from scratch, exactly like choosing it in Settings.
     */
    private fun obdWatchdog() {
        val o = obd ?: return
        if (!Power.charging(this)) return
        if (adapter()?.isEnabled != true) return
        val now = SystemClock.elapsedRealtime()
        val last = maxOf(o.lastReplyAt, o.startedAt)
        if (now - last > 30_000) {
            statusText.text = "Dongle stuck – starting a fresh connection…"
            startObd()
        }
    }

    /** Miles the GPS saw while the dongle wasn't giving a speed, so the day's total isn't short. */
    private fun addGpsGap() {
        val km = Places.takeGapKm()
        if (km <= 0.0 || !::fuel.isInitialized) return
        checkNewDay()
        todayKm += km
        todayLitres += fuel.gapMiles(km * KM_TO_MI)
        showToday()
        showFuel()
        saveToday()
    }

    private fun isCharging(): Boolean {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return true
        return i.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0
    }

    // ---------- Stopwatch ----------

    private fun timerMs(): Long =
        timerBanked + if (timerRunning) SystemClock.elapsedRealtime() - timerStart else 0L

    private fun showTimer() {
        val secs = timerMs() / 1000
        timerText.text = if (secs >= 3600)
            String.format(Locale.UK, "%d:%02d:%02d", secs / 3600, (secs / 60) % 60, secs % 60)
        else
            String.format(Locale.UK, "%d:%02d", secs / 60, secs % 60)
        timerText.setTextColor(if (timerRunning) Look.GREEN else Color.WHITE)
        timerLabel.text = when {
            timerRunning -> "TIMER  ●"
            timerBanked > 0 -> "TIMER (paused)"
            else -> "TIMER"
        }
    }

    private fun saveTimer() {
        prefs.edit().putLong("timerStart", timerStart).putLong("timerBanked", timerBanked).apply()
    }

    /** Tap: start, or stop (keeping the time). */
    private fun toggleTimer() {
        if (timerRunning) {
            timerBanked += SystemClock.elapsedRealtime() - timerStart
            timerStart = 0L
        } else {
            timerStart = SystemClock.elapsedRealtime()
            timerText.removeCallbacks(timerTick)
            timerText.post(timerTick)
        }
        saveTimer()
        showTimer()
    }

    /** Hold: back to 0:00. */
    private fun resetTimer() {
        timerStart = 0L
        timerBanked = 0L
        saveTimer()
        showTimer()
        statusText.text = "Timer reset"
    }

    // ---------- Spoken warnings ----------

    /** Says a warning out loud, but not the same one again within [gapMs]. */
    private fun warn(key: String, line: String, gapMs: Long) {
        val now = SystemClock.elapsedRealtime()
        val last = lastSaid[key]
        if (last != null && now - last < gapMs) return
        lastSaid[key] = now
        statusText.text = line
        if (ttsReady) tts?.speak(line, android.speech.tts.TextToSpeech.QUEUE_ADD, null, key)
    }

    private fun checkWarnings(r: ObdConnection.Reading) {
        val running = (r.rpm ?: 0) > 500
        val c = r.coolantC
        if (c != null && c >= 105) warn("hot", "Warning, engine getting hot, $c degrees", 5 * 60_000)
        val v = r.volts
        if (running && v != null && v < 12.8f) warn("charge", "Battery not charging. Check the alternator", 10 * 60_000)
        val miles = fuel.milesLeft
        if (miles != null && miles < 25) warn("fuel", "Fuel low, about ${miles.toInt()} miles left", 15 * 60_000)
        val since = fuel.milesSinceLight
        if (since != null && since >= FUEL_LIGHT_WARN_MILES)
            warn("sinceLight", "You've done ${since.toInt()} miles since the fuel light came on. Get fuel now", 5 * 60_000)
    }

    override fun onAutoCodes(codes: List<String>) {
        val known = prefs.getStringSet("knownCodes", emptySet()) ?: emptySet()
        val fresh = codes.filter { it !in known }
        CarState.faultCodes = codes
        prefs.edit().putStringSet("knownCodes", codes.toSet()).apply()
        if (fresh.isNotEmpty()) {
            val spoken = fresh.joinToString(". ") { FaultCodes.spoken(it) }
            warn("codes", "New fault code: $spoken. Tap Faults for details", 0)
        }
    }

    // ---------- Shift beep ----------

    private fun shiftBeep(r: ObdConnection.Reading) {
        val rpm = r.rpm ?: return
        val at = prefs.getInt("shiftRpm", 3000)
        val now = SystemClock.elapsedRealtime()
        if (at > 0 && lastRpm < at && rpm >= at && (r.speedKmh ?: 0) > 5 && now - lastBeep > 3000) {
            lastBeep = now
            playShiftBeep()
        }
        lastRpm = rpm
    }

    private fun playShiftBeep() {
        try {
            beeper?.let { it.stop(); it.reloadStaticData(); it.play() }
        } catch (e: Exception) { }
    }

    private fun chooseShiftRpm() {
        val options = intArrayOf(0, 2500, 2750, 3000, 3250, 3500, 4000)
        val names = options.map { if (it == 0) "Off" else "$it rpm" }.toTypedArray()
        val current = options.indexOf(prefs.getInt("shiftRpm", 3000)).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Beep to change up at")
            .setSingleChoiceItems(names, current) { d, i ->
                prefs.edit().putInt("shiftRpm", options[i]).apply()
                if (options[i] > 0) playShiftBeep()
                d.dismiss()
            }
            .show()
    }

    // ---------- Fuel ----------

    private fun showFuel() {
        val l = fuel.litres
        val m = fuel.milesLeft
        fuelTank.litres = l?.toFloat()
        fuelTank.miles = m?.toInt()
        val since = fuel.milesSinceLight
        fuelTank.low = (m != null && m < 25) || (since != null && since >= FUEL_LIGHT_WARN_MILES)
        fuelTank.sinceLight = fuel.milesSinceLight?.toFloat()
        fuelTank.fraction = l?.let { (it / FuelTracker.TANK_LITRES).toFloat() }
        CarState.litres = l
        CarState.milesLeft = m
        CarState.milesSinceLight = since
        if (since != null) fuelLightCame()
        CarState.mpg = fuel.mpg
        CarState.pricePence = fuel.lastPricePence
    }

    private fun fuelMenu() {
        val now = fuel.litres?.let { String.format(Locale.UK, "%.1f L in the tank", it) } ?: "Tank level not set"
        AlertDialog.Builder(this)
            .setTitle(String.format(Locale.UK, "Fuel — %s, averaging %.0f mpg", now, fuel.mpg))
            .setItems(arrayOf("I've added fuel", "Fuel light just came on",
                "Fuel light's on (phone missed some driving – reset only)", "Set fuel level (litres)", "Close")) { _, which ->
                when (which) {
                    0 -> addFuelDialog()
                    1 -> { fuel.fuelLightOn(); showFuel() }
                    2 -> { fuel.fuelLightOn(learn = false); showFuel(); statusText.text = "Fuel reset to the light (about 5 L left)" }
                    3 -> setFuelLevelDialog()
                }
            }
            .show()
    }

    /** Type in how many litres are in the tank right now. */
    private fun setFuelLevelDialog() {
        val box = android.widget.EditText(this).apply {
            hint = "Litres (tank holds 35)"
            fuel.litres?.let { setText(String.format(Locale.UK, "%.1f", it)) }
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val wrap = LinearLayout(this).apply {
            setPadding(dp(20f), dp(8f), dp(20f), 0)
            addView(box, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle("Fuel in the tank now (litres)")
            .setView(wrap)
            .setPositiveButton("Set") { _, _ ->
                val l = box.text.toString().toDoubleOrNull()
                if (l != null && l >= 0 && l <= FuelTracker.TANK_LITRES) {
                    fuel.setLitres(l)
                    lastSaid.remove("fuel")
                    showFuel()
                    statusText.text = String.format(Locale.UK, "Fuel set to %.1f litres", l)
                } else {
                    statusText.text = "Type a number from 0 to 35"
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addFuelDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(8f), dp(20f), 0)
        }
        val pounds = android.widget.EditText(this).apply {
            hint = "Amount (£)"
            setText("10")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val price = android.widget.EditText(this).apply {
            hint = "Price (pence per litre)"
            setText(String.format(Locale.UK, "%.1f", fuel.lastPricePence))
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        box.addView(TextView(this).apply { text = "Amount (£)" })
        box.addView(pounds)
        box.addView(TextView(this).apply { text = "Price (pence per litre)" })
        box.addView(price)
        AlertDialog.Builder(this)
            .setTitle("Add fuel")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
                val p = pounds.text.toString().toDoubleOrNull()
                val ppl = price.text.toString().toFloatOrNull()
                if (p != null && p > 0 && ppl != null && ppl > 50) {
                    fuel.addFuel(p, ppl)
                    checkNewDay()
                    todayFuelBought += p
                    saveToday()
                    sendStats(force = true)
                    fuelTank.splash()
                    lastSaid.remove("fuel")
                    lastSaid.remove("sinceLight")
                    showFuel()
                } else {
                    statusText.text = "Couldn't read those numbers"
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onCodes(codes: List<String>) {
        CarState.faultCodes = codes
        val b = AlertDialog.Builder(this).setTitle("Fault codes")
        if (codes.isEmpty()) {
            b.setMessage("No fault codes stored. 👍")
        } else {
            b.setMessage(codes.joinToString("\n\n") { "•  " + FaultCodes.describe(it) } +
                "\n\nStandard codes mean the same on any car. Ask Rusty for more detail.")
            b.setNeutralButton("Clear codes") { _, _ -> confirmClear() }
        }
        b.setPositiveButton("OK", null).show()
    }

    override fun onCleared(ok: Boolean) {
        if (ok) CarState.faultCodes = emptyList()
        AlertDialog.Builder(this)
            .setTitle(if (ok) "Codes cleared" else "Couldn't clear")
            .setMessage(
                if (ok) "Fault codes and the engine light have been reset. If the fault is still there, it'll come back."
                else "The car didn't accept it. Try with the ignition on but the engine off."
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("Clear fault codes?")
            .setMessage("Do this with the ignition on and the engine OFF. It also resets the engine light and some learned values.")
            .setPositiveButton("Clear") { _, _ -> obd?.requestClear() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- Setup ----------

    /**
     * The car phone has no Play Store, so this opens Claude if it's there, otherwise opens the
     * Claude by Anthropic download page in the browser. Download the newest APK there, tap it,
     * and allow installs from the browser when Android asks.
     */
    private fun getClaudeApp() {
        packageManager.getLaunchIntentForPackage(CLAUDE_PKG)?.let {
            startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return
        }
        statusText.text = "Opening the Claude download page – tap Download APK, then tap the file to install"
        try {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(CLAUDE_DOWNLOAD))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            statusText.text = "No browser found to open the Claude download page"
        }
    }

    private fun callClaudeButton(): Button = Button(this).apply {
        text = "📞 CLAUDE"
        textSize = 22f
        isAllCaps = false
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        val bevel = BevelDrawable(resources.displayMetrics.density, Look.AMBER)
        background = bevel
        stateListAnimator = null
        minWidth = 0; minimumWidth = 0
        setPadding(dp(4f), 0, dp(4f), 0)
        if (Build.VERSION.SDK_INT >= 26) setAutoSizeTextTypeUniformWithConfiguration(12, 30, 1, TypedValue.COMPLEX_UNIT_SP)
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> bevel.pressed = true
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> bevel.pressed = false
            }
            false
        }
        setOnClickListener { callClaude() }
    }

    // ---------- Ring Laura on WhatsApp ----------
    // Big green button: starts a WhatsApp voice call to Laura straight away, using the
    // "Voice call" entry WhatsApp adds to the phone's contacts. Long-press to pick a different
    // contact (or if Laura's saved under another name, e.g. "Laura ❤️").

    private fun callLauraButton(): Button = Button(this).apply {
        // Just a big pink bow filling the tile (no words), drawn so it's pink on any phone.
        text = ""
        contentDescription = "Ring " + prefs.getString(KEY_LAURA_LABEL, "LAURA")
        textSize = 22f
        isAllCaps = false
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        val bevel = BevelDrawable(resources.displayMetrics.density, WA_GREEN)
        bevel.icon = PinkBowDrawable()
        background = bevel
        stateListAnimator = null
        minWidth = 0; minimumWidth = 0
        setPadding(dp(4f), 0, dp(4f), 0)
        if (Build.VERSION.SDK_INT >= 26) setAutoSizeTextTypeUniformWithConfiguration(12, 30, 1, TypedValue.COMPLEX_UNIT_SP)
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> bevel.pressed = true
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> bevel.pressed = false
            }
            false
        }
        setOnClickListener { callLaura() }
        setOnLongClickListener { pickLauraContact(callAfter = false); true }
        lauraBtn = this
    }

    private var lauraBtn: Button? = null

    private fun hasContacts() =
        checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** Every WhatsApp "Voice call" contact entry on the phone: (data row id, name). */
    private fun whatsAppCallContacts(): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>()
        try {
            contentResolver.query(
                android.provider.ContactsContract.Data.CONTENT_URI,
                arrayOf(android.provider.ContactsContract.Data._ID, android.provider.ContactsContract.Data.DISPLAY_NAME),
                android.provider.ContactsContract.Data.MIMETYPE + "=? OR " + android.provider.ContactsContract.Data.MIMETYPE + "=?",
                arrayOf(WA_CALL_MIME, WA_BIZ_CALL_MIME),
                android.provider.ContactsContract.Data.DISPLAY_NAME + " ASC"
            )?.use { c ->
                while (c.moveToNext()) out.add(c.getLong(0) to (c.getString(1) ?: "?"))
            }
        } catch (_: Exception) {}
        return out
    }

    /** Finds Laura's WhatsApp call entry: the one picked before, else a contact called Laura. */
    private fun findLaura(): Long? {
        val all = whatsAppCallContacts()
        val saved = prefs.getLong(KEY_LAURA_ID, -1L)
        all.firstOrNull { it.first == saved }?.let { return it.first }
        val name = prefs.getString(KEY_LAURA_NAME, "Laura") ?: "Laura"
        val hit = all.firstOrNull { it.second.equals(name, true) }
            ?: all.firstOrNull { it.second.startsWith(name, true) }
            ?: all.firstOrNull { it.second.contains(name, true) }
        hit?.let { prefs.edit().putLong(KEY_LAURA_ID, it.first).apply() }
        return hit?.first
    }

    /** Laura's phone number from the phone's normal contacts (name starts with "Laura", emoji fine). */
    private fun findLauraNumber(): String? {
        val name = (prefs.getString(KEY_LAURA_NAME, "Laura") ?: "Laura").trim()
        val first = name.split(" ").first()
        try {
            contentResolver.query(
                android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER),
                null, null, null
            )?.use { c ->
                val rows = ArrayList<Pair<String, String>>()
                while (c.moveToNext()) rows.add((c.getString(0) ?: "") to (c.getString(1) ?: ""))
                val hit = rows.firstOrNull { it.first.equals(name, true) }
                    ?: rows.firstOrNull { it.first.startsWith(first, true) }
                    ?: rows.firstOrNull { it.first.contains(first, true) }
                return hit?.second?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {}
        return null
    }

    /** UK number in WhatsApp's form: 07… → 447…, drops +, spaces and 00. */
    private fun waNumber(raw: String): String {
        var d = raw.filter { it.isDigit() }
        if (d.startsWith("00")) d = d.drop(2)
        if (d.startsWith("0")) d = "44" + d.drop(1)
        if (d.length == 10 && d.startsWith("7")) d = "44$d"
        return d
    }

    private fun callLaura() {
        if (!hasContacts()) {
            statusText.text = "Allow contacts so the dash can find Laura on WhatsApp"
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), REQ_CONTACTS)
            return
        }
        val who = (prefs.getString(KEY_LAURA_NAME, "Laura") ?: "Laura")
        if (::rusty.isInitialized) rusty.stopForCall()   // let go of the mic for the call
        // Best way: WhatsApp's own "Voice call" contact entry rings straight away.
        findLaura()?.let { id ->
            for (pkg in listOf("com.whatsapp", "com.whatsapp.w4b")) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW)
                        .setDataAndType(Uri.parse("content://com.android.contacts/data/$id"),
                            if (pkg == "com.whatsapp") WA_CALL_MIME else WA_BIZ_CALL_MIME)
                        .setPackage(pkg)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    statusText.text = "Ringing $who on WhatsApp…"
                    return
                } catch (_: Exception) {}
            }
        }
        // Otherwise (this phone's WhatsApp doesn't add those entries): open her chat by number and
        // let the auto-tap helper press WhatsApp's phone icon.
        val raw = findLauraNumber() ?: prefs.getString(KEY_LAURA_NUMBER, null)
        if (raw.isNullOrBlank()) { typeLauraNumber(callAfter = true); return }
        val num = waNumber(raw)
        UsbPopupService.ringOnWhatsApp()
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=$num"))
                .setPackage("com.whatsapp")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            statusText.text = if (UsbPopupService.isOn(this)) "Ringing $who on WhatsApp…"
                else "Opened $who's chat – tap the phone icon (turn on Auto-tap helper in Setup to make it ring by itself)"
        } catch (_: Exception) {
            statusText.text = "WhatsApp wouldn't open – is WhatsApp installed on this profile?"
        }
    }

    /** Type Laura's number by hand, for when she isn't in this profile's contacts. */
    private fun typeLauraNumber(callAfter: Boolean) {
        val box = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            hint = "07…"
            setText(prefs.getString(KEY_LAURA_NUMBER, "") ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle("Laura's mobile number")
            .setMessage("Couldn't find her in this phone's contacts, so type her number once and it's remembered.")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val n = box.text.toString().trim()
                prefs.edit().putString(KEY_LAURA_NUMBER, n).apply()
                if (callAfter && n.isNotEmpty()) callLaura()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Pick who the green call button rings (from contacts that have WhatsApp). */
    private fun pickLauraContact(callAfter: Boolean) {
        if (!hasContacts()) {
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), REQ_CONTACTS)
            return
        }
        val all = whatsAppCallContacts()
        if (all.isEmpty()) { typeLauraNumber(callAfter); return }
        AlertDialog.Builder(this)
            .setTitle("Who should the call button ring?")
            .setItems(all.map { it.second }.toTypedArray()) { _, i ->
                val (id, name) = all[i]
                prefs.edit().putLong(KEY_LAURA_ID, id).putString(KEY_LAURA_NAME, name)
                    .putString(KEY_LAURA_LABEL, name.split(" ").first().uppercase().take(8)).apply()
                lauraBtn?.contentDescription = "Ring " + prefs.getString(KEY_LAURA_LABEL, "LAURA")
                if (callAfter) callLaura()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- WhatsApp reply by voice ----------
    // Tap REPLY, say it, and it's read back then sent (as text) through WhatsApp's own Reply
    // button on the last chat's notification. A big CANCEL shows for a few seconds first.

    private var replyBtn: Button? = null
    private var replyBox: View? = null
    private val replyTimeout = Runnable { if (pendingReply != null) cancelReply("Reply not sent (nothing tapped)") }
    private var pendingReply: Pair<ReplyTarget, String>? = null   // group to text

    private fun replyButton(): Button = Button(this).apply {
        text = "🎤 REPLY"
        textSize = 22f
        isAllCaps = false
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        val bevel = BevelDrawable(resources.displayMetrics.density, Look.GREEN)
        background = bevel
        stateListAnimator = null
        minWidth = 0; minimumWidth = 0
        setPadding(dp(4f), 0, dp(4f), 0)
        if (Build.VERSION.SDK_INT >= 26) setAutoSizeTextTypeUniformWithConfiguration(12, 30, 1, TypedValue.COMPLEX_UNIT_SP)
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> bevel.pressed = true
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> bevel.pressed = false
            }
            false
        }
        setOnClickListener { replyPressed() }
        replyBtn = this
    }

    private fun replyPressed() {
        if (!::rusty.isInitialized) return
        // Second tap while listening: finished talking, send it now.
        if (rusty.dictating) { rusty.finishDictation(); return }
        // Waiting for SEND/CANCEL on screen: the REPLY button does nothing then.
        if (pendingReply != null) return
        // Always the group chat (never a one-to-one), picked now so it can't change mid-reply.
        val target = VoiceNoteService.replyTarget()
        if (target == null) {
            statusText.text = "No group message to reply to (WhatsApp only allows it while the group's notification is up)"
            rusty.sayLine("No group message to reply to.")
            return
        }
        val chat = target.chat
        replyBtn?.text = "🎤 SEND"
        statusText.text = "Reply to $chat – say it now, tap SEND when done"
        rusty.dictate { text, error ->
            replyBtn?.text = "🎤 REPLY"
            if (text == null) {
                statusText.text = error ?: "Didn't catch that"
                rusty.doneWithReply()
                return@dictate
            }
            pendingReply = target to text
            showReplyConfirm(chat, text)
            // Nothing sends by itself: he has to tap SEND. Rusty reads it back (waiting his
            // turn if he's busy), and if nothing's tapped in 30 seconds it's binned, not sent.
            rusty.sayLine("Reply to $chat: $text. Tap send or cancel.")
            uiHandler.postDelayed(replyTimeout, 30_000)
        }
    }

    private fun showReplyConfirm(chat: String, text: String) {
        if (!::screenFrame.isInitialized) return
        hideReplyConfirm()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(225, 0, 0, 0))
            isClickable = true
            setPadding(dp(20f), dp(12f), dp(20f), dp(12f))
        }
        box.addView(TextView(this).apply {
            this.text = "Reply to $chat:"
            setTextColor(Color.argb(200, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
        })
        box.addView(TextView(this).apply {
            this.text = "“$text”"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 4
            setPadding(0, dp(8f), 0, dp(16f))
        })
        fun bigButton(label: String, colour: Int, go: () -> Unit) = Button(this).apply {
            this.text = label
            textSize = 30f
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = BevelDrawable(resources.displayMetrics.density, colour)
            stateListAnimator = null
            setOnClickListener { go() }
        }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        buttons.addView(bigButton("✕  CANCEL", Look.RED) { cancelReply() },
            LinearLayout.LayoutParams(dp(280f), dp(110f)).apply { setMargins(dp(10f), 0, dp(10f), 0) })
        buttons.addView(bigButton("✓  SEND", Look.GREEN) { sendPendingReply() },
            LinearLayout.LayoutParams(dp(280f), dp(110f)).apply { setMargins(dp(10f), 0, dp(10f), 0) })
        box.addView(buttons)
        screenFrame.addView(box, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
        replyBox = box
    }

    private fun hideReplyConfirm() {
        replyBox?.let { screenFrame.removeView(it) }
        replyBox = null
    }

    private fun cancelReply(why: String = "Reply cancelled") {
        uiHandler.removeCallbacks(replyTimeout)
        pendingReply = null
        hideReplyConfirm()
        statusText.text = why
        if (::rusty.isInitialized) rusty.doneWithReply()
    }

    private fun sendPendingReply() {
        uiHandler.removeCallbacks(replyTimeout)
        val (target, text) = pendingReply ?: return
        val chat = target.chat
        pendingReply = null
        hideReplyConfirm()
        val ok = VoiceNoteService.sendReply(this, target, text)
        statusText.text = if (ok) "Sent to $chat" else "Couldn't send – the WhatsApp notification had gone"
        if (::rusty.isInitialized) rusty.sayLine(if (ok) "Sent." else "Couldn't send that, the notification had gone.") { rusty.doneWithReply() }
    }

    /**
     * Rings Claude: asks the Claude app to start listening straight away (its voice/assistant
     * entry), and if it won't take that, just opens the app.
     */
    private fun callClaude() {
        if (::rusty.isInitialized) rusty.stopForCall()
        val tries = listOf(
            Intent(Intent.ACTION_VOICE_COMMAND),
            Intent(Intent.ACTION_ASSIST),
            Intent("android.intent.action.VOICE_ASSIST"),
        )
        for (i in tries) {
            try {
                startActivity(i.setPackage(CLAUDE_PKG).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: Exception) {}
        }
        getClaudeApp()
    }

    private fun setupMenu() {
        val auto = prefs.getBoolean(VoiceNoteService.KEY_AUTOSTART, true) && autoStartReady()
        AlertDialog.Builder(this)
            .setTitle("Setup")
            .setItems(arrayOf(
                "Choose OBD dongle",
                if (auto) "Auto-start with radio: ON (tap to turn off)" else "Auto-start with radio: OFF (tap to turn on)",
                "Voice notes",
                "Shift beep: " + prefs.getInt("shiftRpm", 3000).let { if (it == 0) "off" else "$it rpm" },
                "Auto-tap helper (USB pop-up, hotspot, Laura call): " + if (UsbPopupService.isOn(this)) "ON" else "OFF (tap to set up)",
                "Check for app update",
                "Radio presets (now: " + (radio.station?.name ?: "none") + ")",
                "Send miles to stats page: " + if (StatsUpload.hasToken(prefs)) "ON" else "OFF (tap to add key)",
                "Dongle log (for fixing problems)",
                "Stop other music apps on this phone: " + if (prefs.getBoolean(VoiceNoteService.KEY_BLOCK_MUSIC, true)) "ON" else "OFF",
                if (packageManager.getLaunchIntentForPackage(CLAUDE_PKG) != null) "Open Claude app" else "Get Claude app (download)",
                "Dim phone screen everywhere while charging: " +
                    if (!Power.canDimAll(this)) "OFF (tap to allow)" else if (Power.dimAllOn(this)) "ON" else "OFF",
                "Speed cameras & Rusty road comments: " + (if (roadAlertsOn()) "ON" else "OFF") +
                    (if (!Places.hasPermission(this)) " (location not allowed)" else ""),
                "Cheapest fuel (Fuel Finder): " + if (FuelPrices.hasKey(prefs)) FuelPrices.status else "tap to set up",
                "Fault codes (engine light)",
                "Dash cam: " + if (!DashCam.isOn(this)) "OFF (tap to turn on)" else "ON – " + DashCam.status,
                "3D printer: " + if (Printer.isSetUp(prefs)) Printer.address(prefs) else "tap to set up",
            )) { _, i ->
                when (i) {
                    0 -> pickDevice()
                    1 -> toggleAutoStart(!auto)
                    2 -> voiceSettings()
                    3 -> chooseShiftRpm()
                    4 -> usbPopupSettings()
                    5 -> checkForUpdate(quiet = false)
                    6 -> radioPresets()
                    7 -> statsSettings()
                    9 -> {
                        val on = !prefs.getBoolean(VoiceNoteService.KEY_BLOCK_MUSIC, true)
                        prefs.edit().putBoolean(VoiceNoteService.KEY_BLOCK_MUSIC, on).apply()
                        statusText.text = if (on) "Other music apps will be stopped. Last stopped: ${VoiceNoteService.lastBlockedMusic}"
                            else "Other music apps can play again"
                    }
                    10 -> getClaudeApp()
                    12 -> {
                        if (!Places.hasPermission(this)) {
                            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
                        } else {
                            val on = !roadAlertsOn()
                            prefs.edit().putBoolean(KEY_ROAD_ALERTS, on).apply()
                            statusText.text = if (on) "Rusty will warn about cameras and comment on the road" else "Camera warnings and road comments off (limit sign still shows)"
                        }
                    }
                    13 -> fuelFinderSettings()
                    14 -> { if (connected) obd?.requestCodes() else statusText.text = "Not connected to the car yet" }
                    15 -> dashCamSettings()
                    16 -> printerMenu()
                    11 -> if (!Power.canDimAll(this)) {
                        prefs.edit().putBoolean(Power.KEY_DIM_ALL, true).apply()
                        statusText.text = "Turn on \"Allow modifying system settings\" for C1 Dash, then come back"
                        Power.askDimAllPermission(this)
                    } else {
                        val on = !Power.dimAllOn(this)
                        prefs.edit().putBoolean(Power.KEY_DIM_ALL, on).apply()
                        Power.applyDimAll(this)
                        statusText.text = if (on) "Phone screen will be at lowest brightness while charging"
                            else "Phone brightness put back to normal"
                    }
                    else -> AlertDialog.Builder(this)
                        .setTitle("Dongle log")
                        .setMessage(ObdConnection.log())
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------- 3D printer at home ----------

    private fun checkPrinter() {
        if (!::printerText.isInitialized || !Printer.isSetUp(prefs)) return
        Printer.check(prefs) { s -> showPrinter(s) }
    }

    private fun showPrinter(s: Printer.Status?) {
        if (s == null) {
            // Can't reach it: keep showing the last print, greyed, rather than flickering.
            if (printerText.visibility == View.VISIBLE) {
                printerText.setTextColor(Color.GRAY)
                printerText.compoundDrawables[0]?.setTint(Color.GRAY)
            }
            return
        }
        val pct = Math.round(s.progress * 100)
        when (s.state) {
            "printing" -> {
                printerText.text = if (s.warmingUp) "Warming up"
                    else "$pct%" + (s.secondsLeft?.let { " · " + Printer.timeText(it) } ?: "")
                printerText.setTextColor(Color.WHITE)
            }
            "paused" -> { printerText.text = "$pct% paused"; printerText.setTextColor(Look.AMBER) }
            "complete" -> { printerText.text = "Done \u2713"; printerText.setTextColor(Color.rgb(90, 220, 90)) }
            "error" -> { printerText.text = "Failed"; printerText.setTextColor(GaugeView.RED) }
            else -> printerText.text = ""
        }
        // Buzz once when a print finishes or fails (no talking); "Done"/"Failed" then shows for an hour.
        if ((printerWas == "printing" || printerWas == "paused") && (s.state == "complete" || s.state == "error")) {
            printerEndedAt = android.os.SystemClock.elapsedRealtime()
            if (s.state == "complete") { buzz(0, 200, 120, 200, 120, 200); statusText.text = "3D print finished" }
            else { buzz(0, 700); statusText.text = "3D print failed – check the printer" }
        }
        val recentEnd = printerEndedAt != 0L && android.os.SystemClock.elapsedRealtime() - printerEndedAt < 3_600_000L
        val show = s.state == "printing" || s.state == "paused" ||
            ((s.state == "complete" || s.state == "error") && recentEnd)
        printerText.visibility = if (show) View.VISIBLE else View.GONE
        printerText.compoundDrawables[0]?.setTint(printerText.currentTextColor)
        printerWas = s.state
    }

    private fun printerMenu() {
        val s = Printer.last
        val info = when {
            !Printer.isSetUp(prefs) -> "Not set up yet"
            Printer.lastError.isNotEmpty() -> Printer.lastError
            s == null -> "Checking…"
            else -> "${s.state.replaceFirstChar { it.uppercase() }} – ${Math.round(s.progress * 100)}%" +
                (s.secondsLeft?.let { ", " + Printer.timeText(it) + " left" } ?: "") +
                (if (s.file.isNotBlank()) "\n${s.file}" else "")
        }
        AlertDialog.Builder(this)
            .setTitle("3D printer")
            .setMessage(info)
            .setPositiveButton("Set address") { _, _ -> printerAddress() }
            .setNeutralButton("Check now") { _, _ -> statusText.text = "Checking the printer…"; Printer.check(prefs) { st ->
                showPrinter(st); statusText.text = if (st != null) "Printer: ${st.state}" else Printer.lastError } }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun printerAddress() {
        val box = EditText(this).apply {
            setText(Printer.address(prefs))
            hint = "100.x.x.x (the Pi's Tailscale IP)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle("Printer address")
            .setMessage("Type the Pi's Tailscale address. Leave it empty to turn the printer off on the dash.")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                prefs.edit().putString(Printer.KEY_ADDR, box.text.toString().trim()).apply()
                if (Printer.isSetUp(prefs)) { statusText.text = "Checking the printer…"; Printer.check(prefs) { st ->
                    showPrinter(st); statusText.text = if (st != null) "Printer found – ${st.state}" else Printer.lastError } }
                else { printerText.visibility = View.GONE; statusText.text = "Printer off" }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun usbPopupSettings() {
        AlertDialog.Builder(this)
            .setTitle("Auto-tap helper")
            .setMessage("On the next screen, find \"C1 Dash USB pop-up\" (it may be under Downloaded apps or Installed services) and switch it on. " +
                "After that, the \"Transfer files / Charge only\" pop-up is cancelled for you when you plug into the car, " +
                "and the Wi-Fi button joins your iPhone hotspot without you tapping anything.")
            .setPositiveButton("Open settings") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun autoStartReady(): Boolean =
        Settings.canDrawOverlays(this) && VoiceNoteService.hasAccess(this)

    private fun toggleAutoStart(turnOn: Boolean) {
        if (!turnOn) {
            prefs.edit().putBoolean(VoiceNoteService.KEY_AUTOSTART, false).apply()
            statusText.text = "Auto-start is off"
            return
        }
        prefs.edit().putBoolean(VoiceNoteService.KEY_AUTOSTART, true).apply()
        if (!VoiceNoteService.hasAccess(this)) {
            AlertDialog.Builder(this)
                .setTitle("Auto-start – step 1 of 2")
                .setMessage("Turn on notification access for C1 Dash on the next screen. This keeps a small part of the app running so it can notice when you plug into the radio.")
                .setPositiveButton("OK") { _, _ -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                .show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this)
                .setTitle("Auto-start – step 2 of 2")
                .setMessage("Turn on \"Display over other apps\" for C1 Dash on the next screen. Android needs this before an app can open itself.")
                .setPositiveButton("OK") { _, _ ->
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
                .show()
            return
        }
        statusText.text = "Auto-start is on – the dash opens a few seconds after you plug into the radio"
    }

    /**
     * After an update (or when Huawei kills it) Android often doesn't restart the background
     * listener even though access is still on. Switching the service off and on again –
     * the same as toggling notification access by hand – makes Android connect it again.
     */
    private fun reviveListener() {
        if (!VoiceNoteService.hasAccess(this) || VoiceNoteService.running) return
        val cn = android.content.ComponentName(this, VoiceNoteService::class.java)
        try {
            android.service.notification.NotificationListenerService.requestRebind(cn)
        } catch (_: Exception) {}
        statusText.postDelayed({
            if (VoiceNoteService.running) return@postDelayed
            try {
                packageManager.setComponentEnabledSetting(cn,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                packageManager.setComponentEnabledSetting(cn,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
                android.service.notification.NotificationListenerService.requestRebind(cn)
            } catch (_: Exception) {}
        }, 3000)
    }

    // ---------- WhatsApp voice notes ----------

    private fun voiceReady(): Boolean {
        val storage = Build.VERSION.SDK_INT >= 33 ||
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        return storage && VoiceNoteService.hasAccess(this)
    }

    private fun updateVoiceButton() {
        val on = prefs.getBoolean(VoiceNoteService.KEY_ON, true)
        voiceButton.text = if (!voiceReady()) "Voice: setup" else if (on) "Voice: On" else "Voice: Off"
        (voiceButton.background as? BevelDrawable)?.indicator =
            if (!voiceReady()) Look.AMBER else if (on) Look.GREEN else Look.OFF
    }

    private fun voiceSettings() {
        if (Build.VERSION.SDK_INT < 33 &&
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            AlertDialog.Builder(this)
                .setTitle("Voice notes – step 1 of 2")
                .setMessage("Allow access to files so the app can find WhatsApp voice notes.")
                .setPositiveButton("OK") { _, _ ->
                    requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 2)
                }
                .show()
            return
        }
        if (!VoiceNoteService.hasAccess(this)) {
            AlertDialog.Builder(this)
                .setTitle("Voice notes – step 2 of 2")
                .setMessage("On the next screen, turn on notification access for C1 Dash, then come back.")
                .setPositiveButton("OK") { _, _ ->
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
                .show()
            return
        }
        val on = prefs.getBoolean(VoiceNoteService.KEY_ON, true)
        AlertDialog.Builder(this)
            .setTitle("WhatsApp voice notes")
            .setItems(arrayOf(
                if (on) "Turn auto-play OFF" else "Turn auto-play ON",
                "Choose chats to skip",
                "Check it can find voice notes",
            )) { _, i ->
                when (i) {
                    0 -> {
                        prefs.edit().putBoolean(VoiceNoteService.KEY_ON, !on).apply()
                        updateVoiceButton()
                    }
                    1 -> chooseMutedChats()
                    else -> showVoiceCheck()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showVoiceCheck() {
        AlertDialog.Builder(this)
            .setTitle("Voice notes check")
            .setMessage(VoiceNoteService.diagnose(this))
            .setPositiveButton("OK", null)
            .show()
    }

    private fun chooseMutedChats() {

        val chats = (prefs.getStringSet(VoiceNoteService.KEY_CHATS, emptySet()) ?: emptySet()).sorted()
        if (chats.isEmpty()) {
            AlertDialog.Builder(this)
                .setMessage("No chats yet. Once a voice message comes in, its chat will show up here.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val muted = HashSet(VoiceNoteService.mutedChats(this))
        val checked = BooleanArray(chats.size) { chats[it] in muted }
        AlertDialog.Builder(this)
            .setTitle("Don't play voice notes from:")
            .setMultiChoiceItems(chats.toTypedArray(), checked) { _, i, isChecked ->
                if (isChecked) muted.add(chats[i]) else muted.remove(chats[i])
            }
            .setPositiveButton("Save") { _, _ ->
                prefs.edit().putStringSet(VoiceNoteService.KEY_MUTED, muted).apply()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- Updates ----------

    private fun checkForUpdate(quiet: Boolean) {
        if (!quiet) statusText.text = "Checking for updates…"
        updater.check { rel, error -> onUpdateChecked(rel, error, quiet) }
    }

    private fun onUpdateChecked(rel: Updater.Release?, error: String?, quiet: Boolean) {
        if (error != null) {
            if (!quiet) statusText.text = "Update check failed: $error"
            return
        }
        if (rel == null) {
            if (!quiet) statusText.text = "You're on the newest version (build ${updater.installedBuild()})"
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Update available")
            .setMessage("Build ${rel.number} is out (you have build ${updater.installedBuild()}). Install it now?")
            .setPositiveButton("Update") { _, _ -> startUpdate(rel) }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun startUpdate(rel: Updater.Release) {
        if (!packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle("One-time permission")
                .setMessage("Allow C1 Dash to install updates on the next screen, then come back and tap Update again.")
                .setPositiveButton("OK") { _, _ ->
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }
                .show()
            return
        }
        statusText.text = "Downloading update…"
        updater.downloadAndInstall(rel) { err -> statusText.text = "Update failed: $err" }
    }

    private val installReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirm != null) {
                        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(confirm)
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> statusText.text = "Updated"
                else -> statusText.text = "Update failed: " +
                    (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown error")
            }
        }
    }

    // ---------- Daily stats page (send miles to GitHub) ----------

    private fun statsJson(): org.json.JSONObject = org.json.JSONObject()
        .put("date", todayDate)
        .put("miles", Math.round(todayKm * KM_TO_MI * 10) / 10.0)
        .put("driveMins", (driveSec / 60).toInt())
        .put("idleMins", (idleSec / 60).toInt())
        .put("fuelLitres", Math.round(todayLitres * 100) / 100.0)
        .put("fuelCost", Math.round(todayLitres * fuel.lastPricePence) / 100.0)
        .put("fuelBought", Math.round(todayFuelBought * 100) / 100.0)
        .put("fuelPrice", Math.round(fuel.lastPricePence * 10) / 10.0)
        .apply {
            if (shiftStart > 0 && shiftEnd > shiftStart) {
                val hm = SimpleDateFormat("HH:mm", Locale.UK)
                put("workStart", hm.format(Date(shiftStart)))
                put("workEnd", hm.format(Date(shiftEnd)))
                put("workMins", ((shiftEnd - shiftStart) / 60_000).toInt())
            }
        }
        .apply {
            // Fuel left in the tank, for the gauge on the stats page.
            fuel.litres?.let { put("tankLitres", Math.round(it * 10) / 10.0); put("tankSize", FuelTracker.TANK_LITRES) }
            fuel.milesLeft?.let { put("milesLeft", it.toInt()) }
        }
        .put("updated", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.UK).format(Date()))

    /** Sends today's car numbers if there's a key, Wi-Fi, and something new to send. */
    private fun sendStats(force: Boolean) {
        lastStatsSend = SystemClock.elapsedRealtime()
        if (!StatsUpload.hasToken(prefs) || !wifiUp || todayDate.isEmpty()) return
        if (!force && Math.abs(todayKm - lastSentKm) < 0.05) return
        val km = todayKm
        StatsUpload.send(prefs, todayDate, statsJson()) { ok, _ -> if (ok) lastSentKm = km }
    }

    private fun statsSettings() {
        val box = EditText(this).apply {
            hint = "GitHub key (starts github_pat_)"
            setSingleLine()
            setText(prefs.getString(StatsUpload.KEY_TOKEN, ""))
        }
        val last = prefs.getString(StatsUpload.KEY_RESULT, "Not sent yet")
        AlertDialog.Builder(this)
            .setTitle("Send miles to the stats page")
            .setMessage("When the engine goes off (and every 10 minutes while driving), today's miles, drive time and fuel go to your Daily stats page over the hotspot.\n\nLast send: $last")
            .setView(box)
            .setPositiveButton("Save & send now") { _, _ ->
                prefs.edit().putString(StatsUpload.KEY_TOKEN, box.text.toString().trim()).apply()
                if (!wifiUp) { statusText.text = "Key saved. It'll send once on the hotspot"; return@setPositiveButton }
                statusText.text = "Sending today's miles…"
                StatsUpload.send(prefs, todayDate.ifEmpty { dateNow() }, statsJson()) { ok, msg ->
                    statusText.text = if (ok) "Stats page: miles sent" else "Stats page: $msg"
                    if (ok) lastSentKm = todayKm
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- Turbo (engine sound) ----------

    /** While Turbo is on, revs go from the dongle straight to the sound, skipping the screen. */
    private fun turboRevs(): ((Int) -> Unit)? =
        if (engine.isOn) { rpm -> engine.feedRpm(rpm) } else null

    private fun setTurbo(on: Boolean) {
        if (on) engine.start() else engine.stop()
        obd?.fastRevs = turboRevs()
        prefs.edit().putBoolean("turbo", on).apply()
        (turboButton.background as? BevelDrawable)?.indicator = if (on) Look.AMBER else Look.GREEN
        turboButton.invalidate()
    }

    // ---------- Radio ----------

    private fun radioPressed() {
        if (radioHeld) {
            // Paused for a voice note (or waiting to come back after the car started): a press
            // means he wants it off, so don't bring it back.
            releaseHold()
            statusText.text = "Radio off – it won't come back after the voice note"
            showRadio()
            return
        }
        if (radio.playing) {
            radio.stop()
            statusText.text = "Radio off"
            showRadio()
            if (::rusty.isInitialized) rusty.radioChanged(false)
            return
        }
        if (radio.station == null) { radioPresets(); return }
        if (!wifiUp) statusText.text = "Radio needs the hotspot. Trying anyway…"
        radio.play { msg -> radioMessage(msg) }
        showRadio()
        if (::rusty.isInitialized) rusty.radioChanged(true)
    }

    /** Radio news goes on the status line and, if it's a problem, a pop-up so it isn't lost. */
    private fun radioMessage(msg: String) {
        statusText.text = msg
        if (msg.startsWith("Radio:")) Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        showRadio()
    }

    private fun showRadio() {
        if (!::radioButton.isInitialized) return
        (radioButton.background as? BevelDrawable)?.indicator = if (radio.playing || radioHeld) Look.AMBER else Look.GREEN
        // Show what the radio is doing on the button itself, as the status line is shared with the dongle.
        radioButton.text = when {
            radio.sounding -> "Radio ♪"
            radio.playing -> "Tuning…"
            radioHeld -> "Radio ⏸"
            else -> "Radio"
        }
        radioButton.invalidate()
    }

    // ---------- Radio pauses for voice notes ----------
    // When a WhatsApp voice note is about to play, the radio goes off. It stays off through
    // any other notes queued behind it and Rusty's comment, then comes back on the same station.
    // The same "held" state brings the radio back when the car's started again after being
    // switched off with the radio on (after any voice notes that came in while he was away).

    /** True while the radio is off only for now and should come back by itself. */
    private var radioHeld = false
    /** Don't bring it back before this (gives held notes and the hotspot a chance to start). */
    private var holdUntil = 0L
    /** When everything first went quiet, so it doesn't come back in a gap between two notes. */
    private var quietSince = 0L

    private fun holdRadio(minMs: Long) {
        radioHeld = true
        holdUntil = maxOf(holdUntil, System.currentTimeMillis() + minMs)
        quietSince = 0L
        prefs.edit().putBoolean(KEY_RADIO_RESUME, true).apply()
        showRadio()
    }

    private fun releaseHold() {
        radioHeld = false
        quietSince = 0L
        prefs.edit().putBoolean(KEY_RADIO_RESUME, false).apply()
    }

    private val radioGuard = object : Runnable {
        override fun run() {
            try { checkRadioForNotes() } catch (_: Exception) {}
            uiHandler.postDelayed(this, 400)
        }
    }

    private fun checkRadioForNotes() {
        if (VoiceNoteService.noteActive) {
            quietSince = 0L
            if (radio.playing) {
                radio.stop()
                holdRadio(0L)
                statusText.text = "Radio paused for a voice note"
                showRadio()
            }
            return
        }
        if (!radioHeld) return
        // He's put the radio on himself (e.g. picked a preset): nothing left to bring back.
        if (radio.playing) { releaseHold(); return }
        val now = System.currentTimeMillis()
        val rustyBusy = VoiceNoteService.companion?.busy() == true
        val stillGoing = rustyBusy || VoiceNoteService.notesWaiting.get() > 0 || now < holdUntil ||
            !Power.charging(this)
        if (stillGoing) { quietSince = 0L; return }
        // Car just started: give the iPhone hotspot up to a minute to join before tuning in.
        if (!wifiUp && now < holdUntil + 60_000) return
        if (quietSince == 0L) { quietSince = now; return }
        if (now - quietSince < 2_500) return
        releaseHold()
        if (radio.station == null) { showRadio(); return }
        radio.play { msg -> radioMessage(msg) }
        showRadio()
        if (::rusty.isInitialized) rusty.radioChanged(true)
    }

    /** Car switched off: remember whether the radio was on, so it comes back next time. */
    private fun radioCarOff() {
        val wasOn = radio.playing || radioHeld
        if (radio.playing) radio.stop()
        radioHeld = false
        quietSince = 0L
        prefs.edit().putBoolean(KEY_RADIO_RESUME, wasOn).apply()
        if (wasOn) statusText.text = "Charger off – radio stopped (it'll come back on when the car's on)"
        showRadio()
    }

    /** Type a station name, pick from what's found, and it's saved for the Radio button. */
    /** Hold Radio: the preset list. Tap a preset to play it, an empty one to fill it. */
    private fun radioPresets() {
        val list = radio.presets()
        val now = radio.station
        val labels = list.mapIndexed { i, st ->
            when {
                st == null -> "${i + 1}.  (empty – tap to add a station)"
                radio.playing && st.url == now?.url -> "${i + 1}.  ${st.name}   ♪"
                else -> "${i + 1}.  ${st.name}"
            }
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Radio presets")
            .setItems(labels) { _, i ->
                val st = list[i]
                if (st == null) { chooseStation(slot = i); return@setItems }
                radio.choose(st)
                statusText.text = "Radio: ${st.name}"
                radio.play { msg -> radioMessage(msg) }
                showRadio()
            }
            .setPositiveButton("Change a preset") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("Which preset?")
                    .setItems(labels) { _, i -> presetOptions(i) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun presetOptions(slot: Int) {
        val st = radio.presets()[slot]
        if (st == null) { chooseStation(slot); return }
        AlertDialog.Builder(this)
            .setTitle("Preset ${slot + 1}: ${st.name}")
            .setItems(arrayOf("Change station", "Clear this preset")) { _, w ->
                if (w == 0) chooseStation(slot)
                else { radio.setPreset(slot, null); statusText.text = "Preset ${slot + 1} cleared" }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun chooseStation(slot: Int) {
        val current = radio.presets()[slot]
        val box = EditText(this).apply {
            hint = "Station name, e.g. Metro Radio"
            setSingleLine()
            setText(current?.name ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle("Preset ${slot + 1}")
            .setMessage("Now: " + (current?.name ?: "empty") + "\n\nType a station's name and tap Search.")
            .setView(box)
            .setPositiveButton("Search") { _, _ ->
                val q = box.text.toString().trim()
                if (q.isEmpty()) return@setPositiveButton
                statusText.text = "Looking for \"$q\" and checking which stations work…"
                radio.search(q) { list, err ->
                    when {
                        list == null -> statusText.text = "Couldn't search for stations ($err). Check the hotspot."
                        list.isEmpty() -> statusText.text = "No working station found called \"$q\". Try another name."
                        else -> {
                            statusText.text = "Pick a station"
                            AlertDialog.Builder(this)
                                .setTitle("Pick a station")
                                .setItems(list.map { it.name }.toTypedArray()) { _, i ->
                                    radio.setPreset(slot, list[i])
                                    radio.choose(list[i])
                                    statusText.text = "Preset ${slot + 1}: ${list[i].name}"
                                    radio.play { msg -> radioMessage(msg) }
                                    showRadio()
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- Today's mileage ----------

    private fun dateNow(): String = SimpleDateFormat("yyyy-MM-dd", Locale.UK).format(Date())

    private fun checkNewDay() {
        val d = dateNow()
        if (d != todayDate) {
            if (todayDate.isNotEmpty() && todayKm > 0.05) sendStats(force = true)
            todayDate = d
            todayKm = 0.0
            idleSec = 0.0
            driveSec = 0.0
            todayLitres = 0.0
            todayFuelBought = 0.0
            shiftStart = 0L
            shiftEnd = 0L
            saveToday()
        }
    }

    private fun saveToday() {
        prefs.edit().putString("todayDate", todayDate).putFloat("todayKm", todayKm.toFloat())
            .putFloat("idleSec", idleSec.toFloat()).putFloat("driveSec", driveSec.toFloat())
            .putFloat("todayLitres", todayLitres.toFloat())
            .putFloat("todayFuelBought", todayFuelBought.toFloat())
            .putLong("shiftStart", shiftStart).putLong("shiftEnd", shiftEnd).apply()
    }

    private fun showToday() {
        todayText.text = String.format(Locale.UK, "%.1f mi", todayKm * KM_TO_MI)
        val pounds = todayLitres * fuel.lastPricePence / 100
        costText.text = String.format(Locale.UK, "£%.2f", pounds)
        idleText.text = hm(idleSec)
        driveText.text = hm(driveSec)
        CarState.todayMiles = todayKm * KM_TO_MI
        CarState.driveMins = (driveSec / 60).toInt()
        CarState.idleMins = (idleSec / 60).toInt()
        CarState.fuelCostToday = pounds
    }

    private fun hm(sec: Double): String {
        val mins = (sec / 60).toInt()
        return if (mins >= 60) String.format(Locale.UK, "%dh %02dm", mins / 60, mins % 60) else "${mins}m"
    }

    private fun confirmResetToday() {
        AlertDialog.Builder(this)
            .setTitle("Reset today's miles, drive time, idle time and fuel cost?")
            .setPositiveButton("Reset") { _, _ ->
                todayKm = 0.0
                idleSec = 0.0
                driveSec = 0.0
                todayLitres = 0.0
                saveToday()
                showToday()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- WhatsApp photo pop-up ----------
    // When someone sends a picture on WhatsApp, show it over the dash for a minute,
    // with a big see-through X to close it sooner.

    private lateinit var screenFrame: android.widget.FrameLayout
    private var photoView: android.widget.FrameLayout? = null
    private val photoWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile private var newestPhoto = -1L

    private val photoTick = object : Runnable {
        override fun run() {
            if (!photoWorker.isShutdown) photoWorker.execute { checkPhotos() }
            uiHandler.postDelayed(this, 4_000)
        }
    }
    private val photoHide = Runnable { hidePhoto() }

    private fun startPhotoWatch() {
        uiHandler.postDelayed(photoTick, 3_000)
    }

    private fun checkPhotos() {
        try {
            val newest = VoiceNoteService.allReceivedImages().maxByOrNull { it.lastModified() } ?: return
            val t = newest.lastModified()
            if (newestPhoto < 0) { newestPhoto = t; return }   // first look: don't show old pictures
            if (t <= newestPhoto) return
            newestPhoto = t
            // Only pictures that just came in (not ones saved or forwarded from long ago).
            if (System.currentTimeMillis() - t > 5 * 60_000) return
            // Wait until WhatsApp has finished writing it.
            var last = -1L
            for (i in 0 until 10) {
                val now = newest.length()
                if (now == last) break
                last = now
                Thread.sleep(400)
            }
            val bmp = loadScaled(newest) ?: return
            val from = if (System.currentTimeMillis() - VoiceNoteService.lastWhatsAppTime < 5 * 60_000)
                VoiceNoteService.lastWhatsAppFrom else ""
            uiHandler.post { showPhoto(bmp, from) }
        } catch (_: Exception) {}
        checkVideos()
    }

    // ---------- WhatsApp video pop-up ----------
    // A new video shows as a still picture with a big play button. The button only works
    // once the car has stopped (it's illegal to have video on a screen you can see while
    // driving), and if you set off while it's playing it pauses and goes back to the still.

    @Volatile private var newestVideo = -1L
    private var videoPlayer: android.widget.VideoView? = null
    private var videoStill: android.widget.ImageView? = null
    private var videoButton: TextView? = null
    private var videoFile: java.io.File? = null
    private var videoPlaying = false

    /** True only when we know the car is stopped (car or GPS speed of 2 mph or less). */
    private fun carStopped(): Boolean = (Places.mphNow() ?: 99) <= 2

    private val videoTick = object : Runnable {
        override fun run() {
            if (videoButton == null) return
            val stopped = carStopped()
            if (videoPlaying && !stopped) pauseVideo()
            if (!videoPlaying) {
                videoButton?.text = if (stopped) "\u25B6  Play" else "Stop to play"
                videoButton?.alpha = if (stopped) 0.95f else 0.5f
            }
            uiHandler.postDelayed(this, 500)
        }
    }

    private fun checkVideos() {
        try {
            val newest = VoiceNoteService.allReceivedVideos().maxByOrNull { it.lastModified() } ?: return
            val t = newest.lastModified()
            if (newestVideo < 0) { newestVideo = t; return }   // first look: don't show old videos
            if (t <= newestVideo) return
            newestVideo = t
            if (System.currentTimeMillis() - t > 5 * 60_000) return
            // Videos are big: wait until WhatsApp has finished writing it (up to about 30s).
            var last = -1L
            for (i in 0 until 60) {
                val now = newest.length()
                if (now == last) break
                last = now
                Thread.sleep(500)
            }
            val still = try {
                android.media.MediaMetadataRetriever().run {
                    try { setDataSource(newest.absolutePath); getFrameAtTime(0) } finally { release() }
                }
            } catch (_: Exception) { null }
            val from = if (System.currentTimeMillis() - VoiceNoteService.lastWhatsAppTime < 5 * 60_000)
                VoiceNoteService.lastWhatsAppFrom else ""
            uiHandler.post { showVideo(newest, still, from) }
        } catch (_: Exception) {}
    }

    private fun showVideo(file: java.io.File, still: android.graphics.Bitmap?, from: String) {
        if (!::screenFrame.isInitialized) return
        hidePhoto()
        val match = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        val box = android.widget.FrameLayout(this).apply {
            setBackgroundColor(Color.argb(235, 0, 0, 0))
            isClickable = true
        }
        val player = android.widget.VideoView(this).apply { visibility = android.view.View.INVISIBLE }
        box.addView(player, android.widget.FrameLayout.LayoutParams(match, match, Gravity.CENTER))
        val img = android.widget.ImageView(this).apply {
            still?.let { setImageBitmap(it) }
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
        box.addView(img, android.widget.FrameLayout.LayoutParams(match, match))
        if (from.isNotEmpty()) {
            box.addView(TextView(this).apply {
                text = "Video from $from"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = Typeface.DEFAULT_BOLD
                setShadowLayer(6f, 0f, 0f, Color.BLACK)
                setBackgroundColor(Color.argb(120, 0, 0, 0))
                setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
            }, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(12f) })
        }
        // Big play button in the middle. Only works when the car's stopped.
        val play = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            typeface = Typeface.DEFAULT_BOLD
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(20f).toFloat()
                setColor(Color.argb(170, 30, 30, 30))
                setStroke(dp(3f), Color.argb(200, 255, 255, 255))
            }
            setPadding(dp(28f), dp(18f), dp(28f), dp(18f))
            setOnClickListener { if (carStopped()) playVideo() }
        }
        box.addView(play, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        val close = TextView(this).apply {
            text = "\u2715"
            gravity = Gravity.CENTER
            setTextColor(Color.argb(230, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
            typeface = Typeface.DEFAULT_BOLD
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.argb(110, 60, 60, 60))
                setStroke(dp(2f), Color.argb(150, 255, 255, 255))
            }
            alpha = 0.75f
            setOnClickListener { hidePhoto() }
        }
        box.addView(close, android.widget.FrameLayout.LayoutParams(dp(96f), dp(96f), Gravity.TOP or Gravity.END)
            .apply { setMargins(0, dp(12f), dp(12f), 0) })
        screenFrame.addView(box, android.widget.FrameLayout.LayoutParams(match, match))
        photoView = box
        videoPlayer = player
        videoStill = img
        videoButton = play
        videoFile = file
        videoPlaying = false
        player.setOnCompletionListener {
            videoPlaying = false
            uiHandler.removeCallbacks(photoHide)
            uiHandler.postDelayed(photoHide, 5_000)
        }
        player.setOnErrorListener { _, _, _ -> videoPlaying = false; videoButton?.text = "Can't play this one"; true }
        videoTick.run()
        // Left waiting: close it after 5 minutes (gives time to pull over).
        uiHandler.postDelayed(photoHide, 5 * 60_000)
    }

    private fun playVideo() {
        val p = videoPlayer ?: return
        val f = videoFile ?: return
        uiHandler.removeCallbacks(photoHide)
        if (p.tag != f.absolutePath) { p.setVideoPath(f.absolutePath); p.tag = f.absolutePath }
        p.visibility = android.view.View.VISIBLE
        videoStill?.visibility = android.view.View.INVISIBLE
        videoButton?.visibility = android.view.View.GONE
        videoPlaying = true
        p.start()
    }

    /** Car's moving: pause and go back to the still picture. */
    private fun pauseVideo() {
        videoPlayer?.let { if (it.isPlaying) it.pause(); it.visibility = android.view.View.INVISIBLE }
        videoStill?.visibility = android.view.View.VISIBLE
        videoButton?.visibility = android.view.View.VISIBLE
        videoPlaying = false
    }

    /** Decodes the picture at about screen size, so big photos don't run the phone out of memory. */
    private fun loadScaled(f: java.io.File): android.graphics.Bitmap? {
        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(f.absolutePath, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        val dm = resources.displayMetrics
        val maxW = maxOf(dm.widthPixels, dm.heightPixels)
        val maxH = minOf(dm.widthPixels, dm.heightPixels)
        var sample = 1
        while (opts.outWidth / (sample * 2) >= maxW || opts.outHeight / (sample * 2) >= maxH) sample *= 2
        var bmp = android.graphics.BitmapFactory.decodeFile(f.absolutePath,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        // Turn it the right way up if the camera saved it sideways.
        try {
            val deg = when (android.media.ExifInterface(f.absolutePath).getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (deg != 0f) {
                val m = android.graphics.Matrix().apply { postRotate(deg) }
                bmp = android.graphics.Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            }
        } catch (_: Exception) {}
        return bmp
    }

    private fun showPhoto(bmp: android.graphics.Bitmap, from: String) {
        if (!::screenFrame.isInitialized) return
        hidePhoto()
        val box = android.widget.FrameLayout(this).apply {
            setBackgroundColor(Color.argb(235, 0, 0, 0))
            isClickable = true   // don't let taps fall through to the dash buttons underneath
        }
        box.addView(android.widget.ImageView(this).apply {
            setImageBitmap(bmp)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
        if (from.isNotEmpty()) {
            box.addView(TextView(this).apply {
                text = "Photo from $from"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = Typeface.DEFAULT_BOLD
                setShadowLayer(6f, 0f, 0f, Color.BLACK)
                setBackgroundColor(Color.argb(120, 0, 0, 0))
                setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
            }, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(12f) })
        }
        // Big, partly see-through X in the top-right corner.
        val close = TextView(this).apply {
            text = "\u2715"
            gravity = Gravity.CENTER
            setTextColor(Color.argb(230, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
            typeface = Typeface.DEFAULT_BOLD
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.argb(110, 60, 60, 60))
                setStroke(dp(2f), Color.argb(150, 255, 255, 255))
            }
            alpha = 0.75f
            setOnClickListener { hidePhoto() }
        }
        box.addView(close, android.widget.FrameLayout.LayoutParams(dp(96f), dp(96f), Gravity.TOP or Gravity.END)
            .apply { setMargins(0, dp(12f), dp(12f), 0) })
        screenFrame.addView(box, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
        photoView = box
        uiHandler.postDelayed(photoHide, 60_000)
    }

    private fun hidePhoto() {
        uiHandler.removeCallbacks(photoHide)
        uiHandler.removeCallbacks(videoTick)
        try { videoPlayer?.stopPlayback() } catch (_: Exception) {}
        videoPlayer = null; videoStill = null; videoButton = null; videoFile = null; videoPlaying = false
        photoView?.let { screenFrame.removeView(it) }
        photoView = null
    }

    // ---------- Phone battery ----------

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            showBattery(intent)
            // When the charger goes (car switched off / unplugged), switch the radio off too.
            val plugged = intent.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, -1)
            if (plugged < 0) return
            val nowPlugged = plugged != 0
            if (wasPlugged == true && !nowPlugged && (radio.playing || radioHeld)) radioCarOff()
            wasPlugged = nowPlugged
        }
    }

    /** Last known charger state, so the radio only stops on an actual unplug. */
    private var wasPlugged: Boolean? = null

    /** When the charger last went (elapsedRealtime), to spot the short drop while the engine cranks. */
    private var lastUnplugAt = 0L

    /**
     * If the dongle still hasn't said a word, start completely fresh – the same thing picking it
     * by hand in Settings does. Leaves a connection alone once the dongle's answering, so it
     * doesn't cut off the car mid-handshake.
     */
    private val freshStartIfStuck = Runnable {
        val o = obd
        if (!connected && prefs.getString("device", null) != null && (o == null || o.lastReplyAt == 0L)) startObd()
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val st = intent.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)
                    // Bluetooth was off when the dash opened, so it never started: start it now.
                    if (st == android.bluetooth.BluetoothAdapter.STATE_ON) uiHandler.postDelayed({ startObd() }, 1500)
                }
                android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    @Suppress("DEPRECATION")
                    val dev = intent.getParcelableExtra<android.bluetooth.BluetoothDevice>(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                    if (dev != null && dev.address == prefs.getString("device", null)) obd?.kick()
                }
            }
        }
    }

    private val unplugReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_POWER_CONNECTED) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                // Turning the key gives power twice: once at "on", then it drops while the starter
                // turns and comes back with the engine running. The drop reboots the dongle, so a
                // connection made at "on" just gets thrown away. So:
                //  - power back within 15 s of going = the crank's over: connect straight away.
                //  - otherwise the key's just gone to "on": wait for the crank (20 s at most, so
                //    it still connects if he's only got the key on for the radio).
                val now = android.os.SystemClock.elapsedRealtime()
                val afterCrank = lastUnplugAt > 0 && now - lastUnplugAt < 15_000
                uiHandler.removeCallbacks(freshStartIfStuck)
                if (afterCrank) {
                    ObdConnection.crankDone()
                    uiHandler.postDelayed(freshStartIfStuck, 4_000)
                } else {
                    ObdConnection.waitForCrank(20_000)
                    obd?.kick()
                    uiHandler.postDelayed(freshStartIfStuck, 24_000)
                }
                DashCam.start(this@MainActivity)
                // Radio was on when he left: bring it back once any waiting voice notes have
                // played (they hold for 20 s after the car starts, so wait at least that long).
                if (prefs.getBoolean(KEY_RADIO_RESUME, false) && radio.station != null && !radio.playing) {
                    holdRadio(if (VoiceNoteService.notesWaiting.get() > 0) 22_000L else 5_000L)
                }
                return
            }
            // Battery saver: off charge (car off), let the screen go to sleep – unless he's just
            // unplugged it to point the camera at an address.
            if (!AddressScanner.active) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            lastUnplugAt = android.os.SystemClock.elapsedRealtime()
            wasPlugged = false
            if (radio.playing || radioHeld) radioCarOff()
        }
    }

    private fun showBattery(i: Intent) {
        val level = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return
        val pct = level * 100 / scale
        val status = i.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
        val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
            status == android.os.BatteryManager.BATTERY_STATUS_FULL
        val ma = Power.currentMa(this)
        batteryText.text = (if (charging) "\u26A1" else "") + "$pct%" + Power.currentLabel(this)
        batteryText.setTextColor(
            when {
                pct <= 15 && !charging -> GaugeView.RED
                pct <= 30 && !charging -> Look.AMBER
                // On the car cable but still losing charge: show it in amber.
                Power.charging(this) && ma != null && ma < 0 -> Look.AMBER
                else -> Color.WHITE
            }
        )
        if (::tempText.isInitialized) {
            val t = i.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (t == Int.MIN_VALUE) tempText.text = ""
            else {
                val c = t / 10f
                tempText.text = "\uD83C\uDF21" + Math.round(c) + "\u00B0C"
                tempText.setTextColor(when {
                    c >= DashCam.HOT_C -> GaugeView.RED
                    c >= DashCam.COOL_C -> Look.AMBER
                    else -> Color.WHITE
                })
            }
        }
    }

    /** Battery events don't come often, so the current is re-read every clock tick. */
    private fun refreshBattery() {
        if (!::batteryText.isInitialized) return
        registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { showBattery(it) }
        checkSaver()
        checkPlaces()
    }

    // ---------- Where we are: GPS, speed limit, cameras, lights, traffic ----------

    private fun roadAlertsOn() = prefs.getBoolean(KEY_ROAD_ALERTS, true)

    /** GPS only while the car's on (phone charging); also keeps today's fuel prices fresh. */
    private fun checkPlaces() {
        if (Power.charging(this)) {
            if (!Places.running) Places.start(this, placesListener)
            val la = Places.lat; val lo = Places.lon
            if (la != null && lo != null) FuelPrices.refreshIfDue(this, prefs, la, lo)
        } else if (Places.running) {
            Places.stop()
            showLimit()
        }
    }

    private var tempTaps = 0
    private var tempDecide: Runnable? = null

    private fun tempButton(v: View) {
        v.isClickable = true
        v.setOnClickListener {
            if (!::rusty.isInitialized) return@setOnClickListener
            if (rusty.hangUp()) { tempTaps = 0; return@setOnClickListener }
            tempTaps++
            tempDecide?.let { uiHandler.removeCallbacks(it) }
            if (tempTaps >= 3) {
                tempTaps = 0
                rusty.secretCall()
                return@setOnClickListener
            }
            // Fewer than 3 presses does nothing: just forget them after a moment.
            val r = Runnable { tempTaps = 0 }
            tempDecide = r
            uiHandler.postDelayed(r, TEMP_TAP_WAIT_MS)
        }
    }

    private var lastRoadQuip = 0L
    private var stopQuip: Runnable? = null

    private fun roadQuip(situation: String) {
        if (!roadAlertsOn() || !::rusty.isInitialized) return
        val now = System.currentTimeMillis()
        // Rare, as each one costs ElevenLabs credits for his voice.
        if (now - lastRoadQuip < 20 * 60_000) return
        lastRoadQuip = now
        rusty.quip(situation)
    }

    private fun whereWords(): String = Places.road?.let { " on $it" } ?: ""

    private val placesListener = object : Places.Listener {
        override fun onLimit(mph: Int?) = showLimit()

        override fun onCamera(yards: Int, limitMph: Int?) {
            val lim = limitMph?.let { " – $it mph" } ?: ""
            statusText.text = "\uD83D\uDCF7 Speed camera in $yards yards$lim"
            if (roadAlertsOn() && ::rusty.isInitialized) {
                rusty.announce("Camera in $yards yards" + (limitMph?.let { ", it's a $it" } ?: "") + ".", urgent = true)
            }
        }

        override fun onStopChanged(stop: Places.Stop, seconds: Int) {
            stopQuip?.let { uiHandler.removeCallbacks(it) }
            stopQuip = null
            val (wait, words) = when (stop) {
                Places.Stop.LEVEL_CROSSING -> 25_000L to "We're sat waiting at a railway level crossing${whereWords()} for a train to go through."
                Places.Stop.LIGHTS -> 70_000L to "We've been stuck at the same red traffic light${whereWords()} for over a minute."
                Places.Stop.TRAFFIC -> 0L to "We're crawling along in stop-start traffic${whereWords()}."
                else -> return
            }
            val r = Runnable { if (Places.stop == stop) roadQuip(words) }
            stopQuip = r
            uiHandler.postDelayed(r, wait)
        }

        override fun onOverLimit(mph: Int, limit: Int) {
            roadQuip("He's been doing $mph mph in a $limit limit${whereWords()} for a bit. Tell him to ease off.")
        }
    }

    /** The round speed-limit sign next to the clock; amber when you're over it. */
    private fun showLimit() {
        if (!::limitText.isInitialized) return
        val lim = Places.limitMph
        if (lim == null || !Places.running) { limitText.visibility = View.GONE; return }
        val mph = CarState.speedKmh?.let { (it * KM_TO_MI).toInt() } ?: 0
        val over = mph >= lim + 3
        limitText.visibility = View.VISIBLE
        limitText.text = lim.toString()
        limitText.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(if (over) Look.AMBER else Color.WHITE)
            setStroke(dp(4f), Color.rgb(220, 30, 30))
        }
    }

    /** Fuel light just came on: Rusty points you at the cheapest petrol nearby (once a day). */
    private fun fuelLightCame() {
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.UK).format(Date())
        if (prefs.getString("fuelLightToldDay", "") == day) return
        val la = Places.lat ?: return
        val lo = Places.lon ?: return
        val cheap = FuelPrices.cheapest(la, lo)
        if (cheap.isEmpty()) return
        prefs.edit().putString("fuelLightToldDay", day).apply()
        val (s, p, mi) = cheap.first()
        statusText.text = String.format(Locale.UK, "\u26FD Cheapest: %s %.1fp, %.1f miles", s.name, p, mi)
        if (::rusty.isInitialized && rusty.isFree()) {
            rusty.quip("The fuel light's just come on. Point him at the cheapest petrol nearby from the data, with how far it is.")
        }
    }

    /** Tap the limit sign: what Places knows right now. */
    private fun roadMenu() {
        val msg = buildString {
            append(listOfNotNull(Places.road, Places.town).joinToString(", ").ifEmpty { "Street not known yet" })
            Places.limitMph?.let { append("\nSpeed limit: $it mph") }
            Places.cameraAheadYards?.let { append("\nCamera ahead: $it yards") }
            append("\nRight now: " + when (Places.stop) {
                Places.Stop.MOVING -> "moving"
                Places.Stop.STOPPED -> "stopped"
                Places.Stop.LIGHTS -> "at traffic lights"
                Places.Stop.LEVEL_CROSSING -> "at a level crossing"
                Places.Stop.TRAFFIC -> "in slow traffic"
            })
            val la = Places.lat; val lo = Places.lon
            if (la != null && lo != null) {
                val c = FuelPrices.cheapest(la, lo)
                if (c.isNotEmpty()) {
                    append("\n\nCheapest petrol nearby:")
                    c.forEach { (s, p, mi) -> append(String.format(Locale.UK, "\n%s %s – %.1fp (%.1f mi)", s.name, s.postcode, p, mi)) }
                }
            }
        }
        AlertDialog.Builder(this).setTitle("Where we are").setMessage(msg).setPositiveButton("OK", null).show()
    }

    private fun fuelFinderSettings() {
        val id = EditText(this).apply { hint = "Client ID"; setSingleLine(); setText(prefs.getString(FuelPrices.KEY_ID, "")) }
        val secret = EditText(this).apply { hint = "Client secret"; setSingleLine(); setText(prefs.getString(FuelPrices.KEY_SECRET, "")) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(8f), dp(20f), 0)
            addView(id); addView(secret)
        }
        AlertDialog.Builder(this)
            .setTitle("Cheapest fuel (Fuel Finder)")
            .setMessage("Free from the government: sign up at developer.fuel-finder.service.gov.uk, " +
                "then paste the client ID and secret here. Kept on this phone only.\n\nNow: ${FuelPrices.status}")
            .setView(box)
            .setPositiveButton("Save & update") { _, _ ->
                prefs.edit().putString(FuelPrices.KEY_ID, id.text.toString().trim())
                    .putString(FuelPrices.KEY_SECRET, secret.text.toString().trim()).apply()
                val la = Places.lat; val lo = Places.lon
                if (la != null && lo != null) {
                    FuelPrices.refreshIfDue(this, prefs, la, lo, force = true)
                    statusText.text = "Fetching fuel prices…"
                } else statusText.text = "Saved – prices load once the GPS has a fix (car on)"
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- Battery saver ----------
    // On the car cable but still losing charge (meter amber) for ~30 s:
    // the dongle is read once a second instead of twice. Back to normal once it's been gaining
    // properly for ~30 s. Turbo still gets fast readings.

    private var saverOn = false
    private var losingTicks = 0
    private var gainingTicks = 0

    private fun checkSaver() {
        val ma = if (Power.charging(this)) Power.currentMa(this) else null
        when {
            ma == null -> { losingTicks = 0; gainingTicks = 0 }
            ma < -30 -> { losingTicks++; gainingTicks = 0 }
            ma > 250 -> { gainingTicks++; losingTicks = 0 }
            else -> { losingTicks = 0; gainingTicks = 0 }
        }
        if (!saverOn && losingTicks >= 3) setSaver(true)
        else if (saverOn && (gainingTicks >= 3 || !Power.charging(this))) setSaver(false)
        checkDrainWarning(ma)
    }

    // ---------- Still losing charge after 5 minutes on the car cable ----------
    // Two long buzzes and a box with a big "Turn dash cam off" button (no talking). Only once per
    // drain: it can warn again after the battery has started gaining or the phone's been unplugged.

    private var drainSince = 0L
    private var drainWarned = false
    private var drainDialog: AlertDialog? = null

    private fun checkDrainWarning(ma: Int?) {
        val now = android.os.SystemClock.elapsedRealtime()
        when {
            ma == null -> { drainSince = 0L; if (!Power.charging(this)) drainWarned = false }
            ma < -30 -> if (drainSince == 0L) drainSince = now
            ma > 100 -> { drainSince = 0L; drainWarned = false; drainDialog?.dismiss() }
        }
        if (drainWarned || drainSince == 0L || now - drainSince < DRAIN_WARN_MS) return
        drainWarned = true
        buzz(0, 400, 200, 400)
        val pct = Power.percent(this)
        val camOn = DashCam.isOn(this) && DashCam.recording
        val b = AlertDialog.Builder(this)
            .setTitle("Phone isn't charging")
            .setMessage("It's been losing charge for 5 minutes on the car cable (now $pct%, ${ma ?: 0}mA)." +
                if (camOn) "\n\nThe dash cam uses the most power." else "")
            .setNegativeButton("Leave it", null)
        if (camOn) b.setPositiveButton("Turn dash cam off") { _, _ -> setDashCam(false) }
        statusText.text = "Phone losing charge on the car cable ($pct%)"
        try {
            drainDialog = b.show().also { d ->
                for (w in listOf(android.content.DialogInterface.BUTTON_POSITIVE, android.content.DialogInterface.BUTTON_NEGATIVE))
                    d.getButton(w)?.textSize = 24f
            }
        } catch (_: Exception) {}
    }

    private fun setSaver(on: Boolean) {
        saverOn = on
        losingTicks = 0; gainingTicks = 0
        obd?.cycleMs = if (on) 1000L else 500L
        if (::statusText.isInitialized) statusText.text = if (on) "Battery saver on – charger can't keep up" else "Battery saver off – charging OK"
    }

    // ---------- Radio Bluetooth: this phone or the iPhone ----------

    private fun updateIphoneButton() {
        if (!::iphoneButton.isInitialized) return
        val given = RadioLink.givenAway(prefs)
        iphoneButton.text = if (given) "📱 iPhone" else "📱 Car"
        (iphoneButton.background as? BevelDrawable)?.indicator = if (given) Look.AMBER else Look.OFF
        iphoneButton.invalidate()
        iphoneButton.contentDescription = if (given) "Radio is on the iPhone – tap to take it back" else "Give the radio to the iPhone"
    }

    private fun iphonePressed() {
        statusText.text = if (RadioLink.givenAway(prefs)) "Taking the radio back…" else "Handing the radio to the iPhone…"
        iphoneButton.isEnabled = false // a second tap mid-swap would only confuse it
        RadioLink.toggle(this, prefs) { msg ->
            iphoneButton.isEnabled = true
            statusText.text = msg
            updateIphoneButton()
        }
    }

    // ---------- iPhone hotspot ----------

    private fun watchWifi() {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val req = android.net.NetworkRequest.Builder()
            .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                uiHandler.post { setWifi(true) }
            }
            override fun onLost(network: android.net.Network) {
                uiHandler.post { setWifi(false) }
            }
        }
        try {
            cm.registerNetworkCallback(req, cb)
            netCallback = cb
        } catch (_: Exception) {}
    }

    private fun setWifi(up: Boolean) {
        val wasUp = wifiUp
        wifiUp = up
        if (up && !wasUp && ::fuel.isInitialized && lastSentKm >= 0 && Math.abs(todayKm - lastSentKm) >= 0.05) sendStats(force = true)
        if (up && Hotspot.pending) {
            Hotspot.pendingUntil = 0L
            uiHandler.removeCallbacks(hotspotTimeout)
            UsbPopupService.closeWifiScreen()
            statusText.text = "Connected to the hotspot"
        }
        updateHotspotButton()
    }

    private fun updateHotspotButton() {
        if (!::hotspotButton.isInitialized) return
        (hotspotButton.background as? BevelDrawable)?.indicator = when {
            wifiUp -> Look.GREEN
            Hotspot.pending -> Look.AMBER
            else -> Look.OFF
        }
        wifiIcon.color = when {
            wifiUp -> Look.GREEN
            Hotspot.pending -> Look.AMBER
            else -> Color.WHITE
        }
        hotspotButton.contentDescription = when {
            wifiUp -> "Hotspot connected"
            Hotspot.pending -> "Looking for hotspot"
            else -> "Hotspot"
        }
    }

    private fun hotspotPressed() {
        if (Hotspot.ssid.isEmpty()) {
            hotspotSetup(connectAfter = true)
            return
        }
        if (wifiUp) {
            statusText.text = "Already on Wi-Fi. Hold the Wi-Fi button to change the iPhone's name or password."
            return
        }
        Hotspot.suggest(this, prefs)
        Hotspot.scan(this)
        Hotspot.pendingUntil = System.currentTimeMillis() + 30_000
        uiHandler.removeCallbacks(hotspotTimeout)
        uiHandler.postDelayed(hotspotTimeout, 30_000)
        updateHotspotButton()
        statusText.text = if (UsbPopupService.isOn(this)) "Looking for ${Hotspot.ssid}…"
            else "Tap ${Hotspot.ssid} in the list (turn on the auto-tap helper in Setup to skip this)"
        val panel = if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_WIFI) else Intent(Settings.ACTION_WIFI_SETTINGS)
        try {
            startActivity(panel)
        } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) } catch (_: Exception) {}
        }
    }

    private fun hotspotGaveUp() {
        if (wifiUp) return
        Hotspot.pendingUntil = 0L
        updateHotspotButton()
        statusText.text = "Couldn't find ${Hotspot.ssid}. Open Personal Hotspot on the iPhone and try again."
        if (ttsReady) tts?.speak("Can't find the hotspot. Open Personal Hotspot on the iPhone.",
            android.speech.tts.TextToSpeech.QUEUE_ADD, null, "hotspot")
    }

    private fun hotspotSetup(connectAfter: Boolean) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(8f), dp(20f), 0)
        }
        val name = android.widget.EditText(this).apply {
            setText(Hotspot.ssid)
            hint = "e.g. Mark's iPhone"
            setSingleLine()
        }
        val pass = android.widget.EditText(this).apply {
            setText(Hotspot.password)
            hint = "Hotspot password"
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        box.addView(TextView(this).apply { text = "iPhone hotspot name (iPhone: Settings > General > About > Name)" })
        box.addView(name)
        box.addView(TextView(this).apply { text = "Password (iPhone: Settings > Personal Hotspot)" })
        box.addView(pass)
        AlertDialog.Builder(this)
            .setTitle("iPhone hotspot")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val n = name.text.toString().trim()
                if (n.isEmpty()) return@setPositiveButton
                prefs.edit().putString(Hotspot.KEY_SSID, n).putString(Hotspot.KEY_PASS, pass.text.toString()).apply()
                Hotspot.forgetSuggestion(prefs)
                Hotspot.load(prefs)
                if (connectAfter) hotspotPressed()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- UI ----------

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Mark's Gemini-drawn garage wall, to go with Rusty's dial (carbon fibre if it won't load).
            background = try {
                CoverDrawable(android.graphics.BitmapFactory.decodeResource(resources, R.drawable.dash_bg))
            } catch (_: Throwable) { CarbonDrawable(resources.displayMetrics.density) }
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
        }

        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        // Rev counter is the main, biggest dial.
        rpmGauge = GaugeView(this, "REVS", "×1000 rpm", 7000f, 6000f,
            minorStep = 500f, majorStep = 1000f, labelDivide = 1000f)
        tempGauge = CoolantBarView(this)
        // Rusty, the animated mechanic, sits where the rev dial used to be (revs aren't shown any more;
        // the dial still exists off-screen so the shift beep etc. keep working).
        rustyView = RustyView(this)
        top.addView(rustyView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.4f).apply {
            setMargins(dp(4f), dp(4f), dp(4f), dp(4f))
        })
        rusty = Rusty(this, prefs, rustyView)
        rusty.radioPlaying = { radio.playing }
        top.addView(tempGauge, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))

        val tiles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row1 = tileRow(tiles)
        val row2 = tileRow(tiles)
        val row3 = tileRow(tiles)
        val row4 = tileRow(tiles)
        todayText = tile(row1, "TODAY")
        (todayText.parent as View).setOnClickListener { confirmResetToday() }
        voltsText = tile(row1, "BATTERY")
        idleText = tile(row2, "IDLE TODAY")
        fuelTank = FuelTankView(this).apply { setOnClickListener { fuelMenu() } }
        row2.addView(fuelTank, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
            setMargins(dp(4f), dp(4f), dp(4f), dp(4f))
        })
        costText = tile(row3, "FUEL TODAY")
        timerText = tile(row3, "TIMER")
        // Big green button: WhatsApp call to Laura (long-press to pick someone else).
        row3.addView(callLauraButton(), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
            setMargins(dp(4f), dp(4f), dp(4f), dp(4f))
        })
        timerLabel = (timerText.parent as LinearLayout).getChildAt(0) as TextView
        (timerText.parent as View).apply {
            setOnClickListener { toggleTimer() }
            setOnLongClickListener { resetTimer(); true }
        }
        driveText = tile(row4, "DRIVING TODAY")
        // Big "ring Claude" button – fills the spare spot beside DRIVING TODAY so it's easy to hit.
        row4.addView(callClaudeButton(), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.75f).apply {
            setMargins(dp(4f), dp(4f), dp(4f), dp(4f))
        })
        // Big mic button: say a reply to whoever last messaged on WhatsApp.
        row4.addView(replyButton(), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.75f).apply {
            setMargins(dp(4f), dp(4f), dp(4f), dp(4f))
        })
        timerStart = prefs.getLong("timerStart", 0L)
        timerBanked = prefs.getLong("timerBanked", 0L)
        // The phone may have restarted since; elapsedRealtime resets then, so drop a stale start.
        if (timerStart > SystemClock.elapsedRealtime()) timerStart = 0L
        showTimer()
        if (timerRunning) timerText.post(timerTick)
        top.addView(tiles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.1f))

        root.addView(top, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // Clock, speed, battery, temperature and countdown sit on their own row above the buttons,
        // so the buttons get the whole width of the screen and stay big enough to hit while driving.
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        clockText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6f), 0, dp(10f), 0)
        }
        info.addView(clockText)
        limitText = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            visibility = View.GONE
            setOnClickListener { roadMenu() }
        }
        info.addView(limitText, LinearLayout.LayoutParams(dp(42f), dp(42f)).apply { rightMargin = dp(12f) })
        speedText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(12f), 0)
        }
        info.addView(speedText)
        showLimit()
        batteryText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(14f), 0)
            text = "--%"
        }
        info.addView(batteryText)
        EmmaActivity.tripleTap(batteryText) // hidden: tap 3 times for Emma
        // Phone temperature (battery sensor): amber from 40°C, red from 45°C when the dash cam pauses.
        tempText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(14f), 0)
        }
        info.addView(tempText)
        // The temperature is Rusty's button: press 3 times fast to ring his live call
        // (one press during the call hangs up).
        tempButton(tempText)
        xmasText = TextView(this).apply {
            setTextColor(Color.rgb(255, 80, 80))
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(14f), 0)
        }
        info.addView(xmasText)
        // 3D printer at home (over Tailscale): only shows while it's printing or has just finished.
        printerText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(14f), 0)
            visibility = View.GONE
            setOnClickListener { printerMenu() }
            // Our own little 3D printer icon (there's no emoji for one), tinted to match the text.
            val ic = context.getDrawable(R.drawable.ic_printer3d)?.mutate()
            ic?.setBounds(0, 0, dp(22f), dp(22f))
            setCompoundDrawables(ic, null, null, null)
            compoundDrawablePadding = dp(6f)
        }
        info.addView(printerText)
        statusText = TextView(this).apply {
            setTextColor(GaugeView.GREY)
            textSize = 15f
            maxLines = 1
            text = "Starting…"
        }
        bar.addView(button("Maps") { openMaps() })
        // Just Eat Courier: tap to open (and auto sign in), hold to save the login.
        val jeButton = button("Just Eat") { openJustEat() }
        jeButton.setOnLongClickListener { justEatLogin(openAfter = false); true }
        bar.addView(jeButton)
        // Christmas buy-in checklist (sleigh page), built into the app so it works offline.
        bar.addView(button("Xmas") { startActivity(android.content.Intent(this, XmasActivity::class.java)) })
        // Point the phone's camera at the address on the iPhone -> Google Maps.
        scanButton = button("Scan") { scanPressed() }
        bar.addView(scanButton)
        // Dash cam: tap for the live view and clips, hold to save the clip.
        camButton = button("Cam") { showCamPage() }
        camButton.setOnLongClickListener { saveClipPressed(); true }
        bar.addView(camButton)
        voiceButton = button("Voice") { voiceSettings() }
        bar.addView(voiceButton)
        radioButton = button("Radio") { radioPressed() }
        radioButton.setOnLongClickListener { radioPresets(); true }
        bar.addView(radioButton)
        turboButton = button("Turbo") { setTurbo(!engine.isOn) }
        bar.addView(turboButton)
        // (The 💡 light was taken off the bar to make room for bigger buttons; Faults moved into
        // Setup; the iPhone Bluetooth swap sits under the Wi-Fi button.)
        bar.addView(button("Setup") { setupMenu() })
        // Since the screen was made squarer for the car radio there isn't room for every button at
        // its natural width, so the buttons share whatever is left after the clock and countdown,
        // and their text shrinks to fit rather than pushing Radio/Turbo/Setup off the edge.
        for (i in 0 until bar.childCount) {
            val b = bar.getChildAt(i) as? Button ?: continue
            b.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                .apply { setMargins(dp(3f), dp(4f), dp(3f), dp(4f)) }
            b.minWidth = 0
            b.minimumWidth = 0
            b.maxLines = 1
            b.setPadding(dp(4f), 0, dp(4f), dp(4f))
            if (Build.VERSION.SDK_INT >= 26) {
                b.setAutoSizeTextTypeUniformWithConfiguration(12, 22, 1, TypedValue.COMPLEX_UNIT_SP)
            }
        }
        // Taller bar so the buttons are easy to hit while driving.
        root.addView(info, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(INFO_DP)))
        root.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(BAR_DP)))

        // Hotspot button sits in the top-left corner, over the empty corner of the rev dial.
        val frame = android.widget.FrameLayout(this)
        screenFrame = frame
        frame.addView(root)
        // Status line ("Connecting to dongle…" etc.) sits just above the button bar, under the dial.
        frame.addView(statusText, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START
        ).apply { setMargins(dp(12f), 0, 0, dp(BAR_DP + INFO_DP + 2f)) })
        hotspotButton = button("") { hotspotPressed() }
        wifiIcon = WifiIconDrawable(resources.displayMetrics.density)
        hotspotButton.setCompoundDrawablesWithIntrinsicBounds(wifiIcon, null, null, null)
        hotspotButton.compoundDrawablePadding = 0
        hotspotButton.minWidth = 0
        hotspotButton.minimumWidth = 0
        hotspotButton.setPadding(dp(14f), 0, dp(14f), dp(4f))
        hotspotButton.setOnLongClickListener { hotspotSetup(connectAfter = false); true }
        frame.addView(hotspotButton, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, dp(44f), Gravity.TOP or Gravity.START
        ).apply { setMargins(dp(10f), dp(8f), 0, 0) })
        updateHotspotButton()
        // Under the Wi-Fi button: hand the car radio's Bluetooth to the iPhone and back (OBD stays
        // connected). Big enough to hit while driving, same width whichever way round it is.
        iphoneButton = button("") { iphonePressed() }
        iphoneButton.textSize = 20f
        iphoneButton.maxLines = 1
        frame.addView(iphoneButton, android.widget.FrameLayout.LayoutParams(
            dp(136f), dp(64f), Gravity.TOP or Gravity.START
        ).apply { setMargins(dp(10f), dp(60f), 0, 0) })
        updateIphoneButton()

        setContentView(frame)
        hideSystemBars()
    }

    private fun tileRow(parent: LinearLayout): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        parent.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        return row
    }

    private fun tile(row: LinearLayout, label: String): TextView {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = BevelDrawable(resources.displayMetrics.density)
        }
        val lbl = TextView(this).apply {
            text = label
            setTextColor(Look.TEXT_LABEL)
            typeface = Typeface.DEFAULT_BOLD
            textSize = 14f
            gravity = Gravity.CENTER
        }
        val value = TextView(this).apply {
            text = "--"
            setTextColor(Color.WHITE)
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setShadowLayer(4f, 0f, 2f, 0xCC000000.toInt())
        }
        // Text shrinks to fit the tile instead of being cut off on smaller screens.
        lbl.maxLines = 1
        value.maxLines = 1
        if (Build.VERSION.SDK_INT >= 26) {
            lbl.setAutoSizeTextTypeUniformWithConfiguration(8, 14, 1, TypedValue.COMPLEX_UNIT_SP)
            value.setAutoSizeTextTypeUniformWithConfiguration(10, 30, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        box.addView(lbl, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(20f)))
        box.addView(value, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        lp.setMargins(dp(4f), dp(4f), dp(4f), dp(4f))
        row.addView(box, lp)
        return value
    }

    private fun setTile(tv: TextView, text: String?, warn: Boolean) {
        tv.text = text ?: "--"
        tv.setTextColor(if (warn) GaugeView.RED else Color.WHITE)
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 15f
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            val bevel = BevelDrawable(resources.displayMetrics.density, Look.GREEN)
            background = bevel
            stateListAnimator = null
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> bevel.pressed = true
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> bevel.pressed = false
                }
                false
            }
            setPadding(dp(11f), 0, dp(11f), dp(4f))  // narrow enough for 7 buttons in the bottom bar
            setOnClickListener { onClick() }
        }.also { b ->
            b.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT
            ).apply { setMargins(dp(4f), dp(4f), dp(4f), dp(4f)) }
        }

    // ---------- Dash cam ----------

    private val camTick = object : Runnable {
        override fun run() {
            if (::speedText.isInitialized) {
                val mph = Places.mphNow() ?: DashCam.gpsMph
                speedText.text = if (mph != null) "$mph mph" else ""
            }
            updateCamButton()
            updateCamInfo()
            uiHandler.postDelayed(this, 1_000)
        }
    }

    private fun updateCamButton() {
        if (!::camButton.isInitialized) return
        val rec = DashCam.recording
        val off = !DashCam.isOn(this)
        camButton.text = when { off -> "Cam: Off"; rec -> "● Cam"; else -> "Cam" }
        camButton.setTextColor(when { off -> Color.GRAY; rec -> Color.rgb(255, 70, 70); else -> Color.WHITE })
    }

    override fun onDashCamStatus() {
        updateCamButton()
        updateCamInfo()
    }

    override fun onClipSaved(why: String) {
        statusText.text = why
        buzz(0, 300, 150, 300)   // no talking: two long buzzes = clip kept
    }

    override fun onPreview(bmp: android.graphics.Bitmap) {
        camImage?.setImageBitmap(bmp)
    }

    private fun saveClipPressed() {
        if (!DashCam.isOn(this)) { statusText.text = "Dash cam is off – turn it on in Setup"; return }
        DashCam.saveClip(this)
    }

    private fun gb(bytes: Long) = String.format(Locale.UK, "%.1f", bytes / 1_073_741_824.0)

    private fun updateCamInfo() {
        val info = camInfo ?: return
        val mph = Places.mphNow() ?: DashCam.gpsMph
        info.text = buildString {
            append(if (DashCam.recording) "● REC" else DashCam.status)
            append("    Loop ${gb(DashCam.loopBytes(this@MainActivity))} of ${gb(DashCam.LOOP_LIMIT_BYTES)} GB")
            append("    ${DashCam.savedFiles(this@MainActivity).size} saved")
            if (mph != null) append("    $mph mph")
        }
        info.setTextColor(if (DashCam.recording) Color.rgb(255, 90, 90) else Color.WHITE)
    }

    /** Turn the dash cam on or off (remembered, so it stays that way after the car restarts). */
    private fun setDashCam(on: Boolean) {
        prefs.edit().putBoolean(DashCam.KEY_ON, on).apply()
        if (!on) {
            hideCamPage()
            DashCam.stop(this)
            statusText.text = "Dash cam off – tap Cam to turn it back on"
        } else if (!DashCam.hasCamera(this)) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_DASH)
        } else {
            DashCam.start(this)
            statusText.text = "Dash cam on"
        }
        updateCamButton()
    }

    private fun showCamPage() {
        // Off: one tap on Cam turns it back on.
        if (!DashCam.isOn(this)) { setDashCam(true); if (!DashCam.hasCamera(this)) return }
        if (!DashCam.hasCamera(this)) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_DASH)
            return
        }
        DashCam.start(this)
        hideCamPage()
        val match = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        val box = android.widget.FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
        }
        val img = android.widget.ImageView(this).apply { scaleType = android.widget.ImageView.ScaleType.FIT_CENTER }
        box.addView(img, android.widget.FrameLayout.LayoutParams(match, match))
        val info = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
            setBackgroundColor(Color.argb(120, 0, 0, 0))
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
        }
        box.addView(info, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START).apply { setMargins(dp(12f), dp(12f), 0, 0) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val save = button("Save clip") { saveClipPressed() }.apply {
            textSize = 24f
            setTextColor(Color.rgb(255, 90, 90))
        }
        val clips = button("Clips") { clipsMenu() }.apply { textSize = 24f }
        val off = button("Cam off") { setDashCam(false) }.apply { textSize = 24f; setTextColor(Look.AMBER) }
        val close = button("Close") { hideCamPage() }.apply { textSize = 24f }
        for (b in listOf(save, clips, off, close)) {
            row.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                setMargins(dp(6f), dp(6f), dp(6f), dp(6f))
            })
        }
        box.addView(row, android.widget.FrameLayout.LayoutParams(match, dp(BAR_DP), Gravity.BOTTOM))
        screenFrame.addView(box, android.widget.FrameLayout.LayoutParams(match, match))
        camPage = box
        camImage = img
        camInfo = info
        DashCam.previewWanted = true
        updateCamInfo()
        if (!DashCam.recording) statusText.text = "Dash cam: " + DashCam.status
    }

    private fun hideCamPage() {
        DashCam.previewWanted = false
        camPage?.let { screenFrame.removeView(it) }
        camPage = null; camImage = null; camInfo = null
    }

    private fun clipLabel(f: java.io.File, saved: Boolean): String {
        val n = f.name.removeSuffix(".mp4")
        val when_ = try {
            val d = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.UK).parse(n.take(19))
            SimpleDateFormat("EEE d MMM  HH:mm", Locale.UK).format(d!!)
        } catch (_: Exception) { n }
        return (if (saved) "⭐ " else "") + when_ + "   (" + (f.length() / 1_048_576) + " MB)"
    }

    private fun clipsMenu() {
        val saved = DashCam.savedFiles(this).reversed()
        val loop = DashCam.loopFiles(this).reversed().take(15)
        val files = saved + loop
        if (files.isEmpty()) { statusText.text = "No clips yet"; return }
        val labels = saved.map { clipLabel(it, true) } + loop.map { clipLabel(it, false) }
        AlertDialog.Builder(this)
            .setTitle("Clips (⭐ = saved)")
            .setItems(labels.toTypedArray()) { _, i -> playClip(files[i]) }
            .setNegativeButton("Close", null)
            .show()
    }

    private var clipPlayer: android.widget.VideoView? = null

    private fun mmss(ms: Int): String { val t = ms / 1000; return String.format(Locale.UK, "%d:%02d", t / 60, t % 60) }

    private fun playClip(f: java.io.File) {
        val mph = Places.mphNow() ?: DashCam.gpsMph
        if (mph != null && mph > 3) { statusText.text = "Stop the car to watch clips"; say("Stop the car first."); return }
        hideClip()
        DashCam.previewWanted = false     // no live view behind the player
        val match = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        val wrap = android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
        val box = android.widget.FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
        }
        val player = android.widget.VideoView(this)
        box.addView(player, android.widget.FrameLayout.LayoutParams(match, match, Gravity.CENTER))

        // Clip name + time along the top.
        val title = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
            setBackgroundColor(Color.argb(120, 0, 0, 0))
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            text = clipLabel(f, f.parentFile?.name == "saved")
        }
        box.addView(title, android.widget.FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.START)
            .apply { setMargins(dp(12f), dp(12f), 0, 0) })

        // Controls: position bar, then big buttons.
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(150, 0, 0, 0))
        }
        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(4f), dp(12f), 0)
        }
        val timeText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            text = "0:00 / 0:00"
        }
        val seek = android.widget.SeekBar(this).apply {
            setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser) { player.seekTo(p); timeText.text = mmss(p) + " / " + mmss(player.duration.coerceAtLeast(0)) }
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
            })
        }
        seekRow.addView(seek, LinearLayout.LayoutParams(0, dp(48f), 1f))
        seekRow.addView(timeText)
        controls.addView(seekRow)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        lateinit var playPause: Button
        fun showPlaying() { playPause.text = if (player.isPlaying) "⏸ Pause" else "▶ Play" }
        val back = button("⏪ 10s") {
            player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0))
        }
        playPause = button("⏸ Pause") {
            if (player.isPlaying) player.pause() else player.start()
            showPlaying()
        }
        val fwd = button("10s ⏩") {
            val d = player.duration
            player.seekTo(if (d > 0) (player.currentPosition + 10_000).coerceAtMost(d - 500) else player.currentPosition + 10_000)
        }
        val close = button("Close") { hideClip() }
        val del = button("\uD83D\uDDD1 Delete") {
            player.pause(); showPlaying()
            askDeleteCode("Delete this clip?") { deleteClip(f); hideClip() }
        }
        for (b in listOf(back, playPause, fwd, del, close)) {
            b.textSize = 22f
            buttons.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                setMargins(dp(6f), dp(4f), dp(6f), dp(6f))
            })
        }
        controls.addView(buttons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(BAR_DP)))
        box.addView(controls, android.widget.FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM))

        screenFrame.addView(box, android.widget.FrameLayout.LayoutParams(match, match))
        clipView = box
        clipPlayer = player

        // Keep the bar and time moving while it plays.
        val ticker = object : Runnable {
            override fun run() {
                if (clipPlayer !== player) return
                val d = player.duration
                if (d > 0) { seek.max = d; seek.progress = player.currentPosition }
                timeText.text = mmss(player.currentPosition) + " / " + mmss(d.coerceAtLeast(0))
                showPlaying()
                uiHandler.postDelayed(this, 250)
            }
        }
        player.setOnPreparedListener { mp ->
            mp.isLooping = false
            seek.max = mp.duration
            player.start()
            showPlaying()
            uiHandler.post(ticker)
        }
        // At the end, stay on the last frame so it can be wound back – Close goes back.
        player.setOnCompletionListener { showPlaying() }
        player.setOnErrorListener { _, _, _ -> statusText.text = "Couldn't play that clip"; hideClip(); true }
        player.setVideoPath(f.absolutePath)
    }

    private fun hideClip() {
        try { clipPlayer?.stopPlayback() } catch (_: Exception) {}
        clipPlayer = null
        clipView?.let { screenFrame.removeView(it) }
        clipView = null
        if (camPage != null) DashCam.previewWanted = true
    }

    /** Deleting clips needs the code (only its fingerprint is kept here, not the code itself). */
    private fun askDeleteCode(title: String, then: () -> Unit) {
        val box = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "Passcode"
            textSize = 26f
            gravity = Gravity.CENTER
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("Delete") { _, _ ->
                val hash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(box.text.toString().trim().toByteArray())
                    .joinToString("") { String.format("%02x", it) }
                if (hash == DELETE_CODE_SHA256) then()
                else { statusText.text = "Wrong passcode – nothing deleted"; buzz(0, 600) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun deleteClip(f: java.io.File, quiet: Boolean = false) {
        // Not the clip that's being recorded right now.
        if (DashCam.recording && f.parentFile?.name == "loop" && f == DashCam.loopFiles(this).lastOrNull()) {
            statusText.text = "That clip is still recording – try again in a few minutes"
            return
        }
        f.delete()
        java.io.File(f.parentFile, f.name.removeSuffix(".mp4") + ".srt").delete()
        if (!quiet) statusText.text = "Clip deleted"
    }

    private fun dashCamSettings() {
        val on = DashCam.isOn(this)
        val flip = DashCam.flipped(this)
        val saved = DashCam.savedFiles(this).size
        AlertDialog.Builder(this)
            .setTitle("Dash cam – " + if (on) DashCam.status else "off")
            .setItems(arrayOf(
                if (on) "Turn dash cam OFF" else "Turn dash cam ON",
                "Picture: " + (if (flip) "turned round" else "normal") + " (tap to flip it the other way up)",
                "Delete saved clips ($saved)",
                "Loop: ${gb(DashCam.loopBytes(this))} of ${gb(DashCam.LOOP_LIMIT_BYTES)} GB, oldest deleted first",
            )) { _, i ->
                when (i) {
                    0 -> setDashCam(!on)
                    1 -> {
                        prefs.edit().putBoolean(DashCam.KEY_FLIP, !flip).apply()
                        DashCam.restart(this)
                        statusText.text = if (!flip) "Dash cam picture flipped round" else "Dash cam picture back to normal"
                    }
                    2 -> {
                        if (saved == 0) { statusText.text = "No saved clips"; return@setItems }
                        askDeleteCode("Delete all $saved saved clips?") {
                            DashCam.savedFiles(this).forEach { deleteClip(it, quiet = true) }
                            statusText.text = "Deleted $saved saved clips"
                        }
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    companion object {
        private const val KEY_RADIO_RESUME = "radioResume"
        /** Height of the bottom button bar – big enough to hit while driving. */
        const val BAR_DP = 80f
        /** Row above the buttons with the clock, speed, battery and temperature. */
        const val INFO_DP = 40f
        const val KM_TO_MI = 0.621371
        const val KEY_ROAD_ALERTS = "roadAlerts"
        /** How long after a press on the temperature to wait for the next one before forgetting it. */
        private const val TEMP_TAP_WAIT_MS = 500L
        const val CLAUDE_PKG = "com.anthropic.claude"
        const val WA_CALL_MIME = "vnd.android.cursor.item/vnd.com.whatsapp.voip.call"
        const val WA_BIZ_CALL_MIME = "vnd.android.cursor.item/vnd.com.whatsapp.w4b.voip.call"
        const val KEY_LAURA_NUMBER = "lauraNumber"
        const val WA_GREEN = 0xFF25D366.toInt()
        const val REQ_CONTACTS = 7341
        const val REQ_CAMERA = 7342
        const val REQ_CAMERA_DASH = 7343
        /** How long the phone can lose charge on the car cable before the warning comes up. */
        const val DRAIN_WARN_MS = 5 * 60_000L
        /** Passcode to delete dash cam clips, stored as its SHA-256 so it isn't readable in the code. */
        const val DELETE_CODE_SHA256 = "0216172ac4c7b0905443f1e7928b8298b2b54e29e76a282e79e18362f14270d0"
        const val KEY_LAURA_ID = "lauraWaDataId"
        const val KEY_LAURA_NAME = "lauraName"
        const val KEY_LAURA_LABEL = "lauraLabel"
        const val CLAUDE_DOWNLOAD = "https://apkcombo.com/claude-by-anthropic/com.anthropic.claude/download/apk"
        /** Miles after the fuel light before the dash tells you to get fuel. Change this to move the warning. */
        const val FUEL_LIGHT_WARN_MILES = 25.0
        val BG = 0xFF0E1116.toInt()
        val TILE = 0xFF1A1F26.toInt()
        val GREEN = 0xFF4CD964.toInt()
    }
}
