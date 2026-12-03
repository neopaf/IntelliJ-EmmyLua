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

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.PriorityAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import javax.swing.Icon

/** The label of a stack step: up to the caller or down to the callee. */
private fun stackTitle(up: Boolean): String =
    if (up) "Up the Call Stack" else "Down the Call Stack"

/** The icon of a stack step: the two arrows of the gutter marks. */
private fun stackIcon(up: Boolean): Icon =
    if (up) AllIcons.Actions.MoveUp else AllIcons.Actions.MoveDown

/** The step on [line] (1-based), or null when the line has none. */
private fun stepAtLine(
    project: Project,
    editor: Editor,
    file: PsiFile,
    line: Int,
    up: Boolean
): LuaUnitRunIndex.CallLink? {
    val virtualFile = file.virtualFile ?: return null
    if (line < 1 || line > editor.document.lineCount) {
        return null
    }
    return LuaUnitCallStack.linkAt(project, editor.document, virtualFile.path, line, up)
}

/** The line (1-based) the caret stands on. */
private fun caretLine(editor: Editor): Int =
    editor.document.getLineNumber(editor.caretModel.offset) + 1

/**
 * The two steps of a failure's stack as editor actions and as context actions
 * (`Alt+Enter`): up to the caller, down to the callee.
 *
 * <p>The same steps the gutter arrows offer, reachable without the mouse and
 * usable from the keyboard: the actions carry `Ctrl+Alt+PageUp/PageDown`, free
 * in the platform keymaps of every OS. The keys the pair used to carry
 * (`Cmd+Option+Up/Down`) belong to the platform's "Switch frames from anywhere
 * in the IDE", which is live while a debug session exists and takes the keys
 * even when the editor has the focus. Every entry is enabled only on a line a
 * frame of the shown stack stands on, so the keys do their platform job
 * everywhere else.
 *
 * <p>Which stack is shown is decided by [LuaUnitRunIndex.activeCaseKey] — the
 * case the user last opened from the test tree (see [LuaUnitCallStack]).
 */
abstract class LuaUnitStackAction(
    private val up: Boolean
) : AnAction(stackTitle(up), stackTitle(up), stackIcon(up)) {

    init {
        // Without mnemonic parsing, like the other unordered test entries.
        templatePresentation.setText(stackTitle(up), false)
    }

    /** The step is offered only where a frame stands: elsewhere the key is free. */
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = link(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val link = link(e) ?: return
        LuaUnitCallStack.navigate(project, link)
    }

    private fun link(e: AnActionEvent): LuaUnitRunIndex.CallLink? =
        ApplicationManager.getApplication().runReadAction<LuaUnitRunIndex.CallLink?> {
            val project = e.project ?: return@runReadAction null
            val editor = e.getData(CommonDataKeys.EDITOR) ?: return@runReadAction null
            // A shortcut's event may carry no PSI_FILE (the editor's document
            // is the only data it always has): the file is taken from it then.
            val file = e.getData(CommonDataKeys.PSI_FILE)
                ?: PsiDocumentManager.getInstance(project).getPsiFile(editor.document)
                ?: return@runReadAction null
            // A right click does not move the caret, and the PSI element the
            // menu carries may start above the clicked line: the line is the
            // one under the mouse of the menu, the caret's for a key.
            val line = LuaUnitMenuLine.of(e, editor)
            stepAtLine(project, editor, file, line, up)
        }
}

class LuaUnitGoUpStackAction : LuaUnitStackAction(true)

class LuaUnitGoDownStackAction : LuaUnitStackAction(false)

/**
 * The same two steps in Show Context Actions (`Alt+Enter`) on a line of a frame.
 *
 * <p>The upward step is a high-priority entry and the downward one a normal
 * entry: the platform puts the caller above the callee, the order the two
 * arrows have everywhere else.
 */
abstract class LuaUnitStackIntention(
    private val up: Boolean
) : IntentionAction, PriorityAction {

    override fun getPriority(): PriorityAction.Priority =
        if (up) PriorityAction.Priority.HIGH else PriorityAction.Priority.NORMAL

    override fun getText(): String = stackTitle(up)

    override fun getFamilyName(): String = text

    override fun startInWriteAction(): Boolean = false

    // The action jumps to another file: a preview of an edit does not exist,
    // and asking for one leaves the platform's "Loading..." panel hanging.
    override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo =
        IntentionPreviewInfo.EMPTY

    override fun isAvailable(project: Project, editor: Editor, file: PsiFile): Boolean =
        stepAtLine(project, editor, file, caretLine(editor), up) != null

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        if (editor == null || file == null) {
            return
        }
        val link = stepAtLine(project, editor, file, caretLine(editor), up) ?: return
        LuaUnitCallStack.navigate(project, link)
    }
}

class LuaUnitGoUpStackIntention : LuaUnitStackIntention(true)

class LuaUnitGoDownStackIntention : LuaUnitStackIntention(false)
