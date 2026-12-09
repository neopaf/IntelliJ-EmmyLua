package com.tang.intellij.lua.debugger.luaunit.editor.inlay

import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunIndex


/**
 * The short text of a failure: what an inlay above the row says, and what the
 * code vision entry of a long row shows.
 */
object LuaUnitFailureText {

    /** How much of the message a short text keeps. */
    private const val MAX_TEXT = 64

    /** How much of a value a short text keeps outside the shared head. */
    private const val MAX_VALUE = 32

    /**
     * How much the shared head of the two values keeps: its tail, next to the
     * difference. A key with a hash or a base64 blob in it would otherwise
     * push the difference off the screen.
     */
    private const val MAX_COMMON = 16

    private val VALUE_EXPECTED = Regex("""(?m)^expected:\s*(?!$)(.+)$""")
    private val VALUE_ACTUAL = Regex("""(?m)^actual:\s*(.+)$""")

    /** One `file:line:` prefix of a wrapped message; the reason follows the last one. */
    private val ADDRESS_PREFIX = Regex("""[^\s:]+\.(?:lua|json|txt|xml|yaml|yml)(?:\.txt)?:\d+:\s*""")

    /**
     * A comparison split by the difference: the key both values name the same
     * ([common]) and the value of each from that key on ([expected], [actual]).
     *
     * <p>The key is shortened to [MAX_COMMON] and each value to [MAX_VALUE].
     * A value is never split further: `"4.209"` against `"4.109"` is one
     * whole value against another, and a tail the two values happen to share
     * is not cut off — it belongs to the value.
     */
    class Values(
        val common: String,
        val expected: String,
        val actual: String
    ) {

        /** `expected → actual`, the flat form a list line or a filter uses. */
        val text: String get() = "$common$expected → $common$actual"

        /** Everything the hint draws, in the order it draws it. */
        val joined: String get() = "$common$expected$actual"
    }

    /** The two compared values, split by the difference between them. */
    fun values(failure: LuaUnitRunIndex.CaseResult): Values? {
        val expected = failure.expected ?: return null
        val actual = failure.actual ?: return null
        val (at, was) = pair(expected, actual)
        return differentiate(at, was)
    }

    fun text(failure: LuaUnitRunIndex.CaseResult): String {
        values(failure)?.let { return it.text }
        // The reason the console reported (`here`) wins over the case's own
        // message: a caught and re-raised error keeps the real text only there.
        failure.failureText.takeIf { it.isNotEmpty() }?.let { return it }
        val message = failure.message
        val exp = VALUE_EXPECTED.find(message)?.groupValues?.get(1)?.trim()
            ?: Regex("""(?m)^expected:\s*\n\s*(.+)""").find(message)?.groupValues?.get(1)?.trim()
        val act = VALUE_ACTUAL.find(message)?.groupValues?.get(1)?.trim()
            ?: Regex("""(?m)^but was:\s*\n\s*(.+)""").find(message)?.groupValues?.get(1)?.trim()
        val detail = if (!exp.isNullOrEmpty() && act != null) {
            "${clip(dropComma(exp))} → ${clip(dropComma(act))}"
        } else {
            essence(message)
        }
        val oneLine = detail.replace('\n', ' ').trim()
        // No "(click to see diff)" tail: the hint itself is a link (the mouse
        // cursor and the underline say so), and an `error()` has no diff.
        return if (oneLine.length > MAX_TEXT) oneLine.take(MAX_TEXT).trimEnd() + "…" else oneLine
    }

    /**
     * The first line where the two values differ, for a table comparison: the
     * whole documents are shown by the diff behind the click.
     *
     * <p>A trailing comma of a JSON element is not part of the value: it is the
     * separator of the dump, not the data, so it is taken off both values.
     * A line that differs *only* by it says nothing about the document (the
     * next element was added or removed): such a line hands the answer to the
     * next one, which shows what really changed; when no later line differs
     * either, the comma is the whole difference and it is kept.
     */
    private fun pair(expected: String, actual: String): Pair<String, String> {
        val left = expected.lines()
        val right = actual.lines()
        if (left.size == 1 && right.size == 1) {
            return dropComma(left[0].trim()) to dropComma(right[0].trim())
        }
        val common = minOf(left.size, right.size)
        var index = 0
        while (index < common && left[index] == right[index]) {
            index++
        }
        val at = left.getOrNull(index)?.trim().orEmpty()
        val was = right.getOrNull(index)?.trim().orEmpty()
        if (at.isNotEmpty() && was.isNotEmpty() && dropComma(at) == dropComma(was)) {
            val nextAt = left.getOrNull(index + 1)?.trim()
            val nextWas = right.getOrNull(index + 1)?.trim()
            if (nextAt != null && nextWas != null && nextAt != nextWas) {
                return dropComma(nextAt) to dropComma(nextWas)
            }
            // Only the comma differs: keep it, the hint must say what it is.
            return at.trimEnd() to was.trimEnd()
        }
        return dropComma(at) to dropComma(was)
    }

    /**
     * The two values split by the difference: the head both share and the rest
     * of each value.
     *
     * <p>A pair `"value": "4.209"` / `"value": "4.109"` says its key twice,
     * and the key is not what the assertion is about: the shared key is drawn
     * dimmed, and each value from the key on — `"4.209"` against `"4.109"` —
     * keeps the look of a value as a whole.
     *
     * <p>A pair that is not a JSON field has no key to share: only the letters
     * both start with are dimmed, up to the first one that differs, and each
     * value from there on is the difference.
     */
    fun differentiate(at: String, was: String): Values {
        val prefix = commonPrefix(at, was)
        val head = jsonKeyEnd(at, was, prefix)
        return Values(
            common = headClip(at.substring(0, head)),
            expected = clip(at.substring(head)),
            actual = clip(was.substring(head))
        )
    }

    /** How many letters the two values start with. */
    private fun commonPrefix(at: String, was: String): Int {
        val limit = minOf(at.length, was.length)
        var prefix = 0
        while (prefix < limit && at[prefix] == was[prefix]) {
            prefix++
        }
        return prefix
    }

    /**
     * Where the value of a JSON field starts: after the `":` and the blanks
     * that follow it, when both values name the same key. The key itself has
     * no value in it — a `:` of a later value cannot end it, because the end
     * of the key is the first `":` the two values share. When the pair is not
     * a field with the same key, the shared head is just what both start with.
     */
    private fun jsonKeyEnd(at: String, was: String, prefix: Int): Int {
        if (!at.startsWith("\"") || !was.startsWith("\"")) {
            return prefix
        }
        var index = 1
        while (index < at.length) {
            val c = at[index]
            if (c == '\\') {
                index += 2
                continue
            }
            if (c == '"') {
                break
            }
            index++
        }
        if (index >= at.length) {
            return prefix
        }
        var end = index + 1
        while (end < at.length && (at[end] == ' ' || at[end] == '\t')) {
            end++
        }
        if (end >= at.length || at[end] != ':') {
            return prefix
        }
        end++
        while (end < at.length && (at[end] == ' ' || at[end] == '\t')) {
            end++
        }
        return minOf(end, prefix)
    }

    /** The end of a shared head: a long one keeps its tail, next to the difference. */
    private fun headClip(text: String): String =
        if (text.length <= MAX_COMMON) text else "…" + text.takeLast(MAX_COMMON - 1)

    /** A value with the element separator of a table dump taken off. */
    private fun dropComma(value: String): String = value.trimEnd().trimEnd(',').trimEnd()

    /**
     * One difference, shortened to [MAX_VALUE] with an ellipsis. The trailing
     * comma of a JSON element has already been taken off by [pair]: the
     * separator is not part of the value, only the one case where the two
     * values differ by it alone keeps it.
     */
    private fun clip(value: String): String =
        if (value.length <= MAX_VALUE) value else value.take(MAX_VALUE) + "…"

    /** `Test failed: NAME: out_id` names the field the case compared. */
    fun fieldName(message: String): String? {
        val first = message.lineSequence().firstOrNull() ?: return null
        val name = first.substringAfterLast(": ").trim()
        return name.takeIf { it.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) }
    }

    /**
     * The part of a failure message that says what went wrong. A wrapped
     * message starts with `file:line: Test failed: NAME: field`; the file, the
     * line, the marker and the case name only repeat what the editor already
     * shows, so the last segment of that first line is kept.
     *
     * <p>A re-raised error names its positions one after another
     * (`diam_common.lua:2982: hda_common.lua:34: here`): every `file:line:`
     * prefix is a place the editor can show, so only the tail of the last one
     * is the reason itself (`here`).
     */
    private fun essence(message: String): String {
        var line = message.lineSequence().firstOrNull().orEmpty().trim()
        // The deepest position anywhere in the message: its tail is the reason.
        for (candidate in message.lineSequence()) {
            val prefixes = ADDRESS_PREFIX.findAll(candidate).toList()
            if (prefixes.isNotEmpty()) {
                val tail = candidate.substring(prefixes.last().range.last + 1).trim()
                if (tail.isNotEmpty()) {
                    return tail
                }
            }
        }
        line = line.replace(Regex("""^\S+\.lua:\d+:\s*"""), "")
        val at = line.indexOf("Test failed:")
        if (at >= 0) {
            line = line.substring(at + "Test failed:".length).trim()
            val colon = line.lastIndexOf(": ")
            if (colon > 0) {
                line = line.substring(colon + 2).trim()
            }
        }
        return line
    }
}
