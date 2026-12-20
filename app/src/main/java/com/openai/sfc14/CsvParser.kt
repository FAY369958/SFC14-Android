package com.openai.sfc14

/**
 * Small RFC-4180-style single-record CSV parser.
 * Supports quoted commas, escaped double quotes and UTF-8 BOM in the first field.
 */
object CsvParser {
    fun parseLine(line: String): List<String> {
        val fields = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                quoted && ch == '"' && i + 1 < line.length && line[i + 1] == '"' -> {
                    field.append('"'); i++
                }
                ch == '"' -> quoted = !quoted
                ch == ',' && !quoted -> {
                    fields.add(field.toString()); field.setLength(0)
                }
                else -> field.append(ch)
            }
            i++
        }
        require(!quoted) { "CSV引号未闭合" }
        fields.add(field.toString())
        if (fields.isNotEmpty() && fields[0].startsWith("\uFEFF")) {
            fields[0] = fields[0].removePrefix("\uFEFF")
        }
        return fields
    }
}
