package dev.vynkor.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class HostErrorTest {
    private fun kind(raw: String) = HostError.classify(raw)

    @Test
    fun dnsFailureIsNameNotFound() {
        assertEquals(
            HostError.NameNotFound,
            kind("websocket connect: IO error: failed to lookup address information: No address associated with hostname"),
        )
        assertEquals(HostError.NameNotFound, kind("IO error: Name or service not known"))
    }

    @Test
    fun refusedTimedOutAndNoRoute() {
        assertEquals(HostError.Refused, kind("websocket connect: IO error: Connection refused (os error 111)"))
        assertEquals(HostError.TimedOut, kind("websocket connect: no answer from 10.0.0.2:7443 within 10s"))
        assertEquals(HostError.TimedOut, kind("operation timed out"))
        assertEquals(HostError.NoRoute, kind("IO error: Network is unreachable (os error 101)"))
        assertEquals(HostError.NoRoute, kind("IO error: No route to host (os error 113)"))
    }

    @Test
    fun certificateAndAuthProblems() {
        assertEquals(HostError.Certificate, kind("websocket connect: TLS error: invalid peer certificate: UnknownIssuer"))
        assertEquals(HostError.Certificate, kind("websocket connect: bad cert pem: x"))
        assertEquals(HostError.Rejected, kind("websocket connect: HTTP error: 401 Unauthorized"))
        assertEquals(HostError.Rejected, kind("HTTP error: 403 Forbidden"))
    }

    @Test
    fun badAddress() {
        assertEquals(HostError.BadAddress, kind("websocket connect: relative URL without a base"))
        assertEquals(HostError.BadAddress, kind("websocket connect: URL error: Unsupported URL scheme"))
    }

    @Test
    fun anythingElseIsUnknown() {
        assertEquals(HostError.Unknown, kind("websocket connect: something odd"))
        assertEquals(HostError.Unknown, kind(""))
    }
}
