package com.pocketcam.camera

import com.pocketcam.camera.util.Prefs
import org.junit.Assert.assertEquals
import org.junit.Test

class PrefsTest {
    @Test
    fun sha256Hex_matchesStandardVector() {
        // Matches Node crypto sha256("cam-test01:4321") and browser viewer.js sha256Hex
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Prefs.sha256Hex("abc")
        )
        assertEquals(
            "fe3365ca4c361794913d7dd2065acafd9e2415a452404c4d2fff199da3894e5b",
            Prefs.sha256Hex("cam-test01:4321")
        )
    }

    @Test
    fun normalizeHttpBaseUrl_handlesAllSchemes() {
        assertEquals("https://cam.example.com", Prefs.normalizeHttpBaseUrl("https://cam.example.com/"))
        assertEquals("https://cam.example.com", Prefs.normalizeHttpBaseUrl("wss://cam.example.com/ws"))
        assertEquals("https://cam.example.com", Prefs.normalizeHttpBaseUrl("cam.example.com"))
        assertEquals("http://192.168.1.42:3000", Prefs.normalizeHttpBaseUrl("http://192.168.1.42:3000/"))
        assertEquals("http://192.168.1.42:3000", Prefs.normalizeHttpBaseUrl("ws://192.168.1.42:3000/ws"))
    }

    @Test
    fun toWebSocketUrl_buildsWsEndpoint() {
        assertEquals("wss://cam.example.com/ws", Prefs.toWebSocketUrl("https://cam.example.com"))
        assertEquals("wss://cam.example.com/ws", Prefs.toWebSocketUrl("wss://cam.example.com/ws"))
        assertEquals("ws://192.168.1.42:3000/ws", Prefs.toWebSocketUrl("http://192.168.1.42:3000"))
    }
}
