package com.prevalmam.pmsw.rdp
import android.content.Context
import android.graphics.*
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import android.view.View

internal object LivePose {
    init { System.loadLibrary("pmsw") }
    @Volatile @JvmField var stopped = true
    private external fun observe(pid: Int, fd: Int): Int
    external fun latest(angles: FloatArray): Boolean
    external fun latestStamped(angles: FloatArray): Long
    external fun beginTapCapture(targetFd:Int,seconds:Int):Boolean
    external fun endTapCapture():Int
    external fun setTapDetection(enabled:Boolean)
    external fun setTapSensitivity(level:Int)
    external fun setTapTraceEnabled(enabled:Boolean)
    external fun readTapTrace(samples:FloatArray):Int
    external fun takeTapRecenter():Boolean
    // The JNI SDK has a process-wide stop flag and pose buffer. Reserve ownership
    // before starting a worker, and never let a new Activity revive an old worker.
    private var owner: Session? = null
    @Synchronized fun acquire(): Session? {
        if (owner != null) return null
        return Session().also { owner = it; stopped = false }
    }
    @Synchronized fun busy(): Boolean = owner != null
    @Synchronized private fun cancel(session: Session) {
        if (owner === session) stopped = true
    }
    @Synchronized private fun release(session: Session) {
        if (owner === session) {
            stopped = true
            owner = null
        }
    }
    internal class Session {
        fun cancel() = LivePose.cancel(this)
        fun abandon() = LivePose.release(this) // Only if worker was never started.
        fun run(usb: UsbManager, device: UsbDevice): Int {
            try {
                if (stopped) return -1
                val conn = usb.openDevice(device) ?: return -1
                return try {
                    if (stopped) -1 else observe(device.productId, conn.fileDescriptor)
                } finally { conn.close() }
            } finally { LivePose.release(this) }
        }
    }
}

class PosePanel(ctx: Context) : View(ctx) {
    private val angles = FloatArray(3)
    private var anchor: DoubleArray? = null
    private var anchorNs = 0L
    private val card = RectF(2f,2f,678f,398f)
    private val transform = Matrix()
    private val dst = FloatArray(8)
    private val src = floatArrayOf(0f,0f,680f,0f,680f,400f,0f,400f)
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG)
    private var hasLogged = false
    private val cadence = DrawCadence("anchored-card")
    var correction = true
    var yawBias = .0656
    var awaitingCenter = false
    var lineTest = false
    var screenTest = false
    internal var directSession: DirectSession? = null
    private var screenTracking=false
    private var screenModeLogged=false
    fun toggleScreenTracking(): Boolean {
        screenTracking=!screenTracking
        screenModeLogged=false
        if(screenTracking) { anchor=null;recenter() }
        invalidate()
        return screenTracking
    }
    private val screenBounds=RectF(0f,0f,680f,400f)
    private val fixedBounds=RectF()
    private val screenStroke=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=0xff88e6d7.toInt(); style=Paint.Style.STROKE; strokeWidth=2f; textSize=24f }
    private val scalePaint=Paint(Paint.FILTER_BITMAP_FLAG)
    private val cursorPaint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val cursorPath=Path()
    private fun drawMouse(canvas: Canvas,session: DirectSession?,bounds: RectF) {
        if(session?.mouseVisible!=true)return
        val x=bounds.left+bounds.width()*session.mouseX/1920f
        val y=bounds.top+bounds.height()*session.mouseY/1080f
        val size=bounds.width()/165f
        canvas.save()
        canvas.clipRect(bounds)
        cursorPath.reset()
        cursorPath.moveTo(x,y)
        cursorPath.lineTo(x,y+size*1.5f)
        cursorPath.lineTo(x+size*.4f,y+size*1.12f)
        cursorPath.lineTo(x+size*.7f,y+size*1.6f)
        cursorPath.lineTo(x+size*.95f,y+size*1.45f)
        cursorPath.lineTo(x+size*.65f,y+size)
        cursorPath.lineTo(x+size*1.2f,y+size)
        cursorPath.close()
        cursorPaint.style=Paint.Style.STROKE
        cursorPaint.strokeWidth=size*.17f
        cursorPaint.color=Color.BLACK
        canvas.drawPath(cursorPath,cursorPaint)
        cursorPaint.style=Paint.Style.FILL
        cursorPaint.color=Color.WHITE
        canvas.drawPath(cursorPath,cursorPaint)
        canvas.restore()
    }
    private var desk: DeskYawCalibration? = null
    private var requestedAt = 0L
    private var sampleStart = 0L
    private var lastSeconds = -1
    private var deskProgress: ((Int) -> Unit)? = null
    private var deskResult: ((Double?) -> Unit)? = null

    fun startDeskCalibration(progress: (Int) -> Unit, result: (Double?) -> Unit) {
        desk = DeskYawCalibration()
        requestedAt = System.nanoTime()
        awaitingCenter = true
        deskProgress = progress
        deskResult = result
    }

    private fun deskFrame(now: Long, tracking: Boolean, canvas: Canvas, cx: Float, cy: Float) {
        val plan = desk ?: return
        if (tracking && sampleStart == 0L) sampleStart = now
        val sec = if (sampleStart != 0L) (now-sampleStart)*1e-9 else 0.0
        if (tracking) plan.sample(sec, angles[0].toDouble(), angles[1].toDouble(), angles[2].toDouble())
        val left = kotlin.math.ceil(DeskYawCalibration.END-sec).toInt().coerceAtLeast(0)
        if (left != lastSeconds) { lastSeconds=left; deskProgress?.invoke(left) }
        drawNotice(canvas, cx, cy, "Desk calibration: ${left}s")
        if(sec >= DeskYawCalibration.END || (sampleStart == 0L && now-requestedAt > 5_000_000_000L)) {
            val measured = if(sec >= DeskYawCalibration.END) plan.finish() else null
            if(measured != null) yawBias = measured
            desk = null
            deskProgress = null
            deskResult?.invoke(measured)
            deskResult = null
        }
    }

    private fun drawNotice(canvas: Canvas, cx: Float, cy: Float, text: String) {
        pen.textAlign = Paint.Align.CENTER
        pen.textSize = 36f
        pen.color = Color.LTGRAY
        canvas.drawText(text, cx, cy-40f, pen)
    }
    var flipYaw = false
    var flipRoll = false
    var active = false

    fun recenter(): Boolean {
        if (desk != null || !active || !LivePose.latest(angles)) return false
        awaitingCenter = false
        anchor = PoseProjection.viaSdk(angles[0].toDouble(),angles[1].toDouble(),angles[2].toDouble(),flipYaw,flipRoll)
        anchorNs = System.nanoTime()
        Log.i("PMSW","LIVE recenter")
        return true
    }

    private fun drawSharedScreen(canvas: Canvas,cx: Float,cy: Float,f: Float) {
        val session=directSession
        val bitmap=if(session!=null)session.bitmap() else SharedScreen.bitmap
        if(active && bitmap!=null && !screenTracking) {
            val dx=f*.34f; val dy=dx*9f/16f
            fixedBounds.set(cx-dx,cy-dy,cx+dx,cy+dy)
            canvas.drawBitmap(bitmap,null,fixedBounds,scalePaint)
            drawMouse(canvas,session,fixedBounds)
            canvas.drawRect(fixedBounds,screenStroke)
            if(!screenModeLogged) { screenModeLogged=true;Log.i("PMSW","SHARE frame at fixed center") }
        } else if(active && LivePose.latest(angles) && bitmap!=null) {
            if(anchor==null) recenter()
            val ref=anchor
            if(ref!=null) {
                val now=System.nanoTime()
                val yaw=angles[2]-(if(correction) yawBias*(now-anchorNs)*1e-9 else 0.0)
                val r=PoseProjection.relative(PoseProjection.viaSdk(angles[0].toDouble(),
                    angles[1].toDouble(),yaw,flipYaw,flipRoll),ref)
                val w=.34
                val h=w*9/16
                if(PoseProjection.project(r,-w,-h,cx,cy,f,dst,0) &&
                   PoseProjection.project(r,w,-h,cx,cy,f,dst,2) &&
                   PoseProjection.project(r,w,h,cx,cy,f,dst,4) &&
                   PoseProjection.project(r,-w,h,cx,cy,f,dst,6) &&
                   transform.setPolyToPoly(src,0,dst,0,4)) {
                    canvas.save()
                    canvas.concat(transform)
                    canvas.drawBitmap(bitmap,null,screenBounds,scalePaint)
                    drawMouse(canvas,session,screenBounds)
                    canvas.drawRect(1f,1f,679f,399f,screenStroke)
                    canvas.restore()
                    if(!screenModeLogged) {
                        screenModeLogged=true
                        Log.i("PMSW","SHARE frame anchored (content not logged)")
                    }
                }
            }
        }
        if(active) {
            val label=if(session!=null) (if(bitmap==null) "PMSW / connecting RDP" else "PMSW / direct RDP")
                else if(bitmap==null) "PMSW / waiting for share" else if(SharedScreen.dark==true)
                "PMSW / shared picture is dark" else "PMSW / share active"
            drawNotice(canvas,cx,38f+height*.055f,label + if(screenTracking) " / 3DoF" else " / centered")
            postInvalidateOnAnimation()
        }
    }

    private fun drawTrackedLine(canvas: Canvas,cx: Float,cy: Float,f: Float) {
        if(active && LivePose.latest(angles)) {
            if(anchor==null) recenter()
            val ref=anchor
            if(ref!=null) {
                val now=System.nanoTime()
                cadence.frame(now,display?.mode?.refreshRate ?: 0f)
                val yaw=angles[2]-(if(correction) yawBias*(now-anchorNs)*1e-9 else 0.0)
                val cur=PoseProjection.viaSdk(angles[0].toDouble(),angles[1].toDouble(),yaw,flipYaw,flipRoll)
                val r=PoseProjection.relative(cur,ref)
                val h=LineStimulus.halfLength(width)/f
                if(PoseProjection.project(r,0.0,0.0,cx,cy,f,dst,0) &&
                   PoseProjection.project(r,0.0,h.toDouble(),cx,cy,f,dst,2) &&
                   PoseProjection.project(r,0.0,-h.toDouble(),cx,cy,f,dst,4)) {
                    LineStimulus.draw(canvas,pen,dst[0],dst[1],dst[2]-dst[4],dst[3]-dst[5],width)
                    if(!hasLogged) {
                        hasLogged=true
                        Log.i("PMSW","LINE frame mode=tracked size="+width+"x"+height+" output="+display?.mode?.refreshRate)
                    }
                }
            }
        }
        if(active)postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val cx=width/2f
        val cy=height/2f
        val f=(width*MOTION_SCALE).toFloat()
        if(screenTest) {
            drawSharedScreen(canvas,cx,cy,f)
            return
        }
        if(lineTest) {
            drawTrackedLine(canvas,cx,cy,f)
            return
        } // Provisional, not measured against the optics.
        val tracking = active && LivePose.latest(angles)
        if (active && desk != null) {
            deskFrame(System.nanoTime(), tracking, canvas, cx, cy)
        } else if (tracking && awaitingCenter) {
            drawNotice(canvas, cx, cy, "Wear glasses, then recenter")
        } else if (tracking) {
            cadence.frame(System.nanoTime(),display?.mode?.refreshRate ?: 0f)
            if (anchor==null) recenter()
            val ref=anchor
            val yaw=angles[2]-(if (correction) yawBias*(System.nanoTime()-anchorNs)*1e-9 else 0.0)
            val current=PoseProjection.viaSdk(angles[0].toDouble(),angles[1].toDouble(),yaw,flipYaw,flipRoll)
            if (ref!=null) {
                val r=PoseProjection.relative(current,ref)
                val w=.23
                val h=w*400/680
                if (PoseProjection.project(r,-w,-h,cx,cy,f,dst,0)
                    && PoseProjection.project(r,w,-h,cx,cy,f,dst,2)
                    && PoseProjection.project(r,w,h,cx,cy,f,dst,4)
                    && PoseProjection.project(r,-w,h,cx,cy,f,dst,6)
                    && transform.setPolyToPoly(src,0,dst,0,4)) {
                    canvas.save()
                    canvas.concat(transform)
                    pen.color=0xff102938.toInt()
                    canvas.drawRoundRect(card,18f,18f,pen)
                    pen.color=0xff88e6d7.toInt()
                    pen.style=Paint.Style.STROKE
                    pen.strokeWidth=4f
                    canvas.drawRoundRect(card,16f,16f,pen)
                    canvas.drawLine(0f,200f,680f,200f,pen)
                    canvas.drawLine(340f,0f,340f,400f,pen)
                    pen.style=Paint.Style.FILL
                    pen.textAlign=Paint.Align.CENTER
                    pen.textSize=43f
                    canvas.drawText(MOTION_TEXT,340f,216f,pen)
                    canvas.restore()
                    if (!hasLogged) {
                        hasLogged=true
                        Log.i("PMSW","LIVE frame $width x $height projected card")
                    }
                }
            }
        } else {
            pen.textAlign=Paint.Align.CENTER
            pen.textSize=36f
            pen.color=Color.LTGRAY
            canvas.drawText("Waiting for tracking",cx,cy-40f,pen)
        }
        pen.color=0xff778087.toInt()
        pen.strokeWidth=2f
        canvas.drawLine(cx-8,cy,cx+8,cy,pen)
        canvas.drawLine(cx,cy-8,cx,cy+8,pen)
        if (active) postInvalidateOnAnimation()
    }
}
