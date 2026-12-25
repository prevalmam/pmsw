package com.prevalmam.pmsw.rdp

import android.hardware.usb.*
import android.util.Log
import java.nio.*
import kotlin.math.*

object Probe {
    // VITURE Pro 2 Gen2 framing: github.com/elasticjava/viture-v2/blob/master/PROTOCOL.md
    fun run(out:java.io.OutputStream,manager:UsbManager,d:UsbDevice,stop:()->Boolean,display:(String)->Unit):String {
        val intf=d.getInterface(0)
        require(intf.interfaceClass==3 && intf.id==0)
        val eps=(0 until intf.endpointCount).map { intf.getEndpoint(it) }
        fun ep(addr:Int)=eps.single { it.address==addr && it.type==3 && it.maxPacketSize==64 }
        val input=ep(0x81)
        val output=ep(1)
        val conn=manager.openDevice(d) ?: error("openDevice")
        val rx=UsbRequest()
        val tx=UsbRequest()
        var started=false
        fun send(mode:Int,rate:Int) {
            val cmd=byteArrayOf(16,0,1,3,2,0,0,0,0,0)
            cmd[6]=(mode+rate).toByte(); cmd[8]=mode.toByte(); cmd[9]=rate.toByte()
            val b=ByteBuffer.allocateDirect(10)
            b.put(cmd).flip()
            check(tx.queue(b))
            check(conn.requestWait(1500L)===tx && b.position()==10)
            Log.i("PMSW","stream=$mode rate=$rate")
        }
        try {
            check(conn.claimInterface(intf,true)) { "claimInterface" }
            check(rx.initialize(conn,input) && tx.initialize(conn,output))
            val rates=intArrayOf(60,90,120,240,500,1000)
            val b=ByteBuffer.allocateDirect(64).order(ByteOrder.LITTLE_ENDIAN)
            // 76 bytes: elapsed ns, stream, rate code, length, original report padded to 64
            val record=ByteBuffer.allocate(76).order(ByteOrder.LITTLE_ENDIAN)
            for (index in 0..1) {
                if(stop()) return "計測中断"
                val mode=if(index==0) 1 else 2
                val rate=3
                val title=(if(mode==1) "POSE" else "RAW")+"  "+rates[rate]+" Hz"
                started=true
                send(mode,rate)
                val t0=System.nanoTime()
                var sec=-1
                var n=0
                while(!stop()) {
                    b.clear()
                    check(rx.queue(b))
                    try {
                        check(conn.requestWait(1200L)===rx)
                    } catch(e:java.util.concurrent.TimeoutException) {
                        rx.cancel()
                        conn.requestWait(1000L)
                        Log.w("PMSW","Timeout $title")
                        break
                    }
                    val now=System.nanoTime()-t0
                    val len=b.position()
                    if(now>=600000000000L) break
                    b.flip()
                    record.clear()
                    record.putLong(now).put(mode.toByte()).put(rate.toByte()).putShort(len.toShort()).put(b)
                    java.util.Arrays.fill(record.array(),record.position(),76,0.toByte())
                    out.write(record.array())
                    if(len>=8 && b.getShort(2).toInt()==0x7307+mode) n++
                    val s=(now/1000000000L).toInt()
                    if(s!=sec) {
                        sec=s
                        if(s%30==0) { out.flush(); Log.i("PMSW","$title t=$s n=$n") }
                        display("$title    ${index+1}/2\n静止したまま    残り約 ${1200-index*600-s} 秒")
                    }
                }
                send(0,0)
                started=false
                out.flush()
                Log.i("PMSW","DONE $title reports=$n")
                Thread.sleep(120)
            }
            Log.i("PMSW","SWEEP END interrupted=${stop()}")
            return if(stop()) "計測中断" else "計測終了   /   2 モード"
        } finally {
            if(started) runCatching { send(0,0) }.onFailure { Log.e("PMSW","stop failed",it) }
            rx.close(); tx.close(); conn.releaseInterface(intf); conn.close()
        }
    }
}
