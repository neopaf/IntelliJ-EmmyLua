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

package com.tang.intellij.lua.debugger.emmy

import com.intellij.openapi.project.Project
import com.intellij.ui.ColoredTextContainer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValueChildrenList
import com.tang.intellij.lua.debugger.LuaSourceLink
import com.tang.intellij.lua.debugger.emmy.value.LuaXValue

/**
 * @param process the live Emmy process of the frame, or null for a frame that
 * comes from a captured state (a LuaUnit snapshot): such a frame has nothing
 * to step or evaluate, only the values that were serialized with it.
 * @param project the project the frame's file is opened in; it defaults to the
 * process's own, and is given explicitly when there is no process.
 */
class EmmyDebugStackFrame @JvmOverloads constructor(
    val data: Stack,
    val process: EmmyDebugProcessBase?,
    /** The project the frame's file is opened in; it defaults to the
     *  process's own, and is given explicitly when there is no process (a
     *  LuaUnit snapshot). Read by the values of the frame: their source links
     *  navigate in this project. */
    val project: Project? = process?.session?.project,
    /** True for the frame of a captured state that holds the globals of the
     *  run, not a Lua function: its values are declared anywhere in the
     *  project, so their place is looked up as a global's (see
     *  [com.tang.intellij.lua.debugger.LuaVariableDeclarations]). */
    val globals: Boolean = false
) : XStackFrame() {
    private val values = XValueChildrenList()
    private var evaluator: EmmyEvaluator? = null
    /** The position once it is known: a miss is not remembered — a file that
     *  is not in the VFS yet (a run that never opened it) becomes available
     *  after a refresh, and the next click must find it. */
    @Volatile
    private var knownPosition: XSourcePosition? = null

    private fun computeSourcePosition(): XSourcePosition? {
        return positionOf(data.file, data.line)
    }

    /** The position of [line] (1-based, the way Lua reports it) in [path],
     *  or null when the IDE does not have the file.
     *
     *  <p>The place is resolved by [LuaSourceLink.positionOf] — the same
     *  resolution the mobdebug debugger uses, so both debuggers open a place
     *  alike. */
    fun positionOf(path: String, line: Int): XSourcePosition? {
        return LuaSourceLink.positionOf(project, path, line)
    }

    init {
        data.localVariables.forEach {
            addValue(LuaXValue.create(it, this))
        }
        data.upvalueVariables.forEach {
            addValue(LuaXValue.create(it, this))
        }
    }

    override fun getEvaluator(): EmmyEvaluator? {
        // A captured state has no process to ask: without it there is no
        // evaluation, and the variables are the serialized ones.
        val process = process ?: return null
        if (evaluator == null)
            evaluator = EmmyEvaluator(this, process)
        return evaluator
    }

    override fun customizePresentation(component: ColoredTextContainer) {
        if (data.file.isEmpty()) {
            // A frame of a captured state that belongs to no file (the
            // globals of a LuaUnit snapshot).
            component.append(data.functionName, SimpleTextAttributes.REGULAR_ATTRIBUTES)
            return
        }
        if (process == null) {
            // A captured frame: the reader looks for the function name, so it
            // goes first and the file is only a short hint (a full absolute
            // path would push the name out of the narrow Frames list).
            val name = data.functionName.ifEmpty { "<anonymous>" }
            val file = data.file.substringAfterLast('/').substringAfterLast('\\')
            component.append(name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
            component.append("  $file:${data.line}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            return
        }
        component.append("${data.file}:${data.functionName}:${data.line}", SimpleTextAttributes.REGULAR_ATTRIBUTES)
    }

    private fun addValue(node: LuaXValue) {
        values.add(node.name, node)
    }

    override fun computeChildren(node: XCompositeNode) {
        node.addChildren(values, true)
    }

    override fun getSourcePosition(): XSourcePosition? {
        knownPosition?.let { return it }
        val position = computeSourcePosition() ?: return null
        knownPosition = position
        return position
    }
}