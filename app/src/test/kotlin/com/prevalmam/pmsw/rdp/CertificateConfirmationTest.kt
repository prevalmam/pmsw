package com.prevalmam.pmsw.rdp

import org.junit.Assert.*
import org.junit.Test

class CertificateConfirmationTest {
    private val digest=ByteArray(32){it.toByte()}
    private val sha1=ByteArray(20){(it+40).toByte()}
    private val endpoint=rdpEndpoint("pc.example:3390")!!
    @Test fun onlySuccessfulProbeCanProduceObservation() {
        val bytes=digest+sha1
        val actual=rdpObservedCertificate(-15,bytes)!!
        assertArrayEquals(digest,actual.sha256)
        assertArrayEquals(sha1,actual.sha1)
        bytes.fill(0)
        assertArrayEquals(digest,actual.sha256)
        assertArrayEquals(sha1,actual.sha1)
        for(code in listOf(0,-10,-11,-12,-13,-14,-16,-17,-18))
            assertNull(rdpObservedCertificate(code,digest+sha1))
        assertNull(rdpObservedCertificate(-15,ByteArray(51)))
        assertNull(rdpObservedCertificate(-15,ByteArray(53)))
    }
    @Test fun oldPinOnlyUsedIfWellFormedAndBoundToEndpoint() {
        val known=listOf("PC.example:3390","aa".repeat(32))
        val prior=rdpPriorFingerprint(known,endpoint)!!
        assertTrue(rdpCertificateChanged(prior,digest))
        assertFalse(rdpCertificateChanged(prior,prior.copyOf()))
        assertNull(rdpSavedFingerprint(known,endpoint,endpoint.canonical))
        assertArrayEquals(prior,rdpPriorFingerprint(known,endpoint))
        assertFalse(rdpCertificateChanged(rdpPriorFingerprint(listOf(known[0],"bad"),endpoint),digest))
        assertFalse(rdpCertificateChanged(rdpPriorFingerprint(known,rdpEndpoint("other.example")!!),digest))
        assertFalse(rdpCertificateChanged(null,digest))
    }
    @Test fun fingerprintUsesEightByteRowsAndByteSeparators() {
        assertEquals("00 01 02 03 04 05 06 07\n08 09",rdpDisplayFingerprint(ByteArray(10){it.toByte()}))
        assertEquals("FF A0",rdpDisplayFingerprint(byteArrayOf(0xff.toByte(),0xa0.toByte())))
        assertEquals(4,rdpDisplayFingerprint(digest).lines().size)
        assertEquals(3,rdpDisplayFingerprint(sha1).lines().size)
    }
}
