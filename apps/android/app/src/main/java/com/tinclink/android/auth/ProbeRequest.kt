package com.tinclink.android.auth

import java.io.InterruptedIOException
import java.net.HttpURLConnection

/** One UI probe owns its connections, including the login-to-download transition. */
class ProbeRequest {
    private val lock = Any()
    private var cancelled = false
    private var connection: HttpURLConnection? = null

    fun checkActive() = synchronized(lock) {
        if (cancelled) throw InterruptedIOException("Probe cancelled")
    }

    fun attach(next: HttpURLConnection) {
        val accepted = synchronized(lock) {
            if (cancelled) false else {
                check(connection == null)
                connection = next
                true
            }
        }
        if (!accepted) {
            next.disconnect()
            throw InterruptedIOException("Probe cancelled")
        }
    }

    fun detach(current: HttpURLConnection) = synchronized(lock) {
        if (connection === current) connection = null
    }

    fun cancel() {
        val current = synchronized(lock) {
            cancelled = true
            connection.also { connection = null }
        }
        current?.disconnect()
    }
}
