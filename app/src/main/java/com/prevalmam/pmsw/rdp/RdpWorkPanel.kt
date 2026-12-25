package com.prevalmam.pmsw.rdp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** Display-only RDP frame. Pose and pointer projection are owned by LoginPoseLayout. */
internal class RdpWorkPanel(context:Context, private val session:DirectSession,
    private val connecting:String, initialPercent:Int, private val firstFrame:()->Unit):View(context) {
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    val bounds=RectF()
    var ready=false
        private set
    private var displayPercent=initialPercent.coerceIn(PreviewTokens.workSizeMinPercent,PreviewTokens.workSizeMaxPercent)
    private fun updateBounds(w:Int,h:Int){
        val bw=minOf(w.toFloat(),h*16f/9f)*displayPercent/100f
        val bh=bw*9f/16f
        bounds.set((w-bw)/2,(h-bh)/2,(w+bw)/2,(h+bh)/2)
    }
    fun setDisplayPercent(percent:Int){
        displayPercent=percent.coerceIn(PreviewTokens.workSizeMinPercent,PreviewTokens.workSizeMaxPercent)
        updateBounds(width,height)
        invalidate()
    }
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
        updateBounds(w,h)
    }
    override fun onDraw(canvas:Canvas) {
        canvas.drawColor(Color.BLACK)
        val bitmap=session.bitmap()
        if(bitmap!=null) {
            canvas.drawBitmap(bitmap,null,bounds,paint)
            if(!ready) { ready=true;post(firstFrame) }
        } else {
            paint.color=PreviewTokens.white
            paint.textSize=height*PreviewTokens.loginHudMedium
            paint.textAlign=Paint.Align.CENTER
            canvas.drawText(connecting,width/2f,height/2f,paint)
        }
        postInvalidateOnAnimation()
    }
}