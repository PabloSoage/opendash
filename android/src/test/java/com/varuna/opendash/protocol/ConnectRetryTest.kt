package com.varuna.opendash.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException

class ConnectRetryTest {
    @Test
    fun onlyAMissingRouteIsWorthAnotherTry() {
        assertTrue(Sm3Client.noRouteYet(NoRouteToHostException("No route to host")))
        assertTrue(Sm3Client.noRouteYet(ConnectException("connect failed: ENETUNREACH (Network is unreachable)")))
        assertTrue(Sm3Client.noRouteYet(IOException("x", IOException("EHOSTUNREACH"))))
        assertFalse(Sm3Client.noRouteYet(ConnectException("connect failed: ECONNREFUSED (Connection refused)")))
        assertFalse(Sm3Client.noRouteYet(SocketTimeoutException("failed to connect after 4000ms")))
    }

    private fun attemptsFor(failure: Exception): Int {
        val client = Sm3Client()
        var tries = 0
        client.bindSocket = { tries++; throw failure }
        assertThrows(failure.javaClass) { client.connect(timeoutMs = 100) }
        return tries
    }

    @Test
    fun triesAgainOnlyWhileThereIsNoRoute() {
        assertEquals(Sm3Client.CONNECT_ATTEMPTS, attemptsFor(ConnectException("ENETUNREACH")))
        assertEquals(1, attemptsFor(ConnectException("ECONNREFUSED")))
    }
}
