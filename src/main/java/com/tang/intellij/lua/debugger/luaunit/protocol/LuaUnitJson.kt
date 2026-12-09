package com.tang.intellij.lua.debugger.luaunit.protocol

import java.math.BigDecimal

/**
 * The JSON shapes of a LuaUnit failure: the expected/actual dumps the runner
 * writes (see `emmylua_diff.lua`) and the fixture files they are compared with.
 *
 * <p>Both are plain JSON now — keys quoted, arrays `[...]` — so one reader
 * serves them, and a value is compared field by field instead of by text: a
 * fixture stores numbers and key order the way it likes, while the dump has
 * its own. The reader keeps the key order of the source ([Value.Obj.fields] is
 * a [LinkedHashMap]): the fixture is the template the actual value is rendered
 * by, and the template's order is what makes the diff of a table readable.
 */
internal object LuaUnitJson {

    sealed class Value {
        object Null : Value()
        data class Bool(val value: Boolean) : Value()
        /** The number as it is written: `1`, `-2`, `1.5`, `1e+15`. */
        data class Num(val text: String) : Value()
        data class Str(val value: String) : Value()
        data class Arr(val items: List<Value>) : Value()
        data class Obj(val fields: LinkedHashMap<String, Value>) : Value()

        /** An empty `[]` and an empty `{}` are the same Lua table. */
        val isCollection: Boolean get() = this is Arr || this is Obj
        val isEmptyCollection: Boolean
            get() = (this is Arr && items.isEmpty()) || (this is Obj && fields.isEmpty())
    }

    /** The value of [text], or null when it is not a single JSON value. */
    fun parse(text: String): Value? {
        val reader = Reader(text)
        reader.skipWhitespace()
        val value = reader.readValue() ?: return null
        reader.skipWhitespace()
        return if (reader.atEnd()) value else null
    }

    /** True when the two values are the same JSON value. */
    fun same(a: Value, b: Value): Boolean {
        if (a.isCollection && b.isCollection && a.isEmptyCollection && b.isEmptyCollection) {
            return true
        }
        return when {
            a is Value.Null || b is Value.Null -> a is Value.Null && b is Value.Null
            a is Value.Bool && b is Value.Bool -> a.value == b.value
            a is Value.Str && b is Value.Str -> a.value == b.value
            a is Value.Num && b is Value.Num -> sameNumber(a.text, b.text)
            a is Value.Arr && b is Value.Arr ->
                a.items.size == b.items.size && a.items.indices.all { same(a.items[it], b.items[it]) }
            a is Value.Obj && b is Value.Obj ->
                a.fields.size == b.fields.size && a.fields.all { (key, value) ->
                    val other = b.fields[key] ?: return@all false
                    same(value, other)
                }
            else -> false
        }
    }

    private fun sameNumber(a: String, b: String): Boolean {
        if (a == b) {
            return true
        }
        return try {
            BigDecimal(a).compareTo(BigDecimal(b)) == 0
        } catch (_: NumberFormatException) {
            false
        }
    }

    /**
     * [value] written in the order and the shapes of [template].
     *
     * <p>A key the template has and the value does not is left out (the diff
     * shows it as removed), a key the template does not have goes last (the
     * diff shows it as added), and an empty fixture collection keeps its own
     * spelling (`[]` or `{}`) because Lua does not keep that distinction.
     */
    fun render(template: Value?, value: Value?): String = buildString {
        appendValue(this, template, value, 0)
    }

    private fun appendValue(out: StringBuilder, template: Value?, value: Value?, depth: Int) {
        val pad = "  ".repeat(depth)
        val padIn = "  ".repeat(depth + 1)
        val shown = value ?: template ?: Value.Null

        if (template is Value.Obj && shown is Value.Obj) {
            val parts = ArrayList<String>()
            for ((key, templateField) in template.fields) {
                val field = shown.fields[key] ?: continue
                parts.add(padIn + quote(key) + ": " + renderField(templateField, field, depth + 1))
            }
            for ((key, field) in shown.fields) {
                if (template.fields.containsKey(key)) {
                    continue
                }
                parts.add(padIn + quote(key) + ": " + renderField(null, field, depth + 1))
            }
            if (parts.isEmpty()) {
                out.append("{}")
            } else {
                out.append("{\n").append(parts.joinToString(",\n")).append('\n').append(pad).append('}')
            }
            return
        }

        if (template is Value.Arr && shown is Value.Arr) {
            val parts = ArrayList<String>()
            for (index in template.items.indices) {
                val item = shown.items.getOrNull(index) ?: continue
                parts.add(padIn + renderField(template.items[index], item, depth + 1))
            }
            for (index in template.items.size until shown.items.size) {
                parts.add(padIn + renderField(null, shown.items[index], depth + 1))
            }
            if (parts.isEmpty()) {
                out.append("[]")
            } else {
                out.append("[\n").append(parts.joinToString(",\n")).append('\n').append(pad).append(']')
            }
            return
        }

        // The shape changed (or there is no template for it): write the value
        // itself, in the canonical order, and let the diff show the change.
        out.append(canonical(shown, depth))
    }

    private fun renderField(template: Value?, value: Value, depth: Int): String = buildString {
        appendValue(this, template, value, depth)
    }

    /** [value] in the canonical (sorted) order, for a part the template lacks. */
    fun canonical(value: Value, depth: Int = 0): String = buildString {
        appendCanonical(this, value, depth)
    }

    private fun appendCanonical(out: StringBuilder, value: Value, depth: Int) {
        val pad = "  ".repeat(depth)
        val padIn = "  ".repeat(depth + 1)
        when (value) {
            is Value.Null -> out.append("null")
            is Value.Bool -> out.append(if (value.value) "true" else "false")
            is Value.Num -> out.append(value.text)
            is Value.Str -> out.append(quote(value.value))
            is Value.Arr -> {
                if (value.items.isEmpty()) {
                    out.append("[]")
                } else {
                    val parts = value.items.map { padIn + canonical(it, depth + 1) }
                    out.append("[\n").append(parts.joinToString(",\n")).append('\n').append(pad).append(']')
                }
            }
            is Value.Obj -> {
                if (value.fields.isEmpty()) {
                    out.append("{}")
                } else {
                    val keys = value.fields.keys.sorted()
                    val parts = keys.map { padIn + quote(it) + ": " + canonical(value.fields.getValue(it), depth + 1) }
                    out.append("{\n").append(parts.joinToString(",\n")).append('\n').append(pad).append('}')
                }
            }
        }
    }

    private fun quote(text: String): String = buildString {
        append('"')
        for (ch in text) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (ch < ' ') append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }

    private class Reader(private val text: String) {
        private var index = 0

        fun atEnd(): Boolean = index >= text.length

        fun skipWhitespace() {
            while (index < text.length && text[index].isWhitespace()) {
                index++
            }
        }

        fun readValue(): Value? {
            skipWhitespace()
            if (index >= text.length) {
                return null
            }
            return when (text[index]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> Value.Str(readString())
                'n' -> readLiteral("null", Value.Null)
                't' -> readLiteral("true", Value.Bool(true))
                'f' -> readLiteral("false", Value.Bool(false))
                else -> readNumber()
            }
        }

        private fun readObject(): Value? {
            val fields = LinkedHashMap<String, Value>()
            index++ // '{'
            skipWhitespace()
            if (index < text.length && text[index] == '}') {
                index++
                return Value.Obj(fields)
            }
            while (index < text.length) {
                skipWhitespace()
                if (index >= text.length || text[index] != '"') {
                    return null
                }
                val key = readString()
                skipWhitespace()
                if (index >= text.length || text[index] != ':') {
                    return null
                }
                index++
                val value = readValue() ?: return null
                fields[key] = value
                skipWhitespace()
                if (index < text.length && text[index] == ',') {
                    index++
                    continue
                }
                if (index < text.length && text[index] == '}') {
                    index++
                    return Value.Obj(fields)
                }
                return null
            }
            return null
        }

        private fun readArray(): Value? {
            val items = ArrayList<Value>()
            index++ // '['
            skipWhitespace()
            if (index < text.length && text[index] == ']') {
                index++
                return Value.Arr(items)
            }
            while (index < text.length) {
                val value = readValue() ?: return null
                items.add(value)
                skipWhitespace()
                if (index < text.length && text[index] == ',') {
                    index++
                    continue
                }
                if (index < text.length && text[index] == ']') {
                    index++
                    return Value.Arr(items)
                }
                return null
            }
            return null
        }

        private fun readString(): String {
            val out = StringBuilder()
            index++ // opening quote
            while (index < text.length) {
                val ch = text[index++]
                when {
                    ch == '"' -> return out.toString()
                    ch == '\\' && index < text.length -> {
                        when (val escaped = text[index++]) {
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'u' -> {
                                val hex = text.substring(index, minOf(index + 4, text.length))
                                index += hex.length
                                out.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                            }
                            else -> out.append(escaped)
                        }
                    }
                    else -> out.append(ch)
                }
            }
            return out.toString()
        }

        private fun readLiteral(literal: String, value: Value): Value? {
            if (!text.startsWith(literal, index)) {
                return null
            }
            index += literal.length
            return value
        }

        private fun readNumber(): Value? {
            val start = index
            while (index < text.length && (text[index].isDigit() || text[index] in "-+.eE")) {
                index++
            }
            if (index == start) {
                return null
            }
            return Value.Num(text.substring(start, index))
        }
    }
}
