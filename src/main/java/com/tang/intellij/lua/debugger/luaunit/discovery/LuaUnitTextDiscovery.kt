package com.tang.intellij.lua.debugger.luaunit.discovery

import com.tang.intellij.lua.debugger.luaunit.editor.intent.LuaUnitTextEdits
import com.tang.intellij.lua.debugger.luaunit.editor.intent.LuaUnitTexts
import java.nio.file.Files
import java.nio.file.Path

/**
 * The cases of a test file, read from the file's text on the IDE side.
 *
 * <p>No Lua process is started. The shapes this project uses are plain to read:
 *
 * ```lua
 * function TestSuite:test_x() ... end                 -- a declared case
 * local tests = require('tests/ss7/test_ss7_data')    -- data in another file
 * local testData = { { id = 'A', desc = 'B' }, ... }  -- data in this file
 * for _, v in pairs(tests) do
 *     TestSuite['test_' .. v.id] = function() ... end
 * end
 * ```
 *
 * <p>For a generator loop the case name is the loop's prefix plus the row's
 * `desc` (or `id` when the row has no `desc`); the row's line is the
 * declaration line of the case it generates — that is where a double-click in
 * the tree goes.
 *
 * <p>A case stays a case when it is commented out: every `-- id = 'x'` row and
 * every `--[[ function TestSuite:test_x() ... ]]` block is discovered as an
 * ignored case. The free `-- ...` lines that explain it (directly above the
 * declaration, above the row's `{`, above the row's `id`/`desc` field, or above
 * the `--[[` opener — shared by every case of that block) become the case's
 * description, joined with "; " when there are several.
 */
object LuaUnitTextDiscovery {

    /** The cases of a file, cached by its modification time: the gutter asks
      * for them on every leaf, and re-reading the whole file each time is
      * what made a large suite freeze the editor.
      *
      * <p>The entry also holds the edit counter of the IDE: the cases of a
      * suite come from a data module the suite requires, whose own stamp does
      * not move when the module is edited. */
    private val cache = java.util.concurrent.ConcurrentHashMap<String, CacheEntry>()

    private class CacheEntry(val stamp: Long, val revision: Long, val cases: List<Case>)

    /** Same as [cases], served from the cache while neither the file nor the
      * text the suite reads has changed. */
    fun casesCached(manifest: Path, file: Path, root: Path): List<Case> {
        // The stamp follows the editor's copy (unsaved edits included): a
        // disk mtime would leave the markers behind until the file is saved.
        val stamp = LuaUnitTexts.stamp(file)
        val revision = LuaUnitTextEdits.revision
        val key = "$manifest\u0000$file"
        val hit = cache[key]
        if (hit != null && hit.stamp == stamp && hit.revision == revision) {
            return hit.cases
        }
        val fresh = cases(manifest, file, root)
        cache[key] = CacheEntry(stamp, revision, fresh)
        return fresh
    }

    /** `TestSuite.test_x`, declared on `file:line` (1-based); [ignored] rows
     *  are commented out and shown as ignored in the tree. */
    data class Case(
        val name: String,
        /** The case's own name: the [name] without its [owner]. A generated
         *  case takes it from the loop's prefix and the data row, never cut at
         *  a dot — a row's `id` may contain dots of its own
         *  (`1.1.1 ... bypass.mode=full`), and a cut at the last dot would
         *  show only the tail of it. */
        val shortName: String,
        val source: String,
        val ignored: Boolean = false,
        /** The `-- ...` lines above the declaration, joined with "; ". */
        val description: String = "",
        /** The row's `id = ...` line of a generated case: the gutter marker
         *  sits there (the [source] may point at the desc line instead). */
        val idLine: Int = 0,
        /** The table the case is declared on (`TestSuite`, `M.Suite`): empty
         *  for a plain global test and for a global generator. */
        val owner: String = "",
        /** The file whose code declares the [name]: the file itself for a
         *  declared case, the file the generator loop sits in for a generated
         *  one. The [source] may point at another file — the data module. */
        val suiteFile: Path
    )

    /**
     * A `function Suite:test_x(` declaration. Leading blanks are allowed but a
     * newline is not: the comment-aware pass decides on its own whether the
     * line is inside a block comment.
     */
    private val DECLARED = Regex("""(?m)^[ \t]*function[ \t]+([A-Za-z_]\w*(?:[ \t]*[.:][ \t]*[A-Za-z_]\w*)?)[ \t]*\(""")

    /** The opener of a block comment: `--[[`, `--[==[`, … (the `=` count must match the closer). */
    private val BLOCK_OPEN = Regex("""--\[(=*)\[""")

    /** `Suite['prefix' .. <expr>]` — the loop that builds one case per row. */
    private val LOOP = Regex("""([A-Za-z_]\w*)\s*\[\s*['"]([^'"]*)['"]\s*\.\.\s*([^\]]+?)]""")

    /** `:gsub('%.', '_')` in a generator's name expression: the dots of the
     *  row name are turned into underscores (`TestSuite['test_' .. name:gsub(...)]`). */
    private val DOTS_TO_UNDERSCORES = Regex(""":gsub\s*\(\s*['"]%.['"]\s*,\s*['"]_['"]\s*\)""")

    /** `for _, v in pairs(TABLE)` (or `ipairs`) — the table the generator walks. */
    private val FOR = Regex("""for\s+_,\s*\w+\s+in\s+i?pairs\s*\(\s*([A-Za-z_]\w*)\s*\)""")

    private val NAME_PAIR = Regex("""\b(?:desc|id)\s*=\s*['"]([^'"]+)['"]""")

    /**
     * The body of the generator's data table: `local <name> = { ... }`,
     * balanced by braces, with the number of the line the body starts on.
     * Only that span holds rows — every other table of the file (pipe
     * dictionaries, counter lists inside functions) is plain data, and its
     * `id = ...` fields must not become cases. Null when no such table
     * opens: the whole file is scanned then.
     */
    private fun generatorTable(text: String, table: String): Pair<String, Int>? {
        val opener = Regex("""(?m)^local\s+""" + Regex.escape(table) + """\s*=\s*\{""").find(text)
            ?: return null
        var depth = 0
        var index = opener.range.last + 1
        var end = text.length
        while (index < text.length) {
            when (text[index]) {
                '{' -> depth++
                '}' -> if (depth == 0) {
                    end = index + 1
                    break
                } else depth--
            }
            index++
        }
        val body = text.substring(opener.range.first, end)
        // The rows count their lines inside the body; the caller adds this
        // offset (the lines the file has before the table's own line).
        return body to text.substring(0, opener.range.first).count { it == '\n' }
    }

    /** Every case of [file]: its own declarations and the ones its loop builds. */
    fun cases(manifest: Path, file: Path, root: Path): List<Case> {
        // The editor's copy, not the disk: the markers must see unsaved edits.
        val text = LuaUnitTexts.read(file) ?: return emptyList()
        val lines = text.split('\n')
        val starts = lineStarts(text)
        val blocks = blockComments(text)
        val result = ArrayList<Case>()

        // function Suite:test_name() / function test_name(), outside comments
        for (match in DECLARED.findAll(text)) {
            if (blocks.any { match.range.first in it.first..it.second }) {
                continue
            }
            val name = caseName(match.groupValues[1]) ?: continue
            val line = lineOf(starts, match.range.first)
            result.add(
                Case(
                    name,
                    name.substringAfterLast('.'),
                    "${file.toAbsolutePath().normalize()}:$line",
                    false,
                    commentsAbove(lines, line).joinToString("; "),
                    owner = name.substringBeforeLast('.', ""),
                    suiteFile = file
                )
            )
        }

        // A function hidden by a block comment is still a case — an ignored
        // one, the way a commented-out data row is. The block's own opening
        // line and the free comments above it explain every case it hides.
        for (block in blocks) {
            val description = blockDescription(lines, starts, block)
            for (match in DECLARED.findAll(text.substring(block.first, block.second + 1))) {
                val name = caseName(match.groupValues[1]) ?: continue
                val offset = block.first + match.range.first
                val line = lineOf(starts, offset)
                // When the block started mid-line, its opener counts as the
                // case's own line only for the first declaration.
                result.add(
                    Case(
                        name,
                        name.substringAfterLast('.'),
                        "${file.toAbsolutePath().normalize()}:$line",
                        true,
                        description,
                        owner = name.substringBeforeLast('.', ""),
                        suiteFile = file
                    )
                )
            }
        }

        // The generator loop: Suite['prefix' .. v.field] (or just a local name
        // computed from the row) over the table the for-loop walks.
        val loop = LOOP.find(text) ?: return result.sortedBy { it.source.substringAfterLast(':').toIntOrNull() ?: 0 }
        val suite = loop.groupValues[1]
        val prefix = loop.groupValues[2]
        // A generator may rewrite the row name it builds the case from: the
        // project's way of keeping dots out of case names replaces every '.'
        // with '_'. The tree must name the case exactly as LuaUnit reports
        // it at run time, or the node never matches the run events.
        val dotsToUnderscores = DOTS_TO_UNDERSCORES.containsMatchIn(loop.groupValues[3])

        // The table the rows come from: `for _, v in pairs(TABLE)`.
        val table = FOR.find(text)?.groupValues?.get(1)
            // A loop with no plain table name cannot be resolved to data.
            ?: return result.sortedBy { it.source.substringAfterLast(':').toIntOrNull() ?: 0 }

        // The data table lives in another module or in this very file.
        val dataModule = dataModuleOf(text, table)
        val dataFile = dataModule?.let { resolveModule(root, it) } ?: file
        // The editor's copy of the data module, not the disk: a row commented
        // out a second ago is not on the disk yet.
        val dataText = LuaUnitTexts.read(dataFile)
            ?: return result.sortedBy { it.source.substringAfterLast(':').toIntOrNull() ?: 0 }
        val generated = LinkedHashMap<String, Case>()
        val tableBody = generatorTable(dataText, table)
        val (rowsText, rowsBase) = tableBody ?: (dataText to 0)
        for (row in rows(rowsText, rowsBase)) {
            // A generator of globals ("_G['test_' .. v.id] = function()...")
            // names its cases without any class part — exactly how LuaUnit
            // reports them; a class generator ("Suite['prefix'..v.id]")
            // keeps the "Suite." part.
            val rowName = if (dotsToUnderscores) row.name.replace(".", "_") else row.name
            val caseName = if (suite == "_G") "$prefix$rowName" else "$suite.$prefix$rowName"
            // Two rows of one table may carry the same name (an id reused):
            // the loop overwrites the earlier case with the later one, and
            // LuaUnit runs a single test — the tree keeps exactly that node.
            generated[caseName] = Case(
                caseName,
                "$prefix$rowName",
                "${dataFile.toAbsolutePath().normalize()}:${row.line}",
                row.ignored,
                row.description,
                row.idLine,
                if (suite == "_G") "" else suite,
                suiteFile = file
            )
        }
        result.addAll(generated.values)
        // The tree of one file follows the order of the rows in the table.
        return result.sortedBy { it.source.substringAfterLast(':').toIntOrNull() ?: 0 }
    }

    /** `TestSuite:test_x` -> `TestSuite.test_x`, or null when it is not a test. */
    private fun caseName(raw: String): String? {
        val name = raw.replace(" ", "").replace("\t", "").replace(':', '.')
        // A global test ("function _G.test_x()" or one made by a generator
        // loop) is named "test_x" by LuaUnit — the "_G." prefix would not
        // match the run events, and the case would hang "running" forever.
        val stripped = name.removePrefix("_G.")
        return if (stripped.substringAfterLast('.').startsWith("test")) stripped else null
    }

    /** The [start, end] offsets of every block comment of [text]. */
    private fun blockComments(text: String): List<Pair<Int, Int>> {
        val result = ArrayList<Pair<Int, Int>>()
        var index = 0
        while (index < text.length) {
            val open = BLOCK_OPEN.find(text, index) ?: break
            val closer = "]" + open.groupValues[1] + "]"
            val close = text.indexOf(closer, open.range.last + 1)
            if (close < 0) {
                // An unterminated block comment hides the rest of the file.
                result.add(open.range.first to text.length - 1)
                break
            }
            result.add(open.range.first to close + closer.length - 1)
            index = close + closer.length
        }
        return result
    }

    /**
     * What explains the cases of one block comment: the free `-- ...` lines
     * above its opener, then the text after `--[[` on the opener line itself.
     */
    private fun blockDescription(lines: List<String>, starts: IntArray, block: Pair<Int, Int>): String {
        val openerLine = lineOf(starts, block.first)
        val parts = ArrayList<String>(commentsAbove(lines, openerLine))
        val opener = lines.getOrNull(openerLine - 1)?.trimStart() ?: ""
        val rest = opener.substringAfter("[[", "").let { text ->
            // The `=` level ("--[[[") is not text.
            val afterLevel = text.trimStart('[', '=')
            afterLevel.trim()
        }
        if (rest.isNotEmpty() && !rest.startsWith("[") && !rest.startsWith("function") && !rest.startsWith("local")) {
            parts.add(rest)
        }
        return parts.joinToString("; ")
    }

    /**
     * The free comment lines directly above [line] (1-based), in source order.
     *
     * <p>A single blank line between the comment and the declaration does not
     * detach it: a comment, a blank line and then the `function` is still the
     * case's description, and the project writes its cases that way. A blank
     * line inside the comment or a second one above the declaration ends it,
     * the way a code line does.
     *
     * <p>A line belongs to the description only when it is a `--` comment with
     * text: the structural lines of a commented-out table (`--{`, `--},`,
     * `--[[`) are code, not prose, and the commented code inside a block must
     * not leak into the name.
     */
    private fun commentsAbove(lines: List<String>, line: Int): List<String> {
        var index = line - 2
        if (index >= 0 && lines[index].isBlank()) {
            index--
        }
        val result = ArrayDeque<String>()
        while (index >= 0) {
            val raw = lines[index].trim()
            if (raw.isEmpty()) {
                break
            }
            if (!raw.startsWith("--") || raw.startsWith("--[[") || raw.startsWith("--[")) {
                break
            }
            val text = raw.removePrefix("--").trim()
            if (!isProse(text)) {
                break
            }
            result.addFirst(text)
            index--
        }
        return result.toList()
    }

    /** The characters a commented-out structure line is made of: `{`, `},`,
     *  `],` and the like. */
    private const val STRUCTURE = "{}[](),;"

    /**
     * True for a line of explanation, false for a commented-out fragment of code.
     *
     * <p>A line of punctuation only (the `{` and `},` of a commented-out table)
     * is code, and so is an opener of a table or of a key (`--{ x },`,
     * `--["k"] = 1`) and the tail of an argument list (`-- , v.opts`).
     *
     * <p>A parenthesis is not a marker of code: the comments above a case use
     * it for a tail of the sentence ("-- (MNRFSO, osa_subtype=MN_INTERNET).")
     * and for the parameters the case was recorded with
     * ("-- (uli_3, is_roaming_3, zone_3, \"R\", [2001, 4012], 4012),"). Cutting
     * the description at such a line leaves the case with none at all.
     */
    private fun isProse(text: String): Boolean {
        if (text.isEmpty()) {
            return false
        }
        if (text.all { it in STRUCTURE }) {
            return false
        }
        if (text.first() in "{}[]<>" || text.first() == ',') {
            return false
        }
        // `id = '…'`, `desc = …`, `hexData = …`: a commented-out field.
        val word = text.takeWhile { it.isLetterOrDigit() || it == '_' }
        if (word.isNotEmpty() && text.length > word.length && text[word.length] == '=') {
            return false
        }
        return true
    }

    /**
     * The rows of a data table: every `{ ... }` at depth 2 of the outermost
     * table, named by its first `desc` (or `id`). The rows hold nested tables,
     * so a plain regex cannot cut them: the brace depth is walked line by line.
     */
    private fun rows(text: String, base: Int = 0): List<Row> {
        val result = ArrayList<Row>()
        val lines = text.split('\n')
        var depth = 0
        var current: String? = null
        var currentIgnored = false
        var currentParts = ArrayList<String>()
        var currentLine = 0
        var currentIdLine = 0
        var openLine = 0
        var line = 0
        for (raw in lines) {
            line++
            // A row may be commented out line by line ("--{", "-- id = 'x',",
            // "--},"). The structure is read from the code without the leading
            // comment; `commented` remembers that the line was a comment.
            val trimmed = raw.trimStart()
            val commented = trimmed.startsWith("--")
            val code = if (commented) trimmed.removePrefix("--") else raw
            for (ch in code) {
                when (ch) {
                    '{' -> {
                        depth++
                        if (depth == 2) {
                            current = null
                            currentIgnored = commented
                            // The free comments above the `{` explain the row.
                            currentParts = ArrayList(commentsAbove(lines, line))
                            currentLine = line
                            currentIdLine = 0
                            openLine = line
                        }
                    }
                    '}' -> {
                        if (depth == 2 && current != null) {
                            result.add(Row(current, currentLine + base, currentIgnored,
                                currentParts.distinct().joinToString("; "),
                                if (currentIdLine == 0) currentLine + base else currentIdLine + base))
                            current = null
                        }
                        depth = (depth - 1).coerceAtLeast(0)
                    }
                }
            }
            if (depth >= 2 && !(commented && !currentIgnored)) {
                // A commented-out line inside a LIVE row is a disabled field:
                // the generator reads the row at run time, where the comment
                // is not part of it (the classic shape: the id row kept, its
                // desc disabled — the case keeps the id name). A fully
                // commented-out row ("--{", "-- id = ...", "--}") still reads
                // its own lines: it needs its name for the ignored node.
                val comment = code.indexOf("--")
                val body = if (comment >= 0) code.substring(0, comment) else code
                val pair = NAME_PAIR.find(body)
                if (pair != null) {
                    // `desc` overrides an `id` seen earlier in the same row:
                    // the generator loop names the case by the desc.
                    val isDesc = body.trimStart().startsWith("desc")
                    if (current == null || isDesc) {
                        // The explanation of the row: the free comment lines
                        // above the `{` it opens with, the `-- ...` line above
                        // its `id`/`desc` field (a row may name itself on a
                        // line of its own), and the trailing comment of that
                        // line. Several parts are joined with "; ".
                        if (line != openLine) {
                            currentParts.addAll(commentsAbove(lines, line))
                        }
                        if (comment >= 0) {
                            val trailing = code.substring(comment + 2).trim()
                            if (trailing.isNotEmpty()) {
                                currentParts.add(trailing)
                            }
                        }
                        current = pair.groupValues[1]
                        currentLine = line
                        if (!isDesc) {
                            currentIdLine = line
                        }
                    }
                }
            }
        }
        return result
    }

    private data class Row(
        val name: String,
        val line: Int,
        val ignored: Boolean = false,
        /** The explanation of the row: the lines above its `{`, the `-- ...`
         *  line above its `id`/`desc` field and the trailing comment, joined
         *  with "; ". */
        val description: String = "",
        /** The row's own `id = ...` line (the desc may sit elsewhere): the
         *  gutter marker of the case sits on this line. */
        val idLine: Int = 0
    )

    /** The offsets of the first character of every line of [text]. */
    private fun lineStarts(text: String): IntArray {
        val starts = ArrayList<Int>(text.length / 40 + 1)
        starts.add(0)
        for (index in text.indices) {
            if (text[index] == '\n') {
                starts.add(index + 1)
            }
        }
        return starts.toIntArray()
    }

    /** The 1-based line of [offset], by a binary search in [starts]. */
    private fun lineOf(starts: IntArray, offset: Int): Int {
        var low = 0
        var high = starts.size - 1
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (starts[middle] <= offset) low = middle else high = middle - 1
        }
        return low + 1
    }

    /** The module the [table] is required from, if it is not a local one. */
    private fun dataModuleOf(text: String, table: String): String? {
        val require = Regex("""local\s+""" + Regex.escape(table) + """\s*=\s*require\s*\(\s*['"]([^'"]+)['"]\s*\)""")
        return require.find(text)?.groupValues?.get(1)
    }

    /** `tests/ss7/test_ss7_data` -> the .lua file, relative to the project root. */
    private fun resolveModule(root: Path, module: String): Path? {
        for (candidate in listOf("$module.lua", module)) {
            val file = root.resolve(candidate).normalize()
            if (Files.isRegularFile(file)) {
                return file
            }
        }
        return null
    }
}
