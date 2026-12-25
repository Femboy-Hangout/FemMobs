package dev.femmobs

import dev.femmobs.proxy.NetworkStatus
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The message from the proxy to the servers, for NPCs with a `server`. */
class NetworkStatusTest {
    @Test
    fun `counts and maintenance survive the trip, whatever the case of the name`() {
        val sent = NetworkStatus(mapOf("SMP" to NetworkStatus.Server(7, true), "hub" to NetworkStatus.Server(0, false)))
        val got = NetworkStatus.read(sent.write())
        assertEquals(sent, got)
        assertEquals(NetworkStatus.Server(7, true), got.server("Smp"))
        assertNull(got.server("nope"))
    }

    @Test
    fun `garbage is refused`() {
        assertFailsWith<IOException> { NetworkStatus.read(ByteArray(0)) }
        assertFailsWith<IOException> { NetworkStatus.read(byteArrayOf(9, 0, 0)) }
        assertFailsWith<IOException> { NetworkStatus.read(byteArrayOf(1, 0, 5)) }
    }
}
