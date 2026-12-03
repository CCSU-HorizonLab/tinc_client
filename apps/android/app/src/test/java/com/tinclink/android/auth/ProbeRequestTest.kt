package com.tinclink.android.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ProbeRequestTest {
    private class Connection : HttpURLConnection(URL("https://example.invalid/")) {
        var disconnects = 0
        override fun disconnect() { disconnects++ }
        override fun connect() = Unit
        override fun usingProxy() = false
    }

    @Test fun cancelClosesCurrentConnectionAndIsIdempotent() {
        val request = ProbeRequest()
        val connection = Connection()
        request.attach(connection)
        request.cancel()
        request.cancel()
        assertEquals(1, connection.disconnects)
        assertThrows(InterruptedIOException::class.java) { request.checkActive() }
    }

    @Test fun cancelBetweenLoginAndDownloadRejectsTheNextConnection() {
        val request = ProbeRequest()
        val login = Connection()
        val download = Connection()
        request.attach(login)
        request.detach(login)
        request.cancel()
        assertThrows(InterruptedIOException::class.java) { request.attach(download) }
        assertEquals(0, login.disconnects)
        assertEquals(1, download.disconnects)
    }

    @Test fun oldConnectionCleanupCannotDetachTheDownload() {
        val request = ProbeRequest()
        val login = Connection()
        val download = Connection()
        request.attach(login)
        request.detach(login)
        request.attach(download)
        request.detach(login)
        request.cancel()
        assertEquals(1, download.disconnects)
        val nextRequest = ProbeRequest()
        nextRequest.attach(Connection())
        nextRequest.checkActive()
        nextRequest.cancel()
    }

    @Test fun cancellationPublishedAcrossThreadsRejectsLateAttachment() {
        val request = ProbeRequest()
        val finished = CountDownLatch(1)
        Thread {
            request.cancel()
            finished.countDown()
        }.start()
        check(finished.await(2, TimeUnit.SECONDS))
        val connection = Connection()
        assertThrows(InterruptedIOException::class.java) { request.attach(connection) }
        assertEquals(1, connection.disconnects)
    }
}
