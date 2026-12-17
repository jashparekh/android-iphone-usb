package iphoneusb

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/** Raw bytes to and from the iPhone's usbmux interface; the Android one is [AndroidMuxPipe], tests use a fake. */
public interface MuxPipe : AutoCloseable {
    /** USB packet size of the OUT endpoint. A transfer that is an exact multiple of it would need a terminator. */
    public val maxPacketSize: Int

    /** Sends all of [bytes] as one transfer, or throws [IOException]. */
    public fun write(bytes: ByteArray)

    /** Waits for the next bytes; empty when nothing arrived for a while. Throws [IOException] once the link is gone. */
    public fun read(): ByteArray
}

/** Numbers of Apple's usbmux protocol as spoken on the cable. All integers are big endian. */
internal object MuxWire {
    const val PROTOCOL_VERSION = 0
    const val PROTOCOL_CONTROL = 1
    const val PROTOCOL_SETUP = 2
    const val PROTOCOL_TCP = 6

    const val HEADER_V1 = 8
    const val HEADER_V2 = 16
    const val TCP_HEADER = 20

    const val MAGIC_FROM_HOST = 0xFEEDFACE.toInt()
    const val MAGIC_FROM_DEVICE = 0xFACEFACE.toInt()
    const val SETUP_PAYLOAD: Byte = 0x07

    const val FIN = 0x01
    const val SYN = 0x02
    const val RST = 0x04
    const val ACK = 0x10

    /** Windows are sent divided by 256. */
    const val WINDOW_SHIFT = 8
    const val RECEIVE_WINDOW = 128 * 1024
    const val MAX_SEND_PACKET = 16 * 1024

    /** Anything longer than this means the stream is out of step. */
    const val MAX_RECEIVE_PACKET = 1024 * 1024
}

/** One TCP-like segment carried by usbmux. Sequence numbers wrap, so they are compared as raw ints. */
internal class TcpSegment(
    val sourcePort: Int,
    val destinationPort: Int,
    val sequence: Int,
    val acknowledgement: Int,
    val flags: Int,
    val window: Int,
    val payload: ByteArray = ByteArray(0),
) {
    /** The segment as it goes inside a mux packet. Checksum and urgent pointer are unused. */
    fun encode(): ByteArray = ByteBuffer.allocate(MuxWire.TCP_HEADER + payload.size)
        .putShort(sourcePort.toShort())
        .putShort(destinationPort.toShort())
        .putInt(sequence)
        .putInt(acknowledgement)
        .put((MuxWire.TCP_HEADER / 4 shl 4).toByte())
        .put(flags.toByte())
        .putShort((window shr MuxWire.WINDOW_SHIFT).toShort())
        .putInt(0)
        .put(payload)
        .array()

    /** Parsing. */
    companion object {
        /** Reads a segment from a mux packet's [body]. */
        fun decode(body: ByteArray): TcpSegment {
            if (body.size < MuxWire.TCP_HEADER) throw IOException("TCP segment too short: ${body.size} bytes")
            val buffer = ByteBuffer.wrap(body)
            val source = buffer.short.toInt() and 0xFFFF
            val destination = buffer.short.toInt() and 0xFFFF
            val sequence = buffer.int
            val acknowledgement = buffer.int
            val offset = (buffer.get().toInt() and 0xFF shr 4) * 4
            val flags = buffer.get().toInt() and 0xFF
            val window = (buffer.short.toInt() and 0xFFFF) shl MuxWire.WINDOW_SHIFT
            if (offset < MuxWire.TCP_HEADER || offset > body.size) throw IOException("Bad TCP header length: $offset")
            return TcpSegment(
                source, destination, sequence, acknowledgement, flags, window, body.copyOfRange(offset, body.size),
            )
        }
    }
}

/** Cuts the incoming byte stream back into mux packets, which need not line up with USB transfers. */
internal class MuxPacketReader {
    private var pending = ByteArray(0)

    /** Adds [bytes] and returns every packet that is now complete, header included. */
    fun push(bytes: ByteArray): List<ByteArray> {
        pending += bytes
        val packets = mutableListOf<ByteArray>()
        while (pending.size >= MuxWire.HEADER_V1) {
            val length = ByteBuffer.wrap(pending).getInt(4)
            if (length < MuxWire.HEADER_V1 || length > MuxWire.MAX_RECEIVE_PACKET) {
                throw IOException("Lost step with the iPhone: packet length $length")
            }
            if (pending.size < length) break
            packets += pending.copyOfRange(0, length)
            pending = pending.copyOfRange(length, pending.size)
        }
        return packets
    }
}

/**
 * The host side of usbmux for one cabled iPhone: what a Mac's usbmuxd does, inside this process.
 *
 * It negotiates the protocol version, then carries any number of TCP-like connections to ports on the phone.
 * Written from the protocol, using the MIT-licensed hack-different/webmuxd as the reference; no code comes from the
 * GPL usbmuxd.
 *
 * One background thread reads [pipe]. All protocol state is guarded by [lock].
 */
internal class UsbMux(private val pipe: MuxPipe, private val log: (String) -> Unit = {}) : AutoCloseable {
    private val lock = Object()
    private val packets = MuxPacketReader()
    private val channels = mutableMapOf<Int, MuxChannel>()
    private var version = 0
    private var sendSequence = 0
    private var receiveSequence = 0xFFFF
    private var nextPort = 1
    private var failure: IOException? = null
    private var closed = false

    /** Agrees on the protocol version with the phone. Call once, before [connect]. */
    fun start(timeoutMs: Long = 5_000) {
        thread(name = "iphone-usbmux", isDaemon = true) { readLoop() }
        synchronized(lock) {
            send(MuxWire.PROTOCOL_VERSION, ByteBuffer.allocate(12).putInt(2).putInt(0).putInt(0).array())
            awaitLocked(timeoutMs, "The iPhone did not answer the usbmux version request") { version != 0 }
        }
    }

    /** Opens a connection to [port] on the phone. */
    fun connect(port: Int, timeoutMs: Long = 5_000): MuxChannel = synchronized(lock) {
        check(version != 0) { "start() has not finished" }
        val channel = MuxChannel(nextPort++, port)
        channels[channel.localPort] = channel
        channel.transmit(MuxWire.SYN)
        try {
            awaitLocked(timeoutMs, "Port $port on the iPhone did not answer") {
                channel.error?.let { throw it }
                channel.connected
            }
        } catch (error: IOException) {
            channels.remove(channel.localPort)
            throw error
        }
        channel
    }

    /** Closes every connection and the cable link. */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            channels.values.toList().forEach { it.close() }
            closed = true
            failLocked(IOException("The USB link was closed"))
        }
        pipe.close()
    }

    /** Reads until the link ends, then wakes everyone who is waiting on it. */
    private fun readLoop() {
        try {
            while (synchronized(lock) { !closed }) {
                val bytes = pipe.read()
                if (bytes.isEmpty()) continue
                synchronized(lock) { packets.push(bytes).forEach(::handlePacket) }
            }
        } catch (error: IOException) {
            synchronized(lock) { failLocked(error) }
        }
    }

    /** Records why the link ended and wakes all waiters. */
    private fun failLocked(error: IOException) {
        if (failure == null) failure = error
        channels.values.forEach { if (it.error == null) it.error = error }
        lock.notifyAll()
    }

    /** Waits on [lock] until [done], the link fails, or [timeoutMs] passes. */
    private fun awaitLocked(timeoutMs: Long, message: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * NANOS_PER_MS
        while (!done()) {
            failure?.let { throw IOException(it.message, it) }
            val remaining = (deadline - System.nanoTime()) / NANOS_PER_MS
            if (remaining <= 0) throw IOException(message)
            lock.wait(remaining)
        }
    }

    /** Dispatches one whole packet. */
    private fun handlePacket(packet: ByteArray) {
        val header = ByteBuffer.wrap(packet)
        val protocol = header.getInt(0)
        if (protocol == MuxWire.PROTOCOL_VERSION) {
            handleVersion(packet.copyOfRange(MuxWire.HEADER_V1, packet.size))
            return
        }
        val headerSize = if (version >= 2) MuxWire.HEADER_V2 else MuxWire.HEADER_V1
        if (packet.size < headerSize) throw IOException("Mux packet too short: ${packet.size} bytes")
        if (version >= 2) {
            if (header.getInt(8) != MuxWire.MAGIC_FROM_DEVICE) throw IOException("Mux packet without its marker")
            receiveSequence = header.getShort(14).toInt() and 0xFFFF
        }
        val body = packet.copyOfRange(headerSize, packet.size)
        when (protocol) {
            MuxWire.PROTOCOL_TCP -> handleSegment(TcpSegment.decode(body))
            // The text can be anything the phone likes, so only its presence is logged.
            MuxWire.PROTOCOL_CONTROL -> log("iPhone sent a usbmux control message (${body.size} bytes)")
            else -> log("Ignored usbmux protocol $protocol")
        }
    }

    /** Takes the phone's version answer; version 2 also wants a setup packet. */
    private fun handleVersion(body: ByteArray) {
        if (version != 0) return
        if (body.size < 8) throw IOException("usbmux version answer too short")
        val major = ByteBuffer.wrap(body).int
        if (major !in 1..2) throw IOException("The iPhone speaks usbmux version $major, which is not supported")
        version = major
        if (major == 2) {
            sendSequence = 0
            receiveSequence = 0xFFFF
            send(MuxWire.PROTOCOL_SETUP, byteArrayOf(MuxWire.SETUP_PAYLOAD))
        }
        log("usbmux version $major agreed")
        lock.notifyAll()
    }

    /** Hands [segment] to its connection. */
    private fun handleSegment(segment: TcpSegment) {
        val channel = channels[segment.destinationPort]?.takeIf { it.remotePort == segment.sourcePort } ?: return
        channel.receive(segment)
        if (channel.error != null) channels.remove(channel.localPort)
        lock.notifyAll()
    }

    /** Wraps [body] in a mux header and writes it. Call with [lock] held so packets keep their order. */
    private fun send(protocol: Int, body: ByteArray) {
        val numbered = protocol != MuxWire.PROTOCOL_VERSION && version >= 2
        val headerSize = if (numbered) MuxWire.HEADER_V2 else MuxWire.HEADER_V1
        val packet = ByteBuffer.allocate(headerSize + body.size).putInt(protocol).putInt(headerSize + body.size)
        if (numbered) {
            packet.putInt(MuxWire.MAGIC_FROM_HOST).putShort(sendSequence.toShort()).putShort(receiveSequence.toShort())
            sendSequence = (sendSequence + 1) and 0xFFFF
        }
        pipe.write(packet.put(body).array())
    }

    /** One connection to a port on the phone, used as a pair of blocking streams. */
    inner class MuxChannel internal constructor(
        internal val localPort: Int,
        internal val remotePort: Int,
    ) : AutoCloseable {
        internal var connected = false
        internal var error: IOException? = null
        private var sequence = 0
        private var acknowledged = 0
        private var expected = 0
        private var peerWindow = 0
        private var received = ByteArray(0)
        private var endOfStream = false

        /** Longest a read waits for the phone. Raised for slow services. */
        @Volatile var readTimeoutMs: Long = 10_000

        /** Bytes from the phone. */
        val input: InputStream = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = synchronized(lock) {
                if (length == 0) return 0
                awaitLocked(readTimeoutMs, "The iPhone stopped answering") {
                    if (received.isEmpty() && !endOfStream) error?.let { throw it }
                    received.isNotEmpty() || endOfStream
                }
                if (received.isEmpty()) return -1
                val count = minOf(length, received.size)
                received.copyInto(buffer, offset, 0, count)
                received = received.copyOfRange(count, received.size)
                count
            }
        }

        /** Bytes to the phone. */
        val output: OutputStream = object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                sendData(buffer.copyOfRange(offset, offset + length))
            }
        }

        /** Sends [bytes], waiting for room in the phone's window as needed. */
        private fun sendData(bytes: ByteArray) = synchronized(lock) {
            var sent = 0
            while (sent < bytes.size) {
                awaitLocked(WRITE_TIMEOUT_MS, "The iPhone stopped accepting data") {
                    error?.let { throw it }
                    room() > 0
                }
                val count = segmentSize(minOf(bytes.size - sent, room()))
                transmit(MuxWire.ACK, bytes.copyOfRange(sent, sent + count))
                sequence += count
                sent += count
            }
        }

        /** Bytes the phone will still take. */
        private fun room(): Int = peerWindow - (sequence - acknowledged)

        /** Up to [wanted] bytes, adjusted so the USB transfer never ends on a packet boundary. */
        private fun segmentSize(wanted: Int): Int {
            val overhead = MuxWire.HEADER_V2 + MuxWire.TCP_HEADER
            val count = minOf(wanted, MuxWire.MAX_SEND_PACKET - overhead)
            return if ((count + overhead) % pipe.maxPacketSize == 0) count - 1 else count
        }

        /** Sends one segment with the current counters. */
        internal fun transmit(flags: Int, payload: ByteArray = ByteArray(0)) {
            val segment = TcpSegment(
                localPort, remotePort, sequence, expected, flags, MuxWire.RECEIVE_WINDOW, payload,
            )
            send(MuxWire.PROTOCOL_TCP, segment.encode())
        }

        /** Applies one segment from the phone. */
        internal fun receive(segment: TcpSegment) {
            acknowledged = segment.acknowledgement
            peerWindow = segment.window
            when {
                segment.flags and MuxWire.RST != 0 -> {
                    error = if (connected) {
                        IOException("The iPhone closed the connection")
                    } else {
                        PortRefusedException(remotePort)
                    }
                }
                !connected && segment.flags and (MuxWire.SYN or MuxWire.ACK) == MuxWire.SYN or MuxWire.ACK -> {
                    sequence += 1
                    expected = segment.sequence + 1
                    connected = true
                    transmit(MuxWire.ACK)
                }
                connected -> receiveData(segment)
            }
        }

        /** Buffers in-order data and acknowledges it straight away; the phone stalls without prompt ACKs. */
        private fun receiveData(segment: TcpSegment) {
            val finished = segment.flags and MuxWire.FIN != 0
            if (segment.payload.isEmpty() && !finished) return
            if (segment.sequence != expected) throw IOException("Data from the iPhone arrived out of order")
            received += segment.payload
            expected += segment.payload.size + if (finished) 1 else 0
            transmit(MuxWire.ACK)
            if (finished) endOfStream = true
        }

        /** Ends the connection. The phone expects a reset, not a FIN exchange. */
        override fun close(): Unit = synchronized(lock) {
            if (error != null) return
            error = IOException("The connection is closed")
            channels.remove(localPort)
            if (failure == null) {
                try {
                    transmit(MuxWire.RST or MuxWire.ACK)
                } catch (gone: IOException) {
                    log("The link ended before a connection could be closed (${gone.javaClass.simpleName})")
                }
            }
        }
    }

    /** Timing constants. */
    private companion object {
        const val NANOS_PER_MS = 1_000_000L
        const val WRITE_TIMEOUT_MS = 10_000L
    }
}

/** The iPhone would not open [port]. */
internal class PortRefusedException(port: Int) : IOException("The iPhone refused port $port")
