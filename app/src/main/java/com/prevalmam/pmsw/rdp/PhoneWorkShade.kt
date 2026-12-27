package com.prevalmam.pmsw.rdp

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** Phone-only RDP standby. The presentation and captured keyboard/mouse are untouched. */
internal class PhoneWorkShade(
    private val activity: Activity,
    private val localized: Context,
    controls: View
) {
    private val window=activity.window
    private val handler=Handler(Looper.getMainLooper())
    private fun dp(value:Int)=(value*activity.resources.displayMetrics.density+.5f).toInt()
    val root=FrameLayout(activity)
    private val panel=LinearLayout(activity).apply {
        orientation=LinearLayout.VERTICAL
        setBackgroundColor(PreviewTokens.white)
    }
    private val countdown=TextView(activity).apply {
        textSize=PreviewTokens.medium
        typeface=Typeface.create(PreviewTokens.monoTypeface,Typeface.NORMAL)
        setTextColor(PreviewTokens.gray)
        gravity=Gravity.CENTER
        setPadding(dp(PreviewTokens.space16),dp(PreviewTokens.space8),dp(PreviewTokens.space16),dp(PreviewTokens.space8))
        visibility=View.GONE
    }
    private val shade=TextView(activity).apply {
        text=localized.getString(R.string.preview_work_phone_idle)
        textSize=PreviewTokens.medium
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.BLACK)
        gravity=Gravity.CENTER
        setPadding(dp(PreviewTokens.space32),dp(PreviewTokens.space16),dp(PreviewTokens.space32),dp(PreviewTokens.space16))
        visibility=View.GONE
        // Accessibility can activate the same wake action without a raw touch.
        setOnClickListener { if(active && dark) wake() }
        isFocusable=false
    }
    private var active=false
    private var dark=false
    private var touching=false
    private var wakeTouch=false
    private var deadline=0L
    private var savedBrightness:Float?=null
    private var savedBars:Int=0
    private var savedNavColor:Int=0
    private var savedFullscreen=false
    private var savedKeepScreenOn=false
    private var savedNavContrast=false
    private var savedAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_AUTO

    private val tick=object:Runnable {
        override fun run() {
            if(!active || dark || touching) return
            val remaining=deadline-SystemClock.uptimeMillis()
            if(remaining<=0L) enterDark()
            else {
                updateCountdown(remaining)
                handler.postDelayed(this,minOf(100L,remaining))
            }
        }
    }

    init {
        panel.addView(countdown,LinearLayout.LayoutParams(-1,-2))
        panel.addView(controls,LinearLayout.LayoutParams(-1,0,1f))
        root.addView(panel,FrameLayout.LayoutParams(-1,-1))
        root.addView(shade,FrameLayout.LayoutParams(-1,-1))
    }

    fun setActive(enabled:Boolean) {
        if(active==enabled) return
        active=enabled
        if(enabled) {
            // Keep the phone awake: true display sleep could also stop RDP.
            savedKeepScreenOn=(window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)!=0
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            enterDark()
        } else {
            handler.removeCallbacks(tick)
            wakeTouch=false
            touching=false
            leaveDark()
            if(!savedKeepScreenOn) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            countdown.visibility=View.GONE
        }
    }

    private fun updateCountdown(remaining:Long) {
        val seconds=kotlin.math.ceil(remaining.coerceAtLeast(0L)/100.0)/10.0
        countdown.text=localized.getString(R.string.preview_work_phone_countdown,seconds)
    }

    private fun restartCountdown() {
        handler.removeCallbacks(tick)
        deadline=SystemClock.uptimeMillis()+PreviewTokens.workPhoneTimeoutMs
        updateCountdown(PreviewTokens.workPhoneTimeoutMs)
        if(!touching) handler.postDelayed(tick,100L)
    }

    private fun enterDark() {
        if(!active || dark) return
        handler.removeCallbacks(tick)
        dark=true
        touching=false
        countdown.visibility=View.GONE
        savedAccessibility=panel.importantForAccessibility
        panel.importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        shade.visibility=View.VISIBLE
        val attrs=window.attributes
        savedBrightness=attrs.screenBrightness
        savedFullscreen=(attrs.flags and WindowManager.LayoutParams.FLAG_FULLSCREEN)!=0
        savedBars=window.decorView.systemUiVisibility
        savedNavColor=window.navigationBarColor
        savedNavContrast=window.isNavigationBarContrastEnforced
        attrs.screenBrightness=PreviewTokens.workPhoneBrightness
        attrs.flags=attrs.flags or WindowManager.LayoutParams.FLAG_FULLSCREEN
        window.attributes=attrs
        window.navigationBarColor=Color.BLACK
        window.isNavigationBarContrastEnforced=false
        // Keep Android navigation (including edge-back) enabled; never use immersive mode.
        window.decorView.systemUiVisibility=savedBars and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
        android.util.Log.i("PMSW","PHONE standby")
    }

    private fun leaveDark() {
        if(!dark) return
        dark=false
        shade.visibility=View.GONE
        panel.importantForAccessibility=savedAccessibility
        val attrs=window.attributes
        attrs.screenBrightness=savedBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if(!savedFullscreen) attrs.flags=attrs.flags and WindowManager.LayoutParams.FLAG_FULLSCREEN.inv()
        window.attributes=attrs
        window.navigationBarColor=savedNavColor
        window.isNavigationBarContrastEnforced=savedNavContrast
        window.decorView.systemUiVisibility=savedBars
        savedBrightness=null
    }

    private fun wake() {
        if(!active || !dark) return
        leaveDark()
        countdown.visibility=View.VISIBLE
        restartCountdown()
        android.util.Log.i("PMSW","PHONE controls awake")
    }

    /** Consume the entire first touch gesture so no hidden button can be clicked.
     * System back gestures are handled by Android and still reach onBackPressed. */
    fun onTouch(event:MotionEvent):Boolean {
        if(!active || !(event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) ||
                    event.isFromSource(InputDevice.SOURCE_STYLUS))) return false
        val action=event.actionMasked
        if(dark || wakeTouch) {
            if(action==MotionEvent.ACTION_DOWN) wakeTouch=true
            if(action==MotionEvent.ACTION_UP) {
                val wasWakeTouch=wakeTouch
                wakeTouch=false
                if(wasWakeTouch) wake()
            } else if(action==MotionEvent.ACTION_CANCEL) wakeTouch=false
            return true
        }
        when(action) {
            MotionEvent.ACTION_DOWN -> {
                touching=true
                restartCountdown()
            }
            MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL -> {
                touching=false
                restartCountdown()
            }
        }
        return false
    }
}
