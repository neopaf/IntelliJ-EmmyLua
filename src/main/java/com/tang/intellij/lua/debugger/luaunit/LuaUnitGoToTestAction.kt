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

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.JBFont
import java.awt.Component
import javax.swing.BoxLayout
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListCellRenderer

/**
 * The tests behind the failures marked on the current line, from the editor's
 * context menu: one goes to its declaration at once, several ask which one.
 *
 * <p>The list is the same one the hint's arrow opens on a line with several
 * failures — a data row that feeds two generators, or a loop over a table.
 * Nothing is shown on a line a run has not touched.
 */
class LuaUnitGoToTestAction : AnAction(
    "Go to Test...",
    "Show the tests whose failures are marked on this line",
    AllIcons.General.ArrowRight
) {

    /**
     * Read on the background thread: 2026.2 answers a `psi.File` request from
     * an EDT-updated action with a thrown error, and the update asks for the
     * file to know whether the caret stands on a failure.
     */
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = failures(e).isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val failures = failures(e)
        if (failures.isEmpty()) {
            return
        }
        if (failures.size == 1) {
            LuaUnitFailureInlayHints.openDeclaration(project, failures.first())
            return
        }
        com.intellij.openapi.ui.popup.JBPopupFactory.getInstance()
            .createPopupChooserBuilder(failures)
            .setTitle("Select test to go to (${failures.size})")
            .setRenderer(TestCellRenderer(project))
            .setNamerForFiltering(com.intellij.util.Function { failure ->
                "${failure.displayName} ${failure.declarationFile}"
            })
            .setItemChosenCallback { LuaUnitFailureInlayHints.openDeclaration(project, it) }
            .createPopup()
            .let { popup ->
                // Anchored to the editor the action was invoked from: a popup
                // placed by the focused window may belong to another project,
                // and closing it brings that project forward.
                val editor = e.getData(CommonDataKeys.EDITOR)
                if (editor != null) {
                    popup.showInCenterOf(editor.contentComponent)
                } else {
                    popup.showInFocusCenter()
                }
            }
    }

    private fun failures(e: AnActionEvent): List<LuaUnitRunIndex.CaseResult> =
        com.intellij.openapi.application.ApplicationManager.getApplication()
            .runReadAction<List<LuaUnitRunIndex.CaseResult>> {
            val project = e.project ?: return@runReadAction emptyList()
            val file = e.getData(CommonDataKeys.PSI_FILE) ?: return@runReadAction emptyList()
            val editor = e.getData(CommonDataKeys.EDITOR) ?: return@runReadAction emptyList()
            val offset = editor.caretModel.offset
            if (offset < 0 || offset > editor.document.textLength) {
                return@runReadAction emptyList()
            }
            val line = editor.document.getLineNumber(offset) + 1
            LuaUnitFailureInlayHints.failuresAt(project, file, line)
        }

    /** One line of the list: the case's name and where its declaration is. */
    private class TestCellRenderer(private val project: Project) :
        JPanel(),
        ListCellRenderer<LuaUnitRunIndex.CaseResult> {

        private val name = JLabel()
        private val meta = JLabel()

        init {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            border = JBUI.Borders.empty(2, 4)
            isOpaque = true
            name.font = JBFont.label()
            meta.foreground = JBColor.GRAY
            meta.font = JBFont.label()
            add(name)
            add(javax.swing.Box.createHorizontalStrut(JBUI.scale(8)))
            add(meta)
        }

        override fun getListCellRendererComponent(
            list: JList<out LuaUnitRunIndex.CaseResult>?,
            value: LuaUnitRunIndex.CaseResult?,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean
        ): Component {
            val failure = value ?: return this
            name.text = failure.displayName
            meta.text = "${shortPath(failure.declarationFile)}:${failure.declarationLine}"
            background = if (isSelected) {
                list?.selectionBackground ?: JBColor.GRAY
            } else {
                list?.background ?: JBColor.WHITE
            }
            return this
        }

        private fun shortPath(path: String): String {
            val base = project.basePath
            if (base != null && path.startsWith(base)) {
                return path.substring(base.length).trimStart('/')
            }
            return path.substringAfterLast('/')
        }
    }
}
