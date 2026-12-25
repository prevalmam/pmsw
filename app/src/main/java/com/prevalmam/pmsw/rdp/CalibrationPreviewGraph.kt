package com.prevalmam.pmsw.rdp

import android.content.Context
import android.graphics.*
import android.view.View
import java.util.Locale
import kotlin.math.*

/** Measured yaw displacement and fit residual. Never fabricates measurements. */
internal class CalibrationPreviewGraph(context: Context) : View(context) {
    private val ink=PreviewTokens.ink
    private val gray=PreviewTokens.gray
    private val orange=PreviewTokens.orange
    private val red=PreviewTokens.red
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val density=resources.displayMetrics.density
    private val scaledDensity=resources.displayMetrics.scaledDensity
    private var points: List<CalibrationAnalysis.Point> = emptyList()
    private var result: CalibrationAnalysis.Result? = null
    fun update(samples:List<CalibrationAnalysis.Point>,outcome:CalibrationAnalysis.Result?=null) {
        points=samples;result=outcome;invalidate()
    }
    private fun dp(n:Float)=n*density

    override fun onDraw(canvas:Canvas) {
        super.onDraw(canvas)
        val left=dp(PreviewTokens.chartLeftInset);val right=width-dp(PreviewTokens.chartRightInset);val top=dp(PreviewTokens.chartTopInset);val bottom=height-dp(PreviewTokens.chartBottomInset)
        if(right<=left || bottom<=top)return
        val values=points.map{it.yaw}.toMutableList()
        val fit=result
        if(fit!=null && fit.ok())points.filter{it.seconds>=20.0}.forEach{
            val trend=fit.slope*it.seconds+fit.intercept
            values.add(trend);values.add(it.yaw-trend)
        }
        values.add(0.0)
        val low=values.minOrNull() ?: 0.0
        val high=values.maxOrNull() ?: 0.0
        val rough=((high-low)/4.0).coerceAtLeast(.05)
        val order=10.0.pow(floor(log10(rough)))
        val step=(listOf(1.0,2.0,2.5,5.0,10.0).firstOrNull{it*order>=rough} ?: 10.0)*order
        val yMin=floor(low/step)*step
        val yMax=(ceil(high/step)*step).coerceAtLeast(yMin+step)
        fun x(t:Double)=left+(right-left)*(t/35.0).toFloat()
        fun y(v:Double)=bottom-(bottom-top)*((v-yMin)/(yMax-yMin)).toFloat()

        paint.typeface=Typeface.create(PreviewTokens.monoTypeface,Typeface.NORMAL)
        paint.textSize=PreviewTokens.small*scaledDensity
        paint.style=Paint.Style.FILL
        paint.color=ink
        paint.textAlign=Paint.Align.CENTER
        canvas.save()
        canvas.rotate(-90f,dp(PreviewTokens.chartVerticalLabelInset),(top+bottom)/2)
        canvas.drawText("Yaw [deg]",dp(PreviewTokens.chartVerticalLabelInset),(top+bottom)/2,paint)
        canvas.restore()
        canvas.drawText("Time [s]",(left+right)/2,height-dp(PreviewTokens.chartHorizontalLabelInset),paint)
        paint.strokeWidth=dp(PreviewTokens.chartAxisStroke)
        paint.style=Paint.Style.STROKE
        canvas.drawRect(left,top,right,bottom,paint)
        paint.style=Paint.Style.FILL
        val tickCount=round((yMax-yMin)/step).toInt().coerceAtMost(12)
        for(i in 0..tickCount){
            val v=yMin+i*step;val py=y(v)
            paint.color=ink
            canvas.drawLine(left,py,left+dp(PreviewTokens.chartTickLength),py,paint)
            canvas.drawLine(right,py,right-dp(PreviewTokens.chartTickLength),py,paint)
            paint.textAlign=Paint.Align.RIGHT
            val tick=String.format(Locale.ROOT,"%.2f",if(abs(v)<.000001)0.0 else v).trimEnd('0').trimEnd('.')
            canvas.drawText(tick,left-dp(PreviewTokens.chartTickLabelXOffset),py+dp(PreviewTokens.chartTickLength),paint)
        }
        for(v in listOf(0.0,10.0,20.0,30.0,35.0)){
            val px=x(v)
            canvas.drawLine(px,bottom,px,bottom-dp(PreviewTokens.chartTickLength),paint)
            canvas.drawLine(px,top,px,top+dp(PreviewTokens.chartTickLength),paint)
            paint.textAlign=Paint.Align.CENTER
            canvas.drawText(v.toInt().toString(),px,bottom+dp(PreviewTokens.chartTickLabelYOffset),paint)
        }
        // The dashed vertical marker separates settling and fitting.
        paint.color=gray;paint.style=Paint.Style.STROKE;paint.strokeWidth=dp(PreviewTokens.chartAxisStroke)
        paint.pathEffect=DashPathEffect(floatArrayOf(dp(PreviewTokens.chartTickLength),dp(PreviewTokens.chartTickLength)),0f)
        canvas.drawLine(x(20.0),top,x(20.0),bottom,paint)
        paint.pathEffect=null
        fun plot(series:List<CalibrationAnalysis.Point>,color:Int,style:Int,eval:(CalibrationAnalysis.Point)->Double){
            val path=Path();var prev:CalibrationAnalysis.Point?=null
            for(p in series){
                val px=x(p.seconds);val py=y(eval(p))
                if(prev==null || p.seconds-prev.seconds>.25)path.moveTo(px,py) else path.lineTo(px,py)
                prev=p
            }
            paint.color=color;paint.strokeWidth=dp(PreviewTokens.chartDataStroke);paint.style=Paint.Style.STROKE
            paint.pathEffect=linePattern(style,density)
            canvas.drawPath(path,paint);paint.pathEffect=null
        }
        canvas.save()
        canvas.clipRect(left,top,right+dp(PreviewTokens.chartAxisStroke),bottom+dp(PreviewTokens.chartAxisStroke))
        plot(points,ink,0){it.yaw}
        if(fit!=null && fit.ok()){
            val sample=points.filter{it.seconds>=20.0}
            plot(sample,red,1){fit.slope*it.seconds+fit.intercept}
            plot(sample,orange,2){it.yaw-(fit.slope*it.seconds+fit.intercept)}
        }
        canvas.restore()
    }
}
private fun linePattern(style:Int,d:Float):PathEffect?=when(style){
    1->DashPathEffect(floatArrayOf(PreviewTokens.chartFitDash*d,PreviewTokens.chartFitGap*d),0f)
    2->DashPathEffect(floatArrayOf(PreviewTokens.chartResidualDash*d,PreviewTokens.chartResidualGap*d,PreviewTokens.chartResidualDot*d,PreviewTokens.chartResidualGap*d),0f)
    else->null
}
internal class CalibrationLegendSwatch(context:Context,private val color:Int,private val style:Int):View(context){
    private val p=Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas:Canvas){
        val d=resources.displayMetrics.density
        p.color=color;p.strokeWidth=PreviewTokens.chartDataStroke*d;p.style=Paint.Style.STROKE
        p.pathEffect=linePattern(style,d)
        canvas.drawLine(0f,height/2f,width.toFloat(),height/2f,p)
    }
}