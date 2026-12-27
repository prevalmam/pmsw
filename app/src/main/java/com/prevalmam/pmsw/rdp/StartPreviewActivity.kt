package com.prevalmam.pmsw.rdp

import android.app.Activity
import android.app.PendingIntent
import android.hardware.usb.UsbManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.util.Log
import android.content.ActivityNotFoundException
import android.content.res.ColorStateList
import android.content.res.Configuration
import java.util.Locale
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import android.widget.Toast

/** Production onboarding and direct RDP workflow. */
class StartPreviewActivity : Activity() {

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private var stage = 0
    private var pageGeneration=0L
    private var quickStart=false
    private var autoQuickStart=true
    private var detached=false
    private var tapLevel=PreviewTokens.sensitivityDefaultLevel
    private fun settings()=getSharedPreferences("previewSettings",MODE_PRIVATE)
    private fun glassesSerial():String {
        val usb=getSystemService(UsbManager::class.java)
        val device=usb.deviceList.values.firstOrNull{it.vendorId==0x35ca && it.productId==0x1301} ?: return ""
        return try{if(usb.hasPermission(device)) device.serialNumber ?: "" else ""}catch(_:Exception){""}
    }
    // A per-install random salt avoids storing a hardware serial or a globally
    // correlatable identifier. Migrate the old preference before any use.
    private fun deviceIdentity(serial:String):String {
        if(serial.isBlank()) return ""
        val prefs=settings()
        val salt=prefs.getString("device_identity_salt",null) ?: ByteArray(32).also {
            java.security.SecureRandom().nextBytes(it)
        }.joinToString(""){"%02x".format(it.toInt() and 255)}.also {
            prefs.edit().putString("device_identity_salt",it).commit()
        }
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest((salt+":"+serial).toByteArray(Charsets.UTF_8))
            .joinToString(""){"%02x".format(it.toInt() and 255)}
    }
    private fun migrateLegacyIdentity() {
        val prefs=settings()
        if(prefs.contains("wizard_device_serial")) {
            val serial=prefs.getString("wizard_device_serial","").orEmpty()
            prefs.edit().putString("wizard_device_hash",deviceIdentity(serial))
                .remove("wizard_device_serial").commit()
        }
        // The calibration diagnostic never reads the old device serial.
        getSharedPreferences("previewCalibration",MODE_PRIVATE).edit()
            .remove("device_serial").apply()
    }
    private fun rememberCompletedSetup() {
        val serial=glassesSerial()
        settings().edit().putBoolean("wizard_completed",true)
            .putString("wizard_device_hash",deviceIdentity(serial))
            .putString("wizard_bias",calibrationBias.toString())
            .putInt("wizard_tap_level_7",guide?.tapSensitivity ?: tapLevel).apply()
    }
    private fun restoreCompletedSetup():Boolean {
        if(!settings().getBoolean("wizard_completed",false))return false
        val serial=glassesSerial()
        if(serial.isBlank() || deviceIdentity(serial)!=settings().getString("wizard_device_hash",""))return false
        val bias=settings().getString("wizard_bias",null)?.toDoubleOrNull() ?: return false
        if(!bias.isFinite() || kotlin.math.abs(bias)>.2)return false
        calibrationBias=bias
                val prefs=settings()
        tapLevel=if(prefs.contains("wizard_tap_level_7"))
            prefs.getInt("wizard_tap_level_7",PreviewTokens.sensitivityDefaultLevel).coerceIn(1,PreviewTokens.sensitivityLevelCount)
        else (prefs.getInt("wizard_tap_level",3).coerceIn(1,5)+1)
        return true
    }
    private val calibrationRunner = CalibrationRunner()
    private var guide: GuidedPoseCheck? = null
    private var guidePaused = false
    private var loginPresentation: android.app.Presentation? = null
    private var loginPoseLayout: LoginPoseLayout? = null
    private var loginMouseCaptured=false
    private var remoteRunning=false
    private var remoteStopping=false
    private var cancelPendingLogin:(()->Unit)?=null
    private var remoteReady=false
    private var remoteKeys=false

    private var phoneWorkShade: PhoneWorkShade?=null
    private var restoreRemoteCapture:(()->Unit)?=null
    private var activityResumed=false
    private var activityStopped=false
    // Autofill and transient system activities may briefly cover the phone.
    // A truly backgrounded app will disconnect after this bounded grace period.
    private val stopInBackground=Runnable {
        if(activityStopped) {
            stopRemote()
            cancelPendingLogin?.invoke()
            if(stage==4){guide?.loginPoseListener=null;guide?.close()}
            dismissLoginPresentation()
        }
    }

    // Only local touchscreen input wakes the phone; remote keyboard/mouse input
    // continues to the existing RDP capture path without restarting the timer.
    override fun dispatchTouchEvent(event:android.view.MotionEvent):Boolean {
        if(phoneWorkShade?.onTouch(event)==true) return true
        return super.dispatchTouchEvent(event)
    }

    private fun keyboardCapture(enabled:Boolean) {
        if(android.os.Build.VERSION.SDK_INT<36 ||
            checkSelfPermission("android.permission.CAPTURE_KEYBOARD")!=android.content.pm.PackageManager.PERMISSION_GRANTED) return
        try {
            val attrs=window.attributes
            WindowManager.LayoutParams::class.java.getMethod("setKeyboardCaptureEnabled",java.lang.Boolean.TYPE).invoke(attrs,enabled)
            window.attributes=attrs
        } catch(_:Exception) { }
    }
    private fun setRemoteKeys(enabled:Boolean) {
        if(remoteKeys && !enabled) DirectRdp.releaseKeys()
        remoteKeys=enabled
        keyboardCapture(enabled && activityResumed && hasWindowFocus())
    }
    private fun stopRemote() {
        phoneWorkShade?.setActive(false)
        if(!remoteRunning || remoteStopping) return
        remoteStopping=true
        setRemoteKeys(false)
        DirectRdp.releaseMouse()
        DirectRdp.abort()
    }
    override fun onWindowFocusChanged(hasFocus:Boolean) {
        super.onWindowFocusChanged(hasFocus)
        phoneWorkShade?.setActive(hasFocus && activityResumed && remoteReady && remoteRunning && !remoteStopping)
        if(remoteRunning && !hasFocus) {
            DirectRdp.releaseKeys();DirectRdp.releaseMouse();keyboardCapture(false)
        } else if(remoteReady && remoteKeys && hasFocus && activityResumed) {
            keyboardCapture(true)
            restoreRemoteCapture?.invoke()
        }
    }
    private var loginCaptureChanged: ((Boolean)->Unit)?=null
    private var calibrationBias = 0.0
    private var cancelCalibrationUi: (() -> Unit)? = null
    private var language = "en"
    private val handler = Handler(Looper.getMainLooper())
    private var refreshHardware: (() -> Unit)? = null
    private fun glassesPresent(): Boolean {
        val usb=getSystemService(UsbManager::class.java)
        return usb.deviceList.values.any { it.vendorId==0x35ca && it.productId==0x1301 && usb.hasPermission(it) } &&
            getSystemService(DisplayManager::class.java).getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
                .any { it.isValid && it.name.contains("VITURE",true) }
    }
    private fun dismissLoginPresentation() {
        val old=loginPresentation
        loginPresentation=null
        loginPoseLayout=null
        old?.setOnDismissListener(null)
        try { old?.dismiss() } catch (e: IllegalArgumentException) {
            Log.w("PMSW","LOGIN display already removed",e)
        }
    }
    // USB and display removal can arrive in either order. The first event wins;
    // later events see stage 1, and no new RDP/SDK worker starts during teardown.
    private fun onGlassesLost(reason:String) {
        if(stage !in 2..4 || isDestroyed || isFinishing) return
        Log.i("PMSW","GLASSES detached stage=$stage reason=$reason")
        detached=true
        guidePaused=false
        autoQuickStart=false
        quickStart=settings().getBoolean("wizard_completed",false)
        stopRemote()
        cancelPendingLogin?.invoke()
        cancelCalibrationUi?.invoke()
        guide?.loginPoseListener=null
        guide?.close()
        if(window.decorView.hasPointerCapture())window.decorView.releasePointerCapture()
        loginMouseCaptured=false
        dismissLoginPresentation()
        showPage(1)
    }
    private val usbReceiver=object:BroadcastReceiver() {
        override fun onReceive(context:Context?,intent:Intent?) {
            if(intent?.action!=UsbManager.ACTION_USB_DEVICE_DETACHED)return
            @Suppress("DEPRECATION")
            val device=intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            if(device?.vendorId==0x35ca && device.productId==0x1301)onGlassesLost("usb")
        }
    }
    private val displayListener=object:DisplayManager.DisplayListener {
        override fun onDisplayAdded(id:Int) {}
        override fun onDisplayChanged(id:Int) {}
        override fun onDisplayRemoved(id:Int) {
            if(stage in 2..4 && !glassesPresent())onGlassesLost("display")
        }
    }
    private val tick = object : Runnable {
        override fun run() {
            if(stage in 2..4 && !glassesPresent())onGlassesLost("poll")
            refreshHardware?.invoke()
            handler.postDelayed(this, 500)
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed=true
        activityStopped=false
        handler.removeCallbacks(stopInBackground)
        handler.removeCallbacks(tick)
        handler.post(tick)
        if(stage in 2..4 && !glassesPresent()) { onGlassesLost("resume"); return }
        if (guidePaused && stage == 3) { guidePaused=false; showPage(3) }
        if (stage == 4) guide?.resumeLogin()
        if(remoteReady && remoteKeys && hasWindowFocus()) {
            keyboardCapture(true)
            restoreRemoteCapture?.invoke()
        }
        phoneWorkShade?.setActive(hasWindowFocus() && remoteReady && !remoteStopping)
    }

    override fun onPause() {
        activityResumed=false
        phoneWorkShade?.setActive(false)
        if(remoteRunning) {
            DirectRdp.releaseKeys();DirectRdp.releaseMouse()
        }
        keyboardCapture(false)
        cancelCalibrationUi?.invoke()
        if(stage==3){guidePaused=true;guide?.close()}
        if(loginMouseCaptured) window.decorView.releasePointerCapture()
        // Keep the stage-4 presentation and pose worker alive through Autofill.
        // Do not abort the authenticated session merely because focus was lost.
        super.onPause()
    }

    override fun onStop() {
        activityStopped=true
        handler.removeCallbacks(tick)
        handler.removeCallbacks(stopInBackground)
        handler.postDelayed(stopInBackground,10_000L)
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        handler.removeCallbacks(stopInBackground)
        unregisterReceiver(usbReceiver)
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        stopRemote()
        cancelPendingLogin?.invoke()
        cancelCalibrationUi?.invoke()
        guide?.loginPoseListener=null
        guide?.close()
        dismissLoginPresentation()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("previewStage", stage)
        super.onSaveInstanceState(outState)
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if(remoteReady && remoteKeys && activityResumed && hasWindowFocus() &&
            event.device?.isVirtual==false && event.isFromSource(android.view.InputDevice.SOURCE_KEYBOARD)) {
            if(event.keyCode==android.view.KeyEvent.KEYCODE_Z && event.isCtrlPressed && event.isAltPressed && event.isShiftPressed) {
                if(event.action==android.view.KeyEvent.ACTION_DOWN && event.repeatCount==0) {
                    setRemoteKeys(false);window.decorView.releasePointerCapture()
                }
                return true
            }
            val code=directKeyScanCode(event.scanCode)
            if(code!=0 && (event.action==android.view.KeyEvent.ACTION_DOWN || event.action==android.view.KeyEvent.ACTION_UP)) {
                DirectRdp.sendKey(code,event.action==android.view.KeyEvent.ACTION_DOWN,event.repeatCount>0)
                return true
            }
        }
        if (stage == 4 && event.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onBackPressed() {
        if(remoteRunning) {stopRemote();return}
        if(stage==4) {finish();return}
        if (stage > 0) showPage(stage - 1) else super.onBackPressed()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        migrateLegacyIdentity()
        window.statusBarColor = PreviewTokens.white
        window.navigationBarColor = PreviewTokens.white
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR

        val defaultLanguage = if (resources.configuration.locales[0].language == "ja") "ja" else "en"
        language = getSharedPreferences("previewSettings", MODE_PRIVATE)
            .getString("language", defaultLanguage) ?: defaultLanguage
        val restoredStage=savedInstanceState?.getInt("previewStage") ?: 0
        quickStart=settings().getBoolean("wizard_completed",false)
        // A completed wizard starts with a real hardware check; no stale USB
        // permission or pose is assumed on a fresh process.
        showPage(if(quickStart) 1 else if(restoredStage==4 || (restoredStage>=2 && !glassesPresent())) 1 else restoredStage)
        registerReceiver(usbReceiver,IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED))
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener,handler)
    }

    private fun showLicenses(localized:Context) {
        val entries=mutableListOf<Pair<String,String>>()
        for(dir in listOf("third-party","viture")) {
            for(name in assets.list(dir).orEmpty().sorted()) {
                try {
                    val text=assets.open("$dir/$name").bufferedReader(Charsets.UTF_8).use{it.readText()}
                    entries.add("$dir/$name" to text)
                } catch(_:Exception) { }
            }
        }
        val builder=android.app.AlertDialog.Builder(this)
            .setTitle(localized.getString(R.string.preview_licenses))
            .setNegativeButton(android.R.string.cancel,null)
        if(entries.isEmpty()) builder.setMessage(localized.getString(R.string.preview_no_licenses))
        else builder.setItems(entries.map{it.first}.toTypedArray()){_,i->
            val text=TextView(this).apply{
                setPadding(dp(16),dp(8),dp(16),dp(8))
                setTextIsSelectable(true)
                this.text=entries[i].second
            }
            val scroll=ScrollView(this).apply{addView(text)}
            android.app.AlertDialog.Builder(this).setTitle(entries[i].first)
                .setView(scroll).setPositiveButton(android.R.string.ok,null).show()
        }
        builder.show()
    }

    private fun showPage(page: Int) {
        phoneWorkShade?.setActive(false)
        phoneWorkShade=null
        val pageId=++pageGeneration
        cancelPendingLogin?.invoke()
        cancelCalibrationUi?.invoke()
        if(loginMouseCaptured) window.decorView.releasePointerCapture()
        loginMouseCaptured=false;loginPoseLayout=null;loginCaptureChanged=null;restoreRemoteCapture=null
        dismissLoginPresentation()
        val previousGuide = guide
        val transferred=page==4 && previousGuide?.handoffToLogin()==true
        if(!transferred) {
            previousGuide?.loginPoseListener=null
            previousGuide?.close()
        }
        stage = page
        refreshHardware = null
        val config = resources.configuration
        val locale = Locale.forLanguageTag(language)
        val localized = createConfigurationContext(Configuration(config).apply { setLocale(locale) })
        fun tr(id: Int) = localized.getString(id)
        if(stage==4 && !transferred) {
            guide=GuidedPoseCheck(this,localized,calibrationBias,
                {calibrationRunner.isIdle() && previousGuide?.busy()!=true},{},tapLevel)
            guide?.startLogin()
        }
        // Width bands change margins, never the user's accessibility font scale.
        val horizontal = if (config.screenWidthDp >= 360) PreviewTokens.space32 else PreviewTokens.space16
        val compact = config.screenHeightDp < 480
        val sectionGap = if (compact) PreviewTokens.space16 else PreviewTokens.space32

        val scroll = object:ScrollView(this) {
            override fun dispatchCapturedPointerEvent(event:android.view.MotionEvent):Boolean {
                if(stage==4 && loginMouseCaptured && loginPoseLayout?.capturedMouse(event)==true) return true
                return super.dispatchCapturedPointerEvent(event)
            }
            override fun onPointerCaptureChange(hasCapture:Boolean) {
                super.onPointerCaptureChange(hasCapture)
                loginMouseCaptured=hasCapture
                loginPoseLayout?.setMouseCapture(hasCapture)
                loginCaptureChanged?.invoke(hasCapture)
            }
        }.apply {
            isFillViewport = true
            setBackgroundColor(PreviewTokens.white)
        }
        val outer = FrameLayout(this)
        scroll.addView(outer, FrameLayout.LayoutParams(-1, -2))
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(horizontal), dp(sectionGap), dp(horizontal), dp(sectionGap))
        }
        val bodyWidth = if (config.screenWidthDp >= 600) dp(PreviewTokens.maxContent + horizontal * 2) else -1
        outer.addView(body, FrameLayout.LayoutParams(bodyWidth, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        fun label(value: String, size: Float, color: Int = PreviewTokens.ink, bold: Boolean = false): TextView =
            TextView(this).apply {
                text = value
                textLocale = locale
                textSize = size
                setTextColor(color)
                typeface = Typeface.create(PreviewTokens.bodyTypeface, if (bold) Typeface.BOLD else Typeface.NORMAL)
                setLineSpacing(dp(PreviewTokens.space4).toFloat(), 1f)
                gravity = Gravity.START
            }
        fun gap(value: Int) = body.addView(View(this), LinearLayout.LayoutParams(1, dp(value)))
        fun add(view: View) = body.addView(view, LinearLayout.LayoutParams(-1, -2))
        fun button(value: String, primary: Boolean, action: () -> Unit): Button =
            Button(this).apply {
                text = value
                textLocale = locale
                isAllCaps = false
                textSize = PreviewTokens.medium
                typeface = Typeface.create(PreviewTokens.bodyTypeface, if (primary) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (primary) PreviewTokens.white else PreviewTokens.ink)
                minimumHeight = dp(PreviewTokens.controlHeight)
                minHeight = dp(PreviewTokens.controlHeight)
                setPadding(dp(PreviewTokens.space16), dp(PreviewTokens.space8), dp(PreviewTokens.space16), dp(PreviewTokens.space8))
                background = RippleDrawable(
                    ColorStateList.valueOf(PreviewTokens.gray),
                    GradientDrawable().apply {
                        setColor(if (primary) PreviewTokens.ink else PreviewTokens.white)
                        cornerRadius = dp(PreviewTokens.radius).toFloat()
                        setStroke(dp(1), PreviewTokens.ink)
                    }, null)
                setOnClickListener { action() }
            }


        if (stage == 0) {
            val languageRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            fun languageButton(code: String, name: String) = button(name, language == code) {
                language = code
                getSharedPreferences("previewSettings", MODE_PRIVATE).edit().putString("language", code).apply()
                showPage(0)
            }.apply {
                isSelected = language == code
                textLocale = Locale.forLanguageTag(code)
            }
            languageRow.addView(languageButton("ja", "日本語"), LinearLayout.LayoutParams(0, -2, 1f))
            languageRow.addView(View(this), LinearLayout.LayoutParams(dp(PreviewTokens.space8), 1))
            languageRow.addView(languageButton("en", "English"), LinearLayout.LayoutParams(0, -2, 1f))
            add(languageRow)
            gap(sectionGap)
        add(label(tr(R.string.preview_intro_title), PreviewTokens.large, bold = true))
        gap(PreviewTokens.space16)
        add(label(tr(R.string.preview_intro_body), PreviewTokens.medium))
        gap(PreviewTokens.space16)
        add(label(tr(R.string.preview_intro_note), PreviewTokens.medium, PreviewTokens.gray))
        gap(sectionGap)
        add(button(tr(R.string.preview_play), false) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=com.microsoft.rdc.androidx")))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, tr(R.string.preview_play_error), Toast.LENGTH_SHORT).show()
            }
        })
        gap(PreviewTokens.space8)
        add(button(tr(R.string.preview_begin), true) {
            showPage(1)
        })
        gap(PreviewTokens.space8)
        add(label(tr(R.string.preview_licenses),PreviewTokens.small,PreviewTokens.gray).apply {
            setPadding(0,dp(PreviewTokens.space8),0,dp(PreviewTokens.space8))
            setOnClickListener{showLicenses(localized)}
            isFocusable=true
        })
        } else if (stage == 1) {
            add(label(tr(R.string.preview_glasses_title), PreviewTokens.large, bold = true))
            gap(PreviewTokens.space16)
            add(label(tr(if(detached) R.string.preview_glasses_detached else R.string.preview_glasses_body), PreviewTokens.medium))
            gap(sectionGap)
            val usb = getSystemService(UsbManager::class.java)
            val displays = getSystemService(DisplayManager::class.java)

            fun statusRow(name: String): TextView {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(PreviewTokens.controlHeight)
                    setPadding(0, dp(PreviewTokens.space8), 0, dp(PreviewTokens.space8))
                }
                row.addView(label(name, PreviewTokens.medium), LinearLayout.LayoutParams(0, -2, 1f))
                val state = label(tr(R.string.preview_waiting), PreviewTokens.medium, PreviewTokens.gray, true).apply {
                    gravity = Gravity.END
                    setPadding(dp(PreviewTokens.space8), dp(PreviewTokens.space4), dp(PreviewTokens.space8), dp(PreviewTokens.space4))
                }
                val stateParams = LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = dp(PreviewTokens.space8)
                }
                row.addView(state, stateParams)
                add(row)
                add(View(this).apply {
                    setBackgroundColor(PreviewTokens.gray)
                    layoutParams = LinearLayout.LayoutParams(-1, dp(1))
                })
                // The add helper uses wrap-content so provide an explicit one-dp height.
                body.getChildAt(body.childCount - 1).layoutParams = LinearLayout.LayoutParams(-1, dp(1))
                return state
            }

            val usbState = statusRow(tr(R.string.preview_usb))
            val permissionState = statusRow(tr(R.string.preview_permission))
            val displayState = statusRow(tr(R.string.preview_display))
            gap(sectionGap)
            val authorize = button(tr(R.string.preview_authorize), false) {
                val device = usb.deviceList.values.firstOrNull { it.vendorId == 0x35ca && it.productId == 0x1301 }
                if (device != null && !usb.hasPermission(device)) {
                    usb.requestPermission(device, PendingIntent.getBroadcast(
                        this, 0, Intent(packageName + ".USB_PERMISSION").setPackage(packageName),
                        PendingIntent.FLAG_IMMUTABLE))
                }
            }
            add(authorize)
            gap(PreviewTokens.space8)
            val next = button(tr(R.string.preview_next), true) {
                if(!glassesPresent() || remoteRunning || LivePose.busy() || !calibrationRunner.isIdle()) return@button
                detached=false
                if(quickStart && restoreCompletedSetup()) {quickStart=false;showPage(4)}
                else {quickStart=false;showPage(2)}
            }
            add(next)
            gap(PreviewTokens.space8)
            add(label(tr(R.string.preview_licenses),PreviewTokens.small,PreviewTokens.gray).apply{
                setPadding(0,dp(8),0,dp(8));isFocusable=true
                setOnClickListener{showLicenses(localized)}
            })
            fun setStatus(view: TextView, ok: Boolean, waiting: Int) {
                view.text = if (ok) tr(R.string.preview_confirmed) else tr(waiting)
                val attention = !ok && waiting != R.string.preview_waiting
                view.setTextColor(if (ok) PreviewTokens.ink else if (attention) PreviewTokens.white else PreviewTokens.gray)
                view.background = if (attention) GradientDrawable().apply {
                    setColor(PreviewTokens.orange)
                    cornerRadius = dp(PreviewTokens.radius).toFloat()
                } else null
            }
            fun setEnabled(view: Button, enabled: Boolean, primary: Boolean) {
                if (view.isEnabled == enabled && view.tag != null) return
                view.tag = true
                view.isEnabled = enabled
                view.setTextColor(if (!enabled) PreviewTokens.gray else if (primary) PreviewTokens.white else PreviewTokens.ink)
                view.background = RippleDrawable(
                    ColorStateList.valueOf(PreviewTokens.gray),
                    GradientDrawable().apply {
                        setColor(if (enabled && primary) PreviewTokens.ink else PreviewTokens.white)
                        cornerRadius = dp(PreviewTokens.radius).toFloat()
                        setStroke(dp(1), if (enabled) PreviewTokens.ink else PreviewTokens.gray)
                    }, null)
            }
            refreshHardware = {
                val d = usb.deviceList.values.firstOrNull { it.vendorId == 0x35ca && it.productId == 0x1301 }
                val allowed = d != null && usb.hasPermission(d)
                val external = displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
                    .any { it.isValid && it.name.contains("VITURE", true) }
                setStatus(usbState, d != null, R.string.preview_not_detected)
                setStatus(permissionState, allowed, if (d == null) R.string.preview_waiting else R.string.preview_not_allowed)
                setStatus(displayState, external, R.string.preview_not_detected)
                setEnabled(authorize, d != null && !allowed, false)
                val stopped=!remoteRunning && !LivePose.busy() && calibrationRunner.isIdle()
                val ready=allowed && external && stopped
                setEnabled(next, ready, true)
                if(autoQuickStart && quickStart && ready && restoreCompletedSetup()) {
                    quickStart=false
                    handler.post { if(stage==1 && glassesPresent() && !remoteRunning && !LivePose.busy()) showPage(4) }
                }
            }
            refreshHardware?.invoke()
        } else if(stage == 2) {
            add(label(tr(R.string.preview_calibration_title), PreviewTokens.large, bold = true))
            gap(PreviewTokens.space16)
            add(label(tr(R.string.preview_calibration_body), PreviewTokens.medium))
            gap(sectionGap)
            val graphBlock = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            val graph = CalibrationPreviewGraph(this).apply {
                contentDescription = tr(R.string.preview_graph_accessible)
            }
            val progress = label("", PreviewTokens.medium, bold = true)
            val actions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            fun legendLine(text: String,color: Int,style: Int):View {
                val row=LinearLayout(this).apply {
                    orientation=LinearLayout.HORIZONTAL
                    gravity=Gravity.CENTER_VERTICAL
                }
                row.addView(CalibrationLegendSwatch(this,color,style),LinearLayout.LayoutParams(dp(PreviewTokens.space32),dp(PreviewTokens.space16)))
                val params=LinearLayout.LayoutParams(0,-2,1f).apply{marginStart=dp(PreviewTokens.space8)}
                row.addView(label(text,PreviewTokens.small),params)
                graphBlock.addView(row)
                return row
            }
            legendLine(tr(R.string.preview_graph_raw),PreviewTokens.ink,0)
            val fitLegend=legendLine(tr(R.string.preview_graph_fit),PreviewTokens.red,1)
            val correctedLegend=legendLine(tr(R.string.preview_graph_corrected),PreviewTokens.orange,2)
            fun showDerivedLegends(show:Boolean){
                val visibility=if(show) View.VISIBLE else View.INVISIBLE
                fitLegend.visibility=visibility
                correctedLegend.visibility=visibility
            }
            showDerivedLegends(false)
            graphBlock.addView(View(this),LinearLayout.LayoutParams(1,dp(PreviewTokens.space8)))
            graphBlock.addView(graph, LinearLayout.LayoutParams(-1, dp(PreviewTokens.graphHeight)))
            graphBlock.addView(label("Fig. 1. Yaw drift during calibration.", PreviewTokens.small).apply{
                gravity=Gravity.CENTER
                textLocale=Locale.ENGLISH
            })
            graphBlock.addView(View(this),LinearLayout.LayoutParams(1,dp(PreviewTokens.space16)))
            graphBlock.addView(label(tr(R.string.preview_results_heading),PreviewTokens.medium,bold=true))
            graphBlock.addView(View(this),LinearLayout.LayoutParams(1,dp(PreviewTokens.space8)))
            graphBlock.addView(progress)
            val metrics=TableLayout(this).apply{
                visibility=View.GONE
                setColumnShrinkable(0,true)
            }
            fun tableRow():TableRow = TableRow(this).apply{
                gravity=Gravity.CENTER_VERTICAL
                isBaselineAligned=true
                minimumHeight=dp(PreviewTokens.metricHeight)
                setPadding(0,dp(PreviewTokens.space4),0,dp(PreviewTokens.space4))
            }
            fun tableCell(value:String, alignment:Int, bold:Boolean=false):TextView =
                label(value,PreviewTokens.medium,bold=bold).apply{
                    includeFontPadding=false
                    gravity=alignment or Gravity.CENTER_VERTICAL
                }
            val header=tableRow()
            header.addView(tableCell(tr(R.string.preview_result_item),Gravity.START,true),
                TableRow.LayoutParams(-2,-2))
            header.addView(tableCell(tr(R.string.preview_result_value),Gravity.END,true),
                TableRow.LayoutParams(-2,-2).apply{marginStart=dp(PreviewTokens.space16)})
            header.addView(tableCell(tr(R.string.preview_result_unit),Gravity.CENTER,true),
                TableRow.LayoutParams(-2,-2).apply{marginStart=dp(PreviewTokens.space16)})
            metrics.addView(View(this).apply{setBackgroundColor(PreviewTokens.ink)},
                TableLayout.LayoutParams(-1,dp(PreviewTokens.tableOuterRuleWidth)))
            metrics.addView(header)
            metrics.addView(View(this).apply{setBackgroundColor(PreviewTokens.gray)},
                TableLayout.LayoutParams(-1,dp(PreviewTokens.tableRuleWidth)))
            fun metric(name:String,unit:String):TextView {
                val row=tableRow()
                row.addView(tableCell(name,Gravity.START),TableRow.LayoutParams(-2,-2))
                val value=tableCell("—",Gravity.START).apply{
                    typeface=Typeface.create(PreviewTokens.monoTypeface,Typeface.NORMAL)
                }
                val columnWidth=kotlin.math.ceil(value.paint.measureText("0000000000").toDouble()).toInt()
                row.addView(value,TableRow.LayoutParams(columnWidth,-2).apply{marginStart=dp(PreviewTokens.space16)})
                row.addView(tableCell(unit,Gravity.CENTER),
                    TableRow.LayoutParams(-2,-2).apply{marginStart=dp(PreviewTokens.space16)})
                metrics.addView(row)
                return value
            }
            val driftValue=metric(tr(R.string.preview_result_drift),"[deg/s]")
            val rollValue=metric(tr(R.string.preview_result_roll),"[deg]")
            val pitchValue=metric(tr(R.string.preview_result_pitch),"[deg]")
            metrics.addView(View(this).apply{setBackgroundColor(PreviewTokens.ink)},
                TableLayout.LayoutParams(-1,dp(PreviewTokens.tableOuterRuleWidth)))
            // Size each column from its actual text and declared value width, not the screen.
            val columns=IntArray(3)
            val unconstrained=View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED)
            for(i in 0 until metrics.childCount){
                val row=metrics.getChildAt(i) as? TableRow ?: continue
                for(c in 0 until row.childCount){
                    val cell=row.getChildAt(c)
                    val lp=cell.layoutParams as TableRow.LayoutParams
                    cell.measure(unconstrained,unconstrained)
                    val width=maxOf(lp.width,cell.measuredWidth)+lp.marginStart+lp.marginEnd
                    columns[c]=maxOf(columns[c],width)
                }
            }
            val available=dp(if(config.screenWidthDp>=600) PreviewTokens.maxContent
                else (config.screenWidthDp-horizontal*2).coerceAtLeast(1))
            val naturalWidth=columns.sum()
            graphBlock.addView(metrics,LinearLayout.LayoutParams(minOf(naturalWidth,available),-2).apply{
                gravity=Gravity.CENTER_HORIZONTAL
            })
            graphBlock.addView(View(this),LinearLayout.LayoutParams(1,dp(PreviewTokens.space16)))
            graphBlock.addView(actions)

            val usb = getSystemService(UsbManager::class.java)
            var selected: android.hardware.usb.UsbDevice? = null
            lateinit var startButton: Button
            fun actionButton(text: String, primary: Boolean, callback: () -> Unit) {
                if(actions.childCount > 0) actions.addView(View(this),LinearLayout.LayoutParams(1,dp(PreviewTokens.space8)))
                actions.addView(button(text,primary,callback),LinearLayout.LayoutParams(-1,-2))
            }
            fun failureText(reason: CalibrationAnalysis.Failure): String =
                tr(when(reason) {
                    CalibrationAnalysis.Failure.NO_DATA -> R.string.preview_cal_no_data
                    CalibrationAnalysis.Failure.DATA_QUALITY -> R.string.preview_cal_quality
                    CalibrationAnalysis.Failure.MOVEMENT -> R.string.preview_cal_moved
                    CalibrationAnalysis.Failure.EXCESS_DRIFT -> R.string.preview_cal_drift
                    CalibrationAnalysis.Failure.NONLINEAR -> R.string.preview_cal_nonlinear
                    CalibrationAnalysis.Failure.USB_UNAVAILABLE -> R.string.preview_cal_usb
                    CalibrationAnalysis.Failure.SDK_FAILURE -> R.string.preview_cal_sdk
                    CalibrationAnalysis.Failure.BUSY -> R.string.preview_cal_busy
                    CalibrationAnalysis.Failure.CANCELLED -> R.string.preview_cal_cancelled
                    else -> R.string.preview_cal_sdk
                })
            fun setRunning(running: Boolean) {
                startButton.isEnabled = !running
                startButton.setTextColor(if(running) PreviewTokens.gray else PreviewTokens.white)
                startButton.background = RippleDrawable(ColorStateList.valueOf(PreviewTokens.gray),
                    GradientDrawable().apply {
                        setColor(if(running) PreviewTokens.white else PreviewTokens.ink)
                        setStroke(dp(1),if(running) PreviewTokens.gray else PreviewTokens.ink)
                        cornerRadius=dp(PreviewTokens.radius).toFloat()
                    }, null)
                if(running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            fun continuePreview() {
                showPage(3)
            }
            fun renderResult(outcome: CalibrationAnalysis.Result, samples: List<CalibrationAnalysis.Point>) {
                cancelCalibrationUi = null
                setRunning(false)
                startButton.text = tr(R.string.preview_cal_retry)
                graph.update(samples,outcome)
                showDerivedLegends(outcome.ok())
                actions.removeAllViews()
                val windowSamples = samples.filter{it.seconds>=20.0}
                if(windowSamples.isNotEmpty()) {
                    val roll=windowSamples.maxOf{it.roll}-windowSamples.minOf{it.roll}
                    val pitch=windowSamples.maxOf{it.pitch}-windowSamples.minOf{it.pitch}
                    rollValue.text=String.format(Locale.ROOT,"%8.3f  ",roll)
                    pitchValue.text=String.format(Locale.ROOT,"%8.3f  ",pitch)
                }
                metrics.visibility=View.VISIBLE
                if(outcome.ok()){
                    progress.setTextColor(PreviewTokens.ink)
                    progress.text=tr(R.string.preview_results_pass)
                    driftValue.text=String.format(Locale.ROOT,"%+10.5f",outcome.slope)
                    val projection=kotlin.math.cos(Math.toRadians(calibrationRunner.absoluteRoll)) *
                        kotlin.math.cos(Math.toRadians(calibrationRunner.absolutePitch))
                    calibrationBias=if(projection.isFinite() && kotlin.math.abs(projection)>.5)
                        (outcome.slope/projection).coerceIn(-.2,.2) else 0.0
                    android.util.Log.i("PMSW","GUIDE provisional bias=$calibrationBias")
                    // Save the measured coefficient only after passing all checks.
                    // This is private preview state and is not consumed by the working RDP app.
                    getSharedPreferences("previewCalibration",MODE_PRIVATE).edit()
                        .putString("yaw_deg_per_second",outcome.slope.toString())
                        .putLong("measured_at",System.currentTimeMillis())
                        .apply()
                    actionButton(tr(R.string.preview_next),true){continuePreview()}
                }else{
                    progress.setTextColor(PreviewTokens.orange)
                    progress.text=localized.getString(R.string.preview_cal_fail,failureText(outcome.reason))
                    actionButton(tr(R.string.preview_cal_issue),false){
                        // The link opens a draft only. No serial, address, account or log is transmitted.
                        val uri=Uri.parse("https://github.com/prevalmam/pmsw/issues/new")
                            .buildUpon().appendQueryParameter("title","Calibration failed: ${outcome.reason}")
                            .appendQueryParameter("body","PMSW ${BuildConfig.VERSION_NAME}\nGlasses: VITURE Pro 2\nFailure: ${outcome.reason}\nSamples: ${outcome.count}\n\nWhat happened?\n")
                            .build()
                        try{startActivity(Intent(Intent.ACTION_VIEW,uri))}
                        catch(_:ActivityNotFoundException){Toast.makeText(this,tr(R.string.preview_cal_issue_error),Toast.LENGTH_SHORT).show()}
                    }
                    actionButton(tr(R.string.preview_cal_skip),true){calibrationBias=0.0;continuePreview()}
                }
            }
            startButton = button(tr(R.string.preview_calibration_start), true) {
                graphBlock.visibility = View.VISIBLE
                actions.removeAllViews()
                metrics.visibility=View.GONE
                driftValue.text="—"; rollValue.text="—"; pitchValue.text="—"
                progress.setTextColor(PreviewTokens.ink)
                progress.text=localized.getString(R.string.preview_graph_settling,0)
                showDerivedLegends(false)
                graph.update(emptyList())
                selected=usb.deviceList.values.firstOrNull{it.vendorId==0x35ca && it.productId==0x1301}
                val d=selected
                if(previousGuide?.busy()==true){
                    renderResult(CalibrationAnalysis.Result.failed(CalibrationAnalysis.Failure.BUSY,0),emptyList())
                } else if(d==null || !usb.hasPermission(d)){
                    renderResult(CalibrationAnalysis.Result.failed(CalibrationAnalysis.Failure.USB_UNAVAILABLE,0),emptyList())
                }else{
                    setRunning(true)
                    cancelCalibrationUi = {
                        calibrationRunner.cancel()
                        renderResult(CalibrationAnalysis.Result.failed(CalibrationAnalysis.Failure.CANCELLED,0),emptyList())
                    }
                    calibrationRunner.start(usb,d,{ seconds,samples ->
                        graph.update(samples)
                        progress.text=localized.getString(
                            if(seconds<20) R.string.preview_graph_settling else R.string.preview_graph_measuring,
                            seconds.toInt())
                    }, { outcome,samples -> renderResult(outcome,samples) })
                }
                scroll.post{scroll.smoothScrollTo(0,graphBlock.top)}
            }
            add(startButton)
            gap(PreviewTokens.space16)
            add(graphBlock)
        }
        if(stage==4) {
            add(label(tr(R.string.preview_rdp_title),PreviewTokens.large,bold=true))
            gap(PreviewTokens.space16)
            add(label(tr(R.string.preview_rdp_body),PreviewTokens.medium))
            gap(sectionGap)
            val fields=ArrayList<android.widget.EditText>()
            val mirrorRows=ArrayList<android.widget.EditText>()
            var syncingFields=false
            // Mouse capture and text input mode are independent. A genuine phone
            // touch permits the native IME/autofill; a glasses click selects direct typing.
            var phoneTouchEditing=false
            val fieldNames=listOf(R.string.preview_rdp_host,R.string.preview_rdp_user,R.string.preview_rdp_password)
            fun refreshFieldBorders() {
                for(i in fields.indices) {
                    val field=fields[i]
                    val external=mirrorRows.getOrNull(i) ?: continue
                    val focused=(field.hasFocus() && field.hasWindowFocus()) ||
                        (external.hasFocus() && external.hasWindowFocus())
                    external.background=GradientDrawable().apply {
                        setColor(PreviewTokens.ink)
                        setStroke(dp(1),if(focused) PreviewTokens.orange else PreviewTokens.gray)
                        cornerRadius=dp(PreviewTokens.radius).toFloat()
                    }
                }
            }
            fun syncMirror() {
                if(syncingFields) return
                syncingFields=true
                try {
                    for(i in fields.indices) {
                        val phoneField=fields[i]
                        val external=mirrorRows.getOrNull(i) ?: continue
                        val value=phoneField.text.toString()
                        if(external.text.toString()!=value) {
                            external.setText(value)
                            external.setSelection(phoneField.selectionStart.coerceIn(0,value.length))
                        } else if(phoneField.hasFocus() && phoneField.hasWindowFocus()) {
                            val caret=phoneField.selectionStart.coerceIn(0,value.length)
                            if(external.selectionStart!=caret) external.setSelection(caret)
                        }
                    }
                    refreshFieldBorders()
                } finally { syncingFields=false }
            }
            fun syncPhone(index:Int,external:android.widget.EditText) {
                if(syncingFields) return
                val phoneField=fields.getOrNull(index) ?: return
                syncingFields=true
                try {
                    val value=external.text.toString()
                    if(phoneField.text.toString()!=value) phoneField.setText(value)
                    val caret=external.selectionStart.coerceIn(0,value.length)
                    if(phoneField.selectionStart!=caret) phoneField.setSelection(caret)
                    refreshFieldBorders()
                } finally { syncingFields=false }
            }
            fun field(index:Int,hint:String,parent:LinearLayout=body):android.widget.EditText {
                val fieldLabel=label(tr(fieldNames[index]),PreviewTokens.medium,bold=true)
                parent.addView(fieldLabel,LinearLayout.LayoutParams(-1,-2))
                parent.addView(View(this),LinearLayout.LayoutParams(1,dp(PreviewTokens.space8)))
                val e=object:android.widget.EditText(this@StartPreviewActivity) {
                    override fun onKeyPreIme(keyCode:Int,event:android.view.KeyEvent):Boolean {
                        if(keyCode==android.view.KeyEvent.KEYCODE_ESCAPE) return true
                        return super.onKeyPreIme(keyCode,event)
                    }
                    override fun onCheckIsTextEditor():Boolean = (!loginMouseCaptured || phoneTouchEditing) && super.onCheckIsTextEditor()
                    override fun onCreateInputConnection(outAttrs:android.view.inputmethod.EditorInfo):android.view.inputmethod.InputConnection? =
                        if(loginMouseCaptured && !phoneTouchEditing) null else super.onCreateInputConnection(outAttrs)
                    override fun getAutofillType():Int = if(index==0) View.AUTOFILL_TYPE_NONE else super.getAutofillType()
                    override fun autofill(value:android.view.autofill.AutofillValue) {
                        if(index!=0) super.autofill(value)
                    }
                    override fun onSelectionChanged(selStart:Int,selEnd:Int) {
                        super.onSelectionChanged(selStart,selEnd)
                        syncMirror()
                    }
                }.apply {
                    textLocale=locale
                    textSize=PreviewTokens.medium
                    setTextColor(PreviewTokens.ink)
                    setHintTextColor(PreviewTokens.gray)
                    typeface=Typeface.create(PreviewTokens.monoTypeface,Typeface.NORMAL)
                    isSingleLine=true
                    inputType=android.text.InputType.TYPE_CLASS_TEXT or when(index) {
                        0 -> android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        1 -> android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        else -> android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                    }
                    imeOptions=android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or android.view.inputmethod.EditorInfo.IME_FLAG_FORCE_ASCII
                    imeHintLocales=android.os.LocaleList(Locale.ENGLISH)
                    if(index==2) transformationMethod=android.text.method.PasswordTransformationMethod.getInstance()
                    isSaveEnabled=false
                    importantForAutofill=if(index==0) View.IMPORTANT_FOR_AUTOFILL_NO else View.IMPORTANT_FOR_AUTOFILL_YES
                    if(index==1) setAutofillHints(View.AUTOFILL_HINT_USERNAME)
                    if(index==2) setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
                    this.hint=hint
                    minimumHeight=dp(PreviewTokens.controlHeight)
                    setPadding(dp(PreviewTokens.space16),dp(PreviewTokens.space8),dp(PreviewTokens.space16),dp(PreviewTokens.space8))
                    background=GradientDrawable().apply {
                        setColor(PreviewTokens.white);setStroke(dp(1),PreviewTokens.gray)
                        cornerRadius=dp(PreviewTokens.radius).toFloat()
                    }
                    id=when(index){0->R.id.preview_rdp_host_field;1->R.id.preview_rdp_username_field;else->R.id.preview_rdp_password_field}
                    addTextChangedListener(object:android.text.TextWatcher{
                        override fun beforeTextChanged(t:CharSequence?,start:Int,count:Int,after:Int){}
                        override fun onTextChanged(t:CharSequence?,start:Int,before:Int,count:Int){syncMirror()}
                        override fun afterTextChanged(t:android.text.Editable?){}
                    })
                    setOnTouchListener{_,event->
                        if(event.actionMasked==android.view.MotionEvent.ACTION_DOWN &&
                            (event.isFromSource(android.view.InputDevice.SOURCE_TOUCHSCREEN) ||
                                event.isFromSource(android.view.InputDevice.SOURCE_STYLUS))) {
                            phoneTouchEditing=true
                            fields.forEach{it.showSoftInputOnFocus=true}
                            showSoftInputOnFocus=true
                            if(hasFocus()) getSystemService(android.view.inputmethod.InputMethodManager::class.java).restartInput(this)
                            android.util.Log.i("PMSW","LOGIN phone touch editing index=$index capture=$loginMouseCaptured")
                        }
                        false
                    }
                    onFocusChangeListener=View.OnFocusChangeListener{_,_->syncMirror()}
                }
                fieldLabel.labelFor=e.id
                fields.add(e);parent.addView(e,LinearLayout.LayoutParams(-1,-2))
                parent.addView(View(this),LinearLayout.LayoutParams(1,dp(PreviewTokens.space16)))
                return e
            }
            val hostBox=LinearLayout(this).apply {
                orientation=LinearLayout.VERTICAL
                importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            add(hostBox)
            field(0,"192.168.0.10",hostBox)
            field(1,"DOMAIN\\user")
            field(2,"")
            val autofill=getSystemService(android.view.autofill.AutofillManager::class.java)
            lateinit var beginConnection:()->Unit
            val connectButton=button(tr(R.string.preview_rdp_connect),true){beginConnection()}
            add(connectButton)
            add(label(tr(R.string.preview_licenses),PreviewTokens.small,PreviewTokens.gray).apply {
                setPadding(0,dp(PreviewTokens.space8),0,dp(PreviewTokens.space8))
                setOnClickListener{if(!remoteRunning && cancelPendingLogin==null)showLicenses(localized)}
                isFocusable=true
            })
            val formViews=(0 until body.childCount).map{body.getChildAt(it)}
            fun addConnectionAction(view:View) {
                body.addView(view,LinearLayout.LayoutParams(-1,-2).apply{
                    topMargin=dp(PreviewTokens.space8)
                })
            }
            val recenter=button(tr(R.string.preview_guide_reset),false){
                guide?.let { if(!it.recenterLogin()) it.resumeLogin() }
            }
            addConnectionAction(recenter)
            val mouseToggle=button(tr(R.string.preview_mouse_capture),false){
                if(loginMouseCaptured) {
                    if(remoteRunning) setRemoteKeys(false)
                    scroll.releasePointerCapture()
                } else {
                    if(remoteReady) setRemoteKeys(true)
                    body.requestFocus()
                    scroll.requestPointerCapture()
                }
            }
            mouseToggle.visibility=View.GONE
            addConnectionAction(mouseToggle)
            val resetWizard=button(tr(R.string.preview_setup_again),false){
                if(!remoteRunning) {
                    settings().edit().putBoolean("wizard_completed",false).apply()
                    quickStart=false
                    tapLevel=PreviewTokens.sensitivityDefaultLevel
                    showPage(0)
                }
            }
            addConnectionAction(resetWizard)
            loginCaptureChanged={ active ->
                mouseToggle.text=tr(if(active) R.string.preview_mouse_release else R.string.preview_mouse_capture)
                phoneTouchEditing=false
                for(field in fields) field.showSoftInputOnFocus=!active
                val imm=getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                if(active) imm.hideSoftInputFromWindow(scroll.windowToken,0)
                currentFocus?.let{imm.restartInput(it)}
            }
            val loginStatus=label("",PreviewTokens.small,PreviewTokens.gray).apply{visibility=View.GONE}
            addConnectionAction(loginStatus)
            val remoteStatus=label("",PreviewTokens.large,bold=true).apply{visibility=View.GONE}
            body.addView(remoteStatus,0,LinearLayout.LayoutParams(-1,-2).apply{
                bottomMargin=dp(PreviewTokens.space16)
            })
            val disconnect=button(tr(R.string.preview_rdp_disconnect),true){
                cancelPendingLogin?.invoke() ?: stopRemote()
            }.apply{visibility=View.GONE}
            fun showConnectingControls() {
                connectButton.visibility=View.GONE
                recenter.visibility=View.GONE
                resetWizard.visibility=View.GONE
                mouseToggle.visibility=View.GONE
                disconnect.text=tr(android.R.string.cancel)
                disconnect.visibility=View.VISIBLE
            }
            val sizeGroup=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;visibility=View.GONE}
            val sizeMin=PreviewTokens.workSizeMinPercent
            val sizeMax=PreviewTokens.workSizeMaxPercent
            val sizeStep=PreviewTokens.workSizeStepPercent
            var displayPercent=settings().getInt("work_display_percent",PreviewTokens.workSizeDefaultPercent).coerceIn(sizeMin,sizeMax)
            displayPercent=sizeMin+((displayPercent-sizeMin)/sizeStep)*sizeStep
            val sizeLabel=label(localized.getString(R.string.preview_work_size,displayPercent),PreviewTokens.medium,bold=true)
            sizeGroup.addView(sizeLabel,LinearLayout.LayoutParams(-1,-2))
            val sizeSlider=android.widget.SeekBar(this).apply {
                max=(sizeMax-sizeMin)/sizeStep
                progress=(displayPercent-sizeMin)/sizeStep
                minimumHeight=dp(PreviewTokens.controlHeight)
                progressTintList=ColorStateList.valueOf(PreviewTokens.ink)
                progressBackgroundTintList=ColorStateList.valueOf(PreviewTokens.gray)
                thumbTintList=ColorStateList.valueOf(PreviewTokens.ink)
                contentDescription=tr(R.string.preview_work_size_label)
                setOnSeekBarChangeListener(object:android.widget.SeekBar.OnSeekBarChangeListener{
                    override fun onStartTrackingTouch(seekBar:android.widget.SeekBar?){}
                    override fun onStopTrackingTouch(seekBar:android.widget.SeekBar?){}
                    override fun onProgressChanged(seekBar:android.widget.SeekBar?,value:Int,fromUser:Boolean){
                        displayPercent=sizeMin+value*sizeStep
                        sizeLabel.text=localized.getString(R.string.preview_work_size,displayPercent)
                        if(fromUser){
                            settings().edit().putInt("work_display_percent",displayPercent).apply()
                            loginPoseLayout?.setWorkDisplayPercent(displayPercent)
                        }
                    }
                })
            }
            sizeGroup.addView(sizeSlider,LinearLayout.LayoutParams(-1,-2))
            val sizeTicks=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
            for((i,value) in listOf(sizeMin,100,sizeMax).withIndex()){
                val tickLabel=label("$value%",PreviewTokens.small,PreviewTokens.gray).apply{
                    gravity=when(i){0->Gravity.START;1->Gravity.CENTER;else->Gravity.END}
                    typeface=Typeface.create(PreviewTokens.monoTypeface,Typeface.NORMAL)
                }
                sizeTicks.addView(tickLabel,LinearLayout.LayoutParams(0,-2,1f))
            }
            sizeGroup.addView(sizeTicks,LinearLayout.LayoutParams(-1,-2))
            var workTapLevel=(guide?.tapSensitivity ?: tapLevel).coerceIn(1,PreviewTokens.sensitivityLevelCount)
            val tapLabel=label(localized.getString(R.string.preview_work_tap_sensitivity,workTapLevel),
                PreviewTokens.medium,bold=true)
            sizeGroup.addView(tapLabel,LinearLayout.LayoutParams(-1,-2).apply{
                topMargin=dp(PreviewTokens.space16)
            })
            val tapSlider=android.widget.SeekBar(this).apply {
                max=PreviewTokens.sensitivityLevelCount-1
                progress=workTapLevel-1
                minimumHeight=dp(PreviewTokens.controlHeight)
                progressTintList=ColorStateList.valueOf(PreviewTokens.ink)
                progressBackgroundTintList=ColorStateList.valueOf(PreviewTokens.gray)
                thumbTintList=ColorStateList.valueOf(PreviewTokens.ink)
                contentDescription=tr(R.string.preview_work_tap_label)
                setOnSeekBarChangeListener(object:android.widget.SeekBar.OnSeekBarChangeListener{
                    override fun onStartTrackingTouch(seekBar:android.widget.SeekBar?){}
                    override fun onStopTrackingTouch(seekBar:android.widget.SeekBar?){}
                    override fun onProgressChanged(seekBar:android.widget.SeekBar?,value:Int,fromUser:Boolean){
                        val selected=workTapSelection(workTapLevel,value,PreviewTokens.sensitivityLevelCount,
                            fromUser,remoteReady,remoteStopping,guide!=null)
                        if(selected!=workTapLevel) {
                            workTapLevel=selected
                            tapLevel=selected
                            guide?.setWorkTapSensitivity(selected)
                            settings().edit().putInt("wizard_tap_level_7",selected).apply()
                        }
                        tapLabel.text=localized.getString(R.string.preview_work_tap_sensitivity,workTapLevel)
                        if(value!=workTapLevel-1) seekBar?.progress=workTapLevel-1
                    }
                })
            }
            sizeGroup.addView(tapSlider,LinearLayout.LayoutParams(-1,-2))
            val tapTicks=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
            for((i,value) in listOf(R.string.preview_work_tap_low,R.string.preview_work_tap_default,R.string.preview_work_tap_high).withIndex()) {
                val tickLabel=label(tr(value),PreviewTokens.small,PreviewTokens.gray).apply{
                    gravity=when(i){0->Gravity.START;1->Gravity.CENTER;else->Gravity.END}
                }
                tapTicks.addView(tickLabel,LinearLayout.LayoutParams(0,-2,1f))
            }
            sizeGroup.addView(tapTicks,LinearLayout.LayoutParams(-1,-2))
            addConnectionAction(sizeGroup)
            addConnectionAction(disconnect)
            restoreRemoteCapture={
                if(remoteReady && remoteKeys && activityResumed && scroll.hasWindowFocus() &&
                    !scroll.hasPointerCapture()) scroll.requestPointerCapture()
            }
            val pinFile=android.util.AtomicFile(java.io.File(filesDir,"direct-host.txt"))
            fun readPin()=try{pinFile.openRead().bufferedReader(Charsets.UTF_8).use{it.readLines()}}catch(_:Exception){emptyList()}
            var rejectedEndpoint:String?=null
            val known=readPin()
            if(known.size==2 && rdpFingerprint(known[1])!=null) fields[0].setText(known[0])
            fun startRdp(endpoint:RdpEndpoint,user:String,domain:String,pin:ByteArray) {
                if(remoteRunning || cancelPendingLogin!=null) return
                val plane=loginPoseLayout
                if(plane==null || guide?.loginReady()!=true) {
                    // A password provider can briefly pause the Activity. Wait for a fresh
                    // pose and recreated presentation rather than rejecting a valid login.
                    remoteStatus.text=tr(R.string.preview_rdp_wait_glasses);remoteStatus.visibility=View.VISIBLE
                    fields.forEach{it.isEnabled=false}
                    showConnectingControls()
                    sizeGroup.visibility=View.GONE
                    val deadline=System.nanoTime()+5_000_000_000L
                    lateinit var check:Runnable
                    fun finishWait() {
                        handler.removeCallbacks(check)
                        cancelPendingLogin=null
                        fields.forEach{it.isEnabled=true}
                        connectButton.visibility=View.VISIBLE
                        recenter.visibility=View.VISIBLE
                        resetWizard.visibility=View.VISIBLE
                        disconnect.visibility=View.GONE
                    }
                    check=Runnable {
                        if(stage!=4 || isDestroyed) finishWait()
                        else if(loginPoseLayout!=null && guide?.loginReady()==true) {
                            finishWait()
                            android.util.Log.i("PMSW","UI RDP pose ready after wait")
                            startRdp(endpoint,user,domain,pin)
                        } else if(System.nanoTime()>=deadline) {
                            finishWait()
                            remoteStatus.text=tr(R.string.preview_guide_error_body)
                            android.util.Log.w("PMSW","UI RDP pose wait timed out")
                        } else handler.postDelayed(check,100)
                    }
                    cancelPendingLogin={finishWait();remoteStatus.text="";remoteStatus.visibility=View.GONE}
                    guide?.resumeLogin()
                    handler.post(check)
                    return
                }
                if(!DirectRdp.available || !DirectRdp.initialize(filesDir.absolutePath)) {
                    remoteStatus.text=tr(R.string.preview_rdp_init_error);remoteStatus.visibility=View.VISIBLE
                    return
                }
                val encoded=Charsets.UTF_8.encode(java.nio.CharBuffer.wrap(fields[2].text))
                val secret=ByteArray(encoded.remaining()).also{encoded.get(it)}
                if(encoded.hasArray())encoded.array().fill(0)
                if(secret.isEmpty() || secret.size>512) {
                    secret.fill(0);fields[2].error=tr(R.string.preview_rdp_input_error);return
                }
                // Keep the masked native form available to Android Autofill until
                // the authenticated RDP first frame proves the credentials worked.
                // No credentials are written to the app configuration.
                fields.forEach{it.isEnabled=false}
                body.requestFocus()
                remoteRunning=true;remoteReady=false;remoteStopping=false
                remoteStatus.text=tr(R.string.preview_rdp_connecting)
                remoteStatus.visibility=View.VISIBLE
                // Don't show controls for a remote image until the first valid frame.
                showConnectingControls()
                sizeGroup.visibility=View.GONE
                val session=DirectSession()
                plane.startWork(session,tr(R.string.preview_rdp_connecting),displayPercent){
                    if(remoteRunning && !remoteStopping && loginPoseLayout===plane) {
                        remoteReady=true
                        fields.forEach{it.isEnabled=true}
                        if(autofill.isEnabled) {
                            // The system/provider decides whether to show Save/Update.
                            autofill.notifyValueChanged(fields[1])
                            autofill.notifyValueChanged(fields[2])
                            autofill.commit()
                            android.util.Log.i("PMSW","UI RDP autofill commit requested")
                        }
                        fields[2].text.clear()
                        formViews.forEach{it.visibility=View.GONE}
                        remoteStatus.text=tr(R.string.preview_rdp_connected)
                        recenter.visibility=View.VISIBLE
                        mouseToggle.visibility=View.VISIBLE
                        sizeGroup.visibility=View.VISIBLE
                        disconnect.text=tr(R.string.preview_rdp_disconnect)
                        setRemoteKeys(true)
                        restoreRemoteCapture?.invoke()
                        phoneWorkShade?.setActive(activityResumed && hasWindowFocus())
                        // Replace a saved pin only after the independently verified
                        // fingerprint was accepted and a valid session delivered a frame.
                        rejectedEndpoint=null
                        var stream:java.io.FileOutputStream?=null
                        try {
                            stream=pinFile.startWrite()
                            stream.write((endpoint.canonical+"\n"+pin.joinToString(""){"%02x".format(it.toInt() and 255)}+"\n").toByteArray(Charsets.UTF_8))
                            pinFile.finishWrite(stream)
                        } catch(_:Exception) { stream?.let{pinFile.failWrite(it)} }
                        android.util.Log.i("PMSW","UI RDP first frame (content not logged)")
                    }
                }
                DirectRdp.prepare()
                Thread {
                    val rc=try{DirectRdp.connect(endpoint.host,endpoint.port,user,domain,secret,pin,ByteArray(52))}catch(_:Exception){-11}
                    finally{secret.fill(0)}
                    handler.post {
                        if(!remoteReady && autofill.isEnabled) autofill.cancel()
                        fields.forEach{it.isEnabled=true}
                        fields[2].text.clear()
                        setRemoteKeys(false)
                        remoteReady=false;remoteRunning=false;remoteStopping=false
                        phoneWorkShade?.setActive(false)
                        Log.i("PMSW","UI RDP ended code=$rc")
                        // The same phone form can survive a temporary pause even if its
                        // external Presentation was dismissed and recreated. Only
                        // skip UI restoration when the actual page has changed.
                        if(!isDestroyed && stage==4 && pageId==pageGeneration) {
                            plane.stopWork()
                            if(rc == -12) rejectedEndpoint=endpoint.canonical
                            formViews.forEach{it.visibility=View.VISIBLE}
                            disconnect.visibility=View.GONE
                            mouseToggle.visibility=View.GONE
                            resetWizard.visibility=View.VISIBLE
                            recenter.visibility=View.VISIBLE
                            sizeGroup.visibility=View.GONE
                            remoteStatus.text=tr(when(rc){
                                -12->R.string.preview_rdp_cert_error
                                -16->R.string.preview_rdp_cert_expired
                                -17->R.string.preview_rdp_cert_not_yet_valid
                                -18->R.string.preview_rdp_cert_invalid
                                -13->R.string.preview_rdp_connect_error
                                -14->R.string.preview_rdp_session_error
                                -11->R.string.preview_rdp_init_error
                                else->R.string.preview_rdp_disconnected
                            })
                        }
                    }
                }.apply{name="PMSW-RDP";start()}
            }
            var certificateHud:Pair<String,String>?=null
            fun setCertificateHud(title:String?,detail:String="") {
                certificateHud=title?.let{it to detail}
                if(pageId==pageGeneration) loginPoseLayout?.setCertificateNotice(title,detail)
            }
            fun showCertificate(endpoint:RdpEndpoint,user:String,domain:String,observed:RdpCertificateObservation,prior:ByteArray?) {
                val pin=observed.sha256
                val changed=rdpCertificateChanged(prior,pin)
                if(isDestroyed || stage!=4 || pageId!=pageGeneration || !activityResumed || !glassesPresent()) {
                    setCertificateHud(null);return
                }
                setCertificateHud(tr(if(changed)R.string.preview_rdp_cert_changed_title else R.string.preview_rdp_cert_title),
                    tr(R.string.preview_rdp_cert_hud))
                if(loginMouseCaptured)scroll.releasePointerCapture()
                val imm=getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                imm.hideSoftInputFromWindow(scroll.windowToken,0)
                val dialog=android.app.Dialog(this)
                dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
                val content=LinearLayout(this).apply {
                    orientation=LinearLayout.VERTICAL
                    setPadding(dp(PreviewTokens.space16),dp(PreviewTokens.space16),dp(PreviewTokens.space16),dp(PreviewTokens.space16))
                    background=GradientDrawable().apply {
                        setColor(PreviewTokens.white)
                        cornerRadius=dp(PreviewTokens.radius).toFloat()
                    }
                }
                fun append(v:View,space:Int=PreviewTokens.space8) {
                    content.addView(v,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(space)})
                }
                append(label(tr(if(changed)R.string.preview_rdp_cert_changed_title else R.string.preview_rdp_cert_title),
                    PreviewTokens.large,if(changed)PreviewTokens.red else PreviewTokens.ink,true),0)
                append(label(tr(if(changed)R.string.preview_rdp_cert_changed_body else R.string.preview_rdp_cert_body),PreviewTokens.medium))
                append(label(endpoint.canonical,PreviewTokens.small,PreviewTokens.gray).apply{
                    typeface=Typeface.create(PreviewTokens.monoTypeface,Typeface.NORMAL)
                })
                fun fingerprint(name:String,bytes:ByteArray) {
                    append(label(name,PreviewTokens.medium,bold=true),PreviewTokens.space16)
                    append(label(rdpDisplayFingerprint(bytes),
                        PreviewTokens.small).apply{
                        typeface=Typeface.create(PreviewTokens.monoTypeface,Typeface.NORMAL)
                        setTextIsSelectable(true)
                        importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
                    },PreviewTokens.space4)
                }
                if(changed && prior!=null) fingerprint(tr(R.string.preview_rdp_cert_previous_sha256),prior)
                fingerprint(if(changed) tr(R.string.preview_rdp_cert_new_sha256) else "SHA-256",pin)
                fingerprint("SHA-1",observed.sha1)
                val actions=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
                val cancel=button(tr(android.R.string.cancel),false){dialog.dismiss()}
                val accept=button(tr(R.string.preview_rdp_cert_confirm),true){
                    if(activityResumed && glassesPresent() && stage==4 && pageId==pageGeneration) {
                        cancelPendingLogin=null
                        setCertificateHud(null)
                        dialog.dismiss()
                        startRdp(endpoint,user,domain,pin)
                    } else dialog.dismiss()
                }
                accept.filterTouchesWhenObscured=true
                // A changed pin deserves a deliberate confirmation, not an accidental tap.
                accept.isEnabled=!changed
                accept.alpha=if(changed) 0.5f else 1f
                val enableAccept=Runnable {
                    if(dialog.isShowing) {
                        accept.isEnabled=true
                        accept.alpha=1f
                    }
                }
                actions.addView(cancel,LinearLayout.LayoutParams(0,-2,1f).apply{marginEnd=dp(PreviewTokens.space4)})
                actions.addView(accept,LinearLayout.LayoutParams(0,-2,1f).apply{marginStart=dp(PreviewTokens.space4)})
                append(actions,PreviewTokens.space16)
                val safeScroll=android.widget.ScrollView(this).apply{addView(content)}
                dialog.setContentView(safeScroll)
                dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                val cancelDialog:()->Unit={dialog.dismiss()}
                cancelPendingLogin=cancelDialog
                dialog.setOnDismissListener{
                    handler.removeCallbacks(enableAccept)
                    if(cancelPendingLogin===cancelDialog){cancelPendingLogin=null;setCertificateHud(null)}
                }
                dialog.show()
                if(changed) handler.postDelayed(enableAccept,3000)
                dialog.window?.setLayout((resources.displayMetrics.widthPixels-dp(PreviewTokens.space32)).coerceAtMost(dp(PreviewTokens.maxContent)), -2)
            }
            fun probeCertificate(endpoint:RdpEndpoint,user:String,domain:String,prior:ByteArray?) {
                if(remoteRunning || cancelPendingLogin!=null)return
                if(!DirectRdp.available || !DirectRdp.initialize(filesDir.absolutePath)) {
                    remoteStatus.text=tr(R.string.preview_rdp_init_error);remoteStatus.visibility=View.VISIBLE;return
                }
                if(loginMouseCaptured)scroll.releasePointerCapture()
                fields.forEach{it.isEnabled=false}
                remoteRunning=true;remoteReady=false;remoteStopping=false
                remoteStatus.text=tr(R.string.preview_rdp_cert_fetching);remoteStatus.visibility=View.VISIBLE
                setCertificateHud(tr(R.string.preview_rdp_cert_fetching))
                showConnectingControls()
                DirectRdp.prepare()
                val observed=ByteArray(52)
                Thread {
                    // Probe never uses the entered username or password. Native
                    // code rejects TLS after reading the certificate.
                    val rc=try{DirectRdp.connect(endpoint.host,endpoint.port,"","",ByteArray(0),ByteArray(0),observed)}catch(_:Exception){-11}
                    handler.post {
                        val cancelled=remoteStopping
                        remoteRunning=false;remoteReady=false;remoteStopping=false
                        // Always retire the old page's notice, but never modify a newer page's HUD.
                        setCertificateHud(null)
                        if(!isDestroyed && stage==4 && pageId==pageGeneration) {
                            fields.forEach{it.isEnabled=true}
                            formViews.forEach{it.visibility=View.VISIBLE}
                            disconnect.visibility=View.GONE
                            recenter.visibility=View.VISIBLE;resetWizard.visibility=View.VISIBLE
                            val received=rdpObservedCertificate(rc,observed)
                            remoteStatus.visibility=if(cancelled || received!=null) View.GONE else View.VISIBLE
                            remoteStatus.text=tr(when(rc){
                                -12->R.string.preview_rdp_cert_error
                                -16->R.string.preview_rdp_cert_expired
                                -17->R.string.preview_rdp_cert_not_yet_valid
                                -18->R.string.preview_rdp_cert_invalid
                                -11->R.string.preview_rdp_init_error
                                else->R.string.preview_rdp_connect_error
                            })
                            if(!cancelled && received!=null) showCertificate(endpoint,user,domain,received,prior)
                        }
                    }
                }.apply{name="PMSW-Certificate";start()}
            }
            beginConnection=connectAction@{
                if(remoteRunning || cancelPendingLogin!=null)return@connectAction
                val endpoint=rdpEndpoint(fields[0].text.toString())
                val account=fields[1].text.toString().trim()
                if(endpoint==null) {
                    fields[0].error=tr(R.string.preview_rdp_host_error);return@connectAction
                }
                if(account.isEmpty() || fields[2].text.isEmpty()) {
                    fields[2].error=tr(R.string.preview_rdp_input_error);return@connectAction
                }
                val separator=account.indexOf(92.toChar())
                val domain=if(separator>=0)account.substring(0,separator) else ""
                val user=if(separator>=0)account.substring(separator+1) else account
                if(user.isBlank() || user.contains(92.toChar()) || (separator>=0 && domain.isBlank())) {
                    fields[1].error=tr(R.string.preview_rdp_input_error);return@connectAction
                }
                val saved=readPin()
                val digest=rdpSavedFingerprint(saved,endpoint,rejectedEndpoint)
                if(digest!=null) startRdp(endpoint,user,domain,digest)
                else probeCertificate(endpoint,user,domain,rdpPriorFingerprint(saved,endpoint))
            }
            body.isFocusableInTouchMode=true
            body.requestFocus()
            fun showLoginMirror() {
            if(loginPresentation!=null)return
            mirrorRows.clear()
            val presentDisplay=getSystemService(DisplayManager::class.java)
                .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
                .firstOrNull{it.isValid && it.name.contains("VITURE",true)}
            if(presentDisplay!=null) {
                try {
                    val p=object:android.app.Presentation(this,presentDisplay) {
                        override fun dispatchKeyEvent(event:android.view.KeyEvent):Boolean {
                            if(event.keyCode==android.view.KeyEvent.KEYCODE_ESCAPE) return true
                            return super.dispatchKeyEvent(event)
                        }
                    }
                    p.setCancelable(false)
                    p.setCanceledOnTouchOutside(false)
                    fun hudDp(value:Int)=(value*presentDisplay.mode.physicalHeight/PreviewTokens.loginHudBaseHeight*PreviewTokens.loginHudSpaceScale).toInt().coerceAtLeast(1)
                    val container=LinearLayout(p.context).apply {
                        orientation=LinearLayout.VERTICAL
                        setBackgroundColor(android.graphics.Color.BLACK)
                        gravity=Gravity.CENTER_HORIZONTAL or Gravity.CENTER_VERTICAL
                        setPadding(hudDp(PreviewTokens.space32),hudDp(PreviewTokens.space32),hudDp(PreviewTokens.space32),hudDp(PreviewTokens.space32))
                    }
                    fun mirrorLabel(text:String,size:Float,bold:Boolean=false)=TextView(p.context).apply {
                        this.text=text
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,presentDisplay.mode.physicalHeight*if(size==PreviewTokens.large) PreviewTokens.loginHudLarge else PreviewTokens.loginHudMedium)
                        textLocale=locale
                        setTextColor(PreviewTokens.white)
                        typeface=Typeface.create(PreviewTokens.bodyTypeface,if(bold) Typeface.BOLD else Typeface.NORMAL)
                    }
                    container.addView(mirrorLabel(tr(R.string.preview_rdp_title),PreviewTokens.large,true))
                    container.addView(View(p.context),LinearLayout.LayoutParams(1,hudDp(PreviewTokens.space8)))
                    container.addView(mirrorLabel(tr(R.string.preview_rdp_hud),PreviewTokens.medium).apply{gravity=Gravity.CENTER})
                    container.addView(View(p.context),LinearLayout.LayoutParams(1,hudDp(PreviewTokens.space32)))
                    val inputWidth=(presentDisplay.mode.physicalWidth*PreviewTokens.loginHudWidth).toInt()
                    val labels=fieldNames.map{mirrorLabel(tr(it),PreviewTokens.medium).apply{setSingleLine(true)}}
                    val measuredLabelWidth=kotlin.math.ceil(labels.maxOf{it.paint.measureText(it.text.toString())}.toDouble()).toInt()+hudDp(PreviewTokens.space4)
                    val labelWidth=minOf(measuredLabelWidth,(inputWidth*PreviewTokens.loginHudMaxLabelFraction).toInt())
                    for(i in fieldNames.indices) {
                        val row=LinearLayout(p.context).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
                        row.addView(labels[i],LinearLayout.LayoutParams(labelWidth,-2).apply{marginEnd=hudDp(PreviewTokens.space16)})
                        val value=object:android.widget.EditText(p.context) {
                            // The glasses use a physical keyboard directly, not an IME.
                            // Keep all Unicode text/paste support; only bypass composition.
                            override fun onCheckIsTextEditor():Boolean=false
                            override fun onCreateInputConnection(outAttrs:android.view.inputmethod.EditorInfo):android.view.inputmethod.InputConnection?=null
                            override fun onKeyPreIme(keyCode:Int,event:android.view.KeyEvent):Boolean {
                                if(keyCode==android.view.KeyEvent.KEYCODE_ESCAPE) return true
                                return super.onKeyPreIme(keyCode,event)
                            }
                            override fun onSelectionChanged(selStart:Int,selEnd:Int) {
                                super.onSelectionChanged(selStart,selEnd)
                                if(mirrorRows.getOrNull(i)===this && hasFocus())syncPhone(i,this)
                            }
                            override fun getAutofillType():Int=View.AUTOFILL_TYPE_NONE
                            override fun autofill(value:android.view.autofill.AutofillValue){}
                        }.apply {
                            id=View.generateViewId()
                            textLocale=locale
                            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,presentDisplay.mode.physicalHeight*PreviewTokens.loginHudMedium)
                            setTextColor(PreviewTokens.white)
                            setSingleLine(true)
                            inputType=android.text.InputType.TYPE_CLASS_TEXT or when(i) {
                                0 -> android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                                1 -> android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                                else -> android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                            }
                            imeOptions=android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or android.view.inputmethod.EditorInfo.IME_FLAG_FORCE_ASCII
                            imeHintLocales=android.os.LocaleList(Locale.ENGLISH)
                            if(i==2) transformationMethod=android.text.method.PasswordTransformationMethod.getInstance()
                            typeface=Typeface.create(PreviewTokens.monoTypeface,Typeface.NORMAL)
                            isSaveEnabled=false
                            importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
                            showSoftInputOnFocus=false
                            setPadding(hudDp(PreviewTokens.space16),hudDp(PreviewTokens.space8),hudDp(PreviewTokens.space16),hudDp(PreviewTokens.space8))
                            minHeight=hudDp(PreviewTokens.controlHeight)
                            background=GradientDrawable().apply {
                                setColor(PreviewTokens.ink);setStroke(dp(1),PreviewTokens.gray)
                                cornerRadius=dp(PreviewTokens.radius).toFloat()
                            }
                            addTextChangedListener(object:android.text.TextWatcher {
                                override fun beforeTextChanged(t:CharSequence?,start:Int,count:Int,after:Int){}
                                override fun onTextChanged(t:CharSequence?,start:Int,before:Int,count:Int){
                                    if(mirrorRows.getOrNull(i)===this@apply && !syncingFields) syncPhone(i,this@apply)
                                }
                                override fun afterTextChanged(t:android.text.Editable?){}
                            })
                            setOnTouchListener{_,event->
                                if(loginMouseCaptured && event.actionMasked==android.view.MotionEvent.ACTION_UP) post {
                                    if(mirrorRows.getOrNull(i)===this@apply && loginMouseCaptured) {
                                        phoneTouchEditing=false
                                        fields.forEach{it.showSoftInputOnFocus=false}
                                        val imm=getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                                        imm.hideSoftInputFromWindow(scroll.windowToken,0)
                                        syncPhone(i,this@apply)
                                        fields[i].requestFocus()
                                        imm.restartInput(fields[i])
                                    }
                                }
                                false
                            }
                            setOnFocusChangeListener{_,focused->
                                refreshFieldBorders()
                                if(focused) android.util.Log.i("PMSW","RDP_UI external field focused index=$i")
                            }
                        }
                        labels[i].labelFor=value.id
                        mirrorRows.add(value)
                        row.addView(value,LinearLayout.LayoutParams(0,-2,1f))
                        container.addView(row,LinearLayout.LayoutParams(inputWidth,-2).apply{bottomMargin=if(i==fieldNames.lastIndex) 0 else hudDp(PreviewTokens.space16)})
                    }
                    val connect=Button(p.context).apply {
                        text=tr(R.string.preview_rdp_connect);isAllCaps=false
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,presentDisplay.mode.physicalHeight*PreviewTokens.loginHudMedium)
                        setTextColor(PreviewTokens.ink);setPadding(hudDp(PreviewTokens.space16),hudDp(PreviewTokens.space8),hudDp(PreviewTokens.space16),hudDp(PreviewTokens.space8))
                        background=GradientDrawable().apply {setColor(PreviewTokens.white);cornerRadius=hudDp(PreviewTokens.radius).toFloat()}
                        minimumHeight=hudDp(PreviewTokens.controlHeight)
                        setOnClickListener { beginConnection() }
                    }
                    container.addView(connect,LinearLayout.LayoutParams(inputWidth,-2).apply{topMargin=hudDp(PreviewTokens.space32)})
                    for(i in 0 until mirrorRows.lastIndex)mirrorRows[i].nextFocusForwardId=mirrorRows[i+1].id
                    connect.id=View.generateViewId()
                    mirrorRows.lastOrNull()?.nextFocusForwardId=connect.id
                    container.isFocusableInTouchMode=true
                    container.requestFocus()
                    val poseLayout=LoginPoseLayout(p.context,localized){guide?.recenterLogin()}
                    loginPoseLayout=poseLayout
                    poseLayout.setMouseCapture(loginMouseCaptured)
                    poseLayout.addView(container,FrameLayout.LayoutParams(-1,-1))
                    certificateHud?.let{(title,detail)->poseLayout.setCertificateNotice(title,detail)}
                    p.setContentView(poseLayout)
                    val poseGuide=guide
                    poseGuide?.loginPoseListener={ r ->
                        poseLayout.updatePose(r)
                        val status=if(r==null) tr(R.string.preview_rdp_wait_glasses) else ""
                        if(loginStatus.text!=status) loginStatus.text=status
                        loginStatus.visibility=if(status.isEmpty())View.GONE else View.VISIBLE
                        if(r==null && remoteRunning)stopRemote()
                    }
                    poseLayout.updatePose(poseGuide?.relative)
                    p.window?.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
                    p.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    p.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
                    p.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    p.setOnDismissListener { if(loginPresentation===p) {
                        if(remoteRunning)stopRemote()
                        loginPresentation=null
                        loginPoseLayout=null
                        poseGuide?.loginPoseListener=null
                    } }
                    loginPresentation=p
                    p.show()
                    container.post{android.util.Log.i("PMSW","RDP_UI dimensions=${container.width}x${container.height} form=$inputWidth labels=$labelWidth widths=${labels.map{it.width}} lines=${labels.map{it.lineCount}}")}
                    syncMirror()
                    scroll.post {
                        if(stage==4 && loginPresentation===p && glassesPresent() && scroll.hasWindowFocus() && !scroll.hasPointerCapture()) {
                            body.requestFocus()
                            scroll.requestPointerCapture()
                        }
                    }
                } catch(e:Exception) { guide?.loginPoseListener=null; loginPresentation=null; android.util.Log.w("PMSW","LOGIN presentation failed",e) }
            }
            }
            refreshHardware={if(!activityStopped && glassesPresent())showLoginMirror()}
            showLoginMirror()
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        if(stage==3) {
            scroll.removeView(outer)
            body.layoutParams=FrameLayout.LayoutParams(bodyWidth,-1,Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            lateinit var check: GuidedPoseCheck
            fun renderGuide() {
                body.removeAllViews()
                add(label(check.title(),PreviewTokens.large,bold=true))
                gap(PreviewTokens.space16)
                add(label(check.instruction(),PreviewTokens.medium))
                gap(sectionGap)
                fun flexibleButton(text:String,primary:Boolean,action:()->Unit):Button {
                    val b=button(text,primary,action)
                    body.addView(b,LinearLayout.LayoutParams(-1,0,1f))
                    return b
                }
                when(check.phase) {
                    GuidedPoseCheck.Phase.WAITING -> flexibleButton(tr(R.string.preview_guide_center),true){}.isEnabled=false
                    GuidedPoseCheck.Phase.READY -> flexibleButton(tr(R.string.preview_guide_center),true){check.center()}
                    GuidedPoseCheck.Phase.MOVE,GuidedPoseCheck.Phase.RETURN -> {
                        add(label("${check.index+1} / 6",PreviewTokens.medium,bold=true))
                        gap(PreviewTokens.space16)
                        flexibleButton(tr(R.string.preview_guide_reset),false){check.center()}
                    }
                    GuidedPoseCheck.Phase.REVIEW -> {
                        flexibleButton(tr(R.string.preview_guide_pass),true){check.confirmTracking()}
                        gap(PreviewTokens.space8)
                        add(button(tr(R.string.preview_guide_reset),false){check.center()})
                    }
                    GuidedPoseCheck.Phase.SENSITIVITY -> {
                        add(label(localized.getString(R.string.preview_sensitivity_value,check.tapSensitivity),PreviewTokens.large,bold=true))
                        gap(PreviewTokens.space16)
                        flexibleButton(tr(R.string.preview_next),true){check.confirmSensitivity()}
                    }
                    GuidedPoseCheck.Phase.DRIFT -> {
                        flexibleButton(tr(R.string.preview_guide_pass_next),true){check.confirmDrift()}
                        gap(PreviewTokens.space8)
                        add(button(tr(R.string.preview_guide_recal),false){showPage(2)})
                    }
                    GuidedPoseCheck.Phase.DONE -> {
                        flexibleButton(tr(R.string.preview_next),true){rememberCompletedSetup();showPage(4)}
                        handler.post {
                            if(guide===check && stage==3 && check.phase==GuidedPoseCheck.Phase.DONE){
                                rememberCompletedSetup();showPage(4)
                            }
                        }
                    }
                    GuidedPoseCheck.Phase.ERROR -> flexibleButton(tr(R.string.preview_cal_retry),true){showPage(3)}
                }
            }
            check=GuidedPoseCheck(this,localized,calibrationBias,
                {calibrationRunner.isIdle() && previousGuide?.busy()!=true},{renderGuide()},tapLevel)
            guide=check
            setContentView(outer)
            renderGuide()
            check.start()
            return
        }
        if(stage==4) {
            val shade=PhoneWorkShade(this,localized,scroll)
            phoneWorkShade=shade
            setContentView(shade.root)
        } else setContentView(scroll)
    }
}