package com.prevalmam.pmsw.rdp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import kotlin.math.max

private fun targetX(id:Int,w:Float)=w*when(id){
    1->PreviewTokens.sensitivityTargetLeft
    2->PreviewTokens.sensitivityTargetRight
    else->.5f
}
private fun targetY(id:Int,h:Float)=h*when(id){
    3->PreviewTokens.sensitivityTargetUp
    4->PreviewTokens.sensitivityTargetDown
    else->.5f
}
internal fun sensitivityTargetAt(x:Float,y:Float,w:Float,h:Float):Int {
    val radius=h*PreviewTokens.sensitivityTargetRadius
    for(id in 1..4){
        val dx=x-targetX(id,w);val dy=y-targetY(id,h)
        if(dx*dx+dy*dy<=radius*radius)return id
    }
    return 0
}

/** Graph/targets are drawn on one anchored 3DoF plane, reticle is head-locked.
 * Hit testing uses the inverse projection of the center ray, not yaw thresholds.
 */
internal class SensitivityBoard {
    private val chart=TapTraceChart()
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val transform=Matrix()
    private val src=FloatArray(8)
    private val dst=FloatArray(8)

    private val labels=intArrayOf(R.string.preview_sensitivity_less,R.string.preview_sensitivity_more,
        R.string.preview_sensitivity_reset,R.string.preview_sensitivity_confirm)
    private val arrows=arrayOf("←","→","↑","↓")
    fun draw(c:Canvas,r:DoubleArray?,w:Float,h:Float,ctx:Context,level:Int,hit:Int,progress:Float,detected:Boolean,started:Boolean) {
        if(r==null || w<=0 || h<=0)return
        val cx=w/2;val cy=h/2;val f=(w*MOTION_SCALE).toFloat()
        src[0]=0f;src[1]=0f;src[2]=w;src[3]=0f;src[4]=w;src[5]=h;src[6]=0f;src[7]=h
        for(i in 0..3)if(!PoseProjection.project(r,(src[i*2]-cx).toDouble()/f,
            (src[i*2+1]-cy).toDouble()/f,cx,cy,f,dst,i*2))return
        if(!dst.all{it.isFinite()} || !transform.setPolyToPoly(src,0,dst,0,4))return
        val gl=w*PreviewTokens.sensitivityGraphLeft;val gr=w*PreviewTokens.sensitivityGraphRight
        val gt=h*PreviewTokens.sensitivityGraphTop;val gb=h*PreviewTokens.sensitivityGraphBottom
        val radius=h*PreviewTokens.sensitivityTargetRadius
        val stroke=max(2f,w/PreviewTokens.guideStrokeDivisor)
        val save=c.save()
        c.concat(transform)
        if(!started){
            paint.color=PreviewTokens.white;paint.style=Paint.Style.FILL
            paint.typeface=Typeface.create(PreviewTokens.bodyTypeface,Typeface.BOLD)
            paint.textAlign=Paint.Align.CENTER
            paint.textSize=h*PreviewTokens.guideHudTextFraction
            c.drawText(ctx.getString(R.string.preview_sensitivity_first_tap),cx,h*.43f,paint)
            c.restoreToCount(save)
            paint.color=PreviewTokens.orange;paint.style=Paint.Style.STROKE;paint.strokeWidth=stroke
            c.drawCircle(cx,cy,w*PreviewTokens.guideReticleFraction,paint)
            return
        }
        c.save();c.translate(gl,gt)
        chart.draw(c,gr-gl,gb-gt,ctx,level,detected)
        c.restore()
        for(id in 1..4){
            val x=targetX(id,w);val y=targetY(id,h)
            paint.color=if(hit==id) PreviewTokens.orange else PreviewTokens.white
            paint.style=Paint.Style.STROKE;paint.strokeWidth=stroke
            c.drawCircle(x,y,radius,paint)
            if(hit==id){
                paint.strokeWidth=stroke*2.2f
                c.drawArc(x-radius,y-radius,x+radius,y+radius,-90f,360f*progress,false,paint)
            }
            paint.style=Paint.Style.FILL;paint.textAlign=Paint.Align.CENTER
            paint.typeface=Typeface.create(PreviewTokens.bodyTypeface,Typeface.NORMAL)
            paint.textSize=h*PreviewTokens.sensitivityTargetArrow
            c.drawText(arrows[id-1],x,y-h*.008f,paint)
            paint.textSize=h*PreviewTokens.sensitivityTargetText
            c.drawText(ctx.getString(labels[id-1]),x,y+h*.035f,paint)
        }
        paint.style=Paint.Style.FILL;paint.color=PreviewTokens.white
        paint.textAlign=Paint.Align.CENTER
        paint.typeface=Typeface.create(PreviewTokens.bodyTypeface,Typeface.NORMAL)
        paint.textSize=h*PreviewTokens.sensitivityTargetText

        c.drawText(ctx.getString(R.string.preview_sensitivity_dwell_hint),cx,h*.781f,paint)
        c.restoreToCount(save)
        paint.color=PreviewTokens.orange
        paint.strokeWidth=stroke
        paint.style=if(hit>0)Paint.Style.FILL else Paint.Style.STROKE
        c.drawCircle(cx,cy,w*PreviewTokens.guideReticleFraction,paint)
    }
}