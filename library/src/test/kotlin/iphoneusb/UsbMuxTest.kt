package iphoneusb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.concurrent.thread

/** The usbmux layer on its own. */
class UsbMuxTest {
    /**
     * context: USB transfers do not line up with mux packets
     * given: the same exchange delivered a byte at a time and in one piece, on both protocol versions
     * expect: lockdownd answers every time
     */
    @Test
    fun copesWithAnyTransferSizes() {
        for (version in 1..2) for (chunk in listOf(1, 13, 16_384)) {
            UsbMux(FakeIphone(muxVersion = version, chunk = chunk)).use { mux ->
                mux.start()
                val type = LockdownClient(mux.connect(LockdownClient.PORT)).use { it.queryType() }
                assertEquals("com.apple.mobile.lockdown", type)
            }
        }
    }

    /**
     * context: sending more than the phone's window allows at once
     * given: a 20 KB request and a phone with a 1 KB window (the fake fails on an overrun)
     * expect: the request is split to fit and still answered
     */
    @Test
    fun staysInsideThePhonesWindow() {
        val phone = FakeIphone(window = 1024)
        UsbMux(phone).use { mux ->
            mux.start()
            LockdownClient(mux.connect(LockdownClient.PORT)).use { client ->
                assertEquals("18.1", client.value("ProductVersion"))
                assertThrows(LockdownException::class.java) { client.value("x".repeat(20_000)) }
            }
        }
        assertTrue(phone.transferSizes.none { it > 1024 + 36 || it % 512 == 0 })
    }

    /**
     * context: a service that is not there
     * given: a port the phone refuses
     * expect: connect fails with the port, and the link still works afterwards
     */
    @Test
    fun refusedPortDoesNotBreakTheLink() {
        UsbMux(FakeIphone()).use { mux ->
            mux.start()
            val error = assertThrows(IOException::class.java) { mux.connect(1) }
            assertTrue(error.message.orEmpty(), "port 1" in error.message.orEmpty())
            LockdownClient(mux.connect(LockdownClient.PORT)).use { it.queryType() }
        }
    }

    /**
     * context: the cable is pulled mid-read
     * given: a connection waiting for bytes that will not come
     * expect: the read fails at once, well before its own timeout
     */
    @Test
    fun unplugEndsAWaitingRead() {
        val phone = FakeIphone()
        UsbMux(phone).use { mux ->
            mux.start()
            val channel = mux.connect(LockdownClient.PORT)
            channel.readTimeoutMs = 60_000
            thread { Thread.sleep(100); phone.unplug() }
            val started = System.nanoTime()
            val error = assertThrows(IOException::class.java) { channel.input.read() }
            assertEquals("The iPhone was unplugged", error.message)
            assertTrue(System.nanoTime() - started < 5_000_000_000L)
        }
    }

    /**
     * context: garbage on the wire
     * given: a packet claiming an impossible length
     * expect: an error, not a wait for bytes that never come
     */
    @Test
    fun rejectsAnImpossibleLength() {
        assertThrows(IOException::class.java) {
            MuxPacketReader().push(byteArrayOf(0, 0, 0, 6, 0x7F, 0, 0, 0))
        }
    }
}
