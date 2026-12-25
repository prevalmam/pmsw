package com.prevalmam.pmsw.rdp

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import android.util.Log
import java.util.UUID

object SdkProbe {
    @Volatile @JvmField var cancelled=false
    private external fun measure(pid:Int, fd:Int, target:Int, mode:Int, seconds:Int):Int

    fun run(context:Context, manager:UsbManager, device:UsbDevice, show:(String)->Unit):String {
        System.loadLibrary("pmsw")
        val runId=UUID.randomUUID().toString().take(12)
        val results=mutableListOf<String>()
        Log.i("PMSW","SDK RUN $runId")
        for(mode in 1..2) {
            if(cancelled) return "中断"
            val name=if(mode==1) "RAW" else "POSE"
            val seconds=if(mode==1) 30 else 120
            show("SDK 2.4.3  /  $name\n静止計測中 ($seconds 秒)")
            val conn=manager.openDevice(device) ?: error("USB open")
            val rows=try {
                context.openFileOutput("sdk-$runId-$name.csv",Context.MODE_PRIVATE).use { out ->
                    ParcelFileDescriptor.dup(out.fd).use { file ->
                        measure(device.productId,conn.fileDescriptor,file.fd,mode,seconds)
                    }
                }
            } finally { conn.close() }
            if(cancelled) return "中断（部分データ: $runId）"
            check(rows>0) { "$name: サンプルを取得できませんでした ($rows)" }
            results.add("$name=$rows")
            Thread.sleep(400)
        }
        Log.i("PMSW","SDK END $runId $results")
        return results.joinToString("\n")
    }
}
