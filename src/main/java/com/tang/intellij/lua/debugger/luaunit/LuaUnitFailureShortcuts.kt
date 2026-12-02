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
import java.awt.event.KeyEvent

/**
 * The keys of a failure hint inside the editor: the diff and the tests of the
 * line under the caret.
 *
 * <p>The hint's actions carry their own keys (`LuaUnit.ShowDiff` —
 * `Command/Ctrl+D`, `LuaUnit.ShowTests` — `Command/Ctrl+B`), the keys the IDE
 * has always given these jobs. A shortcut declared in plugin.xml loses to an
 * action the platform binds to the same key, so the key is taken over at the
 * action's own level as well: the platform's Show Diff and Go to Declaration
 * are wrapped, and on a line a hint marks a key of the hint opens the hint's
 * window — even when the user kept the key on Go to Declaration too (which the
 * platform's keymaps did for years). Any other line is passed to the platform
 * untouched — the IDE keeps comparing with the clipboard, duplicating lines
 * and going to declarations exactly as before. Every key is read from the
 * active keymap, so a user's remapping is honoured everywhere.
 */
object LuaUnitFailureShortcuts {

    /** The ids of the hint's own actions, as declared in plugin.xml. */
    private const val DIFF_ACTION = "LuaUnit.ShowDiff"
    private const val TESTS_ACTION = "LuaUnit.ShowTests"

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
        // Both platform actions the previous build copied the keys from.
        val platform = listOf(
            IdeActions.ACTION_GOTO_DECLARATION,
            IdeActions.ACTION_SHOW_DIFF_COMMON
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
        sync(
            listOf(
                LuaUnitShowTestIntention::class.java,
                LuaUnitShowCaseTestsIntention::class.java,
                LuaUnitShowFixtureIntention::class.java,
                LuaUnitShowFixturesIntention::class.java,
                LuaUnitShowFileTestIntention::class.java,
                LuaUnitShowFileTestsIntention::class.java
            ),
            TESTS_ACTION
        )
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

    /** True when the action was invoked by one of the hint's diff keys. */
    private fun isDiffKey(e: AnActionEvent): Boolean {
        val event = e.inputEvent as? KeyEvent ?: return false
        return KeymapUtil.isEventForAction(event, DIFF_ACTION)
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
                    // A key the user keeps on Go to Declaration and on the
                    // hint's diff at once (Command+D was the platform's Show
                    // Diff for years) is about the diff on a failed comparison;
                    // anything else is the context menu's "Show Tests...".
                    val diffKey = LuaUnitFailureShortcuts.isDiffKey(e)
                    val comparisons = cases.filter { it.expected != null && it.actual != null }
                    ApplicationManager.getApplication().invokeLater {
                        if (diffKey && comparisons.isNotEmpty()) {
                            LuaUnitFailureInlayHints.showDiff(project, comparisons)
                        } else {
                            LuaUnitFailureInlayHints.showTests(project, cases)
                        }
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
