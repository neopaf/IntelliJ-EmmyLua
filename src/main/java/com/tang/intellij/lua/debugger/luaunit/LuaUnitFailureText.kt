package com.tang.intellij.lua.debugger.luaunit

/**
 * The short text of a failure: what an inlay above the row says, and what the
 * code vision entry of a long row shows.
 */
object LuaUnitFailureText {

    /** How much of the message a short text keeps. */
    private const val MAX_TEXT = 64

    /** How much of one compared value a short text keeps: `a → b`. */
    private const val MAX_VALUE = 32

    private val VALUE_EXPECTED = Regex("""(?m)^expected:\s*(?!$)(.+)$""")
    private val VALUE_ACTUAL = Regex("""(?m)^actual:\s*(.+)$""")

    /** One `file:line:` prefix of a wrapped message; the reason follows the last one. */
    private val ADDRESS_PREFIX = Regex("""[^\s:]+\.(?:lua|json|txt|xml|yaml|yml)(?:\.txt)?:\d+:\s*""")

    /** The two compared values, each clipped: `(expected, actual)`. */
    fun parts(failure: LuaUnitRunIndex.CaseResult): Pair<String, String>? {
        val expected = failure.expected ?: return null
        val actual = failure.actual ?: return null
        return firstDifference(expected, actual)
    }

    fun text(failure: LuaUnitRunIndex.CaseResult): String {
        parts(failure)?.let { return "${it.first} → ${it.second}" }
        // The reason the console reported (`here`) wins over the case's own
        // message: a caught and re-raised error keeps the real text only there.
        failure.failureText.takeIf { it.isNotEmpty() }?.let { return it }
        val message = failure.message
        val exp = VALUE_EXPECTED.find(message)?.groupValues?.get(1)?.trim()
            ?: Regex("""(?m)^expected:\s*\n\s*(.+)""").find(message)?.groupValues?.get(1)?.trim()
        val act = VALUE_ACTUAL.find(message)?.groupValues?.get(1)?.trim()
            ?: Regex("""(?m)^but was:\s*\n\s*(.+)""").find(message)?.groupValues?.get(1)?.trim()
        val detail = if (!exp.isNullOrEmpty() && act != null) {
            "${clip(exp)} → ${clip(act)}"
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
     * <p>A trailing comma of a JSON element is not part of the difference: a
     * pair that differs only by it says nothing about the document (the next
     * element was added or removed). Such a pair hands the answer to the next
     * line, which shows what really changed; when the next line does not differ
     * either, the comma is the whole difference and it is kept.
     */
    private fun firstDifference(expected: String, actual: String): Pair<String, String> {
        val left = expected.lines()
        val right = actual.lines()
        if (left.size == 1 && right.size == 1) {
            return clip(left[0].trim()) to clip(right[0].trim())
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
                return clip(nextAt) to clip(nextWas)
            }
            // Only the comma differs: keep it, the hint must say what it is.
            return clip(at, dropComma = false) to clip(was, dropComma = false)
        }
        return clip(at) to clip(was)
    }

    /** A value with the element separator of a table dump taken off. */
    private fun dropComma(value: String): String = value.trimEnd().trimEnd(',').trimEnd()

    /**
     * One compared value, shortened to [MAX_VALUE] with an ellipsis.
     *
     * <p>The trailing comma of a JSON element (`type: "BEAT",`) is not part of
     * the value: the dump of a table is read line by line, and the separator
     * would otherwise sit in the middle of the phrase `a → b`.
     */
    private fun clip(value: String, dropComma: Boolean = true): String {
        val text = if (dropComma) dropComma(value) else value.trimEnd()
        return if (text.length <= MAX_VALUE) text else text.take(MAX_VALUE).trimEnd() + "…"
    }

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
