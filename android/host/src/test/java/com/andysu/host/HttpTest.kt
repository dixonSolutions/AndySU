package com.andysu.host

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HttpTest {
    @get:Rule val tmp = TemporaryFolder()
    private val body = ByteArray(4096) { it.toByte() }

    private class Reply(val code: Int, val bytes: ByteArray, val range: String? = null) :
        HttpURLConnection(URL("http://127.0.0.1/test")) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = code
        override fun getInputStream() = ByteArrayInputStream(bytes)
        override fun getHeaderField(name: String) = if (name == "Content-Range") range else null
    }

    @Test fun repeatedCutsAndNewSessionPreservePrefix() {
        val part = tmp.newFile()
        val retries = TransferRetries()
        for (i in 0..4) {
            val start = i * 512
            val response = Reply(if (i == 0) 200 else 206, body.copyOfRange(start, start + 512), "bytes $start-4095/4096")
            assertThrows(IOException::class.java) { Http.download(response, part, part.length(), 4096) }
            assertEquals(90_000, response.readTimeout)
            assertEquals("identity", response.getRequestProperty("Accept-Encoding"))
            if (i > 0) assertEquals("bytes=$start-", response.getRequestProperty("Range"))
            assertArrayEquals(body.copyOf(start + 512), part.readBytes())
            assertNotNull(retries.next(start.toLong(), part.length()))
        }
        val reopened = File(part.path)
        val rest = Reply(206, body.copyOfRange(2560, 4096), "bytes 2560-4095/4096")
        Http.download(rest, reopened, reopened.length(), 4096)
        assertEquals("bytes=2560-", rest.getRequestProperty("Range"))
        assertArrayEquals(body, reopened.readBytes())
    }

    @Test fun wrongOffsetDoesNotAppendAndIgnoredRangeReplaces() {
        val part = tmp.newFile()
        part.writeBytes(body.copyOf(512))
        for (header in listOf(null, "bytes 0-4095/4096", "bytes 512-4095/9999")) {
            assertThrows(IOException::class.java) { Http.download(Reply(206, body, header), part, 512, 4096) }
            assertArrayEquals(body.copyOf(512), part.readBytes())
        }
        assertThrows(IOException::class.java) { Http.download(Reply(200, ByteArray(128) { 7 }), part, 512, 4096) }
        assertArrayEquals(body.copyOf(512), part.readBytes())
        assertThrows(IOException::class.java) {
            Http.download(Reply(206, body.copyOf(512), "bytes 512-639/4096"), part, 512, 4096)
        }
        assertArrayEquals(body.copyOf(512), part.readBytes())
        Http.download(Reply(200, body), part, 512, 4096)
        assertArrayEquals(body, part.readBytes())
    }

    @Test fun stallsAndTrickleAreBounded() {
        val stalls = TransferRetries()
        assertEquals(500L, stalls.next(0, 0))
        assertEquals(1000L, stalls.next(0, 0))
        assertEquals(500L, stalls.next(0, 3))
        assertNotNull(stalls.next(3, 3))
        assertNotNull(stalls.next(3, 3))
        assertNull(stalls.next(3, 3))
        val trickle = TransferRetries()
        repeat(23) { assertNotNull(trickle.next(it.toLong(), it + 1L)) }
        assertNull(trickle.next(23, 24))
    }
}
