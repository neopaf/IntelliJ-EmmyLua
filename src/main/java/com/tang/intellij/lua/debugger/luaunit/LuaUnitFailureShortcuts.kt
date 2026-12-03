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

import com.intellij.codeInsight.intention.IntentionShortcuts
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Caret
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.actionSystem.EditorActionHandler
import com.intellij.openapi.editor.actionSystem.EditorActionManager
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile

/**
 * The key of a failure hint inside the editor: the diff of the line under the
 * caret, and, through the platform's own "Related Symbol", the way back from a
 * fixture file to the tests that used it.
 *
 * <p>The hint's action carries its own key (`LuaUnit.ShowDiff` —
 * `Command/Ctrl+D`), the key the IDE has always given this job. A shortcut
 * declared in plugin.xml loses to an action the platform binds to the same key,
 * so the key is taken over at the action's own level as well: the platform's
 * Show Diff is wrapped, and on a line a failed comparison is marked the key
 * opens the hint's diff. Any other line is passed to the platform untouched —
 * the IDE keeps comparing with the clipboard and duplicating lines exactly as
 * before. Every key is read from the active keymap, so a user's remapping is
 * honoured everywhere.
 *
 * <p>The tests of a line are no longer a key of the plugin: they are in the
 * platform's Related Symbol list (see [LuaUnitGotoRelatedProvider]), and the
 * keys of that list are the platform's own.
 */
object LuaUnitFailureShortcuts {

    /** The id of the hint's own action, as declared in plugin.xml. */
    private const val DIFF_ACTION = "LuaUnit.ShowDiff"

    /** The id of the platform's "Related Symbol" action. */
    private const val RELATED_ACTION = "GotoRelated"

    /** The ids of the two stack steps, as declared in plugin.xml. */
    private const val STACK_UP_ACTION = "LuaUnit.StackUp"
    private const val STACK_DOWN_ACTION = "LuaUnit.StackDown"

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
            // A menu prints a key next to a custom action only when that
            // action has one in the active keymap: the diff's key is written
            // into the keymap for the intention's wrapper.
            bindIntentionKeys()
        }
    }

    /**
     * Assigns our actions' keys to the intentions' wrapper actions (the
     * platform builds their id from the intention's class name). The Alt+Enter
     * popup itself never prints these keys — it prints only the key of
     * ShowIntentionActions; the entries are here for the menus that do.
     *
     * <p>The source is our own actions, not the platform's ones: the platform's
     * keys belong to other jobs and are freely remapped (Go to Declaration on
     * `Command+D` is a common user choice), so borrowing them printed a wrong
     * key in the menu and, worse, copied a mouse shortcut onto an intention —
     * a `Command`-click would run it. The keys an earlier build borrowed that
     * way are dropped here, so an upgrade cleans the keymap up.
     */
    private fun bindIntentionKeys() {
        val keymap = KeymapManager.getInstance().activeKeymap
        // The platform actions whose keys an earlier build could have copied
        // onto an intention.
        val platform = listOf(
            IdeActions.ACTION_GOTO_DECLARATION,
            IdeActions.ACTION_SHOW_DIFF_COMMON,
            RELATED_ACTION,
            STACK_UP_ACTION,
            STACK_DOWN_ACTION
        ).flatMap { KeymapUtil.getActiveKeymapShortcuts(it).shortcuts.toList() }

        fun sync(intentions: List<Class<*>>, actionId: String) {
            val wanted = KeymapUtil.getActiveKeymapShortcuts(actionId).shortcuts
                .filterIsInstance<KeyboardShortcut>()
            for (intention in intentions) {
                // The platform builds the wrapper action id from the intention's
                // class name (`IntentionActionAsAction_<FQN>`), not from its text.
                val id = IntentionShortcuts.WRAPPER_PREFIX + intention.name
                for (shortcut in keymap.getShortcuts(id).toList()) {
                    if (wanted.none { it == shortcut } && platform.any { it == shortcut }) {
                        keymap.removeShortcut(id, shortcut)
                    }
                }
                for (shortcut in wanted) {
                    if (keymap.getShortcuts(id).none { it == shortcut }) {
                        keymap.addShortcut(id, shortcut)
                    }
                }
            }
        }

        sync(listOf(LuaUnitShowDiffIntention::class.java), DIFF_ACTION)
        // The Related Symbol entry of Show Context Actions does the platform's
        // own job: it carries the platform's own key, so the menu prints it and
        // the key opens the same list from the keyboard. Only keyboard
        // shortcuts are copied: a mouse one would run the intention on a
        // Command-click.
        sync(listOf(LuaUnitShowRelatedSymbolIntention::class.java), RELATED_ACTION)
        // The two stack steps: their keys are the plugin's own actions, and
        // the Alt+Enter entries print them the same way.
        sync(listOf(LuaUnitGoUpStackIntention::class.java), STACK_UP_ACTION)
        sync(listOf(LuaUnitGoDownStackIntention::class.java), STACK_DOWN_ACTION)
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
