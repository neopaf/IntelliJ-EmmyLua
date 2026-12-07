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
        private val LOG = com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit")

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
     * Sets the presentation of the value and, when the value names a place in
     * the sources (a function of a captured state), makes the place a link of
     * the row: the platform's additional hyperlink is drawn in the line and a
     * plain click opens it — no context menu and no `F4`, the same target
     * "Jump to Source" goes to.
     *
     * <p>The link is added **before** the presentation: the 2026 platform
     * refreshes a node from its presentation call, and a link added after it
     * would not reach the node. When the row cannot carry a link — the node is
     * not a platform value node, or the row already has a link of its own —
     * the place stays the plain text of the value, so it is never lost.
     */
    protected fun present(
        node: XValueNode,
        icon: javax.swing.Icon?,
        typeName: String,
        text: String,
        hasChildren: Boolean
    ) {
        var linked = false
        val file = value.sourceFile
        val line = value.sourceLine
        if (!file.isNullOrEmpty() && line > 0) {
            linked = addHyperlink(node, sourceLink(file, line))
            if (!linked) {
                LOG.info("state link: ${node.javaClass.name} takes no second link")
            }
        }
        node.setPresentation(icon, typeName, if (linked) "" else text, hasChildren)
    }

    /**
     * Adds [link] to the row of [node], when the row can take one.
     *
     * <p>A value node of the tree takes it directly ([XValueNodeImpl]) and the
     * tree draws and dispatches the link itself. The 2026 platform instead
     * builds a row from a presentation bridge: a node that only implements the
     * value node interface and talks to the frontend over RPC
     * (`XValuePresentationBridgeKt$computePresentation$…$valueNode…`). That
     * bridge carries the link through its own `addAdditionalHyperlink`, a
     * method its interface gained after 2025.3: it is called as the node's own
     * method, since the plugin is compiled against the older interface.
     */
    private fun addHyperlink(node: XValueNode, link: XDebuggerTreeNodeHyperlink): Boolean {
        val impl = node as? XValueNodeImpl
        if (impl != null) {
            // the platform keeps one link per row
            if (impl.hasLinks()) return false
            impl.addAdditionalHyperlink(link)
            return true
        }
        val method = node.javaClass.methods.firstOrNull {
            it.name == "addAdditionalHyperlink" && it.parameterCount == 1
        } ?: return false
        return runCatching {
            method.invoke(node, link)
        }.onFailure {
            LOG.info("state link: ${it.javaClass.simpleName}: ${it.message}")
        }.isSuccess
    }

    /** The row link of [file]:[line]: the platform's additional hyperlink that
     *  opens the place on a plain click. */
    private fun sourceLink(file: String, line: Int): XDebuggerTreeNodeHyperlink =
        object : XDebuggerTreeNodeHyperlink(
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
    }
}

class NumberXValue(v: VariableValue, frame: EmmyDebugStackFrame) : LuaXValue(v, frame) {
    override fun computePresentation(xValueNode: XValueNode, place: XValuePlace) {
        xValueNode.setPresentation(null, LuaXNumberPresentation(value.value), false)
    }
}

class BoolXValue(val v: VariableValue, frame: EmmyDebugStackFrame) : LuaXValue(v, frame) {
    override fun computePresentation(xValueNode: XValueNode, place: XValuePlace) {
        xValueNode.setPresentation(null, LuaXBoolPresentation(v.value), false)
    }
}

class AnyXValue(val v: VariableValue, frame: EmmyDebugStackFrame) : LuaXValue(v, frame) {
    override fun computePresentation(xValueNode: XValueNode, place: XValuePlace) {
        present(xValueNode, null, v.valueTypeName, v.value, false)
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