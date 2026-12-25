package com.prevalmam.pmsw.rdp

import android.app.*
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Access from main looper only. A frame exists solely in app memory. */
internal object SharedScreen {
    var bitmap: Bitmap? = null
    var dark: Boolean? = null
    var finished: ((String) -> Unit)? = null
    var center: (() -> Unit)? = null
    var toggleTracking: (() -> Unit)? = null
}

class ScreenShareService : Service() {
    companion object {
        const val GRANT="grant"
        const val STOP="com.prevalmam.pmsw.rdp.STOP_SHARE"
        const val CENTER="com.prevalmam.pmsw.rdp.CENTER_SHARE"
        const val TRACKING="com.prevalmam.pmsw.rdp.TOGGLE_SHARE_TRACKING"
        private const val W=1600
        private const val H=900
    }
    private val main=Handler(Looper.getMainLooper())
    private val queued=AtomicBoolean(false)
    @Volatile private var alive=false
    private var lastOffered=0L
    private var worker: HandlerThread?=null
    private var projection: MediaProjection?=null
    private var vd: VirtualDisplay?=null
    private var reader: ImageReader?=null
    private var compact: ByteBuffer?=null
    private var firstFrame=true
    private var nextProbe=0L
    private val callback=object : MediaProjection.Callback() {
        override fun onStop() { if(projection!=null) closeShare("画面共有を終了しました") }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(): Notification {
        val id="pmsw_screen_share"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(id,"PMSW 画面共有",NotificationManager.IMPORTANCE_LOW))
        fun command(action: String, code: Int) = PendingIntent.getService(this,code,
            Intent(this,ScreenShareService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop=Notification.Action.Builder(null,"共有を停止",command(STOP,1)).build()
        val center=Notification.Action.Builder(null,"正面を合わせる",command(CENTER,2)).build()
        val tracking=Notification.Action.Builder(null,"3DoF切替",command(TRACKING,3)).build()
        return Notification.Builder(this,id)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("PMSW で画面共有中")
            .setContentText("選択した画面をグラスに表示・録画なし")
            .setOngoing(true).addAction(center).addAction(tracking).addAction(stop).build()
    }

    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        when(intent?.action) {
            STOP -> { closeShare("画面共有を終了しました"); return START_NOT_STICKY }
            TRACKING -> { if(alive) SharedScreen.toggleTracking?.invoke() else stopSelf(); return START_NOT_STICKY }
            CENTER -> { if(alive) SharedScreen.center?.invoke() else stopSelf(); return START_NOT_STICKY }
        }
        if(alive)return START_NOT_STICKY
        @Suppress("DEPRECATION")
        val grant=intent?.getParcelableExtra<Intent>(GRANT)
        if(grant==null) { closeShare("画面共有の許可が必要です"); return START_NOT_STICKY }
        try {
            startForeground(41,notification())
            val mp=getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK,grant) ?: error("No projection")
            projection=mp
            mp.registerCallback(callback,main)
            val thread=HandlerThread("PMSW Capture").apply { start() }
            worker=thread
            val images=ImageReader.newInstance(W,H,PixelFormat.RGBA_8888,3)
            reader=images
            alive=true
            images.setOnImageAvailableListener({ r -> pull(r) },Handler(thread.looper))
            vd=mp.createVirtualDisplay("PMSW shared app",W,H,resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,images.surface,null,null)
                ?: error("No virtual display")
            Log.i("PMSW","SHARE active "+W+"x"+H+" (memory only)")
        } catch(e:Exception) {
            Log.w("PMSW","SHARE startup failed: "+e.javaClass.simpleName)
            closeShare("画面共有を始められませんでした")
        }
        return START_NOT_STICKY
    }

    private fun pull(r: ImageReader) {
        val im=try { r.acquireLatestImage() } catch(_:IllegalStateException) { null } ?: return
        val now=SystemClock.elapsedRealtimeNanos()
        if(!alive || now-lastOffered<32_000_000L || !queued.compareAndSet(false,true)) {
            im.close(); return
        }
        lastOffered=now
        main.post {
            try {
                if(alive) {
                    val plane=im.planes[0]
                    if(plane.pixelStride!=4) error("Unsupported pixel stride")
                    val row=W*4
                    val dst=SharedScreen.bitmap ?: Bitmap.createBitmap(W,H,Bitmap.Config.ARGB_8888)
                    val src=plane.buffer
                    src.rewind()
                    if(plane.rowStride==row) dst.copyPixelsFromBuffer(src)
                    else {
                        val tight=compact ?: ByteBuffer.allocateDirect(row*H).also { compact=it }
                        tight.clear()
                        val slice=src.duplicate()
                        for(y in 0 until H) {
                            val offset=y*plane.rowStride
                            slice.limit(offset+row)
                            slice.position(offset)
                            tight.put(slice)
                        }
                        tight.flip()
                        dst.copyPixelsFromBuffer(tight)
                    }
                    dst.setHasAlpha(false)
                    SharedScreen.bitmap=dst
                    if(now>=nextProbe) {
                        var light=false
                        for(yy in 15..85 step 7) for(xx in 15..85 step 7) {
                            val pixel=dst.getPixel(W*xx/100,H*yy/100)
                            if((pixel shr 16 and 255)>16 || (pixel shr 8 and 255)>16 || (pixel and 255)>16) light=true
                        }
                        if(SharedScreen.dark!=!light) Log.i("PMSW","SHARE sampled frame near-black="+!light)
                        SharedScreen.dark=!light
                        nextProbe=now+1_000_000_000L
                    }
                    if(firstFrame) {
                        firstFrame=false
                        Log.i("PMSW","SHARE first frame (contents not inspected)")
                    }
                }
            } catch(e:Exception) {
                Log.w("PMSW","SHARE frame failed: "+e.javaClass.simpleName)
                closeShare("映像を受け取れませんでした")
            } finally {
                im.close()
                queued.set(false)
            }
        }
    }

    private fun closeShare(message: String) {
        val wasActive=alive || projection!=null
        alive=false
        SharedScreen.bitmap=null
        SharedScreen.dark=null
        compact=null
        reader?.setOnImageAvailableListener(null,null)
        vd?.release()
        vd=null
        val mp=projection
        projection=null
        mp?.unregisterCallback(callback)
        mp?.stop()
        val old=reader
        reader=null
        main.post { old?.close() }
        worker?.quitSafely()
        worker=null
        if(wasActive) Log.i("PMSW","SHARE stopped")
        SharedScreen.finished?.invoke(message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if(alive || projection!=null) closeShare("画面共有を終了しました")
        super.onDestroy()
    }
}
