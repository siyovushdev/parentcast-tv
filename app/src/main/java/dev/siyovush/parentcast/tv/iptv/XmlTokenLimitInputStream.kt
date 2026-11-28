package dev.siyovush.parentcast.tv.iptv

import java.io.FilterInputStream
import java.io.InputStream

internal class XmlTokenLimitInputStream(
    input: InputStream,
    private val tokenLimit: Int = 8192,
    private val nameLimit: Int = 256,
) : FilterInputStream(input) {
    private enum class State { TEXT, TAG, SINGLE_QUOTE, DOUBLE_QUOTE, COMMENT, CDATA, PROCESSING_INSTRUCTION }

    private var state = State.TEXT
    private var tokenLength = 0
    private var aggregateTextLength = 0
    private val history = StringBuilder()

    override fun read(): Int {
        val value = super.read()
        if (value >= 0) inspect(value.toChar())
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = super.read(buffer, offset, length)
        if (read > 0) {
            for (index in offset until offset + read) inspect(buffer[index].toInt().toChar())
        }
        return read
    }

    private fun inspect(char: Char) {
        history.append(char)
        if (history.length > 16) history.deleteAt(0)
        if (state == State.TAG && history.endsWith("<!--")) {
            state = State.COMMENT
            tokenLength = 0
            return
        }
        if (state == State.TAG && history.endsWith("<![CDATA[")) {
            state = State.CDATA
            tokenLength = 0
            return
        }
        if (state == State.TAG && history.endsWith("<?")) {
            state = State.PROCESSING_INSTRUCTION
            tokenLength = 0
            return
        }
        if (state == State.COMMENT) {
            countToken()
            if (history.endsWith("-->")) {
                state = State.TEXT
                tokenLength = 0
            }
            return
        }
        if (state == State.CDATA) {
            countText()
            if (history.endsWith("]]>")) {
                state = State.TEXT
                tokenLength = 0
            }
            return
        }
        if (state == State.PROCESSING_INSTRUCTION) {
            countToken()
            if (history.endsWith("?>")) {
                state = State.TEXT
                tokenLength = 0
            }
            return
        }
        when (state) {
            State.TEXT -> if (char == '<') {
                state = State.TAG
                tokenLength = 0
            } else {
                countText()
            }
            State.TAG -> when {
                char == '>' -> {
                    state = State.TEXT
                    tokenLength = 0
                    aggregateTextLength = 0
                }
                char == '\'' -> {
                    state = State.SINGLE_QUOTE
                    tokenLength = 0
                }
                char == '"' -> {
                    state = State.DOUBLE_QUOTE
                    tokenLength = 0
                }
                char.isWhitespace() || char == '=' || char == '/' -> tokenLength = 0
                else -> countName()
            }
            State.SINGLE_QUOTE -> if (char == '\'') {
                state = State.TAG
                tokenLength = 0
            } else {
                countToken()
            }
            State.DOUBLE_QUOTE -> if (char == '"') {
                state = State.TAG
                tokenLength = 0
            } else {
                countToken()
            }
            State.COMMENT, State.CDATA, State.PROCESSING_INSTRUCTION -> Unit
        }
    }

    private fun countText() {
        countToken()
        if (aggregateTextLength >= tokenLimit) throw IptvEpgException("TOKEN_TOO_LONG")
        aggregateTextLength++
    }

    private fun countToken() {
        if (tokenLength >= tokenLimit) throw IptvEpgException("TOKEN_TOO_LONG")
        tokenLength++
    }

    private fun countName() {
        if (tokenLength >= nameLimit) throw IptvEpgException("NAME_TOO_LONG")
        tokenLength++
    }
}
