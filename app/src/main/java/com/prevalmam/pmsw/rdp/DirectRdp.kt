package com.prevalmam.pmsw.rdp

import android.graphics.Bitmap
import android.os.SystemClock

internal object DirectRdp {
    val available by lazy {
        try { System.loadLibrary("pmsw_direct_rdp"); true } catch (_: LinkageError) { false }
    }
    external fun initialize(home: String): Boolean
    external fun sendKey(code: Int, down: Boolean, repeat: Boolean): Boolean
    external fun releaseKeys()
    external fun sendMouse(x: Int, y: Int, buttons: Int, wheel: Int, horizontal: Boolean): Boolean
    external fun releaseMouse()
    external fun prepare()
    external fun connect(host: String, user: String, domain: String, password: ByteArray, pin: ByteArray): Int
    external fun copyFrame(bitmap: Bitmap,latest: Int): Int
    external fun abort()
}

internal class DirectSession {
    private val image=Bitmap.createBitmap(1920,1080,Bitmap.Config.ARGB_8888).apply { setHasAlpha(false) }
    var mouseX=960f
    var mouseY=540f
    var mouseVisible=false
    private var last=0
    private var nextPoll=0L
    fun bitmap(): Bitmap? {
        val now=SystemClock.elapsedRealtimeNanos()
        if(now>=nextPoll) {
            nextPoll=now+32_000_000L
            last=DirectRdp.copyFrame(image,last)
        }
        return if(last==0)null else image
    }
}

/** Only an explicit, independent SHA-256 fingerprint, never TOFU or ignore-cert. */
internal fun rdpFingerprint(text: String): ByteArray? {
    val hex=text.replace(":","").replace(" ","")
    if(!hex.matches(Regex("[0-9a-fA-F]{64}")))return null
    return ByteArray(32){ i -> hex.substring(i*2,i*2+2).toInt(16).toByte() }
}
