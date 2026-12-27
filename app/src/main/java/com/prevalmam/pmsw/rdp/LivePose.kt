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
    external fun latestStamped(angles: FloatArray): Long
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
