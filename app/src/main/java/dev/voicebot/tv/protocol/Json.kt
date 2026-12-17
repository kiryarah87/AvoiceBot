package dev.voicebot.tv.protocol

/**
 * Small JSON codec for the voiceBot protocol.
 * Platform org.json is a stub in JVM unit tests, so the wire format lives here.
 */
internal object Json {
    fun parse(text: String): Any? {
        val parser = Parser(text.trim().removePrefix("\uFEFF"))
        val value = parser.parseValue()
        if (!parser.end()) {
            throw ProtocolException("Лишние данные в JSON")
        }
        return value
    }

    fun encode(value: Any?): String = buildString { write(this, value) }

    private fun write(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> writeString(out, value)
            is Boolean -> out.append(if (value) "true" else "false")
            is Int -> out.append(value)
            is Long -> out.append(value)
            is Double -> out.append(value.toString())
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((key, item) in value) {
                    if (key !is String) throw ProtocolException("Ключ JSON не строка")
                    if (!first) out.append(',')
                    first = false
                    writeString(out, key)
                    out.append(':')
                    write(out, item)
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                value.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    write(out, item)
                }
                out.append(']')
            }
            else -> throw ProtocolException("Нечего кодировать: ${value.javaClass.simpleName}")
        }
    }

    private fun writeString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        out.append("\\u")
                        out.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        out.append('"')
    }

    private class Parser(private val text: String) {
        private var index = 0

        fun end(): Boolean {
            skip()
            return index >= text.length
        }

        fun parseValue(): Any? {
            skip()
            if (index >= text.length) throw ProtocolException("Пустой JSON")
            return when (val ch = text[index]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> keyword("true", true)
                'f' -> keyword("false", false)
                'n' -> keyword("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw ProtocolException("Неожиданный символ в JSON")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            val map = linkedMapOf<String, Any?>()
            skip()
            if (peek('}')) {
                index++
                return map
            }
            while (true) {
                skip()
                if (index >= text.length || text[index] != '"') {
                    throw ProtocolException("Ожидался ключ JSON")
                }
                val key = parseString()
                skip()
                expect(':')
                map[key] = parseValue()
                skip()
                when {
                    peek(',') -> index++
                    peek('}') -> {
                        index++
                        break
                    }
                    else -> throw ProtocolException("Ожидалась запятая или конец объекта")
                }
            }
            return map
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val list = mutableListOf<Any?>()
            skip()
            if (peek(']')) {
                index++
                return list
            }
            while (true) {
                list += parseValue()
                skip()
                when {
                    peek(',') -> index++
                    peek(']') -> {
                        index++
                        break
                    }
                    else -> throw ProtocolException("Ожидалась запятая или конец массива")
                }
            }
            return list
        }

        private fun parseString(): String {
            expect('"')
            val out = StringBuilder()
            while (index < text.length) {
                val ch = text[index++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (index >= text.length) throw ProtocolException("Обрезанный JSON")
                        when (val escaped = text[index++]) {
                            '"', '\\', '/' -> out.append(escaped)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (index + 4 > text.length) throw ProtocolException("Обрезанный \\u")
                                val hex = text.substring(index, index + 4)
                                val code = hex.toIntOrNull(16) ?: throw ProtocolException("Плохой \\u")
                                out.append(code.toChar())
                                index += 4
                            }
                            else -> throw ProtocolException("Неизвестная escape-последовательность")
                        }
                    }
                    else -> {
                        if (ch.code < 0x20) throw ProtocolException("Управляющий символ в строке")
                        out.append(ch)
                    }
                }
            }
            throw ProtocolException("Незакрытая строка")
        }

        private fun parseNumber(): Any {
            val start = index
            if (text[index] == '-') {
                index++
                if (index >= text.length || !text[index].isDigit()) {
                    throw ProtocolException("Некорректное число")
                }
            }
            if (text[index] == '0') {
                index++
                if (index < text.length && text[index].isDigit()) {
                    throw ProtocolException("Некорректное число")
                }
            } else {
                while (index < text.length && text[index].isDigit()) index++
            }
            var fraction = false
            if (index < text.length && text[index] == '.') {
                fraction = true
                index++
                if (index >= text.length || !text[index].isDigit()) {
                    throw ProtocolException("Некорректное число")
                }
                while (index < text.length && text[index].isDigit()) index++
            }
            if (index < text.length && text[index] in "eE") {
                fraction = true
                index++
                if (index < text.length && text[index] in "+-") index++
                if (index >= text.length || !text[index].isDigit()) {
                    throw ProtocolException("Некорректное число")
                }
                while (index < text.length && text[index].isDigit()) index++
            }
            val slice = text.substring(start, index)
            if (!fraction) {
                return slice.toLongOrNull() ?: throw ProtocolException("Число вне диапазона")
            }
            return slice.toDoubleOrNull() ?: throw ProtocolException("Некорректное число")
        }

        private fun keyword(word: String, value: Any?): Any? {
            if (!text.startsWith(word, index)) throw ProtocolException("Ожидалось $word")
            val after = index + word.length
            if (after < text.length && text[after].isLetterOrDigit()) {
                throw ProtocolException("Ожидалось $word")
            }
            index = after
            return value
        }

        fun skip() {
            while (index < text.length && text[index].isWhitespace()) index++
        }

        private fun peek(ch: Char): Boolean = index < text.length && text[index] == ch

        private fun expect(ch: Char) {
            if (!peek(ch)) throw ProtocolException("Ожидался символ в JSON")
            index++
        }
    }
}
