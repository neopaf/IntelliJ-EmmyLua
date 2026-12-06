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

package com.tang.intellij.lua.debugger.luaunit

import com.intellij.openapi.project.Project
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider
import com.tang.intellij.lua.debugger.LuaDebuggerEditorsProvider
import com.tang.intellij.lua.debugger.emmy.EmmyDebugStackFrame
import com.tang.intellij.lua.debugger.emmy.LuaValueType
import com.tang.intellij.lua.debugger.emmy.Stack
import com.tang.intellij.lua.debugger.emmy.VariableValue

/**
 * The debug process behind the snapshot window.
 *
 * <p>Nothing runs: XDebugProcess creates the platform's default debug process
 * handler when [doGetProcessHandler] is not overridden, and every action that
 * would resume or step is a no-op. The window exists to give the platform the
 * Frames and Variables panels it expects.
 */
class LuaUnitSnapshotProcess(
    session: XDebugSession,
    private val onStopped: (LuaUnitSnapshotProcess) -> Unit
) : XDebugProcess(session) {

    override fun getEditorsProvider(): XDebuggerEditorsProvider = LuaDebuggerEditorsProvider()

    /** Nothing to run, step through or evaluate: the toolbar keeps only the
     *  actions that still make sense (stop and the jump to the shown frame). */
    override fun registerAdditionalActions(
        leftToolbar: com.intellij.openapi.actionSystem.DefaultActionGroup,
        topToolbar: com.intellij.openapi.actionSystem.DefaultActionGroup,
        settings: com.intellij.openapi.actionSystem.DefaultActionGroup
    ) {
        topToolbar.add(
            com.tang.intellij.lua.debugger.luaunit.LuaUnitSnapshots
                .getInstance(session.project).debugAction
        )
        // The toolbar may hold its own instances of the platform actions: an
        // id-based walk removes them wherever they sit, nested groups included.
        strip(topToolbar)
        strip(leftToolbar)
        strip(settings)
    }

    private fun strip(group: com.intellij.openapi.actionSystem.DefaultActionGroup) {
        val manager = com.intellij.openapi.actionSystem.ActionManager.getInstance()
        for (child in group.childActionsOrStubs.toList()) {
            if (manager.getId(child) in IMPOSSIBLE_ACTIONS) {
                group.remove(child)
            } else if (child is com.intellij.openapi.actionSystem.DefaultActionGroup) {
                strip(child)
            }
        }
    }

    /**
     * The console of the state window repeats the output of the run: the
     * platform builds the console of a debug tab from this method, and the
     * log of the run is what explains the state of the failed case.
     */
    override fun createConsole(): com.intellij.execution.ui.ExecutionConsole {
        // The content is filled when a case is shown ([LuaUnitSnapshots.fillConsole]):
        // the tab is reused, and every click reprints the console for its case.
        val view = com.intellij.execution.impl.ConsoleViewImpl(session.project, false)
        // The case output carries `file:line` references: the same filter the
        // run's console uses turns them into links that open the file.
        view.addMessageFilter(LuaUnitConsoleFilter(session.project))
        return view
    }

    // The window is a stopped state: there is nothing to run or stop.
    override fun checkCanPerformCommands(): Boolean = false

    override fun checkCanInitBreakpoints(): Boolean = false

    companion object {
        /** The debugger actions a captured state cannot serve. */
        private val IMPOSSIBLE_ACTIONS = listOf(
            com.intellij.xdebugger.impl.actions.XDebuggerActions.RESUME,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.PAUSE,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.STEP_OVER,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.STEP_INTO,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.SMART_STEP_INTO,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.FORCE_STEP_INTO,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.STEP_OUT,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.RUN_TO_CURSOR,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.FORCE_RUN_TO_CURSOR,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.MUTE_BREAKPOINTS,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.VIEW_BREAKPOINTS,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.EVALUATE_EXPRESSION,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.QUICK_EVALUATE_EXPRESSION,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.FOCUS_ON_BREAKPOINT,
            com.intellij.xdebugger.impl.actions.XDebuggerActions.FOCUS_ON_FINISH,
            // The run content's own actions: the window is a stopped state,
            // there is nothing to rerun and no process to stop.
            "Rerun",
            "Restart",
            "Stop"
        )
    }

    override fun sessionInitialized() {
        super.sessionInitialized()
        session.setPauseActionSupported(false)
    }

    /** Stops the session as "Stop" of the toolbar would, after the state is shown. */
    fun autoStop() {
        session.stop()
    }

    override fun stop() {
        onStopped(this)
    }

}

/**
 * The captured state as the frames of the Emmy debugger.
 *
 * <p>A snapshot is the same data the live debugger receives from its backend
 * (file, line, function, locals and upvalues), so it is converted to the very
 * [Stack] and [VariableValue] structures the Emmy frames and values are built
 * from: the Frames and Variables panels, the presentation of every Lua type and
 * the stack filter are the debugger's own, not a copy of them.
 *
 * <p>The frames carry no process: a snapshot is read from memory, and there is
 * nothing to evaluate (see [com.tang.intellij.lua.debugger.emmy.value.TableXValue],
 * which shows the serialized children then).
 */
internal object LuaUnitSnapshotFrames {

    /**
     * The frames of the failure, with the globals as the last one.
     *
     * <p>[fallbackName] names the innermost frame when the runner could not: a
     * case whose function has no name of its own (a generated case, a callback
     * of a table) is still the test the reader clicked, and its name is better
     * than "<anonymous>".
     */
    fun of(
        project: Project,
        snapshot: LuaUnitSnapshot,
        fallbackName: String,
        declaration: Pair<String, Int>? = null
    ): List<EmmyDebugStackFrame> {
        val tables = snapshot.tables
        val frames = ArrayList<EmmyDebugStackFrame>(snapshot.frames.size + 1)
        snapshot.frames.forEach { frame ->
            // A frame without a name of its own (a helper the case calls, a
            // callback of the data generator) is still part of the clicked
            // case: the case's own name says which test the reader looks at.
            val name = frame.function.ifEmpty { fallbackName }
            frames.add(EmmyDebugStackFrame(stackOf(frame, name, tables), null, project))
        }
        // The case and the globals it ran with: one frame. A click on it
        // opens the case's declaration, and the variables below it are the
        // globals of the run.
        val test = snapshot.test
        if (test != null || snapshot.globals.isNotEmpty()) {
            val file = test?.file?.ifEmpty { declaration?.first.orEmpty() }
                ?: declaration?.first.orEmpty()
            val line = when {
                test != null && test.line > 0 -> test.line
                else -> declaration?.second ?: 0
            }
            frames.add(
                EmmyDebugStackFrame(
                    Stack(
                        file = file,
                        line = line,
                        functionName = "Test Globals",
                        level = 0,
                        localVariables = snapshot.globals.map { variable(it.name, it.value, tables) },
                        upvalueVariables = emptyList()
                    ),
                    null,
                    project
                )
            )
        }
        return frames
    }

    private fun stackOf(
        frame: LuaUnitSnapshot.Frame,
        name: String,
        tables: Map<Int, LuaUnitSnapshot.Value.Table>
    ) = Stack(
        file = frame.file,
        line = frame.line,
        functionName = name.ifEmpty { "<anonymous>" },
        level = 0,
        localVariables = frame.locals.map { variable(it.name, it.value, tables) },
        upvalueVariables = frame.upvalues.map { variable(it.name, it.value, tables) }
    )

    private fun variable(
        name: LuaUnitSnapshot.Value,
        value: LuaUnitSnapshot.Value,
        tables: Map<Int, LuaUnitSnapshot.Value.Table>,
        seen: Set<Int> = emptySet(),
        depth: Int = 0
    ): VariableValue {
        // A function knows where its text is: the value carries the place,
        // so the "Jump to Source" of the tree can open it. The source text
        // (`@file:line`) is the row's link instead of a plain text (see
        // [com.tang.intellij.lua.debugger.emmy.value.LuaXValue.addSourceJumpLink]),
        // so the value text is emptied here and the runner's own text is
        // passed to the link as it is.
        val function = value as? LuaUnitSnapshot.Value.Function
        return VariableValue(
            name = nameText(name),
            nameType = nameType(name),
            value = valueText(value, tables),
            valueType = valueType(value),
            valueTypeName = typeName(value),
            cacheId = 0,
            children = childrenOf(value, tables, seen, depth),
            sourceFile = function?.file?.ifEmpty { null },
            sourceLine = function?.line ?: 0,
            sourceLinkText = function
                ?.takeIf { it.file.isNotEmpty() && it.line > 0 }
                ?.text?.ifEmpty { null }
        )
    }

    /** `VariableValue` puts the brackets around a non-string key by itself. A
     *  key may be any value (a global's key, an entry of a table): the kinds
     *  that have a readable form are shown by it, not as a generic `<key>` —
     *  a function by its source (`@file.lua:line`, the same text its value
     *  shows), a table by its size, and a cut value by the mark of the cut. */
    private fun nameText(name: LuaUnitSnapshot.Value): String = when (name) {
        is LuaUnitSnapshot.Value.Str -> name.value
        is LuaUnitSnapshot.Value.Num -> name.text
        is LuaUnitSnapshot.Value.Bool -> name.value.toString()
        LuaUnitSnapshot.Value.Nil -> "nil"
        is LuaUnitSnapshot.Value.Function -> name.text.ifEmpty { "<function>" }
        is LuaUnitSnapshot.Value.Table -> "{${name.count} items}"
        is LuaUnitSnapshot.Value.Ref -> "(table#${name.id})"
        LuaUnitSnapshot.Value.Truncated -> "<truncated>"
        else -> "<key>"
    }

    private fun nameType(name: LuaUnitSnapshot.Value): Int = when (name) {
        is LuaUnitSnapshot.Value.Str -> LuaValueType.TSTRING.ordinal
        is LuaUnitSnapshot.Value.Num -> LuaValueType.TNUMBER.ordinal
        is LuaUnitSnapshot.Value.Bool -> LuaValueType.TBOOLEAN.ordinal
        LuaUnitSnapshot.Value.Nil -> LuaValueType.TNIL.ordinal
        else -> LuaValueType.TSTRING.ordinal
    }

    private fun childrenOf(
        value: LuaUnitSnapshot.Value,
        tables: Map<Int, LuaUnitSnapshot.Value.Table>,
        seen: Set<Int>,
        depth: Int
    ): List<VariableValue>? {
        if (depth >= MAX_DEPTH) {
            return null
        }
        return when (value) {
            is LuaUnitSnapshot.Value.Table -> {
                if (value.id in seen) {
                    return null
                }
                val path = seen + value.id
                value.items.map { variable(it.key, it.value, tables, path, depth + 1) }
            }
            // A table already written earlier: its entries are known, and a
            // reference must be openable, not a dead end. A reference back to
            // a table on this path is left closed: the tree must stay finite.
            is LuaUnitSnapshot.Value.Ref -> {
                val table = tables[value.id]
                if (table == null || value.id in seen) {
                    null
                } else {
                    val path = seen + value.id
                    table.items.map { variable(it.key, it.value, tables, path, depth + 1) }
                }
            }
            else -> null
        }
    }

    private fun valueType(value: LuaUnitSnapshot.Value): Int = when (value) {
        is LuaUnitSnapshot.Value.Nil -> LuaValueType.TNIL.ordinal
        is LuaUnitSnapshot.Value.Bool -> LuaValueType.TBOOLEAN.ordinal
        is LuaUnitSnapshot.Value.Num -> LuaValueType.TNUMBER.ordinal
        is LuaUnitSnapshot.Value.Str -> LuaValueType.TSTRING.ordinal
        is LuaUnitSnapshot.Value.Table -> LuaValueType.TTABLE.ordinal
        is LuaUnitSnapshot.Value.Ref -> LuaValueType.TTABLE.ordinal
        is LuaUnitSnapshot.Value.Function -> LuaValueType.TFUNCTION.ordinal
        // Nothing to expand and no evaluator to ask: the debugger's own
        // "one line value" (AnyXValue) is what such a value is.
        else -> LuaValueType.TTHREAD.ordinal
    }

    private fun typeName(value: LuaUnitSnapshot.Value): String = when (value) {
        is LuaUnitSnapshot.Value.Nil -> "nil"
        is LuaUnitSnapshot.Value.Bool -> "boolean"
        is LuaUnitSnapshot.Value.Num -> "number"
        is LuaUnitSnapshot.Value.Str -> "string"
        is LuaUnitSnapshot.Value.Table -> "table"
        is LuaUnitSnapshot.Value.Ref -> "table"
        is LuaUnitSnapshot.Value.Function -> "function"
        is LuaUnitSnapshot.Value.Other -> value.kind
        else -> "value"
    }

    /** How deep the values are built eagerly: the rest is opened on demand. */
    private const val MAX_DEPTH = 8

    private fun valueText(
        value: LuaUnitSnapshot.Value,
        tables: Map<Int, LuaUnitSnapshot.Value.Table>
    ): String = when (value) {
        is LuaUnitSnapshot.Value.Nil -> "nil"
        is LuaUnitSnapshot.Value.Bool -> value.value.toString()
        is LuaUnitSnapshot.Value.Num -> value.text
        is LuaUnitSnapshot.Value.Str -> buildString {
            append(value.value)
            if (value.truncated) {
                append('…')
            }
            if (value.length > value.value.length) {
                append(" (").append(value.length).append(" chars)")
            }
        }
        is LuaUnitSnapshot.Value.Table -> buildString {
            append('{').append(value.count).append(" items")
            if (value.truncated) {
                append(", truncated")
            }
            append('}')
        }
        is LuaUnitSnapshot.Value.Ref -> {
            val table = tables[value.id]
            if (table == null) {
                "(reference table#${value.id})"
            } else {
                "{${table.count} items}"
            }
        }
        // A function with a place is a link row: its source text is the
        // link, so the plain value carries nothing (see [variable] above).
        is LuaUnitSnapshot.Value.Function ->
            if (value.file.isNotEmpty() && value.line > 0) {
                ""
            } else {
                value.text.ifEmpty { "function" }
            }
        LuaUnitSnapshot.Value.Truncated -> "<truncated>"
        else -> ""
    }
}
