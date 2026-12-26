package com.hyper.poster.caml

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * Self-contained parser for Apple Property Lists supporting both binary (`bplist00`) and XML formats.
 * Returns standard Kotlin types: Map<String, Any?>, List<Any?>, String, Long, Double, Boolean, ByteArray.
 */
object PlistParser {

    fun parse(bytes: ByteArray): Any? {
        if (bytes.size >= 8 &&
            bytes[0] == 'b'.code.toByte() &&
            bytes[1] == 'p'.code.toByte() &&
            bytes[2] == 'l'.code.toByte() &&
            bytes[3] == 'i'.code.toByte() &&
            bytes[4] == 's'.code.toByte() &&
            bytes[5] == 't'.code.toByte()
        ) {
            return parseBinary(bytes)
        }
        return parseXml(bytes)
    }

    @Suppress("UNCHECKED_CAST")
    fun parseDict(bytes: ByteArray): Map<String, Any?> =
        (parse(bytes) as? Map<String, Any?>) ?: emptyMap()

    // ------------------------------------------------------------------ XML plist

    private fun parseXml(bytes: ByteArray): Any? {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
        val root = doc.documentElement ?: return null
        val first = firstChildElement(root) ?: return null
        return parseXmlNode(first)
    }

    private fun parseXmlNode(el: Element): Any? = when (el.tagName) {
        "dict" -> {
            val map = LinkedHashMap<String, Any?>()
            var key: String? = null
            var child = el.firstChild
            while (child != null) {
                if (child.nodeType == Node.ELEMENT_NODE) {
                    val elem = child as Element
                    if (elem.tagName == "key") {
                        key = elem.textContent.trim()
                    } else if (key != null) {
                        map[key] = parseXmlNode(elem)
                        key = null
                    }
                }
                child = child.nextSibling
            }
            map
        }
        "array" -> {
            val list = ArrayList<Any?>()
            var child = el.firstChild
            while (child != null) {
                if (child.nodeType == Node.ELEMENT_NODE) {
                    list.add(parseXmlNode(child as Element))
                }
                child = child.nextSibling
            }
            list
        }
        "string", "date" -> el.textContent
        "integer" -> el.textContent.trim().toLongOrNull() ?: 0L
        "real" -> el.textContent.trim().toDoubleOrNull() ?: 0.0
        "true" -> true
        "false" -> false
        "data" -> el.textContent.trim().toByteArray(StandardCharsets.UTF_8)
        else -> el.textContent
    }

    private fun firstChildElement(parent: Node): Element? {
        var child = parent.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE) return child as Element
            child = child.nextSibling
        }
        return null
    }

    // ------------------------------------------------------------------ Binary plist (bplist00)

    private fun parseBinary(data: ByteArray): Any? {
        if (data.size < 40) return null
        val trailerStart = data.size - 32
        val offsetIntSize = data[trailerStart + 6].toInt() and 0xFF
        val objectRefSize = data[trailerStart + 7].toInt() and 0xFF
        val numObjects = readBigEndianLong(data, trailerStart + 8, 8).toInt()
        val topObject = readBigEndianLong(data, trailerStart + 16, 8).toInt()
        val offsetTableOffset = readBigEndianLong(data, trailerStart + 24, 8).toInt()

        if (numObjects <= 0 || offsetTableOffset < 8 || offsetTableOffset >= trailerStart) return null

        val offsets = IntArray(numObjects) { i ->
            readBigEndianLong(data, offsetTableOffset + i * offsetIntSize, offsetIntSize).toInt()
        }
        val cache = HashMap<Int, Any?>()

        fun readObj(ref: Int): Any? {
            if (ref < 0 || ref >= numObjects) return null
            if (cache.containsKey(ref)) return cache[ref]
            val pos = offsets[ref]
            if (pos < 0 || pos >= data.size) return null
            val marker = data[pos].toInt() and 0xFF
            val type = (marker ushr 4) and 0x0F
            val info = marker and 0x0F

            val value: Any? = when (type) {
                0x0 -> when (info) {
                    0x0 -> null
                    0x8 -> false
                    0x9 -> true
                    else -> null
                }
                0x1 -> { // int
                    val byteCount = 1 shl info
                    readBigEndianLong(data, pos + 1, byteCount)
                }
                0x2 -> { // real
                    val byteCount = 1 shl info
                    val bb = ByteBuffer.wrap(data, pos + 1, byteCount).order(ByteOrder.BIG_ENDIAN)
                    if (byteCount == 4) bb.float.toDouble() else bb.double
                }
                0x3 -> { // date (8-byte double)
                    ByteBuffer.wrap(data, pos + 1, 8).order(ByteOrder.BIG_ENDIAN).double
                }
                0x4 -> { // data
                    val (len, start) = readLengthAndStart(data, pos, info)
                    data.copyOfRange(start, (start + len).coerceAtMost(data.size))
                }
                0x5 -> { // ASCII string
                    val (len, start) = readLengthAndStart(data, pos, info)
                    String(data, start, len.coerceAtMost(data.size - start), StandardCharsets.US_ASCII)
                }
                0x6 -> { // UTF-16BE string
                    val (charCount, start) = readLengthAndStart(data, pos, info)
                    val byteLen = (charCount * 2).coerceAtMost(data.size - start)
                    String(data, start, byteLen, StandardCharsets.UTF_16BE)
                }
                0x8 -> { // UID
                    val byteCount = info + 1
                    readBigEndianLong(data, pos + 1, byteCount)
                }
                0xA, 0xC -> { // array / set
                    val (count, start) = readLengthAndStart(data, pos, info)
                    val list = ArrayList<Any?>(count)
                    cache[ref] = list
                    for (i in 0 until count) {
                        val childRef = readBigEndianLong(data, start + i * objectRefSize, objectRefSize).toInt()
                        list.add(readObj(childRef))
                    }
                    list
                }
                0xD -> { // dict
                    val (count, start) = readLengthAndStart(data, pos, info)
                    val map = LinkedHashMap<String, Any?>(count)
                    cache[ref] = map
                    val valBase = start + count * objectRefSize
                    for (i in 0 until count) {
                        val keyRef = readBigEndianLong(data, start + i * objectRefSize, objectRefSize).toInt()
                        val valRef = readBigEndianLong(data, valBase + i * objectRefSize, objectRefSize).toInt()
                        val k = readObj(keyRef)?.toString() ?: continue
                        map[k] = readObj(valRef)
                    }
                    map
                }
                else -> null
            }
            cache[ref] = value
            return value
        }

        return readObj(topObject)
    }

    private fun readLengthAndStart(data: ByteArray, markerPos: Int, info: Int): Pair<Int, Int> {
        if (info != 0x0F) return info to (markerPos + 1)
        val intMarker = data[markerPos + 1].toInt() and 0xFF
        val byteCount = 1 shl (intMarker and 0x0F)
        val len = readBigEndianLong(data, markerPos + 2, byteCount).toInt()
        return len to (markerPos + 2 + byteCount)
    }

    private fun readBigEndianLong(data: ByteArray, offset: Int, length: Int): Long {
        var result = 0L
        for (i in 0 until length) {
            if (offset + i >= data.size) break
            result = (result shl 8) or (data[offset + i].toLong() and 0xFFL)
        }
        return result
    }
}
