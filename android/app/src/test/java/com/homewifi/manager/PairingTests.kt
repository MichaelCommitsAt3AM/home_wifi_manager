package com.homewifi.manager

import org.junit.Assert.*
import org.junit.Test

class PairingTests {
    @Test fun setupCodeFromServerQrIsParsed() {
        val setup = parseSetupCode("homewifi-pair:v1?url=https://laptop.tail.ts.net:8443/&code=K7QM-2XPA")
        assertEquals(SetupCode("https://laptop.tail.ts.net:8443/", "K7QM2XPA"), setup)
        assertEquals("https://h.example/", parseSetupCode("homewifi-pair:v1?code=k7qm2xpa&url=https%3A%2F%2Fh.example")!!.address)
    }

    @Test fun otherQrCodesAreRejected() {
        listOf(
            "https://laptop.tail.ts.net:8443/",
            "homewifi-pair:v2?url=https://h.example/&code=K7QM-2XPA",
            "homewifi-pair:v1?url=http://h.example/&code=K7QM-2XPA",
            "homewifi-pair:v1?url=https://h.example/&code=SHORT",
            "homewifi-pair:v1?url=https://user@h.example/&code=K7QM-2XPA",
            "homewifi-pair:v1?code=K7QM-2XPA",
        ).forEach { assertNull(it, parseSetupCode(it)) }
    }

    @Test fun addressesAndCodesAreNormalized() {
        assertEquals("https://h.example:8443/", normalizeServerAddress("  https://h.example:8443 "))
        assertEquals("K7QM2XPA", normalizePairingCode(" k7qm - 2xpa "))
        assertThrows(IllegalArgumentException::class.java) { normalizeServerAddress("h.example") }
    }
}
