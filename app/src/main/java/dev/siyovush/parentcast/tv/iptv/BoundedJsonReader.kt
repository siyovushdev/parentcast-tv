package dev.siyovush.parentcast.tv.iptv

import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader

internal class BoundedJsonReader(
    input: InputStream,
    private val limit: Int,
) : Reader() {
    private val delegate = InputStreamReader(input, Charsets.UTF_8)
    private var inString = false
    private var escaped = false
    private var unicodeDigits = 0
    private var stringLength = 0
    private var primitiveLength = 0

    override fun read(buffer: CharArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val count = delegate.read(buffer, offset, length)
        if (count <= 0) return count
        for (index in offset until offset + count) {
            accept(buffer[index])
        }
        return count
    }

    override fun close() = delegate.close()

    private fun accept(char: Char) {
        if (inString) {
            when {
                unicodeDigits > 0 -> {
                    unicodeDigits--
                    if (unicodeDigits == 0) addStringChar()
                }
                escaped -> {
                    escaped = false
                    if (char == 'u') unicodeDigits = 4 else addStringChar()
                }
                char == '\\' -> escaped = true
                char == '"' -> {
                    inString = false
                    stringLength = 0
                }
                else -> addStringChar()
            }
            return
        }
        when {
            char == '"' -> {
                inString = true
                escaped = false
                unicodeDigits = 0
                stringLength = 0
                primitiveLength = 0
            }
            char.isWhitespace() || char in ",{}[]:" -> primitiveLength = 0
            else -> {
                primitiveLength++
                if (primitiveLength > limit) throw IptvImportException("FIELD_TOO_LONG", "number")
            }
        }
    }

    private fun addStringChar() {
        stringLength++
        if (stringLength > limit) throw IptvImportException("FIELD_TOO_LONG", "string")
    }
}
