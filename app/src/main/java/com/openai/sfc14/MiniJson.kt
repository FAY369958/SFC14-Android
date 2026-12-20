package com.openai.sfc14

/**
 * Minimal deterministic JSON parser/writer (v0.9).
 *
 * The app cannot rely on org.json in JVM unit tests, so this small
 * implementation is used by the network feed, offline cache and backup
 * modules. It is deliberately strict:
 *  - duplicate object keys are rejected
 *  - trailing commas are rejected
 *  - only JSON literals are accepted
 *
 * It supports objects, arrays, strings (with escapes), numbers
 * (including exponents), booleans and null.
 */
sealed class JsonValue {
    data class Obj(val fields: Map<String, JsonValue>) : JsonValue()
    data class Arr(val items: List<JsonValue>) : JsonValue()
    data class Str(val value: String) : JsonValue()
    data class Num(val value: Double) : JsonValue()
    data class Bool(val value: Boolean) : JsonValue()
    data object Null : JsonValue()
}

fun JsonValue?.asObject(): Map<String, JsonValue>? = (this as? JsonValue.Obj)?.fields
fun JsonValue?.asArray(): List<JsonValue>? = (this as? JsonValue.Arr)?.items
fun JsonValue?.asString(): String? = (this as? JsonValue.Str)?.value
fun JsonValue?.asDouble(): Double? = (this as? JsonValue.Num)?.value
fun JsonValue?.asBoolean(): Boolean? = (this as? JsonValue.Bool)?.value

fun Map<String, JsonValue>.stringOrNull(key: String): String? = this[key].asString()
fun Map<String, JsonValue>.doubleOrNull(key: String): Double? = this[key].asDouble()
fun Map<String, JsonValue>.intOrNull(key: String): Int? {
    val d = this[key].asDouble() ?: return null
    return if (d.isFinite() && d == Math.floor(d)) d.toInt() else null
}

object MiniJson {

    fun parse(text: String): JsonValue = Parser(text).parseDocument()

    fun stringify(value: JsonValue): String = buildString { write(value) }

    fun obj(vararg pairs: Pair<String, JsonValue>): JsonValue.Obj =
        JsonValue.Obj(linkedMapOf(*pairs))

    fun arr(items: List<JsonValue>): JsonValue.Arr = JsonValue.Arr(items)

    fun str(value: String): JsonValue.Str = JsonValue.Str(value)

    fun num(value: Double): JsonValue.Num = JsonValue.Num(value)

    fun num(value: Int): JsonValue.Num = JsonValue.Num(value.toDouble())

    fun bool(value: Boolean): JsonValue.Bool = JsonValue.Bool(value)

    fun nullable(value: JsonValue?): JsonValue = value ?: JsonValue.Null

    private fun StringBuilder.write(value: JsonValue) {
        when (value) {
            is JsonValue.Obj -> {
                append('{')
                value.fields.entries.forEachIndexed { index, (key, v) ->
                    if (index > 0) append(',')
                    appendQuoted(key)
                    append(':')
                    write(v)
                }
                append('}')
            }
            is JsonValue.Arr -> {
                append('[')
                value.items.forEachIndexed { index, v ->
                    if (index > 0) append(',')
                    write(v)
                }
                append(']')
            }
            is JsonValue.Str -> appendQuoted(value.value)
            is JsonValue.Num -> {
                val d = value.value
                require(d.isFinite()) { "JSON不支持NaN/Infinity" }
                append(d.toString())
            }
            is JsonValue.Bool -> append(if (value.value) "true" else "false")
            JsonValue.Null -> append("null")
        }
    }

    private fun StringBuilder.appendQuoted(text: String) {
        append('"')
        text.forEach { ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (ch < ' ') {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun parseDocument(): JsonValue {
            skipWhitespace()
            val value = parseValue()
            skipWhitespace()
            require(pos == text.length) { "JSON结尾存在多余内容（位置$pos）" }
            return value
        }

        private fun parseValue(): JsonValue {
            skipWhitespace()
            require(pos < text.length) { "JSON意外结束" }
            return when (val c = text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> JsonValue.Str(parseString())
                't', 'f' -> parseBoolean()
                'n' -> parseNull()
                else -> {
                    if (c == '-' || c in '0'..'9') parseNumber()
                    else throw IllegalArgumentException("无法识别的JSON字符'$c'（位置$pos）")
                }
            }
        }

        private fun parseObject(): JsonValue.Obj {
            expect('{')
            val fields = linkedMapOf<String, JsonValue>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return JsonValue.Obj(fields)
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue()
                require(fields.put(key, value) == null) { "重复的JSON字段：$key" }
                skipWhitespace()
                when (val c = peek()) {
                    ',' -> { pos++ }
                    '}' -> { pos++; return JsonValue.Obj(fields) }
                    else -> throw IllegalArgumentException("对象中期望','或'}'（位置$pos）")
                }
            }
        }

        private fun parseArray(): JsonValue.Arr {
            expect('[')
            val items = mutableListOf<JsonValue>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return JsonValue.Arr(items)
            }
            while (true) {
                items.add(parseValue())
                skipWhitespace()
                when (val c = peek()) {
                    ',' -> { pos++ }
                    ']' -> { pos++; return JsonValue.Arr(items) }
                    else -> throw IllegalArgumentException("数组中期望','或']'（位置$pos）")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                require(pos < text.length) { "字符串未闭合" }
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(pos < text.length) { "转义序列未完成" }
                        when (val esc = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(pos + 4 <= text.length) { "\\u转义长度不足" }
                                val hex = text.substring(pos, pos + 4)
                                require(hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                                    "\\u转义不是十六进制：$hex"
                                }
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("非法转义\\$esc（位置$pos）")
                        }
                    }
                    else -> {
                        require(c >= ' ') { "字符串包含控制字符（位置${pos - 1}）" }
                        sb.append(c)
                    }
                }
            }
        }

        private fun parseNumber(): JsonValue.Num {
            val start = pos
            if (peek() == '-') pos++
            requirePeekDigit()
            if (peek() == '0') {
                pos++
            } else {
                while (peek()?.let { it in '0'..'9' } == true) pos++
            }
            if (peek() == '.') {
                pos++
                requirePeekDigit()
                while (peek()?.let { it in '0'..'9' } == true) pos++
            }
            if (peek() == 'e' || peek() == 'E') {
                pos++
                if (peek() == '+' || peek() == '-') pos++
                requirePeekDigit()
                while (peek()?.let { it in '0'..'9' } == true) pos++
            }
            val literal = text.substring(start, pos)
            val value = literal.toDoubleOrNull()
                ?: throw IllegalArgumentException("非法数字：$literal")
            require(value.isFinite()) { "JSON数字溢出：$literal" }
            return JsonValue.Num(value)
        }

        private fun parseBoolean(): JsonValue.Bool {
            return when {
                text.startsWith("true", pos) -> { pos += 4; JsonValue.Bool(true) }
                text.startsWith("false", pos) -> { pos += 5; JsonValue.Bool(false) }
                else -> throw IllegalArgumentException("非法JSON字面量（位置$pos）")
            }
        }

        private fun parseNull(): JsonValue.Null {
            require(text.startsWith("null", pos)) { "非法JSON字面量（位置$pos）" }
            pos += 4
            return JsonValue.Null
        }

        private fun expect(c: Char) {
            require(peek() == c) { "期望'$c'（位置$pos）" }
            pos++
        }

        private fun requirePeekDigit() {
            val c = peek() ?: throw IllegalArgumentException("数字意外结束")
            require(c in '0'..'9') { "数字格式错误（位置$pos）" }
        }

        private fun peek(): Char? = if (pos < text.length) text[pos] else null

        private fun skipWhitespace() {
            while (pos < text.length && text[pos] in " \t\n\r") pos++
        }
    }
}
