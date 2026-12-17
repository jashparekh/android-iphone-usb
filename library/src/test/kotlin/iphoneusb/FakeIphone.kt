package iphoneusb

import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/**
 * The phone's end of the cable: usbmux, lockdownd, the Trust prompt and TLS.
 *
 * It is written from the same protocol notes as the code under test, so it proves the two halves agree and that the
 * code copes with awkward USB framing. It cannot prove that a real iPhone behaves the same way.
 */
internal class FakeIphone(
    private val muxVersion: Int = 2,
    private val chunk: Int = 7,
    private val pairAnswers: MutableList<String?> = mutableListOf(null),
    private val window: Int = 4 * 1024,
    private val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair(),
) : MuxPipe {
    private val toHost = LinkedBlockingQueue<ByteArray>()
    private val ports = mutableMapOf<Int, Port>()
    private var sendSequence = 0
    @Volatile private var unplugged = false

    /** What the Trust prompt stored, as lockdownd received it. */
    @Volatile var trusted: Map<*, *>? = null

    /** Every lockdownd request name, in order. */
    val requests: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    /** Every request sent to a started service, in order. */
    val serviceRequests: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    /** How many more connections to a started service are refused, as a real iPhone 15 did to the first one. */
    @Volatile
    var refusedConnections = 0

    /** Services this phone will not start. */
    val refused: MutableSet<String> = mutableSetOf()

    /** Hardware registry entries by class or name. Shapes are from an iPhone 15 on iOS 27; values are made up. */
    val registry: MutableMap<String, Map<String, Any>> = mutableMapOf(
        "AppleSmartBattery" to mapOf("CycleCount" to 147L, "BatteryData" to mapOf("DesignCapacity" to 3329L)),
    )

    /** Sizes of every transfer the host sent. */
    val transferSizes: MutableList<Int> = java.util.Collections.synchronizedList(mutableListOf())

    /** Values behind GetValue, by "domain/key". */
    val values: MutableMap<String, Any> = mutableMapOf(
        "/UniqueDeviceID" to "00008110-TEST",
        "/DevicePublicKey" to publicKeyPem(),
        "/SerialNumber" to "TESTSERIAL",
        "/InternationalMobileEquipmentIdentity" to "350000000000000",
        "/ProductType" to "iPhone14,5",
        "/ProductVersion" to "18.1",
        "/ActivationState" to "Activated",
        "/PasswordProtected" to false,
        "com.apple.disk_usage/TotalDiskCapacity" to 128_000_000_000L,
        "com.apple.mobile.battery/BatteryCurrentCapacity" to 87L,
    )

    override val maxPacketSize: Int = 512

    override fun read(): ByteArray = toHost.poll(50, TimeUnit.MILLISECONDS)
        ?: if (unplugged) throw IOException("The iPhone was unplugged") else ByteArray(0)

    override fun close() = unplug()

    /** The same phone, still trusting the same computers, on a new USB link. */
    fun replugged(): FakeIphone = FakeIphone(keys = keys).also { it.trusted = trusted }

    /** Pulls the cable. */
    fun unplug() {
        unplugged = true
    }

    override fun write(bytes: ByteArray) {
        if (unplugged) throw IOException("unplugged")
        transferSizes += bytes.size
        val packet = ByteBuffer.wrap(bytes)
        check(packet.getInt(4) == bytes.size) { "length field does not match the transfer" }
        when (packet.getInt(0)) {
            0 -> sendRaw(ByteBuffer.allocate(20).putInt(0).putInt(20).putInt(muxVersion).putInt(0).putInt(0).array())
            2 -> check(bytes.size == 17 && bytes[16] == 7.toByte()) { "bad setup packet" }
            6 -> {
                if (muxVersion >= 2) check(packet.getInt(8) == 0xFEEDFACE.toInt()) { "host marker missing" }
                handle(TcpSegment.decode(bytes.copyOfRange(if (muxVersion >= 2) 16 else 8, bytes.size)))
            }
        }
    }

    /** Device side of one connection. */
    private inner class Port(val host: Int, val local: Int) {
        var sequence = 1000
        var expected = 0
        val incoming = PipedOutputStream()
        val input: InputStream = PipedInputStream(incoming, 1024 * 1024)
        val output: OutputStream = object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                // Small segments, so one answer spans several packets.
                buffer.copyOfRange(offset, offset + length).asList().chunked(300).forEach {
                    reply(this@Port, MuxWire.ACK, it.toByteArray())
                }
            }
        }
    }

    /** Runs the device's side of the TCP-like connection. */
    private fun handle(segment: TcpSegment) {
        if (segment.flags and MuxWire.SYN != 0) {
            val port = Port(segment.sourcePort, segment.destinationPort)
            port.expected = segment.sequence + 1
            val service = SERVICE_PORTS.entries.firstOrNull { it.value == segment.destinationPort }?.key
            val refuse = service != null && refusedConnections > 0
            if (refuse) refusedConnections -= 1
            if (refuse || segment.destinationPort != LockdownClient.PORT && service == null) {
                return reply(port, MuxWire.RST)
            }
            ports[segment.sourcePort] = port
            reply(port, MuxWire.SYN or MuxWire.ACK)
            thread(isDaemon = true) { if (service == null) serveLockdown(port) else serveService(port) }
            return
        }
        val port = ports[segment.sourcePort] ?: return
        if (segment.flags and MuxWire.RST != 0) {
            port.incoming.close()
            ports.remove(segment.sourcePort)
            return
        }
        check(segment.sequence == port.expected) { "host sequence ${segment.sequence}, expected ${port.expected}" }
        check(segment.payload.size <= window) { "host overran the window" }
        if (segment.payload.isEmpty()) return
        port.expected += segment.payload.size
        port.incoming.write(segment.payload)
        port.incoming.flush()
        reply(port, MuxWire.ACK)
    }

    /** Sends one segment to the host. */
    @Synchronized
    private fun reply(port: Port, flags: Int, payload: ByteArray = ByteArray(0)) {
        val body = TcpSegment(port.local, port.host, port.sequence, port.expected, flags, window, payload).encode()
        port.sequence += payload.size + if (flags and MuxWire.SYN != 0) 1 else 0
        val header = if (muxVersion >= 2) 16 else 8
        val packet = ByteBuffer.allocate(header + body.size).putInt(6).putInt(header + body.size)
        if (muxVersion >= 2) packet.putInt(0xFACEFACE.toInt()).putShort(sendSequence++.toShort()).putShort(0)
        sendRaw(packet.put(body).array())
    }

    /** Puts [packet] on the wire in pieces that do not line up with packets. */
    private fun sendRaw(packet: ByteArray) = packet.asList().chunked(chunk).forEach { toHost += it.toByteArray() }

    /** lockdownd: length-prefixed property lists, then the same over TLS. */
    private fun serveLockdown(port: Port) {
        var input = port.input
        var output = port.output
        try {
            while (true) {
                val reader = DataInputStream(input)
                val request = PlistXml.decode(ByteArray(reader.readInt()).also(reader::readFully))
                val name = request["Request"] as String
                requests += name
                val secure = input !== port.input
                val answer = answer(name, request, secure)
                val bytes = PlistXml.encode(mapOf("Request" to name) + answer)
                output.write(ByteBuffer.allocate(4 + bytes.size).putInt(bytes.size).put(bytes).array())
                if (answer["EnableSessionSSL"] == true) {
                    val tunnel = serverTunnel(port)
                    tunnel.handshake()
                    input = tunnel.input
                    output = tunnel.output
                }
            }
        } catch (_: EOFException) {
            return
        } catch (_: IOException) {
            return
        }
    }

    /** A started service: TLS from the first byte, then its own kind of requests. */
    private fun serveService(port: Port) {
        try {
            val tunnel = serverTunnel(port).also { it.handshake() }
            while (true) {
                val reader = DataInputStream(tunnel.input)
                val request = PlistXml.decode(ByteArray(reader.readInt()).also(reader::readFully))
                serviceRequests += request["Request"] as String
                val bytes = PlistXml.encode(diagnose(request))
                tunnel.output.write(ByteBuffer.allocate(4 + bytes.size).putInt(bytes.size).put(bytes).array())
            }
        } catch (_: IOException) {
            return
        }
    }

    /** Registry answers. A missing entry is a success with nothing in it, as on iOS 27. */
    private fun diagnose(request: Map<String, Any>): Map<String, Any> {
        val entry = registry[request["EntryClass"] ?: request["EntryName"]] ?: return mapOf("Status" to "Success")
        return mapOf("Status" to "Success", "Diagnostics" to mapOf("IORegistry" to entry))
    }

    /** One lockdownd answer. */
    private fun answer(name: String, request: Map<String, Any>, secure: Boolean): Map<String, Any> = when (name) {
        "QueryType" -> mapOf("Type" to "com.apple.mobile.lockdown")
        "GetValue" -> {
            val key = "${request["Domain"] ?: ""}/${request["Key"]}"
            when {
                !secure && key !in OPEN_KEYS -> mapOf("Error" to "GetProhibited")
                key in values -> mapOf("Value" to values.getValue(key))
                // This domain ignores the key and gives everything.
                key == "com.apple.PurpleBuddy/SetupDone" -> mapOf("Value" to mapOf("SetupDone" to true, "Language" to "en"))
                key == "com.apple.fmip/IsAssociated" -> mapOf("Error" to "GetProhibited")
                else -> emptyMap()
            }
        }
        "Pair" -> {
            val error = pairAnswers.removeAt(0)
            if (error == null) trusted = request["PairRecord"] as Map<*, *>
            if (error == null) mapOf("EscrowBag" to ByteArray(32)) else mapOf("Error" to error)
        }
        "StartSession" ->
            if (trusted?.get("HostID") == request["HostID"]) {
                mapOf("SessionID" to "S", "EnableSessionSSL" to true)
            } else {
                mapOf("Error" to "InvalidHostID")
            }
        "StartService" -> when (val port = SERVICE_PORTS[request["Service"]].takeIf { request["Service"] !in refused }) {
            null -> mapOf("Error" to "InvalidService")
            else -> mapOf("Port" to port.toLong(), "EnableServiceSSL" to true)
        }
        else -> mapOf("Error" to "InvalidRequest")
    }

    /** TLS as the phone does it: shows the certificate it was given and insists on the host's. */
    private fun serverTunnel(port: Port): TlsTunnel {
        val record = checkNotNull(trusted)
        val device = certificate(record["DeviceCertificate"] as ByteArray)
        val host = certificate(record["HostCertificate"] as ByteArray)
        device.verify(host.publicKey)
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null)
            setKeyEntry("device", keys.private, CharArray(0), arrayOf(device))
        }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(store, CharArray(0)) }.keyManagers
        val onlyHost = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
                if (chain.first() != host) throw CertificateException("unknown host")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS").apply { init(managers, arrayOf(onlyHost), null) }
        val engine = context.createSSLEngine().apply {
            useClientMode = false
            needClientAuth = true
        }
        return TlsTunnel(engine, port.input, port.output)
    }

    /** The phone's key in the PKCS#1 PEM form lockdownd uses. */
    private fun publicKeyPem(): ByteArray {
        val der = SubjectPublicKeyInfo.getInstance(keys.public.encoded).parsePublicKey().encoded
        val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
        return "-----BEGIN RSA PUBLIC KEY-----\n$body\n-----END RSA PUBLIC KEY-----\n".toByteArray()
    }

    /** Parses PEM. */
    private fun certificate(pem: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(pem.inputStream()) as X509Certificate

    /** Keys a phone gives out before it is trusted. */
    private companion object {
        val SERVICE_PORTS = mapOf("com.apple.mobile.diagnostics_relay" to 50_001)
        val OPEN_KEYS = setOf("/UniqueDeviceID", "/DevicePublicKey", "/ProductVersion", "/ProductType")
    }
}
