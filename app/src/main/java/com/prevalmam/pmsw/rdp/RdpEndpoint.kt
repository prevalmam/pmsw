package com.prevalmam.pmsw.rdp

import java.net.InetAddress
import java.util.Locale

internal data class RdpEndpoint(val host:String,val port:Int) {
    val canonical:String
        get() {
            val name=host.lowercase(Locale.ROOT)
            val address=if(name.contains(':')) "[$name]" else name
            return if(port==3389) address else "$address:$port"
        }
}

/** Unbracketed IPv6 is a host only; brackets are required to append a port. */
internal fun rdpEndpoint(input:String):RdpEndpoint? {
    val text=input.trim()
    if(text.isEmpty() || text.length>260 || text.any{it.isWhitespace()}) return null
    val host:String
    val portText:String?
    if(text.startsWith("[")) {
        val end=text.indexOf(']')
        if(end<2) return null
        host=text.substring(1,end)
        if(!host.contains(':')) return null
        val rest=text.substring(end+1)
        if(rest.isNotEmpty() && !rest.startsWith(":")) return null
        portText=if(rest.isEmpty()) null else rest.substring(1)
    } else if(text.count{it==':'}==1) {
        host=text.substringBefore(':')
        portText=text.substringAfter(':')
    } else {
        host=text
        portText=null
    }
    val port=if(portText==null) 3389 else {
        if(!portText.matches(Regex("[0-9]{1,5}"))) return null
        portText.toIntOrNull()?.takeIf{it in 1..65535} ?: return null
    }
    if(host.contains(':')) {
        // Only literal IPv6 syntax is passed to InetAddress, so no DNS lookup.
        // Scope IDs are not accepted: select a routed LAN/VPN address instead.
        if(!host.matches(Regex("[0-9a-fA-F:.]+"))) return null
        try { InetAddress.getByName(host) } catch(_:Exception) { return null }
    } else {
        if(host.length !in 1..253 || !host.matches(Regex("[A-Za-z0-9_.-]+"))) return null
        val name=host.removeSuffix(".")
        if(name.isEmpty() || name.split('.').any{it.isEmpty() || it.length>63 || it.startsWith('-') || it.endsWith('-')}) return null
        if(name.matches(Regex("[0-9.]+")) && name.contains('.')) {
            val parts=name.split('.')
            if(parts.size!=4 || parts.any{it.length>3 || (it.toIntOrNull() ?: -1) !in 0..255})return null
        }
    }
    return RdpEndpoint(host,port)
}

/** Parse a SHA-256 certificate pin; never ignore certificate validation. */
internal fun rdpFingerprint(text: String): ByteArray? {
    val hex=text.replace(":","").replace(" ","")
    if(!hex.matches(Regex("[0-9a-fA-F]{64}")))return null
    return ByteArray(32){ i -> hex.substring(i*2,i*2+2).toInt(16).toByte() }
}


// A rejected pin forces a fresh explicit certificate confirmation, without
// deleting or silently replacing the previously trusted pin on failure.
internal fun rdpSavedFingerprint(saved:List<String>, endpoint:RdpEndpoint,
                                 rejectedCanonical:String?):ByteArray? =
    if(saved.size==2 && rdpEndpoint(saved[0])?.canonical==endpoint.canonical &&
        rejectedCanonical!=endpoint.canonical) rdpFingerprint(saved[1]) else null

/** A prior pin is meaningful only when it is well-formed and endpoint-bound. */
internal fun rdpPriorFingerprint(saved:List<String>,endpoint:RdpEndpoint):ByteArray? =
    rdpSavedFingerprint(saved,endpoint,null)

internal data class RdpCertificateObservation(val sha256:ByteArray,val sha1:ByteArray)
internal fun rdpObservedCertificate(code:Int,bytes:ByteArray):RdpCertificateObservation? =
    if(code==-15 && bytes.size==52) RdpCertificateObservation(bytes.copyOfRange(0,32),
        bytes.copyOfRange(32,52)) else null

internal fun rdpCertificateChanged(prior:ByteArray?,pin:ByteArray):Boolean =
    prior!=null && !prior.contentEquals(pin)

internal fun rdpDisplayFingerprint(bytes:ByteArray):String =
    bytes.asList().chunked(8).joinToString("\n"){row->
        row.joinToString(" "){ "%02X".format(Locale.ROOT,it.toInt() and 255) }
    }
