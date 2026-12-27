package com.prevalmam.pmsw.rdp

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Matrix
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos

/** Preview only: real sensor, real presentation, no RDP connection. */
internal class GuidedPoseCheck(
    private val activity: Activity,
    private val localized: Context,
    private val bias: Double,
    private val canStart: () -> Boolean,
    private val changed: () -> Unit,
    initialSensitivity:Int=PreviewTokens.sensitivityDefaultLevel
) {
    enum class Phase { WAITING, READY, MOVE, RETURN, REVIEW, SENSITIVITY, DRIFT, DONE, ERROR }
    data class Step(val arrow: String, val label: Int, val axis: Int, val sign: Double)
    private val moves = listOf(
        Step("↑", R.string.preview_guide_up, 1, 1.0),
        Step("↓", R.string.preview_guide_down, 1, -1.0),
        Step("←", R.string.preview_guide_left, 0, 1.0),
        Step("→", R.string.preview_guide_right, 0, -1.0),
        Step("↶", R.string.preview_guide_tilt_left, 2, -1.0),
        Step("↷", R.string.preview_guide_tilt_right, 2, 1.0)
    )
    private val handler = Handler(Looper.getMainLooper())
    private var worker: Thread? = null
    private var poseSession: LivePose.Session? = null
    private var presentation: Presentation? = null
    private var panel: GuidePanel? = null
    private var active = false
    private var loginMode = false
    var tapSensitivity=initialSensitivity.coerceIn(1,PreviewTokens.sensitivityLevelCount)
        private set
    private var sensitivityDirection=0
    private var sensitivityLocked=0
    var sensitivityProgress=0f
        private set
    var sensitivityHit=0
        private set
    private val sensitivityRay=FloatArray(2)
    var sensitivityStarted=false
        private set
    private var tapFeedbackUntil=0L
    fun sensitivityFeedback()=System.nanoTime()<tapFeedbackUntil
    fun confirmSensitivity() {
        if(phase!=Phase.SENSITIVITY)return
        LivePose.setTapDetection(false)
        setPhase(Phase.DONE)
    }
    private fun setSensitivity(level:Int) {
        tapSensitivity=level.coerceIn(1,PreviewTokens.sensitivityLevelCount)
        LivePose.setTapSensitivity(tapSensitivity)
        Log.i("PMSW","TAP sensitivity=$tapSensitivity")
        changed()
    }
    // The working session can adjust the same threshold without re-entering
    // the guided setup or changing the calibrated pose.
    fun setWorkTapSensitivity(level:Int) {
        if(!loginMode)return
        tapSensitivity=level.coerceIn(1,PreviewTokens.sensitivityLevelCount)
        LivePose.setTapSensitivity(tapSensitivity)
        Log.i("PMSW","TAP work sensitivity=$tapSensitivity")
    }
    private fun resetSensitivityDwell() {
        sensitivityDirection=0;sensitivityLocked=0;sensitivityProgress=0f;sensitivityHit=0;holdSince=0L
    }
    private fun sensitivityStep(r:DoubleArray,now:Long) {
        if(LivePose.takeTapRecenter()){
            tapFeedbackUntil=now+750_000_000L
            if(!sensitivityStarted){
                sensitivityStarted=true
                resetSensitivityDwell()
                // The first tap is the explicit entry into the sensitivity board.
                changed()
            }
        }
        if(!sensitivityStarted)return
        val p=panel ?: return
        val w=p.width.toFloat();val h=p.height.toFloat()
        val valid=w>0 && h>0 && PoseProjection.centerRay(r,w,h,(w*MOTION_SCALE).toFloat(),sensitivityRay)
        val direction=if(valid) sensitivityTargetAt(sensitivityRay[0],sensitivityRay[1],w,h) else 0
        sensitivityHit=direction
        if(direction!=sensitivityLocked)sensitivityLocked=0
        if(direction==0){sensitivityDirection=0;holdSince=0L;sensitivityProgress=0f;return}
        if(sensitivityLocked==direction){sensitivityProgress=1f;return}
        if(direction!=sensitivityDirection || holdSince==0L){
            sensitivityDirection=direction;holdSince=now;sensitivityProgress=0f;return
        }
        sensitivityProgress=((now-holdSince).toDouble()/PreviewTokens.sensitivityDwellNs).toFloat().coerceIn(0f,1f)
        if(sensitivityProgress<1f)return
        sensitivityLocked=direction
        when(direction) {
            1->setSensitivity(tapSensitivity-1)
            2->setSensitivity(tapSensitivity+1)
            3->setSensitivity(PreviewTokens.sensitivityDefaultLevel)
            4->confirmSensitivity()
        }
    }
    var tapGestureEnabled=true
        private set
    fun enableTapGesture(enabled:Boolean) {
        tapGestureEnabled=enabled
        if(loginMode && active)LivePose.setTapDetection(enabled)
    }
    private var restartingLogin = false
    var loginPoseListener: ((DoubleArray?) -> Unit)? = null
    fun startLogin() {
        Log.i("PMSW","DRIFT login start bias=$bias")
        loginMode=true
        phase=Phase.DONE
        start()
    }
    fun handoffToLogin(): Boolean {
        if(!active || anchor==null || phase!=Phase.DONE) return false
        loginMode=true
        Log.i("PMSW","DRIFT login handoff bias=$bias")
        LivePose.setTapSensitivity(tapSensitivity)
        LivePose.setTapDetection(tapGestureEnabled)
        presentation?.setOnDismissListener(null)
        presentation?.dismiss(); presentation=null; panel=null
        return true
    }
    fun loginReady():Boolean=loginMode && active && !restartingLogin && relative!=null &&
        lastStamp>0L && System.nanoTime()-lastStamp in 0L..500_000_000L
    fun recenterLogin(): Boolean {
        if(!active || !loginMode || restartingLogin || LivePose.latestStamped(angles)<=0L) return false
        yawOffset=0.0
        lastStamp=0L;diagStart=0L
        anchor=rotation()
        relative=PoseProjection.relative(anchor,anchor)
        loginPoseListener?.invoke(relative)
        return true
    }
    fun resumeLogin() {
        if(!loginMode || active) return
        // The SDK may reset its orientation on reconnect. Re-anchor on the first new sample.
        restartingLogin=true
        anchor=null; relative=null; yawOffset=0.0; lastStamp=0L
        start()
    }
    private var outsideSince=0L
    var recenterRemainingNs=0L
        private set
    private fun dangerLimitX():Double {
        val half=.5/MOTION_SCALE
        return GuideDangerZone.limit(if(phase==Phase.SENSITIVITY)half else PreviewTokens.guideFrameHalfWidth,half)
    }
    private fun dangerLimitY(width:Float,height:Float):Double {
        val half=height/(2*width*MOTION_SCALE)
        return GuideDangerZone.limit(if(phase==Phase.SENSITIVITY)half else PreviewTokens.guideFrameHalfHeight,half)
    }
    private fun clearRecenterCountdown() {
        outsideSince=0L;recenterRemainingNs=0L
    }
    private fun recoverCenter() {
        val oldPhase=phase
        // Restart only the current direction after a lost reference; keep completed steps.
        yawOffset=0.0;lastStamp=0L
        anchor=rotation();relative=PoseProjection.relative(anchor,anchor)
        clearRecenterCountdown();holdSince=0L
        resetSensitivityDwell()
        if(oldPhase==Phase.RETURN) setPhase(Phase.MOVE) else changed()
        Log.i("PMSW","GUIDE automatic recenter phase=$phase step=$index")
    }
    private fun handleOutside(r:DoubleArray,now:Long):Boolean {
        val p=panel
        if(loginMode || p==null || p.width<=0 || p.height<=0 ||
            phase !in listOf(Phase.MOVE,Phase.RETURN,Phase.SENSITIVITY,Phase.REVIEW,Phase.DRIFT)){
            clearRecenterCountdown();return false
        }
        val sensitivity=phase==Phase.SENSITIVITY
        val outside=GuideDangerZone.outside(r,dangerLimitX(),
            dangerLimitY(p.width.toFloat(),p.height.toFloat()))
        if(!outside){clearRecenterCountdown();return false}
        holdSince=0L
        if(sensitivity)resetSensitivityDwell()
        if(outsideSince==0L)outsideSince=now
        val remaining=PreviewTokens.guideRecenterDelayNs-(now-outsideSince)
        if(remaining<=0L) recoverCenter()
        else recenterRemainingNs=remaining
        return true
    }
    private var openedAt = 0L
    private var anchor: DoubleArray? = null
    private val angles = FloatArray(3)
    private var acceptedAt = 0L
    private var lastStamp = 0L
    private var yawOffset = 0.0
    // Preview debug only: aggregate sensor motion and applied yaw correction, never input/content.
    private var diagStart=0L
    private val diagDelta=DoubleArray(3)
    private val diagLast=DoubleArray(3)
    private val diagMin=DoubleArray(3)
    private val diagMax=DoubleArray(3)
    private var diagOffset=0.0
    private fun resetPoseDiagnostic(stamp:Long) {
        diagStart=stamp;diagOffset=yawOffset
        for(i in 0..2){
            diagDelta[i]=0.0;diagLast[i]=angles[i].toDouble();diagMin[i]=0.0;diagMax[i]=0.0
        }
    }
    private fun logPoseDiagnostic(stamp:Long) {
        if(!loginMode)return
        if(diagStart==0L || lastStamp==0L){resetPoseDiagnostic(stamp);return}
        for(i in 0..2){
            val a=angles[i].toDouble()
            var delta=a-diagLast[i]
            while(delta>180)delta-=360
            while(delta< -180)delta+=360
            diagDelta[i]+=delta;diagLast[i]=a
            diagMin[i]=minOf(diagMin[i],diagDelta[i]);diagMax[i]=maxOf(diagMax[i],diagDelta[i])
        }
        val dt=(stamp-diagStart)/1e9
        if(dt>=10.0){
            val applied=(yawOffset-diagOffset)/dt
            Log.i("PMSW",String.format(java.util.Locale.ROOT,
                "DRIFT bias=%.6f rawYaw=%.6f appliedYaw=%.6f residualYaw=%.6f rollSlope=%.6f pitchSlope=%.6f rollRange=%.3f pitchRange=%.3f duration=%.2f",
                bias,diagDelta[2]/dt,applied,diagDelta[2]/dt-applied,diagDelta[0]/dt,diagDelta[1]/dt,
                diagMax[0]-diagMin[0],diagMax[1]-diagMin[1],dt))
            resetPoseDiagnostic(stamp)
        }
    }
    private var holdSince = 0L
    var phase = Phase.WAITING
        private set
    var index = 0
        private set
    var relative: DoubleArray? = null
        private set
    private fun tr(id: Int) = localized.getString(id)
    fun busy() = worker?.isAlive == true
    fun title() = tr(when (phase) {
        Phase.WAITING,Phase.READY -> R.string.preview_guide_title
        Phase.MOVE,Phase.RETURN,Phase.REVIEW -> R.string.preview_guide_tracking
        Phase.SENSITIVITY -> R.string.preview_sensitivity_title
        Phase.DRIFT -> R.string.preview_guide_drift_title
        Phase.DONE -> R.string.preview_guide_done
        Phase.ERROR -> R.string.preview_guide_error
    })
    fun instruction() = when(phase) {
        Phase.WAITING -> tr(R.string.preview_guide_wait)
        Phase.READY -> tr(R.string.preview_guide_body)
        Phase.MOVE -> tr(moves[index].label)
        Phase.RETURN -> tr(R.string.preview_guide_return)
        Phase.REVIEW -> tr(R.string.preview_guide_review)
        Phase.SENSITIVITY -> tr(R.string.preview_sensitivity_body)
        Phase.DRIFT -> tr(R.string.preview_guide_drift_body)
        Phase.DONE -> tr(R.string.preview_guide_complete)
        Phase.ERROR -> tr(R.string.preview_guide_error_body)
    }
    fun hudInstruction() = when(phase) {
        Phase.READY -> tr(R.string.preview_guide_hud_center)
        Phase.DRIFT -> tr(R.string.preview_guide_hud_drift)
        else -> instruction()
    }
    fun arrow() = when(phase) {
        Phase.MOVE -> moves[index].arrow
        Phase.RETURN -> "◎"
        else -> ""
    }
    private fun setPhase(next: Phase) {
        clearRecenterCountdown()
        phase=next
        holdSince=0L
        if(next==Phase.SENSITIVITY) {
            LivePose.setTapSensitivity(tapSensitivity)
            LivePose.setTapDetection(tapGestureEnabled)
        } else if(!loginMode) {
            LivePose.setTapDetection(false)
        }
        LivePose.setTapTraceEnabled(next==Phase.SENSITIVITY)
        if(next==Phase.SENSITIVITY) {
            resetSensitivityDwell();tapFeedbackUntil=0L;sensitivityStarted=false
        }
        Log.i("PMSW","GUIDE phase=$phase step=$index")
        changed()
    }
    private fun rotation() = PoseProjection.viaSdk(angles[0].toDouble(),angles[1].toDouble(),angles[2]-yawOffset,false,false)
    /** Reference is explicitly chosen by the user, never the desk orientation. */
    fun center(): Boolean {
        if(!active || LivePose.latestStamped(angles) <= 0L) return false
        if(!loginMode)LivePose.setTapDetection(false)
        yawOffset=0.0
        lastStamp=0L;diagStart=0L
        anchor=rotation()
        relative=PoseProjection.relative(anchor,anchor)
        index=0
        setPhase(Phase.MOVE)
        return true
    }
    fun confirmTracking() {
        if(phase != Phase.REVIEW) return
        if(LivePose.latestStamped(angles) <= 0L) return
        // A separate user-confirmed starting pose for the stationary drift check.
        yawOffset=0.0; lastStamp=0L
        anchor=rotation()
        setPhase(Phase.DRIFT)
    }
    fun confirmDrift() {
        if(phase!=Phase.DRIFT || LivePose.latestStamped(angles)<=0L)return
        yawOffset=0.0;lastStamp=0L
        anchor=rotation();relative=PoseProjection.relative(anchor,anchor)
        setPhase(Phase.SENSITIVITY)
    }
    fun start() {
        if(active) return
        active=true
        if(loginMode){LivePose.setTapSensitivity(tapSensitivity);LivePose.setTapDetection(tapGestureEnabled)} else LivePose.setTapDetection(false)
        openedAt=System.nanoTime()
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        handler.post(tick)
    }
    fun close() {
        active=false
        clearRecenterCountdown()
        LivePose.setTapTraceEnabled(false)
        LivePose.setTapDetection(false)
        handler.removeCallbacks(tick)
        poseSession?.cancel()
        val old = presentation
        presentation=null; panel=null
        old?.setOnDismissListener(null)
        try { old?.dismiss() } catch (e: IllegalArgumentException) {
            Log.w("PMSW","GUIDE display already removed",e)
        }
        loginPoseListener?.invoke(null)
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private fun fail() {
        close()
        if(!loginMode) setPhase(Phase.ERROR) else Log.w("PMSW","LOGIN pose tracking stopped")
    }
    private val tick = object: Runnable {
        override fun run() {
            if(!active) return
            val now=System.nanoTime()
            if(restartingLogin) {
                if(worker?.isAlive==true) {
                    if(now-openedAt>5_000_000_000L) { fail(); return }
                    handler.postDelayed(this,50); return
                }
                worker=null
                restartingLogin=false
            }
            if(worker==null) {
                if(!canStart() || LivePose.busy()) {
                    if(now-openedAt>5_000_000_000L) { fail(); return }
                    handler.postDelayed(this,50); return
                }
                val usb=activity.getSystemService(UsbManager::class.java)
                val device=usb.deviceList.values.firstOrNull { it.vendorId==0x35ca && it.productId==0x1301 }
                val display=activity.getSystemService(DisplayManager::class.java)
                    .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
                    .firstOrNull { it.isValid && it.name.contains("VITURE",true) }
                if(device==null || display==null || !usb.hasPermission(device)) { fail(); return }
                try {
                    if(!loginMode) {
                    val p=Presentation(activity,display)
                    val view=GuidePanel(p.context,this@GuidedPoseCheck)
                    panel=view
                    p.setContentView(view)
                    p.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    p.setOnDismissListener { if(active) fail() }
                    presentation=p
                    p.show()
                    }
                    val session=LivePose.acquire() ?: run { fail(); return }
                    poseSession=session
                    openedAt=now
                    worker=Thread {
                        val rc=try{session.run(usb,device)}catch(_:Throwable){-99}
                        Log.i("PMSW","GUIDE SDK stopped rc=$rc")
                        val finished=Thread.currentThread()
                        handler.post { if(active && !restartingLogin && worker===finished) fail() }
                    }.apply{ name="PMSW-guide"; start() }
                }catch(_:Throwable){ poseSession?.abandon(); fail(); return }
            }
            val stamp=if(active) LivePose.latestStamped(angles) else 0L
            if(stamp>0 && stamp!=lastStamp) {
                if(phase==Phase.WAITING) { acceptedAt=now; setPhase(Phase.READY) }
                if(loginMode && anchor==null) {
                    yawOffset=0.0; lastStamp=0L; anchor=rotation()
                }
                if(anchor!=null) {
                    if(lastStamp>0) {
                        val dt=((stamp-lastStamp)/1e9).coerceIn(0.0,.25)
                        // Experimental body-axis projection; no device-specific fixed fallback.
                        yawOffset += bias * cos(Math.toRadians(angles[0].toDouble())) *
                            cos(Math.toRadians(angles[1].toDouble())) * dt
                    }
                    relative=PoseProjection.relative(rotation(),anchor!!)
                    val r=relative!!
                    // Angles of the anchored target in the live camera frame.
                    val offsets=doubleArrayOf(
                        Math.toDegrees(atan2(r[2],r[8])),
                        Math.toDegrees(atan2(r[5],r[8])),
                        Math.toDegrees(atan2(-r[3],r[0]))
                    )
                    if(handleOutside(r,now)) {
                        // Freeze directional choices until the grid is visible again.
                        if(phase==Phase.SENSITIVITY && LivePose.takeTapRecenter())
                            tapFeedbackUntil=now+750_000_000L
                    }
                    else if(phase==Phase.SENSITIVITY) sensitivityStep(r,now)
                    else {
                    val condition=when(phase) {
                        Phase.MOVE -> offsets[moves[index].axis]*moves[index].sign >= PreviewTokens.guideMoveDegrees
                        Phase.RETURN -> offsets.all{abs(it)<=PreviewTokens.guideReturnDegrees}
                        else -> false
                    }
                    if(condition) {
                        if(holdSince==0L) holdSince=now
                        if(now-holdSince>=PreviewTokens.guideHoldNs) {
                            if(phase==Phase.MOVE) setPhase(Phase.RETURN)
                            else {
                                index++
                                setPhase(if(index==moves.size) Phase.DRIFT else Phase.MOVE)
                            }
                        }
                    } else holdSince=0L
                    }
                }
                logPoseDiagnostic(stamp)
                lastStamp=stamp
                panel?.invalidate()
                if(loginMode) {
                    if(tapGestureEnabled && LivePose.takeTapRecenter() && recenterLogin())
                        Log.i("PMSW","TAP experimental single-tap recenter")
                    loginPoseListener?.invoke(relative)
                }
            } else if((lastStamp==0L && now-openedAt>5_000_000_000L) ||
                (lastStamp>0L && now-lastStamp>5_000_000_000L)) { fail(); return }
            handler.postDelayed(this,16)
        }
    }
    private class GuidePanel(ctx: Context, private val guide: GuidedPoseCheck):View(ctx) {
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        private val points=FloatArray(12)
        private val path=Path()
        private val sensitivityBoard=SensitivityBoard()
        private val boundaryHud=GuideBoundaryHud()
        override fun onDraw(c: Canvas) {
            c.drawColor(Color.BLACK)
            val cx=width/2f; val cy=height/2f; val f=(width*MOTION_SCALE).toFloat()
            paint.color=PreviewTokens.white
            paint.style=Paint.Style.STROKE
            paint.strokeWidth=(width/PreviewTokens.guideStrokeDivisor).coerceAtLeast(2f)
            val r=guide.relative
            if(r!=null && guide.recenterRemainingNs==0L &&
                guide.phase in listOf(Phase.MOVE,Phase.RETURN,Phase.REVIEW,Phase.DRIFT)){
                boundaryHud.drawZone(c,r,width.toFloat(),height.toFloat(),guide.dangerLimitX(),guide.dangerLimitY(width.toFloat(),height.toFloat()))
                paint.color=PreviewTokens.white;paint.style=Paint.Style.STROKE
            }
            if(r!=null && guide.phase!=Phase.SENSITIVITY) {
                val w=PreviewTokens.guideFrameHalfWidth; val h=PreviewTokens.guideFrameHalfHeight
                if(PoseProjection.project(r,-w,-h,cx,cy,f,points,0) &&
                    PoseProjection.project(r,w,-h,cx,cy,f,points,2) &&
                    PoseProjection.project(r,w,h,cx,cy,f,points,4) &&
                    PoseProjection.project(r,-w,h,cx,cy,f,points,6)) {
                    path.reset();path.moveTo(points[0],points[1])
                    for(i in 1..3) path.lineTo(points[i*2],points[i*2+1])
                    path.close();c.drawPath(path,paint)
                    c.drawLine((points[0]+points[2])/2,(points[1]+points[3])/2,
                        (points[4]+points[6])/2,(points[5]+points[7])/2,paint)
                    c.drawLine((points[0]+points[6])/2,(points[1]+points[7])/2,
                        (points[2]+points[4])/2,(points[3]+points[5])/2,paint)
                }
            }
            // Head-locked reticle is the exact optical center; the cross belongs to the anchored frame.
            if(r!=null && guide.phase!=Phase.SENSITIVITY && guide.recenterRemainingNs==0L) {
                paint.color=PreviewTokens.orange
                paint.style=Paint.Style.STROKE
                paint.strokeWidth=(width/PreviewTokens.guideStrokeDivisor).coerceAtLeast(2f)
                c.drawCircle(cx,cy,width*PreviewTokens.guideReticleFraction,paint)
            }
            paint.color=PreviewTokens.white
            paint.style=Paint.Style.FILL; paint.textAlign=Paint.Align.CENTER
            paint.typeface=android.graphics.Typeface.create(PreviewTokens.bodyTypeface,android.graphics.Typeface.NORMAL)
            paint.textSize=height*PreviewTokens.guideHudTextFraction
            if(guide.phase==Phase.SENSITIVITY) {
                if(guide.recenterRemainingNs>0L)
                    boundaryHud.drawWarning(c,width.toFloat(),height.toFloat(),guide.recenterRemainingNs,guide.localized)
                else {
                    sensitivityBoard.draw(c,r,width.toFloat(),height.toFloat(),guide.localized,
                        guide.tapSensitivity,guide.sensitivityHit,guide.sensitivityProgress,guide.sensitivityFeedback(),guide.sensitivityStarted)
                    if(r!=null)boundaryHud.drawZone(c,r,width.toFloat(),height.toFloat(),guide.dangerLimitX(),guide.dangerLimitY(width.toFloat(),height.toFloat()))
                }
                return
            }
            if(guide.recenterRemainingNs>0L){
                boundaryHud.drawWarning(c,width.toFloat(),height.toFloat(),guide.recenterRemainingNs,guide.localized)
                return
            }
            val arrow=guide.arrow()

            paint.textSize=height*PreviewTokens.guideHudTextFraction
            val text=if(arrow.isNotEmpty()) "$arrow  ${guide.hudInstruction()}" else guide.hudInstruction()
            val words=if(text.contains('\n')) text.lines() else if(text.length>42 && guide.localized.resources.configuration.locales[0].language=="ja")
                text.chunked(24) else if(text.length>65) text.chunked(60) else listOf(text)
            for((i,line) in words.withIndex()) c.drawText(line,cx,height*.84f+i*paint.textSize*1.25f,paint)
        }
    }
}