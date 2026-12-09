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

package com.tang.intellij.lua.debugger.luaunit.discovery

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiManager
import com.tang.intellij.lua.debugger.luaunit.console.LuaUnitTestConsole
import com.tang.intellij.lua.debugger.luaunit.editor.inlay.LuaUnitFailureInlayHints
import com.tang.intellij.lua.debugger.luaunit.editor.inlay.LuaUnitHighlights
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunIndex

/**
 * The case the editor works on: the caret on a line where **one** test failed
 * selects that test, as a click on it in the run/debug tree does.
 *
 * <p>The selection drives everything the plugin says about a failure: the hint
 * shows the case's own text and its name, `Related Symbol` goes to it at once,
 * the tests tree shows the case selected.
 * A line where several cases failed stays without a choice — the reader has
 * not said which of them they mean.
 *
 * <p>The caret is watched once per project, when the project is open: a
 * listener of the editor factory registered from the plugin.xml did not see
 * the editors the IDE restores with the project, and a caret put in such a
 * file selected nothing.
 */
internal object LuaUnitCaretSelection {

    /** The projects whose carets are already watched. */
    private val installed = java.util.concurrent.ConcurrentHashMap.newKeySet<Project>()

    /** Starts watching the carets of [project]; called once, on start-up. */
    fun install(project: Project) {
        if (project.isDisposed || !installed.add(project)) {
            return
        }
        // One listener for every editor's caret, whatever order the editors
        // were created in.
        EditorFactory.getInstance().eventMulticaster.addCaretListener(
            object : CaretListener {
                override fun caretPositionChanged(event: CaretEvent) {
                    select(event.editor)
                }
            },
            project
        )
        // A tab switch fires no caret event, and the file still names its case:
        // the reader looked at it, that is a choice.
        project.messageBus.connect(project).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed) {
                            select(editor)
                        }
                    }
                }
            }
        )
        ApplicationManager.getApplication().invokeLater {
            if (!project.isDisposed) {
                FileEditorManager.getInstance(project).selectedTextEditor?.let { select(it) }
            }
        }
    }

    /**
     * Selects the case of the caret's line when that line belongs to a single
     * failure. The choice is remembered by the run index, so the hint, the
     * Related Symbol list agrees on it.
     */
    private fun select(editor: Editor) {
        val project = editor.project ?: return
        if (editor.isDisposed) {
            return
        }
        val virtualFile = FileDocumentManager.getInstance().getFile(editor.document) ?: return
        val document = editor.document
        val offset = editor.caretModel.offset
        if (offset < 0 || offset > document.textLength) {
            return
        }
        val line = document.getLineNumber(offset) + 1
        // The failure of the line is the one the hint of the line stands for: a
        // line of a rewritten record has no hint and no choice.
        val failures = com.intellij.openapi.application.ReadAction.compute<
            List<LuaUnitRunIndex.CaseResult>, RuntimeException
            > {
            val psi = PsiManager.getInstance(project).findFile(virtualFile)
            if (psi == null) emptyList() else LuaUnitFailureInlayHints.failuresAt(project, psi, line)
        }
        if (failures.size != 1) {
            return
        }
        val case = failures.first()
        val index = LuaUnitRunIndex.getInstance(project)
        if (index.activeCaseKey() != case.key() && index.setActiveCase(case.testFile, case.caseName)) {
            LuaUnitHighlights.refreshMarks(project, "caret test ${case.displayName}")
        }
        // The tests tree shows the very case the editor is about, as after a
        // click on its node. Asked every time: a tree built or filtered after
        // the choice took the selection away.
        LuaUnitTestConsole.selectCase(project, case.key())
    }
}
