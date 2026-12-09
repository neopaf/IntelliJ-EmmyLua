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

package com.tang.intellij.lua.debugger.luaunit.console

import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerTestTreeView
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.IdeActions
import com.tang.intellij.lua.debugger.luaunit.console.LuaUnitCopyTestNameAction
import com.tang.intellij.lua.debugger.luaunit.console.LuaUnitTestConsole

/**
 * The platform's Copy, with a node of a LuaUnit tests tree in front: `$Copy`
 * puts the node's own text on the clipboard (see [LuaUnitCopyTestNameAction])
 * and delegates to the original action everywhere else.
 *
 * <p>The key is the platform's own: nothing is bound to the tree, so a
 * remapping of Copy in Settings | Keymap works, and no component-level binding
 * can be lost when the view rebuilds its component.
 */
object LuaUnitCopyOverride {

    /** Wraps the platform's Copy once per application. */
    fun install() {
        val manager = ActionManager.getInstance()
        val original = manager.getAction(IdeActions.ACTION_COPY) ?: return
        if (original !is CopyWrapper) {
            manager.replaceAction(IdeActions.ACTION_COPY, CopyWrapper(original))
        }
    }

    /** The Copy action: a LuaUnit test node copies its text, the rest is the platform's. */
    private class CopyWrapper(private val original: AnAction) : AnAction() {

        init {
            templatePresentation.copyFrom(original.templatePresentation)
        }

        // The selection is a Swing state: it is read on the EDT.
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            original.update(e)
            if (proxyOf(e) != null) {
                // A group node has no location URL, so the platform's own
                // Copy is disabled there; this action can still copy its name.
                e.presentation.setEnabledAndVisible(true)
            }
        }

        override fun actionPerformed(e: AnActionEvent) {
            val proxy = proxyOf(e)
            if (proxy != null) {
                LuaUnitCopyTestNameAction.copyToClipboard(proxy)
                return
            }
            original.actionPerformed(e)
        }

        /** The selected node of a LuaUnit tree, if the context is one. */
        private fun proxyOf(e: AnActionEvent): SMTestProxy? {
            val tree = SMTRunnerTestTreeView.SM_TEST_RUNNER_VIEW.getData(e.dataContext) ?: return null
            if (LuaUnitTestConsole.consoleFor(tree) == null) {
                return null
            }
            return tree.selectedTest as? SMTestProxy
        }
    }
}
