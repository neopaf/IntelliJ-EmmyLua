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

package com.tang.intellij.lua.debugger.emmy.value

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.*
import com.intellij.xdebugger.impl.ui.tree.nodes.XValueNodeImpl
import com.tang.intellij.lua.debugger.LuaXBoolPresentation
import com.tang.intellij.lua.debugger.LuaXNumberPresentation
import com.tang.intellij.lua.debugger.LuaXStringPresentation
import com.tang.intellij.lua.debugger.emmy.EmmyDebugStackFrame
import com.tang.intellij.lua.debugger.emmy.LuaValueType
import com.tang.intellij.lua.debugger.emmy.VariableValue
import com.tang.intellij.lua.lang.LuaIcons
import java.util.*

abstract class LuaXValue(val value: VariableValue, internal val frame: EmmyDebugStackFrame) : XValue() {
    companion object {
        fun create(v: VariableValue, frame: EmmyDebugStackFrame): LuaXValue {
            return when(v.valueTypeValue) {
                LuaValueType.TSTRING -> StringXValue(v, frame)
                LuaValueType.TNUMBER -> NumberXValue(v, frame)
                LuaValueType.TBOOLEAN -> BoolXValue(v, frame)
                LuaValueType.TUSERDATA,
                LuaValueType.TTABLE -> TableXValue(v, frame)
                LuaValueType.GROUP -> GroupXValue(v, frame)
                else -> AnyXValue(v, frame)
            }
        }
    }

    val name: String get() {
        return value.nameValue
    }

    var parent: LuaXValue? = null

    /** "Jump to Source" opens the value's own place in the sources: a
     *  function knows its definition (the runner carries it in the snapshot),
     *  and the frame knows how the debug sources name files. */
    override fun computeSourcePosition(xNavigatable: XNavigatable) {
        val file = value.sourceFile ?: return
        if (file.isEmpty() || value.sourceLine <= 0) return
        val position = frame.positionOf(file, value.sourceLine) ?: return
        xNavigatable.setSourcePosition(position)
    }

    /** A value that names a place is read in the state window, not next to
     *  the code: no "values inline" hint is wanted over the declaration of a
     *  function — it only repeats the type of the value. The platform asks
     *  this before it computes the position for a hint ([XValue.computeInlineDebuggerData]
     *  — a hint is only made for [com.intellij.util.ThreeState.UNSURE]), and
     *  the captured values answer [com.intellij.util.ThreeState.NO]. Values of
     *  a live frame keep the platform's own behaviour. */
    override fun computeInlineDebuggerData(callback: XInlineDebuggerDataCallback): com.intellij.util.ThreeState {
        if (value.sourceFile != null) {
            return com.intellij.util.ThreeState.NO
        }
        return super.computeInlineDebuggerData(callback)
    }

    /**
     * Adds the platform's own hyperlink to the row of the value, when the
     * value names a place in the sources (a function of a captured state): the
     * link shows the place the way the runner wrote it (`@file.lua:line`), and
     * a plain click on it opens it — no context menu and no `F4`, the same
     * target "Jump to Source" goes to.
     *
     * <p>The link is the platform's additional hyperlink of a value node
     * ([XValueNodeImpl.addAdditionalHyperlink]): the tree draws it in the row,
     * keeps the hand cursor over it and dispatches the click itself. The plain
     * value text of such a row is emptied (the captured state builds the values
     * that way), so the link is the visible text and not a copy of it.
     */
    protected fun addSourceJumpLink(node: XValueNode) {
        val file = value.sourceFile ?: return
        val line = value.sourceLine
        if (file.isEmpty() || line <= 0) return
        val xNode = node as? XValueNodeImpl ?: return
        if (xNode.hasLinks()) return // the platform keeps one link per row
        xNode.addAdditionalHyperlink(object : XDebuggerTreeNodeHyperlink(
            value.sourceLinkText ?: ("@" + file.substringAfterLast('/').substringAfterLast('\\') + ":" + line)
        ) {
            override fun getLinkTooltip(): String = "Open $file:$line"

            override fun onClick(event: java.awt.event.MouseEvent) {
                val app = ApplicationManager.getApplication()
                // The tree clicks on the EDT; a file lookup is not free, and
                // a missing file is even refreshed into the VFS, so the jump
                // is computed off the EDT and navigated back on it.
                app.executeOnPooledThread {
                    val navigable = frame.positionOf(file, line) ?: return@executeOnPooledThread
                    app.invokeLater {
                        val project = frame.project ?: return@invokeLater
                        if (!project.isDisposed) {
                            navigable.createNavigatable(project).navigate(true)
                        }
                    }
                }
            }
        })
    }
}

private object VariableComparator : Comparator<VariableValue> {
    override fun compare(o1: VariableValue, o2: VariableValue): Int {
        val w1 = if (o1.fake) 0 else 1
        val w2 = if (o2.fake) 0 else 1
        if (w1 != w2)
            return w1.compareTo(w2)
        return o1.nameValue.compareTo(o2.nameValue)
    }
}

class StringXValue(v: VariableValue, frame: EmmyDebugStackFrame) : LuaXValue(v, frame) {
    override fun computePresentation(xValueNode: XValueNode, place: XValuePlace) {
        xValueNode.setPresentation(null, LuaXStringPresentation(value.value), false)
        addSourceJumpLink(xValueNode)
    }
}

class NumberXValue(v: VariableValue, frame: EmmyDebugStackFrame) : LuaXValue(v, frame) {
    override fun computePresentation(xValueNode: XValueNode, place: XValuePlace) {
        xValueNode.setPresentation(null, LuaXNumberPresentation(value.value), false)
        addSourceJumpLink(xValueNode)
    }
}

class BoolXValue(val v: VariableValue, frame: EmmyDebugStackFrame) : LuaXValue(v, frame) {
    override fun computePresentation(xValueNode: XValueNode, place: XValuePlace) {
        xValueNode.setPresentation(null, LuaXBoolPresentation(v.value), false)
        addSourceJumpLink(xValueNode)
    }
}

class AnyXValue(val v: VariableValue, frame: EmmyDebugStackFrame) : LuaXValue(v, frame) {
    override fun computePresentation(xValueNode: XValueNode, place: XValuePlace) {
        xValueNode.setPresentation(null, v.valueTypeName, v.value, false)
        addSourceJumpLink(xValueNode)
    }
}

class GroupXValue(v: VariableValue, frame: EmmyDebugStackFrame) : LuaXValue(v, frame) {
    private val children = mutableListOf<LuaXValue>()

    init {
        value.children?.
                sortedWith(VariableComparator)?.
                forEach {
                    children.add(create(it, frame))
                }
    }

    override fun computePresentation(xValueNode: XValueNode, place: XValuePlace) {
        xValueNode.setPresentation(AllIcons.Nodes.UpLevel, value.valueTypeName, value.value, true)
        addSourceJumpLink(xValueNode)
    }

    override fun computeChildren(node: XCompositeNode) {
        val cl = XValueChildrenList()
        children.forEach {
            it.parent = this
            cl.add(it.name, it)
        }
        node.addChildren(cl, true)
    }
}

class TableXValue(v: VariableValue, frame: EmmyDebugStackFrame) : LuaXValue(v, frame) {

    private val children = mutableListOf<LuaXValue>()

    init {
        value.children?.
                sortedWith(VariableComparator)?.
                forEach {
            children.add(create(it, frame))
        }
    }

    override fun computePresentation(xValueNode: XValueNode, place: XValuePlace) {
        var icon = AllIcons.Json.Object
        if (value.valueTypeName == "C#") {
            icon = LuaIcons.CSHARP
        }
        else if (value.valueTypeName == "C++") {
            icon = LuaIcons.CPP
        }
        xValueNode.setPresentation(icon, value.valueTypeName, value.value, true)
        addSourceJumpLink(xValueNode)
    }

    override fun computeChildren(node: XCompositeNode) {
        val ev = this.frame.evaluator
        if (ev != null) {
            ev.eval(evalExpr, value.cacheId, object : XDebuggerEvaluator.XEvaluationCallback {
                override fun errorOccurred(err: String) {
                    node.setErrorMessage(err)
                }

                override fun evaluated(value: XValue) {
                    if (value is TableXValue) {
                        children.clear()
                        children.addAll(value.children)
                        addChildren(node)
                    }
                    else { // todo: table is nil?
                        node.setErrorMessage("nil")
                    }
                }

            }, 2)
        }
        else {
            // No process to evaluate against: the table came with its items
            // already serialized (a LuaUnit snapshot), so they are the answer.
            addChildren(node)
        }
    }

    private fun addChildren(node: XCompositeNode) {
        val cl = XValueChildrenList()
        children.forEach {
            it.parent = this
            cl.add(it.name, it)
        }
        node.addChildren(cl, true)
    }

    private val evalExpr: String
        get() {
            var name = name
            val properties = ArrayList<String>()
            var parent = this.parent
            while (parent != null) {
                if (!parent.value.fake) {
                    properties.add(name)
                    name = parent.name
                }
                parent = parent.parent
            }

            val sb = StringBuilder(name)
            for (i in properties.indices.reversed()) {
                val parentName = properties[i]
                if (parentName.startsWith("["))
                    sb.append(parentName)
                else
                    sb.append(String.format("[\"%s\"]", parentName))
            }
            return sb.toString()
        }
}