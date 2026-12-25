package com.prevalmam.pmsw.rdp

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import java.util.Locale
import kotlin.math.max

/** Display of the actual detector input; no resampling or file logging. */
internal class TapTraceChart {
    private val samples=FloatArray(2048*4)
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val trace=Path()
    private val thresholdPath=Path()
    private val marker=Path()
    private val levels=floatArrayOf(.18257419f,.100f,.05477226f,.030f,.01643168f,.009f,.00492950f)

    private fun fmt(v:Float)=String.format(Locale.ROOT,"%.3f",v).trimEnd('0').trimEnd('.')
    fun draw(c:Canvas,w:Float,h:Float,ctx:Context,level:Int,detected:Boolean) {
        val n=LivePose.readTapTrace(samples)
        val threshold=if(n>0)samples[(n-1)*4+2] else levels[level.coerceIn(1,levels.size)-1]
        val ceiling=PreviewTokens.tapChartCeiling
        val l=w*PreviewTokens.tapChartLeft; val r=w*PreviewTokens.tapChartRight
        val t=h*PreviewTokens.tapChartTop; val b=h*PreviewTokens.tapChartBottom
        val textSize=h*PreviewTokens.tapChartTextFraction
        val tick=textSize*.23f
        val stroke=max(2f,w/PreviewTokens.guideStrokeDivisor)
        fun x(v:Float)=r+(r-l)*v/PreviewTokens.tapChartSeconds
        fun y(v:Float)=b-(b-t)*v.coerceIn(0f,ceiling)/ceiling
        fun line(x1:Float,y1:Float,x2:Float,y2:Float) {
            c.drawLine(x1,y1,x2,y2,paint)
        }
        paint.style=Paint.Style.FILL;paint.color=android.graphics.Color.BLACK
        c.drawRect(0f,0f,w,h,paint)
        paint.color=PreviewTokens.white;paint.style=Paint.Style.STROKE
        paint.strokeWidth=stroke*.5f
        c.drawRect(1f,1f,w-1f,h-1f,paint)
        paint.style=Paint.Style.FILL;paint.textAlign=Paint.Align.CENTER
        paint.typeface=Typeface.create(PreviewTokens.bodyTypeface,Typeface.BOLD)
        paint.textSize=h*PreviewTokens.tapChartTitleFraction
                if(detected)paint.color=PreviewTokens.orange
        val title=ctx.getString(R.string.preview_sensitivity_value,level) +
            if(detected) "   ·   "+ctx.getString(R.string.preview_sensitivity_detected) else ""
        c.drawText(title,w/2f,h*.11f,paint)
        paint.color=PreviewTokens.white
        paint.typeface=Typeface.create(PreviewTokens.bodyTypeface,Typeface.NORMAL)
        paint.textSize=textSize
        paint.color=PreviewTokens.white
        paint.style=Paint.Style.STROKE;paint.strokeWidth=stroke*.5f
        c.drawRect(l,t,r,b,paint)
        for(i in 0..4){
            val py=b-(b-t)*i/4
            line(l,py,l+tick,py);line(r-tick,py,r,py)
            paint.style=Paint.Style.FILL;paint.textAlign=Paint.Align.RIGHT
            c.drawText(fmt(ceiling*i/4),l-tick*2,py+textSize*.30f,paint)
            paint.style=Paint.Style.STROKE
        }
        for(i in 0..5){
            val px=x(-i.toFloat())
            line(px,t,px,t+tick);line(px,b-tick,px,b)
            paint.style=Paint.Style.FILL;paint.textAlign=Paint.Align.CENTER
            c.drawText((-i).toString(),px,b+textSize*1.35f,paint)
            paint.style=Paint.Style.STROKE
        }
        paint.style=Paint.Style.FILL
        paint.textAlign=Paint.Align.CENTER
        c.drawText(ctx.getString(R.string.preview_tap_chart_time),(l+r)/2,h*PreviewTokens.tapChartTimeBaseline,paint)
        paint.textAlign=Paint.Align.LEFT
        c.drawText(ctx.getString(R.string.preview_tap_chart_score),l,h*PreviewTokens.tapChartLegendBaseline,paint)
        paint.color=PreviewTokens.orange;paint.textAlign=Paint.Align.RIGHT
        c.drawText(ctx.getString(R.string.preview_tap_chart_threshold,fmt(threshold)),r,h*PreviewTokens.tapChartLegendBaseline,paint)
        c.save();c.clipRect(l,t,r,b)
        paint.style=Paint.Style.STROKE
        paint.strokeWidth=stroke
        paint.color=PreviewTokens.orange
        paint.pathEffect=DashPathEffect(floatArrayOf(textSize*.45f,textSize*.25f),0f)
        thresholdPath.reset()
        if(n>0){
            thresholdPath.moveTo(x(samples[0]),y(samples[2]))
            for(i in 1 until n){
                val k=i*4
                thresholdPath.lineTo(x(samples[k]),y(samples[k-2]))
                thresholdPath.lineTo(x(samples[k]),y(samples[k+2]))
            }
            thresholdPath.lineTo(r,y(threshold))
        }else{
            thresholdPath.moveTo(l,y(threshold));thresholdPath.lineTo(r,y(threshold))
        }
        c.drawPath(thresholdPath,paint)
        paint.pathEffect=null
        paint.color=PreviewTokens.white
        trace.reset()
        for(i in 0 until n){
            val k=i*4
            val px=x(samples[k]);val py=y(samples[k+1])
            if(i==0 || samples[k]-samples[k-4]>.030f)trace.moveTo(px,py) else trace.lineTo(px,py)
        }
        c.drawPath(trace,paint)
        paint.color=PreviewTokens.orange;paint.style=Paint.Style.FILL
        for(i in 0 until n)if(samples[i*4+3]>0.5f){
            val px=x(samples[i*4]);val s=textSize*.35f
            marker.reset();marker.moveTo(px,t+s*2);marker.lineTo(px-s,t);marker.lineTo(px+s,t);marker.close()
            c.drawPath(marker,paint)
        }
        c.restore()
        paint.color=PreviewTokens.white;paint.textAlign=Paint.Align.RIGHT;paint.style=Paint.Style.FILL
        c.drawText(ctx.getString(R.string.preview_tap_chart_detected),r,t-textSize*.13f,paint)
    }
}