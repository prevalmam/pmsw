package com.prevalmam.pmsw.rdp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.InputDevice
import android.util.Log
import android.view.MotionEvent
import android.widget.FrameLayout

/** The login form lives on the same anchored plane as the pose check.
 * Render and dispatch the exact same homography/inverse; child widgets remain native.
 * Capture relative mouse motion, draw the cursor on the same plane, and dispatch
 * clicks directly in that plane rather than moving it with the head.
 */
internal class LoginPoseLayout(context: Context,private val localized:Context,
                               private val autoRecenter:()->Unit): FrameLayout(context) {
    private val boundaryHud=GuideBoundaryHud()
    private var outsideSince=0L
    private var remainingNs=0L
    private var recenterPending=false
    private var lastMouseButtons=0
    private var suppressMouseUntilRelease=false
    private fun boundaryWarning()=remainingNs>0L || recenterPending
    private fun resetBoundary(){
        outsideSince=0L;remainingNs=0L;recenterPending=false
    }
    private fun limitX():Double {
        val viewHalf=.5/MOTION_SCALE
        return GuideDangerZone.limit(viewHalf,viewHalf)
    }
    private fun limitY():Double {
        val viewHalf=height.toDouble()/(2*width*MOTION_SCALE)
        return GuideDangerZone.limit(viewHalf,viewHalf)
    }
    private fun trackBoundary(r:DoubleArray?) {
        if(work!=null || r==null || width<=0 || height<=0){resetBoundary();return}
        if(!GuideDangerZone.outside(r,limitX(),limitY())){resetBoundary();return}
        if(recenterPending)return
        val now=System.nanoTime()
        if(outsideSince==0L){
            outsideSince=now
            cancelMouse()
            if(work?.ready==true)DirectRdp.releaseMouse()
            suppressMouseUntilRelease=lastMouseButtons!=0
            wheelV=0f;wheelH=0f
        }
        remainingNs=(PreviewTokens.guideRecenterDelayNs-(now-outsideSince)).coerceAtLeast(0L)
        if(remainingNs==0L){
            recenterPending=true
            post {
                if(isAttachedToWindow && recenterPending){
                    resetBoundary()
                    autoRecenter()
                }
            }
        }
    }
    private val transform=Matrix()
    private val inverse=Matrix()
    private val src=FloatArray(8)
    private val dst=FloatArray(8)
    private var pose:DoubleArray?=null
    private var valid=false
    private var mouseX=0f
    private var mouseY=0f
    private var mouseInitialized=false
    private var captured=false
    private var work:RdpWorkPanel?=null
    private var certificateNotice:Pair<String,String>?=null
    private val certificatePaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
        textAlign=Paint.Align.CENTER
        color=PreviewTokens.white
    }
    fun setCertificateNotice(title:String?,detail:String="") {
        cancelMouse()
        certificateNotice=title?.let{it to detail}
        getChildAt(0)?.visibility=if(title==null && work==null)VISIBLE else GONE
        resetBoundary()
        invalidate()
    }
    private fun drawCertificateNotice(canvas:Canvas,title:String,detail:String) {
        canvas.drawColor(Color.BLACK)
        val w=width.toFloat();val h=height.toFloat()
        fun line(value:String,y:Float,size:Float,bold:Boolean) {
            if(value.isEmpty())return
            certificatePaint.typeface=android.graphics.Typeface.create(PreviewTokens.bodyTypeface,
                if(bold)android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            certificatePaint.textSize=h*size
            val textWidth=certificatePaint.measureText(value)
            if(textWidth>w*.86f)certificatePaint.textSize*=w*.86f/textWidth
            val fm=certificatePaint.fontMetrics
            canvas.drawText(value,w/2,y-(fm.ascent+fm.descent)/2,certificatePaint)
        }
        line(title,h*.44f,PreviewTokens.loginHudLarge,true)
        line(detail,h*.55f,PreviewTokens.loginHudMedium,false)
    }
    private var wheelV=0f
    private var wheelH=0f
    fun startWork(session:DirectSession,connecting:String,percent:Int,firstFrame:()->Unit) {
        setCertificateNotice(null)
        cancelMouse()
        resetBoundary()
        suppressMouseUntilRelease=false
        lastMouseButtons=0
        getChildAt(0)?.visibility=GONE
        val panel=RdpWorkPanel(context,session,connecting,percent,firstFrame)
        work=panel
        mouseX=width/2f;mouseY=height/2f;wheelV=0f;wheelH=0f
        addView(panel,LayoutParams(-1,-1))
        invalidate()
    }
    fun setWorkDisplayPercent(percent:Int){
        val panel=work ?: return
        val old=panel.bounds
        val x=if(old.width()>0f)((mouseX-old.left)/old.width()).coerceIn(0f,1f) else .5f
        val y=if(old.height()>0f)((mouseY-old.top)/old.height()).coerceIn(0f,1f) else .5f
        panel.setDisplayPercent(percent)
        val b=panel.bounds
        mouseX=b.left+x*b.width()
        mouseY=b.top+y*b.height()
        resetBoundary()
        trackBoundary(pose)
        invalidate()
    }
    fun stopWork() {
        val panel=work ?: return
        if(panel.ready) DirectRdp.releaseMouse()
        work=null
        resetBoundary()
        suppressMouseUntilRelease=false
        removeView(panel)
        getChildAt(0)?.visibility=VISIBLE
        invalidate()
    }
    private var primaryDown=false
    private var receivedDown=false
    private var downTime=0L
    private var tapCue:String?=null
    private var tapDetail=""
    private var tapPulse=false
    private val cuePaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{textAlign=Paint.Align.CENTER}
    fun showTapCue(title:String?,detail:String="",pulse:Boolean=false) {
        tapCue=title;tapDetail=detail;tapPulse=pulse
        postInvalidateOnAnimation()
    }
    private val cursorPaint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val cursorPath=Path()

    // Android grants pointer capture to the primary (phone) window.
    // The Activity forwards that window's relative events to this plane.
    fun setMouseCapture(hasCapture:Boolean) {
        captured=hasCapture
        if(!hasCapture) {
            cancelMouse()
            if(work?.ready==true) DirectRdp.releaseMouse()
        }
        Log.i("PMSW","LOGIN mouse capture=$hasCapture")
        postInvalidateOnAnimation()
    }

    private fun cancelMouse() {
        if(receivedDown) sendLocal(MotionEvent.ACTION_CANCEL,0)
        primaryDown=false; receivedDown=false
    }

    private fun moveMouse(dx:Float,dy:Float) {
        val b=work?.bounds?.takeIf{it.width()>0 && it.height()>0}
        val minX=b?.left ?: 0f
        val minY=b?.top ?: 0f
        val maxX=(b?.right ?: width.toFloat())-1f
        val maxY=(b?.bottom ?: height.toFloat())-1f
        mouseX=(mouseX+dx*PreviewTokens.loginMouseGain).coerceIn(minX,maxX.coerceAtLeast(minX))
        mouseY=(mouseY+dy*PreviewTokens.loginMouseGain).coerceIn(minY,maxY.coerceAtLeast(minY))
    }

    private fun sendLocal(action:Int,buttons:Int):Boolean {
        val props=MotionEvent.PointerProperties().apply{id=0;toolType=MotionEvent.TOOL_TYPE_MOUSE}
        val coords=MotionEvent.PointerCoords().apply{x=mouseX;y=mouseY;pressure=if(buttons!=0)1f else 0f;size=1f}
        val now=SystemClock.uptimeMillis()
        val event=MotionEvent.obtain(downTime,now,action,1,arrayOf(props),arrayOf(coords),0,buttons,
            1f,1f,0,0,InputDevice.SOURCE_MOUSE,0)
        return try {super.dispatchTouchEvent(event)} finally {event.recycle()}
    }

    fun capturedMouse(event:MotionEvent):Boolean {
        if(certificateNotice!=null)return true
        if(!captured) return false
        val action=event.actionMasked
        val movement=action==MotionEvent.ACTION_MOVE || action==MotionEvent.ACTION_HOVER_MOVE
        if(movement && event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) {
            for(i in 0 until event.historySize) moveMouse(event.getHistoricalX(i),event.getHistoricalY(i))
            moveMouse(event.x,event.y)
        }
        val buttons=when(action) {
            MotionEvent.ACTION_BUTTON_PRESS -> event.buttonState or event.actionButton
            MotionEvent.ACTION_BUTTON_RELEASE -> event.buttonState and event.actionButton.inv()
            MotionEvent.ACTION_DOWN -> event.buttonState or MotionEvent.BUTTON_PRIMARY
            MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL -> 0
            else -> event.buttonState
        }
        lastMouseButtons=buttons
        if(boundaryWarning()){
            cancelMouse()
            suppressMouseUntilRelease=buttons!=0
            return true
        }
        if(suppressMouseUntilRelease){
            if(buttons==0)suppressMouseUntilRelease=false
            return true
        }
        val panel=work
        if(panel!=null) {
            if(panel.ready && valid && action!=MotionEvent.ACTION_CANCEL) {
                val b=panel.bounds
                if(b.width()>0f && b.height()>0f) {
                    mouseX=mouseX.coerceIn(b.left,b.right-1f)
                    mouseY=mouseY.coerceIn(b.top,b.bottom-1f)
                    val x=((mouseX-b.left)/b.width()*1920f).toInt().coerceIn(0,1919)
                    val y=((mouseY-b.top)/b.height()*1080f).toInt().coerceIn(0,1079)
                    if(action==MotionEvent.ACTION_SCROLL) {
                        wheelV+=event.getAxisValue(MotionEvent.AXIS_VSCROLL)*120f
                        wheelH+=event.getAxisValue(MotionEvent.AXIS_HSCROLL)*120f
                        val v=wheelV.toInt().coerceIn(-255,255); val h=wheelH.toInt().coerceIn(-255,255)
                        wheelV-=v;wheelH-=h
                        if(v!=0) DirectRdp.sendMouse(x,y,buttons and 31,v,false)
                        if(h!=0) DirectRdp.sendMouse(x,y,buttons and 31,h,true)
                    } else DirectRdp.sendMouse(x,y,buttons and 31,0,false)
                }
            } else if(panel.ready) DirectRdp.releaseMouse()
            postInvalidateOnAnimation()
            return true
        }
        val down=buttons and MotionEvent.BUTTON_PRIMARY!=0
        if(!valid || action==MotionEvent.ACTION_CANCEL) {
            cancelMouse()
        } else if(down && !primaryDown) {
            downTime=SystemClock.uptimeMillis()
            receivedDown=sendLocal(MotionEvent.ACTION_DOWN,MotionEvent.BUTTON_PRIMARY)
        } else if(!down && primaryDown) {
            if(receivedDown) sendLocal(MotionEvent.ACTION_UP,0)
            receivedDown=false
        } else if(down && movement && receivedDown) {
            sendLocal(MotionEvent.ACTION_MOVE,MotionEvent.BUTTON_PRIMARY)
        }
        primaryDown=down
        postInvalidateOnAnimation()
        return true
    }

    private fun drawCursor(canvas:Canvas) {
        if(!captured || !mouseInitialized || work?.ready==false) return
        val x=mouseX;val y=mouseY
        val size=(work?.bounds?.width() ?: width.toFloat())/PreviewTokens.loginCursorDivisor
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
    }

    init {
        setBackgroundColor(Color.BLACK)
        clipChildren=false
    }

    fun updatePose(relative:DoubleArray?) {
        pose=relative
        trackBoundary(relative)
        updateTransform()
        postInvalidateOnAnimation()
    }

    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        if(!mouseInitialized && w>0 && h>0) {
            mouseX=w/2f;mouseY=h/2f;mouseInitialized=true
        }
        updateTransform()
    }

    private fun updateTransform() {
        valid=false
        val r=pose ?: return
        if(width<=0 || height<=0) return
        val w=width.toFloat(); val h=height.toFloat()
        val cx=w/2; val cy=h/2; val f=(w*MOTION_SCALE).toFloat()
        src[0]=0f;src[1]=0f;src[2]=w;src[3]=0f
        src[4]=w;src[5]=h;src[6]=0f;src[7]=h
        for(i in 0..3) {
            val x=((src[i*2]-cx)/f).toDouble()
            val y=((src[i*2+1]-cy)/f).toDouble()
            if(!PoseProjection.project(r,x,y,cx,cy,f,dst,i*2)) return
        }
        valid=dst.all{it.isFinite()} &&
            transform.setPolyToPoly(src,0,dst,0,4) &&
            transform.invert(inverse)
    }

    private val workCenterPaint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val workCenterRay=FloatArray(2)
    private fun drawWorkCenter(canvas:Canvas) {
        val panel=work ?: return
        if(!panel.ready || boundaryWarning() || width<=0 || height<=0)return
        val r=pose ?: return
        val w=width.toFloat();val h=height.toFloat()
        val inside=PoseProjection.centerRay(r,w,h,(w*MOTION_SCALE).toFloat(),workCenterRay) &&
            panel.bounds.contains(workCenterRay[0],workCenterRay[1])
        if(!inside){
            workCenterPaint.color=PreviewTokens.orange
            workCenterPaint.style=Paint.Style.STROKE
            workCenterPaint.strokeWidth=(w/PreviewTokens.guideStrokeDivisor).coerceAtLeast(2f)
            canvas.drawCircle(w/2,h/2,w*PreviewTokens.guideReticleFraction,workCenterPaint)
        }
    }

    private val locatorClip=GuideDangerZone()
    private val locatorPolygon=FloatArray(24)
    private val locatorPaint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val locatorArrow=Path()
    /** Use the real monitor's angular rectangle, not the wider warning zone. */
    private fun drawWorkLocator(canvas:Canvas) {
        val panel=work ?: return
        if(!panel.ready || boundaryWarning() || width<=0 || height<=0)return
        val r=pose ?: return
        val w=width.toFloat();val h=height.toFloat();val f=(w*MOTION_SCALE).toFloat()
        val b=panel.bounds
        if(b.width()<=0f || b.height()<=0f)return
        val n=locatorClip.outline(r,b.width()/(2.0*f),b.height()/(2.0*f),w,h,f,locatorPolygon)
        if(valid && n>=3) {
            var twiceArea=0.0
            for(i in 0 until n){
                val j=(i+1)%n
                twiceArea+=locatorPolygon[2*i].toDouble()*locatorPolygon[2*j+1]-
                    locatorPolygon[2*j].toDouble()*locatorPolygon[2*i+1]
            }
            if(kotlin.math.abs(twiceArea)>2.0)return
        }
        // The anchor's forward vector expressed in the viewer's frame.
        val dx=r[2];val dy=r[5]
        val norm=kotlin.math.sqrt(dx*dx+dy*dy)
        if(norm<1e-8 || !norm.isFinite())return
        val ux=(dx/norm).toFloat();val uy=(dy/norm).toFloat()
        val radius=(w*PreviewTokens.workLocatorRadiusFraction).coerceAtMost(h*PreviewTokens.workLocatorMaxHeightFraction)
        val inset=radius*PreviewTokens.workLocatorInsetFactor
        val halfX=(w*.5f-inset).coerceAtLeast(1f)
        val halfY=(h*.5f-inset).coerceAtLeast(1f)
        val tx=if(kotlin.math.abs(ux)>1e-6f)halfX/kotlin.math.abs(ux) else Float.POSITIVE_INFINITY
        val ty=if(kotlin.math.abs(uy)>1e-6f)halfY/kotlin.math.abs(uy) else Float.POSITIVE_INFINITY
        val t=minOf(tx,ty)
        if(!t.isFinite())return
        val cx=w*.5f+ux*t;val cy=h*.5f+uy*t
        locatorPaint.style=Paint.Style.FILL
        locatorPaint.color=PreviewTokens.ink
        canvas.drawCircle(cx,cy,radius,locatorPaint)
        locatorPaint.style=Paint.Style.STROKE
        locatorPaint.color=PreviewTokens.gray
        locatorPaint.strokeWidth=radius*PreviewTokens.workLocatorStrokeFactor
        canvas.drawCircle(cx,cy,radius,locatorPaint)
        val mw=radius*PreviewTokens.workLocatorMonitorHalfWidth
        val mh=radius*PreviewTokens.workLocatorMonitorHalfHeight
        canvas.drawRoundRect(cx-mw,cy-mh,cx+mw,cy+mh,radius*PreviewTokens.workLocatorMonitorCorner,radius*PreviewTokens.workLocatorMonitorCorner,locatorPaint)
        locatorPaint.strokeCap=Paint.Cap.ROUND
        canvas.drawLine(cx,cy+mh,cx,cy+radius*PreviewTokens.workLocatorStandBottom,locatorPaint)
        canvas.drawLine(cx-radius*PreviewTokens.workLocatorStandHalfWidth,cy+radius*PreviewTokens.workLocatorStandBottom,cx+radius*PreviewTokens.workLocatorStandHalfWidth,cy+radius*PreviewTokens.workLocatorStandBottom,locatorPaint)
        locatorPaint.strokeCap=Paint.Cap.BUTT
        val tip=radius*PreviewTokens.workLocatorArrowTipFactor
        val base=radius*PreviewTokens.workLocatorArrowBaseFactor
        val hw=radius*PreviewTokens.workLocatorArrowHalfWidth
        locatorArrow.reset()
        locatorArrow.moveTo(cx+ux*tip,cy+uy*tip)
        locatorArrow.lineTo(cx+ux*base-uy*hw,cy+uy*base+ux*hw)
        locatorArrow.lineTo(cx+ux*base+uy*hw,cy+uy*base-ux*hw)
        locatorArrow.close()
        locatorPaint.style=Paint.Style.FILL;locatorPaint.color=PreviewTokens.orange
        canvas.drawPath(locatorArrow,locatorPaint)
    }

    override fun dispatchDraw(canvas:Canvas) {
        certificateNotice?.let{(title,detail)->drawCertificateNotice(canvas,title,detail);return}
        if(boundaryWarning()){
            canvas.drawColor(Color.BLACK)
            boundaryHud.drawWarning(canvas,width.toFloat(),height.toFloat(),remainingNs,localized)
            return
        }
        val cue=tapCue
        if(cue!=null) {
            canvas.drawColor(Color.BLACK)
            cuePaint.color=PreviewTokens.white
            cuePaint.textSize=height*PreviewTokens.loginHudLarge
            cuePaint.typeface=android.graphics.Typeface.create(PreviewTokens.bodyTypeface,android.graphics.Typeface.BOLD)
            canvas.drawText(cue,width/2f,height*.42f,cuePaint)
            cuePaint.textSize=height*PreviewTokens.loginHudMedium
            canvas.drawText(tapDetail,width/2f,height*.58f,cuePaint)
            cuePaint.color=if(tapPulse) PreviewTokens.orange else PreviewTokens.gray
            canvas.drawCircle(width/2f,height*.72f,height*.028f,cuePaint)
            return
        }
        if(!valid) {
            if(work==null && pose!=null && width>0 && height>0)
                boundaryHud.drawZone(canvas,pose!!,width.toFloat(),height.toFloat(),limitX(),limitY())
            drawWorkCenter(canvas)
            drawWorkLocator(canvas)
            return
        }
        val saved=canvas.save()
        canvas.concat(transform)
        super.dispatchDraw(canvas)
        drawCursor(canvas)
        canvas.restoreToCount(saved)
        if(work==null && pose!=null && width>0 && height>0)
            boundaryHud.drawZone(canvas,pose!!,width.toFloat(),height.toFloat(),limitX(),limitY())
        drawWorkCenter(canvas)
        drawWorkLocator(canvas)
    }

    private inline fun mapped(event:MotionEvent,deliver:(MotionEvent)->Boolean):Boolean {
        if(certificateNotice!=null)return true
        if(!valid || boundaryWarning()) return false
        val local=MotionEvent.obtain(event)
        return try {
            local.transform(inverse)
            deliver(local)
        } finally { local.recycle() }
    }

    override fun dispatchTouchEvent(event:MotionEvent):Boolean =
        mapped(event){super.dispatchTouchEvent(it)}

    override fun dispatchHoverEvent(event:MotionEvent):Boolean =
        mapped(event){super.dispatchHoverEvent(it)}

    override fun dispatchGenericMotionEvent(event:MotionEvent):Boolean =
        if(event.actionMasked==MotionEvent.ACTION_HOVER_ENTER ||
            event.actionMasked==MotionEvent.ACTION_HOVER_MOVE ||
            event.actionMasked==MotionEvent.ACTION_HOVER_EXIT) super.dispatchGenericMotionEvent(event)
        else mapped(event){super.dispatchGenericMotionEvent(it)}
}