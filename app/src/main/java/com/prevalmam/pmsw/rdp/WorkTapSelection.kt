package com.prevalmam.pmsw.rdp

/** Reject slider changes when a session is unavailable; keep UI and applied state equal. */
internal fun workTapSelection(current:Int,requestedProgress:Int,levels:Int,
                              fromUser:Boolean,ready:Boolean,stopping:Boolean,guidePresent:Boolean):Int =
    if(fromUser && ready && !stopping && guidePresent)
        (requestedProgress+1).coerceIn(1,levels) else current
