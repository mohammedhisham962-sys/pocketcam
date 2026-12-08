package com.pocketcam.camera

import com.pocketcam.camera.util.PairingPayloadParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingPayloadParserTest {

    @Test
    fun parse_plainSixDigitCode_returnsCodeWithoutServerUrl() {
        val parsed = PairingPayloadParser.parse("  482910 ")
        assertEquals(null, parsed?.serverUrl)
        assertEquals("482910", parsed?.code)
    }

    @Test
    fun parse_httpsPairPathUrl_extractsServerOriginAndCode() {
        val parsed = PairingPayloadParser.parse("https://pocketcam.onrender.com/pair/901234")
        assertEquals("https://pocketcam.onrender.com", parsed?.serverUrl)
        assertEquals("901234", parsed?.code)
    }

    @Test
    fun parse_httpsPairQueryUrl_extractsServerOriginAndCode() {
        val parsed = PairingPayloadParser.parse("http://192.168.1.50:3000/pair?code=556677")
        assertEquals("http://192.168.1.50:3000", parsed?.serverUrl)
        assertEquals("556677", parsed?.code)
    }

    @Test
    fun parse_customDeepLink_extractsDecodedServerAndCode() {
        val parsed = PairingPayloadParser.parse(
            "pocketcam://pair?server=https%3A%2F%2Fcam.example.com%2F&code=778899"
        )
        assertEquals("https://cam.example.com", parsed?.serverUrl)
        assertEquals("778899", parsed?.code)
    }

    @Test
    fun parse_invalidInputs_returnNull() {
        assertNull(PairingPayloadParser.parse(null))
        assertNull(PairingPayloadParser.parse(""))
        assertNull(PairingPayloadParser.parse("   "))
        assertNull(PairingPayloadParser.parse("12345"))
        assertNull(PairingPayloadParser.parse("https://pocketcam.onrender.com/pair/abc"))
    }
}
