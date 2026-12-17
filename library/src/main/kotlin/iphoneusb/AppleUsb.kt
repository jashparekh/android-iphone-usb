package iphoneusb

import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

/**
 * Finds and opens the usbmux interface of a cabled iPhone through Android's USB API.
 *
 * The interface sits in a USB configuration that Android does not select by itself, and Android's photo importer may be
 * holding the iPhone. Each step is logged, so a failure says which one it was.
 */
internal object AppleUsb {
    const val VENDOR_ID = 0x05AC

    /** iPhones and iPads in normal mode. Leaves out Apple chargers, adapters and phones in recovery. */
    private val PRODUCT_IDS = 0x1290..0x12BF

    private const val MUX_CLASS = 255
    private const val MUX_SUBCLASS = 254
    private const val MUX_PROTOCOL = 2
    private const val GET_CONFIGURATION = 0x08
    private const val CONTROL_TIMEOUT_MS = 1_000
    private const val CONFIGURATION_ATTEMPTS = 3
    private const val CONFIGURATION_RETRY_MS = 300L

    /** The iPhones and iPads on the bus. */
    fun devices(usbManager: UsbManager): List<UsbDevice> =
        usbManager.deviceList.values.filter { it.vendorId == VENDOR_ID && it.productId in PRODUCT_IDS }

    /** Opens [device], which the user must already have allowed. */
    fun open(usbManager: UsbManager, device: UsbDevice, log: (String) -> Unit): AndroidMuxPipe {
        log("iPhone on USB, product 0x${device.productId.toString(16)}, ${device.configurationCount} configurations")
        configurations(device).forEach { log("  configuration ${it.id}: ${describe(it)}") }
        val (configuration, mux) = findMux(device)
            ?: throw IOException("No usbmux interface. Unlock the iPhone and plug it in again")
        val connection = usbManager.openDevice(device) ?: throw IOException("Android would not open the iPhone")
        try {
            select(device, connection, configuration, log)
            if (!connection.claimInterface(mux, true)) throw IOException("Could not claim the usbmux interface")
            log("Claimed usbmux interface ${mux.id}")
            return AndroidMuxPipe(
                connection,
                mux,
                endpoint(mux, UsbConstants.USB_DIR_IN),
                endpoint(mux, UsbConstants.USB_DIR_OUT),
            )
        } catch (error: IOException) {
            connection.close()
            throw error
        }
    }

    /** Makes [wanted] the active configuration, taking the phone from whoever holds its interfaces first. */
    private fun select(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        wanted: UsbConfiguration,
        log: (String) -> Unit,
    ) {
        repeat(CONFIGURATION_ATTEMPTS) { attempt ->
            val active = activeConfiguration(connection)
            log("Active configuration ${active ?: "unknown"}, usbmux needs ${wanted.id}")
            if (active == wanted.id) return
            // The kernel refuses to switch while any interface is held; a forced claim evicts the holder.
            configurations(device).firstOrNull { it.id == active }?.let { current ->
                interfaces(current).forEach { held ->
                    val claimed = connection.claimInterface(held, true)
                    if (claimed) connection.releaseInterface(held)
                    log("  freed interface ${held.id}: $claimed")
                }
            }
            val switched = connection.setConfiguration(wanted)
            log("  switch to configuration ${wanted.id}, attempt ${attempt + 1}: $switched")
            if (switched) return
            Thread.sleep(CONFIGURATION_RETRY_MS)
        }
        throw IOException("Android would not switch the iPhone to its usbmux configuration")
    }

    /** The number of the configuration in use, from a standard GET_CONFIGURATION request. Null when it fails. */
    private fun activeConfiguration(connection: UsbDeviceConnection): Int? {
        val answer = ByteArray(1)
        val count = connection.controlTransfer(
            UsbConstants.USB_DIR_IN, GET_CONFIGURATION, 0, 0, answer, 1, CONTROL_TIMEOUT_MS,
        )
        return if (count == 1) answer[0].toInt() and 0xFF else null
    }

    /** The first configuration with a usbmux interface, and that interface. */
    private fun findMux(device: UsbDevice): Pair<UsbConfiguration, UsbInterface>? =
        configurations(device).firstNotNullOfOrNull { configuration ->
            interfaces(configuration).firstOrNull {
                it.interfaceClass == MUX_CLASS &&
                    it.interfaceSubclass == MUX_SUBCLASS &&
                    it.interfaceProtocol == MUX_PROTOCOL &&
                    it.endpointCount >= 2
            }?.let { configuration to it }
        }

    /** All configurations of [device]. */
    private fun configurations(device: UsbDevice): List<UsbConfiguration> =
        (0 until device.configurationCount).map(device::getConfiguration)

    /** All interfaces of [configuration]. */
    private fun interfaces(configuration: UsbConfiguration): List<UsbInterface> =
        (0 until configuration.interfaceCount).map(configuration::getInterface)

    /** Interface numbers and classes, for the log. */
    private fun describe(configuration: UsbConfiguration): String = interfaces(configuration).joinToString {
        "${it.id}=${it.interfaceClass}.${it.interfaceSubclass}.${it.interfaceProtocol}"
    }

    /** The bulk endpoint of [mux] in [direction]. */
    private fun endpoint(mux: UsbInterface, direction: Int): UsbEndpoint =
        (0 until mux.endpointCount).map(mux::getEndpoint)
            .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == direction }
            ?: throw IOException("The usbmux interface is missing an endpoint")
}

/** [MuxPipe] over a claimed usbmux interface. */
internal class AndroidMuxPipe(
    private val connection: UsbDeviceConnection,
    private val mux: UsbInterface,
    private val inbound: UsbEndpoint,
    private val outbound: UsbEndpoint,
) : MuxPipe {
    private val request = UsbRequest()
    private val buffer = ByteBuffer.allocate(READ_BYTES)
    private var queued = false
    private var emptyReads = 0
    private var closed = false

    override val maxPacketSize: Int = outbound.maxPacketSize

    init {
        if (!request.initialize(connection, inbound)) throw IOException("Could not start reading from the iPhone")
    }

    override fun write(bytes: ByteArray) {
        val sent = connection.bulkTransfer(outbound, bytes, bytes.size, WRITE_TIMEOUT_MS)
        if (sent != bytes.size) throw IOException("USB write failed ($sent of ${bytes.size} bytes)")
    }

    /**
     * Uses a queued request, not `bulkTransfer`: a bulk read that times out can throw away bytes that had arrived,
     * while a request stays queued and loses nothing.
     */
    override fun read(): ByteArray = synchronized(request) {
        if (closed) throw IOException("The USB link is closed")
        if (!queued) {
            buffer.clear()
            if (!request.queue(buffer)) throw IOException("The iPhone was unplugged")
            queued = true
        }
        val finished = try {
            connection.requestWait(READ_WAIT_MS)
        } catch (_: TimeoutException) {
            return ByteArray(0)
        } ?: throw IOException("The iPhone was unplugged")
        check(finished === request) { "Unexpected USB request" }
        queued = false
        buffer.flip()
        val bytes = ByteArray(buffer.remaining()).also(buffer::get)
        // Android does not report a failed read; it just comes back empty, over and over.
        emptyReads = if (bytes.isEmpty()) emptyReads + 1 else 0
        if (emptyReads > MAX_EMPTY_READS) throw IOException("The iPhone keeps ending USB reads with no data")
        bytes
    }

    /** Waits for a read in progress (at most [READ_WAIT_MS]) so the connection is never closed under it. */
    override fun close(): Unit = synchronized(request) {
        if (closed) return
        closed = true
        if (queued) request.cancel()
        request.close()
        connection.releaseInterface(mux)
        connection.close()
    }

    /** Sizes and timings. */
    private companion object {
        const val READ_BYTES = 16 * 1024
        const val READ_WAIT_MS = 250L
        const val WRITE_TIMEOUT_MS = 5_000
        const val MAX_EMPTY_READS = 100
    }
}
