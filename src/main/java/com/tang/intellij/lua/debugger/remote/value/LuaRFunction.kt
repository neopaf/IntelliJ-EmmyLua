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

import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.tang.intellij.lua.debugger.LuaFunctionSource
import com.tang.intellij.lua.debugger.LuaSourceLink
import com.tang.intellij.lua.lang.LuaIcons
import org.luaj.vm2.LuaValue

/**
 *
 * Created by tangzx on 2017/4/16.
 */
class LuaRFunction(name: String) : LuaRValue(name) {
    private var type = "function"
    private lateinit var data: String

    override fun parse(data: LuaValue, desc: String) {
        this.data = desc
    }

    override fun computePresentation(xValueNode: XValueNode, xValuePlace: XValuePlace) {
        // mobdebug sends a function's place the way the state window's runner
        // does (`file.lua:12` without the `@` marker, `native` for a C
        // function), so the row is built the same way in both windows: the
        // place is a link a plain click opens.
        val source = LuaFunctionSource.parse(data)
        var linked = false
        val file = source.file
        if (file != null && source.line > 0) {
            val text = LuaFunctionSource.display(session.project, file, source.line)
            linked = LuaSourceLink(text, session.project) { path, line ->
                LuaSourceLink.positionOf(session.project, path, line)
            }.addTo(xValueNode, file, source.line)
        }
        xValueNode.setPresentation(LuaIcons.LOCAL_FUNCTION, type, if (linked) "" else source.text, false)
    }
}
