package iphoneusb

import java.io.IOException

/** lockdownd answered a request with an error, for example `GetProhibited` or `PasswordProtected`. */
public class LockdownException(public val code: String) : IOException("The iPhone answered $code")

/** Where a started service listens, and whether it talks TLS. */
internal class ServicePort(val port: Int, val secure: Boolean)

/**
 * Talks to lockdownd, the iPhone service that gives out device facts, handles Trust and starts other services.
 *
 * It can only send the requests in [Request]. None of them changes or erases anything on the phone, except that
 * `Pair` adds this device to the computers it trusts.
 */
internal class LockdownClient(private val channel: UsbMux.MuxChannel) : AutoCloseable {
    private var plists = PlistChannel(channel.input, channel.output)

    /** Every request this client is able to send. */
    private enum class Request { QueryType, GetValue, Pair, StartSession, StartService }

    /** Checks that lockdownd is the one answering. */
    fun queryType(): String = exchange(Request.QueryType)["Type"] as? String ?: ""

    /** Reads [key] in [domain] (the general domain when null). Null when the phone has no value for it. */
    fun value(key: String?, domain: String? = null): Any? = exchange(
        Request.GetValue,
        buildMap {
            key?.let { put("Key", it) }
            domain?.let { put("Domain", it) }
        },
    )["Value"]

    /** Asks to be trusted with [record]. Throws `PairingDialogResponsePending` while nobody has tapped yet. */
    fun pair(record: PairRecord) {
        exchange(
            Request.Pair,
            mapOf(
                "PairRecord" to record.forPairRequest(),
                "ProtocolVersion" to "2",
                "PairingOptions" to mapOf("ExtendedPairingErrors" to true),
            ),
        )
    }

    /** Starts a trusted session; everything after this is encrypted. */
    fun startSession(record: PairRecord) {
        val answer = exchange(
            Request.StartSession,
            mapOf("HostID" to record.hostId, "SystemBUID" to record.systemBuid),
        )
        if (answer["EnableSessionSSL"] != true) throw IOException("The iPhone did not offer a secure session")
        plists = secured(record, channel)
    }

    /** Starts [service]. Needs a trusted session. */
    fun startService(service: String): ServicePort {
        val answer = exchange(Request.StartService, mapOf("Service" to service))
        val port = answer["Port"] as? Long ?: throw IOException("The iPhone gave no port for $service")
        return ServicePort(port.toInt(), answer["EnableServiceSSL"] == true)
    }

    override fun close() = channel.close()

    /** Sends [request] and returns the phone's answer, or throws [LockdownException]. */
    private fun exchange(request: Request, body: Map<String, Any> = emptyMap()): Map<String, Any> {
        val answer = plists.exchange(mapOf("Label" to "android-iphone-usb", "Request" to request.name) + body)
        (answer["Error"] as? String)?.let { throw LockdownException(it) }
        return answer
    }

    /** Where lockdownd listens. */
    companion object {
        const val PORT = 62078

        /** A plist channel over TLS with the phone [record] belongs to. */
        fun secured(record: PairRecord, channel: UsbMux.MuxChannel): PlistChannel {
            val tunnel = TlsTunnel.forPhone(record, channel.input, channel.output)
            tunnel.handshake()
            return PlistChannel(tunnel.input, tunnel.output)
        }
    }
}
