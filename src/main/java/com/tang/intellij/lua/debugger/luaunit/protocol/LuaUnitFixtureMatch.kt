package com.tang.intellij.lua.debugger.luaunit.protocol

import com.tang.intellij.lua.debugger.luaunit.protocol.LuaUnitJson
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunIndex
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The fixture file a table comparison's expected value was read from.
 *
 * <p>The runner reports every file a case opened for reading (see the `FILE`
 * records of `emmylua_luaunit.lua`), and the case's own reads are already in
 * [LuaUnitRunIndex.CaseResult.fixtures]. A fixture is found by its content: the
 * expected value, written as JSON, is compared with the file itself. Exactly
 * one match means the file is known; two files with the same content (or none)
 * mean it is not, and the diff falls back to the plain text pair.
 *
 * <p>Nothing is guessed: a setup or load read is not a candidate (a suite's
 * `init()` may read hundreds of files that no assertion expects), and an
 * expected value that is not a table is never matched — a scalar turns up in
 * far too many files to be an identification.
 */
internal object LuaUnitFixtureMatch {

    /** A fixture of hers is a JSON document: a 36 KB one is the largest seen. */
    private const val MAX_BYTES = 8L * 1024 * 1024

    private class Entry(val stamp: Long, val text: String)

    private val cache = ConcurrentHashMap<String, Entry>()

    /**
     * The only candidate whose content is [expected], or null.
     *
     * @param candidates the files the case itself read, in read order
     */
    fun find(candidates: List<String>, expected: String?): String? {
        if (expected.isNullOrBlank() || candidates.isEmpty()) {
            return null
        }
        val expectedValue = LuaUnitJson.parse(expected) ?: return null
        if (!expectedValue.isCollection) {
            return null
        }
        var found: String? = null
        for (candidate in candidates) {
            val file = File(candidate)
            if (!file.isFile) {
                continue
            }
            val text = read(file) ?: continue
            val value = LuaUnitJson.parse(text) ?: continue
            if (!LuaUnitJson.same(expectedValue, value)) {
                continue
            }
            // Two files with the same content do not identify one of them.
            if (found != null) {
                return null
            }
            found = candidate
        }
        return found
    }

    /**
     * The actual value written in the order and shapes of [fixturePath], so a
     * diff against the file shows the fields that differ instead of the whole
     * document reordered. Null when the file or the value cannot be read.
     */
    fun renderLike(fixturePath: String?, actual: String?): String? {
        if (fixturePath == null || actual == null) {
            return null
        }
        val template = LuaUnitJson.parse(read(File(fixturePath)) ?: return null) ?: return null
        val value = LuaUnitJson.parse(actual) ?: return null
        return LuaUnitJson.render(template, value)
    }

    private fun read(file: File): String? {
        val path = file.path
        val stamp = file.lastModified() * 31 + file.length()
        cache[path]?.let { if (it.stamp == stamp) return it.text }
        if (file.length() > MAX_BYTES) {
            return null
        }
        val text = try {
            file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        } catch (_: Exception) {
            return null
        }
        cache[path] = Entry(stamp, text)
        return text
    }
}
