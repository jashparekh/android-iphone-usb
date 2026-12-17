package iphoneusb

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * TLS over a usbmux connection. There is no socket to wrap, so the engine is driven by hand.
 *
 * Not safe for use from two threads at once; lockdownd is strictly request and reply, so it does not need to be.
 */
internal class TlsTunnel(private val engine: SSLEngine, private val rawIn: InputStream, private val rawOut: OutputStream) {
    private val netOut = ByteBuffer.allocate(engine.session.packetBufferSize)

    // Both kept ready for reading: position at the next unread byte, limit at the last one.
    private val netIn = ByteBuffer.allocate(engine.session.packetBufferSize * 2).apply { flip() }
    private var plain = ByteBuffer.allocate(engine.session.applicationBufferSize).apply { flip() }

    /** Decrypted bytes from the phone. */
    val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            while (!plain.hasRemaining()) {
                if (!unwrap()) return -1
                if (engine.handshakeStatus != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) handshake()
            }
            return minOf(length, plain.remaining()).also { plain.get(buffer, offset, it) }
        }
    }

    /** Bytes to encrypt and send. */
    val output: OutputStream = object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            val source = ByteBuffer.wrap(buffer, offset, length)
            while (source.hasRemaining()) wrap(source)
        }
    }

    /** Runs the handshake to its end. */
    fun handshake() {
        if (engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) engine.beginHandshake()
        while (true) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> wrap(ByteBuffer.allocate(0))
                SSLEngineResult.HandshakeStatus.NEED_TASK -> engine.delegatedTask?.run()
                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                SSLEngineResult.HandshakeStatus.FINISHED,
                -> return
                else -> if (!unwrap()) throw EOFException("The iPhone ended the secure session during its setup")
            }
        }
    }

    /** Encrypts one record from [source] and sends it. */
    private fun wrap(source: ByteBuffer) {
        netOut.clear()
        val result = engine.wrap(source, netOut)
        if (netOut.position() > 0) rawOut.write(netOut.array(), 0, netOut.position())
        if (result.status == SSLEngineResult.Status.CLOSED && source.hasRemaining()) {
            throw IOException("The secure session is closed")
        }
    }

    /** Decrypts one record into [plain], reading more from the phone if needed. False when the session has ended. */
    private fun unwrap(): Boolean {
        while (true) {
            plain.compact()
            val result = engine.unwrap(netIn, plain)
            plain.flip()
            when (result.status) {
                SSLEngineResult.Status.OK -> return true
                SSLEngineResult.Status.CLOSED -> return false
                SSLEngineResult.Status.BUFFER_UNDERFLOW -> if (!fill()) return false
                SSLEngineResult.Status.BUFFER_OVERFLOW -> grow()
                null -> throw IOException("The TLS engine gave no status")
            }
        }
    }

    /** Reads more encrypted bytes. False at the end of the stream. */
    private fun fill(): Boolean {
        netIn.compact()
        val count = rawIn.read(netIn.array(), netIn.position(), netIn.remaining())
        if (count > 0) netIn.position(netIn.position() + count)
        netIn.flip()
        return count > 0
    }

    /** Makes room for a larger record. */
    private fun grow() {
        val larger = ByteBuffer.allocate(plain.capacity() + engine.session.applicationBufferSize)
        plain = larger.put(plain).apply { flip() }
    }

    /** Building a client for a paired phone. */
    companion object {
        /** A tunnel that shows [record]'s certificate and accepts only the phone [record] was made for. */
        fun forPhone(record: PairRecord, rawIn: InputStream, rawOut: OutputStream): TlsTunnel {
            val context = SSLContext.getInstance("TLS")
            context.init(arrayOf(FixedIdentity(record)), arrayOf(OnlyThisPhone(record.deviceCertificate)), null)
            val engine = context.createSSLEngine().apply {
                useClientMode = true
                enabledProtocols = arrayOf("TLSv1.2")
            }
            return TlsTunnel(engine, rawIn, rawOut)
        }
    }
}

/** Accepts exactly one server key: the one the phone gave when it was paired. Names and authorities do not apply. */
private class OnlyThisPhone(private val phone: X509Certificate) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (chain?.firstOrNull()?.publicKey?.encoded?.contentEquals(phone.publicKey.encoded) != true) {
            throw CertificateException("This is not the iPhone that was paired")
        }
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?): Unit =
        throw CertificateException("Not a server")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/**
 * Always offers the pairing certificate. The stock key manager offers nothing when the server's list of authorities
 * does not match, and the phone then refuses the session.
 */
private class FixedIdentity(private val record: PairRecord) : X509ExtendedKeyManager() {
    override fun chooseClientAlias(
        keyType: Array<out String>?,
        issuers: Array<out Principal>?,
        socket: Socket?,
    ): String = ALIAS

    override fun chooseEngineClientAlias(
        keyType: Array<out String>?,
        issuers: Array<out Principal>?,
        engine: SSLEngine?,
    ): String = ALIAS

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = arrayOf(ALIAS)

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null

    override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(record.hostCertificate)

    override fun getPrivateKey(alias: String?): PrivateKey = record.privateKey

    /** The only alias. */
    private companion object {
        const val ALIAS = "host"
    }
}
