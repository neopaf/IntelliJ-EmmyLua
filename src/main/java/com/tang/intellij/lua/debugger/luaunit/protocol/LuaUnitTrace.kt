/*
 * Copyright (c) 2017. tangzx(love.tangzx@qq.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.tang.intellij.lua.debugger.luaunit.protocol

/**
 * The lines of a failure traceback, split into frames and the error's own text.
 *
 * <p>A frame is a call (`tests/x.lua:12: in function 'test_x'`). The error's
 * text is everything else that names a file: the runner puts the reason of a
 * wrapped failure right under `stack traceback:`, and a reason may carry its
 * own positions — an `error()` prefixes the message with the line that raised
 * it, so a failure caught and re-raised reads
 * `diam_common.lua:2982: hda_common.lua:34: here`: the outermost position
 * first, the root cause last.
 *
 * <p>The path is left as the trace wrote it (a relative one, or one Lua
 * trimmed to "..."): resolving it needs the working directory of the run,
 * which only the console knows.
 */
internal object LuaUnitTrace {

    /** One position of a trace: the file reference and the line. */
    class Site(val reference: String, val line: Int)

    sealed class Entry {
        /** A call: the line that is currently executing in a frame. */
        class Frame(val site: Site, val functionName: String?) : Entry()

        /**
         * The error's own text: the positions it carries, outermost reason
         * first. The last one is the root cause — where the error was raised.
         */
        class Reason(val sites: List<Site>) : Entry()
    }

    /** A `file:line` position of a trace, in the shapes the console links. */
    private val ADDRESS = Regex("""([^\s(]+\.(?:lua|json|txt|xml|yaml|yml)(?:\.txt)?):(\d+)""")

    /** A real call: after its position the line says what the frame is. */
    private val FRAME = Regex("""[^\s(]+\.(?:lua|json|txt|xml|yaml|yml)(?:\.txt)?:\d+:\s+in\s""")

    /** The function a frame reports: `in function 'test_x'`, `in local 'f'`. */
    private val FUNCTION = Regex("""in (?:function|upvalue|local|method|field|metamethod) '([^']*)'""")

    /** The entries of [trace], in the order the traceback lists them. */
    fun parse(trace: String): List<Entry> {
        val entries = ArrayList<Entry>()
        for (line in trace.lineSequence()) {
            val sites = sitesOf(line)
            if (sites.isEmpty()) {
                continue
            }
            if (FRAME.containsMatchIn(line)) {
                entries.add(
                    Entry.Frame(
                        site = sites.first(),
                        functionName = FUNCTION.find(line)?.groupValues?.get(1)
                    )
                )
            } else {
                entries.add(Entry.Reason(sites))
            }
        }
        return entries
    }

    /**
     * The positions the failure's own text carries, outermost reason first:
     * an `error()` prefixes the message with the line that raised it, so a
     * failure caught and re-raised reads `diam_common.lua:2982:
     * hda_common.lua:34: here` — the catch site first, the root cause last.
     *
     * <p>The traceback may carry such a reason too (the runner puts it right
     * under `stack traceback:`); the message is the fallback — the reason often
     * sits only there, while the trace starts with the call frames.
     */
    fun reasonSites(message: String?, trace: String): List<Site> {
        val fromTrace = parse(trace)
            .filterIsInstance<Entry.Reason>()
            .firstOrNull { it.sites.isNotEmpty() }
            ?.sites
        if (fromTrace != null) {
            return fromTrace
        }
        return message?.lineSequence()
            ?.flatMap { sitesOf(it) }
            ?.toList()
            .orEmpty()
    }

    /**
     * The root cause of [message] and [trace]: the deepest position the error
     * names.
     *
     * <p>The error's own text wins when it carries positions — it nests them
     * outermost first, so the last one is where it was raised at first.
     * Otherwise the traceback itself is the answer, and its first frame is the
     * deepest one: the line the error was thrown from.
     */
    fun rootCause(message: String?, trace: String): Site? {
        reasonSites(message, trace).lastOrNull()?.let { return it }
        return parse(trace).filterIsInstance<Entry.Frame>().firstOrNull()?.site
    }

    /**
     * The text after the last `file:line:` of the reason — what the console
     * reported as the error itself (`here` in `diam_common.lua:2982:
     * hda_common.lua:34: here`). The reason line is the unindented one under
     * `stack traceback:` that is not a call frame; a reason the runner glued
     * to the message is the fallback.
     */
    fun reasonText(message: String?, trace: String): String? {
        for (line in trace.lineSequence()) {
            val text = line.trim()
            if (text.isEmpty() || FRAME.containsMatchIn(text)) {
                continue
            }
            val sites = sitesOf(text)
            if (sites.isNotEmpty()) {
                val tail = text.substring(ADDRESS.findAll(text).last().range.last + 1).trim().removePrefix(":").trim()
                if (tail.isNotEmpty()) {
                    return tail
                }
            }
        }
        message?.lineSequence()?.toList()?.asReversed()?.forEach { line ->
            val text = line.trim()
            val sites = sitesOf(text)
            if (sites.isNotEmpty()) {
                val tail = text.substring(ADDRESS.findAll(text).last().range.last + 1).trim().removePrefix(":").trim()
                if (tail.isNotEmpty()) {
                    return tail
                }
            }
        }
        return null
    }

    private fun sitesOf(line: String): List<Site> =
        ADDRESS.findAll(line).mapNotNull { match ->
            val at = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            Site(match.groupValues[1], at)
        }.toList()
}
