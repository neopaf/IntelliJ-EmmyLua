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
import com.intellij.navigation.GotoRelatedItem
import com.intellij.navigation.GotoRelatedProvider
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.openapi.fileEditor.FileDocumentManager

/**
 * The tests and fixtures of a line, offered through the platform's "Related
 * Symbol" (`Ctrl/Cmd+Shift+G`-style list, the editor's "Go To | Related
 * Symbol...") instead of the plugin's own popups.
 *
 * <p>One entry point for three shapes of the caret: a failure line (the tests
 * behind the hint), a declaration line (the fixtures of the declared case), and
 * a fixture or a foreign test file (the cases that used it). The plugin's own
 * "Show Test(s)" and "Show Fixture(s)" entries are gone: the platform's list
 * says the same and is the one every IDE user knows.
 */
internal object LuaUnitRelatedSymbols {

    /** The group name of the tests in the platform's list. */
    private const val TESTS = "Tests"

    /** The group name of the fixtures in the platform's list. */
    private const val FIXTURES = "Fixtures"

    /** The id of the platform's action, as declared in its plugin.xml. */
    private const val GOTO_RELATED = "GotoRelated"

    /**
     * Opens the platform's "Related Symbol" list over [editor]: the same list
     * a click on a failure hint opens and the entry of Show Context Actions.
     */
    fun open(project: Project, editor: Editor) {
        val action = ActionManager.getInstance().getAction(GOTO_RELATED) ?: return
        ActionUtil.invokeAction(action, editor.contentComponent, ActionPlaces.INTENTION_MENU, null, null)
    }

    /**
     * Everything [line] (1-based) of [file] relates to, in the platform's
     * shape. [offset] is the caret's place on the line: a `desc` literal is
     * recognised by it.
     */
    fun at(project: Project, file: PsiFile, line: Int, offset: Int): List<GotoRelatedItem> {
        val document = PsiDocumentManager.getInstance(project).getDocument(file)
            ?: return emptyList()
        if (line < 1 || line > document.lineCount) {
            return emptyList()
        }
        val entries = ArrayList<Entry>()
        // The case the reader opened from the run/debug tree is the one the
        // question is about: its declaration is opened at once, exactly as the
        // single candidate of a line is, without a list asking which test to
        // go to. A line without a chosen case still offers the whole list.
        val activeKey = LuaUnitRunIndex.getInstance(project).activeCaseKey()
        val failures = LuaUnitFailureInlayHints.failuresAt(project, file, line)
        val chosen = failures.firstOrNull { activeKey != null && it.key() == activeKey }
        for (failure in if (chosen != null) listOf(chosen) else failures) {
            testEntry(project, failure)?.let { entries.add(it) }
        }
        val declared = declaredCasesAt(project, file, line, offset)
        // The fixtures of a case in alphabetical order: the list is read, not
        // walked, and the order of the index says nothing to the reader.
        for (path in declared.flatMap { it.fixtures }.distinct().sorted()) {
            fixtureEntry(project, path)?.let { entries.add(it) }
        }
        // A fixture file or a test file of a non-Lua language: the cases that
        // used it. A Lua file answers by its lines above, never as a whole.
        if (entries.isEmpty()) {
            for (case in LuaUnitFileCases.of(project, file)) {
                testEntry(project, case)?.let { entries.add(it) }
            }
        }
        return items(entries)
    }

    /**
     * The entries as the platform's list shows them: the name of the test or
     * of the fixture and the file it lives in.
     */
    private fun items(entries: List<Entry>): List<GotoRelatedItem> =
        entries.map { entry ->
            LuaUnitRelatedItem(entry.element, entry.group, entry.name, entry.container, entry.icon)
        }

    /** One candidate of the list before the names are checked for uniqueness. */
    private class Entry(
        val element: PsiElement,
        val group: String,
        val name: String,
        val container: String?,
        val icon: javax.swing.Icon?
    )

    /** The entry of the declaration of [failure]. */
    private fun testEntry(
        project: Project,
        failure: LuaUnitRunIndex.CaseResult
    ): Entry? {
        val path = failure.declarationFile.ifEmpty { failure.testFile }
        val line = failure.declarationLine
        val element = elementAt(project, path, line) ?: return null
        return Entry(
            element,
            TESTS,
            failure.displayName,
            "${shownPath(project, path)}:$line",
            // The icon of the test tree and of the hint: a failed comparison or
            // an error, so the list reads as the rest of the plugin does.
            LuaUnitStatusIcons.resultIcon(failure.comparison)
        )
    }

    /** The entry of the fixture at [path]. */
    private fun fixtureEntry(project: Project, path: String): Entry? {
        val virtualFile = java.io.File(path)
        if (!virtualFile.isFile) {
            return null
        }
        val file = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
            .refreshAndFindFileByIoFile(virtualFile)
            ?.takeIf { it.isValid } ?: return null
        val psi = PsiManager.getInstance(project).findFile(file) ?: return null
        return Entry(
            psi,
            FIXTURES,
            file.name,
            // The folder, not the file: the platform renders a related item as
            // "name (container)", and the file path in the container would spell
            // the very name the item already starts with (`some.json
            // (tests/.../some.json)`).
            shownFolder(project, file.path),
            // The icon of the file type: the fixture is a JSON or any other
            // file the case read, and the platform's own icon says which.
            file.fileType.icon
        )
    }

    /**
     * A leaf at the start of [line] (1-based) of the file at [path], or the
     * file itself when the line is gone: the platform opens the element, and a
     * leaf of the line takes the reader to its very column.
     */
    private fun elementAt(project: Project, path: String, line: Int): PsiElement? {
        if (path.isEmpty()) {
            return null
        }
        val file = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
            .findFileByPath(path)
            ?.takeIf { it.isValid } ?: return null
        val psi = PsiManager.getInstance(project).findFile(file) ?: return null
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return psi
        if (line < 1 || line > document.lineCount) {
            return psi
        }
        // The name of the case, not the start of the line: a data row may open
        // with `{` before its `id`/`desc`, and the platform jumps to the
        // element, so the element must be the name the row declares.
        val offset = LuaUnitNavigation.offset(project, file, line)
            ?: document.getLineStartOffset(line - 1)
        return psi.findElementAt(offset) ?: psi
    }

    private fun shownPath(project: Project, path: String): String {
        val base = project.basePath
        return if (base != null && path.startsWith(base)) {
            path.substring(base.length).trimStart('/')
        } else {
            path
        }
    }

    /**
     * The folder of the file at [path] as the list shows it, or null when the
     * file sits in the project root (there is nothing to tell the reader then,
     * and the platform keeps the name alone).
     */
    private fun shownFolder(project: Project, path: String): String? {
        val parent = java.io.File(path).parent ?: return null
        return shownPath(project, parent).ifEmpty { null }
    }

    /**
     * One line of the platform's list: the name of the test or of the fixture
     * and the file it lives in, instead of the raw PSI presentation.
     */
    private class LuaUnitRelatedItem(
        element: PsiElement,
        group: String,
        private val name: String,
        private val container: String?,
        private val icon: javax.swing.Icon?
    ) : GotoRelatedItem(element, group) {

        override fun getCustomName(): String = name

        override fun getCustomContainerName(): String? = container

        override fun getCustomIcon(): javax.swing.Icon? = icon
    }
}

/**
 * The tests and fixtures of the line in the platform's "Related Symbol" list:
 * the entry the editor's "Go To | Related Symbol..." has always had, filled
 * with the plugin's own items.
 */
class LuaUnitGotoRelatedProvider : GotoRelatedProvider() {

    override fun getItems(element: PsiElement): List<GotoRelatedItem> {
        val project = element.project
        val file = element.containingFile ?: return emptyList()
        val document = PsiDocumentManager.getInstance(project).getDocument(file)
            ?: return emptyList()
        if (element.textOffset < 0 || element.textOffset > document.textLength) {
            return emptyList()
        }
        val line = document.getLineNumber(element.textOffset) + 1
        return LuaUnitRelatedSymbols.at(project, file, line, element.textOffset)
    }

    override fun getItems(context: DataContext): List<GotoRelatedItem> {
        val project = context.getData(CommonDataKeys.PROJECT) ?: return emptyList()
        val editor = context.getData(CommonDataKeys.EDITOR) ?: return emptyList()
        val file = context.getData(CommonDataKeys.PSI_FILE) ?: return emptyList()
        val offset = editor.caretModel.offset
        if (offset < 0 || offset > editor.document.textLength) {
            return emptyList()
        }
        val line = editor.document.getLineNumber(offset) + 1
        return LuaUnitRelatedSymbols.at(project, file, line, offset)
    }
}

/**
 * The line's tests and fixtures in Show Context Actions (`Alt+Enter`): the
 * platform's own "Related Symbol" list is opened, never a popup of the plugin.
 *
 * <p>Available only when the line has something to relate to, so the menu stays
 * what it was everywhere else.
 */
class LuaUnitShowRelatedSymbolIntention : IntentionAction, HighPriorityAction {

    override fun getText(): String = "Show Related Symbol..."

    override fun getFamilyName(): String = text

    override fun startInWriteAction(): Boolean = false

    // The action opens a window: a preview of the edit it would make does not
    // exist, and asking for one leaves the platform's "Loading..." panel
    // hanging next to the menu.
    override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo =
        IntentionPreviewInfo.EMPTY

    override fun isAvailable(project: Project, editor: Editor, file: PsiFile): Boolean =
        items(project, editor, file).isNotEmpty()

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        if (editor == null || file == null) {
            return
        }
        LuaUnitRelatedSymbols.open(project, editor)
    }

    private fun items(
        project: Project,
        editor: Editor,
        file: PsiFile
    ): List<GotoRelatedItem> {
        val offset = editor.caretModel.offset
        if (offset < 0 || offset > editor.document.textLength) {
            return emptyList()
        }
        val line = editor.document.getLineNumber(offset) + 1
        return LuaUnitRelatedSymbols.at(project, file, line, offset)
    }
}
