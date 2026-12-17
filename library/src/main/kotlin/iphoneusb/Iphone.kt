package iphoneusb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.io.IOException

/** Keeps pair records between runs, so an iPhone asks for Trust only once. A record is a secret: store it encrypted. */
public interface PairRecordStore {
    /** The record for the iPhone [udid], or null. */
    public fun load(udid: String): PairRecord?

    /** Remembers [record] for [udid]. */
    public fun save(udid: String, record: PairRecord)

    /** Forgets the iPhone. */
    public fun forget(udid: String)
}

/** What someone has to do on the iPhone before it will pair. */
public enum class PairingStep { TapTrust, Unlock }

/**
 * One iPhone or iPad on the USB cable.
 *
 * Every call blocks, so use it off the main thread. Failures are [IOException]; an error the iPhone itself gave is a
 * [LockdownException].
 *
 * [log] gets step names and error codes, never a serial number or another value read from the iPhone.
 */
public class Iphone(pipe: MuxPipe, private val log: (String) -> Unit = {}) : AutoCloseable {
    private val mux = UsbMux(pipe, log)

    init {
        try {
            mux.start()
        } catch (error: IOException) {
            mux.close()
            throw error
        }
    }

    /** The iPhone's unique id, which it gives without being paired. */
    public val udid: String by lazy {
        lockdown { it.value("UniqueDeviceID") as? String } ?: throw IOException("The iPhone gave no device id")
    }

    /**
     * Runs [block] in a trusted session.
     *
     * An iPhone that is not in [store] shows its Trust prompt. [onWaiting] says what it is waiting for, and the call
     * gives up after [trustTimeoutMs]. A record the iPhone no longer accepts is replaced the same way.
     */
    public fun <T> trusted(
        store: PairRecordStore,
        trustTimeoutMs: Long = 120_000,
        onWaiting: (PairingStep) -> Unit = {},
        block: (TrustedSession) -> T,
    ): T {
        store.load(udid)?.let { saved ->
            val session = try {
                open(saved)
            } catch (error: LockdownException) {
                if (error.code !in STALE_PAIRING) throw error
                log("The iPhone no longer trusts this device (${error.code})")
                store.forget(udid)
                null
            }
            if (session != null) return session.use(block)
        }
        val record = pair(trustTimeoutMs, onWaiting)
        store.save(udid, record)
        return open(record).use(block)
    }

    override fun close(): Unit = mux.close()

    /** Starts a session as [record]. */
    private fun open(record: PairRecord): TrustedSession {
        val client = LockdownClient(mux.connect(LockdownClient.PORT))
        try {
            client.startSession(record)
        } catch (error: IOException) {
            client.close()
            throw error
        }
        log("Trusted session started")
        return TrustedSession(mux, record, client)
    }

    /** Asks for Trust and waits for the tap. */
    private fun pair(timeoutMs: Long, onWaiting: (PairingStep) -> Unit): PairRecord = lockdown { client ->
        val key = client.value("DevicePublicKey") as? ByteArray ?: throw IOException("The iPhone gave no public key")
        val record = PairRecord.create(key)
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        var last: PairingStep? = null
        while (true) {
            val step = try {
                client.pair(record)
                break
            } catch (error: LockdownException) {
                WAITING[error.code] ?: throw error
            }
            if (step != last) onWaiting(step)
            last = step
            if (System.nanoTime() >= deadline) throw IOException("The iPhone was not trusted in time")
            Thread.sleep(PAIR_INTERVAL_MS)
        }
        log("Paired")
        record
    }

    /** Runs [block] on a fresh, unpaired lockdownd connection. */
    private fun <T> lockdown(block: (LockdownClient) -> T): T =
        LockdownClient(mux.connect(LockdownClient.PORT)).use(block)

    public companion object {
        private const val PAIR_INTERVAL_MS = 1_000L
        private val STALE_PAIRING = setOf("InvalidHostID", "InvalidPairRecord", "InvalidHost", "MissingPairRecord")
        private val WAITING = mapOf(
            "PairingDialogResponsePending" to PairingStep.TapTrust,
            "PasswordProtected" to PairingStep.Unlock,
        )

        /** The iPhones and iPads that are plugged in. */
        public fun devices(usbManager: UsbManager): List<UsbDevice> = AppleUsb.devices(usbManager)

        /** Opens [device]. The app must already hold Android's USB permission for it. */
        public fun open(usbManager: UsbManager, device: UsbDevice, log: (String) -> Unit = {}): Iphone =
            Iphone(AppleUsb.open(usbManager, device, log), log)
    }
}
