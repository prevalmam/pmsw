package com.prevalmam.pmsw.rdp

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper

/** Runs only after explicit Start; never modifies device firmware or sensor settings. */
internal class CalibrationRunner {
    private val handler = Handler(Looper.getMainLooper())
    private var worker: Thread? = null
    private var poseSession: LivePose.Session? = null
    private var polling: Runnable? = null
    private var runId = 0
    private var active = false
    fun isIdle(): Boolean = !active && worker?.isAlive != true
    var absoluteRoll = Double.NaN
        private set
    var absolutePitch = Double.NaN
        private set
    fun cancel() {
        runId++
        active = false
        polling?.let { handler.removeCallbacks(it) }
        polling = null
        poseSession?.cancel()
    }
    fun start(
        usb: UsbManager, device: UsbDevice,
        progress: (Double, List<CalibrationAnalysis.Point>) -> Unit,
        result: (CalibrationAnalysis.Result, List<CalibrationAnalysis.Point>) -> Unit
    ) {
        if (active || worker?.isAlive == true) {
            result(CalibrationAnalysis.Result.failed(CalibrationAnalysis.Failure.BUSY, 0), emptyList())
            return
        }
        if (!usb.hasPermission(device)) {
            result(CalibrationAnalysis.Result.failed(CalibrationAnalysis.Failure.USB_UNAVAILABLE, 0), emptyList())
            return
        }
        absoluteRoll = Double.NaN; absolutePitch = Double.NaN
        val analysis = CalibrationAnalysis()
        val angles = FloatArray(3)
        val start = System.nanoTime()
        val id = ++runId
        var lastStamp = 0L
        var lastRefresh = 0L
        var lastPoseLog = -1L
        active = true
        fun finish(outcome: CalibrationAnalysis.Result) {
            if (id != runId || !active) return
            active = false
            polling?.let { handler.removeCallbacks(it) }
            polling = null
            poseSession?.cancel()
            android.util.Log.i("PMSW", "UI CAL result=${outcome.reason} count=${outcome.count} slope=${outcome.slope}")
            result(outcome, analysis.snapshot())
        }
        try {
            val session = LivePose.acquire()
            if (session == null) {
                active = false
                result(CalibrationAnalysis.Result.failed(CalibrationAnalysis.Failure.BUSY, 0), emptyList())
                return
            }
            poseSession = session
            worker = Thread {
                val rc = try { session.run(usb, device) } catch (_: Throwable) { -99 }
                handler.post {
                    if (id == runId && active) finish(
                        CalibrationAnalysis.Result.failed(CalibrationAnalysis.Failure.SDK_FAILURE, analysis.size()))
                }
                android.util.Log.i("PMSW", "UI CAL SDK stopped rc=$rc")
            }.apply { name = "PMSW-calibration"; start() }
        } catch (_: Throwable) {
            poseSession?.abandon()
            poseSession = null
            active = false
            result(CalibrationAnalysis.Result.failed(CalibrationAnalysis.Failure.SDK_FAILURE, 0), emptyList())
            return
        }
        polling = object : Runnable {
            override fun run() {
                if (id != runId || !active) return
                val now = System.nanoTime()
                val time = (now - start) / 1e9
                if (!usb.deviceList.containsKey(device.deviceName) || !usb.hasPermission(device)) {
                    finish(CalibrationAnalysis.Result.failed(CalibrationAnalysis.Failure.USB_UNAVAILABLE, analysis.size()))
                    return
                }
                val stamp = try { LivePose.latestStamped(angles) } catch (_: Throwable) { 0L }
                if (stamp > lastStamp && stamp >= start) {
                    lastStamp = stamp
                    absoluteRoll = angles[0].toDouble(); absolutePitch = angles[1].toDouble()
                    analysis.add((stamp-start)/1e9, angles[0].toDouble(), angles[1].toDouble(), angles[2].toDouble())
                    val second = ((stamp-start)/1_000_000_000L)
                    if (second > lastPoseLog) {
                        lastPoseLog = second
                        android.util.Log.i("PMSW", "UI CAL absolute t=$second roll=${angles[0]} pitch=${angles[1]} yaw=${angles[2]}")
                    }
                }
                if (time >= 5.0 && lastStamp == 0L) {
                    finish(CalibrationAnalysis.Result.failed(CalibrationAnalysis.Failure.NO_DATA, 0)); return
                }
                if (time >= CalibrationAnalysis.END) {
                    progress(CalibrationAnalysis.END,analysis.snapshot())
                    finish(analysis.finish()); return
                }
                if (now-lastRefresh >= 100_000_000L) {
                    lastRefresh=now
                    progress(time,analysis.snapshot())
                }
                handler.postDelayed(this, 20)
            }
        }
        handler.post(polling!!)
    }
}