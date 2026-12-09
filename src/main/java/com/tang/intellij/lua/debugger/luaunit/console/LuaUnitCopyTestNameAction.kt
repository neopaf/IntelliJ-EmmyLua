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

import com.intellij.execution.testframework.TestTreeView
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerTestTreeView
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.ide.CopyPasteManager
import com.tang.intellij.lua.debugger.luaunit.console.LuaUnitNode
import com.tang.intellij.lua.debugger.luaunit.console.LuaUnitTestConsole
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunConfiguration
import java.awt.datatransfer.StringSelection

/**
 * Copies the selected test tree node's name, from the tree's context menu.
 *
 * <p>A case copies the name LuaUnit would accept: `test_ccri_cps_fail` for a
 * declared function, the row's own `ccri_int` for a generated case, never the
 * description the tree shows in parentheses. A group copies its name without
 * the live "(N passed, ...)" counter.
 *
 * <p>Cmd+C works while the tree has the focus: the console binds the active
 * keymap's Copy shortcut to the tree (see [LuaUnitTestConsole]), so the tree
 * copies this text rather than the global `$Copy`'s PSI reference. The context
 * menu is always about the tree, even after a double-click on a case opened
 * its declaration and moved the focus to the editor.
 */
class LuaUnitCopyTestNameAction : AnAction("Copy Test Name", null, AllIcons.Actions.Copy) {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        val model = event.getData(TestTreeView.MODEL_DATA_KEY)
        val tree = SMTRunnerTestTreeView.SM_TEST_RUNNER_VIEW.getData(event.dataContext)
        val selected = tree?.selectedTest
        event.presentation.isEnabled =
            model?.properties?.configuration is LuaUnitRunConfiguration
        // The menu says what it copies: a case keeps its own name, a group
        // (a file, a section) is a group, the root is the run's result line.
        event.presentation.text = when {
            selected == null -> "Copy Test Name"
            selected.parent == null -> "Copy Test Result Summary"
            selected.isLeaf -> "Copy Test Name"
            else -> "Copy Test Group Name"
        }
    }

    override fun actionPerformed(event: AnActionEvent) {
        val tree = SMTRunnerTestTreeView.SM_TEST_RUNNER_VIEW.getData(event.dataContext) ?: return
        val proxy = tree.selectedTest ?: return
        copyToClipboard(proxy as SMTestProxy)
    }

    companion object {
        private val COPY_NAME: com.intellij.openapi.util.Key<String> =
            com.intellij.openapi.util.Key.create("luaunit.copyName")

        /**
         * The run's summary line, kept on the root node: the root is named
         * "Lua tests — ...", but a copy of it is the summary alone.
         */
        private val SUMMARY: com.intellij.openapi.util.Key<String> =
            com.intellij.openapi.util.Key.create("luaunit.summary")

        /** Puts the node's copyable text on the clipboard. */
        fun copyToClipboard(proxy: SMTestProxy) {
            val text = copyableText(proxy)
            com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit")
                .info("copy: '${text.take(160)}'")
            if (text.isEmpty()) {
                return
            }
            CopyPasteManager.getInstance().setContents(StringSelection(text))
        }

        /**
         * What a copy of the node puts on the clipboard: a case its LuaUnit
         * name (the declared one, or the data row's — never the description
         * the tree shows in parentheses); a group its shown name without the
         * live "(N passed, ...)" counter; the root the run's summary line
         * (`2 tests failed, 520 passed  522 tests total`), the same wording
         * the status line uses, with no "Lua tests" prefix.
         */
        fun copyableText(proxy: SMTestProxy): String {
            if (proxy.isLeaf) {
                proxy.getUserData(COPY_NAME)?.let { return it }
            } else {
                proxy.getUserData(SUMMARY)?.let { return it }
            }
            val shown = proxy.presentableName
            return if (proxy.isLeaf) shown else shown.replace(Regex("""\s+\([^)]*\)$"""), "")
        }

        /** Remembers the run's summary line on the root node, for a copy. */
        fun rememberSummary(proxy: SMTestProxy, summary: String) {
            proxy.putUserData(SUMMARY, summary)
        }

        /**
         * Remembers the name the tree paints for [case] on its node: the copy
         * puts exactly what the reader sees on the clipboard, never the full
         * LuaUnit name the proxy keeps for the platform.
         */
        fun remember(proxy: SMTestProxy, case: LuaUnitNode.Case) {
            proxy.putUserData(COPY_NAME, case.displayName)
        }

        /** The copyable name of a case node, if it has one. */
        fun savedName(proxy: SMTestProxy): String? = proxy.getUserData(COPY_NAME)
    }
}
