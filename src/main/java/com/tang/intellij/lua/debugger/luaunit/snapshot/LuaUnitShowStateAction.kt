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

import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerTestTreeView
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.tang.intellij.lua.debugger.luaunit.console.LuaUnitTestConsole

/**
 * "Show State at Failure": opens the captured state of the selected test in
 * the debug window, from the tree's context menu and from `F4`.
 *
 * <p>A single click on a case already opens its file at the failure line; the
 * key and the menu entry are for the other half of the answer — the state the
 * case had when it failed.
 */
class LuaUnitShowStateAction @JvmOverloads constructor(
    private val console: LuaUnitTestConsole? = null
) : AnAction(
    "Show State at Failure",
    "Open the Lua state the selected test had at the moment of the failure",
    AllIcons.Actions.Preview
) {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        val console = consoleFor(event)
        val hasState = console != null && proxy(event)?.let { console.keyOfProxy(it) } != null
        // The tree's menu knows which node is selected: the root and the
        // groups have no state, so the item is absent there rather than
        // disabled.
        if (event.place == com.intellij.openapi.actionSystem.ActionPlaces.TESTTREE_VIEW_POPUP) {
            event.presentation.setEnabledAndVisible(hasState)
            return
        }
        // The action of the run's own toolbar must stay on it even while no
        // case is selected (a hidden button is gone until the next run): only
        // the enabled state follows the tree.
        event.presentation.isEnabled = hasState
    }

    override fun actionPerformed(event: AnActionEvent) {
        val proxy = proxy(event) ?: return
        consoleFor(event)?.showState(proxy)
    }

    /** The tree's case, or the case the console's tree shows (the toolbar). */
    private fun proxy(event: AnActionEvent): com.intellij.execution.testframework.sm.runner.SMTestProxy? {
        val selected = tree(event)?.selectedTest as? com.intellij.execution.testframework.sm.runner.SMTestProxy
        return selected ?: consoleFor(event)?.selectedProxy()
    }

    /**
     * The console this action works on: its own, the one that owns the tree,
     * or — on the toolbar of the Run tab — the console of the selected tab.
     */
    private fun consoleFor(event: AnActionEvent): LuaUnitTestConsole? =
        console
            ?: tree(event)?.let { LuaUnitTestConsole.consoleFor(it) }
            ?: event.project?.let { LuaUnitTestConsole.consoleForProject(it) }

    private fun tree(event: AnActionEvent): SMTRunnerTestTreeView? {
        // The context menu carries the view; a key press carries the focused
        // component, and without the view the action looks disabled and the
        // key goes to the platform's own "Jump to Source".
        SMTRunnerTestTreeView.SM_TEST_RUNNER_VIEW.getData(event.dataContext)?.let { return it }
        val component = event.getData(com.intellij.openapi.actionSystem.PlatformDataKeys.CONTEXT_COMPONENT)
        return component as? SMTRunnerTestTreeView
    }
}
