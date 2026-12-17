package iphoneusb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Pairing, trusted reads and services, against a simulated iPhone. */
class IphoneTest {
    private class MemoryStore : PairRecordStore {
        val saved = mutableMapOf<String, String>()
        override fun load(udid: String) = saved[udid]?.let(PairRecord::deserialize)
        override fun save(udid: String, record: PairRecord) {
            saved[udid] = record.serialize()
        }
        override fun forget(udid: String) {
            saved.remove(udid)
        }
    }

    private val store = MemoryStore()

    @Test
    fun `asks for trust, then reads over TLS`() {
        val phone = FakeIphone(pairAnswers = mutableListOf("PasswordProtected", "PairingDialogResponsePending", null))
        val steps = mutableListOf<PairingStep>()
        Iphone(phone).use { iphone ->
            iphone.trusted(store, onWaiting = steps::add) { session ->
                assertEquals("TESTSERIAL", session.value("SerialNumber"))
                assertEquals(87L, session.value("BatteryCurrentCapacity", "com.apple.mobile.battery"))
                assertNull(session.value("NoSuchKey"))
                assertEquals(147L, session.registryEntry("AppleSmartBattery")["CycleCount"])
                assertEquals(emptyMap<String, Any>(), session.registryEntry("NotOnThisModel"))
            }
        }
        assertEquals(listOf(PairingStep.Unlock, PairingStep.TapTrust), steps)
        assertTrue("a transfer ends on a packet boundary", phone.transferSizes.none { it % 512 == 0 })
    }

    @Test
    fun `asks for trust only once`() {
        val phone = FakeIphone()
        Iphone(phone).use { it.trusted(store) {} }
        val again = phone.replugged()
        Iphone(again).use { iphone -> iphone.trusted(store) { it.value("SerialNumber") } }
        assertTrue("Pair" !in again.requests)
    }

    @Test
    fun `pairs again when the iPhone forgot this device`() {
        val phone = FakeIphone()
        Iphone(phone).use { it.trusted(store) {} }
        val first = store.saved.values.single()
        val again = phone.replugged().also { it.trusted = null }
        Iphone(again).use { it.trusted(store) {} }
        assertTrue(store.saved.values.single() != first)
    }

    @Test
    fun `remembers nothing when trust is refused`() {
        Iphone(FakeIphone(pairAnswers = mutableListOf("UserDeniedPairing"))).use { iphone ->
            val error = assertThrows(LockdownException::class.java) { iphone.trusted(store) {} }
            assertEquals("UserDeniedPairing", error.code)
        }
        assertTrue(store.saved.isEmpty())
    }

    @Test
    fun `gives up when nobody taps Trust`() {
        Iphone(FakeIphone(pairAnswers = mutableListOf("PairingDialogResponsePending"))).use { iphone ->
            assertThrows(IOException::class.java) { iphone.trusted(store, trustTimeoutMs = 0) {} }
        }
        assertTrue(store.saved.isEmpty())
    }

    @Test
    fun `refuses an iPhone with another key`() {
        val phone = FakeIphone()
        Iphone(phone).use { it.trusted(store) {} }
        // Says it is the same iPhone, but cannot prove it.
        val impostor = FakeIphone().also { it.trusted = phone.trusted }
        Iphone(impostor).use { iphone ->
            assertThrows(Exception::class.java) { iphone.trusted(store) { it.value("SerialNumber") } }
        }
        assertTrue("StartService" !in impostor.requests)
    }

    @Test
    fun `starts a service again when its port is refused`() {
        val phone = FakeIphone().also { it.refusedConnections = 1 }
        Iphone(phone).use { iphone ->
            iphone.trusted(store) { assertEquals(147L, it.registryEntry("AppleSmartBattery")["CycleCount"]) }
        }
        assertEquals(2, phone.requests.count { it == "StartService" })
        assertEquals(1, phone.serviceRequests.size)
    }

    @Test
    fun `logs no value read from the iPhone`() {
        val lines = mutableListOf<String>()
        val phone = FakeIphone()
        Iphone(phone) { lines += it }.use { iphone -> iphone.trusted(store) { it.value("SerialNumber") } }
        assertTrue(lines.isNotEmpty())
        assertTrue(lines.none { line -> phone.values.values.filterIsInstance<String>().any { it in line } })
    }
}
