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

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Caret
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.actionSystem.EditorActionHandler
import com.intellij.openapi.editor.actionSystem.EditorActionManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile

/**
 * The keys of a failure hint inside the editor: the platform's own keys for
 * the same jobs — Show Diff (`Diff.ShowDiff`, `Command/Ctrl+D` where the
 * platform binds it) and Go to Declaration (`Command/Ctrl+B`).
 *
 * <p>A shortcut declared in plugin.xml loses to an action the platform binds to
 * the same key, so the key is taken over at the action's own level instead:
 * while the caret stands on a line a failure hint marks, the hint's action
 * runs; any other line is passed to the platform untouched, and the IDE keeps
 * comparing with the clipboard, duplicating lines and going to declarations
 * exactly as before. The keys are read from the active keymap, so a user's
 * remapping is honoured everywhere.
 */
object LuaUnitFailureShortcuts {

    @Volatile
    private var installed = false

    /** Wraps the platform handlers once per application. */
    fun install() {
        if (installed) {
            return
        }
        synchronized(this) {
            if (installed) {
                return
            }
            installed = true
            val manager = EditorActionManager.getInstance()
            wrap(
                manager,
                IdeActions.ACTION_EDITOR_DUPLICATE,
                accepts = { it.expected != null && it.actual != null },
                perform = { project, failures -> LuaUnitFailureInlayHints.showDiff(project, failures) }
            )
            // The platform's own "Show Diff": on the line of a failed
            // comparison it opens our diff, elsewhere it does its usual job.
            val showDiff = ActionManager.getInstance()
                .getAction(IdeActions.ACTION_SHOW_DIFF_COMMON)
            if (showDiff != null && showDiff !is ShowDiffWrapper) {
                ActionManager.getInstance().replaceAction(
                    IdeActions.ACTION_SHOW_DIFF_COMMON,
                    ShowDiffWrapper(showDiff)
                )
            }
            // The context menu prints a key next to a custom action only when
            // that action has one in the active keymap: the platform's keys are
            // written into the keymap for our hints' wrappers.
            bindIntentionKeys()
            // Go to Declaration is an ordinary AnAction, not an editor action:
            // its handler cannot be replaced, the action itself is.
            val gotoDeclaration = ActionManager.getInstance()
                .getAction(IdeActions.ACTION_GOTO_DECLARATION)
            if (gotoDeclaration != null && gotoDeclaration !is GotoDeclarationWrapper) {
                ActionManager.getInstance().replaceAction(
                    IdeActions.ACTION_GOTO_DECLARATION,
                    GotoDeclarationWrapper(gotoDeclaration)
                )
            }
        }
    }

    /**
     * Assigns the platform's keys to the intentions' wrapper actions (the
     * platform builds their id from the intention's class name). The Alt+Enter
     * popup itself never prints these keys — it prints only the key of
     * ShowIntentionActions; the entries are here for the menus that do.
     */
    private fun bindIntentionKeys() {
        val keymap = com.intellij.openapi.keymap.KeymapManager.getInstance().activeKeymap
        // The platform builds the wrapper action id from the intention's class
        // name (`IntentionActionAsAction_<FQN>`), not from its text.
        fun bind(intention: Class<*>, actionId: String) {
            val id = com.intellij.codeInsight.intention.IntentionShortcuts.WRAPPER_PREFIX + intention.name
            val known = keymap.getShortcuts(id).toList()
            for (shortcut in com.intellij.openapi.keymap.KeymapUtil
                .getActiveKeymapShortcuts(actionId).shortcuts
            ) {
                if (known.none { it == shortcut }) {
                    keymap.addShortcut(id, shortcut)
                }
            }
        }
        bind(LuaUnitShowDiffIntention::class.java, IdeActions.ACTION_SHOW_DIFF_COMMON)
        bind(LuaUnitShowTestIntention::class.java, IdeActions.ACTION_GOTO_DECLARATION)
        bind(LuaUnitShowCaseTestsIntention::class.java, IdeActions.ACTION_GOTO_DECLARATION)
        bind(LuaUnitShowFixtureIntention::class.java, IdeActions.ACTION_GOTO_DECLARATION)
        bind(LuaUnitShowFixturesIntention::class.java, IdeActions.ACTION_GOTO_DECLARATION)
        bind(LuaUnitShowFileTestIntention::class.java, IdeActions.ACTION_GOTO_DECLARATION)
        bind(LuaUnitShowFileTestsIntention::class.java, IdeActions.ACTION_GOTO_DECLARATION)
    }

    private fun wrap(
        manager: EditorActionManager,
        actionId: String,
        accepts: (LuaUnitRunIndex.CaseResult) -> Boolean,
        perform: (Project, List<LuaUnitRunIndex.CaseResult>) -> Unit
    ) {
        val original = manager.getActionHandler(actionId) ?: return
        manager.setActionHandler(actionId, HintHandler(original, accepts, perform))
    }

    /**
     * The platform's Show Diff: on a failed comparison the hint's diff,
     * everywhere else the action's own job (compare with the clipboard).
     */
    private class ShowDiffWrapper(
        private val original: AnAction
    ) : AnAction() {

        init {
            templatePresentation.copyFrom(original.templatePresentation)
        }

        override fun getActionUpdateThread(): ActionUpdateThread = original.actionUpdateThread

        override fun update(e: AnActionEvent) {
            original.update(e)
        }

        override fun actionPerformed(e: AnActionEvent) {
            val project = e.project
            val editor = e.getData(CommonDataKeys.EDITOR)
            val file = e.getData(CommonDataKeys.PSI_FILE)
            if (project != null && editor != null && file != null) {
                val line = editor.document.getLineNumber(editor.caretModel.offset) + 1
                val failures = LuaUnitFailureInlayHints.failuresAt(project, file, line)
                    .filter { it.expected != null && it.actual != null }
                if (failures.isNotEmpty()) {
                    ApplicationManager.getApplication().invokeLater {
                        LuaUnitFailureInlayHints.showDiff(project, failures)
                    }
                    return
                }
            }
            original.actionPerformed(e)
        }
    }

    /**
     * Command/Ctrl+B: on a line a hint marks it opens the tests of that line;
     * in a fixture file, the tests that used it; everywhere else the IDE's own
     * Go to Declaration runs untouched.
     */
    private class GotoDeclarationWrapper(
        private val original: AnAction
    ) : AnAction() {

        init {
            templatePresentation.copyFrom(original.templatePresentation)
        }

        override fun getActionUpdateThread(): ActionUpdateThread = original.actionUpdateThread

        override fun update(e: AnActionEvent) {
            original.update(e)
        }

        override fun actionPerformed(e: AnActionEvent) {
            val project = e.project
            val editor = e.getData(CommonDataKeys.EDITOR)
            val file = e.getData(CommonDataKeys.PSI_FILE)
            if (project != null && editor != null && file != null) {
                val line = editor.document.getLineNumber(editor.caretModel.offset) + 1
                val cases = LuaUnitFailureInlayHints.failuresAt(project, file, line)
                if (cases.isNotEmpty()) {
                    // Literally the context menu's "Show Tests..." action.
                    ApplicationManager.getApplication().invokeLater {
                        LuaUnitFailureInlayHints.showTests(project, cases)
                    }
                    return
                }
                // The declaration line of a case: its fixtures, the same entry
                // the context menu offers.
                val fixtures = declaredCasesAt(project, editor, file, line)
                    .flatMap { it.fixtures }.distinct()
                if (fixtures.isNotEmpty()) {
                    ApplicationManager.getApplication().invokeLater {
                        LuaUnitFixtureBlockInlays.openPaths(editor, fixtures)
                    }
                    return
                }
                val fileCases = LuaUnitFileCases.of(project, file)
                if (fileCases.isNotEmpty()) {
                    ApplicationManager.getApplication().invokeLater {
                        LuaUnitFixtureNotificationProvider.show(project, editor.contentComponent, fileCases)
                    }
                    return
                }
            }
            original.actionPerformed(e)
        }
    }

    /** Runs the hint's action on a marked line, the platform's handler elsewhere. */
    private class HintHandler(
        private val original: EditorActionHandler,
        private val accepts: (LuaUnitRunIndex.CaseResult) -> Boolean,
        private val perform: (Project, List<LuaUnitRunIndex.CaseResult>) -> Unit
    ) : EditorActionHandler() {

        override fun doExecute(editor: Editor, caret: Caret?, dataContext: DataContext) {
            if (handle(editor, caret, dataContext)) {
                return
            }
            if (caret != null) {
                original.execute(editor, caret, dataContext)
            } else {
                original.execute(editor, dataContext)
            }
        }

        private fun handle(editor: Editor, caret: Caret?, dataContext: DataContext): Boolean {
            val project = editor.project ?: return false
            val file = dataContext.getData(CommonDataKeys.PSI_FILE)
                ?: PsiDocumentManager.getInstance(project).getPsiFile(editor.document)
                ?: return false
            val offset = caret?.offset ?: editor.caretModel.offset
            if (offset < 0 || offset > editor.document.textLength) {
                return false
            }
            val line = editor.document.getLineNumber(offset) + 1
            val failures = LuaUnitFailureInlayHints.failuresAt(project, file, line)
                .filter(accepts)
            if (failures.isEmpty()) {
                return false
            }
            // The handler runs inside the editor command (Duplicate Line edits
            // the document in one): the window is opened after it ends.
            ApplicationManager.getApplication().invokeLater { perform(project, failures) }
            return true
        }

        override fun isEnabled(editor: Editor, dataContext: DataContext): Boolean =
            original.isEnabled(editor, dataContext)
    }
}
