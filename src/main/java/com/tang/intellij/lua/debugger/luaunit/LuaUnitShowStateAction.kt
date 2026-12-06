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

import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerTestTreeView
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent

/**
 * "Show State at Failure": opens the captured state of the selected test in
 * the debug window, from the tree's context menu and from `F4`.
 *
 * <p>A single click on a case already opens its file at the failure line; the
 * key and the menu entry are for the other half of the answer — the state the
 * case had when it failed.
 */
class LuaUnitShowStateAction : AnAction(
    "Show State at Failure",
    "Open the Lua state the selected test had at the moment of the failure",
    AllIcons.Actions.StartDebugger
) {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabledAndVisible = selectedKey(event) != null
    }

    override fun actionPerformed(event: AnActionEvent) {
        val tree = tree(event)
        com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit").info(
            "show state: tree=${tree != null} key=${selectedKey(event)}"
        )
        if (tree == null) {
            return
        }
        val proxy = tree.selectedTest as? com.intellij.execution.testframework.sm.runner.SMTestProxy
            ?: return
        LuaUnitTestConsole.consoleFor(tree)?.showState(proxy)
    }

    private fun selectedKey(event: AnActionEvent): String? {
        val tree = tree(event) ?: return null
        val proxy = tree.selectedTest as? com.intellij.execution.testframework.sm.runner.SMTestProxy
            ?: return null
        return LuaUnitTestConsole.consoleFor(tree)?.keyOfProxy(proxy)
    }

    private fun tree(event: AnActionEvent): SMTRunnerTestTreeView? {
        // The context menu carries the view; a key press carries the focused
        // component, and without the view the action looks disabled and the
        // key goes to the platform's own "Jump to Source".
        SMTRunnerTestTreeView.SM_TEST_RUNNER_VIEW.getData(event.dataContext)?.let { return it }
        val component = event.getData(com.intellij.openapi.actionSystem.PlatformDataKeys.CONTEXT_COMPONENT)
        return component as? SMTRunnerTestTreeView
    }
}
