package iphoneusb

import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import java.io.IOException
import java.io.StringReader
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Apple's XML property lists, as far as lockdownd uses them.
 *
 * Values map to [Map], [List], [String], [Long], [Double], [Boolean] and [ByteArray]; dates are kept as text.
 */
internal object PlistXml {
    /** Encodes [root] as a complete document. */
    fun encode(root: Map<String, Any>): ByteArray = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" ")
        append("\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n<plist version=\"1.0\">")
        appendValue(root)
        append("</plist>\n")
    }.toByteArray(Charsets.UTF_8)

    /** Decodes a document whose root is a dictionary. */
    fun decode(bytes: ByteArray): Map<String, Any> {
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        // The DOCTYPE points at apple.com; resolve it (and any other external entity) to nothing.
        builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        builder.setErrorHandler(null)
        val document = try {
            builder.parse(bytes.inputStream())
        } catch (error: SAXException) {
            throw IOException("The iPhone sent something that is not an XML property list", error)
        }
        val root = document.documentElement.children().firstOrNull()?.let(::value)
        @Suppress("UNCHECKED_CAST")
        return root as? Map<String, Any> ?: throw IOException("The property list is not a dictionary")
    }

    /** Appends one value element. */
    private fun StringBuilder.appendValue(value: Any) {
        when (value) {
            is Map<*, *> -> {
                append("<dict>")
                value.forEach { (key, item) ->
                    append("<key>").append(escape(key.toString())).append("</key>")
                    appendValue(requireNotNull(item))
                }
                append("</dict>")
            }
            is List<*> -> {
                append("<array>")
                value.forEach { appendValue(requireNotNull(it)) }
                append("</array>")
            }
            is String -> append("<string>").append(escape(value)).append("</string>")
            is Boolean -> append(if (value) "<true/>" else "<false/>")
            is Int, is Long -> append("<integer>").append(value).append("</integer>")
            is Double -> append("<real>").append(value).append("</real>")
            is ByteArray -> append("<data>").append(Base64.getEncoder().encodeToString(value)).append("</data>")
            else -> error("Cannot put a ${value.javaClass.simpleName} in a property list")
        }
    }

    /** Text safe inside an element. */
    private fun escape(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** The value of [element]. */
    private fun value(element: Element): Any = when (element.tagName) {
        "dict" -> element.children().chunked(2).filter { it.size == 2 }
            .associate { (key, item) -> key.textContent to value(item) }
        "array" -> element.children().map(::value)
        "true" -> true
        "false" -> false
        "integer" -> element.textContent.trim().let { it.toLongOrNull() ?: it }
        "real" -> element.textContent.trim().let { it.toDoubleOrNull() ?: it }
        "data" -> Base64.getMimeDecoder().decode(element.textContent.trim())
        else -> element.textContent
    }

    /** Child elements only, without the whitespace between them. */
    private fun Element.children(): List<Element> =
        (0 until childNodes.length).map(childNodes::item).filterIsInstance<Element>()
}
