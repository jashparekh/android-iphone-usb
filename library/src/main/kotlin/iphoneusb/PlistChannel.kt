package iphoneusb

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/** Request and reply in length-prefixed property lists, the way lockdownd and most services it starts talk. */
internal class PlistChannel(val input: InputStream, val output: OutputStream) {
    /** Sends [message] and returns the answer. */
    fun exchange(message: Map<String, Any>): Map<String, Any> = PlistXml.decode(exchangeRaw(message))

    /** Sends [message] and returns the answer undecoded. */
    fun exchangeRaw(message: Map<String, Any>): ByteArray {
        val bytes = PlistXml.encode(message)
        output.write(ByteBuffer.allocate(4 + bytes.size).putInt(bytes.size).put(bytes).array())
        val reader = DataInputStream(input)
        return try {
            val length = reader.readInt()
            if (length !in 1..MAX_MESSAGE) throw IOException("Unreadable answer from the iPhone (length $length)")
            ByteArray(length).also(reader::readFully)
        } catch (error: EOFException) {
            throw IOException("The iPhone closed the connection instead of answering", error)
        }
    }

    /** How much a service may say at once. */
    private companion object {
        const val MAX_MESSAGE = 64 * 1024 * 1024
    }
}
