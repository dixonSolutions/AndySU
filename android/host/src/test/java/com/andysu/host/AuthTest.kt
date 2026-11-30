package com.andysu.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AuthTest {
    private val manifest = "https://raw.githubusercontent.com/acme/app/andysu/stable/manifest.json"

    @Test fun sendsBearerToTheManifestHost() {
        assertEquals("Bearer t0k", Auth.headerFor("https://raw.githubusercontent.com/acme/app/andysu/blobs/ab", manifest, "t0k"))
        assertEquals("Bearer t0k", Auth.headerFor("https://RAW.githubusercontent.com/x", manifest, "t0k"))
    }

    @Test fun neverSendsToOtherHostsOrPlainHttp() {
        assertNull(Auth.headerFor("https://objects.githubusercontent.com/blob", manifest, "t0k"))
        assertNull(Auth.headerFor("https://raw.githubusercontent.com.evil.example/x", manifest, "t0k"))
        assertNull(Auth.headerFor("http://raw.githubusercontent.com/x", manifest, "t0k"))
    }

    @Test fun noTokenNoHeader() {
        assertNull(Auth.headerFor("https://raw.githubusercontent.com/x", manifest, null))
        assertNull(Auth.headerFor("https://raw.githubusercontent.com/x", manifest, ""))
        assertNull(Auth.headerFor("not a url", manifest, "t0k"))
    }
}
