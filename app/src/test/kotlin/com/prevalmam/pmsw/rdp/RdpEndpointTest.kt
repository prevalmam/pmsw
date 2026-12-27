package com.prevalmam.pmsw.rdp

import org.junit.Assert.*
import org.junit.Test

class RdpEndpointTest {
    @Test fun acceptsValidFingerprintFormats() {
        val plain = "0123456789abcdef".repeat(4)
        val expected = plain.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expected,rdpFingerprint(plain))
        assertArrayEquals(expected,rdpFingerprint(plain.uppercase().chunked(2).joinToString(":")))
        assertArrayEquals(expected,rdpFingerprint(plain.chunked(2).joinToString(" ")))
    }
    @Test fun rejectsNonSha256Fingerprint() {
        listOf("", "00".repeat(20), "0".repeat(63), "0".repeat(65), "gg".repeat(32), "00".repeat(32)+"x")
            .forEach { assertNull(rdpFingerprint(it)) }
    }
    @Test fun acceptsHostnamesAndIpv4WithOptionalPort() {
        val named = rdpEndpoint("MY_PC.local:3390")!!
        assertTrue(named.host.equals("MY_PC.local",ignoreCase = true))
        assertEquals(3390,named.port)
        assertEquals("my_pc.local:3390",named.canonical)
        val address = rdpEndpoint("192.168.1.20")!!
        assertEquals("192.168.1.20",address.host)
        assertEquals(3389,address.port)
        assertEquals(address.canonical,rdpEndpoint("192.168.1.20:3389")!!.canonical)
    }
    @Test fun acceptsAndCanonicalizesIpv6WithoutAmbiguousPort() {
        val bare = rdpEndpoint("2001:db8::1")!!
        assertEquals(3389,bare.port)
        assertTrue(bare.canonical.startsWith("["))
        val bracketed = rdpEndpoint("[2001:db8::1]:3390")!!
        assertEquals(3390,bracketed.port)
        assertTrue(bracketed.canonical.endsWith("]:3390"))
        assertEquals(bare.canonical,rdpEndpoint("[2001:db8::1]:3389")!!.canonical)
    }
    @Test fun rejectsBadPortAndHost() {
        listOf("", "example.org:0", "example.org:65536", "example.org:abc", "https://example.org",
            "user@example.org", "bad host", "[2001:db8::1", "[not-ipv6]:3389")
            .forEach { assertNull(it,rdpEndpoint(it)) }
    }

    @Test fun savedPinBoundToCanonicalEndpointAndRejection() {
        val pin = "ab".repeat(32)
        val expected = rdpFingerprint(pin)
        val endpoint = rdpEndpoint("my_pc.local:3390")!!
        val saved = listOf("MY_PC.local:3390",pin)
        assertArrayEquals(expected,rdpSavedFingerprint(saved,endpoint,null))
        assertNull(rdpSavedFingerprint(saved,endpoint,endpoint.canonical))
        assertNull(rdpSavedFingerprint(saved,rdpEndpoint("my_pc.local:3389")!!,null))
        assertNull(rdpSavedFingerprint(saved,rdpEndpoint("other_pc.local:3390")!!,null))
        assertNull(rdpSavedFingerprint(listOf("MY_PC.local:3390","not a pin"),endpoint,null))
        assertNull(rdpSavedFingerprint(listOf("MY_PC.local:3390"),endpoint,null))
        assertArrayEquals(expected,rdpSavedFingerprint(saved,endpoint,"another.local"))
    }
}