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

import com.intellij.codeInsight.intention.HighPriorityAction
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import com.tang.intellij.lua.psi.LuaLiteralExpr

/**
 * The case the caret points at, from Show Context Actions.
 *
 * <p>The two shapes are split by what the caret stands on:
 * <ul>
 *   <li>a line with a failure hint (`assert`, `error`) — the cases behind the
 *       hint;</li>
 *   <li>a declaration line (`function`, `desc`, `id`) — the case it declares.</li>
 * </ul>
 *
 * <p>The names follow the count, so the menu says the truth: one case —
 * "Show Test", several (a data row read by two suites) — "Show Tests..."; the
 * same for the fixtures of the case.
 */
abstract class LuaUnitCaseIntention(
    private val text: String,
    private val source: Source
) : IntentionAction, HighPriorityAction {

    /** Where the cases of the caret come from. */
    enum class Source {
        /** A line the failure hints mark: its failures are the cases. */
        FAILURE,

        /** A declaration line: the case it declares. */
        DECLARATION
    }

    override fun getText(): String = text

    override fun getFamilyName(): String = text

    override fun startInWriteAction(): Boolean = false

    // The actions open windows and jump between files: a preview of the edit
    // they would make does not exist, and asking for one leaves the platform's
    // "Loading..." panel hanging next to the menu.
    override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo =
        IntentionPreviewInfo.EMPTY

    override fun isAvailable(project: Project, editor: Editor, file: PsiFile): Boolean =
        accepts(cases(project, editor, file))

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        if (editor == null || file == null) {
            return
        }
        val found = cases(project, editor, file)
        if (found.isNotEmpty()) {
            perform(project, editor, found)
        }
    }

    protected abstract fun accepts(cases: List<LuaUnitRunIndex.CaseResult>): Boolean

    protected abstract fun perform(
        project: Project,
        editor: Editor,
        cases: List<LuaUnitRunIndex.CaseResult>
    )

    private fun cases(
        project: Project,
        editor: Editor,
        file: PsiFile
    ): List<LuaUnitRunIndex.CaseResult> {
        val line = editor.document.getLineNumber(editor.caretModel.offset) + 1
        return when (source) {
            // A hint on a declaration line (a data row's `id`, a `function`
            // with nothing better to point at) is not an assertion: the way to
            // the tests there is the fixture list, not "Show Tests...".
            Source.FAILURE -> LuaUnitFailureInlayHints.failuresAt(project, file, line)
                .filter { it.declarationLine != line }
            Source.DECLARATION -> declaredAt(project, editor, file, line)
        }
    }

    private fun declaredAt(
        project: Project,
        editor: Editor,
        file: PsiFile,
        line: Int
    ): List<LuaUnitRunIndex.CaseResult> = declaredCasesAt(project, editor, file, line)
}

/**
 * The cases declared on [line]: a `function`/`desc`/`id` line, never a line of
 * the body. The declaration is read from the index and checked against the
 * line's text, so a moved or rewritten line declares nothing.
 */
internal fun declaredCasesAt(
    project: Project,
    editor: Editor,
    file: PsiFile,
    line: Int
): List<LuaUnitRunIndex.CaseResult> {
        val virtualFile = file.virtualFile ?: return emptyList()
        val document = PsiDocumentManager.getInstance(project).getDocument(file)
            ?: return emptyList()
        val path = LuaUnitRunIndex.canonical(virtualFile.path)
        val cases = LuaUnitRunIndex.getInstance(project).casesDeclaredIn(path)
        // The recorded line is the answer: editing a character of the
        // declaration (its `id`, a value) must not take the fixtures away from
        // the line that still is the declaration.
        val onLine = cases.filter { it.declarationLine == line }
        if (onLine.isNotEmpty()) {
            return onLine
        }
        val declared = cases.filter { LuaUnitCaseLines.declares(document, line, it) }
        if (declared.isNotEmpty()) {
            return declared
        }
        // A `desc = "..."` row names the case as well: it is a declaration
        // anchor for a generator that reads `desc` first.
        val element = file.findElementAt(editor.caretModel.offset)
        val literal = PsiTreeUtil.getParentOfType(element, LuaLiteralExpr::class.java, false)
        if (literal != null && LuaUnitDataRows.isEntryLiteral(literal)) {
            return cases.filter { it.declarationLine == line }
        }
    return emptyList()
}

/** The one test of the line: its declaration. */
class LuaUnitShowTestIntention : LuaUnitCaseIntention("Show Test", Source.FAILURE) {
    override fun accepts(cases: List<LuaUnitRunIndex.CaseResult>): Boolean = cases.size == 1

    override fun perform(
        project: Project,
        editor: Editor,
        cases: List<LuaUnitRunIndex.CaseResult>
    ) {
        LuaUnitFailureInlayHints.showTests(project, cases)
    }
}

/** Several tests of the line (one data row, several suites): the list of them. */
class LuaUnitShowCaseTestsIntention : LuaUnitCaseIntention("Show Tests...", Source.FAILURE) {
    override fun accepts(cases: List<LuaUnitRunIndex.CaseResult>): Boolean = cases.size > 1

    override fun perform(
        project: Project,
        editor: Editor,
        cases: List<LuaUnitRunIndex.CaseResult>
    ) {
        LuaUnitFailureInlayHints.showTests(project, cases)
    }
}

/** The one fixture of the declared case: the file. */
class LuaUnitShowFixtureIntention : LuaUnitCaseIntention("Show Fixture", Source.DECLARATION) {
    override fun accepts(cases: List<LuaUnitRunIndex.CaseResult>): Boolean =
        fixtures(cases).size == 1

    override fun perform(
        project: Project,
        editor: Editor,
        cases: List<LuaUnitRunIndex.CaseResult>
    ) {
        LuaUnitFixtureBlockInlays.openPaths(editor, fixtures(cases))
    }

    private fun fixtures(cases: List<LuaUnitRunIndex.CaseResult>): List<String> =
        cases.flatMap { it.fixtures }.distinct()
}

/** Several fixtures of the declared case: the list of them. */
class LuaUnitShowFixturesIntention : LuaUnitCaseIntention("Show Fixtures...", Source.DECLARATION) {
    override fun accepts(cases: List<LuaUnitRunIndex.CaseResult>): Boolean =
        fixtures(cases).size > 1

    override fun perform(
        project: Project,
        editor: Editor,
        cases: List<LuaUnitRunIndex.CaseResult>
    ) {
        LuaUnitFixtureBlockInlays.openPaths(editor, fixtures(cases))
    }

    private fun fixtures(cases: List<LuaUnitRunIndex.CaseResult>): List<String> =
        cases.flatMap { it.fixtures }.distinct()
}
