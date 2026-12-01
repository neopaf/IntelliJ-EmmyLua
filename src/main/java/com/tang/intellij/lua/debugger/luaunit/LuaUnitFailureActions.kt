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

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys

/**
 * The two actions of a failure hint, reachable from the keyboard while the
 * caret stands on the line the hint belongs to: the diff of the case and the
 * tests of the line.
 *
 * <p>They are silent everywhere else: the keys (`Command/Ctrl+D` for the diff —
 * the one the platform's Show Diff uses; `Command/Ctrl+B` for the tests, the Go
 * to Declaration key) are then left to the IDE's own actions.
 */
abstract class LuaUnitFailureAction(
    text: String,
    description: String
) : AnAction(text, description, LuaUnitStatusIcons.resultIcon(false)) {

    /**
     * Read on the background thread: 2026.2 answers a `psi.File` request from
     * an EDT-updated action with a thrown error, and the update asks for the
     * file to know whether the caret stands on a failure.
     */
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = failures(e).any(::accepts)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val failures = failures(e).filter(::accepts)
        if (failures.isEmpty()) {
            return
        }
        perform(project, failures)
    }

    /** True when the failure is what this action is about. */
    protected abstract fun accepts(failure: LuaUnitRunIndex.CaseResult): Boolean

    protected abstract fun perform(
        project: com.intellij.openapi.project.Project,
        failures: List<LuaUnitRunIndex.CaseResult>
    )

    private fun failures(e: AnActionEvent): List<LuaUnitRunIndex.CaseResult> =
        com.intellij.openapi.application.ApplicationManager.getApplication()
            .runReadAction<List<LuaUnitRunIndex.CaseResult>> {
            val project = e.project ?: return@runReadAction emptyList()
            val file = e.getData(CommonDataKeys.PSI_FILE) ?: return@runReadAction emptyList()
            val editor = e.getData(CommonDataKeys.EDITOR) ?: return@runReadAction emptyList()
            // A right click does not move the caret: the element under the
            // pointer is what the context menu is about, the caret is the
            // keyboard's.
            val offset = e.getData(CommonDataKeys.PSI_ELEMENT)?.textOffset
                ?: editor.caretModel.offset
            if (offset < 0 || offset > editor.document.textLength) {
                return@runReadAction emptyList()
            }
            val line = editor.document.getLineNumber(offset) + 1
            LuaUnitFailureInlayHints.failuresAt(project, file, line)
        }
}

/** The diff of the case, the same one a click on the hint's text opens. */
class LuaUnitShowDiffAction : LuaUnitFailureAction(
    "View assertEquals Difference",
    "Show the diff of the failure marked on this line"
) {
    /** A diff exists only for a comparison with two values. */
    override fun accepts(failure: LuaUnitRunIndex.CaseResult): Boolean =
        failure.expected != null && failure.actual != null

    override fun perform(
        project: com.intellij.openapi.project.Project,
        failures: List<LuaUnitRunIndex.CaseResult>
    ) {
        LuaUnitFailureInlayHints.showDiff(project, failures)
    }
}

/** The tests of the line, the same list a click on the hint's suffix opens. */
class LuaUnitShowTestsAction : LuaUnitFailureAction(
    "Show Tests...",
    "Show the tests whose failures are marked on this line"
) {
    override fun accepts(failure: LuaUnitRunIndex.CaseResult): Boolean = true

    override fun perform(
        project: com.intellij.openapi.project.Project,
        failures: List<LuaUnitRunIndex.CaseResult>
    ) {
        LuaUnitFailureInlayHints.showTests(project, failures)
    }
}
