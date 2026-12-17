package iphoneusb

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A session with an iPhone that trusts this device. It ends with the block given to [Iphone.trusted]. */
public class TrustedSession internal constructor(
    private val mux: UsbMux,
    private val record: PairRecord,
    private val lockdown: LockdownClient,
) : AutoCloseable {
    /**
     * Reads [key] in [domain], or everything in the domain when [key] is null. Null when there is no such value.
     *
     * Values are [Map], [List], [String], [Long], [Double], [Boolean] or [ByteArray].
     */
    public fun value(key: String?, domain: String? = null): Any? = lockdown.value(key, domain)

    /**
     * Starts the service [name], for example `com.apple.mobile.diagnostics_relay`, and runs [block] on it.
     *
     * An iPhone sometimes refuses the port it has just given, so that is tried once more. [block] never runs twice.
     */
    public fun <T> service(name: String, block: (ServiceConnection) -> T): T {
        val (channel, secure) = try {
            connect(name)
        } catch (_: PortRefusedException) {
            Thread.sleep(RETRY_DELAY_MS)
            connect(name)
        }
        return channel.use {
            it.readTimeoutMs = SERVICE_TIMEOUT_MS
            val plists = if (secure) LockdownClient.secured(record, it) else PlistChannel(it.input, it.output)
            block(ServiceConnection(plists))
        }
    }

    /**
     * Properties of the first hardware registry entry of class [entryClass], such as `AppleSmartBattery`.
     * Empty when this model has none.
     */
    public fun registryEntry(entryClass: String): Map<String, Any> = service(DIAGNOSTICS) {
        val answer = it.exchange(mapOf("Request" to "IORegistry", "EntryClass" to entryClass))
        if (answer["Status"] != "Success") throw IOException("The iPhone refused a registry read: ${answer["Status"]}")
        answer.dictionary("Diagnostics").dictionary("IORegistry")
    }

    override fun close(): Unit = lockdown.close()

    /** Starts [name] and connects to it. True when it talks TLS. */
    private fun connect(name: String): Pair<UsbMux.MuxChannel, Boolean> {
        val started = lockdown.startService(name)
        return mux.connect(started.port) to started.secure
    }

    private companion object {
        const val DIAGNOSTICS = "com.apple.mobile.diagnostics_relay"
        const val SERVICE_TIMEOUT_MS = 20_000L
        const val RETRY_DELAY_MS = 500L
    }
}

/** A running iPhone service. */
public class ServiceConnection internal constructor(private val plists: PlistChannel) {
    /** Decrypted bytes from the service, for one that does not talk in property lists. */
    public val input: InputStream get() = plists.input

    /** Bytes to the service. */
    public val output: OutputStream get() = plists.output

    /** Sends [message] as a property list and returns the answer, as most services expect. */
    public fun exchange(message: Map<String, Any>): Map<String, Any> = plists.exchange(message)
}

/** The dictionary under [key], or an empty one. */
private fun Map<String, Any>.dictionary(key: String): Map<String, Any> {
    @Suppress("UNCHECKED_CAST")
    return this[key] as? Map<String, Any> ?: emptyMap()
}
