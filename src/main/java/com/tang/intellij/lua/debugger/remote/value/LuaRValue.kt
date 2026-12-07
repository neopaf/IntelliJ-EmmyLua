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

package com.tang.intellij.lua.debugger.remote.value

import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.frame.XNamedValue
import com.intellij.xdebugger.frame.XNavigatable
import com.tang.intellij.lua.debugger.LuaVariableDeclarations
import org.luaj.vm2.LuaValue

/**
 * remote value
 * Created by tangzx on 2017/4/16.
 */
abstract class LuaRValue(name: String) : XNamedValue(name) {

    protected lateinit var session: XDebugSession

    protected abstract fun parse(data: LuaValue, desc: String)

    var parent: LuaRValue? = null

    /**
     * The place the value is declared at: the platform asks for it to show the
     * value next to the code ("values inline") and to open it by `F4`.
     *
     * <p>A live value names no place of its own (unlike a function, whose text
     * is its definition), so the declarations visible from the line the frame
     * stopped at are searched for the value's name — by
     * [LuaVariableDeclarations], the same lookup the state window's values use.
     */
    override fun computeSourcePosition(xNavigable: XNavigatable) {
        val position = session.currentPosition ?: return
        val declaration = LuaVariableDeclarations.localPositionOf(
            session.project,
            position.file.path,
            position.line + 1,
            name
        ) ?: return
        xNavigable.setSourcePosition(declaration)
    }

    companion object {

        /** The key the bundled mobdebug marks a function of an evaluated table
         *  with: it is the way such a function carries where it is defined,
         *  which a Lua value itself cannot tell (see `FUNCTION_SOURCE_KEY` of
         *  `mobdebug.lua`). The value under it is the function's source. */
        private const val FUNCTION_SOURCE_KEY = "_emmy_function_source"

        fun create(name: String, data: LuaValue, desc: String, session: XDebugSession): LuaRValue {
            var describe = desc
            // A function of a table comes as a marker table, not as a function:
            // it is the function itself, with its source under the key.
            val marked = if (data.istable()) data.get(FUNCTION_SOURCE_KEY) else LuaValue.NIL
            val value: LuaRValue = when {
                marked.isstring() -> {
                    describe = marked.tojstring()
                    LuaRFunction(name)
                }
                data.istable() -> LuaRTable(name)
                data.isfunction() -> LuaRFunction(name)
                data.isnil() -> {
                    describe = "nil"
                    LuaRPrimitive(name)
                }
                else -> LuaRPrimitive(name)
            }

            value.session = session
            value.parse(data, describe)
            return value
        }
    }
}
