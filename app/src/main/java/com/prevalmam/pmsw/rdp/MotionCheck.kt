package com.prevalmam.pmsw.rdp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import android.view.View
import kotlin.math.abs
import kotlin.math.max

internal object RefreshControl {
    init { System.loadLibrary("pmsw") }
    private external fun select(pid: Int, fd: Int, hz: Int): Int
    fun request(usb: UsbManager, device: UsbDevice, hz: Int): Int {
        val conn = usb.openDevice(device) ?: return -2
        return try { select(device.productId, conn.fileDescriptor, hz) } finally { conn.close() }
    }
}

internal const val MOTION_TEXT = "PMSW  0123456789  AaBb"
internal const val MOTION_SCALE = 1.2

/** This is draw cadence, not a measurement of photons or end-to-end latency. */
internal class DrawCadence(private val label: String) {
    private var start = 0L
    private var previous = 0L
    private var n = 0
    private var late = 0
    private var longest = 0L
    private var freq = 0f
    fun frame(now: Long, modeHz: Float) {
        if (start == 0L || abs(modeHz-freq)>.5f || now-previous>500_000_000L) {
            start=now; previous=now; n=0; late=0; longest=0; freq=modeHz
            return
        }
        val dt = now-previous
        previous=now
        n++
        longest=max(longest,dt)
        if (freq>1 && dt>1.5e9/freq) late++
        if (now-start>=3_000_000_000L) {
            Log.i("PMSW","CADENCE "+label+" output="+freq+" draws/sec="+(n*1e9/(now-start))+
                " gaps>1.5frames="+late+"/"+n+" maxGapMs="+(longest/1e6))
            start=now; n=0; late=0; longest=0
        }
    }
}

/** Moves a card at constant speed with the head stationary, without consulting the IMU. */
internal class MotionCheck(context: Context): View(context) {
    private val pen=Paint(Paint.ANTI_ALIAS_FLAG)
    private val start=System.nanoTime()
    private val cadence=DrawCadence("moving-card")
    override fun onDraw(c: Canvas) {
        val now=System.nanoTime()
        val hz=display?.mode?.refreshRate ?: 0f
        cadence.frame(now,hz)
        c.drawColor(Color.BLACK)
        val cx=width/2f
        val cy=height/2f
        val half=(width*.25f).coerceAtLeast(1f)
        val phase=(((now-start)*1e-9*480.0) % (4*half)).toFloat()
        val x=cx+(if(phase<=2*half) phase-half else 3*half-phase)
        val w=(width*MOTION_SCALE*.23).toFloat()
        val h=w*400/680
        pen.color=0xff102938.toInt()
        pen.style=Paint.Style.FILL
        c.drawRoundRect(x-w,cy-h,x+w,cy+h,18f,18f,pen)
        pen.color=0xff88e6d7.toInt()
        pen.style=Paint.Style.STROKE
        pen.strokeWidth=4f
        c.drawRoundRect(x-w,cy-h,x+w,cy+h,18f,18f,pen)
        pen.style=Paint.Style.FILL
        pen.textAlign=Paint.Align.CENTER
        pen.textSize=w*43/340
        c.drawText(MOTION_TEXT,x,cy+pen.textSize*.35f,pen)
        pen.color=Color.LTGRAY
        pen.textSize=34f
        c.drawText("Head still / moving card   -   output "+"%.0f".format(java.util.Locale.US,hz)+" Hz",cx,height*.14f,pen)
        if(isAttachedToWindow)postInvalidateOnAnimation()
    }
}

/** Shared stimulus: identical logical width, luminance value and length in all three modes. */
internal object LineStimulus {
    fun halfLength(width: Int): Float = (width * MOTION_SCALE * .23 * 400 / 680).toFloat()
    fun draw(canvas: Canvas, paint: Paint, x: Float, y: Float, dx: Float, dy: Float, width: Int) {
        val length = kotlin.math.hypot(dx,dy)
        if(length<.001f) return
        val factor=halfLength(width)/length
        paint.color=0xffdce8e6.toInt()
        paint.style=Paint.Style.STROKE
        paint.strokeWidth=4f
        paint.strokeCap=Paint.Cap.BUTT
        canvas.drawLine(x-dx*factor,y-dy*factor,x+dx*factor,y+dy*factor,paint)
    }
}

internal class LineCheck(context: Context, private val moving: Boolean): View(context) {
    private val pen=Paint(Paint.ANTI_ALIAS_FLAG)
    private val start=System.nanoTime()
    private val cadence=DrawCadence("moving-line")
    private var logged=false
    override fun onDraw(c: Canvas) {
        val now=System.nanoTime()
        val hz=display?.mode?.refreshRate ?: 0f
        if(!logged) {
            logged=true
            Log.i("PMSW","LINE frame mode="+(if(moving) "moving" else "static")+" size="+width+"x"+height+" output="+hz)
        }
        val half=(width*.25f).coerceAtLeast(1f)
        val phase=(((now-start)*1e-9*480.0) % (4*half)).toFloat()
        val offset=if(!moving) 0f else if(phase<=2*half) phase-half else 3*half-phase
        c.drawColor(Color.BLACK)
        LineStimulus.draw(c,pen,width/2f+offset,height/2f,0f,1f,width)
        if(moving) {
            cadence.frame(now,hz)
            if(isAttachedToWindow)postInvalidateOnAnimation()
        }
    }
}
