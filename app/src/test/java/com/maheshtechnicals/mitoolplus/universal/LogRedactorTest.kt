package com.maheshtechnicals.mitoolplus.universal

import com.maheshtechnicals.mitoolplus.universal.util.LogRedactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Audit E8/D19: a shared or copied log must not carry identifiers. */
class LogRedactorTest {
    @Test fun serialNumbersKeepOnlyTheLastFourCharacters() {
        assertEquals("ro.serialno: ****9F3A", LogRedactor.redact("ro.serialno: 8A7B6C5D9F3A"))
        assertEquals("Serial: ****1234", LogRedactor.redact("Serial: ABCDEF1234"))
        assertEquals("serialno=****5678", LogRedactor.redact("serialno=ZZ995678"))
        assertEquals("[ro.serialno]: [****9F3A]", LogRedactor.redact("[ro.serialno]: [8A7B6C5D9F3A]"))
    }

    @Test fun imeiLikeNumbersAndMacAddressesAreMasked() {
        val r = LogRedactor.redact("imei 356938035643809 wifi 4C:5E:0C:12:34:56 bt 4c-5e-0c-12-34-57")
        assertFalse(r.contains("356938035643809"))
        assertFalse(r.contains("4C:5E:0C"))
        assertTrue(r.contains("xx:xx:xx:xx:xx:xx"))
    }

    @Test fun tokensAndPasswordsAreHidden() {
        assertEquals("token: [hidden]", LogRedactor.redact("token: abcd1234efgh"))
        assertTrue(LogRedactor.redact("Cookie=abc123; path=/").contains("[hidden]"))
    }

    @Test fun ordinaryLinesAreUntouched() {
        val line = "Flashing boot_a... (16384 KB) OKAY"
        assertEquals(line, LogRedactor.redact(line))
        assertEquals("", LogRedactor.redact(""))
    }
}
