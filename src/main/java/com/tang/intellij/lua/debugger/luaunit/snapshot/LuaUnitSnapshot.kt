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

package com.tang.intellij.lua.debugger.luaunit.snapshot

import com.tang.intellij.lua.debugger.LuaFunctionSource
import com.tang.intellij.lua.debugger.luaunit.protocol.LuaUnitJson

/**
 * The Lua state at the moment a case failed, as the runner serialized it
 * (`emmylua_luaunit.lua`, the snapshot section).
 *
 * <p>The snapshot is taken eagerly, in the error handler, because by the time
 * the reader clicks the failed case the process is long gone. Everything a
 * table holds is bounded: a value cut by a limit is marked, not silently
 * dropped. A repeated table is a [Value.Ref] to the first copy of it, so a
 * cycle is a reference and not an endless tree.
 */
class LuaUnitSnapshot(
    val caseName: String,
    val frames: List<Frame>,
    val globals: List<Variable>,
    val truncated: Boolean,
    /** Every table written, by its id: what a [Value.Ref] points at. */
    val tables: Map<Int, Value.Table>,
    /** What the case is: its function, its data row's id and description. */
    val test: TestDefinition?
) {

    /** The definition of the failed case, as the runner saw it. */
    class TestDefinition(
        val function: String,
        val id: String,
        val desc: String,
        /** Where the case is declared: the line a click on the "test" frame opens. */
        val file: String,
        val line: Int
    )

    /** One Lua stack frame: the failing function and the ones above it. */
    class Frame(
        val file: String,
        val line: Int,
        /** The name `debug.getinfo` reported, empty for an anonymous one. */
        val function: String,
        val locals: List<Variable>,
        val upvalues: List<Variable>
    )

    /** A named value: a local, an upvalue or a global. */
    class Variable(val name: Value, val value: Value)

    /** An entry of a table: the key and the value it maps to. */
    class Item(val key: Value, val value: Value)

    sealed class Value {
        /** A value of a kind the reader does not know. */
        object Unknown : Value()

        object Nil : Value()

        /** A value whose part was cut by the snapshot's size limit. */
        object Truncated : Value()

        data class Bool(val value: Boolean) : Value()

        /** The number as the runner wrote it: `1`, `1.5`, `-2`. */
        data class Num(val text: String) : Value()

        data class Str(val value: String, val length: Int, val truncated: Boolean) : Value()

        data class Table(
            val id: Int,
            val items: List<Item>,
            /** The real number of entries, possibly more than [items]. */
            val count: Int,
            val truncated: Boolean
        ) : Value()

        /** A table already written: [id] of the node in [tables]. */
        data class Ref(val id: Int) : Value()

        /**
         * A function: [text] is its source the way it is shown — `file:line`
         * for a chunk of a file (the runner's `@` marker is dropped by
         * [LuaFunctionSource]), a `=name` chunk from `load`, `native` for a C
         * function, or empty; [file]/[line] are where its text is defined,
         * when the source names a file chunk: what a click on the value in
         * the state window jumps to.
         */
        data class Function(val text: String, val file: String, val line: Int) : Value()

        /** userdata, thread: named by type only. */
        data class Other(val kind: String) : Value()
    }

    companion object {

        /**
         * The snapshot of [json], or null when it is not a valid one.
         *
         * <p>The runner names a frame file the way Lua loaded it (`@tests/
         * x.lua` for a file started by a relative name), while the IDE opens
         * files by absolute paths: a relative name is resolved against
         * [baseDir] here, once, so the debug view never has to look a file up
         * in the index to draw a frame.
         */
        fun parse(json: String, baseDir: String? = null): LuaUnitSnapshot? {
            val root = LuaUnitJson.parse(json) as? LuaUnitJson.Value.Obj ?: return null
            val rootFields = root.fields
            val tables = LinkedHashMap<Int, Value.Table>()
            val frames = (rootFields["frames"] as? LuaUnitJson.Value.Arr)
                ?.items?.mapNotNull { frame(it, tables, baseDir) }
                .orEmpty()
            val globals = (rootFields["globals"] as? LuaUnitJson.Value.Arr)
                ?.items?.mapNotNull { variable(it, tables, baseDir) }
                .orEmpty()
            val test = (rootFields["test"] as? LuaUnitJson.Value.Obj)?.fields?.let { fields ->
                TestDefinition(
                    function = (fields["function"] as? LuaUnitJson.Value.Str)?.value.orEmpty(),
                    id = (fields["id"] as? LuaUnitJson.Value.Str)?.value.orEmpty(),
                    desc = (fields["desc"] as? LuaUnitJson.Value.Str)?.value.orEmpty(),
                    file = absolute((fields["file"] as? LuaUnitJson.Value.Str)?.value.orEmpty(), baseDir),
                    line = number(fields["line"])
                )
            }
            return LuaUnitSnapshot(
                caseName = (rootFields["name"] as? LuaUnitJson.Value.Str)?.value.orEmpty(),
                frames = frames,
                globals = globals,
                truncated = (rootFields["truncated"] as? LuaUnitJson.Value.Bool)?.value == true,
                tables = tables,
                test = test
            )
        }

        private fun frame(
            node: LuaUnitJson.Value,
            tables: MutableMap<Int, Value.Table>,
            baseDir: String?
        ): Frame? {
            val fields = (node as? LuaUnitJson.Value.Obj)?.fields ?: return null
            return Frame(
                file = absolute((fields["file"] as? LuaUnitJson.Value.Str)?.value.orEmpty(), baseDir),
                line = number(fields["line"]),
                function = (fields["name"] as? LuaUnitJson.Value.Str)?.value.orEmpty(),
                locals = (fields["locals"] as? LuaUnitJson.Value.Arr)
                    ?.items?.mapNotNull { variable(it, tables, baseDir) }.orEmpty(),
                upvalues = (fields["upvalues"] as? LuaUnitJson.Value.Arr)
                    ?.items?.mapNotNull { variable(it, tables, baseDir) }.orEmpty()
            )
        }

        private fun variable(
            node: LuaUnitJson.Value,
            tables: MutableMap<Int, Value.Table>,
            baseDir: String?
        ): Variable? {
            val fields = (node as? LuaUnitJson.Value.Obj)?.fields ?: return null
            return Variable(
                name = variableName(fields["name"], tables, baseDir),
                value = value(fields["value"], tables, baseDir)
            )
        }

        private fun value(
            node: LuaUnitJson.Value?,
            tables: MutableMap<Int, Value.Table>,
            baseDir: String?
        ): Value {
            val fields = (node as? LuaUnitJson.Value.Obj)?.fields ?: return Value.Unknown
            return when ((fields["kind"] as? LuaUnitJson.Value.Str)?.value) {
                "nil" -> Value.Nil
                "truncated" -> Value.Truncated
                "boolean" -> Value.Bool((fields["value"] as? LuaUnitJson.Value.Bool)?.value == true)
                "number" -> Value.Num((fields["value"] as? LuaUnitJson.Value.Str)?.value.orEmpty())
                "string" -> Value.Str(
                    value = (fields["value"] as? LuaUnitJson.Value.Str)?.value.orEmpty(),
                    length = number(fields["length"]),
                    truncated = (fields["truncated"] as? LuaUnitJson.Value.Bool)?.value == true
                )
                "ref" -> Value.Ref(number(fields["id"]))
                "function" -> functionOf((fields["source"] as? LuaUnitJson.Value.Str)?.value.orEmpty(), baseDir)
                "table" -> {
                    val id = number(fields["id"])
                    val items = (fields["items"] as? LuaUnitJson.Value.Arr)
                        ?.items?.mapNotNull { item ->
                            val pair = (item as? LuaUnitJson.Value.Obj)?.fields ?: return@mapNotNull null
                            Item(value(pair["key"], tables, baseDir), value(pair["value"], tables, baseDir))
                        }.orEmpty()
                    val table = Value.Table(
                        id = id,
                        items = items,
                        count = number(fields["count"]),
                        truncated = (fields["truncated"] as? LuaUnitJson.Value.Bool)?.value == true
                    )
                    if (id >= 0) {
                        tables[id] = table
                    }
                    table
                }
                else -> Value.Other((fields["kind"] as? LuaUnitJson.Value.Str)?.value.orEmpty())
            }
        }

        /**
         * The name of a variable: a local's name is a plain JSON string (the
         * runner writes it that way), a global's key is a value object (a key
         * of the global table may be anything). Both become one [Value].
         */
        private fun variableName(
            node: LuaUnitJson.Value?,
            tables: MutableMap<Int, Value.Table>,
            baseDir: String?
        ): Value = when (node) {
            is LuaUnitJson.Value.Str -> Value.Str(node.value, node.value.length, false)
            is LuaUnitJson.Value.Num -> Value.Num(node.text)
            is LuaUnitJson.Value.Bool -> Value.Bool(node.value)
            is LuaUnitJson.Value.Obj -> value(node, tables, baseDir)
            else -> Value.Unknown
        }

        /**
         * A function's source, as `debug.getinfo` wrote it: `@file:line` for
         * a chunk loaded from a file, `=string` for a `load`ed one, empty when
         * unknown. The text is read by [LuaFunctionSource] — the same reader
         * the mobdebug debugger uses — so both windows show the place alike:
         * no `@` marker, `native` for a C function. Only a file chunk names a
         * place worth jumping to.
         */
        private fun functionOf(source: String, baseDir: String?): Value.Function {
            val parsed = LuaFunctionSource.parse(source)
            return Value.Function(parsed.text, absolute(parsed.file ?: "", baseDir), parsed.line)
        }

        /** [file] as an absolute path, resolved against [baseDir] when relative. */
        private fun absolute(file: String, baseDir: String?): String {
            if (file.isEmpty() || baseDir.isNullOrEmpty() || java.io.File(file).isAbsolute) {
                return file
            }
            return java.io.File(baseDir, file).absolutePath
        }

        /** A number the runner writes as a JSON number (not as a string). */
        private fun number(node: LuaUnitJson.Value?): Int = when (node) {
            is LuaUnitJson.Value.Num -> node.text.toIntOrNull() ?: -1
            is LuaUnitJson.Value.Str -> node.value.toIntOrNull() ?: -1
            else -> -1
        }
    }
}
