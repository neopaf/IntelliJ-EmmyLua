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
import com.intellij.psi.PsiFile

/**
 * The way back from a file a test used: a JSON fixture, a module the case
 * required, the manifest itself.
 *
 * <p>The file may be of any language, so the intention is registered for every
 * language and answers only when the last run knows the file: as a fixture of
 * some case, or as a test file of its own. The list is the same "Select test
 * to go to" popup the hints use.
 */
/** The cases a file is a part of, for the way back from a fixture or a file. */
internal object LuaUnitFileCases {

    /**
     * The cases that used [file] as a fixture, or the cases it declares (a
     * test file or a data module), or nothing. Read from the last run's index.
     */
    fun of(project: Project, file: PsiFile): List<LuaUnitRunIndex.CaseResult> {
        val virtualFile = file.virtualFile ?: return emptyList()
        if (virtualFile.isDirectory) {
            return emptyList()
        }
        val path = LuaUnitRunIndex.canonical(virtualFile.path)
        val index = LuaUnitRunIndex.getInstance(project)
        // A fixture (a JSON file a case read) first: the same file is never a
        // test file of its own. The stale records go: the header of the file
        // shows the same list, and the count must be that one.
        val used = index.testsUsing(path).filter(::alive)
        if (used.isNotEmpty()) {
            return used
        }
        // A Lua file is a test file or a module of the suite: the ways to its
        // tests are the case intentions (a declaration line, a failure line).
        // The whole-file list there would offer "Show Tests..." on every line.
        if (file.language.isKindOf(com.tang.intellij.lua.lang.LuaLanguage.INSTANCE)) {
            return emptyList()
        }
        return index.casesDeclaredIn(path).filter(::alive)
    }

    /**
     * The record still points at a declaration of the file: the file may have
     * changed since the run, and a link of a dead case would take the reader
     * into the middle of another one.
     */
    fun alive(test: LuaUnitRunIndex.CaseResult): Boolean {
        if (test.fileLevel) {
            return true
        }
        val path = test.declarationFile.ifEmpty { test.testFile }
        val file = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
            .findFileByPath(path) ?: return false
        val document = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
            .getDocument(file) ?: return true
        return LuaUnitCaseLines.declares(document, test.declarationLine, test)
    }
}

abstract class LuaUnitFileTestsIntention(
    private val text: String
) : IntentionAction, HighPriorityAction {

    override fun getText(): String = text

    override fun getFamilyName(): String = text

    override fun startInWriteAction(): Boolean = false

    // The actions open windows and jump between files: a preview of the edit
    // they would make does not exist, and asking for one leaves the platform's
    // "Loading..." panel hanging next to the menu.
    override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo =
        IntentionPreviewInfo.EMPTY

    override fun isAvailable(project: Project, editor: Editor, file: PsiFile): Boolean =
        accepts(project, tests(project, file))

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        if (file == null || editor == null) {
            return
        }
        val found = tests(project, file)
        if (found.isNotEmpty()) {
            // The same list and popup as the file's own header: one case goes
            // there at once, several are chosen from.
            LuaUnitFixtureNotificationProvider.show(project, editor.contentComponent, found)
        }
    }

    /** The count is the header's: its entries, not the raw records. */
    protected abstract fun accepts(project: Project, cases: List<LuaUnitRunIndex.CaseResult>): Boolean

    private fun tests(project: Project, file: PsiFile): List<LuaUnitRunIndex.CaseResult> =
        LuaUnitFileCases.of(project, file)
}

/** The one test of the file: its declaration. */
class LuaUnitShowFileTestIntention : LuaUnitFileTestsIntention("Show Test") {
    override fun accepts(project: Project, cases: List<LuaUnitRunIndex.CaseResult>): Boolean =
        LuaUnitFixtureNotificationProvider.count(project, cases) == 1
}

/** Several tests of the file: the list of them. */
class LuaUnitShowFileTestsIntention : LuaUnitFileTestsIntention("Show Tests...") {
    override fun accepts(project: Project, cases: List<LuaUnitRunIndex.CaseResult>): Boolean =
        LuaUnitFixtureNotificationProvider.count(project, cases) > 1
}
