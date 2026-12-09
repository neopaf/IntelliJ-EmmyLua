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

package com.tang.intellij.lua.debugger.luaunit.editor.intent

import com.intellij.codeInsight.intention.HighPriorityAction
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import com.tang.intellij.lua.debugger.luaunit.editor.inlay.LuaUnitFailureInlayHints
import com.tang.intellij.lua.debugger.luaunit.nav.LuaUnitRelatedSymbols
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunIndex

/**
 * The diff of the hint's failure in Show Context Actions (`Alt+Enter`) on the
 * line of a failure. The tests of the line are the platform's own "Related
 * Symbol" list (see LuaUnitRelatedSymbols) and have no intention of theirs.
 *
 * <p>Away from such a line the intention is not available, so the menu stays
 * what it was.
 */
abstract class LuaUnitFailureIntention(
    private val text: String
) : IntentionAction {

    override fun getText(): String = text

    override fun getFamilyName(): String = text

    override fun startInWriteAction(): Boolean = false

    // The actions open windows and jump between files: a preview of the edit
    // they would make does not exist, and asking for one leaves the platform's
    // "Loading..." panel hanging next to the menu.
    override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo =
        IntentionPreviewInfo.EMPTY

    override fun isAvailable(project: Project, editor: Editor, file: PsiFile): Boolean {
        val line = editor.document.getLineNumber(editor.caretModel.offset) + 1
        return failures(project, file, line).any(::accepts)
    }

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        if (editor == null || file == null) {
            return
        }
        val line = editor.document.getLineNumber(editor.caretModel.offset) + 1
        val failures = failures(project, file, line).filter(::accepts)
        if (failures.isNotEmpty()) {
            perform(project, failures)
        }
    }

    protected abstract fun accepts(failure: LuaUnitRunIndex.CaseResult): Boolean

    protected abstract fun perform(
        project: Project,
        failures: List<LuaUnitRunIndex.CaseResult>
    )

    private fun failures(project: Project, file: PsiFile, line: Int) =
        LuaUnitFailureInlayHints.failuresAt(project, file, line)
}

/** The diff of the case, the same one a click on the hint's text opens. */
class LuaUnitShowDiffIntention : LuaUnitFailureIntention("View assertEquals Difference"), HighPriorityAction {
    override fun accepts(failure: LuaUnitRunIndex.CaseResult): Boolean =
        failure.expected != null && failure.actual != null

    override fun perform(
        project: Project,
        failures: List<LuaUnitRunIndex.CaseResult>
    ) {
        LuaUnitFailureInlayHints.showDiff(project, failures)
    }
}
