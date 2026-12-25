package com.prevalmam.pmsw.rdp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Shader
import kotlin.math.abs

/** Same anchored danger boundary and warning for every setup screen. */
internal class GuideBoundaryHud {
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val dangerZone=GuideDangerZone()
    private val safePoints=FloatArray(24)
    private val dangerPath=Path()
    private val stripeTransform=Matrix()
    private val stripeSrc=FloatArray(8)
    private val stripeDst=FloatArray(8)
    private var stripe:LinearGradient?=null
    private var stripeSize=0f
    private fun stripes(r:DoubleArray,w:Float,h:Float):LinearGradient {
        val size=h*PreviewTokens.guideDangerStripeFraction
        if(stripe==null || stripeSize!=size){
            stripeSize=size
            stripe=LinearGradient(0f,0f,size,size,
                intArrayOf(PreviewTokens.yellow,PreviewTokens.yellow,PreviewTokens.ink,PreviewTokens.ink),
                floatArrayOf(0f,.5f,.5f,1f),Shader.TileMode.REPEAT)
        }
        val f=(w*MOTION_SCALE).toFloat()
        val cx=w/2;val cy=h/2
        stripeSrc[0]=0f;stripeSrc[1]=0f;stripeSrc[2]=w;stripeSrc[3]=0f
        stripeSrc[4]=w;stripeSrc[5]=h;stripeSrc[6]=0f;stripeSrc[7]=h
        var valid=true
        for(i in 0..3){
            if(!PoseProjection.project(r,(stripeSrc[i*2]-cx).toDouble()/f,
                (stripeSrc[i*2+1]-cy).toDouble()/f,cx,cy,f,stripeDst,i*2)){valid=false;break}
        }
        if(!valid || !stripeTransform.setPolyToPoly(stripeSrc,0,stripeDst,0,4))stripeTransform.reset()
        return stripe!!.apply{setLocalMatrix(stripeTransform)}
    }
    fun drawZone(c:Canvas,r:DoubleArray,w:Float,h:Float,lx:Double,ly:Double) {
        val n=dangerZone.outline(r,lx,ly,
            w,h,(w*MOTION_SCALE).toFloat(),safePoints)
        dangerPath.reset();dangerPath.fillType=Path.FillType.EVEN_ODD
        dangerPath.addRect(0f,0f,w,h,Path.Direction.CW)
        if(n>=3){
            dangerPath.moveTo(safePoints[0],safePoints[1])
            for(i in 1 until n)dangerPath.lineTo(safePoints[i*2],safePoints[i*2+1])
            dangerPath.close()
        }
        paint.style=Paint.Style.FILL;paint.alpha=PreviewTokens.guideDangerBandAlpha
        paint.shader=stripes(r,w,h)
        c.drawPath(dangerPath,paint)
        paint.shader=null
        paint.color=PreviewTokens.yellow;paint.alpha=255;paint.style=Paint.Style.STROKE
        paint.strokeWidth=(w/PreviewTokens.guideStrokeDivisor).coerceAtLeast(2f)
        // Do not stroke the edges introduced by clipping against the physical viewport.
        for(i in 0 until n){
            val j=(i+1)%n
            val x0=safePoints[i*2];val y0=safePoints[i*2+1]
            val x1=safePoints[j*2];val y1=safePoints[j*2+1]
            val clipped=(abs(x0)<.1f && abs(x1)<.1f) ||
                (abs(x0-w)<.1f && abs(x1-w)<.1f) ||
                (abs(y0)<.1f && abs(y1)<.1f) ||
                (abs(y0-h)<.1f && abs(y1-h)<.1f)
            if(!clipped)c.drawLine(x0,y0,x1,y1,paint)
        }
        paint.alpha=255
    }
    fun drawWarning(c:Canvas,w:Float,h:Float,remainingNs:Long,ctx:Context) {
        val cx=w/2
        val top=h*.26f
        val bottom=h*.74f
        val left=w*PreviewTokens.guideWarningSideFraction
        val right=w-left
        val corner=h*PreviewTokens.guideWarningCornerFraction
        paint.color=PreviewTokens.red
        paint.style=Paint.Style.STROKE
        paint.strokeWidth=(w/PreviewTokens.guideStrokeDivisor).coerceAtLeast(2f)*PreviewTokens.guideWarningStrokeFactor
        // Static corner brackets, no flashing or full-field color.
        for(xx in floatArrayOf(left,right))for(yy in floatArrayOf(top,bottom)){
            val sx=if(xx==left)1f else -1f; val sy=if(yy==top)1f else -1f
            c.drawLine(xx,yy,xx+sx*corner,yy,paint)
            c.drawLine(xx,yy,xx,yy+sy*corner,paint)
        }
        paint.style=Paint.Style.FILL;paint.textAlign=Paint.Align.CENTER
        paint.typeface=android.graphics.Typeface.create(PreviewTokens.bodyTypeface,android.graphics.Typeface.BOLD)
        paint.textSize=h*PreviewTokens.guideHudTextFraction
        c.drawText(ctx.getString(R.string.preview_guide_out_of_bounds),cx,h*.355f,paint)
        paint.color=PreviewTokens.orange
        paint.typeface=android.graphics.Typeface.create(PreviewTokens.monoTypeface,android.graphics.Typeface.BOLD)
        paint.textSize=h*PreviewTokens.guideWarningTimerFraction
        val timer=String.format(java.util.Locale.ROOT,"%05.2f [s]",remainingNs/1e9)
        c.drawText(timer,cx,h*.49f,paint)
        paint.color=PreviewTokens.white
        paint.typeface=android.graphics.Typeface.create(PreviewTokens.bodyTypeface,android.graphics.Typeface.NORMAL)
        paint.textSize=h*PreviewTokens.guideHudTextFraction
        c.drawText(ctx.getString(R.string.preview_guide_auto_recenter_label),cx,h*.585f,paint)
        paint.textSize=h*PreviewTokens.guideWarningCaptionFraction
        c.drawText(ctx.getString(R.string.preview_guide_auto_cancel),cx,h*.65f,paint)
        paint.textSize=h*PreviewTokens.guideHudTextFraction
    }
}
